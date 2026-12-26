package dev.voxelc.adapter.world;

import dev.voxelc.lod.Stream1QuadList;
import dev.voxelc.lod.Stream1SoaBuilder;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.meshing.PlanarGreedyMergeKernel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Zero-allocation Stream 1 greedy merger combining:
 *
 * <ol>
 *   <li>6-direction 2D greedy merge for non-baked unit axial quads via {@link
 *       PlanarGreedyMergeKernel}.
 *   <li>Phase 4c ({@code [DEC-20261212-01]}) CPU static {@code L >= 2} 1D-chain merge-tiling for
 *       vertical axial/45° diagonal chains (hanging vines, weeping/twisting vines, sugarcane,
 *       coplanar bamboo) and straight horizontal 1D chains (rails, redstone) using {@code
 *       !hasBakedVertexLight + useSmoothLightGrid + u8×u8 tileSpan}.
 * </ol>
 */
final class Stream1AxialGreedyMerger {

    private static final float EPS = 1e-4f;
    private static final float SLICE_EPS = 1e-2f;
    private static final int CHAIN_CELLS = 16;

    /**
     * Hard per-segment span cap bounding oblique screen AABB bloat (O(L^2)) and Hi-Z occlusion
     * granularity.
     */
    static final int MAX_CHAIN_SPAN = 4;

    /**
     * Per-axis span cap for 2D greedy-merged canopy Shell-0/Shell-1 quads to bound holeFill4/Hi-Z
     * granularity.
     */
    static final int MAX_CANOPY_MERGE_SPAN = 4;

    /**
     * Primitive zero-allocation open-addressed 1D chain grouping table reused via {@link
     * ThreadLocal}.
     */
    private static final class ChainGroupTable {
        private int hashMask;
        private long[] tableHashes;
        private int[] tableGroup;
        private int[] touchedSlots;
        private int touchedCount;

        private int groupCount;
        private int groupCap;
        private int[] groupSeed;
        private int[] groupCountPer;
        private byte[] groupStepMeta; // bits: [1:0]=stepAxis, [2]=stepOnU, [3]=stepPos
        private int[] groupCells; // groupId * 16 + cell -> quad index or -1

        private int[] passthrough = new int[256];
        private int passthroughCount;

        ChainGroupTable() {
            allocateHashTable(256);
            allocateGroups(64);
        }

        private void allocateHashTable(int sizePow2) {
            this.hashMask = sizePow2 - 1;
            this.tableHashes = new long[sizePow2];
            this.tableGroup = new int[sizePow2];
            Arrays.fill(this.tableGroup, -1);
            this.touchedSlots = new int[sizePow2];
            this.touchedCount = 0;
        }

        private void allocateGroups(int cap) {
            this.groupCap = cap;
            this.groupSeed = new int[cap];
            this.groupCountPer = new int[cap];
            this.groupStepMeta = new byte[cap];
            this.groupCells = new int[cap * CHAIN_CELLS];
        }

        void resetForCount(int quadCount) {
            for (int i = 0; i < touchedCount; i++) {
                int slot = touchedSlots[i];
                tableGroup[slot] = -1;
                tableHashes[slot] = 0L;
            }
            touchedCount = 0;
            groupCount = 0;
            passthroughCount = 0;
            int minTable =
                    Math.max(256, Integer.highestOneBit(Math.max(1, quadCount * 4 - 1)) << 1);
            if (tableGroup.length < minTable) {
                allocateHashTable(minTable);
            }
        }

        void addPassthrough(int quadIdx) {
            if (passthroughCount >= passthrough.length) {
                passthrough = Arrays.copyOf(passthrough, passthrough.length * 2);
            }
            passthrough[passthroughCount++] = quadIdx;
        }

        boolean insert(
                int quadIdx,
                int cell,
                int stepAxis,
                boolean stepOnU,
                boolean stepPos,
                long hash,
                int[] qw) {
            byte metaByte = (byte) ((stepAxis & 0x3) | (stepOnU ? 4 : 0) | (stepPos ? 8 : 0));
            if (touchedCount * 2 >= tableGroup.length) {
                // Rare growth on giant sections: safely pass through rather than rehash mid-pass.
                addPassthrough(quadIdx);
                return false;
            }
            int slot = mixSlot(hash, hashMask);
            while (true) {
                int g = tableGroup[slot];
                if (g < 0) {
                    int newGroup = createGroup(quadIdx, metaByte);
                    tableHashes[slot] = hash;
                    tableGroup[slot] = newGroup;
                    touchedSlots[touchedCount++] = slot;
                    groupCells[newGroup * CHAIN_CELLS + cell] = quadIdx;
                    groupCountPer[newGroup] = 1;
                    return false;
                }
                if (tableHashes[slot] == hash
                        && groupStepMeta[g] == metaByte
                        && sameChainKey(qw, groupSeed[g], quadIdx, stepAxis)) {
                    int cellOff = g * CHAIN_CELLS + cell;
                    if (groupCells[cellOff] >= 0) {
                        addPassthrough(quadIdx);
                        return false;
                    }
                    groupCells[cellOff] = quadIdx;
                    int newCount = ++groupCountPer[g];
                    return newCount >= 2;
                }
                slot = (slot + 1) & hashMask;
            }
        }

        private int createGroup(int seedIdx, byte metaByte) {
            if (groupCount >= groupCap) {
                int nextCap = groupCap * 2;
                groupSeed = Arrays.copyOf(groupSeed, nextCap);
                groupCountPer = Arrays.copyOf(groupCountPer, nextCap);
                groupStepMeta = Arrays.copyOf(groupStepMeta, nextCap);
                groupCells = Arrays.copyOf(groupCells, nextCap * CHAIN_CELLS);
                groupCap = nextCap;
            }
            int g = groupCount++;
            groupSeed[g] = seedIdx;
            groupCountPer[g] = 0;
            groupStepMeta[g] = metaByte;
            int base = g * CHAIN_CELLS;
            for (int c = 0; c < CHAIN_CELLS; c++) {
                groupCells[base + c] = -1;
            }
            return g;
        }

        private static int mixSlot(long hash, int mask) {
            long x = hash ^ (hash >>> 33);
            return ((int) x) & mask;
        }
    }

    private static final class AxialMergeScratch {
        final PlanarGreedyMergeKernel.PlaneBucketTable table =
                new PlanarGreedyMergeKernel.PlaneBucketTable();
        final ChainGroupTable chainTable = new ChainGroupTable();
        final Stream1SoaBuilder inSoa = new Stream1SoaBuilder(512);
        final Stream1SoaBuilder outSoa = new Stream1SoaBuilder(512);
        Stream1SoaBuilder activeSrc;
        int activePlaneKey;

        final PlanarGreedyMergeKernel.IntCellEquivalence cellEq = this::sameMergeKey;
        final PlanarGreedyMergeKernel.IntRectConsumer rectConsumer = this::acceptAxialRect;

        private boolean sameMergeKey(int seedIdx, int candIdx) {
            int[] qw = activeSrc.quadWords();
            int qa = seedIdx * Stream1SoaBuilder.WORDS_PER_QUAD;
            int qb = candIdx * Stream1SoaBuilder.WORDS_PER_QUAD;
            int metaA = qw[qa + Stream1SoaBuilder.W_PACKED_META];
            if (metaA != qw[qb + Stream1SoaBuilder.W_PACKED_META]
                    || qw[qa + Stream1SoaBuilder.W_PACKED_COLOR]
                            != qw[qb + Stream1SoaBuilder.W_PACKED_COLOR]
                    || qw[qa + Stream1SoaBuilder.W_PACKED_LIGHT]
                            != qw[qb + Stream1SoaBuilder.W_PACKED_LIGHT]
                    || !sameUvWords(qw, qa, qb)) {
                return false;
            }
            if (!GeneralQuadLayout.hasBakedVertexLight(metaA)) {
                return qw[qa + Stream1SoaBuilder.W_BAKED_SHADE]
                                == qw[qb + Stream1SoaBuilder.W_BAKED_SHADE]
                        && qw[qa + Stream1SoaBuilder.W_AUX_FLAGS]
                                == qw[qb + Stream1SoaBuilder.W_AUX_FLAGS];
            }
            // Baked uniform-shade quads convert to smooth 3x3 LightGrid on merge, so per-cell
            // auxFlags need not match.
            return GeneralQuadLayout.isShell1Backplate(metaA)
                    || qw[qa + Stream1SoaBuilder.W_BAKED_SHADE]
                            == qw[qb + Stream1SoaBuilder.W_BAKED_SHADE];
        }

        private void acceptAxialRect(int seedIdx, int gu, int gv, int w, int h) {
            if (w == 1 && h == 1) {
                outSoa.copyEntryFrom(activeSrc, seedIdx);
                return;
            }
            int[] qw = activeSrc.quadWords();
            int qb = seedIdx * Stream1SoaBuilder.WORDS_PER_QUAD;
            int srcMeta = qw[qb + Stream1SoaBuilder.W_PACKED_META];
            int maxSpan = GeneralQuadLayout.hasLayerFlag15(srcMeta) ? MAX_CANOPY_MERGE_SPAN : 16;
            for (int dv = 0; dv < h; dv += maxSpan) {
                int subH = Math.min(maxSpan, h - dv);
                for (int du = 0; du < w; du += maxSpan) {
                    int subW = Math.min(maxSpan, w - du);
                    emitAxialSubRect(qw, qb, srcMeta, gu + du, gv + dv, subW, subH);
                }
            }
        }

        private void emitAxialSubRect(int[] qw, int qb, int srcMeta, int gu, int gv, int w, int h) {
            int uAxis = (activePlaneKey >>> 13) & 0x3;
            int vAxis = (activePlaneKey >>> 15) & 0x3;
            boolean uPos = (activePlaneKey & (1 << 17)) != 0;
            boolean vPos = (activePlaneKey & (1 << 18)) != 0;
            float origU = uPos ? gu : (gu + w);
            float origV = vPos ? gv : (gv + h);

            float ox =
                    uAxis == 0
                            ? origU
                            : (vAxis == 0
                                    ? origV
                                    : Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OX]));
            float oy =
                    uAxis == 1
                            ? origU
                            : (vAxis == 1
                                    ? origV
                                    : Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OY]));
            float oz =
                    uAxis == 2
                            ? origU
                            : (vAxis == 2
                                    ? origV
                                    : Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OZ]));

            int packedMeta = srcMeta;
            int bakedShadeOrAux = qw[qb + Stream1SoaBuilder.W_BAKED_SHADE];
            int auxFlags = qw[qb + Stream1SoaBuilder.W_AUX_FLAGS];
            if (GeneralQuadLayout.hasBakedVertexLight(packedMeta)) {
                packedMeta =
                        (packedMeta & ~GeneralQuadLayout.META_HAS_BAKED_VERTEX_LIGHT)
                                | GeneralQuadLayout.META_USE_SMOOTH_LIGHT_GRID;
                bakedShadeOrAux = (w & 0xFF) | ((h & 0xFF) << 8);
                auxFlags = 0;
            } else if (bakedShadeOrAux == 0) {
                bakedShadeOrAux = (w & 0xFF) | ((h & 0xFF) << 8);
            }

            outSoa.addQuad(
                    ox,
                    oy,
                    oz,
                    packedMeta,
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUX]) * w,
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUY]) * w,
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUZ]) * w,
                    qw[qb + Stream1SoaBuilder.W_PACKED_COLOR],
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVX]) * h,
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVY]) * h,
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVZ]) * h,
                    qw[qb + Stream1SoaBuilder.W_PACKED_LIGHT],
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_UV_ORIGIN_U]),
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_UV_ORIGIN_V]),
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_UV_AXIS_UU]),
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_UV_AXIS_UV]),
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_UV_AXIS_VU]),
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_UV_AXIS_VV]),
                    bakedShadeOrAux,
                    auxFlags);
        }
    }

    private static final ThreadLocal<AxialMergeScratch> SCRATCH =
            ThreadLocal.withInitial(AxialMergeScratch::new);

    private Stream1AxialGreedyMerger() {}

    /** Zero-allocation in-place merge operating directly on primitive {@link Stream1SoaBuilder}. */
    static void mergeSoa(Stream1SoaBuilder soa) {
        if (soa == null || soa.size() < 2) {
            return;
        }
        AxialMergeScratch sc = SCRATCH.get();
        mergeAxial2D(soa, sc);
        if (soa.size() >= 2) {
            mergeChains1D(soa, sc, true);
        }
        if (soa.size() >= 2) {
            mergeChains1D(soa, sc, false);
        }
    }

    private static void mergeAxial2D(Stream1SoaBuilder soa, AxialMergeScratch sc) {
        int originalSize = soa.size();
        sc.table.reset();
        sc.outSoa.clear();
        sc.activeSrc = soa;
        int[] qw = soa.quadWords();
        boolean anyMultiPlane = false;

        try {
            for (int i = 0; i < originalSize; i++) {
                int qb = i * Stream1SoaBuilder.WORDS_PER_QUAD;
                int cellAndPlane = classifyAxialCell(qw, qb);
                if (cellAndPlane == -1) {
                    sc.table.addPassthrough(i);
                    continue;
                }
                int cellIdx = cellAndPlane & 0xFF;
                int packedKey = cellAndPlane >>> 8;
                int pIdx = sc.table.getOrCreatePlane(packedKey);
                int[] grid = sc.table.planeGridAt(pIdx);
                if (grid[cellIdx] >= 0) {
                    sc.table.addPassthrough(i);
                    continue;
                }
                grid[cellIdx] = i;
                if (sc.table.incrementPlaneCount(pIdx) >= 2) {
                    anyMultiPlane = true;
                }
            }

            if (sc.table.planeCount() == 0 || !anyMultiPlane) {
                return;
            }
            for (int i = 0; i < sc.table.passthroughCount(); i++) {
                sc.outSoa.copyEntryFrom(soa, sc.table.passthroughAt(i));
            }
            for (int p = 0; p < sc.table.planeCount(); p++) {
                sc.activePlaneKey = sc.table.planeKeyAt(p);
                PlanarGreedyMergeKernel.mergeIntGrid(
                        sc.table.planeGridAt(p),
                        PlanarGreedyMergeKernel.PlaneBucketTable.GRID_DIM,
                        PlanarGreedyMergeKernel.PlaneBucketTable.GRID_DIM,
                        sc.cellEq,
                        sc.rectConsumer);
            }
            if (sc.outSoa.size() < originalSize) {
                soa.replaceFrom(sc.outSoa);
            }
        } finally {
            sc.activeSrc = null;
            sc.table.reset();
            sc.outSoa.clear();
        }
    }

    /**
     * Phase 4c zero-allocation 1D chain merge-tiling pass.
     *
     * @param verticalAndZPass {@code true} merges vertical Y chains (axial &amp; 45° diagonal) and
     *     horizontal Z chains; {@code false} merges remaining horizontal X chains
     */
    private static void mergeChains1D(
            Stream1SoaBuilder soa, AxialMergeScratch sc, boolean verticalAndZPass) {
        int originalSize = soa.size();
        ChainGroupTable ct = sc.chainTable;
        ct.resetForCount(originalSize);
        sc.outSoa.clear();
        int[] qw = soa.quadWords();
        boolean anyMulti = false;

        for (int i = 0; i < originalSize; i++) {
            int qb = i * Stream1SoaBuilder.WORDS_PER_QUAD;
            int classified = classifyChain1D(qw, qb, verticalAndZPass);
            if (classified < 0) {
                ct.addPassthrough(i);
                continue;
            }
            int cell = classified & 0xF;
            int stepAxis = (classified >>> 4) & 0x3;
            boolean stepOnU = (classified & (1 << 6)) != 0;
            boolean stepPos = (classified & (1 << 7)) != 0;
            long hash = computeChainHash(qw, qb, stepAxis, stepOnU, stepPos);
            if (ct.insert(i, cell, stepAxis, stepOnU, stepPos, hash, qw)) {
                anyMulti = true;
            }
        }

        if (!anyMulti) {
            return;
        }
        for (int i = 0; i < ct.passthroughCount; i++) {
            sc.outSoa.copyEntryFrom(soa, ct.passthrough[i]);
        }
        for (int g = 0; g < ct.groupCount; g++) {
            int base = g * CHAIN_CELLS;
            if (ct.groupCountPer[g] < 2) {
                sc.outSoa.copyEntryFrom(soa, ct.groupSeed[g]);
                continue;
            }
            byte metaByte = ct.groupStepMeta[g];
            int stepAxis = metaByte & 0x3;
            boolean stepOnU = (metaByte & 4) != 0;
            boolean stepPos = (metaByte & 8) != 0;
            emitContiguousRuns(soa, qw, ct.groupCells, base, stepAxis, stepOnU, stepPos, sc.outSoa);
        }
        if (sc.outSoa.size() < originalSize) {
            soa.replaceFrom(sc.outSoa);
        }
        sc.outSoa.clear();
    }

    private static void emitContiguousRuns(
            Stream1SoaBuilder src,
            int[] qw,
            int[] groupCells,
            int base,
            int stepAxis,
            boolean stepOnU,
            boolean stepPos,
            Stream1SoaBuilder out) {
        int c = 0;
        while (c < CHAIN_CELLS) {
            int seedIdx = groupCells[base + c];
            if (seedIdx < 0) {
                c++;
                continue;
            }
            int start = c;
            int end = c + 1;
            while (end < CHAIN_CELLS && groupCells[base + end] >= 0) {
                end++;
            }
            int segStart = start;
            while (segStart < end) {
                int segLen = Math.min(MAX_CHAIN_SPAN, end - segStart);
                int segSeedIdx = groupCells[base + segStart];
                if (segLen == 1) {
                    out.copyEntryFrom(src, segSeedIdx);
                } else {
                    emitMergedChainQuad(
                            qw, segSeedIdx, segStart, segLen, stepAxis, stepOnU, stepPos, out);
                }
                segStart += segLen;
            }
            c = end;
        }
    }

    private static void emitMergedChainQuad(
            int[] qw,
            int seedIdx,
            int startCell,
            int len,
            int stepAxis,
            boolean stepOnU,
            boolean stepPos,
            Stream1SoaBuilder out) {
        int qb = seedIdx * Stream1SoaBuilder.WORDS_PER_QUAD;
        float origStep = stepPos ? startCell : (startCell + len);
        float ox = stepAxis == 0 ? origStep : Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OX]);
        float oy = stepAxis == 1 ? origStep : Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OY]);
        float oz = stepAxis == 2 ? origStep : Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OZ]);

        float scaleU = stepOnU ? len : 1.0f;
        float scaleV = stepOnU ? 1.0f : len;

        int srcMeta = qw[qb + Stream1SoaBuilder.W_PACKED_META];
        int srcBakedShade = qw[qb + Stream1SoaBuilder.W_BAKED_SHADE];
        boolean wasBaked = GeneralQuadLayout.hasBakedVertexLight(srcMeta);
        // Clear hasBakedVertexLight [11], enable 3x3 B-spline useSmoothLightGrid [6], preserve
        // oct16 & materialId.
        int outMeta =
                (srcMeta & ~GeneralQuadLayout.META_HAS_BAKED_VERTEX_LIGHT)
                        | GeneralQuadLayout.META_USE_SMOOTH_LIGHT_GRID;
        if (wasBaked && srcBakedShade == 0xFFFFFFFF) {
            outMeta |= GeneralQuadLayout.META_DISABLE_DIR_SHADE;
        }
        int tileU = stepOnU ? len : 1;
        int tileV = stepOnU ? 1 : len;
        int tileSpanWord = (tileU & 0xFF) | ((tileV & 0xFF) << 8);

        out.addQuad(
                ox,
                oy,
                oz,
                outMeta,
                Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUX]) * scaleU,
                Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUY]) * scaleU,
                Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUZ]) * scaleU,
                qw[qb + Stream1SoaBuilder.W_PACKED_COLOR],
                Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVX]) * scaleV,
                Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVY]) * scaleV,
                Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVZ]) * scaleV,
                qw[qb + Stream1SoaBuilder.W_PACKED_LIGHT],
                Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_UV_ORIGIN_U]),
                Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_UV_ORIGIN_V]),
                Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_UV_AXIS_UU]),
                Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_UV_AXIS_UV]),
                Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_UV_AXIS_VU]),
                Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_UV_AXIS_VV]),
                tileSpanWord,
                0);
    }

    /**
     * Classifies a quad for Phase 4c 1D chain merging.
     *
     * @return packed {@code cell[3:0] | (stepAxis[1:0] << 4) | (stepOnU << 6) | (stepPos << 7)}, or
     *     {@code -1}
     */
    private static int classifyChain1D(int[] qw, int qb, boolean verticalAndZPass) {
        if (!isChainCandidate(qw, qb)) {
            return -1;
        }
        float eux = Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUX]);
        float euy = Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUY]);
        float euz = Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUZ]);
        float evx = Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVX]);
        float evy = Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVY]);
        float evz = Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVZ]);

        if (verticalAndZPass) {
            // 1) Vertical Y chain (axial wall vines/bamboo OR 45° diagonal
            // sugarcane/weeping_vines/twisting_vines)
            int yOnU = unitSingleAxisSign(eux, euy, euz, 1);
            if (yOnU != 0 && Math.abs(evy) <= EPS && (evx * evx + evz * evz) > EPS * EPS) {
                return packStepCell(
                        Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OY]), 1, true, yOnU > 0);
            }
            int yOnV = unitSingleAxisSign(evx, evy, evz, 1);
            if (yOnV != 0 && Math.abs(euy) <= EPS && (eux * eux + euz * euz) > EPS * EPS) {
                return packStepCell(
                        Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OY]), 1, false, yOnV > 0);
            }
            // 2) Horizontal Z chain (straight north-south rails / redstone)
            if (Math.abs(euy) <= EPS && Math.abs(evy) <= EPS) {
                int zOnU = unitSingleAxisSign(eux, euy, euz, 2);
                if (zOnU != 0 && Math.abs(evz) <= EPS && Math.abs(evx) > EPS) {
                    return packStepCell(
                            Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OZ]),
                            2,
                            true,
                            zOnU > 0);
                }
                int zOnV = unitSingleAxisSign(evx, evy, evz, 2);
                if (zOnV != 0 && Math.abs(euz) <= EPS && Math.abs(eux) > EPS) {
                    return packStepCell(
                            Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OZ]),
                            2,
                            false,
                            zOnV > 0);
                }
            }
            return -1;
        }

        // Pass 2: Horizontal X chain (straight east-west rails / redstone)
        if (Math.abs(euy) <= EPS && Math.abs(evy) <= EPS) {
            int xOnU = unitSingleAxisSign(eux, euy, euz, 0);
            if (xOnU != 0 && Math.abs(evx) <= EPS && Math.abs(evz) > EPS) {
                return packStepCell(
                        Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OX]), 0, true, xOnU > 0);
            }
            int xOnV = unitSingleAxisSign(evx, evy, evz, 0);
            if (xOnV != 0 && Math.abs(eux) <= EPS && Math.abs(euz) > EPS) {
                return packStepCell(
                        Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OX]), 0, false, xOnV > 0);
            }
        }
        return -1;
    }

    private static int packStepCell(
            float origCoord, int stepAxis, boolean stepOnU, boolean stepPos) {
        int oRounded = Math.round(origCoord);
        if (Math.abs(origCoord - oRounded) > EPS) {
            return -1;
        }
        int cell = stepPos ? oRounded : (oRounded - 1);
        if (cell < 0 || cell >= CHAIN_CELLS) {
            return -1;
        }
        return cell | (stepAxis << 4) | (stepOnU ? (1 << 6) : 0) | (stepPos ? (1 << 7) : 0);
    }

    /**
     * Returns {@code +1} if vector is {@code +1} on {@code axis}, {@code -1} if {@code -1}, else
     * {@code 0}.
     */
    private static int unitSingleAxisSign(float x, float y, float z, int axis) {
        float primary = axisComp(x, y, z, axis);
        if (Math.abs(Math.abs(primary) - 1.0f) > EPS) {
            return 0;
        }
        float other1 = axis == 0 ? y : x;
        float other2 = axis == 2 ? y : z;
        if (Math.abs(other1) > EPS || Math.abs(other2) > EPS) {
            return 0;
        }
        return primary > 0.0f ? 1 : -1;
    }

    private static boolean isChainCandidate(int[] qw, int qb) {
        int meta = qw[qb + Stream1SoaBuilder.W_PACKED_META];
        int layer = GeneralQuadLayout.renderLayer(meta);
        // Strictly reject LAYER_TRANSLUCENT so CUTOUT/OPAQUE smooth LightGrid chains have 0
        // raster_translucent collision.
        if (layer == GeneralQuadLayout.LAYER_TRANSLUCENT
                || GeneralQuadLayout.isTriangle(meta)
                || GeneralQuadLayout.isCameraRelative(meta)
                || GeneralQuadLayout.hasLayerFlag15(meta)
                || GeneralQuadLayout.isEmissiveProtect(meta)) {
            return false;
        }
        int bakedShade = qw[qb + Stream1SoaBuilder.W_BAKED_SHADE];
        if (!GeneralQuadLayout.hasBakedVertexLight(meta)) {
            return bakedShade == 0;
        }
        // Preserve baked emissive blocks and smooth-lighting corner AO gradients; merge
        // uniform-shade chains cleanly.
        int aux = qw[qb + Stream1SoaBuilder.W_AUX_FLAGS];
        if (aux == 0xFFFFFFFF || (aux & 0x0F0F0F0F) == 0x0F0F0F0F) {
            return false;
        }
        return isUniformShadeBytes(bakedShade);
    }

    private static boolean isUniformShadeBytes(int shadeWord) {
        int b0 = shadeWord & 0xFF;
        return shadeWord == (b0 * 0x01010101);
    }

    private static long computeChainHash(
            int[] qw, int qb, int stepAxis, boolean stepOnU, boolean stepPos) {
        long h = 0xcbf29ce484222325L;
        h = fnvStep(h, stepAxis | (stepOnU ? 4 : 0) | (stepPos ? 8 : 0));
        if (stepAxis != 0) {
            h =
                    fnvStep(
                            h,
                            Math.round(
                                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OX])
                                            * 256.0f));
        }
        if (stepAxis != 1) {
            h =
                    fnvStep(
                            h,
                            Math.round(
                                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OY])
                                            * 256.0f));
        }
        if (stepAxis != 2) {
            h =
                    fnvStep(
                            h,
                            Math.round(
                                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OZ])
                                            * 256.0f));
        }
        h = fnvStep(h, Math.round(Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUX]) * 256.0f));
        h = fnvStep(h, Math.round(Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUY]) * 256.0f));
        h = fnvStep(h, Math.round(Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUZ]) * 256.0f));
        h = fnvStep(h, Math.round(Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVX]) * 256.0f));
        h = fnvStep(h, Math.round(Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVY]) * 256.0f));
        h = fnvStep(h, Math.round(Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVZ]) * 256.0f));
        h = fnvStep(h, qw[qb + Stream1SoaBuilder.W_PACKED_META]);
        h = fnvStep(h, qw[qb + Stream1SoaBuilder.W_PACKED_COLOR]);
        h = fnvStep(h, qw[qb + Stream1SoaBuilder.W_PACKED_LIGHT]);
        h = fnvStep(h, qw[qb + Stream1SoaBuilder.W_BAKED_SHADE]);
        h = fnvStep(h, normRawBits(qw[qb + Stream1SoaBuilder.W_UV_ORIGIN_U]));
        h = fnvStep(h, normRawBits(qw[qb + Stream1SoaBuilder.W_UV_ORIGIN_V]));
        h = fnvStep(h, normRawBits(qw[qb + Stream1SoaBuilder.W_UV_AXIS_UU]));
        h = fnvStep(h, normRawBits(qw[qb + Stream1SoaBuilder.W_UV_AXIS_UV]));
        h = fnvStep(h, normRawBits(qw[qb + Stream1SoaBuilder.W_UV_AXIS_VU]));
        h = fnvStep(h, normRawBits(qw[qb + Stream1SoaBuilder.W_UV_AXIS_VV]));
        return h == 0L ? 1L : h;
    }

    private static long fnvStep(long h, int word) {
        return (h ^ (word & 0xFFFFFFFFL)) * 0x100000001b3L;
    }

    private static boolean sameChainKey(int[] qw, int seedIdx, int candIdx, int stepAxis) {
        int qa = seedIdx * Stream1SoaBuilder.WORDS_PER_QUAD;
        int qb = candIdx * Stream1SoaBuilder.WORDS_PER_QUAD;
        if (qw[qa + Stream1SoaBuilder.W_PACKED_META] != qw[qb + Stream1SoaBuilder.W_PACKED_META]
                || qw[qa + Stream1SoaBuilder.W_PACKED_COLOR]
                        != qw[qb + Stream1SoaBuilder.W_PACKED_COLOR]
                || qw[qa + Stream1SoaBuilder.W_PACKED_LIGHT]
                        != qw[qb + Stream1SoaBuilder.W_PACKED_LIGHT]
                || qw[qa + Stream1SoaBuilder.W_BAKED_SHADE]
                        != qw[qb + Stream1SoaBuilder.W_BAKED_SHADE]
                || !sameUvWords(qw, qa, qb)) {
            return false;
        }
        if (stepAxis != 0 && !near(qw, qa, qb, Stream1SoaBuilder.W_OX)) {
            return false;
        }
        if (stepAxis != 1 && !near(qw, qa, qb, Stream1SoaBuilder.W_OY)) {
            return false;
        }
        if (stepAxis != 2 && !near(qw, qa, qb, Stream1SoaBuilder.W_OZ)) {
            return false;
        }
        return near(qw, qa, qb, Stream1SoaBuilder.W_EUX)
                && near(qw, qa, qb, Stream1SoaBuilder.W_EUY)
                && near(qw, qa, qb, Stream1SoaBuilder.W_EUZ)
                && near(qw, qa, qb, Stream1SoaBuilder.W_EVX)
                && near(qw, qa, qb, Stream1SoaBuilder.W_EVY)
                && near(qw, qa, qb, Stream1SoaBuilder.W_EVZ);
    }

    private static boolean near(int[] qw, int qa, int qb, int wordOff) {
        return Math.abs(
                        Float.intBitsToFloat(qw[qa + wordOff])
                                - Float.intBitsToFloat(qw[qb + wordOff]))
                <= EPS;
    }

    private static boolean sameUvWords(int[] qw, int qa, int qb) {
        return normRawBits(qw[qa + Stream1SoaBuilder.W_UV_ORIGIN_U])
                        == normRawBits(qw[qb + Stream1SoaBuilder.W_UV_ORIGIN_U])
                && normRawBits(qw[qa + Stream1SoaBuilder.W_UV_ORIGIN_V])
                        == normRawBits(qw[qb + Stream1SoaBuilder.W_UV_ORIGIN_V])
                && normRawBits(qw[qa + Stream1SoaBuilder.W_UV_AXIS_UU])
                        == normRawBits(qw[qb + Stream1SoaBuilder.W_UV_AXIS_UU])
                && normRawBits(qw[qa + Stream1SoaBuilder.W_UV_AXIS_UV])
                        == normRawBits(qw[qb + Stream1SoaBuilder.W_UV_AXIS_UV])
                && normRawBits(qw[qa + Stream1SoaBuilder.W_UV_AXIS_VU])
                        == normRawBits(qw[qb + Stream1SoaBuilder.W_UV_AXIS_VU])
                && normRawBits(qw[qa + Stream1SoaBuilder.W_UV_AXIS_VV])
                        == normRawBits(qw[qb + Stream1SoaBuilder.W_UV_AXIS_VV]);
    }

    /** In-place merge for mutable lists delegating to {@link #mergeSoa}. */
    static void mergeInPlace(List<GeneralQuadLayout.GeneralQuad> quads) {
        if (quads == null || quads.size() < 2) {
            return;
        }
        int originalSize = quads.size();
        Stream1SoaBuilder soa = SCRATCH.get().inSoa;
        soa.loadFrom(quads);
        mergeSoa(soa);
        if (soa.size() < originalSize) {
            soa.writeToList(quads);
        }
        soa.clear();
    }

    /**
     * Merges coplanar axial faces in 2D and {@code L >= 2} 1D chains within the section's 16x16x16
     * grid.
     */
    static Stream1QuadList merge(Stream1QuadList stream1) {
        if (stream1 == null || stream1.size() < 2) {
            return stream1 != null ? stream1 : Stream1QuadList.EMPTY;
        }
        Stream1SoaBuilder soa = SCRATCH.get().inSoa;
        soa.loadFrom(stream1.quads());
        int originalSize = soa.size();
        mergeSoa(soa);
        if (soa.size() == originalSize) {
            soa.clear();
            return stream1;
        }
        List<GeneralQuadLayout.GeneralQuad> quads = new ArrayList<>(soa.size());
        soa.writeToList(quads);
        soa.clear();
        return Stream1QuadList.of(quads);
    }

    private static int classifyAxialCell(int[] qw, int qb) {
        if (!isEligible(qw, qb)) {
            return -1;
        }
        int uCode =
                unitAxisCode(
                        Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUX]),
                        Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUY]),
                        Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUZ]));
        int vCode =
                unitAxisCode(
                        Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVX]),
                        Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVY]),
                        Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVZ]));
        if (uCode < 0 || vCode < 0) {
            return -1;
        }
        int uAxis = uCode >>> 1;
        int vAxis = vCode >>> 1;
        if (uAxis == vAxis) {
            return -1;
        }
        int nAxis = 3 - uAxis - vAxis;
        boolean uPos = (uCode & 1) != 0;
        boolean vPos = (vCode & 1) != 0;
        float ox = Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OX]);
        float oy = Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OY]);
        float oz = Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OZ]);
        float origU = axisComp(ox, oy, oz, uAxis);
        float origV = axisComp(ox, oy, oz, vAxis);
        float origN = axisComp(ox, oy, oz, nAxis);
        int ou = Math.round(origU);
        int ov = Math.round(origV);
        int sliceKey = Math.round(origN * 16.0f);
        if (Math.abs(origU - ou) > EPS
                || Math.abs(origV - ov) > EPS
                || Math.abs(origN * 16.0f - sliceKey) > SLICE_EPS) {
            return -1;
        }
        int cellU = uPos ? ou : (ou - 1);
        int cellV = vPos ? ov : (ov - 1);
        if (cellU < 0 || cellU >= 16 || cellV < 0 || cellV >= 16) {
            return -1;
        }
        int packedKey = packPlaneKey(nAxis, uAxis, uPos, vAxis, vPos, sliceKey);
        return ((cellV << 4) | cellU) | (packedKey << 8);
    }

    private static int packPlaneKey(
            int nAxis, int uAxis, boolean uPos, int vAxis, boolean vPos, int sliceKey) {
        return ((sliceKey + 1024) & 0x7FF)
                | (nAxis << 11)
                | (uAxis << 13)
                | (vAxis << 15)
                | (uPos ? (1 << 17) : 0)
                | (vPos ? (1 << 18) : 0);
    }

    private static boolean isEligible(int[] qw, int qb) {
        int meta = qw[qb + Stream1SoaBuilder.W_PACKED_META];
        if (GeneralQuadLayout.isTriangle(meta)
                || GeneralQuadLayout.isCameraRelative(meta)
                || GeneralQuadLayout.disableDirShade(meta)
                || GeneralQuadLayout.isStructuralLattice(meta)
                || GeneralQuadLayout.isEmissiveProtect(meta)) {
            return false;
        }
        int bakedShade = qw[qb + Stream1SoaBuilder.W_BAKED_SHADE];
        if (!GeneralQuadLayout.hasBakedVertexLight(meta)) {
            return bakedShade == 0;
        }
        int layer = GeneralQuadLayout.renderLayer(meta);
        // Restrict baked -> smooth-LightGrid 2D merge strictly to canopy leaves (Shell 0 / Shell 1)
        // so 1D chains (rails/redstone/vines) stay on mergeChains1D with MAX_CHAIN_SPAN=4, and
        // baked
        // LAYER_TRANSLUCENT glass never enters raster_translucent's smooth-LightGrid water path.
        if (layer == GeneralQuadLayout.LAYER_TRANSLUCENT
                || !GeneralQuadLayout.hasLayerFlag15(meta)) {
            return false;
        }
        int aux = qw[qb + Stream1SoaBuilder.W_AUX_FLAGS];
        if (aux == 0xFFFFFFFF || (aux & 0x0F0F0F0F) == 0x0F0F0F0F) {
            return false;
        }
        if (!isUniformShadeBytes(bakedShade)) {
            return false;
        }
        if (GeneralQuadLayout.isShell1Backplate(meta)) {
            return true;
        }
        // Preserve Tier-B macro-masks: only clear hasBakedVertexLight on cutout quads when Tier-A
        // materialId > 0
        // (getMaterialMacroMaskId(mat)) or when no per-quad cutoutMaskId was bound.
        if (layer == GeneralQuadLayout.LAYER_CUTOUT
                && GeneralQuadLayout.materialIdOrTexSlot(meta) == 0
                && (qw[qb + Stream1SoaBuilder.W_PACKED_LIGHT] & 0xFFFF) != 0) {
            return false;
        }
        return matchesUnoccludedCardinalShade(
                GeneralQuadLayout.normalDirHint(meta), bakedShade & 0xFF);
    }

    private static boolean matchesUnoccludedCardinalShade(int dirHint, int shadeByte) {
        int expected =
                switch (dirHint) {
                    case 2 -> 255; // UP (+Y): 1.0
                    case 3 -> 128; // DOWN (-Y): 0.5
                    case 4, 5 -> 204; // SOUTH/NORTH (+/-Z): 0.8
                    case 0, 1 -> 153; // EAST/WEST (+/-X): 0.6
                    default -> -1;
                };
        return expected >= 0 && Math.abs(shadeByte - expected) <= 2;
    }

    private static int unitAxisCode(float x, float y, float z) {
        float ax = Math.abs(x);
        float ay = Math.abs(y);
        float az = Math.abs(z);
        if (Math.abs(ax - 1.0f) <= EPS && ay <= EPS && az <= EPS) {
            return x > 0f ? 1 : 0;
        }
        if (Math.abs(ay - 1.0f) <= EPS && ax <= EPS && az <= EPS) {
            return (1 << 1) | (y > 0f ? 1 : 0);
        }
        if (Math.abs(az - 1.0f) <= EPS && ax <= EPS && ay <= EPS) {
            return (2 << 1) | (z > 0f ? 1 : 0);
        }
        return -1;
    }

    private static float axisComp(float x, float y, float z, int axis) {
        return switch (axis) {
            case 0 -> x;
            case 1 -> y;
            default -> z;
        };
    }

    private static int normRawBits(int bits) {
        return bits == 0x80000000 ? 0 : bits;
    }
}
