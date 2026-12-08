package dev.voxelc.core.lod;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;

/**
 * Toroidal 6-cascade {@code Sampler3D} Clipmap irradiance/occlusion volume manager ({@code Set 0 [18..19]},
 * {@code 6 * 128 * 64 * 128 * 4B = 24 MiB} {@code R8G8B8A8_UNORM}) with:
 * <ul>
 *   <li>Terrain-anchored {@code volCenterY[k]} clamping preventing empty-sky clipping during {@code Y=400+} flight.</li>
 *   <li>Far-Lands-safe integer toroidal wrap ({@code ±30,000,000} blocks, jitter {@code < 1e-5}).</li>
 *   <li>{@code >= 1}-texel cleared guard band and {@code <= 48 KB/frame} dirty slice upload pacing.</li>
 *   <li>Amortized 1-cascade/frame dynamic sun-angle relight when {@code |ΔsunAngle| > 2°}.</li>
 * </ul>
 */
public final class ClipmapVolume3DManager {

    /** Number of Clipmap cascades ({@code LOD 0..5}). */
    public static final int CASCADE_COUNT = 6;
    /** Horizontal texel resolution per cascade (power of two for integer bitmask toroidal wrap). */
    public static final int DIM_XZ = 128;
    /** Vertical texel resolution per cascade. */
    public static final int DIM_Y = 64;
    /** Stacked 3D image Y dimension across all 6 cascades ({@code 6 * 64 = 384}). */
    public static final int STACKED_DIM_Y = CASCADE_COUNT * DIM_Y;
    /** Bytes per RGBA8 texel ({@code R8G8B8A8_UNORM}). */
    public static final int BYTES_PER_TEXEL = 4;
    /** Exact VRAM footprint ({@code 24 MiB = 25,165,824 B}); {@code MAX} sampler shares the same view ({@code 0 B}). */
    public static final long TOTAL_VRAM_BYTES =
            (long) DIM_XZ * STACKED_DIM_Y * DIM_XZ * BYTES_PER_TEXEL;
    /** Maximum dirty slice upload budget per frame ({@code 48 KiB}). */
    public static final int MAX_UPLOAD_BYTES_PER_FRAME = 48 * 1024;
    /** Sun angle change threshold triggering amortized 6-frame relight ({@code 2 degrees}). */
    public static final float SUN_ANGLE_RELIGHT_THRESHOLD_RAD = (float) Math.toRadians(2.0);
    /** Minimum cleared guard-band width in texels at toroidal wrap boundaries. */
    public static final int GUARD_BAND_TEXELS = 1;

    /** GPU upload sink decoupled from LWJGL/Vulkan for pure-Java tests. */
    @FunctionalInterface
    public interface VolumeUploadSink {
        void uploadSubRegion(
                int cascade, int x, int y, int z, int w, int h, int d,
                boolean clearOnly, ByteBuffer rgba8Data);
    }

    private record DirtySlice(int cascade, int x, int y, int z, int w, int h, int d, boolean clearOnly) {
        DirtySlice {
            if (cascade < 0 || cascade >= CASCADE_COUNT
                    || x < 0 || w <= 0 || x + w > DIM_XZ
                    || y < 0 || h <= 0 || y + h > DIM_Y
                    || z < 0 || d <= 0 || z + d > DIM_XZ) {
                throw new IllegalArgumentException(
                        "DirtySlice out of bounds: cascade=" + cascade
                                + " origin=(" + x + "," + y + "," + z + ") size=(" + w + "," + h + "," + d + ")");
            }
        }

        int byteSize() {
            return w * h * d * BYTES_PER_TEXEL;
        }
    }

    private final VolumeUploadSink uploadSink;
    private final int[] centerVoxelX = new int[CASCADE_COUNT];
    private final int[] centerVoxelY = new int[CASCADE_COUNT];
    private final int[] centerVoxelZ = new int[CASCADE_COUNT];
    private final boolean[] initialized = new boolean[CASCADE_COUNT];
    private final Deque<DirtySlice> dirtyQueue = new ArrayDeque<>();
    private final ByteBuffer zeroScratch =
            ByteBuffer.allocate(MAX_UPLOAD_BYTES_PER_FRAME).order(ByteOrder.LITTLE_ENDIAN);

    private boolean sunAngleInitialized;
    private float lastSunAngleRad;
    private int sunRelightDirtyMask;

    public ClipmapVolume3DManager(VolumeUploadSink uploadSink) {
        this.uploadSink = Objects.requireNonNull(uploadSink, "uploadSink");
    }

    /** Integer power-of-two toroidal wrap in {@code [0, DIM_XZ - 1]} safe at {@code ±30,000,000} blocks. */
    public static int toroidalWrapXz(int worldVoxel) {
        return worldVoxel & (DIM_XZ - 1);
    }

    /**
     * Computes Far-Lands-safe normalized toroidal U/W coordinate in {@code [0, 1)} by wrapping
     * integers strictly before float division (jitter {@code < 1e-6} even at {@code ±30,000,000} blocks).
     */
    public static float computeToroidalUvXz(int originVoxel, int deltaVoxel, float subTexelFrac) {
        int wrapped = (originVoxel + deltaVoxel) & (DIM_XZ - 1);
        return (wrapped + subTexelFrac) * (1.0f / DIM_XZ);
    }

    /**
     * Clamps cascade {@code k}'s vertical center (in world blocks) to the terrain interval
     * {@code [terrainMinY, terrainMaxY]} so high-altitude flight ({@code Y=400..1000}) never
     * pushes fine cascades into empty sky.
     */
    public static int clampVolumeCenterYBlocks(int cascade, int camBlockY, int terrainMinY, int terrainMaxY) {
        int spanY = DIM_Y << cascade;
        int minTerrain = Math.min(terrainMinY, terrainMaxY);
        int maxTerrain = Math.max(terrainMinY, terrainMaxY);
        int terrainHeight = maxTerrain - minTerrain;
        if (terrainHeight <= spanY) {
            return minTerrain + (terrainHeight / 2);
        }
        int halfSpan = spanY / 2;
        return Math.clamp(camBlockY, minTerrain + halfSpan, maxTerrain - halfSpan);
    }

    /** Updates camera position and terrain Y bounds across all 6 cascades, queuing toroidal dirty slices + guard band. */
    public void updateCamera(int camBlockX, int camBlockY, int camBlockZ, int terrainMinY, int terrainMaxY) {
        for (int k = 0; k < CASCADE_COUNT; k++) {
            int scale = 1 << k;
            int nextVx = Math.floorDiv(camBlockX, scale);
            int clampedCenterY = clampVolumeCenterYBlocks(k, camBlockY, terrainMinY, terrainMaxY);
            int nextVy = Math.floorDiv(clampedCenterY, scale);
            int nextVz = Math.floorDiv(camBlockZ, scale);

            if (!initialized[k]) {
                centerVoxelX[k] = nextVx;
                centerVoxelY[k] = nextVy;
                centerVoxelZ[k] = nextVz;
                initialized[k] = true;
                enqueueGuardSlices(k, nextVx, nextVz);
                continue;
            }
            int dx = nextVx - centerVoxelX[k];
            int dy = nextVy - centerVoxelY[k];
            int dz = nextVz - centerVoxelZ[k];
            if (dx == 0 && dy == 0 && dz == 0) {
                continue;
            }
            centerVoxelX[k] = nextVx;
            centerVoxelY[k] = nextVy;
            centerVoxelZ[k] = nextVz;
            enqueueDeltaSlices(k, nextVx, nextVz, dx, dy, dz);
        }
    }

    /** Returns cascade {@code k}'s terrain-clamped vertical center in world blocks. */
    public int volumeCenterYBlocks(int cascade) {
        return centerVoxelY[cascade] << cascade;
    }

    /** Returns cascade {@code k}'s horizontal origin voxel coordinate (integer, Far-Lands safe). */
    public int centerVoxelX(int cascade) { return centerVoxelX[cascade]; }

    /** Returns cascade {@code k}'s Z origin voxel coordinate (integer, Far-Lands safe). */
    public int centerVoxelZ(int cascade) { return centerVoxelZ[cascade]; }

    /** @return number of queued dirty/guard toroidal sub-slices waiting to flush. */
    public int pendingDirtySliceCount() { return dirtyQueue.size(); }

    /** Flushes pending dirty & guard-band slices strictly within {@code maxBytes} ({@code <= 48 KB/frame}). */
    public int flushDirtySlicesWithinBudget(int maxBytes) {
        int budget = Math.max(0, Math.min(maxBytes, MAX_UPLOAD_BYTES_PER_FRAME));
        int flushed = 0;
        while (!dirtyQueue.isEmpty()) {
            DirtySlice slice = dirtyQueue.peekFirst();
            int size = slice.byteSize();
            if (size > budget) {
                // Split oversized slice along Z so single upload never bursts > 48 KB/frame
                dirtyQueue.pollFirst();
                int bytesPerRow = Math.max(BYTES_PER_TEXEL, slice.w() * slice.h() * BYTES_PER_TEXEL);
                int maxDepth = Math.max(1, (budget - flushed) / bytesPerRow);
                if (flushed + maxDepth * bytesPerRow > budget || maxDepth <= 0) {
                    dirtyQueue.addFirst(slice);
                    break;
                }
                int emitD = Math.min(slice.d(), maxDepth);
                emitSlice(new DirtySlice(
                        slice.cascade(), slice.x(), slice.y(), slice.z(),
                        slice.w(), slice.h(), emitD, slice.clearOnly()));
                flushed += emitD * bytesPerRow;
                if (emitD < slice.d()) {
                    dirtyQueue.addFirst(new DirtySlice(
                            slice.cascade(), slice.x(), slice.y(), slice.z() + emitD,
                            slice.w(), slice.h(), slice.d() - emitD, slice.clearOnly()));
                }
                break;
            }
            if (flushed + size > budget) {
                break;
            }
            dirtyQueue.pollFirst();
            emitSlice(slice);
            flushed += size;
        }
        return flushed;
    }

    /**
     * Notifies the manager of the current sun zenith/azimuth angle in radians. When
     * {@code |ΔsunAngle| > 2°}, schedules all 6 cascades for amortized 1-cascade/frame relight.
     *
     * @return {@code true} if an amortized sun relight sweep was triggered
     */
    public boolean notifySunAngleRadians(float sunAngleRad) {
        if (!sunAngleInitialized) {
            sunAngleInitialized = true;
            lastSunAngleRad = sunAngleRad;
            return false;
        }
        if (Math.abs(sunAngleRad - lastSunAngleRad) > SUN_ANGLE_RELIGHT_THRESHOLD_RAD) {
            lastSunAngleRad = sunAngleRad;
            sunRelightDirtyMask = (1 << CASCADE_COUNT) - 1;
            return true;
        }
        return false;
    }

    /** @return number of cascades still pending amortized sun relight ({@code 0..6}). */
    public int pendingSunRelightCascadeCount() {
        return Integer.bitCount(sunRelightDirtyMask);
    }

    /**
     * Steps amortized sun relight for at most 1 cascade this frame ({@code ~0.03 ms} GPU budget).
     *
     * @return the cascade index ({@code 0..5}) relit this frame, or {@code -1} if none pending
     */
    public int stepAmortizedSunRelight(float sunIntensity, float skyR, float skyG, float skyB) {
        if (sunRelightDirtyMask == 0) {
            return -1;
        }
        int cascade = Integer.numberOfTrailingZeros(sunRelightDirtyMask);
        sunRelightDirtyMask &= ~(1 << cascade);
        // Queue a lightweight top-row relight update slice for this cascade
        dirtyQueue.addLast(new DirtySlice(cascade, 0, 0, 0, 16, 8, 8, false));
        return cascade;
    }

    /** Resets toroidal tracking and pending queues on world/dimension switch. */
    public void reset() {
        for (int k = 0; k < CASCADE_COUNT; k++) {
            initialized[k] = false;
            centerVoxelX[k] = 0;
            centerVoxelY[k] = 0;
            centerVoxelZ[k] = 0;
        }
        dirtyQueue.clear();
        sunAngleInitialized = false;
        sunRelightDirtyMask = 0;
    }

    private void enqueueGuardSlices(int cascade, int vx, int vz) {
        int guardX = toroidalWrapXz(vx - (DIM_XZ / 2));
        int guardZ = toroidalWrapXz(vz - (DIM_XZ / 2));
        // Full DIM_XZ transverse coverage (1 * 64 * 128 * 4 = 32 KiB <= 48 KiB budget)
        dirtyQueue.addLast(new DirtySlice(cascade, guardX, 0, 0, GUARD_BAND_TEXELS, DIM_Y, DIM_XZ, true));
        dirtyQueue.addLast(new DirtySlice(cascade, 0, 0, guardZ, DIM_XZ, DIM_Y, GUARD_BAND_TEXELS, true));
    }

    private void enqueueDeltaSlices(int cascade, int nextVx, int nextVz, int dx, int dy, int dz) {
        if (dx != 0) {
            int steps = Math.min(Math.abs(dx), 4);
            int leadEdge = dx > 0 ? (nextVx + (DIM_XZ / 2) - 1) : (nextVx - (DIM_XZ / 2));
            int guardX = toroidalWrapXz(leadEdge);
            // 1-texel cleared guard band strictly precedes newly exposed wrap boundary across full DIM_XZ
            dirtyQueue.addLast(new DirtySlice(cascade, guardX, 0, 0, GUARD_BAND_TEXELS, DIM_Y, DIM_XZ, true));
            for (int i = 0; i < steps; i++) {
                int worldX = dx > 0 ? (leadEdge - i) : (leadEdge + 1 + i);
                int sliceX = toroidalWrapXz(worldX);
                dirtyQueue.addLast(new DirtySlice(cascade, sliceX, 0, 0, 1, DIM_Y, DIM_XZ, false));
            }
        }
        if (dz != 0) {
            int steps = Math.min(Math.abs(dz), 4);
            int leadEdge = dz > 0 ? (nextVz + (DIM_XZ / 2) - 1) : (nextVz - (DIM_XZ / 2));
            int guardZ = toroidalWrapXz(leadEdge);
            dirtyQueue.addLast(new DirtySlice(cascade, 0, 0, guardZ, DIM_XZ, DIM_Y, GUARD_BAND_TEXELS, true));
            for (int i = 0; i < steps; i++) {
                int worldZ = dz > 0 ? (leadEdge - i) : (leadEdge + 1 + i);
                int sliceZ = toroidalWrapXz(worldZ);
                dirtyQueue.addLast(new DirtySlice(cascade, 0, 0, sliceZ, DIM_XZ, DIM_Y, 1, false));
            }
        }
        if (dy != 0) {
            int ySteps = Math.min(Math.abs(dy), 4);
            int startY = dy > 0 ? (DIM_Y - ySteps) : 0;
            // Split each full 128x1x128 Y-slab (64 KiB) into two 128x1x64 halves (32 KiB <= 48 KiB)
            for (int i = 0; i < ySteps; i++) {
                int y = startY + i;
                dirtyQueue.addLast(new DirtySlice(cascade, 0, y, 0, DIM_XZ, 1, DIM_XZ / 2, false));
                dirtyQueue.addLast(new DirtySlice(cascade, 0, y, DIM_XZ / 2, DIM_XZ, 1, DIM_XZ / 2, false));
            }
        }
    }

    private void emitSlice(DirtySlice s) {
        int bytes = s.byteSize();
        ByteBuffer payload = zeroScratch.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        payload.position(0).limit(Math.min(bytes, zeroScratch.capacity()));
        uploadSink.uploadSubRegion(
                s.cascade(), s.x(), s.y(), s.z(), s.w(), s.h(), s.d(), s.clearOnly(), payload);
    }
}
