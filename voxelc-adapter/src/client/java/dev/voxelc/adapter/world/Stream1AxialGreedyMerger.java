package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.lod.Stream1QuadList;
import dev.voxelc.core.lod.Stream1SoaBuilder;
import dev.voxelc.core.meshing.PlanarGreedyMergeKernel;
import java.util.ArrayList;
import java.util.List;

/**
 * Zero-allocation 6-direction 2D greedy merger for unit axial Stream 1 quads backed by
 * {@link PlanarGreedyMergeKernel} and {@link Stream1SoaBuilder}. Preserves UV tiling via
 * {@code GeneralQuad.bakedShadeOrAux} when {@code !hasBakedVertexLight}.
 */
final class Stream1AxialGreedyMerger {

    private static final float EPS = 1e-4f;
    private static final float SLICE_EPS = 1e-2f;

    private static final class AxialMergeScratch {
        final PlanarGreedyMergeKernel.PlaneBucketTable table = new PlanarGreedyMergeKernel.PlaneBucketTable();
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
            return qw[qa + Stream1SoaBuilder.W_PACKED_META] == qw[qb + Stream1SoaBuilder.W_PACKED_META]
                    && qw[qa + Stream1SoaBuilder.W_PACKED_COLOR] == qw[qb + Stream1SoaBuilder.W_PACKED_COLOR]
                    && qw[qa + Stream1SoaBuilder.W_PACKED_LIGHT] == qw[qb + Stream1SoaBuilder.W_PACKED_LIGHT]
                    && qw[qa + Stream1SoaBuilder.W_BAKED_SHADE] == qw[qb + Stream1SoaBuilder.W_BAKED_SHADE]
                    && qw[qa + Stream1SoaBuilder.W_AUX_FLAGS] == qw[qb + Stream1SoaBuilder.W_AUX_FLAGS]
                    && normRawBits(qw[qa + Stream1SoaBuilder.W_UV_ORIGIN_U]) == normRawBits(qw[qb + Stream1SoaBuilder.W_UV_ORIGIN_U])
                    && normRawBits(qw[qa + Stream1SoaBuilder.W_UV_ORIGIN_V]) == normRawBits(qw[qb + Stream1SoaBuilder.W_UV_ORIGIN_V])
                    && normRawBits(qw[qa + Stream1SoaBuilder.W_UV_AXIS_UU]) == normRawBits(qw[qb + Stream1SoaBuilder.W_UV_AXIS_UU])
                    && normRawBits(qw[qa + Stream1SoaBuilder.W_UV_AXIS_UV]) == normRawBits(qw[qb + Stream1SoaBuilder.W_UV_AXIS_UV])
                    && normRawBits(qw[qa + Stream1SoaBuilder.W_UV_AXIS_VU]) == normRawBits(qw[qb + Stream1SoaBuilder.W_UV_AXIS_VU])
                    && normRawBits(qw[qa + Stream1SoaBuilder.W_UV_AXIS_VV]) == normRawBits(qw[qb + Stream1SoaBuilder.W_UV_AXIS_VV]);
        }

        private void acceptAxialRect(int seedIdx, int gu, int gv, int w, int h) {
            if (w == 1 && h == 1) {
                outSoa.copyEntryFrom(activeSrc, seedIdx);
                return;
            }
            int uAxis = (activePlaneKey >>> 13) & 0x3;
            int vAxis = (activePlaneKey >>> 15) & 0x3;
            boolean uPos = (activePlaneKey & (1 << 17)) != 0;
            boolean vPos = (activePlaneKey & (1 << 18)) != 0;
            float origU = uPos ? gu : (gu + w);
            float origV = vPos ? gv : (gv + h);

            int[] qw = activeSrc.quadWords();
            int qb = seedIdx * Stream1SoaBuilder.WORDS_PER_QUAD;

            float ox = uAxis == 0 ? origU : (vAxis == 0 ? origV : Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OX]));
            float oy = uAxis == 1 ? origU : (vAxis == 1 ? origV : Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OY]));
            float oz = uAxis == 2 ? origU : (vAxis == 2 ? origV : Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OZ]));

            int packedMeta = qw[qb + Stream1SoaBuilder.W_PACKED_META];
            int bakedShadeOrAux = qw[qb + Stream1SoaBuilder.W_BAKED_SHADE];
            if (!GeneralQuadLayout.hasBakedVertexLight(packedMeta) && bakedShadeOrAux == 0) {
                bakedShadeOrAux = (w & 0xFF) | ((h & 0xFF) << 8);
            }

            outSoa.addQuad(
                    ox, oy, oz, packedMeta,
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
                    qw[qb + Stream1SoaBuilder.W_AUX_FLAGS]);
        }
    }

    private static final ThreadLocal<AxialMergeScratch> SCRATCH =
            ThreadLocal.withInitial(AxialMergeScratch::new);

    private Stream1AxialGreedyMerger() {
    }

    /** Zero-allocation in-place merge operating directly on primitive {@link Stream1SoaBuilder}. */
    static void mergeSoa(Stream1SoaBuilder soa) {
        if (soa == null || soa.size() < 2) {
            return;
        }
        int originalSize = soa.size();
        AxialMergeScratch sc = SCRATCH.get();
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

    /** Merges coplanar axial Stream 1 faces in 2D within the section's 16x16 grid per plane. */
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
        int uCode = unitAxisCode(
                Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUX]),
                Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUY]),
                Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUZ]));
        int vCode = unitAxisCode(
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
        if (Math.abs(origU - ou) > EPS || Math.abs(origV - ov) > EPS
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

    private static int packPlaneKey(int nAxis, int uAxis, boolean uPos, int vAxis, boolean vPos, int sliceKey) {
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
                || GeneralQuadLayout.isEmissiveProtect(meta)
                || GeneralQuadLayout.hasShellPorosityAo(meta)
                || GeneralQuadLayout.hasBakedVertexLight(meta)) {
            return false;
        }
        return qw[qb + Stream1SoaBuilder.W_BAKED_SHADE] == 0;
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
