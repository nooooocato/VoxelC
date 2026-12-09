package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import dev.voxelc.core.lod.Stream1QuadList;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 2D greedy merger for flat, axis-aligned, non-emissive fluid quads inside a 16x16x16 section
 * operating directly on lockstep {@link Stream1QuadList} containers.
 */
final class FluidQuadGreedyMerger {

    private static final float EPS = 1e-4f;

    private record MergeBucketKey(
            int yBits,
            int packedMeta,
            int packedColor,
            int packedLight,
            int euDirX,
            int euDirZ,
            int evDirX,
            int evDirZ,
            int uvOrigUBits,
            int uvOrigVBits,
            int uvAxisUUBits,
            int uvAxisUVBits,
            int uvAxisVUBits,
            int uvAxisVVBits,
            int lodMeta,
            int chainMeta
    ) {
    }

    private record GridCell(
            GeneralQuadLayout.GeneralQuad quad,
            StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sidecar
    ) {
    }

    private static final ThreadLocal<Stream1QuadList.Builder> MERGE_BUILDER_POOL =
            ThreadLocal.withInitial(() -> Stream1QuadList.builder(256));

    private FluidQuadGreedyMerger() {
    }

    /** Merges eligible flat horizontal fluid quads preserving lockstep {@link Stream1QuadList} pairing. */
    static Stream1QuadList merge(Stream1QuadList stream1) {
        if (stream1 == null || stream1.size() < 2) {
            return stream1 != null ? stream1 : Stream1QuadList.EMPTY;
        }
        List<GeneralQuadLayout.GeneralQuad> quads = new java.util.ArrayList<>(stream1.quads());
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars =
                new java.util.ArrayList<>(stream1.sidecars());
        if (mergeInPlace(quads, sidecars) == 0) {
            return stream1;
        }
        return Stream1QuadList.of(quads, sidecars);
    }

    /** Convenience mutating wrapper kept for list-based unit tests. */
    static int mergeInPlace(List<GeneralQuadLayout.GeneralQuad> quads) {
        return mergeInPlace(quads, null);
    }

    /** In-place lockstep merge eliminating intermediate {@link Stream1QuadList} copies. */
    static int mergeInPlace(
            List<GeneralQuadLayout.GeneralQuad> quads,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars
    ) {
        if (quads == null || quads.size() < 2) {
            return 0;
        }
        int originalSize = quads.size();
        boolean hasSidecars = sidecars != null && sidecars.size() == originalSize;
        Map<MergeBucketKey, GridCell[][]> buckets = null;
        Stream1QuadList.Builder result = null;
        try {
            for (int i = 0; i < originalSize; i++) {
                GeneralQuadLayout.GeneralQuad q = quads.get(i);
                StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar sidecar =
                        hasSidecars ? sidecars.get(i) : StaticGeneralLodSidecarLayout.EMPTY;
                int cellX = -1;
                int cellZ = -1;
                MergeBucketKey key = null;

                if (isMergeCandidate(q)) {
                    int euDirX = unitAxisDir(q.edgeUX());
                    int euDirZ = unitAxisDir(q.edgeUZ());
                    int evDirX = unitAxisDir(q.edgeVX());
                    int evDirZ = unitAxisDir(q.edgeVZ());
                    boolean uIsX = euDirX != 0 && euDirZ == 0 && evDirX == 0 && evDirZ != 0;
                    boolean uIsZ = euDirZ != 0 && euDirX == 0 && evDirZ == 0 && evDirX != 0;
                    if (uIsX || uIsZ) {
                        float minX = Math.min(q.originX(), q.originX() + q.edgeUX() + q.edgeVX());
                        float minZ = Math.min(q.originZ(), q.originZ() + q.edgeUZ() + q.edgeVZ());
                        int ix = Math.round(minX);
                        int iz = Math.round(minZ);
                        if (ix >= 0 && ix < 16 && iz >= 0 && iz < 16
                                && Math.abs(minX - ix) <= EPS && Math.abs(minZ - iz) <= EPS) {
                            cellX = ix;
                            cellZ = iz;
                            key = new MergeBucketKey(
                                    Float.floatToRawIntBits(q.originY()),
                                    q.packedMeta(),
                                    q.packedColor(),
                                    q.packedLight(),
                                    euDirX, euDirZ,
                                    evDirX, evDirZ,
                                    Float.floatToRawIntBits(q.uvOriginU()),
                                    Float.floatToRawIntBits(q.uvOriginV()),
                                    Float.floatToRawIntBits(q.uvAxisUU()),
                                    Float.floatToRawIntBits(q.uvAxisUV()),
                                    Float.floatToRawIntBits(q.uvAxisVU()),
                                    Float.floatToRawIntBits(q.uvAxisVV()),
                                    sidecar.lodMeta(),
                                    sidecar.chainMeta());
                        }
                    }
                }

                if (key != null) {
                    if (buckets == null) {
                        buckets = new HashMap<>(4);
                        result = MERGE_BUILDER_POOL.get();
                        result.clear();
                        for (int p = 0; p < i; p++) {
                            result.add(quads.get(p), hasSidecars ? sidecars.get(p) : StaticGeneralLodSidecarLayout.EMPTY);
                        }
                    }
                    GridCell[][] grid = buckets.computeIfAbsent(key, _ -> new GridCell[16][16]);
                    if (grid[cellZ][cellX] == null) {
                        grid[cellZ][cellX] = new GridCell(q, sidecar);
                    } else {
                        result.add(q, sidecar);
                    }
                } else if (result != null) {
                    result.add(q, sidecar);
                }
            }

            if (buckets == null) {
                return 0;
            }
            for (Map.Entry<MergeBucketKey, GridCell[][]> entry : buckets.entrySet()) {
                emitMergedGrid(entry.getKey(), entry.getValue(), result);
            }
            if (result.size() == originalSize) {
                return 0;
            }
            quads.clear();
            quads.addAll(result.mutableQuads());
            if (hasSidecars) {
                sidecars.clear();
                sidecars.addAll(result.mutableSidecars());
            }
            return originalSize - quads.size();
        } finally {
            if (result != null) {
                result.clear();
            }
        }
    }

    private static boolean isMergeCandidate(GeneralQuadLayout.GeneralQuad q) {
        int meta = q.packedMeta();
        return GeneralQuadLayout.useSmoothLightGrid(meta)
                && !GeneralQuadLayout.isTriangle(meta)
                && !GeneralQuadLayout.isCameraRelative(meta)
                && !GeneralQuadLayout.hasBakedVertexLight(meta)
                && q.bakedShadeOrAux() == 0
                && q.auxFlags() == 0
                && Math.abs(q.edgeUY()) <= EPS
                && Math.abs(q.edgeVY()) <= EPS;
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

    private static void emitMergedGrid(
            MergeBucketKey key,
            GridCell[][] grid,
            Stream1QuadList.Builder out) {
        boolean uAlongX = key.euDirX() != 0;
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                GridCell seedCell = grid[z][x];
                if (seedCell == null) {
                    continue;
                }
                int w = 1;
                while (x + w < 16 && grid[z][x + w] != null) {
                    w++;
                }
                int h = 1;
                outer:
                while (z + h < 16) {
                    for (int dx = 0; dx < w; dx++) {
                        if (grid[z + h][x + dx] == null) {
                            break outer;
                        }
                    }
                    h++;
                }

                for (int dz = 0; dz < h; dz++) {
                    for (int dx = 0; dx < w; dx++) {
                        grid[z + dz][x + dx] = null;
                    }
                }

                if (w == 1 && h == 1) {
                    out.add(seedCell.quad(), seedCell.sidecar());
                    continue;
                }

                GeneralQuadLayout.GeneralQuad seed = seedCell.quad();
                int spanU = uAlongX ? w : h;
                int spanV = uAlongX ? h : w;
                float origX = (key.euDirX() < 0 || key.evDirX() < 0) ? (x + w) : x;
                float origZ = (key.euDirZ() < 0 || key.evDirZ() < 0) ? (z + h) : z;
                int tiledAuxSpan = (spanU & 0xFF) | ((spanV & 0xFF) << 8);

                out.add(new GeneralQuadLayout.GeneralQuad(
                        origX,
                        seed.originY(),
                        origZ,
                        seed.packedMeta(),
                        seed.edgeUX() * spanU,
                        0.0f,
                        seed.edgeUZ() * spanU,
                        seed.packedColor(),
                        seed.edgeVX() * spanV,
                        0.0f,
                        seed.edgeVZ() * spanV,
                        seed.packedLight(),
                        seed.uvOriginU(),
                        seed.uvOriginV(),
                        seed.uvAxisUU(),
                        seed.uvAxisUV(),
                        seed.uvAxisVU(),
                        seed.uvAxisVV(),
                        tiledAuxSpan,
                        0), seedCell.sidecar());
            }
        }
    }
}
