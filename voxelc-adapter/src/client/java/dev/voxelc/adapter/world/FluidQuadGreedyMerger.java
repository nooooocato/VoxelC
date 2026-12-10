package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import dev.voxelc.core.lod.Stream1QuadList;
import dev.voxelc.core.lod.Stream1SoaBuilder;
import dev.voxelc.core.meshing.PlanarGreedyMergeKernel;
import java.util.List;

/**
 * Zero-allocation 2D greedy merger for flat, axis-aligned, non-emissive fluid quads inside a
 * 16x16x16 section backed by {@link PlanarGreedyMergeKernel} and {@link Stream1SoaBuilder}.
 */
final class FluidQuadGreedyMerger {

    private static final float EPS = 1e-4f;

    private static final class FluidMergeScratch {
        final PlanarGreedyMergeKernel.PlaneBucketTable table = new PlanarGreedyMergeKernel.PlaneBucketTable();
        final Stream1SoaBuilder inSoa = new Stream1SoaBuilder(256);
        final Stream1SoaBuilder outSoa = new Stream1SoaBuilder(256);
        byte[] dirCodes = new byte[256];
        Stream1SoaBuilder activeSrc;

        final PlanarGreedyMergeKernel.IntCellEquivalence cellEq = this::sameFluidCell;
        final PlanarGreedyMergeKernel.IntRectConsumer rectConsumer = this::acceptFluidRect;

        void ensureQuadCapacity(int n) {
            if (n > dirCodes.length) {
                dirCodes = new byte[Math.max(n, dirCodes.length * 2)];
            }
        }

        private boolean sameFluidCell(int seedIdx, int candIdx) {
            int[] qw = activeSrc.quadWords();
            int[] sw = activeSrc.sidecarWords();
            int qa = seedIdx * Stream1SoaBuilder.WORDS_PER_QUAD;
            int qb = candIdx * Stream1SoaBuilder.WORDS_PER_QUAD;
            int sa = seedIdx * Stream1SoaBuilder.WORDS_PER_SIDECAR;
            int sb = candIdx * Stream1SoaBuilder.WORDS_PER_SIDECAR;
            return dirCodes[seedIdx] == dirCodes[candIdx]
                    && qw[qa + Stream1SoaBuilder.W_OY] == qw[qb + Stream1SoaBuilder.W_OY]
                    && qw[qa + Stream1SoaBuilder.W_PACKED_META] == qw[qb + Stream1SoaBuilder.W_PACKED_META]
                    && qw[qa + Stream1SoaBuilder.W_PACKED_COLOR] == qw[qb + Stream1SoaBuilder.W_PACKED_COLOR]
                    && qw[qa + Stream1SoaBuilder.W_PACKED_LIGHT] == qw[qb + Stream1SoaBuilder.W_PACKED_LIGHT]
                    && qw[qa + Stream1SoaBuilder.W_UV_ORIGIN_U] == qw[qb + Stream1SoaBuilder.W_UV_ORIGIN_U]
                    && qw[qa + Stream1SoaBuilder.W_UV_ORIGIN_V] == qw[qb + Stream1SoaBuilder.W_UV_ORIGIN_V]
                    && qw[qa + Stream1SoaBuilder.W_UV_AXIS_UU] == qw[qb + Stream1SoaBuilder.W_UV_AXIS_UU]
                    && qw[qa + Stream1SoaBuilder.W_UV_AXIS_UV] == qw[qb + Stream1SoaBuilder.W_UV_AXIS_UV]
                    && qw[qa + Stream1SoaBuilder.W_UV_AXIS_VU] == qw[qb + Stream1SoaBuilder.W_UV_AXIS_VU]
                    && qw[qa + Stream1SoaBuilder.W_UV_AXIS_VV] == qw[qb + Stream1SoaBuilder.W_UV_AXIS_VV]
                    && sw[sa + Stream1SoaBuilder.S_LOD_META] == sw[sb + Stream1SoaBuilder.S_LOD_META]
                    && sw[sa + Stream1SoaBuilder.S_CHAIN_META] == sw[sb + Stream1SoaBuilder.S_CHAIN_META];
        }

        private void acceptFluidRect(int seedIdx, int x, int z, int w, int h) {
            if (w == 1 && h == 1) {
                outSoa.copyEntryFrom(activeSrc, seedIdx);
                return;
            }
            byte dc = dirCodes[seedIdx];
            boolean uAlongX = (dc & 1) != 0;
            boolean euNeg = (dc & 2) != 0;
            boolean evNeg = (dc & 4) != 0;
            int spanU = uAlongX ? w : h;
            int spanV = uAlongX ? h : w;
            boolean negX = uAlongX ? euNeg : evNeg;
            boolean negZ = uAlongX ? evNeg : euNeg;
            float origX = negX ? (x + w) : x;
            float origZ = negZ ? (z + h) : z;
            int tiledAuxSpan = (spanU & 0xFF) | ((spanV & 0xFF) << 8);

            int[] qw = activeSrc.quadWords();
            int[] sw = activeSrc.sidecarWords();
            int qb = seedIdx * Stream1SoaBuilder.WORDS_PER_QUAD;
            int sb = seedIdx * Stream1SoaBuilder.WORDS_PER_SIDECAR;
            outSoa.addQuad(
                    origX,
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OY]),
                    origZ,
                    qw[qb + Stream1SoaBuilder.W_PACKED_META],
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUX]) * spanU,
                    0.0f,
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUZ]) * spanU,
                    qw[qb + Stream1SoaBuilder.W_PACKED_COLOR],
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVX]) * spanV,
                    0.0f,
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVZ]) * spanV,
                    qw[qb + Stream1SoaBuilder.W_PACKED_LIGHT],
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_UV_ORIGIN_U]),
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_UV_ORIGIN_V]),
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_UV_AXIS_UU]),
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_UV_AXIS_UV]),
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_UV_AXIS_VU]),
                    Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_UV_AXIS_VV]),
                    tiledAuxSpan,
                    0,
                    sw[sb + Stream1SoaBuilder.S_LOD_META],
                    sw[sb + Stream1SoaBuilder.S_CHAIN_META]);
        }
    }

    private static final ThreadLocal<FluidMergeScratch> SCRATCH =
            ThreadLocal.withInitial(FluidMergeScratch::new);

    private FluidQuadGreedyMerger() {
    }

    /** Merges eligible flat horizontal fluid quads directly inside {@link Stream1SoaBuilder} with zero heap allocations. */
    static int mergeSoa(Stream1SoaBuilder soa) {
        if (soa == null || soa.size() < 2) {
            return 0;
        }
        int originalSize = soa.size();
        FluidMergeScratch sc = SCRATCH.get();
        sc.table.reset();
        sc.outSoa.clear();
        sc.ensureQuadCapacity(originalSize);
        sc.activeSrc = soa;
        int[] qw = soa.quadWords();
        boolean anyMultiPlane = false;

        try {
            for (int i = 0; i < originalSize; i++) {
                int qb = i * Stream1SoaBuilder.WORDS_PER_QUAD;
                int dirCode = classifyFlatFluid(qw, qb);
                if (dirCode < 0) {
                    sc.table.addPassthrough(i);
                    continue;
                }
                float ox = Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OX]);
                float oz = Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_OZ]);
                float eux = Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUX]);
                float euz = Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUZ]);
                float evx = Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVX]);
                float evz = Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVZ]);
                float minX = Math.min(ox, ox + eux + evx);
                float minZ = Math.min(oz, oz + euz + evz);
                int ix = Math.round(minX);
                int iz = Math.round(minZ);
                if (ix < 0 || ix >= 16 || iz < 0 || iz >= 16
                        || Math.abs(minX - ix) > EPS || Math.abs(minZ - iz) > EPS) {
                    sc.table.addPassthrough(i);
                    continue;
                }
                sc.dirCodes[i] = (byte) dirCode;
                int yBits = qw[qb + Stream1SoaBuilder.W_OY];
                int packedKey = yBits ^ (dirCode * 0x9E3779B9);
                int pIdx = sc.table.getOrCreatePlane(packedKey);
                int[] grid = sc.table.planeGridAt(pIdx);
                int cellIdx = (iz << 4) | ix;
                if (grid[cellIdx] >= 0) {
                    sc.table.addPassthrough(i);
                    continue;
                }
                grid[cellIdx] = i;
                if (sc.table.incrementPlaneCount(pIdx) >= 2) {
                    anyMultiPlane = true;
                }
            }

            if (!anyMultiPlane) {
                return 0;
            }
            for (int i = 0; i < sc.table.passthroughCount(); i++) {
                sc.outSoa.copyEntryFrom(soa, sc.table.passthroughAt(i));
            }
            for (int p = 0; p < sc.table.planeCount(); p++) {
                PlanarGreedyMergeKernel.mergeIntGrid(
                        sc.table.planeGridAt(p),
                        PlanarGreedyMergeKernel.PlaneBucketTable.GRID_DIM,
                        PlanarGreedyMergeKernel.PlaneBucketTable.GRID_DIM,
                        sc.cellEq,
                        sc.rectConsumer);
            }
            int eliminated = originalSize - sc.outSoa.size();
            if (eliminated <= 0) {
                return 0;
            }
            soa.replaceFrom(sc.outSoa);
            return eliminated;
        } finally {
            sc.activeSrc = null;
            sc.table.reset();
            sc.outSoa.clear();
        }
    }

    /** Merges eligible flat horizontal fluid quads preserving lockstep {@link Stream1QuadList} pairing. */
    static Stream1QuadList merge(Stream1QuadList stream1) {
        if (stream1 == null || stream1.size() < 2) {
            return stream1 != null ? stream1 : Stream1QuadList.EMPTY;
        }
        Stream1SoaBuilder soa = SCRATCH.get().inSoa;
        soa.loadFrom(stream1.quads(), stream1.sidecars());
        if (mergeSoa(soa) == 0) {
            soa.clear();
            return stream1;
        }
        List<GeneralQuadLayout.GeneralQuad> quads = new java.util.ArrayList<>(soa.size());
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars =
                new java.util.ArrayList<>(soa.size());
        soa.writeToLists(quads, sidecars);
        soa.clear();
        return Stream1QuadList.of(quads, sidecars);
    }

    /** Convenience mutating wrapper kept for list-based unit tests. */
    static int mergeInPlace(List<GeneralQuadLayout.GeneralQuad> quads) {
        return mergeInPlace(quads, null);
    }

    /** In-place lockstep merge delegating to {@link #mergeSoa(Stream1SoaBuilder)}. */
    static int mergeInPlace(
            List<GeneralQuadLayout.GeneralQuad> quads,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars) {
        if (quads == null || quads.size() < 2) {
            return 0;
        }
        Stream1SoaBuilder soa = SCRATCH.get().inSoa;
        soa.loadFrom(quads, sidecars);
        int eliminated = mergeSoa(soa);
        if (eliminated > 0) {
            soa.writeToLists(quads, sidecars);
        }
        soa.clear();
        return eliminated;
    }

    private static int classifyFlatFluid(int[] qw, int qb) {
        int meta = qw[qb + Stream1SoaBuilder.W_PACKED_META];
        if (!GeneralQuadLayout.useSmoothLightGrid(meta)
                || GeneralQuadLayout.isTriangle(meta)
                || GeneralQuadLayout.isCameraRelative(meta)
                || GeneralQuadLayout.hasBakedVertexLight(meta)
                || qw[qb + Stream1SoaBuilder.W_BAKED_SHADE] != 0
                || qw[qb + Stream1SoaBuilder.W_AUX_FLAGS] != 0) {
            return -1;
        }
        float euy = Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUY]);
        float evy = Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVY]);
        if (Math.abs(euy) > EPS || Math.abs(evy) > EPS) {
            return -1;
        }
        int euDirX = unitAxisDir(Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUX]));
        int euDirZ = unitAxisDir(Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EUZ]));
        int evDirX = unitAxisDir(Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVX]));
        int evDirZ = unitAxisDir(Float.intBitsToFloat(qw[qb + Stream1SoaBuilder.W_EVZ]));
        boolean uIsX = euDirX != 0 && euDirZ == 0 && evDirX == 0 && evDirZ != 0;
        boolean uIsZ = euDirZ != 0 && euDirX == 0 && evDirZ == 0 && evDirX != 0;
        if (!uIsX && !uIsZ) {
            return -1;
        }
        int euNeg = (euDirX < 0 || euDirZ < 0) ? 2 : 0;
        int evNeg = (evDirX < 0 || evDirZ < 0) ? 4 : 0;
        return (uIsX ? 1 : 0) | euNeg | evNeg;
    }

    private static int unitAxisDir(float v) {
        if (Math.abs(v - 1.0f) <= EPS) {
            return 1;
        }
        if (Math.abs(v + 1.0f) <= EPS) {
            return -1;
        }
        return 0;
    }
}
