package dev.voxelc.core.visibility;

import dev.voxelc.core.arena.ArenaRegionBuckets;
import dev.voxelc.core.arena.ArenaTierKeys;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.util.Arrays;
import java.util.Objects;

/**
 * Zero-allocation synchronous front-to-back CPU BFS section visibility traverser backed by an
 * overflow-proof {@code 37×24×37} ({@code 32,856}-cell) camera-local dense L1/L2 window.
 *
 * <p>Uses strictly three reusable local arrays:
 *
 * <ul>
 *   <li>{@code byte[32856] visitedFaceMask} ({@code ~32 KB}, L1d-resident): 6-bit entered-face
 *       accumulation + single-enqueue flag;
 *   <li>{@code int[32856] slotWindow} ({@code ~128 KB}, L2-resident): incrementally refreshed
 *       camera-local slot cache eliminating global hash probes inside BFS;
 *   <li>{@code int[32856] bfsQueue} ({@code ~128 KB}, L2-resident): single-enqueue packed cell
 *       index queue (mathematically impossible to overflow because non-backtracking Manhattan BFS
 *       reaches every cell strictly at level {@code d = |dx|+|dy|+|dz|}).
 * </ul>
 */
public final class SectionVisibilityTraverser {

    /**
     * Horizontal radius of the camera-local dense BFS window ({@code 18} chunks = {@code 288 m}).
     */
    public static final int WINDOW_RADIUS_XZ = 18;

    /** Horizontal dimension of the camera-local dense BFS window ({@code 2 * 18 + 1 = 37}). */
    public static final int WINDOW_DIM_XZ = 2 * WINDOW_RADIUS_XZ + 1;

    /**
     * Vertical dimension of the camera-local dense BFS window ({@code 24} sections = full Overworld
     * height).
     */
    public static final int WINDOW_DIM_Y = 24;

    /**
     * Slice size ({@code 37 * 37 = 1,369}) and total cell count ({@code 37 * 24 * 37 = 32,856}).
     */
    public static final int WINDOW_SLICE_XZ = WINDOW_DIM_XZ * WINDOW_DIM_XZ;

    public static final int WINDOW_CELLS = WINDOW_SLICE_XZ * WINDOW_DIM_Y;

    /**
     * Maximum Chebyshev section radius for conservative under-roof portal BFS ({@code r <= 8},
     * {@code 128 m}).
     */
    public static final int MAX_UNDER_ROOF_BFS_RADIUS = 8;

    /** Maximum radius (in sections) of the camera-local dense window. */
    public static final int MAX_BFS_DISTANCE = WINDOW_RADIUS_XZ;

    /**
     * Frustum plane outward inflation (in meters) guarding against single-frame rotational edge
     * holes.
     */
    public static final float BFS_FRUSTUM_INFLATION_METERS = 16.0f;

    private static final int CELL_AIR = -1;
    private static final int CELL_OPAQUE_EMPTY = -2;
    private static final int BIT_IN_QUEUE = 0x40;
    private static final int BIT_SEEN = 0x80;
    private static final int ALL_FACES_MASK = 0x3F;

    // Canonical QuadDirection order: 0=EAST(+X), 1=WEST(-X), 2=UP(+Y), 3=DOWN(-Y), 4=SOUTH(+Z),
    // 5=NORTH(-Z)
    private static final int[] DX = {1, -1, 0, 0, 0, 0};
    private static final int[] DY = {0, 0, 1, -1, 0, 0};
    private static final int[] DZ = {0, 0, 0, 0, 1, -1};
    private static final int[] D_IDX = {
        1, -1, WINDOW_SLICE_XZ, -WINDOW_SLICE_XZ, WINDOW_DIM_XZ, -WINDOW_DIM_XZ
    };

    /**
     * Precomputed 15-bit visibility pair bitmask for {@code (entryFace, outDir)} lookup in 2 ops.
     */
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
    private final float[] inflatedFrustumPlanes =
            new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
    private final float[][] foldedPlanesByShift =
            new float[PackedNodeKey.MAX_NODE_SHIFT + 1][SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
    private final float[][] scaledPlanesByShift =
            new float[PackedNodeKey.MAX_NODE_SHIFT + 1][SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
    private final float[][] planeDByPlaneAndClass = new float[6][PackedNodeKey.MAX_NODE_SHIFT + 1];
    private final float[] foldedFrustumPlanes = foldedPlanesByShift[0];
    private final float[] scaledShift0Lod0Planes = scaledPlanesByShift[0];
    private final float[] scaledShift0Lod1Planes = scaledPlanesByShift[1];

    // Cached slotWindow anchor for incremental camera-step refresh.
    private VmaRegionArena cachedArena;
    private long cachedMutationVersion = Long.MIN_VALUE;
    private int cachedWinMinX = Integer.MIN_VALUE;
    private int cachedWinMinY = Integer.MIN_VALUE;
    private int cachedWinMinZ = Integer.MIN_VALUE;
    private int currentStamp;

    /**
     * @return byte footprint of the three camera-local {@code 37×24×37} BFS working-set arrays.
     */
    public int localWindowWorkingSetBytes() {
        return visitedFaceMask.length
                + slotWindow.length * Integer.BYTES
                + bfsQueue.length * Integer.BYTES;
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
        inflateFrustumPlanes(
                view.frustumPlanes(), inflatedFrustumPlanes, BFS_FRUSTUM_INFLATION_METERS);
        foldBoxExtentAndSkirtIntoPlanes(inflatedFrustumPlanes, foldedPlanesByShift[0], 16.0f, 0.0f);
        foldBoxExtentAndSkirtIntoPlanes(inflatedFrustumPlanes, foldedPlanesByShift[1], 16.0f, 4.0f);
        for (int s = 2; s <= PackedNodeKey.MAX_NODE_SHIFT; s++) {
            foldBoxExtentAndSkirtIntoPlanes(
                    inflatedFrustumPlanes,
                    foldedPlanesByShift[s],
                    (float) (16 << s),
                    (float) (2 << s));
        }
        RenderDebugFilter renderFilter = view.renderFilter();

        int stamp = nextStamp();
        int camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        int camSecY = Math.floorDiv((int) Math.floor(camY), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);

        int effectiveBfsDist = Math.clamp(view.bfsMaxDistance(), 1, WINDOW_RADIUS_XZ);
        int effectiveMaxFrustumDist = Math.max(effectiveBfsDist, view.maxFrustumDistance());
        int outCount = 0;

        if (view.bypassCaveCulling()
                || (!view.cameraUnderSolidRoofHint()
                        && !isCameraUnderSolidRoofDirect(
                                arena, bound, camSecX, camSecY, camSecZ))) {
            int camSlot = arena.findSectionSlot(camSecX, camSecY, camSecZ);
            if (camSlot >= 0 && camSlot < bound) {
                outCount =
                        emitSlotWithContinuations(
                                arena, bound, camSlot, stamp, renderFilter, outSlots, outCount);
            }
            outCount =
                    emitImmediateNeighbors(
                            arena,
                            bound,
                            camSecX,
                            camSecY,
                            camSecZ,
                            stamp,
                            renderFilter,
                            outSlots,
                            outCount);
            return emitFrustumBatch(
                    arena,
                    bound,
                    inflatedFrustumPlanes,
                    camX,
                    camY,
                    camZ,
                    camSecX,
                    camSecY,
                    camSecZ,
                    -1,
                    effectiveMaxFrustumDist,
                    stamp,
                    renderFilter,
                    outSlots,
                    outCount);
        }

        int resMinY = arena.minResidentY();
        int resMaxY = arena.maxResidentY();
        int winMinX = camSecX - WINDOW_RADIUS_XZ;
        int winMinZ = camSecZ - WINDOW_RADIUS_XZ;
        int winMinY = chooseWindowMinY(camSecY, resMinY, resMaxY);
        int winMaxY = winMinY + WINDOW_DIM_Y - 1;
        refreshSlotWindow(arena, winMinX, winMinY, winMinZ);

        int camLy = camSecY - winMinY;
        boolean cameraUnderSolidRoof =
                camLy >= 0
                        && camLy < WINDOW_DIM_Y
                        && (view.cameraUnderSolidRoofHint()
                                || isCameraUnderSolidRoof(arena, camLy));

        if (!cameraUnderSolidRoof) {
            if (camLy >= 0 && camLy < WINDOW_DIM_Y) {
                int camIdx =
                        camLy * WINDOW_SLICE_XZ
                                + WINDOW_RADIUS_XZ * WINDOW_DIM_XZ
                                + WINDOW_RADIUS_XZ;
                int camSlot = slotWindow[camIdx];
                if (camSlot >= 0 && camSlot < bound) {
                    outCount =
                            emitSlotWithContinuations(
                                    arena, bound, camSlot, stamp, renderFilter, outSlots, outCount);
                }
                outCount =
                        emitImmediateNeighborsWindow(
                                arena, bound, camLy, stamp, renderFilter, outSlots, outCount);
            } else {
                outCount =
                        emitImmediateNeighbors(
                                arena,
                                bound,
                                camSecX,
                                camSecY,
                                camSecZ,
                                stamp,
                                renderFilter,
                                outSlots,
                                outCount);
            }
            return emitFrustumBatch(
                    arena,
                    bound,
                    inflatedFrustumPlanes,
                    camX,
                    camY,
                    camZ,
                    camSecX,
                    camSecY,
                    camSecZ,
                    -1,
                    effectiveMaxFrustumDist,
                    stamp,
                    renderFilter,
                    outSlots,
                    outCount);
        }

        int bfsRadius = Math.min(MAX_UNDER_ROOF_BFS_RADIUS, effectiveBfsDist);
        outCount =
                runUnderRoofPortalBfs(
                        arena,
                        bound,
                        winMinX,
                        winMinY,
                        winMinZ,
                        winMaxY,
                        camSecX,
                        camSecY,
                        camSecZ,
                        camLy,
                        resMinY,
                        resMaxY,
                        bfsRadius,
                        camX,
                        camY,
                        camZ,
                        stamp,
                        renderFilter,
                        outSlots,
                        outCount);

        if (outCount < outSlots.length && effectiveMaxFrustumDist > bfsRadius) {
            outCount =
                    emitFrustumBatch(
                            arena,
                            bound,
                            inflatedFrustumPlanes,
                            camX,
                            camY,
                            camZ,
                            camSecX,
                            camSecY,
                            camSecZ,
                            bfsRadius,
                            effectiveMaxFrustumDist,
                            stamp,
                            renderFilter,
                            outSlots,
                            outCount);
        }
        return outCount;
    }

    /**
     * Strictly conservative non-monotonic {@code (section, enteredFace)} portal BFS gated on {@code
     * cameraUnderSolidRoof} ({@code r <= 8}), handling arbitrary U/S-bend cave geometry.
     */
    private int runUnderRoofPortalBfs(
            VmaRegionArena arena,
            int bound,
            int winMinX,
            int winMinY,
            int winMinZ,
            int winMaxY,
            int camSecX,
            int camSecY,
            int camSecZ,
            int camLy,
            int resMinY,
            int resMaxY,
            int bfsRadius,
            double camX,
            double camY,
            double camZ,
            int stamp,
            RenderDebugFilter renderFilter,
            int[] outSlots,
            int outCount) {
        int minLx = WINDOW_RADIUS_XZ - bfsRadius;
        int maxLx = WINDOW_RADIUS_XZ + bfsRadius;
        int minLz = WINDOW_RADIUS_XZ - bfsRadius;
        int maxLz = WINDOW_RADIUS_XZ + bfsRadius;
        int minLy = Math.max(0, resMinY - winMinY);
        int maxLy = Math.min(WINDOW_DIM_Y - 1, Math.max(camSecY, resMaxY) - winMinY);
        int camRefY = Math.clamp(camSecY, winMinY, winMaxY);
        Arrays.fill(
                visitedFaceMask, minLy * WINDOW_SLICE_XZ, (maxLy + 1) * WINDOW_SLICE_XZ, (byte) 0);

        float winBaseX = (float) ((winMinX << 4) - camX);
        float winBaseY = (float) ((winMinY << 4) - camY);
        float winBaseZ = (float) ((winMinZ << 4) - camZ);
        computeColumnFrustumStates(
                inflatedFrustumPlanes,
                minLx,
                maxLx,
                minLz,
                maxLz,
                winBaseX,
                winBaseZ,
                winBaseY + (minLy << 4),
                winBaseY + ((maxLy + 1) << 4));

        int camIdx = camLy * WINDOW_SLICE_XZ + WINDOW_RADIUS_XZ * WINDOW_DIM_XZ + WINDOW_RADIUS_XZ;
        int camSlot = slotWindow[camIdx];
        if (camSlot >= 0 && camSlot < bound) {
            outCount =
                    emitSlotWithContinuations(
                            arena, bound, camSlot, stamp, renderFilter, outSlots, outCount);
        }
        outCount =
                emitImmediateNeighborsWindow(
                        arena, bound, camLy, stamp, renderFilter, outSlots, outCount);

        int head = 0;
        int tail = 0;
        visitedFaceMask[camIdx] = (byte) (BIT_SEEN | BIT_IN_QUEUE | ALL_FACES_MASK);
        bfsQueue[tail++] = (camLy << 12) | (WINDOW_RADIUS_XZ << 6) | WINDOW_RADIUS_XZ;

        short[] visMasks = arena.visibilityMasksArray();
        while (head < tail) {
            int packedCoord = bfsQueue[head++];
            int lx = packedCoord & 0x3F;
            int lz = (packedCoord >> 6) & 0x3F;
            int ly = packedCoord >> 12;
            int idx = ly * WINDOW_SLICE_XZ + lz * WINDOW_DIM_XZ + lx;

            int rawMask = visitedFaceMask[idx] & 0xFF;
            visitedFaceMask[idx] = (byte) (rawMask & ~BIT_IN_QUEUE);
            int enteredFaces = rawMask & ALL_FACES_MASK;
            int slot = slotWindow[idx];
            short visMask =
                    (slot >= 0 && slot < bound)
                            ? visMasks[slot]
                            : SectionVisibilityBuilder.ALL_VISIBLE;
            boolean atCamera =
                    (winMinX + lx == camSecX && winMinY + ly == camRefY && winMinZ + lz == camSecZ);
            if (visMask == SectionVisibilityBuilder.NONE_VISIBLE && !atCamera) {
                continue;
            }
            boolean allVis =
                    (visMask == SectionVisibilityBuilder.ALL_VISIBLE)
                            || (enteredFaces == ALL_FACES_MASK);

            int outMask =
                    (lx < maxLx ? 1 : 0)
                            | (lx > minLx ? 2 : 0)
                            | (ly < maxLy ? 4 : 0)
                            | (ly > minLy ? 8 : 0)
                            | (lz < maxLz ? 16 : 0)
                            | (lz > minLz ? 32 : 0);
            while (outMask != 0) {
                int outDir = Integer.numberOfTrailingZeros(outMask);
                outMask &= outMask - 1;
                if (!allVis && !canSeeThroughAnyFace(visMask, enteredFaces, outDir)) {
                    continue;
                }
                int nlx = lx + DX[outDir], nly = ly + DY[outDir], nlz = lz + DZ[outDir];
                int nIdx = idx + D_IDX[outDir];
                int nSlot = slotWindow[nIdx];
                if (nSlot == CELL_OPAQUE_EMPTY) {
                    continue;
                }
                int nEntryBit = 1 << (outDir ^ 1);
                int prevMask = visitedFaceMask[nIdx] & 0xFF;
                if ((prevMask & BIT_SEEN) != 0) {
                    if ((prevMask & nEntryBit) == 0) {
                        int updated = prevMask | nEntryBit;
                        if ((prevMask & BIT_IN_QUEUE) == 0
                                && tail < bfsQueue.length
                                && nSlot >= 0
                                && nSlot < bound) {
                            short nVis = visMasks[nSlot];
                            if (nVis != SectionVisibilityBuilder.ALL_VISIBLE
                                    && nVis != SectionVisibilityBuilder.NONE_VISIBLE) {
                                visitedFaceMask[nIdx] = (byte) (updated | BIT_IN_QUEUE);
                                bfsQueue[tail++] = (nly << 12) | (nlz << 6) | nlx;
                                continue;
                            }
                        }
                        visitedFaceMask[nIdx] = (byte) updated;
                    }
                    continue;
                }
                int nx = winMinX + nlx, ny = winMinY + nly, nz = winMinZ + nlz;
                if (Math.max(
                                Math.max(Math.abs(nx - camSecX), Math.abs(nz - camSecZ)),
                                Math.abs(ny - camSecY))
                        > 1) {
                    byte colState = colFrustumState[nlz * WINDOW_DIM_XZ + nlx];
                    if (colState == 0
                            || (colState == 1
                                    && !intersectsFoldedBox(
                                            foldedFrustumPlanes,
                                            winBaseX + (nlx << 4),
                                            winBaseY + (nly << 4),
                                            winBaseZ + (nlz << 4)))) {
                        continue;
                    }
                }
                if (nSlot >= 0 && nSlot < bound) {
                    if (slotEmittedStamp[nSlot] != stamp && outCount < outSlots.length) {
                        outCount =
                                emitSlotWithContinuations(
                                        arena,
                                        bound,
                                        nSlot,
                                        stamp,
                                        renderFilter,
                                        outSlots,
                                        outCount);
                    }
                    short nVis = visMasks[nSlot];
                    if (nVis == SectionVisibilityBuilder.NONE_VISIBLE) {
                        visitedFaceMask[nIdx] = (byte) (BIT_SEEN | ALL_FACES_MASK);
                        continue;
                    }
                    visitedFaceMask[nIdx] =
                            (byte)
                                    (BIT_SEEN
                                            | BIT_IN_QUEUE
                                            | (nVis == SectionVisibilityBuilder.ALL_VISIBLE
                                                    ? ALL_FACES_MASK
                                                    : nEntryBit));
                } else {
                    visitedFaceMask[nIdx] = (byte) (BIT_SEEN | BIT_IN_QUEUE | ALL_FACES_MASK);
                }
                if (tail < bfsQueue.length) {
                    bfsQueue[tail++] = (nly << 12) | (nlz << 6) | nlx;
                }
            }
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

    private static boolean isCameraUnderSolidRoofDirect(
            VmaRegionArena arena, int bound, int camSecX, int camSecY, int camSecZ) {
        boolean hasOpaqueEmpty = arena.opaqueEmptyCount() > 0;
        int maxDy =
                hasOpaqueEmpty
                        ? (WINDOW_DIM_Y - 1)
                        : Math.min(WINDOW_DIM_Y - 1, arena.maxResidentY() - camSecY);
        if (maxDy < 1) {
            return false;
        }
        for (int dy = 1; dy <= maxDy; dy++) {
            int sy = camSecY + dy;
            int slot = arena.findSectionSlot(camSecX, sy, camSecZ);
            if (slot >= 0 && slot < bound) {
                if (!arena.isSlotHidden(slot)
                        && arena.visibilityMask(slot) == SectionVisibilityBuilder.NONE_VISIBLE) {
                    return true;
                }
            } else if (hasOpaqueEmpty
                    && arena.emptySectionVisibilityMask(camSecX, sy, camSecZ)
                            == SectionVisibilityBuilder.NONE_VISIBLE) {
                return true;
            }
        }
        return false;
    }

    private boolean isCameraUnderSolidRoof(VmaRegionArena arena, int camLy) {
        int baseXz = WINDOW_RADIUS_XZ * WINDOW_DIM_XZ + WINDOW_RADIUS_XZ;
        for (int ly = Math.max(0, camLy + 1); ly < WINDOW_DIM_Y; ly++) {
            int cell = slotWindow[ly * WINDOW_SLICE_XZ + baseXz];
            if (cell == CELL_OPAQUE_EMPTY
                    || (cell >= 0
                            && arena.visibilityMask(cell)
                                    == SectionVisibilityBuilder.NONE_VISIBLE)) {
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
            if (samePos
                    && arena.applyMutationDeltasToWindow(
                            cachedMutationVersion,
                            winMinX,
                            winMinY,
                            winMinZ,
                            WINDOW_DIM_XZ,
                            WINDOW_DIM_Y,
                            slotWindow)) {
                cachedMutationVersion = ver;
                return;
            }
            if (!samePos
                    && Math.abs(dx) <= 2
                    && Math.abs(dy) <= 2
                    && Math.abs(dz) <= 2
                    && (ver == cachedMutationVersion
                            || arena.applyMutationDeltasToWindow(
                                    cachedMutationVersion,
                                    cachedWinMinX,
                                    cachedWinMinY,
                                    cachedWinMinZ,
                                    WINDOW_DIM_XZ,
                                    WINDOW_DIM_Y,
                                    slotWindow))) {
                shiftAndRefreshBoundary(arena, winMinX, winMinY, winMinZ, dx, dy, dz);
                cachedMutationVersion = ver;
                cachedWinMinX = winMinX;
                cachedWinMinY = winMinY;
                cachedWinMinZ = winMinZ;
                return;
            }
        }
        Arrays.fill(slotWindow, CELL_AIR);
        int activeCount = arena.activePrimaryCount();
        int[] activeSlots = arena.activePrimarySlotsArray();
        long[] activePacked = arena.activePrimaryPackedPosLodArray();
        long[] activeNodeKeys = arena.activePrimaryNodeKeysArray();
        for (int i = 0; i < activeCount; i++) {
            if (!ArenaTierKeys.isL0Live(activeNodeKeys[i])) {
                continue;
            }
            int slot = activeSlots[i];
            if (arena.isSlotHidden(slot)) {
                continue;
            }
            long packed = activePacked[i];
            int lx = VmaRegionArena.unpackPackedX(packed) - winMinX;
            int ly = VmaRegionArena.unpackPackedY(packed) - winMinY;
            int lz = VmaRegionArena.unpackPackedZ(packed) - winMinZ;
            if ((lx | ly | lz) >= 0
                    && lx < WINDOW_DIM_XZ
                    && ly < WINDOW_DIM_Y
                    && lz < WINDOW_DIM_XZ) {
                slotWindow[ly * WINDOW_SLICE_XZ + lz * WINDOW_DIM_XZ + lx] = slot;
            }
        }
        if (arena.opaqueEmptyCount() > 0) {
            arena.stampOpaqueEmptyIntoWindow(
                    winMinX,
                    winMinY,
                    winMinZ,
                    WINDOW_DIM_XZ,
                    WINDOW_DIM_Y,
                    slotWindow,
                    CELL_OPAQUE_EMPTY);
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
        int yStart = dy >= 0 ? 0 : WINDOW_DIM_Y - 1,
                yEnd = dy >= 0 ? WINDOW_DIM_Y : -1,
                yStep = dy >= 0 ? 1 : -1;
        int zStart = dz >= 0 ? 0 : WINDOW_DIM_XZ - 1,
                zEnd = dz >= 0 ? WINDOW_DIM_XZ : -1,
                zStep = dz >= 0 ? 1 : -1;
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
                    System.arraycopy(
                            slotWindow,
                            srcYOff + (copyZStart + dz) * WINDOW_DIM_XZ,
                            slotWindow,
                            dstYOff + copyZStart * WINDOW_DIM_XZ,
                            copyZLen * WINDOW_DIM_XZ);
                }
                int freshZ0 = dz >= 0 ? copyZLen : 0;
                int freshZ1 = dz >= 0 ? WINDOW_DIM_XZ : -dz;
                for (int lz = freshZ0; lz < freshZ1; lz++) {
                    int dstZOff = dstYOff + lz * WINDOW_DIM_XZ;
                    if (!yHasContent) {
                        Arrays.fill(slotWindow, dstZOff, dstZOff + WINDOW_DIM_XZ, CELL_AIR);
                    } else {
                        fillFreshRow(
                                arena,
                                hasOpaqueEmpty,
                                winMinX,
                                sy,
                                winMinZ + lz,
                                dstZOff,
                                0,
                                WINDOW_DIM_XZ);
                    }
                }
                continue;
            }
            for (int lz = zStart; lz != zEnd; lz += zStep) {
                int oldLz = lz + dz,
                        dstZOff = dstYOff + lz * WINDOW_DIM_XZ,
                        srcZOff = srcYOff + oldLz * WINDOW_DIM_XZ;
                if (yIn && oldLz >= 0 && oldLz < WINDOW_DIM_XZ) {
                    if (copyXLen > 0) {
                        System.arraycopy(
                                slotWindow,
                                srcZOff + srcXStart,
                                slotWindow,
                                dstZOff + copyXStart,
                                copyXLen);
                    }
                    int freshX0 = dx >= 0 ? copyXLen : 0;
                    int freshX1 = dx >= 0 ? WINDOW_DIM_XZ : -dx;
                    if (!yHasContent) {
                        Arrays.fill(slotWindow, dstZOff + freshX0, dstZOff + freshX1, CELL_AIR);
                    } else {
                        fillFreshRow(
                                arena,
                                hasOpaqueEmpty,
                                winMinX,
                                sy,
                                winMinZ + lz,
                                dstZOff,
                                freshX0,
                                freshX1);
                    }
                } else if (!yHasContent) {
                    Arrays.fill(slotWindow, dstZOff, dstZOff + WINDOW_DIM_XZ, CELL_AIR);
                } else {
                    fillFreshRow(
                            arena,
                            hasOpaqueEmpty,
                            winMinX,
                            sy,
                            winMinZ + lz,
                            dstZOff,
                            0,
                            WINDOW_DIM_XZ);
                }
            }
        }
    }

    private void fillFreshRow(
            VmaRegionArena arena,
            boolean hasOpaqueEmpty,
            int winMinX,
            int sy,
            int sz,
            int dstZOff,
            int lxStart,
            int lxEnd) {
        for (int lx = lxStart; lx < lxEnd; lx++) {
            int sx = winMinX + lx;
            int slot = arena.findSectionSlot(sx, sy, sz);
            if (slot < 0
                    && hasOpaqueEmpty
                    && arena.emptySectionVisibilityMask(sx, sy, sz)
                            == SectionVisibilityBuilder.NONE_VISIBLE) {
                slot = CELL_OPAQUE_EMPTY;
            }
            slotWindow[dstZOff + lx] = slot;
        }
    }

    private static boolean canSeeThroughAnyFace(short visMask, int enteredFacesMask, int outDir) {
        int mask = visMask & 0x7FFF;
        int[] row = PAIR_VIS_BIT[outDir];
        for (int f = 0; f < 6; f++) {
            if ((enteredFacesMask & (1 << f)) != 0 && (f == outDir || (mask & row[f]) != 0))
                return true;
        }
        return false;
    }

    private int emitImmediateNeighborsWindow(
            VmaRegionArena arena,
            int bound,
            int camLy,
            int stamp,
            RenderDebugFilter renderFilter,
            int[] outSlots,
            int outCount) {
        for (int pass = 0; pass < 2 && outCount < outSlots.length; pass++) {
            for (int dy = -1; dy <= 1 && outCount < outSlots.length; dy++) {
                int nly = camLy + dy;
                if (nly < 0 || nly >= WINDOW_DIM_Y) continue;
                for (int dz = -1; dz <= 1 && outCount < outSlots.length; dz++) {
                    for (int dx = -1; dx <= 1 && outCount < outSlots.length; dx++) {
                        int manh = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
                        if ((pass == 0 && manh != 1) || (pass == 1 && manh <= 1)) continue;
                        int slot =
                                slotWindow[
                                        nly * WINDOW_SLICE_XZ
                                                + (WINDOW_RADIUS_XZ + dz) * WINDOW_DIM_XZ
                                                + (WINDOW_RADIUS_XZ + dx)];
                        if (slot >= 0 && slot < bound && slotEmittedStamp[slot] != stamp) {
                            outCount =
                                    emitSlotWithContinuations(
                                            arena,
                                            bound,
                                            slot,
                                            stamp,
                                            renderFilter,
                                            outSlots,
                                            outCount);
                        }
                    }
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
            RenderDebugFilter renderFilter,
            int[] outSlots,
            int outCount) {
        int resMinY = arena.minResidentY();
        int resMaxY = arena.maxResidentY();
        int dyStart = Math.max(-1, resMinY - camSecY);
        int dyEnd = Math.min(1, resMaxY - camSecY);
        if (dyStart > dyEnd) {
            return outCount;
        }
        for (int pass = 0; pass < 2 && outCount < outSlots.length; pass++) {
            for (int dy = dyStart; dy <= dyEnd && outCount < outSlots.length; dy++) {
                for (int dz = -1; dz <= 1 && outCount < outSlots.length; dz++) {
                    for (int dx = -1; dx <= 1 && outCount < outSlots.length; dx++) {
                        int manh = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
                        if ((pass == 0 && manh != 1) || (pass == 1 && manh <= 1)) continue;
                        int slot = arena.findSectionSlot(camSecX + dx, camSecY + dy, camSecZ + dz);
                        if (slot >= 0 && slot < bound && slotEmittedStamp[slot] != stamp) {
                            outCount =
                                    emitSlotWithContinuations(
                                            arena,
                                            bound,
                                            slot,
                                            stamp,
                                            renderFilter,
                                            outSlots,
                                            outCount);
                        }
                    }
                }
            }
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
            int camSecY,
            int camSecZ,
            int minExclusiveChebXz,
            int maxInclusiveChebXz,
            int stamp,
            RenderDebugFilter renderFilter,
            int[] outSlots,
            int outCount) {
        boolean filterAll = renderFilter.isAll();
        boolean hasContinuations = arena.hasAnyContinuations();
        int regionCount = arena.regionBucketCount();
        ArenaRegionBuckets.RegionBucket[] regions = arena.regionBucketsArray();
        float camFracX = (float) (camX - ((long) camSecX << 4));
        float camFracY = (float) (camY - ((long) camSecY << 4));
        float camFracZ = (float) (camZ - ((long) camSecZ << 4));

        // Pre-fold section extent + downward skirt + camera sub-section fraction into 6 scalar
        // planes
        // for fast per-section culling across ALL shifts (LOD 0, LOD 1 shift=0, and LOD 2..4
        // super-nodes).
        buildScaledShift0Planes(
                foldedFrustumPlanes,
                camFracX,
                camFracY,
                camFracZ,
                scaledShift0Lod0Planes,
                scaledShift0Lod1Planes);
        for (int s = 2; s <= PackedNodeKey.MAX_NODE_SHIFT; s++) {
            buildScaledFoldedPlanes(
                    foldedPlanesByShift[s], camFracX, camFracY, camFracZ, scaledPlanesByShift[s]);
        }
        for (int p = 0; p < 6; p++) {
            int dOff = (p << 2) + 3;
            float[] dRow = planeDByPlaneAndClass[p];
            dRow[0] = scaledShift0Lod0Planes[dOff];
            dRow[1] = scaledShift0Lod1Planes[dOff];
            for (int s = 2; s <= PackedNodeKey.MAX_NODE_SHIFT; s++) {
                dRow[s] = scaledPlanesByShift[s][dOff];
            }
        }

        int emittedRadiusXz = minExclusiveChebXz >= 0 ? WINDOW_RADIUS_XZ : (outCount == 0 ? -1 : 1);
        int outLimit = outSlots.length;
        // Hoist the 6 inflated frustum planes once for register-resident coarse region culling.
        float p0x = frustumPlanes[0],
                p0y = frustumPlanes[1],
                p0z = frustumPlanes[2],
                p0d = frustumPlanes[3];
        float p1x = frustumPlanes[4],
                p1y = frustumPlanes[5],
                p1z = frustumPlanes[6],
                p1d = frustumPlanes[7];
        float p2x = frustumPlanes[8],
                p2y = frustumPlanes[9],
                p2z = frustumPlanes[10],
                p2d = frustumPlanes[11];
        float p3x = frustumPlanes[12],
                p3y = frustumPlanes[13],
                p3z = frustumPlanes[14],
                p3d = frustumPlanes[15];
        float p4x = frustumPlanes[16],
                p4y = frustumPlanes[17],
                p4z = frustumPlanes[18],
                p4d = frustumPlanes[19];
        float p5x = frustumPlanes[20],
                p5y = frustumPlanes[21],
                p5z = frustumPlanes[22],
                p5d = frustumPlanes[23];
        for (int r = 0; r < regionCount && outCount < outLimit; r++) {
            ArenaRegionBuckets.RegionBucket bucket = regions[r];
            int count = bucket.count;
            if (count <= 0) continue;

            int regMinSx = bucket.minOriginSx;
            int regMaxSx = bucket.maxEndSx - 1;
            int regMinSz = bucket.minOriginSz;
            int regMaxSz = bucket.maxEndSz - 1;
            int nearestDx =
                    camSecX < regMinSx
                            ? (regMinSx - camSecX)
                            : (camSecX > regMaxSx ? (camSecX - regMaxSx) : 0);
            int nearestDz =
                    camSecZ < regMinSz
                            ? (regMinSz - camSecZ)
                            : (camSecZ > regMaxSz ? (camSecZ - regMaxSz) : 0);
            int nearestCheb = Math.max(nearestDx, nearestDz);
            if (nearestCheb > maxInclusiveChebXz) continue;

            float rMinX = ((regMinSx - camSecX) << 4) - camFracX;
            float rMaxX = ((regMaxSx + 1 - camSecX) << 4) - camFracX;
            float rMinY =
                    ((bucket.minSy - camSecY) << 4)
                            - camFracY
                            - (bucket.maxNodeShift > 0
                                    ? (2.0f * (1 << bucket.maxNodeShift))
                                    : 4.0f);
            float rMaxY = ((bucket.maxEndSy - camSecY) << 4) - camFracY;
            float rMinZ = ((regMinSz - camSecZ) << 4) - camFracZ;
            float rMaxZ = ((regMaxSz + 1 - camSecZ) << 4) - camFracZ;
            int straddleMask =
                    classifyRelativeAabbMask(
                            p0x, p0y, p0z, p0d, p1x, p1y, p1z, p1d, p2x, p2y, p2z, p2d, p3x, p3y,
                            p3z, p3d, p4x, p4y, p4z, p4d, p5x, p5y, p5z, p5d, rMinX, rMinY, rMinZ,
                            rMaxX, rMaxY, rMaxZ);
            if (straddleMask < 0) continue; // ~75-80% of 128c horizon skipped in 1 check!

            boolean fullyInside = (straddleMask == 0);
            boolean regOutsideEmitted = nearestCheb > emittedRadiusXz;
            int farthestDx = Math.max(Math.abs(regMinSx - camSecX), Math.abs(regMaxSx - camSecX));
            int farthestDz = Math.max(Math.abs(regMinSz - camSecZ), Math.abs(regMaxSz - camSecZ));
            boolean regFullyInRange = Math.max(farthestDx, farthestDz) <= maxInclusiveChebXz;
            boolean bucketHasContinuations = hasContinuations && bucket.continuationOwnerCount > 0;
            if (fullyInside
                    && regOutsideEmitted
                    && regFullyInRange
                    && filterAll
                    && !bucketHasContinuations) {
                int copyLen = Math.min(count, outLimit - outCount);
                System.arraycopy(bucket.slots, 0, outSlots, outCount, copyLen);
                outCount += copyLen;
                continue;
            }
            if (!fullyInside
                    && regOutsideEmitted
                    && regFullyInRange
                    && filterAll
                    && !bucketHasContinuations
                    && minExclusiveChebXz < 0) {
                if (bucket.maxNodeShift == 0) {
                    outCount =
                            emitStraddlingShift0Bucket(
                                    bucket.slots,
                                    bucket.packedPosLod,
                                    count,
                                    bucket.lod0Count,
                                    straddleMask,
                                    camSecX,
                                    camSecY,
                                    camSecZ,
                                    scaledShift0Lod0Planes,
                                    scaledShift0Lod1Planes,
                                    outSlots,
                                    outCount,
                                    outLimit);
                } else {
                    outCount =
                            emitStraddlingMixedShiftBucket(
                                    bucket.slots,
                                    bucket.packedPosLod,
                                    bucket.nodeKeys,
                                    count,
                                    straddleMask,
                                    camSecX,
                                    camSecY,
                                    camSecZ,
                                    scaledShift0Lod0Planes,
                                    planeDByPlaneAndClass,
                                    outSlots,
                                    outCount,
                                    outLimit);
                }
                continue;
            }
            outCount =
                    emitGeneralBucket(
                            arena,
                            bucket,
                            count,
                            bound,
                            camSecX,
                            camSecY,
                            camSecZ,
                            minExclusiveChebXz,
                            maxInclusiveChebXz,
                            emittedRadiusXz,
                            straddleMask,
                            regOutsideEmitted,
                            regFullyInRange,
                            filterAll,
                            bucketHasContinuations,
                            stamp,
                            renderFilter,
                            outSlots,
                            outCount,
                            outLimit);
        }
        return outCount;
    }

    private static void buildScaledShift0Planes(
            float[] fp,
            float camFracX,
            float camFracY,
            float camFracZ,
            float[] outLod0,
            float[] outLod1) {
        for (int p = 0; p < 6; p++) {
            int b = p << 2;
            float nx = fp[b], ny = fp[b + 1], nz = fp[b + 2];
            float c = fp[b + 3] - nx * camFracX - ny * camFracY - nz * camFracZ;
            outLod0[b] = nx * 16.0f;
            outLod0[b + 1] = ny * 16.0f;
            outLod0[b + 2] = nz * 16.0f;
            outLod0[b + 3] = c;
            outLod1[b] = nx * 16.0f;
            outLod1[b + 1] = ny * 16.0f;
            outLod1[b + 2] = nz * 16.0f;
            outLod1[b + 3] = c + (ny < 0.0f ? -ny * 4.0f : 0.0f);
        }
    }

    private static int emitStraddlingShift0Bucket(
            int[] bSlots,
            long[] bPacked,
            int count,
            int lod0Count,
            int straddleMask,
            int camSecX,
            int camSecY,
            int camSecZ,
            float[] p0,
            float[] p1,
            int[] outSlots,
            int outCount,
            int outLimit) {
        int remMask = straddleMask & (straddleMask - 1);
        if (remMask == 0) {
            return emitStraddlingShift0SinglePlane(
                    bSlots,
                    bPacked,
                    count,
                    lod0Count,
                    Integer.numberOfTrailingZeros(straddleMask),
                    camSecX,
                    camSecY,
                    camSecZ,
                    p0,
                    p1,
                    outSlots,
                    outCount,
                    outLimit);
        }
        if ((remMask & (remMask - 1)) == 0) {
            return emitStraddlingShift0TwoPlanes(
                    bSlots,
                    bPacked,
                    count,
                    lod0Count,
                    Integer.numberOfTrailingZeros(straddleMask),
                    Integer.numberOfTrailingZeros(remMask),
                    camSecX,
                    camSecY,
                    camSecZ,
                    p0,
                    p1,
                    outSlots,
                    outCount,
                    outLimit);
        }
        int remMask2 = remMask & (remMask - 1);
        if ((remMask2 & (remMask2 - 1)) == 0 && (lod0Count == 0 || lod0Count == count)) {
            int bA = Integer.numberOfTrailingZeros(straddleMask) << 2;
            int bB = Integer.numberOfTrailingZeros(remMask) << 2;
            int bC = Integer.numberOfTrailingZeros(remMask2) << 2;
            float[] ps = lod0Count == 0 ? p1 : p0;
            float nAx = ps[bA], nAy = ps[bA + 1], nAz = ps[bA + 2], dA = ps[bA + 3];
            float nBx = ps[bB], nBy = ps[bB + 1], nBz = ps[bB + 2], dB = ps[bB + 3];
            float nCx = ps[bC], nCy = ps[bC + 1], nCz = ps[bC + 2], dC = ps[bC + 3];
            for (int i = 0; i < count && outCount < outLimit; i++) {
                long packed = bPacked[i];
                float fx = (float) (VmaRegionArena.unpackPackedX(packed) - camSecX);
                float fy = (float) (VmaRegionArena.unpackPackedY(packed) - camSecY);
                float fz = (float) (VmaRegionArena.unpackPackedZ(packed) - camSecZ);
                if (Math.fma(nAx, fx, Math.fma(nAy, fy, Math.fma(nAz, fz, dA))) >= 0.0f
                        && Math.fma(nBx, fx, Math.fma(nBy, fy, Math.fma(nBz, fz, dB))) >= 0.0f
                        && Math.fma(nCx, fx, Math.fma(nCy, fy, Math.fma(nCz, fz, dC))) >= 0.0f) {
                    outSlots[outCount++] = bSlots[i];
                }
            }
            return outCount;
        }
        // 3+ straddling planes (rare): p0 and p1 share identical normals; only d0..d5 differ by the
        // 4m LOD1 skirt.
        float n0x = p0[0], n0y = p0[1], n0z = p0[2], d00 = p0[3], d10 = p1[3];
        float n1x = p0[4], n1y = p0[5], n1z = p0[6], d01 = p0[7], d11 = p1[7];
        float n2x = p0[8], n2y = p0[9], n2z = p0[10], d02 = p0[11], d12 = p1[11];
        float n3x = p0[12], n3y = p0[13], n3z = p0[14], d03 = p0[15], d13 = p1[15];
        float n4x = p0[16], n4y = p0[17], n4z = p0[18], d04 = p0[19], d14 = p1[19];
        float n5x = p0[20], n5y = p0[21], n5z = p0[22], d05 = p0[23], d15 = p1[23];
        if (lod0Count == 0 || lod0Count == count) {
            float d0 = lod0Count == 0 ? d10 : d00,
                    d1 = lod0Count == 0 ? d11 : d01,
                    d2 = lod0Count == 0 ? d12 : d02;
            float d3 = lod0Count == 0 ? d13 : d03,
                    d4 = lod0Count == 0 ? d14 : d04,
                    d5 = lod0Count == 0 ? d15 : d05;
            for (int i = 0; i < count && outCount < outLimit; i++) {
                long packed = bPacked[i];
                float fx = (float) (VmaRegionArena.unpackPackedX(packed) - camSecX);
                float fy = (float) (VmaRegionArena.unpackPackedY(packed) - camSecY);
                float fz = (float) (VmaRegionArena.unpackPackedZ(packed) - camSecZ);
                if (Math.fma(n0x, fx, Math.fma(n0y, fy, Math.fma(n0z, fz, d0))) >= 0.0f
                        && Math.fma(n1x, fx, Math.fma(n1y, fy, Math.fma(n1z, fz, d1))) >= 0.0f
                        && Math.fma(n2x, fx, Math.fma(n2y, fy, Math.fma(n2z, fz, d2))) >= 0.0f
                        && Math.fma(n3x, fx, Math.fma(n3y, fy, Math.fma(n3z, fz, d3))) >= 0.0f
                        && Math.fma(n4x, fx, Math.fma(n4y, fy, Math.fma(n4z, fz, d4))) >= 0.0f
                        && Math.fma(n5x, fx, Math.fma(n5y, fy, Math.fma(n5z, fz, d5))) >= 0.0f) {
                    outSlots[outCount++] = bSlots[i];
                }
            }
            return outCount;
        }
        for (int i = 0; i < count && outCount < outLimit; i++) {
            long packed = bPacked[i];
            float fx = (float) (VmaRegionArena.unpackPackedX(packed) - camSecX);
            float fy = (float) (VmaRegionArena.unpackPackedY(packed) - camSecY);
            float fz = (float) (VmaRegionArena.unpackPackedZ(packed) - camSecZ);
            boolean isLod0 =
                    lod0Count == count
                            || (lod0Count != 0 && VmaRegionArena.unpackPackedLod(packed) == 0);
            if (Math.fma(n0x, fx, Math.fma(n0y, fy, Math.fma(n0z, fz, isLod0 ? d00 : d10))) >= 0.0f
                    && Math.fma(n1x, fx, Math.fma(n1y, fy, Math.fma(n1z, fz, isLod0 ? d01 : d11)))
                            >= 0.0f
                    && Math.fma(n2x, fx, Math.fma(n2y, fy, Math.fma(n2z, fz, isLod0 ? d02 : d12)))
                            >= 0.0f
                    && Math.fma(n3x, fx, Math.fma(n3y, fy, Math.fma(n3z, fz, isLod0 ? d03 : d13)))
                            >= 0.0f
                    && Math.fma(n4x, fx, Math.fma(n4y, fy, Math.fma(n4z, fz, isLod0 ? d04 : d14)))
                            >= 0.0f
                    && Math.fma(n5x, fx, Math.fma(n5y, fy, Math.fma(n5z, fz, isLod0 ? d05 : d15)))
                            >= 0.0f) {
                outSlots[outCount++] = bSlots[i];
            }
        }
        return outCount;
    }

    private static int emitStraddlingShift0SinglePlane(
            int[] bSlots,
            long[] bPacked,
            int count,
            int lod0Count,
            int planeIdx,
            int camSecX,
            int camSecY,
            int camSecZ,
            float[] p0,
            float[] p1,
            int[] outSlots,
            int outCount,
            int outLimit) {
        int b = planeIdx << 2;
        float nx = p0[b], ny = p0[b + 1], nz = p0[b + 2], d0 = p0[b + 3], d1 = p1[b + 3];
        boolean fitsAll = (outLimit - outCount) >= count;
        if (lod0Count == 0 || lod0Count == count) {
            float d = lod0Count == 0 ? d1 : d0;
            if (fitsAll) {
                for (int i = 0; i < count; i++) {
                    long packed = bPacked[i];
                    float fx = (float) (VmaRegionArena.unpackPackedX(packed) - camSecX);
                    float fy = (float) (VmaRegionArena.unpackPackedY(packed) - camSecY);
                    float fz = (float) (VmaRegionArena.unpackPackedZ(packed) - camSecZ);
                    outSlots[outCount] = bSlots[i];
                    outCount +=
                            (Math.fma(nx, fx, Math.fma(ny, fy, Math.fma(nz, fz, d))) >= 0.0f)
                                    ? 1
                                    : 0;
                }
                return outCount;
            }
            for (int i = 0; i < count && outCount < outLimit; i++) {
                long packed = bPacked[i];
                float fx = (float) (VmaRegionArena.unpackPackedX(packed) - camSecX);
                float fy = (float) (VmaRegionArena.unpackPackedY(packed) - camSecY);
                float fz = (float) (VmaRegionArena.unpackPackedZ(packed) - camSecZ);
                if (Math.fma(nx, fx, Math.fma(ny, fy, Math.fma(nz, fz, d))) >= 0.0f) {
                    outSlots[outCount++] = bSlots[i];
                }
            }
            return outCount;
        }
        if (fitsAll) {
            for (int i = 0; i < count; i++) {
                long packed = bPacked[i];
                float fx = (float) (VmaRegionArena.unpackPackedX(packed) - camSecX);
                float fy = (float) (VmaRegionArena.unpackPackedY(packed) - camSecY);
                float fz = (float) (VmaRegionArena.unpackPackedZ(packed) - camSecZ);
                float d = VmaRegionArena.unpackPackedLod(packed) == 0 ? d0 : d1;
                outSlots[outCount] = bSlots[i];
                outCount +=
                        (Math.fma(nx, fx, Math.fma(ny, fy, Math.fma(nz, fz, d))) >= 0.0f) ? 1 : 0;
            }
            return outCount;
        }
        for (int i = 0; i < count && outCount < outLimit; i++) {
            long packed = bPacked[i];
            float fx = (float) (VmaRegionArena.unpackPackedX(packed) - camSecX);
            float fy = (float) (VmaRegionArena.unpackPackedY(packed) - camSecY);
            float fz = (float) (VmaRegionArena.unpackPackedZ(packed) - camSecZ);
            float d = VmaRegionArena.unpackPackedLod(packed) == 0 ? d0 : d1;
            if (Math.fma(nx, fx, Math.fma(ny, fy, Math.fma(nz, fz, d))) >= 0.0f) {
                outSlots[outCount++] = bSlots[i];
            }
        }
        return outCount;
    }

    private static int emitStraddlingShift0TwoPlanes(
            int[] bSlots,
            long[] bPacked,
            int count,
            int lod0Count,
            int planeA,
            int planeB,
            int camSecX,
            int camSecY,
            int camSecZ,
            float[] p0,
            float[] p1,
            int[] outSlots,
            int outCount,
            int outLimit) {
        int bA = planeA << 2;
        int bB = planeB << 2;
        float nAx = p0[bA], nAy = p0[bA + 1], nAz = p0[bA + 2], dA0 = p0[bA + 3], dA1 = p1[bA + 3];
        float nBx = p0[bB], nBy = p0[bB + 1], nBz = p0[bB + 2], dB0 = p0[bB + 3], dB1 = p1[bB + 3];
        boolean fitsAll = (outLimit - outCount) >= count;
        if (lod0Count == 0 || lod0Count == count) {
            float dA = lod0Count == 0 ? dA1 : dA0;
            float dB = lod0Count == 0 ? dB1 : dB0;
            if (fitsAll) {
                for (int i = 0; i < count; i++) {
                    long packed = bPacked[i];
                    float fx = (float) (VmaRegionArena.unpackPackedX(packed) - camSecX);
                    float fy = (float) (VmaRegionArena.unpackPackedY(packed) - camSecY);
                    float fz = (float) (VmaRegionArena.unpackPackedZ(packed) - camSecZ);
                    boolean inside =
                            (Math.fma(nAx, fx, Math.fma(nAy, fy, Math.fma(nAz, fz, dA))) >= 0.0f)
                                    & (Math.fma(nBx, fx, Math.fma(nBy, fy, Math.fma(nBz, fz, dB)))
                                            >= 0.0f);
                    outSlots[outCount] = bSlots[i];
                    outCount += inside ? 1 : 0;
                }
                return outCount;
            }
            for (int i = 0; i < count && outCount < outLimit; i++) {
                long packed = bPacked[i];
                float fx = (float) (VmaRegionArena.unpackPackedX(packed) - camSecX);
                float fy = (float) (VmaRegionArena.unpackPackedY(packed) - camSecY);
                float fz = (float) (VmaRegionArena.unpackPackedZ(packed) - camSecZ);
                if (Math.fma(nAx, fx, Math.fma(nAy, fy, Math.fma(nAz, fz, dA))) >= 0.0f
                        && Math.fma(nBx, fx, Math.fma(nBy, fy, Math.fma(nBz, fz, dB))) >= 0.0f) {
                    outSlots[outCount++] = bSlots[i];
                }
            }
            return outCount;
        }
        for (int i = 0; i < count && outCount < outLimit; i++) {
            long packed = bPacked[i];
            float fx = (float) (VmaRegionArena.unpackPackedX(packed) - camSecX);
            float fy = (float) (VmaRegionArena.unpackPackedY(packed) - camSecY);
            float fz = (float) (VmaRegionArena.unpackPackedZ(packed) - camSecZ);
            boolean isLod0 = VmaRegionArena.unpackPackedLod(packed) == 0;
            float dA = isLod0 ? dA0 : dA1;
            if (Math.fma(nAx, fx, Math.fma(nAy, fy, Math.fma(nAz, fz, dA))) >= 0.0f) {
                float dB = isLod0 ? dB0 : dB1;
                if (Math.fma(nBx, fx, Math.fma(nBy, fy, Math.fma(nBz, fz, dB))) >= 0.0f) {
                    outSlots[outCount++] = bSlots[i];
                }
            }
        }
        return outCount;
    }

    private static void buildScaledFoldedPlanes(
            float[] fp, float camFracX, float camFracY, float camFracZ, float[] out) {
        for (int p = 0; p < 6; p++) {
            int b = p << 2;
            float nx = fp[b], ny = fp[b + 1], nz = fp[b + 2];
            out[b] = nx * 16.0f;
            out[b + 1] = ny * 16.0f;
            out[b + 2] = nz * 16.0f;
            out[b + 3] = fp[b + 3] - nx * camFracX - ny * camFracY - nz * camFracZ;
        }
    }

    private static int emitStraddlingMixedShiftBucket(
            int[] bSlots,
            long[] bPacked,
            long[] bNodeKeys,
            int count,
            int straddleMask,
            int camSecX,
            int camSecY,
            int camSecZ,
            float[] p0,
            float[][] dByPlaneAndClass,
            int[] outSlots,
            int outCount,
            int outLimit) {
        int remMask = straddleMask & (straddleMask - 1);
        if (remMask == 0) {
            int p = Integer.numberOfTrailingZeros(straddleMask);
            int b = p << 2;
            float nx = p0[b], ny = p0[b + 1], nz = p0[b + 2];
            float[] dArr = dByPlaneAndClass[p];
            for (int i = 0; i < count && outCount < outLimit; i++) {
                long packed = bPacked[i];
                int nodeShift = PackedNodeKey.nodeShift(bNodeKeys[i]);
                int cls =
                        nodeShift == 0
                                ? (VmaRegionArena.unpackPackedLod(packed) == 0 ? 0 : 1)
                                : nodeShift;
                float fx = (float) (VmaRegionArena.unpackPackedX(packed) - camSecX);
                float fy = (float) (VmaRegionArena.unpackPackedY(packed) - camSecY);
                float fz = (float) (VmaRegionArena.unpackPackedZ(packed) - camSecZ);
                if (Math.fma(nx, fx, Math.fma(ny, fy, Math.fma(nz, fz, dArr[cls]))) >= 0.0f) {
                    outSlots[outCount++] = bSlots[i];
                }
            }
            return outCount;
        }
        if ((remMask & (remMask - 1)) == 0) {
            int pA = Integer.numberOfTrailingZeros(straddleMask);
            int pB = Integer.numberOfTrailingZeros(remMask);
            int bA = pA << 2;
            int bB = pB << 2;
            float nAx = p0[bA], nAy = p0[bA + 1], nAz = p0[bA + 2];
            float nBx = p0[bB], nBy = p0[bB + 1], nBz = p0[bB + 2];
            float[] dA = dByPlaneAndClass[pA];
            float[] dB = dByPlaneAndClass[pB];
            for (int i = 0; i < count && outCount < outLimit; i++) {
                long packed = bPacked[i];
                int nodeShift = PackedNodeKey.nodeShift(bNodeKeys[i]);
                int cls =
                        nodeShift == 0
                                ? (VmaRegionArena.unpackPackedLod(packed) == 0 ? 0 : 1)
                                : nodeShift;
                float fx = (float) (VmaRegionArena.unpackPackedX(packed) - camSecX);
                float fy = (float) (VmaRegionArena.unpackPackedY(packed) - camSecY);
                float fz = (float) (VmaRegionArena.unpackPackedZ(packed) - camSecZ);
                if (Math.fma(nAx, fx, Math.fma(nAy, fy, Math.fma(nAz, fz, dA[cls]))) >= 0.0f
                        && Math.fma(nBx, fx, Math.fma(nBy, fy, Math.fma(nBz, fz, dB[cls])))
                                >= 0.0f) {
                    outSlots[outCount++] = bSlots[i];
                }
            }
            return outCount;
        }
        float n0x = p0[0], n0y = p0[1], n0z = p0[2];
        float n1x = p0[4], n1y = p0[5], n1z = p0[6];
        float n2x = p0[8], n2y = p0[9], n2z = p0[10];
        float n3x = p0[12], n3y = p0[13], n3z = p0[14];
        float n4x = p0[16], n4y = p0[17], n4z = p0[18];
        float n5x = p0[20], n5y = p0[21], n5z = p0[22];
        float[] d0 = dByPlaneAndClass[0], d1 = dByPlaneAndClass[1], d2 = dByPlaneAndClass[2];
        float[] d3 = dByPlaneAndClass[3], d4 = dByPlaneAndClass[4], d5 = dByPlaneAndClass[5];
        for (int i = 0; i < count && outCount < outLimit; i++) {
            long packed = bPacked[i];
            int nodeShift = PackedNodeKey.nodeShift(bNodeKeys[i]);
            int cls =
                    nodeShift == 0
                            ? (VmaRegionArena.unpackPackedLod(packed) == 0 ? 0 : 1)
                            : nodeShift;
            float fx = (float) (VmaRegionArena.unpackPackedX(packed) - camSecX);
            float fy = (float) (VmaRegionArena.unpackPackedY(packed) - camSecY);
            float fz = (float) (VmaRegionArena.unpackPackedZ(packed) - camSecZ);
            if (Math.fma(n0x, fx, Math.fma(n0y, fy, Math.fma(n0z, fz, d0[cls]))) >= 0.0f
                    && Math.fma(n1x, fx, Math.fma(n1y, fy, Math.fma(n1z, fz, d1[cls]))) >= 0.0f
                    && Math.fma(n2x, fx, Math.fma(n2y, fy, Math.fma(n2z, fz, d2[cls]))) >= 0.0f
                    && Math.fma(n3x, fx, Math.fma(n3y, fy, Math.fma(n3z, fz, d3[cls]))) >= 0.0f
                    && Math.fma(n4x, fx, Math.fma(n4y, fy, Math.fma(n4z, fz, d4[cls]))) >= 0.0f
                    && Math.fma(n5x, fx, Math.fma(n5y, fy, Math.fma(n5z, fz, d5[cls]))) >= 0.0f) {
                outSlots[outCount++] = bSlots[i];
            }
        }
        return outCount;
    }

    private int emitGeneralBucket(
            VmaRegionArena arena,
            ArenaRegionBuckets.RegionBucket bucket,
            int count,
            int bound,
            int camSecX,
            int camSecY,
            int camSecZ,
            int minExclusiveChebXz,
            int maxInclusiveChebXz,
            int emittedRadiusXz,
            int straddleMask,
            boolean regOutsideEmitted,
            boolean regFullyInRange,
            boolean filterAll,
            boolean bucketHasContinuations,
            int stamp,
            RenderDebugFilter renderFilter,
            int[] outSlots,
            int outCount,
            int outLimit) {
        boolean fullyInside = (straddleMask == 0);
        int[] bSlots = bucket.slots;
        if (fullyInside && regOutsideEmitted && regFullyInRange && filterAll) {
            int copyLen = Math.min(count, outLimit - outCount);
            System.arraycopy(bSlots, 0, outSlots, outCount, copyLen);
            outCount += copyLen;
            if (bucketHasContinuations) {
                for (int i = 0; i < copyLen && outCount < outLimit; i++) {
                    outCount =
                            appendContinuationSlots(
                                    arena, bound, bSlots[i], stamp, outSlots, outCount, outLimit);
                }
            }
            return outCount;
        }
        if (bucket.maxNodeShift == 0
                && filterAll
                && !bucketHasContinuations
                && minExclusiveChebXz < 0
                && regFullyInRange) {
            return emitNearShift0Bucket(
                    bSlots,
                    bucket.packedPosLod,
                    count,
                    bucket.lod0Count,
                    straddleMask,
                    camSecX,
                    camSecY,
                    camSecZ,
                    emittedRadiusXz,
                    stamp,
                    outSlots,
                    outCount,
                    outLimit);
        }
        int remMask = straddleMask & (straddleMask - 1);
        int singlePlaneOff =
                (!fullyInside && remMask == 0)
                        ? (Integer.numberOfTrailingZeros(straddleMask) << 2)
                        : -1;
        int twoPlaneOffA =
                (!fullyInside && remMask != 0 && (remMask & (remMask - 1)) == 0)
                        ? (Integer.numberOfTrailingZeros(straddleMask) << 2)
                        : -1;
        int twoPlaneOffB = twoPlaneOffA >= 0 ? (Integer.numberOfTrailingZeros(remMask) << 2) : -1;
        long[] bPacked = bucket.packedPosLod;
        long[] bNodeKeys = bucket.nodeKeys;
        for (int i = 0; i < count && outCount < outLimit; i++) {
            long packed = bPacked[i];
            int lod = VmaRegionArena.unpackPackedLod(packed);
            if (!filterAll) {
                boolean fine1m =
                        (lod == 1)
                                && SectionMetaLayout.isFine1mCells(
                                        arena.sectionLodAndFlagsAtSlot(bSlots[i]));
                if (!renderFilter.allowsSection(lod, fine1m)) {
                    continue;
                }
            }
            long nodeKey = bNodeKeys[i];
            int nodeShift = PackedNodeKey.nodeShift(nodeKey);
            int ox = VmaRegionArena.unpackPackedX(packed);
            int oz = VmaRegionArena.unpackPackedZ(packed);
            int dx = ox - camSecX;
            int dz = oz - camSecZ;
            int chebXz =
                    computeSlotChebXz(
                            camSecX,
                            camSecZ,
                            ox,
                            oz,
                            dx,
                            dz,
                            nodeShift,
                            regFullyInRange,
                            regOutsideEmitted,
                            minExclusiveChebXz,
                            emittedRadiusXz);
            if (!regFullyInRange && chebXz > maxInclusiveChebXz) continue;
            if (minExclusiveChebXz >= 0
                    && chebXz <= minExclusiveChebXz
                    && (lod <= 1 || ArenaTierKeys.isL1Tier(nodeKey))) {
                continue;
            }
            int slot = bSlots[i];
            if (!regOutsideEmitted
                    && nodeShift == 0
                    && chebXz <= emittedRadiusXz
                    && slotEmittedStamp[slot] == stamp) {
                continue;
            }
            if (!fullyInside) {
                int sy = VmaRegionArena.unpackPackedY(packed);
                if (!intersectsSlotStraddlingPlanes(
                        nodeShift,
                        lod,
                        dx,
                        sy - camSecY,
                        dz,
                        singlePlaneOff,
                        twoPlaneOffA,
                        twoPlaneOffB)) {
                    continue;
                }
            }
            outSlots[outCount++] = slot;
            if (bucketHasContinuations) {
                outCount =
                        appendContinuationSlots(
                                arena, bound, slot, stamp, outSlots, outCount, outLimit);
            }
        }
        return outCount;
    }

    private int emitNearShift0Bucket(
            int[] bSlots,
            long[] bPacked,
            int count,
            int lod0Count,
            int straddleMask,
            int camSecX,
            int camSecY,
            int camSecZ,
            int emittedRadiusXz,
            int stamp,
            int[] outSlots,
            int outCount,
            int outLimit) {
        int[] stamps = slotEmittedStamp;
        if (straddleMask == 0) {
            for (int i = 0; i < count && outCount < outLimit; i++) {
                long packed = bPacked[i];
                int dx = VmaRegionArena.unpackPackedX(packed) - camSecX;
                int dz = VmaRegionArena.unpackPackedZ(packed) - camSecZ;
                int slot = bSlots[i];
                if (Math.abs(dx) <= emittedRadiusXz
                        && Math.abs(dz) <= emittedRadiusXz
                        && stamps[slot] == stamp) {
                    continue;
                }
                outSlots[outCount++] = slot;
            }
            return outCount;
        }
        float[] p0 = scaledShift0Lod0Planes;
        float[] p1 = scaledShift0Lod1Planes;
        float n0x = p0[0], n0y = p0[1], n0z = p0[2], d00 = p0[3], d10 = p1[3];
        float n1x = p0[4], n1y = p0[5], n1z = p0[6], d01 = p0[7], d11 = p1[7];
        float n2x = p0[8], n2y = p0[9], n2z = p0[10], d02 = p0[11], d12 = p1[11];
        float n3x = p0[12], n3y = p0[13], n3z = p0[14], d03 = p0[15], d13 = p1[15];
        float n4x = p0[16], n4y = p0[17], n4z = p0[18], d04 = p0[19], d14 = p1[19];
        float n5x = p0[20], n5y = p0[21], n5z = p0[22], d05 = p0[23], d15 = p1[23];
        boolean allSameLod = lod0Count == 0 || lod0Count == count;
        boolean sameLod0 = lod0Count == count;
        for (int i = 0; i < count && outCount < outLimit; i++) {
            long packed = bPacked[i];
            int dx = VmaRegionArena.unpackPackedX(packed) - camSecX;
            int dz = VmaRegionArena.unpackPackedZ(packed) - camSecZ;
            int slot = bSlots[i];
            if (Math.abs(dx) <= emittedRadiusXz
                    && Math.abs(dz) <= emittedRadiusXz
                    && stamps[slot] == stamp) {
                continue;
            }
            float fx = (float) dx;
            float fy = (float) (VmaRegionArena.unpackPackedY(packed) - camSecY);
            float fz = (float) dz;
            boolean isLod0 = allSameLod ? sameLod0 : (VmaRegionArena.unpackPackedLod(packed) == 0);
            if (((straddleMask & 1) == 0
                            || Math.fma(
                                            n0x,
                                            fx,
                                            Math.fma(
                                                    n0y, fy, Math.fma(n0z, fz, isLod0 ? d00 : d10)))
                                    >= 0.0f)
                    && ((straddleMask & 2) == 0
                            || Math.fma(
                                            n1x,
                                            fx,
                                            Math.fma(
                                                    n1y, fy, Math.fma(n1z, fz, isLod0 ? d01 : d11)))
                                    >= 0.0f)
                    && ((straddleMask & 4) == 0
                            || Math.fma(
                                            n2x,
                                            fx,
                                            Math.fma(
                                                    n2y, fy, Math.fma(n2z, fz, isLod0 ? d02 : d12)))
                                    >= 0.0f)
                    && ((straddleMask & 8) == 0
                            || Math.fma(
                                            n3x,
                                            fx,
                                            Math.fma(
                                                    n3y, fy, Math.fma(n3z, fz, isLod0 ? d03 : d13)))
                                    >= 0.0f)
                    && ((straddleMask & 16) == 0
                            || Math.fma(
                                            n4x,
                                            fx,
                                            Math.fma(
                                                    n4y, fy, Math.fma(n4z, fz, isLod0 ? d04 : d14)))
                                    >= 0.0f)
                    && ((straddleMask & 32) == 0
                            || Math.fma(
                                            n5x,
                                            fx,
                                            Math.fma(
                                                    n5y, fy, Math.fma(n5z, fz, isLod0 ? d05 : d15)))
                                    >= 0.0f)) {
                outSlots[outCount++] = slot;
            }
        }
        return outCount;
    }

    private static int computeSlotChebXz(
            int camSecX,
            int camSecZ,
            int ox,
            int oz,
            int dx,
            int dz,
            int nodeShift,
            boolean regFullyInRange,
            boolean regOutsideEmitted,
            int minExclusiveChebXz,
            int emittedRadiusXz) {
        if (regFullyInRange && minExclusiveChebXz < 0 && (regOutsideEmitted || nodeShift != 0)) {
            return emittedRadiusXz + 1;
        }
        if (nodeShift == 0) {
            return Math.max(Math.abs(dx), Math.abs(dz));
        }
        int extMinus1 = (1 << nodeShift) - 1;
        int ndx =
                camSecX < ox
                        ? (ox - camSecX)
                        : (camSecX > ox + extMinus1 ? (camSecX - (ox + extMinus1)) : 0);
        int ndz =
                camSecZ < oz
                        ? (oz - camSecZ)
                        : (camSecZ > oz + extMinus1 ? (camSecZ - (oz + extMinus1)) : 0);
        return Math.max(ndx, ndz);
    }

    private boolean intersectsSlotStraddlingPlanes(
            int nodeShift,
            int lod,
            int dx,
            int dy,
            int dz,
            int singlePlaneOff,
            int twoPlaneOffA,
            int twoPlaneOffB) {
        float[] fp =
                nodeShift == 0
                        ? (lod == 0 ? scaledShift0Lod0Planes : scaledShift0Lod1Planes)
                        : scaledPlanesByShift[nodeShift];
        float fx = (float) dx;
        float fy = (float) dy;
        float fz = (float) dz;
        if (singlePlaneOff >= 0) {
            return Math.fma(
                            fp[singlePlaneOff],
                            fx,
                            Math.fma(
                                    fp[singlePlaneOff + 1],
                                    fy,
                                    Math.fma(fp[singlePlaneOff + 2], fz, fp[singlePlaneOff + 3])))
                    >= 0.0f;
        }
        if (twoPlaneOffA >= 0) {
            return Math.fma(
                                    fp[twoPlaneOffA],
                                    fx,
                                    Math.fma(
                                            fp[twoPlaneOffA + 1],
                                            fy,
                                            Math.fma(
                                                    fp[twoPlaneOffA + 2],
                                                    fz,
                                                    fp[twoPlaneOffA + 3])))
                            >= 0.0f
                    && Math.fma(
                                    fp[twoPlaneOffB],
                                    fx,
                                    Math.fma(
                                            fp[twoPlaneOffB + 1],
                                            fy,
                                            Math.fma(
                                                    fp[twoPlaneOffB + 2],
                                                    fz,
                                                    fp[twoPlaneOffB + 3])))
                            >= 0.0f;
        }
        return intersectsFoldedBox(fp, fx, fy, fz);
    }

    private int appendContinuationSlots(
            VmaRegionArena arena,
            int bound,
            int slot,
            int stamp,
            int[] outSlots,
            int outCount,
            int outLimit) {
        for (int cs : arena.continuationSlots(slot)) {
            if (cs >= 0 && cs < bound && slotEmittedStamp[cs] != stamp && outCount < outLimit) {
                slotEmittedStamp[cs] = stamp;
                outSlots[outCount++] = cs;
            }
        }
        return outCount;
    }

    /**
     * Classifies an AABB against 6 hoisted frustum planes: returns {@code -1} if fully outside,
     * {@code 0} if fully inside all 6 planes, or a 6-bit mask with bit {@code p} set for each plane
     * straddled by the AABB.
     */
    private static int classifyRelativeAabbMask(
            float p0x,
            float p0y,
            float p0z,
            float p0d,
            float p1x,
            float p1y,
            float p1z,
            float p1d,
            float p2x,
            float p2y,
            float p2z,
            float p2d,
            float p3x,
            float p3y,
            float p3z,
            float p3d,
            float p4x,
            float p4y,
            float p4z,
            float p4d,
            float p5x,
            float p5y,
            float p5z,
            float p5d,
            float minX,
            float minY,
            float minZ,
            float maxX,
            float maxY,
            float maxZ) {
        int s0 = classifyPlaneAabb(p0x, p0y, p0z, p0d, minX, minY, minZ, maxX, maxY, maxZ);
        if (s0 == 0) return -1;
        int s1 = classifyPlaneAabb(p1x, p1y, p1z, p1d, minX, minY, minZ, maxX, maxY, maxZ);
        if (s1 == 0) return -1;
        int s2 = classifyPlaneAabb(p2x, p2y, p2z, p2d, minX, minY, minZ, maxX, maxY, maxZ);
        if (s2 == 0) return -1;
        int s3 = classifyPlaneAabb(p3x, p3y, p3z, p3d, minX, minY, minZ, maxX, maxY, maxZ);
        if (s3 == 0) return -1;
        int s4 = classifyPlaneAabb(p4x, p4y, p4z, p4d, minX, minY, minZ, maxX, maxY, maxZ);
        if (s4 == 0) return -1;
        int s5 = classifyPlaneAabb(p5x, p5y, p5z, p5d, minX, minY, minZ, maxX, maxY, maxZ);
        if (s5 == 0) return -1;
        return (s0 & 1)
                | ((s1 & 1) << 1)
                | ((s2 & 1) << 2)
                | ((s3 & 1) << 3)
                | ((s4 & 1) << 4)
                | ((s5 & 1) << 5);
    }

    private static int classifyPlaneAabb(
            float nx,
            float ny,
            float nz,
            float d,
            float minX,
            float minY,
            float minZ,
            float maxX,
            float maxY,
            float maxZ) {
        float px = nx >= 0.0f ? maxX : minX;
        float py = ny >= 0.0f ? maxY : minY;
        float pz = nz >= 0.0f ? maxZ : minZ;
        if (Math.fma(nx, px, Math.fma(ny, py, Math.fma(nz, pz, d))) < 0.0f) {
            return 0;
        }
        float qx = nx >= 0.0f ? minX : maxX;
        float qy = ny >= 0.0f ? minY : maxY;
        float qz = nz >= 0.0f ? minZ : maxZ;
        return Math.fma(nx, qx, Math.fma(ny, qy, Math.fma(nz, qz, d))) < 0.0f ? 1 : 2;
    }

    public static void foldBoxExtentIntoPlanes(float[] src, float[] dst, float extent) {
        foldBoxExtentAndSkirtIntoPlanes(src, dst, extent, 0.0f);
    }

    private static void foldBoxExtentAndSkirtIntoPlanes(
            float[] src, float[] dst, float extent, float skirtDown) {
        for (int i = 0; i < 6; i++) {
            int b = i << 2;
            float nx = src[b], ny = src[b + 1], nz = src[b + 2], d = src[b + 3];
            dst[b] = nx;
            dst[b + 1] = ny;
            dst[b + 2] = nz;
            dst[b + 3] =
                    d
                            + (nx > 0.0f ? nx * extent : 0.0f)
                            + (ny > 0.0f ? ny * extent : (ny < 0.0f ? -ny * skirtDown : 0.0f))
                            + (nz > 0.0f ? nz * extent : 0.0f);
        }
    }

    public static boolean intersectsFoldedBox(float[] fp, float minX, float minY, float minZ) {
        if (Math.fma(fp[0], minX, Math.fma(fp[1], minY, Math.fma(fp[2], minZ, fp[3]))) < 0.0f)
            return false;
        if (Math.fma(fp[4], minX, Math.fma(fp[5], minY, Math.fma(fp[6], minZ, fp[7]))) < 0.0f)
            return false;
        if (Math.fma(fp[8], minX, Math.fma(fp[9], minY, Math.fma(fp[10], minZ, fp[11]))) < 0.0f)
            return false;
        if (Math.fma(fp[12], minX, Math.fma(fp[13], minY, Math.fma(fp[14], minZ, fp[15]))) < 0.0f)
            return false;
        if (Math.fma(fp[16], minX, Math.fma(fp[17], minY, Math.fma(fp[18], minZ, fp[19]))) < 0.0f)
            return false;
        return Math.fma(fp[20], minX, Math.fma(fp[21], minY, Math.fma(fp[22], minZ, fp[23])))
                >= 0.0f;
    }

    private void computeColumnFrustumStates(
            float[] planes,
            int minLx,
            int maxLx,
            int minLz,
            int maxLz,
            float winBaseX,
            float winBaseZ,
            float minY,
            float maxY) {
        for (int lz = minLz; lz <= maxLz; lz++) {
            float minZ = winBaseZ + (lz << 4), maxZ = minZ + 16.0f;
            int rowBase = lz * WINDOW_DIM_XZ;
            for (int lx = minLx; lx <= maxLx; lx++) {
                float minX = winBaseX + (lx << 4), maxX = minX + 16.0f;
                byte state = 2; // 2=fully inside all 6 planes, 1=straddling, 0=fully outside
                for (int p = 0; p < 6; p++) {
                    int b = p << 2;
                    float nx = planes[b], ny = planes[b + 1], nz = planes[b + 2], d = planes[b + 3];
                    float px = nx >= 0.0f ? maxX : minX,
                            py = ny >= 0.0f ? maxY : minY,
                            pz = nz >= 0.0f ? maxZ : minZ;
                    if (Math.fma(nx, px, Math.fma(ny, py, Math.fma(nz, pz, d))) < 0.0f) {
                        state = 0;
                        break;
                    }
                    float qx = nx >= 0.0f ? minX : maxX,
                            qy = ny >= 0.0f ? minY : maxY,
                            qz = nz >= 0.0f ? minZ : maxZ;
                    if (Math.fma(nx, qx, Math.fma(ny, qy, Math.fma(nz, qz, d))) < 0.0f) {
                        state = 1;
                    }
                }
                colFrustumState[rowBase + lx] = state;
            }
        }
    }

    private int emitSlotWithContinuations(
            VmaRegionArena arena,
            int bound,
            int slot,
            int stamp,
            RenderDebugFilter renderFilter,
            int[] outSlots,
            int outCount) {
        if (outCount >= outSlots.length || arena.isSlotHidden(slot)) {
            return outCount;
        }
        if (!renderFilter.isAll()) {
            int lod = arena.sectionLod(slot);
            boolean fine1m =
                    (lod == 1)
                            && SectionMetaLayout.isFine1mCells(
                                    arena.sectionLodAndFlagsAtSlot(slot));
            if (!renderFilter.allowsSection(lod, fine1m)) {
                return outCount;
            }
        }
        slotEmittedStamp[slot] = stamp;
        outSlots[outCount++] = slot;
        for (int cs : arena.continuationSlots(slot)) {
            if (cs >= 0
                    && cs < bound
                    && slotEmittedStamp[cs] != stamp
                    && outCount < outSlots.length) {
                slotEmittedStamp[cs] = stamp;
                outSlots[outCount++] = cs;
            }
        }
        return outCount;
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

    private void ensureSlotCapacity(int bound) {
        if (bound <= slotEmittedStamp.length) {
            return;
        }
        int newCap =
                Math.min(PrimId.ABI_MAX_OWNER_SLOTS, Math.max(bound, slotEmittedStamp.length * 2));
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
