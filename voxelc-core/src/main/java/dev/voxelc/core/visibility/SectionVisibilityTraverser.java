package dev.voxelc.core.visibility;

import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;

import java.util.Arrays;
import java.util.Objects;

/**
 * Zero-allocation synchronous front-to-back CPU BFS section visibility traverser (FR-4.2).
 *
 * <p>Traverses near-field sections (up to {@code bfsMaxDistance <= 32}) from the camera's exact
 * current-frame section using 15-bit {@link SectionVisibilityBuilder} masks, non-backtracking
 * cave-graph rules, and {@link SectionFrustumCuller}. Far-field / future LOD sections beyond
 * {@code bfsMaxDistance} bypass 16x16x16 cave BFS and merge directly into {@code outSlots} via
 * frustum culling + GPU Two-Phase Hi-Z.
 *
 * <p>All queues and visited tables are pre-allocated and indexed by sparse {@code sectionSlot}
 * or 64-bit packed coordinates, guaranteeing zero per-frame GC and unbounded world coordinates.
 */
public final class SectionVisibilityTraverser {

    /** Maximum radius (in sections) for 16^3 cave-graph BFS before far/LOD bypass takes over. */
    public static final int MAX_BFS_DISTANCE = 32;

    /**
     * Optional zero-allocation callback invoked in front-to-back BFS order when traversal visits a
     * frustum-visible section coordinate that is absent from {@link VmaRegionArena}.
     */
    @FunctionalInterface
    public interface MissingSectionVisitor {
        /**
         * Notifies the caller of an absent section coordinate.
         *
         * @return {@code true} to continue receiving absent coordinates this frame, or {@code false}
         * once the caller's per-frame recovery budget is exhausted
         */
        boolean onMissingSection(int sx, int sy, int sz);
    }

    private static final int MAX_QUEUE_CAPACITY = 131_072;
    private static final int FAR_CULL_BATCH_SIZE = 64;
    private static final int GRID_DIM = 2 * MAX_BFS_DISTANCE + 1; // 65
    private static final int GRID_SLICE = GRID_DIM * GRID_DIM;    // 4,225
    private static final int AIR_BITSET_WORDS = (GRID_SLICE * GRID_DIM + 63) >>> 6; // 4,292 longs (~33.5 KB)

    // Canonical QuadDirection order: 0=EAST(+X), 1=WEST(-X), 2=UP(+Y), 3=DOWN(-Y), 4=SOUTH(+Z), 5=NORTH(-Z)
    private static final int[] DX = {1, -1, 0, 0, 0, 0};
    private static final int[] DY = {0, 0, 1, -1, 0, 0};
    private static final int[] DZ = {0, 0, 0, 0, 1, -1};

    private final int[] queueX = new int[MAX_QUEUE_CAPACITY];
    private final int[] queueY = new int[MAX_QUEUE_CAPACITY];
    private final int[] queueZ = new int[MAX_QUEUE_CAPACITY];
    private final byte[] queueEntryFace = new byte[MAX_QUEUE_CAPACITY];

    private int[] slotEmittedStamp = new int[PrimId.MAX_RESIDENT_SECTIONS];
    private int[] slotVisitedStamp = new int[PrimId.MAX_RESIDENT_SECTIONS];
    private byte[] slotVisitedFaces = new byte[PrimId.MAX_RESIDENT_SECTIONS];

    /** Camera-centered 65×65×65 3D bitset (~33.5 KB, L1/L2 resident) for zero-hash air deduplication. */
    private final long[] airVisitedBits = new long[AIR_BITSET_WORDS];

    /** Zero-allocation SoA scratch buffers for explicit SIMD batch frustum culling of far/LOD sections. */
    private final float[] farBatchMinX = new float[FAR_CULL_BATCH_SIZE];
    private final float[] farBatchMinY = new float[FAR_CULL_BATCH_SIZE];
    private final float[] farBatchMinZ = new float[FAR_CULL_BATCH_SIZE];
    private final int[] farBatchSlots = new int[FAR_CULL_BATCH_SIZE];

    private int currentStamp;

    /**
     * Traverses visible resident sections synchronously from the camera's current position and
     * writes front-to-back ordered slot indices into {@code outSlots}.
     *
     * @param arena              resident section arena with 15-bit visibility masks
     * @param frustumPlanes      24-float camera-relative frustum planes
     * @param camX               camera world X in blocks
     * @param camY               camera world Y in blocks
     * @param camZ               camera world Z in blocks
     * @param bfsMaxDistance     near-field cave BFS radius in sections (clamped to {@code [1, 32]})
     * @param maxFrustumDistance maximum frustum radius in sections (sections beyond {@code bfsMaxDistance} bypass BFS)
     * @param outSlots           destination slot array (length {@code >= 1})
     * @return number of resident section slots written into {@code outSlots}
     */
    public int traverse(
            VmaRegionArena arena,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            int bfsMaxDistance,
            int maxFrustumDistance,
            int[] outSlots
    ) {
        return traverse(arena, frustumPlanes, camX, camY, camZ, bfsMaxDistance, maxFrustumDistance, outSlots, null);
    }

    /**
     * Traverses visible resident sections synchronously from the camera's current position, writes
     * front-to-back ordered slot indices into {@code outSlots}, and optionally reports absent
     * frustum-visible coordinates in front-to-back order to {@code missingVisitor}.
     */
    public int traverse(
            VmaRegionArena arena,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            int bfsMaxDistance,
            int maxFrustumDistance,
            int[] outSlots,
            MissingSectionVisitor missingVisitor
    ) {
        return traverse(
                arena, frustumPlanes, camX, camY, camZ,
                bfsMaxDistance, maxFrustumDistance, outSlots, missingVisitor, false);
    }

    /**
     * Traverses visible resident sections synchronously from the camera's current position.
     *
     * <p>When {@code bypassCaveCulling} is {@code true} (e.g. camera inside a solid opaque block),
     * 15-bit cave-graph occlusion is bypassed and all in-frustum resident sections within
     * {@code maxFrustumDistance} are emitted via explicit SIMD batch frustum culling so underground
     * cave networks remain completely visible without affecting normal-mode performance.
     */
    public int traverse(
            VmaRegionArena arena,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            int bfsMaxDistance,
            int maxFrustumDistance,
            int[] outSlots,
            MissingSectionVisitor missingVisitor,
            boolean bypassCaveCulling
    ) {
        Objects.requireNonNull(arena, "arena");
        Objects.requireNonNull(frustumPlanes, "frustumPlanes");
        Objects.requireNonNull(outSlots, "outSlots");

        int bound = arena.activeSectionSlotBound();
        if (bound <= 0 || arena.residentCount() <= 0 || outSlots.length == 0) {
            return 0;
        }
        ensureSlotCapacity(bound);

        int stamp = nextStamp();
        int camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        int camSecY = Math.floorDiv((int) Math.floor(camY), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);

        int effectiveBfsDist = Math.clamp(bfsMaxDistance, 1, MAX_BFS_DISTANCE);
        int effectiveMaxFrustumDist = Math.max(effectiveBfsDist, maxFrustumDistance);
        int outCount = 0;

        if (bypassCaveCulling) {
            int camSlot = arena.findSectionSlot(camSecX, camSecY, camSecZ);
            if (camSlot >= 0 && camSlot < bound) {
                outCount = emitSlotWithContinuations(arena, bound, camSlot, stamp, outSlots, outCount);
            }
            outCount = emitImmediateNeighbors(arena, bound, camSecX, camSecY, camSecZ, stamp, outSlots, outCount);
            return emitFrustumBatch(
                    arena, bound, frustumPlanes, camX, camY, camZ,
                    camSecX, camSecZ, -1, effectiveMaxFrustumDist, stamp, outSlots, outCount);
        }
        int resMinY = arena.minResidentY();
        int resMaxY = arena.maxResidentY();
        int minBfsY = Math.max(camSecY - effectiveBfsDist, Math.min(camSecY, resMinY - 1));
        int maxBfsY = Math.min(camSecY + effectiveBfsDist, Math.max(camSecY, resMaxY + 1));

        // Clear only the active Y-slice of the camera-centered 3D air bitset (~7-10 KB typical).
        int minLy = Math.max(0, minBfsY - camSecY + MAX_BFS_DISTANCE);
        int maxLy = Math.min(GRID_DIM - 1, maxBfsY - camSecY + MAX_BFS_DISTANCE);
        int clearStartWord = (minLy * GRID_SLICE) >>> 6;
        int clearEndWord = Math.min(AIR_BITSET_WORDS, (((maxLy + 1) * GRID_SLICE) + 63) >>> 6);
        Arrays.fill(airVisitedBits, clearStartWord, clearEndWord, 0L);

        int outCountLocal = outCount;
        boolean acceptMissing = missingVisitor != null;

        // 1. Unconditionally emit camera's own section first, then dist <= 1 neighbors (zero near-camera holes).
        int camSlot = arena.findSectionSlot(camSecX, camSecY, camSecZ);
        if (camSlot >= 0 && camSlot < bound) {
            outCountLocal = emitSlotWithContinuations(arena, bound, camSlot, stamp, outSlots, outCountLocal);
            slotVisitedStamp[camSlot] = stamp;
            slotVisitedFaces[camSlot] = 0x3F;
        } else {
            markAirVisited(camSecX, camSecY, camSecZ, camSecX, camSecY, camSecZ);
            if (acceptMissing) {
                acceptMissing = missingVisitor.onMissingSection(camSecX, camSecY, camSecZ);
            }
        }

        outCount = emitImmediateNeighbors(arena, bound, camSecX, camSecY, camSecZ, stamp, outSlots, outCountLocal);

        // 2. Seed synchronous BFS from camera section (entryFace = -1 allows all 6 outgoing directions).
        int head = 0;
        int tail = 0;

        queueX[tail] = camSecX;
        queueY[tail] = camSecY;
        queueZ[tail] = camSecZ;
        queueEntryFace[tail] = -1;
        tail++;

        while (head < tail) {
            int sx = queueX[head];
            int sy = queueY[head];
            int sz = queueZ[head];
            int entryFace = queueEntryFace[head];
            head++;

            int slot = arena.findSectionSlot(sx, sy, sz);
            short visMask = (slot >= 0 && slot < bound)
                    ? arena.visibilityMask(slot)
                    : SectionVisibilityBuilder.ALL_VISIBLE;

            for (int outDir = 0; outDir < 6; outDir++) {
                // Path-independent octant monotonicity (Sodium/Vanilla ray-monotonicity theorem):
                // never step back toward the camera along an axis already displaced from the camera.
                if (isBacktrackingTowardCamera(outDir, sx, sy, sz, camSecX, camSecY, camSecZ)) {
                    continue;
                }
                if (entryFace >= 0 && !SectionVisibilityBuilder.canSeeThrough(visMask, entryFace, outDir)) {
                    continue;
                }

                int nx = sx + DX[outDir];
                int ny = sy + DY[outDir];
                int nz = sz + DZ[outDir];
                int chebXz = Math.max(Math.abs(nx - camSecX), Math.abs(nz - camSecZ));
                if (chebXz > effectiveBfsDist || ny < minBfsY || ny > maxBfsY) {
                    continue;
                }

                int cheb3d = Math.max(chebXz, Math.abs(ny - camSecY));
                if (cheb3d > 1 && !SectionFrustumCuller.intersectsSection(
                        frustumPlanes, nx, ny, nz, camX, camY, camZ)) {
                    continue;
                }

                int nEntryFace = outDir ^ 1;
                int nEntryBit = 1 << nEntryFace;
                int nSlot = arena.findSectionSlot(nx, ny, nz);

                if (nSlot >= 0 && nSlot < bound) {
                    if (slotEmittedStamp[nSlot] != stamp && outCount < outSlots.length) {
                        outCount = emitSlotWithContinuations(arena, bound, nSlot, stamp, outSlots, outCount);
                    }
                    if (tail < MAX_QUEUE_CAPACITY) {
                        if (slotVisitedStamp[nSlot] != stamp) {
                            slotVisitedStamp[nSlot] = stamp;
                            slotVisitedFaces[nSlot] =
                                    arena.visibilityMask(nSlot) == SectionVisibilityBuilder.ALL_VISIBLE
                                            ? (byte) 0x3F
                                            : (byte) nEntryBit;
                            queueX[tail] = nx;
                            queueY[tail] = ny;
                            queueZ[tail] = nz;
                            queueEntryFace[tail] = (byte) nEntryFace;
                            tail++;
                        } else if ((slotVisitedFaces[nSlot] & nEntryBit) == 0) {
                            slotVisitedFaces[nSlot] |= (byte) nEntryBit;
                            queueX[tail] = nx;
                            queueY[tail] = ny;
                            queueZ[tail] = nz;
                            queueEntryFace[tail] = (byte) nEntryFace;
                            tail++;
                        }
                    }
                } else if (tail < MAX_QUEUE_CAPACITY
                        && markAirVisited(nx, ny, nz, camSecX, camSecY, camSecZ)) {
                    int emptyVisMask = arena.emptySectionVisibilityMask(nx, ny, nz);
                    if (emptyVisMask == SectionVisibilityBuilder.NONE_VISIBLE) {
                        // Buried 0-quad solid stone occluder: blocks cave sightline with zero GPU slot.
                        continue;
                    }
                    if (acceptMissing && emptyVisMask < 0) {
                        acceptMissing = missingVisitor.onMissingSection(nx, ny, nz);
                    }
                    queueX[tail] = nx;
                    queueY[tail] = ny;
                    queueZ[tail] = nz;
                    queueEntryFace[tail] = (byte) nEntryFace;
                    tail++;
                }
            }
        }

        // 3. Far-field / LOD bypass: resident sections beyond bfsMaxDistance merge via SIMD batch frustum culling.
        if (effectiveMaxFrustumDist > effectiveBfsDist && outCount < outSlots.length) {
            outCount = emitFrustumBatch(
                    arena, bound, frustumPlanes, camX, camY, camZ,
                    camSecX, camSecZ, effectiveBfsDist, effectiveMaxFrustumDist, stamp, outSlots, outCount);
        }

        return outCount;
    }

    private int emitFrustumBatch(
            VmaRegionArena arena,
            int bound,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            int camSecX,
            int camSecZ,
            int minExclusiveChebXz,
            int maxInclusiveChebXz,
            int stamp,
            int[] outSlots,
            int outCount
    ) {
        int batchCount = 0;
        for (int slot = 0; slot < bound && outCount < outSlots.length; slot++) {
            if (slotEmittedStamp[slot] == stamp || !arena.isActive(slot)) {
                continue;
            }
            int sx = arena.sectionX(slot);
            int sz = arena.sectionZ(slot);
            int chebXz = Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ));
            if (chebXz <= minExclusiveChebXz || chebXz > maxInclusiveChebXz) {
                continue;
            }
            int sy = arena.sectionY(slot);
            farBatchMinX[batchCount] = (float) ((sx << 4) - camX);
            farBatchMinY[batchCount] = (float) ((sy << 4) - camY);
            farBatchMinZ[batchCount] = (float) ((sz << 4) - camZ);
            farBatchSlots[batchCount] = slot;
            batchCount++;
            if (batchCount == FAR_CULL_BATCH_SIZE) {
                outCount = flushFarBatch(frustumPlanes, batchCount, stamp, outSlots, outCount);
                batchCount = 0;
            }
        }
        if (batchCount > 0 && outCount < outSlots.length) {
            outCount = flushFarBatch(frustumPlanes, batchCount, stamp, outSlots, outCount);
        }
        return outCount;
    }

    private int flushFarBatch(
            float[] frustumPlanes,
            int batchCount,
            int stamp,
            int[] outSlots,
            int outCount
    ) {
        int newOutCount = SectionFrustumCuller.filterIntersectingBatch(
                frustumPlanes, farBatchMinX, farBatchMinY, farBatchMinZ, farBatchSlots, batchCount, outSlots, outCount);
        for (int i = outCount; i < newOutCount; i++) {
            slotEmittedStamp[outSlots[i]] = stamp;
        }
        return newOutCount;
    }

    private int emitImmediateNeighbors(
            VmaRegionArena arena,
            int bound,
            int camSecX,
            int camSecY,
            int camSecZ,
            int stamp,
            int[] outSlots,
            int outCount
    ) {
        // Face-adjacent (Manhattan distance 1) first, then edge/corner (Manhattan distance 2..3).
        for (int dir = 0; dir < 6 && outCount < outSlots.length; dir++) {
            int slot = arena.findSectionSlot(camSecX + DX[dir], camSecY + DY[dir], camSecZ + DZ[dir]);
            if (slot >= 0 && slot < bound && slotEmittedStamp[slot] != stamp) {
                outCount = emitSlotWithContinuations(arena, bound, slot, stamp, outSlots, outCount);
            }
        }
        for (int dy = -1; dy <= 1 && outCount < outSlots.length; dy++) {
            for (int dz = -1; dz <= 1 && outCount < outSlots.length; dz++) {
                for (int dx = -1; dx <= 1 && outCount < outSlots.length; dx++) {
                    if (Math.abs(dx) + Math.abs(dy) + Math.abs(dz) <= 1) {
                        continue;
                    }
                    int slot = arena.findSectionSlot(camSecX + dx, camSecY + dy, camSecZ + dz);
                    if (slot >= 0 && slot < bound && slotEmittedStamp[slot] != stamp) {
                        outCount = emitSlotWithContinuations(arena, bound, slot, stamp, outSlots, outCount);
                    }
                }
            }
        }
        return outCount;
    }

    private int emitSlotWithContinuations(
            VmaRegionArena arena, int bound, int slot, int stamp, int[] outSlots, int outCount) {
        if (outCount >= outSlots.length) {
            return outCount;
        }
        slotEmittedStamp[slot] = stamp;
        outSlots[outCount++] = slot;
        int[] cont = arena.continuationSlots(slot);
        for (int cs : cont) {
            if (cs >= 0 && cs < bound && slotEmittedStamp[cs] != stamp && outCount < outSlots.length) {
                slotEmittedStamp[cs] = stamp;
                outSlots[outCount++] = cs;
            }
        }
        return outCount;
    }

    private static boolean isBacktrackingTowardCamera(
            int outDir, int sx, int sy, int sz, int camSecX, int camSecY, int camSecZ) {
        return switch (outDir) {
            case 0 -> sx < camSecX; // EAST (+X) forbidden when strictly WEST of camera
            case 1 -> sx > camSecX; // WEST (-X) forbidden when strictly EAST of camera
            case 2 -> sy < camSecY; // UP   (+Y) forbidden when strictly BELOW camera
            case 3 -> sy > camSecY; // DOWN (-Y) forbidden when strictly ABOVE camera
            case 4 -> sz < camSecZ; // SOUTH(+Z) forbidden when strictly NORTH of camera
            case 5 -> sz > camSecZ; // NORTH(-Z) forbidden when strictly SOUTH of camera
            default -> false;
        };
    }

    private boolean markAirVisited(int nx, int ny, int nz, int camSecX, int camSecY, int camSecZ) {
        int lx = nx - camSecX + MAX_BFS_DISTANCE;
        int ly = ny - camSecY + MAX_BFS_DISTANCE;
        int lz = nz - camSecZ + MAX_BFS_DISTANCE;
        if ((lx | ly | lz) < 0 || lx >= GRID_DIM || ly >= GRID_DIM || lz >= GRID_DIM) {
            return false;
        }
        int bitIdx = ly * GRID_SLICE + lz * GRID_DIM + lx;
        int word = bitIdx >>> 6;
        long mask = 1L << (bitIdx & 63);
        if ((airVisitedBits[word] & mask) != 0L) {
            return false;
        }
        airVisitedBits[word] |= mask;
        return true;
    }

    private void ensureSlotCapacity(int bound) {
        if (bound <= slotEmittedStamp.length) {
            return;
        }
        int newCap = Math.min(PrimId.ABI_MAX_OWNER_SLOTS, Math.max(bound, slotEmittedStamp.length * 2));
        slotEmittedStamp = Arrays.copyOf(slotEmittedStamp, newCap);
        slotVisitedStamp = Arrays.copyOf(slotVisitedStamp, newCap);
        slotVisitedFaces = Arrays.copyOf(slotVisitedFaces, newCap);
    }

    private int nextStamp() {
        int next = ++currentStamp;
        if (next == 0) {
            Arrays.fill(slotEmittedStamp, 0);
            Arrays.fill(slotVisitedStamp, 0);
            currentStamp = 1;
            next = 1;
        }
        return next;
    }
}
