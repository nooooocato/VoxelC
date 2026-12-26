package dev.voxelc.adapter.world;

import dev.voxelc.lod.BskSurvivalCodec;
import dev.voxelc.lod.DynamicModelTopologyCache;
import dev.voxelc.lod.ModelPrototype;
import dev.voxelc.lod.Stream1BskRules;
import dev.voxelc.lod.Stream1InputQuadBuffer;
import dev.voxelc.lod.Stream1LodConfig;
import dev.voxelc.lod.Stream1QuadEncoder;
import dev.voxelc.lod.Stream1QuadList;
import dev.voxelc.lod.Stream1SectionScratch;
import dev.voxelc.lod.TopologicalQuadClassifier;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.meshing.SectionExtractScratch;
import dev.voxelc.schema.meshing.VoxelCoords;
import java.util.Set;

/**
 * Package-private Stream 1 static model baking helper for {@link SubchunkExtractor} implementing
 * Phase 4b {@code BSK-on-80B} rules ({@code [DEC-20261212-01]}): conservative 2-shell {@code 18^3}
 * SWAR canopy erosion, strict {@code CUBE_GLASS} inner-wall culling, V1/V2 vine retraction,
 * progressive plane ranks, cell-level emissive pairing, and dynamic content-hash LRU
 * classification.
 */
final class SubchunkStream1Baker {

    private SubchunkStream1Baker() {}

    static void bakeStaticCellFromBuffer(
            SubchunkExtractor.SubchunkSource source,
            Stream1LodConfig lodConfig,
            DynamicModelTopologyCache topologyCache,
            Stream1SectionScratch stream1Scratch,
            int cellToken,
            int x,
            int y,
            int z,
            int pIdx,
            int coreIdx,
            String blockId,
            Set<String> blockTags,
            Stream1InputQuadBuffer cellBuf,
            int[] idxScratch,
            int[] keyScratch,
            boolean[] glassFullCube,
            int[] glassStateHash,
            boolean[] solidOpaque,
            boolean isVineCell,
            int vineRankFromTop,
            int vineBelowCount,
            Stream1QuadList.Builder stream1Builder) {
        int count = cellBuf.size();
        if (count == 0) {
            return;
        }
        Stream1LodConfig cfg = lodConfig != null ? lodConfig : Stream1LodConfig.DEFAULTS;
        boolean structuralLattice = source.isStructuralLattice(x, y, z);
        int stateEmission = source.stateLightEmission(x, y, z);
        boolean cellEmissivePaired =
                Stream1BskRules.resolveCellEmissivePaired(
                        source.isEmissiveProtect(x, y, z), stateEmission, cellBuf);
        boolean disableVolumetric = cfg.isVolumetricDisabled(blockTags);
        boolean hasVolumetricFlag = (cellToken & SectionExtractScratch.FLAG_VOLUMETRIC) != 0;

        if (cfg.isDisabledBlock(blockId, blockTags) || (disableVolumetric && hasVolumetricFlag)) {
            Stream1QuadEncoder.encodeCellQuadsInto(
                    cellBuf,
                    null,
                    count,
                    structuralLattice,
                    cellEmissivePaired,
                    0,
                    false,
                    stream1Builder,
                    SubchunkExtractor.MAX_STREAM1_QUADS);
            return;
        }

        boolean lightEmitting =
                cellEmissivePaired || (cellToken & SectionExtractScratch.FLAG_LIGHT_EMITTING) != 0;
        if (!lightEmitting
                && TopologicalQuadClassifier.isSealedCavityCell(stream1Scratch, x, y, z)) {
            return;
        }

        float overrideMeters = cfg.resolveSurvivalOverrideMeters(blockId, blockTags);
        if (overrideMeters >= 0.0f && !cellEmissivePaired) {
            int overrideKey = BskSurvivalCodec.encodeMeters(overrideMeters);
            if (overrideKey == BskSurvivalCodec.KEY_CULLED) {
                return;
            }
            for (int i = 0; i < count; i++) {
                keyScratch[i] = overrideKey;
            }
            Stream1QuadEncoder.encodeCellQuadsWithKeysInto(
                    cellBuf,
                    null,
                    keyScratch,
                    count,
                    structuralLattice,
                    false,
                    false,
                    stream1Builder,
                    SubchunkExtractor.MAX_STREAM1_QUADS);
            return;
        }

        boolean isVolumetric = hasVolumetricFlag && !disableVolumetric;
        ModelPrototype proto = source.modelPrototype(x, y, z);
        if (isVolumetric || proto == ModelPrototype.CUBE_VOLUMETRIC) {
            bakeFourShellCanopy(
                    stream1Scratch,
                    cfg,
                    x,
                    y,
                    z,
                    cellBuf,
                    structuralLattice,
                    cellEmissivePaired,
                    stream1Builder);
            return;
        }

        boolean strictGlass = glassFullCube[pIdx] && proto == ModelPrototype.CUBE_GLASS;
        if (strictGlass) {
            bakeStrictCubeGlass(
                    source,
                    cfg,
                    x,
                    y,
                    z,
                    pIdx,
                    cellBuf,
                    idxScratch,
                    keyScratch,
                    glassFullCube,
                    glassStateHash,
                    solidOpaque,
                    structuralLattice,
                    cellEmissivePaired,
                    stream1Builder);
            return;
        }

        if (proto == ModelPrototype.UNKNOWN && topologyCache != null) {
            DynamicModelTopologyCache.Entry cached =
                    topologyCache.classifyOrGet(cellBuf, x, y, z, false, cfg);
            proto = cached.prototype();
        }

        if (cellEmissivePaired) {
            // Cell-level emissive lifetime pairing: every quad in lantern/torch/fire (light >= 4)
            // inherits full survival.
            Stream1QuadEncoder.encodeCellQuadsInto(
                    cellBuf,
                    null,
                    count,
                    structuralLattice,
                    true,
                    0,
                    false,
                    stream1Builder,
                    SubchunkExtractor.MAX_STREAM1_QUADS);
            return;
        }

        int strandLen = vineRankFromTop + vineBelowCount + 1;
        boolean verticalChain =
                isVineCell
                        && (proto == ModelPrototype.FLAT_SHEET
                                || proto == ModelPrototype.UNKNOWN
                                || (proto == ModelPrototype.CROSS && strandLen >= 2));
        if (verticalChain) {
            int vineKey =
                    Stream1BskRules.computeVineSurvivalKey(
                            vineRankFromTop,
                            strandLen,
                            cfg.vineChainMeters(),
                            cfg.vineRetractionMode());
            for (int i = 0; i < count; i++) {
                keyScratch[i] = vineKey;
            }
            Stream1QuadEncoder.encodeCellQuadsWithKeysInto(
                    cellBuf,
                    null,
                    keyScratch,
                    count,
                    structuralLattice,
                    false,
                    false,
                    stream1Builder,
                    SubchunkExtractor.MAX_STREAM1_QUADS);
            return;
        }

        if (proto == ModelPrototype.CROSS
                || proto == ModelPrototype.CROP_GRID
                || proto == ModelPrototype.FIRE_MULTIPLANE) {
            Stream1BskRules.assignPlaneRanks(cellBuf, idxScratch);
            boolean prominentCross = proto == ModelPrototype.CROSS && hasTallCrossQuad(cellBuf);
            for (int i = 0; i < count; i++) {
                int rank = idxScratch[i];
                keyScratch[i] =
                        switch (proto) {
                            case CROSS ->
                                    Stream1BskRules.computeCrossPlaneSurvivalKey(
                                            rank, prominentCross, cfg);
                            case CROP_GRID ->
                                    Stream1BskRules.computeCropPlaneSurvivalKey(rank, cfg);
                            default -> Stream1BskRules.computeFirePlaneSurvivalKey(rank, cfg);
                        };
            }
            Stream1QuadEncoder.encodeCellQuadsWithKeysInto(
                    cellBuf,
                    null,
                    keyScratch,
                    count,
                    structuralLattice,
                    false,
                    false,
                    stream1Builder,
                    SubchunkExtractor.MAX_STREAM1_QUADS);
            return;
        }

        Stream1QuadEncoder.encodeCellQuadsInto(
                cellBuf,
                null,
                count,
                structuralLattice,
                false,
                0,
                stream1Builder,
                SubchunkExtractor.MAX_STREAM1_QUADS);
    }

    private static void bakeFourShellCanopy(
            Stream1SectionScratch stream1Scratch,
            Stream1LodConfig cfg,
            int x,
            int y,
            int z,
            Stream1InputQuadBuffer cellBuf,
            boolean structuralLattice,
            boolean emissiveProtect,
            Stream1QuadList.Builder stream1Builder) {
        int cellShell = TopologicalQuadClassifier.canopyFourShellDepth(stream1Scratch, x, y, z);
        if (cellShell >= 4) {
            return;
        }
        int count = cellBuf.size();
        int shell1Key = BskSurvivalCodec.encodeMeters(cfg.shell1BackplateMeters());
        int shell2Key = BskSurvivalCodec.encodeMeters(Stream1BskRules.DEFAULT_SHELL2_METERS);
        int shell3Key = BskSurvivalCodec.encodeMeters(Stream1BskRules.DEFAULT_SHELL3_METERS);
        for (int i = 0; i < count; i++) {
            QuadDirection geoDir =
                    Stream1BskRules.resolveGeometricAxialDirection(
                            cellBuf.cardinalHint(i),
                            cellBuf.p0x(i),
                            cellBuf.p0y(i),
                            cellBuf.p0z(i),
                            cellBuf.p1x(i),
                            cellBuf.p1y(i),
                            cellBuf.p1z(i),
                            cellBuf.p3x(i),
                            cellBuf.p3y(i),
                            cellBuf.p3z(i));
            Stream1BskRules.CanopyQuadKind kind =
                    Stream1BskRules.classifyCanopyQuadKind(
                            x,
                            y,
                            z,
                            cellBuf.p0x(i),
                            cellBuf.p0y(i),
                            cellBuf.p0z(i),
                            cellBuf.p1x(i),
                            cellBuf.p1y(i),
                            cellBuf.p1z(i),
                            cellBuf.p3x(i),
                            cellBuf.p3y(i),
                            cellBuf.p3z(i),
                            geoDir);
            if (Stream1BskRules.isAxialCanopyShellFace(kind)) {
                encodeAxialCanopyFace(
                        stream1Scratch,
                        cellShell,
                        x,
                        y,
                        z,
                        cellBuf,
                        i,
                        geoDir,
                        structuralLattice,
                        emissiveProtect,
                        shell1Key,
                        shell2Key,
                        shell3Key,
                        stream1Builder);
            } else {
                // Tilted / mid-cell interior filler cards (e.g. 22.5-deg rotated
                // inside_ns/inside_we):
                // NEVER solidify; follow 4-shell volume distances (44m on Shell 0..2, 24m on Shell
                // 3).
                int cardKey = cellShell >= 3 ? shell3Key : shell2Key;
                Stream1QuadEncoder.encodeCanopyQuadInto(
                        cellBuf,
                        i,
                        null,
                        structuralLattice,
                        emissiveProtect,
                        cellShell,
                        false,
                        cardKey,
                        stream1Builder,
                        SubchunkExtractor.MAX_STREAM1_QUADS);
            }
        }
    }

    private static void encodeAxialCanopyFace(
            Stream1SectionScratch stream1Scratch,
            int cellShell,
            int x,
            int y,
            int z,
            Stream1InputQuadBuffer cellBuf,
            int quadIndex,
            QuadDirection geoDir,
            boolean structuralLattice,
            boolean emissiveProtect,
            int shell1Key,
            int shell2Key,
            int shell3Key,
            Stream1QuadList.Builder stream1Builder) {
        int nx = x + geoDir.normalX();
        int ny = y + geoDir.normalY();
        int nz = z + geoDir.normalZ();
        if (TopologicalQuadClassifier.isSolidCell(stream1Scratch, nx, ny, nz)) {
            return;
        }
        int faceDepth;
        if (!TopologicalQuadClassifier.isCanopyCell(stream1Scratch, nx, ny, nz)) {
            faceDepth = 0;
        } else {
            int neighborShell =
                    TopologicalQuadClassifier.isRimCanopy(stream1Scratch, nx, ny, nz)
                            ? 0
                            : TopologicalQuadClassifier.canopyFourShellDepth(
                                    stream1Scratch, nx, ny, nz);
            faceDepth = Math.min(cellShell, neighborShell) + 1;
        }
        if (faceDepth >= 4) {
            return;
        }
        int survivalKey =
                switch (faceDepth) {
                    case 0 -> BskSurvivalCodec.KEY_ALWAYS_KEEP;
                    case 1 -> shell1Key;
                    case 2 -> shell2Key;
                    default -> shell3Key;
                };
        Stream1QuadEncoder.encodeCanopyQuadInto(
                cellBuf,
                quadIndex,
                geoDir,
                structuralLattice,
                emissiveProtect,
                faceDepth,
                true,
                survivalKey,
                stream1Builder,
                SubchunkExtractor.MAX_STREAM1_QUADS);
    }

    private static void bakeStrictCubeGlass(
            SubchunkExtractor.SubchunkSource source,
            Stream1LodConfig cfg,
            int x,
            int y,
            int z,
            int pIdx,
            Stream1InputQuadBuffer cellBuf,
            int[] idxScratch,
            int[] keyScratch,
            boolean[] glassFullCube,
            int[] glassStateHash,
            boolean[] solidOpaque,
            boolean structuralLattice,
            boolean emissiveProtect,
            Stream1QuadList.Builder stream1Builder) {
        int count = cellBuf.size();
        int residentMask = source.residentNeighborMask();
        int selfHash = glassStateHash[pIdx];
        int distinctKey = BskSurvivalCodec.encodeMeters(cfg.distinctGlassInnerMeters());
        int emitCount = 0;
        for (int i = 0; i < count; i++) {
            QuadDirection dir = cellBuf.cardinalHint(i);
            if (dir == null) {
                idxScratch[emitCount] = i;
                keyScratch[emitCount] = BskSurvivalCodec.KEY_ALWAYS_KEEP;
                emitCount++;
                continue;
            }
            boolean unloaded =
                    Stream1BskRules.isBorderFacingUnloadedNeighbor(dir, x, y, z, residentMask);
            int nIdx =
                    VoxelCoords.paddedIndex(
                            x + dir.normalX(), y + dir.normalY(), z + dir.normalZ());
            Stream1BskRules.GlassFaceDecision decision =
                    Stream1BskRules.classifyStrictGlassFace(
                            selfHash,
                            glassStateHash[nIdx],
                            glassFullCube[nIdx],
                            solidOpaque[nIdx],
                            unloaded);
            if (decision == Stream1BskRules.GlassFaceDecision.SAME_STATE_STATIC_CULL) {
                continue;
            }
            idxScratch[emitCount] = i;
            keyScratch[emitCount] =
                    decision == Stream1BskRules.GlassFaceDecision.DISTINCT_INNER_FINITE
                            ? distinctKey
                            : BskSurvivalCodec.KEY_ALWAYS_KEEP;
            emitCount++;
        }
        if (emitCount > 0) {
            Stream1QuadEncoder.encodeCellQuadsWithKeysInto(
                    cellBuf,
                    idxScratch,
                    keyScratch,
                    emitCount,
                    structuralLattice,
                    emissiveProtect,
                    true,
                    stream1Builder,
                    SubchunkExtractor.MAX_STREAM1_QUADS);
        }
    }

    private static boolean hasTallCrossQuad(Stream1InputQuadBuffer buf) {
        int n = buf.size();
        for (int i = 0; i < n; i++) {
            float dyU = Math.abs(buf.p1y(i) - buf.p0y(i));
            float dyV = Math.abs(buf.p3y(i) - buf.p0y(i));
            if (Math.max(dyU, dyV) >= 0.75f) {
                return true;
            }
        }
        return false;
    }

    static GeneralQuadLayout.GeneralQuad encodeStaticModelQuad(
            SubchunkExtractor.StaticModelQuad mq) {
        int cutoffMode =
                mq.renderLayer() == GeneralQuadLayout.LAYER_CUTOUT
                        ? GeneralQuadLayout.ALPHA_CUTOFF_0_5
                        : GeneralQuadLayout.ALPHA_CUTOFF_NONE;
        return Stream1QuadEncoder.encodeSingleQuad(
                mq.p0x(),
                mq.p0y(),
                mq.p0z(),
                mq.p1x(),
                mq.p1y(),
                mq.p1z(),
                mq.p3x(),
                mq.p3y(),
                mq.p3z(),
                mq.renderLayer(),
                cutoffMode,
                mq.emissive(),
                mq.cardinalHint(),
                mq.packedColor(),
                mq.cutoutMaskId(),
                mq.uvOriginU(),
                mq.uvOriginV(),
                mq.uvAxisUU(),
                mq.uvAxisUV(),
                mq.uvAxisVU(),
                mq.uvAxisVV(),
                mq.bakedShadeWord(),
                mq.bakedLightWord(),
                0,
                false,
                false,
                false);
    }
}
