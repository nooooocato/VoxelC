package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.LodProfileLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.Stream1QuadList;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * All-6-direction 2D greedy merger for unit axial Stream 1 quads (leaves shells, glass, etc.).
 * Preserves UV orientation via 4-bit {@code greedySpanU/V} in {@code StaticGeneralLodSidecar}.
 */
final class Stream1AxialGreedyMerger {

    private static final float EPS = 1e-4f;
    private static final float SLICE_EPS = 1e-2f;
    private static final int COHERENT_HASH_CLEAR_MASK =
            ~(StaticGeneralLodSidecarLayout.COHERENT_HASH_MASK << StaticGeneralLodSidecarLayout.COHERENT_HASH_SHIFT);
    private static final int DISALLOWED_PROFILE_ACTIONS = LodProfileLayout.ACTION_FAR_CULL
            | LodProfileLayout.ACTION_PLANE_COLLAPSE
            | LodProfileLayout.ACTION_CHAIN_STRETCH;

    private record PlaneBucketKey(
            int nAxis,
            int uAxis,
            boolean uPos,
            int vAxis,
            boolean vPos,
            int sliceKey
    ) {
    }

    private record MergeKey(
            int packedMeta,
            int packedColor,
            int packedLight,
            int bakedShadeOrAux,
            int auxFlags,
            int uvOrigU,
            int uvOrigV,
            int uvAxisUU,
            int uvAxisUV,
            int uvAxisVU,
            int uvAxisVV,
            int maskedLodMeta
    ) {
    }

    private record CellEntry(
            GeneralQuadLayout.GeneralQuad quad,
            StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sidecar,
            MergeKey key
    ) {
    }

    private Stream1AxialGreedyMerger() {
    }

    /** In-place lockstep merge for mutable lists (avoids intermediate {@link Stream1QuadList} copies). */
    static void mergeInPlace(
            List<GeneralQuadLayout.GeneralQuad> quads,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars,
            CompiledLodTable lodTable) {
        if (quads == null || quads.size() < 2) {
            return;
        }
        int originalSize = quads.size();
        Map<PlaneBucketKey, CellEntry[][]> planes = null;
        List<CellEntry> passthrough = null;
        for (int i = 0; i < originalSize; i++) {
            GeneralQuadLayout.GeneralQuad q = quads.get(i);
            StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sidecar = sidecars.get(i);
            PlaneBucketKey planeKey = null;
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
                                planeKey = new PlaneBucketKey(nAxis, uAxis, uPos, vAxis, vPos, sliceKey);
                            }
                        }
                    }
                }
            }
            if (planeKey == null) {
                if (passthrough == null) passthrough = new ArrayList<>();
                passthrough.add(new CellEntry(q, sidecar, null));
                continue;
            }
            if (planes == null) planes = new HashMap<>();
            CellEntry[][] grid = planes.computeIfAbsent(planeKey, _ -> new CellEntry[16][16]);
            if (grid[gv][gu] != null) {
                if (passthrough == null) passthrough = new ArrayList<>();
                passthrough.add(new CellEntry(q, sidecar, null));
                continue;
            }
            MergeKey mergeKey = new MergeKey(
                    q.packedMeta(), q.packedColor(), q.packedLight(), q.bakedShadeOrAux(), q.auxFlags(),
                    normFloatBits(q.uvOriginU()), normFloatBits(q.uvOriginV()),
                    normFloatBits(q.uvAxisUU()), normFloatBits(q.uvAxisUV()),
                    normFloatBits(q.uvAxisVU()), normFloatBits(q.uvAxisVV()),
                    sidecar.lodMeta() & COHERENT_HASH_CLEAR_MASK);
            grid[gv][gu] = new CellEntry(q, sidecar, mergeKey);
        }
        if (planes == null) {
            return;
        }
        Stream1QuadList.Builder out = Stream1QuadList.builder(originalSize);
        if (passthrough != null) {
            for (CellEntry entry : passthrough) {
                out.add(entry.quad(), entry.sidecar());
            }
        }
        for (Map.Entry<PlaneBucketKey, CellEntry[][]> entry : planes.entrySet()) {
            emitMergedPlane(entry.getKey(), entry.getValue(), out);
        }
        quads.clear();
        quads.addAll(out.mutableQuads());
        sidecars.clear();
        sidecars.addAll(out.mutableSidecars());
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
            PlaneBucketKey plane,
            CellEntry[][] grid,
            Stream1QuadList.Builder out
    ) {
        for (int gv = 0; gv < 16; gv++) {
            for (int gu = 0; gu < 16; gu++) {
                CellEntry seed = grid[gv][gu];
                if (seed == null) {
                    continue;
                }
                MergeKey key = seed.key();
                int w = 1;
                while (gu + w < 16 && grid[gv][gu + w] != null && key.equals(grid[gv][gu + w].key())) {
                    w++;
                }
                int h = 1;
                outer:
                while (gv + h < 16) {
                    for (int du = 0; du < w; du++) {
                        CellEntry candidate = grid[gv + h][gu + du];
                        if (candidate == null || !key.equals(candidate.key())) {
                            break outer;
                        }
                    }
                    h++;
                }

                for (int dv = 0; dv < h; dv++) {
                    for (int du = 0; du < w; du++) {
                        grid[gv + dv][gu + du] = null;
                    }
                }

                if (w == 1 && h == 1) {
                    out.add(seed.quad(), seed.sidecar());
                    continue;
                }

                GeneralQuadLayout.GeneralQuad q = seed.quad();
                float origU = plane.uPos() ? gu : (gu + w);
                float origV = plane.vPos() ? gv : (gv + h);
                float ox = plane.uAxis() == 0 ? origU : (plane.vAxis() == 0 ? origV : q.originX());
                float oy = plane.uAxis() == 1 ? origU : (plane.vAxis() == 1 ? origV : q.originY());
                float oz = plane.uAxis() == 2 ? origU : (plane.vAxis() == 2 ? origV : q.originZ());

                int mergedMeta = GeneralQuadLayout.withHasLodSidecar(q.packedMeta(), true);
                int mergedLodMeta = StaticGeneralLodSidecarLayout.withGreedySpan(seed.sidecar().lodMeta(), w, h);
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
