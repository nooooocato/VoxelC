package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.LodProfileLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.Stream1QuadList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Zero-scratch-allocation 6-direction 2D greedy merger for unit axial Stream 1 quads
 * (leaves shells, glass, etc.). Preserves UV orientation via 4-bit {@code greedySpanU/V}
 * in {@code StaticGeneralLodSidecar}.
 */
final class Stream1AxialGreedyMerger {

    private static final float EPS = 1e-4f;
    private static final float SLICE_EPS = 1e-2f;
    private static final int COHERENT_HASH_CLEAR_MASK =
            ~(StaticGeneralLodSidecarLayout.COHERENT_HASH_MASK << StaticGeneralLodSidecarLayout.COHERENT_HASH_SHIFT);
    private static final int DISALLOWED_PROFILE_ACTIONS = LodProfileLayout.ACTION_FAR_CULL
            | LodProfileLayout.ACTION_PLANE_COLLAPSE
            | LodProfileLayout.ACTION_CHAIN_STRETCH;

    private static final class MergeScratch {
        final Stream1QuadList.Builder out = Stream1QuadList.builder(512);
        int[] passthrough = new int[256];
        int[] planeKeys = new int[64];
        int[][] planeGrids = new int[64][];
        int[] planeCounts = new int[64];
        int[] htKeys = new int[128];
        int[] htVals = new int[128];
        int htMask = 127;
        int planeCount;

        MergeScratch() {
            Arrays.fill(htVals, -1);
        }

        void reset() {
            out.clear();
            if (planeCount > 0) {
                Arrays.fill(htVals, -1);
                planeCount = 0;
            }
        }

        int getOrCreatePlane(int packedKey) {
            if ((planeCount + 1) * 10 >= htKeys.length * 7) {
                rehash(htKeys.length * 2);
            }
            int idx = mix(packedKey) & htMask;
            while (htVals[idx] >= 0) {
                if (htKeys[idx] == packedKey) {
                    return htVals[idx];
                }
                idx = (idx + 1) & htMask;
            }
            int pIdx = planeCount++;
            if (pIdx >= planeKeys.length) {
                int newLen = planeKeys.length * 2;
                planeKeys = Arrays.copyOf(planeKeys, newLen);
                planeGrids = Arrays.copyOf(planeGrids, newLen);
                planeCounts = Arrays.copyOf(planeCounts, newLen);
            }
            planeKeys[pIdx] = packedKey;
            planeCounts[pIdx] = 0;
            int[] grid = planeGrids[pIdx];
            if (grid == null) {
                grid = new int[256];
                planeGrids[pIdx] = grid;
            }
            Arrays.fill(grid, -1);
            htKeys[idx] = packedKey;
            htVals[idx] = pIdx;
            return pIdx;
        }

        private void rehash(int newCap) {
            htKeys = new int[newCap];
            htVals = new int[newCap];
            Arrays.fill(htVals, -1);
            htMask = newCap - 1;
            for (int i = 0; i < planeCount; i++) {
                int k = planeKeys[i];
                int idx = mix(k) & htMask;
                while (htVals[idx] >= 0) {
                    idx = (idx + 1) & htMask;
                }
                htKeys[idx] = k;
                htVals[idx] = i;
            }
        }

        private static int mix(int k) {
            int h = k * 0x9E3779B9;
            return h ^ (h >>> 16);
        }
    }

    private static final ThreadLocal<MergeScratch> SCRATCH = ThreadLocal.withInitial(MergeScratch::new);

    private Stream1AxialGreedyMerger() {
    }

    /** In-place lockstep merge for mutable lists (zero intermediate map/key/grid heap allocations). */
    static void mergeInPlace(
            List<GeneralQuadLayout.GeneralQuad> quads,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars,
            CompiledLodTable lodTable) {
        if (quads == null || quads.size() < 2) {
            return;
        }
        int originalSize = quads.size();
        MergeScratch sc = SCRATCH.get();
        sc.reset();
        int passCount = 0;
        boolean anyMultiPlane = false;
        try {
            for (int i = 0; i < originalSize; i++) {
                GeneralQuadLayout.GeneralQuad q = quads.get(i);
                StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sidecar = sidecars.get(i);
                int packedKey = -1;
                int gu = -1, gv = -1;
                if (isEligible(q, sidecar, lodTable)) {
                    int uCode = unitAxisCode(q.edgeUX(), q.edgeUY(), q.edgeUZ());
                    int vCode = unitAxisCode(q.edgeVX(), q.edgeVY(), q.edgeVZ());
                    if (uCode >= 0 && vCode >= 0) {
                        int uAxis = uCode >>> 1, vAxis = vCode >>> 1;
                        if (uAxis != vAxis) {
                            int nAxis = 3 - uAxis - vAxis;
                            boolean uPos = (uCode & 1) != 0, vPos = (vCode & 1) != 0;
                            float origU = axisComp(q.originX(), q.originY(), q.originZ(), uAxis);
                            float origV = axisComp(q.originX(), q.originY(), q.originZ(), vAxis);
                            float origN = axisComp(q.originX(), q.originY(), q.originZ(), nAxis);
                            int ou = Math.round(origU), ov = Math.round(origV), sliceKey = Math.round(origN * 16.0f);
                            if (Math.abs(origU - ou) <= EPS && Math.abs(origV - ov) <= EPS
                                    && Math.abs(origN * 16.0f - sliceKey) <= SLICE_EPS) {
                                int cellU = uPos ? ou : (ou - 1), cellV = vPos ? ov : (ov - 1);
                                if (cellU >= 0 && cellU < 16 && cellV >= 0 && cellV < 16) {
                                    gu = cellU; gv = cellV;
                                    packedKey = packPlaneKey(nAxis, uAxis, uPos, vAxis, vPos, sliceKey);
                                }
                            }
                        }
                    }
                }
                if (packedKey == -1) {
                    if (passCount >= sc.passthrough.length) {
                        sc.passthrough = Arrays.copyOf(sc.passthrough, sc.passthrough.length * 2);
                    }
                    sc.passthrough[passCount++] = i;
                    continue;
                }
                int pIdx = sc.getOrCreatePlane(packedKey);
                int[] grid = sc.planeGrids[pIdx];
                int cellIdx = (gv << 4) | gu;
                if (grid[cellIdx] >= 0) {
                    if (passCount >= sc.passthrough.length) {
                        sc.passthrough = Arrays.copyOf(sc.passthrough, sc.passthrough.length * 2);
                    }
                    sc.passthrough[passCount++] = i;
                    continue;
                }
                grid[cellIdx] = i;
                if (++sc.planeCounts[pIdx] >= 2) {
                    anyMultiPlane = true;
                }
            }
            if (sc.planeCount == 0 || !anyMultiPlane) {
                return;
            }
            Stream1QuadList.Builder out = sc.out;
            for (int i = 0; i < passCount; i++) {
                int idx = sc.passthrough[i];
                out.add(quads.get(idx), sidecars.get(idx));
            }
            for (int p = 0; p < sc.planeCount; p++) {
                emitMergedPlane(sc.planeKeys[p], sc.planeGrids[p], quads, sidecars, out);
            }
            quads.clear();
            quads.addAll(out.mutableQuads());
            sidecars.clear();
            sidecars.addAll(out.mutableSidecars());
        } finally {
            sc.reset();
        }
    }

    /** Merges coplanar axial Stream 1 faces in 2D within the section's 16x16 grid per plane. */
    static Stream1QuadList merge(Stream1QuadList stream1, CompiledLodTable lodTable) {
        if (stream1 == null || stream1.size() < 2) {
            return stream1 != null ? stream1 : Stream1QuadList.EMPTY;
        }
        List<GeneralQuadLayout.GeneralQuad> quads = new ArrayList<>(stream1.quads());
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars = new ArrayList<>(stream1.sidecars());
        mergeInPlace(quads, sidecars, lodTable);
        return Stream1QuadList.of(quads, sidecars);
    }

    private static int packPlaneKey(int nAxis, int uAxis, boolean uPos, int vAxis, boolean vPos, int sliceKey) {
        return ((sliceKey + 1024) & 0x7FF)
                | (nAxis << 11)
                | (uAxis << 13)
                | (vAxis << 15)
                | (uPos ? (1 << 17) : 0)
                | (vPos ? (1 << 18) : 0);
    }

    private static boolean sameMergeKey(
            GeneralQuadLayout.GeneralQuad a, StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sa,
            GeneralQuadLayout.GeneralQuad b, StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sb) {
        return a.packedMeta() == b.packedMeta()
                && a.packedColor() == b.packedColor()
                && a.packedLight() == b.packedLight()
                && a.bakedShadeOrAux() == b.bakedShadeOrAux()
                && a.auxFlags() == b.auxFlags()
                && (sa.lodMeta() & COHERENT_HASH_CLEAR_MASK) == (sb.lodMeta() & COHERENT_HASH_CLEAR_MASK)
                && normFloatBits(a.uvOriginU()) == normFloatBits(b.uvOriginU())
                && normFloatBits(a.uvOriginV()) == normFloatBits(b.uvOriginV())
                && normFloatBits(a.uvAxisUU()) == normFloatBits(b.uvAxisUU())
                && normFloatBits(a.uvAxisUV()) == normFloatBits(b.uvAxisUV())
                && normFloatBits(a.uvAxisVU()) == normFloatBits(b.uvAxisVU())
                && normFloatBits(a.uvAxisVV()) == normFloatBits(b.uvAxisVV());
    }

    private static boolean isEligible(
            GeneralQuadLayout.GeneralQuad q,
            StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sidecar,
            CompiledLodTable lodTable
    ) {
        int meta = q.packedMeta();
        if (GeneralQuadLayout.isTriangle(meta)
                || GeneralQuadLayout.isCameraRelative(meta)
                || GeneralQuadLayout.disableDirShade(meta)) {
            return false;
        }
        int lodMeta = sidecar.lodMeta();
        if (sidecar.chainMeta() != 0 || StaticGeneralLodSidecarLayout.canStretch(lodMeta)) {
            return false;
        }
        if (StaticGeneralLodSidecarLayout.greedySpanU(lodMeta) != 1
                || StaticGeneralLodSidecarLayout.greedySpanV(lodMeta) != 1) {
            return false;
        }
        int pid = GeneralQuadLayout.hasLodSidecar(meta)
                ? StaticGeneralLodSidecarLayout.lodProfileId(lodMeta)
                : GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
        if (pid != GeneralQuadLayout.CUTOUT_LOD_PROTECTED) {
            if (lodTable == null || pid >= lodTable.gpuProfileCount()) {
                return false;
            }
            if ((lodTable.gpuProfileActionFlags(pid) & DISALLOWED_PROFILE_ACTIONS) != 0) {
                return false;
            }
        }
        if (GeneralQuadLayout.hasBakedVertexLight(meta)) {
            return isUniform4Bytes(q.bakedShadeOrAux()) && isUniform4Bytes(q.auxFlags());
        }
        return true;
    }

    private static boolean isUniform4Bytes(int word) {
        int b = word & 0xFF;
        int expected = b | (b << 8) | (b << 16) | (b << 24);
        return word == expected;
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

    private static int normFloatBits(float f) {
        return Float.floatToRawIntBits(f == 0.0f ? 0.0f : f);
    }

    private static void emitMergedPlane(
            int planeKey,
            int[] grid,
            List<GeneralQuadLayout.GeneralQuad> quads,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars,
            Stream1QuadList.Builder out
    ) {
        int uAxis = (planeKey >>> 13) & 0x3;
        int vAxis = (planeKey >>> 15) & 0x3;
        boolean uPos = (planeKey & (1 << 17)) != 0;
        boolean vPos = (planeKey & (1 << 18)) != 0;
        for (int gv = 0; gv < 16; gv++) {
            int rowBase = gv << 4;
            for (int gu = 0; gu < 16; gu++) {
                int seedIdx = grid[rowBase | gu];
                if (seedIdx < 0) {
                    continue;
                }
                GeneralQuadLayout.GeneralQuad q = quads.get(seedIdx);
                StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sc = sidecars.get(seedIdx);
                int w = 1;
                while (gu + w < 16) {
                    int candIdx = grid[rowBase | (gu + w)];
                    if (candIdx < 0 || !sameMergeKey(q, sc, quads.get(candIdx), sidecars.get(candIdx))) {
                        break;
                    }
                    w++;
                }
                int h = 1;
                outer:
                while (gv + h < 16) {
                    int hRow = (gv + h) << 4;
                    for (int du = 0; du < w; du++) {
                        int candIdx = grid[hRow | (gu + du)];
                        if (candIdx < 0 || !sameMergeKey(q, sc, quads.get(candIdx), sidecars.get(candIdx))) {
                            break outer;
                        }
                    }
                    h++;
                }

                for (int dv = 0; dv < h; dv++) {
                    int cRow = (gv + dv) << 4;
                    for (int du = 0; du < w; du++) {
                        grid[cRow | (gu + du)] = -1;
                    }
                }

                if (w == 1 && h == 1) {
                    out.add(q, sc);
                    continue;
                }

                float origU = uPos ? gu : (gu + w);
                float origV = vPos ? gv : (gv + h);
                float ox = uAxis == 0 ? origU : (vAxis == 0 ? origV : q.originX());
                float oy = uAxis == 1 ? origU : (vAxis == 1 ? origV : q.originY());
                float oz = uAxis == 2 ? origU : (vAxis == 2 ? origV : q.originZ());

                int mergedMeta = GeneralQuadLayout.withHasLodSidecar(q.packedMeta(), true);
                int mergedLodMeta = StaticGeneralLodSidecarLayout.withGreedySpan(sc.lodMeta(), w, h);
                out.add(new GeneralQuadLayout.GeneralQuad(
                        ox, oy, oz, mergedMeta,
                        q.edgeUX() * w, q.edgeUY() * w, q.edgeUZ() * w, q.packedColor(),
                        q.edgeVX() * h, q.edgeVY() * h, q.edgeVZ() * h, q.packedLight(),
                        q.uvOriginU(), q.uvOriginV(),
                        q.uvAxisUU(), q.uvAxisUV(),
                        q.uvAxisVU(), q.uvAxisVV(),
                        q.bakedShadeOrAux(), q.auxFlags()),
                        new StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar(mergedLodMeta, 0));
            }
        }
    }
}
