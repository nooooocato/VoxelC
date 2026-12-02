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
    private static final int AIR_TABLE_CAPACITY = 262_144;
    private static final int AIR_TABLE_MASK = AIR_TABLE_CAPACITY - 1;
    private static final int AIR_LOAD_LIMIT = (AIR_TABLE_CAPACITY * 3) / 4;

    // Canonical QuadDirection order: 0=EAST(+X), 1=WEST(-X), 2=UP(+Y), 3=DOWN(-Y), 4=SOUTH(+Z), 5=NORTH(-Z)
    private static final int[] DX = {1, -1, 0, 0, 0, 0};
    private static final int[] DY = {0, 0, 1, -1, 0, 0};
    private static final int[] DZ = {0, 0, 0, 0, 1, -1};

    private final int[] queueX = new int[MAX_QUEUE_CAPACITY];
    private final int[] queueY = new int[MAX_QUEUE_CAPACITY];
    private final int[] queueZ = new int[MAX_QUEUE_CAPACITY];
    private final byte[] queueEntryFace = new byte[MAX_QUEUE_CAPACITY];
    private final byte[] queueDirMask = new byte[MAX_QUEUE_CAPACITY];

    private final int[] slotEmittedStamp = new int[PrimId.MAX_RESIDENT_SECTIONS];
    private final int[] slotVisitedStamp = new int[PrimId.MAX_RESIDENT_SECTIONS];
    private final byte[] slotVisitedFaces = new byte[PrimId.MAX_RESIDENT_SECTIONS];

    private final long[] airTableKeys = new long[AIR_TABLE_CAPACITY];
    private final int[] airTableStamps = new int[AIR_TABLE_CAPACITY];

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
        Objects.requireNonNull(arena, "arena");
        Objects.requireNonNull(frustumPlanes, "frustumPlanes");
        Objects.requireNonNull(outSlots, "outSlots");

        int bound = arena.activeSectionSlotBound();
        if (bound <= 0 || arena.residentCount() <= 0 || outSlots.length == 0) {
            return 0;
        }

        int stamp = nextStamp();
        int camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        int camSecY = Math.floorDiv((int) Math.floor(camY), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);

        int effectiveBfsDist = Math.clamp(bfsMaxDistance, 1, MAX_BFS_DISTANCE);
        int effectiveMaxFrustumDist = Math.max(effectiveBfsDist, maxFrustumDistance);
        int resMinY = arena.minResidentY();
        int resMaxY = arena.maxResidentY();
        int minBfsY = Math.max(camSecY - effectiveBfsDist, Math.min(camSecY, resMinY - 1));
        int maxBfsY = Math.min(camSecY + effectiveBfsDist, Math.max(camSecY, resMaxY + 1));

        int outCount = 0;
        boolean acceptMissing = missingVisitor != null;

        // 1. Unconditionally emit camera's own section first, then dist <= 1 neighbors (zero near-camera holes).
        int camSlot = arena.findSectionSlot(camSecX, camSecY, camSecZ);
        if (camSlot >= 0 && camSlot < bound) {
            slotEmittedStamp[camSlot] = stamp;
            outSlots[outCount++] = camSlot;
            slotVisitedStamp[camSlot] = stamp;
            slotVisitedFaces[camSlot] = 0x3F;
        } else {
            markAirVisited(packCoord(camSecX, camSecY, camSecZ), stamp, 0);
            if (acceptMissing) {
                acceptMissing = missingVisitor.onMissingSection(camSecX, camSecY, camSecZ);
            }
        }

        outCount = emitImmediateNeighbors(arena, bound, camSecX, camSecY, camSecZ, stamp, outSlots, outCount);

        // 2. Seed synchronous BFS from camera section (entryFace = -1 allows all 6 outgoing directions).
        int head = 0;
        int tail = 0;
        int airVisitedCount = camSlot >= 0 ? 0 : 1;

        queueX[tail] = camSecX;
        queueY[tail] = camSecY;
        queueZ[tail] = camSecZ;
        queueEntryFace[tail] = -1;
        queueDirMask[tail] = 0;
        tail++;

        while (head < tail) {
            int sx = queueX[head];
            int sy = queueY[head];
            int sz = queueZ[head];
            int entryFace = queueEntryFace[head];
            int dirMask = queueDirMask[head] & 0xFF;
            head++;

            int slot = arena.findSectionSlot(sx, sy, sz);
            short visMask = (slot >= 0 && slot < bound)
                    ? arena.visibilityMask(slot)
                    : SectionVisibilityBuilder.ALL_VISIBLE;

            for (int outDir = 0; outDir < 6; outDir++) {
                // Standard cave-graph non-backtracking rule.
                if ((dirMask & (1 << (outDir ^ 1))) != 0) {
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
                byte nDirMask = (byte) (dirMask | (1 << outDir));
                int nSlot = arena.findSectionSlot(nx, ny, nz);

                if (nSlot >= 0 && nSlot < bound) {
                    if (slotEmittedStamp[nSlot] != stamp && outCount < outSlots.length) {
                        slotEmittedStamp[nSlot] = stamp;
                        outSlots[outCount++] = nSlot;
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
                            queueDirMask[tail] = nDirMask;
                            tail++;
                        } else if ((slotVisitedFaces[nSlot] & nEntryBit) == 0) {
                            slotVisitedFaces[nSlot] |= (byte) nEntryBit;
                            queueX[tail] = nx;
                            queueY[tail] = ny;
                            queueZ[tail] = nz;
                            queueEntryFace[tail] = (byte) nEntryFace;
                            queueDirMask[tail] = nDirMask;
                            tail++;
                        }
                    }
                } else if (tail < MAX_QUEUE_CAPACITY && airVisitedCount < AIR_LOAD_LIMIT) {
                    long packed = packCoord(nx, ny, nz);
                    if (markAirVisited(packed, stamp, airVisitedCount)) {
                        airVisitedCount++;
                        if (acceptMissing) {
                            acceptMissing = missingVisitor.onMissingSection(nx, ny, nz);
                        }
                        queueX[tail] = nx;
                        queueY[tail] = ny;
                        queueZ[tail] = nz;
                        queueEntryFace[tail] = (byte) nEntryFace;
                        queueDirMask[tail] = nDirMask;
                        tail++;
                    }
                }
            }
        }

        // 3. Far-field / LOD bypass: resident sections beyond bfsMaxDistance merge via frustum culling.
        if (effectiveMaxFrustumDist > effectiveBfsDist && outCount < outSlots.length) {
            for (int slot = 0; slot < bound && outCount < outSlots.length; slot++) {
                if (slotEmittedStamp[slot] == stamp || !arena.isActive(slot)) {
                    continue;
                }
                int sx = arena.sectionX(slot);
                int sz = arena.sectionZ(slot);
                int chebXz = Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ));
                if (chebXz <= effectiveBfsDist || chebXz > effectiveMaxFrustumDist) {
                    continue;
                }
                int sy = arena.sectionY(slot);
                if (SectionFrustumCuller.intersectsSection(frustumPlanes, sx, sy, sz, camX, camY, camZ)) {
                    slotEmittedStamp[slot] = stamp;
                    outSlots[outCount++] = slot;
                }
            }
        }

        return outCount;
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
                slotEmittedStamp[slot] = stamp;
                outSlots[outCount++] = slot;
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
                        slotEmittedStamp[slot] = stamp;
                        outSlots[outCount++] = slot;
                    }
                }
            }
        }
        return outCount;
    }

    private boolean markAirVisited(long packedCoord, int stamp, int currentCount) {
        if (currentCount >= AIR_LOAD_LIMIT) {
            return false;
        }
        int idx = mixHash(packedCoord) & AIR_TABLE_MASK;
        while (true) {
            if (airTableStamps[idx] != stamp) {
                airTableStamps[idx] = stamp;
                airTableKeys[idx] = packedCoord;
                return true;
            }
            if (airTableKeys[idx] == packedCoord) {
                return false;
            }
            idx = (idx + 1) & AIR_TABLE_MASK;
        }
    }

    private int nextStamp() {
        int next = ++currentStamp;
        if (next == 0) {
            Arrays.fill(slotEmittedStamp, 0);
            Arrays.fill(slotVisitedStamp, 0);
            Arrays.fill(airTableStamps, 0);
            currentStamp = 1;
            next = 1;
        }
        return next;
    }

    private static long packCoord(int sx, int sy, int sz) {
        return (((long) sx & 0x3FFFFFL) << 42)
                | (((long) sz & 0x3FFFFFL) << 20)
                | ((long) sy & 0xFFFFFL);
    }

    private static int mixHash(long k) {
        k ^= (k >>> 33);
        k *= 0xff51afd7ed558ccdL;
        k ^= (k >>> 33);
        k *= 0xc4ceb9fe1a85ec53L;
        k ^= (k >>> 33);
        return (int) k;
    }
}
