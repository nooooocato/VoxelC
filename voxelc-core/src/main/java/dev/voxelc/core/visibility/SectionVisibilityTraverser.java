package dev.voxelc.core.visibility;

import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import java.util.Arrays;
import java.util.Objects;

/**
 * Zero-allocation synchronous front-to-back CPU BFS section visibility traverser backed by an
 * overflow-proof {@code 37×24×37} ({@code 32,856}-cell) camera-local dense L1/L2 window.
 *
 * <p>Uses strictly three reusable local arrays:
 * <ul>
 *   <li>{@code byte[32856] visitedFaceMask} ({@code ~32 KB}, L1d-resident): 6-bit entered-face
 *       accumulation + single-enqueue flag;</li>
 *   <li>{@code int[32856] slotWindow} ({@code ~128 KB}, L2-resident): incrementally refreshed
 *       camera-local slot cache eliminating global hash probes inside BFS;</li>
 *   <li>{@code int[32856] bfsQueue} ({@code ~128 KB}, L2-resident): single-enqueue packed cell
 *       index queue (mathematically impossible to overflow because non-backtracking Manhattan BFS
 *       reaches every cell strictly at level {@code d = |dx|+|dy|+|dz|}).</li>
 * </ul>
 */
public final class SectionVisibilityTraverser {

    /** Horizontal radius of the camera-local dense BFS window ({@code 18} chunks = {@code 288 m}). */
    public static final int WINDOW_RADIUS_XZ = 18;
    /** Horizontal dimension of the camera-local dense BFS window ({@code 2 * 18 + 1 = 37}). */
    public static final int WINDOW_DIM_XZ = 2 * WINDOW_RADIUS_XZ + 1;
    /** Vertical dimension of the camera-local dense BFS window ({@code 24} sections = full Overworld height). */
    public static final int WINDOW_DIM_Y = 24;
    /** Slice size ({@code 37 * 37 = 1,369}) and total cell count ({@code 37 * 24 * 37 = 32,856}). */
    public static final int WINDOW_SLICE_XZ = WINDOW_DIM_XZ * WINDOW_DIM_XZ;
    public static final int WINDOW_CELLS = WINDOW_SLICE_XZ * WINDOW_DIM_Y;

    /** Maximum radius (in sections) for 16^3 cave-graph BFS inside the local dense window. */
    public static final int MAX_BFS_DISTANCE = WINDOW_RADIUS_XZ;
    /** Frustum plane outward inflation (in meters) guarding against single-frame rotational edge holes. */
    public static final float BFS_FRUSTUM_INFLATION_METERS = 16.0f;
    /** Camera angular velocity threshold ({@code deg/s}) above which open-surface near pruning is relaxed. */
    public static final float FAST_ROTATION_BYPASS_DEG_PER_SEC = 45.0f;

    private static final int CELL_AIR = -1;
    private static final int CELL_OPAQUE_EMPTY = -2;
    private static final int BIT_QUEUED = 0x40;
    private static final int ALL_FACES_MASK = 0x3F;
    private static final int FAR_CULL_BATCH_SIZE = 512;

    // Canonical QuadDirection order: 0=EAST(+X), 1=WEST(-X), 2=UP(+Y), 3=DOWN(-Y), 4=SOUTH(+Z), 5=NORTH(-Z)
    private static final int[] DX = {1, -1, 0, 0, 0, 0};
    private static final int[] DY = {0, 0, 1, -1, 0, 0};
    private static final int[] DZ = {0, 0, 0, 0, 1, -1};
    private static final int[] D_IDX = {1, -1, WINDOW_SLICE_XZ, -WINDOW_SLICE_XZ, WINDOW_DIM_XZ, -WINDOW_DIM_XZ};

    /** Precomputed 15-bit visibility pair bitmask for {@code (entryFace, outDir)} lookup in 2 ops. */
    private static final int[][] PAIR_VIS_BIT = buildPairVisBits();

    private static int[][] buildPairVisBits() {
        int[][] table = new int[6][6];
        for (int a = 0; a < 6; a++) {
            for (int b = 0; b < 6; b++) {
                table[a][b] = (a == b) ? 0 : (1 << pairIndex(a, b));
            }
        }
        return table;
    }

    private static int pairIndex(int f1, int f2) {
        int lo = Math.min(f1, f2);
        int hi = Math.max(f1, f2);
        return (lo * (11 - lo)) / 2 + (hi - lo - 1);
    }

    // 3 camera-local L1/L2 arrays: 32,856 B + 131,424 B + 131,424 B = 295,704 B (~289 KB total).
    private final byte[] visitedFaceMask = new byte[WINDOW_CELLS];
    private final int[] slotWindow = new int[WINDOW_CELLS];
    private final int[] bfsQueue = new int[WINDOW_CELLS];
    private final byte[] colFrustumState = new byte[WINDOW_SLICE_XZ];

    private int[] slotEmittedStamp = new int[PrimId.MAX_RESIDENT_SECTIONS];
    private final float[] farBatchMinX = new float[FAR_CULL_BATCH_SIZE];
    private final float[] farBatchMinY = new float[FAR_CULL_BATCH_SIZE];
    private final float[] farBatchMinZ = new float[FAR_CULL_BATCH_SIZE];
    private final int[] farBatchSlots = new int[FAR_CULL_BATCH_SIZE];
    private final float[] inflatedFrustumPlanes = new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];

    // Cached slotWindow anchor for incremental camera-step refresh.
    private VmaRegionArena cachedArena;
    private long cachedMutationVersion = Long.MIN_VALUE;
    private int cachedWinMinX = Integer.MIN_VALUE;
    private int cachedWinMinY = Integer.MIN_VALUE;
    private int cachedWinMinZ = Integer.MIN_VALUE;
    private int currentStamp;

    /** @return byte footprint of the three camera-local {@code 37×24×37} BFS working-set arrays. */
    public int localWindowWorkingSetBytes() {
        return visitedFaceMask.length + slotWindow.length * Integer.BYTES + bfsQueue.length * Integer.BYTES;
    }

    /**
     * Traverses visible resident sections synchronously for {@code view} and writes front-to-back
     * ordered slot indices into {@code outSlots}.
     */
    public int traverse(VmaRegionArena arena, CameraView view, int[] outSlots) {
        Objects.requireNonNull(arena, "arena");
        Objects.requireNonNull(view, "view");
        Objects.requireNonNull(outSlots, "outSlots");

        int bound = arena.activeSectionSlotBound();
        if (bound <= 0 || arena.residentCount() <= 0 || outSlots.length == 0) {
            return 0;
        }
        ensureSlotCapacity(bound);

        double camX = view.camX();
        double camY = view.camY();
        double camZ = view.camZ();
        inflateFrustumPlanes(view.frustumPlanes(), inflatedFrustumPlanes, BFS_FRUSTUM_INFLATION_METERS);
        boolean maskFarLod = view.maskFarLodRings();

        int stamp = nextStamp();
        int camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        int camSecY = Math.floorDiv((int) Math.floor(camY), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);

        int effectiveBfsDist = Math.clamp(view.bfsMaxDistance(), 1, WINDOW_RADIUS_XZ);
        int effectiveMaxFrustumDist = Math.max(effectiveBfsDist, view.maxFrustumDistance());
        int outCount = 0;

        if (view.bypassCaveCulling()) {
            int camSlot = arena.findSectionSlot(camSecX, camSecY, camSecZ);
            if (camSlot >= 0 && camSlot < bound) {
                outCount = emitSlotWithContinuations(arena, bound, camSlot, stamp, maskFarLod, outSlots, outCount);
            }
            outCount = emitImmediateNeighbors(
                    arena, bound, camSecX, camSecY, camSecZ, stamp, maskFarLod, outSlots, outCount);
            return emitFrustumBatch(
                    arena, bound, inflatedFrustumPlanes, camX, camY, camZ,
                    camSecX, camSecY, camSecZ, -1, effectiveMaxFrustumDist, false,
                    stamp, maskFarLod, outSlots, outCount);
        }

        int resMinY = arena.minResidentY();
        int resMaxY = arena.maxResidentY();
        int winMinX = camSecX - WINDOW_RADIUS_XZ;
        int winMinZ = camSecZ - WINDOW_RADIUS_XZ;
        int winMinY = chooseWindowMinY(camSecY, resMinY, resMaxY);
        int winMaxY = winMinY + WINDOW_DIM_Y - 1;
        refreshSlotWindow(arena, winMinX, winMinY, winMinZ);

        // Clear only the active Y range of visitedFaceMask (<= 32 KB L1d).
        int activeMinLy = Math.max(0, Math.min(camSecY, resMinY) - winMinY);
        int activeMaxLy = Math.min(WINDOW_DIM_Y - 1, Math.max(camSecY, resMaxY) - winMinY);
        if (activeMaxLy >= activeMinLy) {
            Arrays.fill(visitedFaceMask, activeMinLy * WINDOW_SLICE_XZ, (activeMaxLy + 1) * WINDOW_SLICE_XZ, (byte) 0);
        } else {
            Arrays.fill(visitedFaceMask, (byte) 0);
        }

        int head = 0;
        int tail = 0;
        int topContentLy = Math.clamp(resMaxY - winMinY, 0, WINDOW_DIM_Y - 1);
        int botContentLy = Math.clamp(resMinY - winMinY, 0, WINDOW_DIM_Y - 1);
        boolean cameraAboveTerrain = camSecY > resMaxY;
        boolean cameraBelowTerrain = camSecY < resMinY;
        boolean cameraUnderSolidRoof = !cameraAboveTerrain && !cameraBelowTerrain
                && isCameraUnderSolidRoof(arena, camSecY - winMinY, topContentLy);

        if (cameraAboveTerrain || cameraBelowTerrain) {
            // Seed only the single facing terrain boundary plane (skips empty sky layers above resMaxY!).
            int seedLy = cameraAboveTerrain ? topContentLy : botContentLy;
            byte entryBit = (byte) (BIT_QUEUED | ALL_FACES_MASK);
            float colMinY = (float) ((Math.max(winMinY, resMinY) << 4) - camY);
            float colMaxY = (float) (((Math.min(winMaxY, resMaxY) + 1) << 4) - camY);
            for (int r = 0; r <= effectiveBfsDist; r++) {
                int perim = (r == 0) ? 1 : (r * 8);
                int sideLen = r * 2;
                for (int p = 0; p < perim; p++) {
                    int dx = 0, dz = 0;
                    if (r > 0) {
                        if (p < sideLen) { dx = -r + p; dz = -r; }
                        else if (p < sideLen * 2) { dx = r; dz = -r + (p - sideLen); }
                        else if (p < sideLen * 3) { dx = r - (p - sideLen * 2); dz = r; }
                        else { dx = -r; dz = r - (p - sideLen * 3); }
                    }
                    int lx = WINDOW_RADIUS_XZ + dx;
                    int lz = WINDOW_RADIUS_XZ + dz;
                    int sx = winMinX + lx;
                    int sz = winMinZ + lz;
                    if (r > 1) {
                        float minX = (float) ((sx << 4) - camX);
                        float minZ = (float) ((sz << 4) - camZ);
                        if (!intersectsRelativeAabb(
                                inflatedFrustumPlanes, minX, colMinY, minZ, minX + 16.0f, colMaxY, minZ + 16.0f)) {
                            continue;
                        }
                    }
                    int idx = seedLy * WINDOW_SLICE_XZ + lz * WINDOW_DIM_XZ + lx;
                    int slot = slotWindow[idx];
                    if (slot == CELL_OPAQUE_EMPTY) {
                        continue;
                    }
                    if (slot >= 0 && slot < bound && slotEmittedStamp[slot] != stamp) {
                        outCount = emitSlotWithContinuations(arena, bound, slot, stamp, maskFarLod, outSlots, outCount);
                    }
                    visitedFaceMask[idx] = entryBit;
                    bfsQueue[tail++] = (seedLy << 12) | (lz << 6) | lx;
                }
            }
        } else {
            int camLy = camSecY - winMinY;
            int camIdx = camLy * WINDOW_SLICE_XZ + WINDOW_RADIUS_XZ * WINDOW_DIM_XZ + WINDOW_RADIUS_XZ;
            int camSlot = slotWindow[camIdx];
            if (camSlot >= 0 && camSlot < bound) {
                outCount = emitSlotWithContinuations(arena, bound, camSlot, stamp, maskFarLod, outSlots, outCount);
            }
            outCount = emitImmediateNeighborsWindow(arena, bound, camLy, stamp, maskFarLod, outSlots, outCount);
            visitedFaceMask[camIdx] = (byte) (BIT_QUEUED | ALL_FACES_MASK);
            bfsQueue[tail++] = (camLy << 12) | (WINDOW_RADIUS_XZ << 6) | WINDOW_RADIUS_XZ;
        }

        int minLx = WINDOW_RADIUS_XZ - effectiveBfsDist;
        int maxLx = WINDOW_RADIUS_XZ + effectiveBfsDist;
        int minLz = WINDOW_RADIUS_XZ - effectiveBfsDist;
        int maxLz = WINDOW_RADIUS_XZ + effectiveBfsDist;
        int minLy = Math.max(0, resMinY - winMinY);
        int maxLy = Math.min(WINDOW_DIM_Y - 1, Math.max(cameraAboveTerrain ? resMaxY : camSecY, resMaxY) - winMinY);
        int camRefY = Math.clamp(camSecY, winMinY, winMaxY);
        float winBaseX = (float) ((winMinX << 4) - camX);
        float winBaseY = (float) ((winMinY << 4) - camY);
        float winBaseZ = (float) ((winMinZ << 4) - camZ);
        float colMinYWorld = winBaseY + (minLy << 4);
        float colMaxYWorld = winBaseY + ((maxLy + 1) << 4);
        computeColumnFrustumStates(inflatedFrustumPlanes, minLx, maxLx, minLz, maxLz,
                winBaseX, winBaseZ, colMinYWorld, colMaxYWorld);

        while (head < tail) {
            int packedCoord = bfsQueue[head++];
            int lx = packedCoord & 0x3F;
            int lz = (packedCoord >> 6) & 0x3F;
            int ly = packedCoord >> 12;
            int idx = ly * WINDOW_SLICE_XZ + lz * WINDOW_DIM_XZ + lx;

            int sx = winMinX + lx;
            int sy = winMinY + ly;
            int sz = winMinZ + lz;
            int slot = slotWindow[idx];
            int enteredFaces = visitedFaceMask[idx] & ALL_FACES_MASK;
            short visMask = (slot >= 0 && slot < bound)
                    ? arena.visibilityMask(slot)
                    : SectionVisibilityBuilder.ALL_VISIBLE;
            if (visMask == SectionVisibilityBuilder.NONE_VISIBLE && !(sx == camSecX && sy == camRefY && sz == camSecZ)) {
                continue;
            }
            boolean allVis = (visMask == SectionVisibilityBuilder.ALL_VISIBLE)
                    || (enteredFaces == ALL_FACES_MASK);

            for (int outDir = 0; outDir < 6; outDir++) {
                if (isBacktrackingTowardCamera(outDir, sx, sy, sz, camSecX, camSecY, camSecZ)) {
                    continue;
                }
                if (!allVis && !canSeeThroughAnyFace(visMask, enteredFaces, outDir)) {
                    continue;
                }
                int nlx = lx + DX[outDir];
                int nly = ly + DY[outDir];
                int nlz = lz + DZ[outDir];
                if (nlx < minLx || nlx > maxLx || nlz < minLz || nlz > maxLz || nly < minLy || nly > maxLy) {
                    continue;
                }
                int nIdx = idx + D_IDX[outDir];
                int nSlot = slotWindow[nIdx];
                if (nSlot == CELL_OPAQUE_EMPTY) {
                    continue;
                }
                int nEntryBit = 1 << (outDir ^ 1);
                int prevMask = visitedFaceMask[nIdx] & 0xFF;
                if ((prevMask & BIT_QUEUED) != 0) {
                    if ((prevMask & nEntryBit) == 0) {
                        visitedFaceMask[nIdx] = (byte) (prevMask | nEntryBit);
                    }
                    continue;
                }

                int nx = winMinX + nlx;
                int ny = winMinY + nly;
                int nz = winMinZ + nlz;
                int cheb3d = Math.max(Math.max(Math.abs(nx - camSecX), Math.abs(nz - camSecZ)), Math.abs(ny - camSecY));
                if (cheb3d > 1) {
                    byte colState = colFrustumState[nlz * WINDOW_DIM_XZ + nlx];
                    if (colState == 0) {
                        continue;
                    }
                    if (colState == 1 && !SectionFrustumCuller.intersectsRelativeBox(
                            inflatedFrustumPlanes,
                            winBaseX + (nlx << 4), winBaseY + (nly << 4), winBaseZ + (nlz << 4), 16.0f)) {
                        continue;
                    }
                }

                if (nSlot >= 0 && nSlot < bound) {
                    if (slotEmittedStamp[nSlot] != stamp && outCount < outSlots.length) {
                        outCount = emitSlotWithContinuations(
                                arena, bound, nSlot, stamp, maskFarLod, outSlots, outCount);
                    }
                    short nVis = arena.visibilityMask(nSlot);
                    if (nVis == SectionVisibilityBuilder.NONE_VISIBLE) {
                        visitedFaceMask[nIdx] = (byte) (BIT_QUEUED | ALL_FACES_MASK);
                        continue;
                    }
                    visitedFaceMask[nIdx] = (byte) (BIT_QUEUED | (nVis == SectionVisibilityBuilder.ALL_VISIBLE
                            ? ALL_FACES_MASK : nEntryBit));
                } else {
                    visitedFaceMask[nIdx] = (byte) (BIT_QUEUED | ALL_FACES_MASK);
                }
                bfsQueue[tail++] = (nly << 12) | (nlz << 6) | nlx;
            }
        }

        // Far-field & Clipmap LOD >= 1 merge over dense activePrimarySlots[0..residentCount].
        // Underground solid-roof cameras keep cave occlusion strictly active during rapid 90-deg turns;
        // open-surface/sky cameras relax near surface pruning during rapid turns (zero edge holes).
        boolean fastRotateSurfaceBypass = !cameraUnderSolidRoof
                && view.angularVelocityDegPerSec() > FAST_ROTATION_BYPASS_DEG_PER_SEC;
        int minExclusiveChebXz = fastRotateSurfaceBypass ? -1 : effectiveBfsDist;
        if (outCount < outSlots.length
                && (fastRotateSurfaceBypass || effectiveMaxFrustumDist > effectiveBfsDist || !maskFarLod)) {
            outCount = emitFrustumBatch(
                    arena, bound, inflatedFrustumPlanes, camX, camY, camZ,
                    camSecX, camSecY, camSecZ, minExclusiveChebXz, effectiveMaxFrustumDist,
                    fastRotateSurfaceBypass, stamp, maskFarLod, outSlots, outCount);
        }
        return outCount;
    }

    private static int chooseWindowMinY(int camSecY, int resMinY, int resMaxY) {
        if (resMaxY < resMinY) {
            return camSecY - (WINDOW_DIM_Y / 2);
        }
        int span = resMaxY - resMinY + 1;
        if (span <= WINDOW_DIM_Y) {
            return resMinY;
        }
        int ideal = camSecY - (WINDOW_DIM_Y / 2);
        return Math.clamp(ideal, resMinY, resMaxY - WINDOW_DIM_Y + 1);
    }

    private boolean isCameraUnderSolidRoof(VmaRegionArena arena, int camLy, int maxLy) {
        int baseXz = WINDOW_RADIUS_XZ * WINDOW_DIM_XZ + WINDOW_RADIUS_XZ;
        for (int ly = Math.max(0, camLy + 1); ly <= maxLy; ly++) {
            int cell = slotWindow[ly * WINDOW_SLICE_XZ + baseXz];
            if (cell == CELL_OPAQUE_EMPTY
                    || (cell >= 0 && arena.visibilityMask(cell) == SectionVisibilityBuilder.NONE_VISIBLE)) {
                return true;
            }
        }
        return false;
    }

    private void refreshSlotWindow(VmaRegionArena arena, int winMinX, int winMinY, int winMinZ) {
        long ver = arena.mutationVersion();
        if (arena == cachedArena) {
            int dx = winMinX - cachedWinMinX;
            int dy = winMinY - cachedWinMinY;
            int dz = winMinZ - cachedWinMinZ;
            boolean samePos = dx == 0 && dy == 0 && dz == 0;
            if (samePos && ver == cachedMutationVersion) {
                return;
            }
            if (samePos && arena.applyMutationDeltasToWindow(
                    cachedMutationVersion, winMinX, winMinY, winMinZ, WINDOW_DIM_XZ, WINDOW_DIM_Y, slotWindow)) {
                cachedMutationVersion = ver;
                return;
            }
            if (!samePos && Math.abs(dx) <= 2 && Math.abs(dy) <= 2 && Math.abs(dz) <= 2) {
                if (ver == cachedMutationVersion
                        || arena.applyMutationDeltasToWindow(
                                cachedMutationVersion, cachedWinMinX, cachedWinMinY, cachedWinMinZ,
                                WINDOW_DIM_XZ, WINDOW_DIM_Y, slotWindow)) {
                    shiftAndRefreshBoundary(arena, winMinX, winMinY, winMinZ, dx, dy, dz);
                    cachedMutationVersion = ver;
                    cachedWinMinX = winMinX;
                    cachedWinMinY = winMinY;
                    cachedWinMinZ = winMinZ;
                    return;
                }
            }
        }
        Arrays.fill(slotWindow, CELL_AIR);
        int activeCount = arena.activePrimaryCount();
        int[] activeSlots = arena.activePrimarySlotsArray();
        long[] activePacked = arena.activePrimaryPackedPosLodArray();
        for (int i = 0; i < activeCount; i++) {
            long packed = activePacked[i];
            int lx = VmaRegionArena.unpackPackedX(packed) - winMinX;
            int ly = VmaRegionArena.unpackPackedY(packed) - winMinY;
            int lz = VmaRegionArena.unpackPackedZ(packed) - winMinZ;
            if ((lx | ly | lz) >= 0 && lx < WINDOW_DIM_XZ && ly < WINDOW_DIM_Y && lz < WINDOW_DIM_XZ) {
                slotWindow[ly * WINDOW_SLICE_XZ + lz * WINDOW_DIM_XZ + lx] = activeSlots[i];
            }
        }
        if (arena.opaqueEmptyCount() > 0) {
            arena.stampOpaqueEmptyIntoWindow(
                    winMinX, winMinY, winMinZ, WINDOW_DIM_XZ, WINDOW_DIM_Y, slotWindow, CELL_OPAQUE_EMPTY);
        }
        cachedArena = arena;
        cachedMutationVersion = ver;
        cachedWinMinX = winMinX;
        cachedWinMinY = winMinY;
        cachedWinMinZ = winMinZ;
    }

    private void shiftAndRefreshBoundary(
            VmaRegionArena arena, int winMinX, int winMinY, int winMinZ, int dx, int dy, int dz) {
        boolean hasOpaqueEmpty = arena.opaqueEmptyCount() > 0;
        int resMinY = arena.minResidentY();
        int resMaxY = arena.maxResidentY();
        int yStart = dy >= 0 ? 0 : WINDOW_DIM_Y - 1, yEnd = dy >= 0 ? WINDOW_DIM_Y : -1, yStep = dy >= 0 ? 1 : -1;
        int zStart = dz >= 0 ? 0 : WINDOW_DIM_XZ - 1, zEnd = dz >= 0 ? WINDOW_DIM_XZ : -1, zStep = dz >= 0 ? 1 : -1;
        int copyXStart = dx >= 0 ? 0 : -dx;
        int copyXLen = WINDOW_DIM_XZ - Math.abs(dx);
        int srcXStart = copyXStart + dx;
        for (int ly = yStart; ly != yEnd; ly += yStep) {
            int oldLy = ly + dy, dstYOff = ly * WINDOW_SLICE_XZ, srcYOff = oldLy * WINDOW_SLICE_XZ;
            boolean yIn = oldLy >= 0 && oldLy < WINDOW_DIM_Y;
            int sy = winMinY + ly;
            boolean yHasContent = hasOpaqueEmpty || (sy >= resMinY && sy <= resMaxY);
            if (dx == 0 && yIn) {
                int copyZStart = dz >= 0 ? 0 : -dz;
                int copyZLen = WINDOW_DIM_XZ - Math.abs(dz);
                if (copyZLen > 0) {
                    System.arraycopy(slotWindow, srcYOff + (copyZStart + dz) * WINDOW_DIM_XZ,
                            slotWindow, dstYOff + copyZStart * WINDOW_DIM_XZ, copyZLen * WINDOW_DIM_XZ);
                }
                int freshZ0 = dz >= 0 ? copyZLen : 0;
                int freshZ1 = dz >= 0 ? WINDOW_DIM_XZ : -dz;
                for (int lz = freshZ0; lz < freshZ1; lz++) {
                    int dstZOff = dstYOff + lz * WINDOW_DIM_XZ;
                    if (!yHasContent) {
                        Arrays.fill(slotWindow, dstZOff, dstZOff + WINDOW_DIM_XZ, CELL_AIR);
                    } else {
                        fillFreshRow(arena, hasOpaqueEmpty, winMinX, sy, winMinZ + lz, dstZOff, 0, WINDOW_DIM_XZ);
                    }
                }
                continue;
            }
            for (int lz = zStart; lz != zEnd; lz += zStep) {
                int oldLz = lz + dz, dstZOff = dstYOff + lz * WINDOW_DIM_XZ, srcZOff = srcYOff + oldLz * WINDOW_DIM_XZ;
                if (yIn && oldLz >= 0 && oldLz < WINDOW_DIM_XZ) {
                    if (copyXLen > 0) {
                        System.arraycopy(slotWindow, srcZOff + srcXStart, slotWindow, dstZOff + copyXStart, copyXLen);
                    }
                    int freshX0 = dx >= 0 ? copyXLen : 0;
                    int freshX1 = dx >= 0 ? WINDOW_DIM_XZ : -dx;
                    if (!yHasContent) {
                        Arrays.fill(slotWindow, dstZOff + freshX0, dstZOff + freshX1, CELL_AIR);
                    } else {
                        fillFreshRow(arena, hasOpaqueEmpty, winMinX, sy, winMinZ + lz, dstZOff, freshX0, freshX1);
                    }
                } else if (!yHasContent) {
                    Arrays.fill(slotWindow, dstZOff, dstZOff + WINDOW_DIM_XZ, CELL_AIR);
                } else {
                    fillFreshRow(arena, hasOpaqueEmpty, winMinX, sy, winMinZ + lz, dstZOff, 0, WINDOW_DIM_XZ);
                }
            }
        }
    }

    private void fillFreshRow(
            VmaRegionArena arena, boolean hasOpaqueEmpty, int winMinX, int sy, int sz,
            int dstZOff, int lxStart, int lxEnd) {
        for (int lx = lxStart; lx < lxEnd; lx++) {
            int sx = winMinX + lx;
            int slot = arena.findSectionSlot(sx, sy, sz);
            if (slot < 0 && hasOpaqueEmpty
                    && arena.emptySectionVisibilityMask(sx, sy, sz) == SectionVisibilityBuilder.NONE_VISIBLE) {
                slot = CELL_OPAQUE_EMPTY;
            }
            slotWindow[dstZOff + lx] = slot;
        }
    }

    private static boolean canSeeThroughAnyFace(short visMask, int enteredFacesMask, int outDir) {
        int mask = visMask & 0x7FFF;
        int[] row = PAIR_VIS_BIT[outDir];
        for (int f = 0; f < 6; f++) {
            if ((enteredFacesMask & (1 << f)) != 0 && (f == outDir || (mask & row[f]) != 0)) return true;
        }
        return false;
    }

    private int emitImmediateNeighborsWindow(
            VmaRegionArena arena, int bound, int camLy, int stamp, boolean maskFarLod, int[] outSlots, int outCount) {
        for (int pass = 0; pass < 2 && outCount < outSlots.length; pass++) {
            for (int dy = -1; dy <= 1 && outCount < outSlots.length; dy++) {
                int nly = camLy + dy;
                if (nly < 0 || nly >= WINDOW_DIM_Y) continue;
                for (int dz = -1; dz <= 1 && outCount < outSlots.length; dz++) {
                    for (int dx = -1; dx <= 1 && outCount < outSlots.length; dx++) {
                        int manh = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
                        if ((pass == 0 && manh != 1) || (pass == 1 && manh <= 1)) continue;
                        int slot = slotWindow[nly * WINDOW_SLICE_XZ + (WINDOW_RADIUS_XZ + dz) * WINDOW_DIM_XZ + (WINDOW_RADIUS_XZ + dx)];
                        if (slot >= 0 && slot < bound && slotEmittedStamp[slot] != stamp) {
                            outCount = emitSlotWithContinuations(arena, bound, slot, stamp, maskFarLod, outSlots, outCount);
                        }
                    }
                }
            }
        }
        return outCount;
    }

    private int emitImmediateNeighbors(
            VmaRegionArena arena, int bound, int camSecX, int camSecY, int camSecZ,
            int stamp, boolean maskFarLod, int[] outSlots, int outCount) {
        for (int pass = 0; pass < 2 && outCount < outSlots.length; pass++) {
            for (int dy = -1; dy <= 1 && outCount < outSlots.length; dy++) {
                for (int dz = -1; dz <= 1 && outCount < outSlots.length; dz++) {
                    for (int dx = -1; dx <= 1 && outCount < outSlots.length; dx++) {
                        int manh = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
                        if ((pass == 0 && manh != 1) || (pass == 1 && manh <= 1)) continue;
                        int slot = arena.findSectionSlot(camSecX + dx, camSecY + dy, camSecZ + dz);
                        if (slot >= 0 && slot < bound && slotEmittedStamp[slot] != stamp) {
                            outCount = emitSlotWithContinuations(arena, bound, slot, stamp, maskFarLod, outSlots, outCount);
                        }
                    }
                }
            }
        }
        return outCount;
    }

    private int emitFrustumBatch(
            VmaRegionArena arena, int bound, float[] frustumPlanes,
            double camX, double camY, double camZ,
            int camSecX, int camSecY, int camSecZ,
            int minExclusiveChebXz, int maxInclusiveChebXz, boolean fastRotateSurfaceOnly,
            int stamp, boolean maskFarLod, int[] outSlots, int outCount) {
        boolean hasContinuations = arena.hasAnyContinuations();
        int batchCount = 0;
        int activeCount = arena.activePrimaryCount();
        int[] activeSlots = arena.activePrimarySlotsArray();
        long[] activePacked = arena.activePrimaryPackedPosLodArray();
        float camFracX = (float) (camX - ((long) camSecX << 4));
        float camFracY = (float) (camY - ((long) camSecY << 4));
        float camFracZ = (float) (camZ - ((long) camSecZ << 4));
        for (int i = 0; i < activeCount && outCount < outSlots.length; i++) {
            long packed = activePacked[i];
            int lod = VmaRegionArena.unpackPackedLod(packed);
            if (maskFarLod && lod > 0) continue;
            int sx = VmaRegionArena.unpackPackedX(packed);
            int sz = VmaRegionArena.unpackPackedZ(packed);
            int chebXz = Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ));
            if (chebXz > maxInclusiveChebXz) continue;
            if (lod == 0 && chebXz <= minExclusiveChebXz) continue;
            int slot = activeSlots[i];
            if (chebXz <= WINDOW_RADIUS_XZ && slotEmittedStamp[slot] == stamp) continue;
            int sy = VmaRegionArena.unpackPackedY(packed);
            if (lod == 0 && fastRotateSurfaceOnly && sy < camSecY - 2) continue;
            farBatchMinX[batchCount] = ((sx - camSecX) << 4) - camFracX;
            farBatchMinY[batchCount] = ((sy - camSecY) << 4) - camFracY;
            farBatchMinZ[batchCount] = ((sz - camSecZ) << 4) - camFracZ;
            farBatchSlots[batchCount] = slot;
            batchCount++;
            if (batchCount == FAR_CULL_BATCH_SIZE) {
                outCount = flushFarBatch(arena, bound, frustumPlanes, batchCount, stamp, hasContinuations, outSlots, outCount);
                batchCount = 0;
            }
        }
        if (batchCount > 0 && outCount < outSlots.length) {
            outCount = flushFarBatch(arena, bound, frustumPlanes, batchCount, stamp, hasContinuations, outSlots, outCount);
        }
        return outCount;
    }

    private int flushFarBatch(
            VmaRegionArena arena, int bound, float[] frustumPlanes, int batchCount,
            int stamp, boolean hasContinuations, int[] outSlots, int outCount) {
        int newOutCount = SectionFrustumCuller.filterIntersectingBatch(
                frustumPlanes, farBatchMinX, farBatchMinY, farBatchMinZ, farBatchSlots, batchCount, outSlots, outCount);
        if (!hasContinuations) {
            return newOutCount;
        }
        int cursor = newOutCount;
        for (int i = outCount; i < newOutCount; i++) {
            int slot = outSlots[i];
            for (int cs : arena.continuationSlots(slot)) {
                if (cs >= 0 && cs < bound && slotEmittedStamp[cs] != stamp && cursor < outSlots.length) {
                    slotEmittedStamp[cs] = stamp;
                    outSlots[cursor++] = cs;
                }
            }
        }
        return cursor;
    }

    private void computeColumnFrustumStates(
            float[] planes, int minLx, int maxLx, int minLz, int maxLz,
            float winBaseX, float winBaseZ, float minY, float maxY) {
        for (int lz = minLz; lz <= maxLz; lz++) {
            float minZ = winBaseZ + (lz << 4), maxZ = minZ + 16.0f;
            int rowBase = lz * WINDOW_DIM_XZ;
            for (int lx = minLx; lx <= maxLx; lx++) {
                float minX = winBaseX + (lx << 4), maxX = minX + 16.0f;
                byte state = 2; // 2=fully inside all 6 planes, 1=straddling, 0=fully outside
                for (int p = 0; p < 6; p++) {
                    int b = p << 2;
                    float nx = planes[b], ny = planes[b + 1], nz = planes[b + 2], d = planes[b + 3];
                    float px = nx >= 0.0f ? maxX : minX, py = ny >= 0.0f ? maxY : minY, pz = nz >= 0.0f ? maxZ : minZ;
                    if (Math.fma(nx, px, Math.fma(ny, py, Math.fma(nz, pz, d))) < 0.0f) {
                        state = 0;
                        break;
                    }
                    float qx = nx >= 0.0f ? minX : maxX, qy = ny >= 0.0f ? minY : maxY, qz = nz >= 0.0f ? minZ : maxZ;
                    if (Math.fma(nx, qx, Math.fma(ny, qy, Math.fma(nz, qz, d))) < 0.0f) {
                        state = 1;
                    }
                }
                colFrustumState[rowBase + lx] = state;
            }
        }
    }

    private int emitSlotWithContinuations(
            VmaRegionArena arena, int bound, int slot, int stamp, boolean maskFarLod, int[] outSlots, int outCount) {
        if (outCount >= outSlots.length || (maskFarLod && arena.sectionLod(slot) > 0)) {
            return outCount;
        }
        slotEmittedStamp[slot] = stamp;
        outSlots[outCount++] = slot;
        for (int cs : arena.continuationSlots(slot)) {
            if (cs >= 0 && cs < bound && slotEmittedStamp[cs] != stamp && outCount < outSlots.length) {
                slotEmittedStamp[cs] = stamp;
                outSlots[outCount++] = cs;
            }
        }
        return outCount;
    }

    private static boolean intersectsRelativeAabb(
            float[] planes, float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        for (int i = 0; i < 6; i++) {
            int b = i << 2;
            float nx = planes[b], ny = planes[b + 1], nz = planes[b + 2], d = planes[b + 3];
            float px = nx >= 0.0f ? maxX : minX;
            float py = ny >= 0.0f ? maxY : minY;
            float pz = nz >= 0.0f ? maxZ : minZ;
            if (nx * px + ny * py + nz * pz + d < 0.0f) {
                return false;
            }
        }
        return true;
    }

    private static void inflateFrustumPlanes(float[] src, float[] dst, float inflationMeters) {
        for (int i = 0; i < 6; i++) {
            int base = i << 2;
            float nx = src[base], ny = src[base + 1], nz = src[base + 2], d = src[base + 3];
            float lenSq = nx * nx + ny * ny + nz * nz;
            float bias = lenSq > 1e-12f ? inflationMeters * (float) Math.sqrt(lenSq) : 0.0f;
            dst[base] = nx;
            dst[base + 1] = ny;
            dst[base + 2] = nz;
            dst[base + 3] = d + bias;
        }
    }

    private static boolean isBacktrackingTowardCamera(
            int outDir, int sx, int sy, int sz, int camSecX, int camSecY, int camSecZ) {
        return switch (outDir) {
            case 0 -> sx < camSecX;
            case 1 -> sx > camSecX;
            case 2 -> sy < camSecY;
            case 3 -> sy > camSecY;
            case 4 -> sz < camSecZ;
            case 5 -> sz > camSecZ;
            default -> false;
        };
    }

    private void ensureSlotCapacity(int bound) {
        if (bound <= slotEmittedStamp.length) {
            return;
        }
        int newCap = Math.min(PrimId.ABI_MAX_OWNER_SLOTS, Math.max(bound, slotEmittedStamp.length * 2));
        slotEmittedStamp = Arrays.copyOf(slotEmittedStamp, newCap);
    }

    private int nextStamp() {
        int next = ++currentStamp;
        if (next == 0) {
            Arrays.fill(slotEmittedStamp, 0);
            currentStamp = 1;
            next = 1;
        }
        return next;
    }
}
