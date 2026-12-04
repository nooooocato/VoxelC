package dev.voxelc.adapter.world;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.LodGlobalTuning;
import dev.voxelc.core.lod.LodRuleCompiler;
import dev.voxelc.core.lod.ModelPrototype;
import dev.voxelc.core.lod.QuadLodBaker;
import dev.voxelc.core.meshing.VoxelCoords;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Package-private Stream 1 static model baking helper for {@link SubchunkExtractor}.
 *
 * <p>Resolves prototypes, volumetric shell depths, vertical 1D chains, and layer/emissive groups
 * before invoking {@link QuadLodBaker}.
 */
final class SubchunkStream1Baker {

    private static final CompiledLodTable UNPROTECTED_FALLBACK_TABLE = LodRuleCompiler.compile(
            LodGlobalTuning.DEFAULTS, Set.of(), Map.of(), List.of());

    private SubchunkStream1Baker() {
    }

    static void bakeStaticCell(
            SubchunkExtractor.SubchunkSource source,
            CompiledLodTable lodTable,
            SubchunkExtractor.BlockClassification bc,
            int x,
            int y,
            int z,
            int pIdx,
            String blockId,
            Set<String> blockTags,
            List<SubchunkExtractor.StaticModelQuad> modelQuads,
            boolean[] volumetricCutout,
            boolean[] glassFullCube,
            byte[] shellDepth,
            boolean[] solidOpaque,
            byte[] vineRankFromTop,
            byte[] vineBelowCount,
            List<GeneralQuadLayout.GeneralQuad> stream1,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> stream1Sidecars
    ) {
        if (lodTable.isDisabledBlock(blockId, blockTags)) {
            List<QuadLodBaker.InputQuad> disabledInputs = toBakerInputs(modelQuads);
            emitCapped(stream1, stream1Sidecars, QuadLodBaker.bakeCellQuadsWithSidecars(
                    lodTable,
                    new CompiledLodTable.MatchInput(blockId, blockTags, ModelPrototype.UNKNOWN, "CUTOUT", false, false, 0),
                    x, y, z, 0, false, disabledInputs));
            return;
        }

        ModelPrototype proto = source.modelPrototype(x, y, z);
        if (bc.volumetricCutout() || proto == ModelPrototype.CUBE_VOLUMETRIC) {
            for (int depth = 0; depth < PhysicalCutoutLodClassifier.STATIC_CULL_MIN_DEPTH; depth++) {
                List<QuadLodBaker.InputQuad> depthInputs = null;
                for (SubchunkExtractor.StaticModelQuad mq : modelQuads) {
                    int faceDepth = PhysicalCutoutLodClassifier.volumetricFaceDepth(
                            mq.cardinalHint(), x, y, z, pIdx, volumetricCutout, shellDepth, solidOpaque);
                    if (faceDepth != depth) {
                        continue;
                    }
                    if (depthInputs == null) {
                        depthInputs = new ArrayList<>();
                    }
                    depthInputs.add(mq.toBakerInput());
                }
                if (depthInputs != null) {
                    emitLayerGroups(
                            lodTable, blockId, blockTags, ModelPrototype.CUBE_VOLUMETRIC,
                            depth, 0, 0, 0, false, x, y, z, depthInputs, stream1, stream1Sidecars);
                }
            }
            return;
        }

        List<QuadLodBaker.InputQuad> inputs = toBakerInputs(modelQuads);
        if (bc.blocksMotion()
                && proto != ModelPrototype.CROSS
                && proto != ModelPrototype.CROP_GRID
                && proto != ModelPrototype.FLAT_SHEET
                && proto != ModelPrototype.FIRE_MULTIPLANE) {
            ModelPrototype fallback = proto == ModelPrototype.UNKNOWN
                    ? QuadLodBaker.inferBakedFallbackPrototype(
                            inputs, x, y, z, true, false, bc.lightEmission() > 0)
                    : proto;
            if (fallback == ModelPrototype.CUBE_GLASS || fallback == ModelPrototype.UNKNOWN) {
                List<QuadLodBaker.InputQuad> outerInputs = null;
                List<QuadLodBaker.InputQuad> innerInputs = null;
                for (SubchunkExtractor.StaticModelQuad mq : modelQuads) {
                    int faceDepth = PhysicalCutoutLodClassifier.glassFaceDepth(
                            mq.cardinalHint(), x, y, z, glassFullCube, solidOpaque);
                    if (faceDepth == 0) {
                        if (outerInputs == null) {
                            outerInputs = new ArrayList<>();
                        }
                        outerInputs.add(mq.toBakerInput());
                    } else {
                        if (innerInputs == null) {
                            innerInputs = new ArrayList<>();
                        }
                        innerInputs.add(mq.toBakerInput());
                    }
                }
                if (outerInputs != null) {
                    emitLayerGroups(
                            lodTable, blockId, blockTags, ModelPrototype.CUBE_GLASS,
                            0, 0, 0, 0, false, x, y, z, outerInputs, stream1, stream1Sidecars);
                }
                if (innerInputs != null) {
                    emitLayerGroups(
                            lodTable, blockId, blockTags, ModelPrototype.CUBE_GLASS,
                            1, 0, 0, 0, false, x, y, z, innerInputs, stream1, stream1Sidecars);
                }
                return;
            }
            proto = fallback;
        }

        if (proto == ModelPrototype.UNKNOWN) {
            proto = QuadLodBaker.inferBakedFallbackPrototype(
                    inputs, x, y, z, false, false, bc.lightEmission() > 0);
        }
        int coreIdx = VoxelCoords.coreIndex(x, y, z);
        int vineRank = vineRankFromTop[coreIdx] & 0xFF;
        int vineBelow = vineBelowCount[coreIdx] & 0xFF;
        boolean taperedCone = isTaperedVerticalCone(blockId);
        boolean inVerticalColumn = (vineRank > 0 || vineBelow > 0) && bc.lightEmission() == 0;
        boolean isChain1d = inVerticalColumn && !taperedCone;
        if ((proto == ModelPrototype.UNKNOWN || proto == ModelPrototype.FLAT_SHEET)
                && !inVerticalColumn
                && PhysicalCutoutLodClassifier.isSolidBackedOverlay(modelQuads.getFirst(), x, y, z, solidOpaque)) {
            proto = ModelPrototype.PARTIAL_OVERLAY;
        }
        int topY = Math.min(15, y + vineRank);
        int strandHash = ((((x & 0xF) << 4) | (z & 0xF)) ^ (topY * 31)) & 0x3F;
        emitLayerGroups(
                lodTable, blockId, blockTags, proto,
                0, vineRank, vineBelow, strandHash, isChain1d, x, y, z, inputs, stream1, stream1Sidecars);
    }

    private static boolean isTaperedVerticalCone(String blockId) {
        if (blockId == null || blockId.isEmpty()) {
            return false;
        }
        return blockId.endsWith(":pointed_dripstone") || blockId.endsWith(":sulfur_spike");
    }

    static GeneralQuadLayout.GeneralQuad encodeStaticModelQuad(SubchunkExtractor.StaticModelQuad mq) {
        return QuadLodBaker.bakeCellQuads(
                UNPROTECTED_FALLBACK_TABLE,
                new CompiledLodTable.MatchInput("", Set.of(), ModelPrototype.UNKNOWN,
                        renderLayerName(mq.renderLayer()), mq.emissive(), false, 0),
                0, 0, 0, 0, false, List.of(mq.toBakerInput())).getFirst();
    }

    private static List<QuadLodBaker.InputQuad> toBakerInputs(List<SubchunkExtractor.StaticModelQuad> modelQuads) {
        List<QuadLodBaker.InputQuad> inputs = new ArrayList<>(modelQuads.size());
        for (SubchunkExtractor.StaticModelQuad mq : modelQuads) {
            inputs.add(mq.toBakerInput());
        }
        return inputs;
    }

    private static void emitLayerGroups(
            CompiledLodTable lodTable,
            String blockId,
            Set<String> blockTags,
            ModelPrototype prototype,
            int shellDepth,
            int verticalRank,
            int verticalRemaining,
            int verticalStrandHash,
            boolean isChain1d,
            int x,
            int y,
            int z,
            List<QuadLodBaker.InputQuad> inputs,
            List<GeneralQuadLayout.GeneralQuad> stream1,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> stream1Sidecars
    ) {
        if (inputs.isEmpty()) {
            return;
        }
        int firstLayer = inputs.getFirst().renderLayer();
        boolean firstEmissive = inputs.getFirst().emissive();
        boolean homogeneous = true;
        for (int i = 1; i < inputs.size(); i++) {
            QuadLodBaker.InputQuad q = inputs.get(i);
            if (q.renderLayer() != firstLayer || q.emissive() != firstEmissive) {
                homogeneous = false;
                break;
            }
        }
        if (homogeneous) {
            CompiledLodTable.MatchInput match = new CompiledLodTable.MatchInput(
                    blockId, blockTags, prototype, renderLayerName(firstLayer), firstEmissive, isChain1d, shellDepth);
            emitCapped(stream1, stream1Sidecars, QuadLodBaker.bakeCellQuadsWithSidecars(
                    lodTable, match, x, y, z,
                    verticalRank, verticalRemaining, verticalStrandHash, isChain1d, inputs));
            return;
        }
        for (int layer = 0; layer <= GeneralQuadLayout.LAYER_TRANSLUCENT; layer++) {
            for (int em = 0; em < 2; em++) {
                boolean emissive = em == 1;
                List<QuadLodBaker.InputQuad> group = null;
                for (QuadLodBaker.InputQuad q : inputs) {
                    if (q.renderLayer() == layer && q.emissive() == emissive) {
                        if (group == null) {
                            group = new ArrayList<>();
                        }
                        group.add(q);
                    }
                }
                if (group != null) {
                    CompiledLodTable.MatchInput match = new CompiledLodTable.MatchInput(
                            blockId, blockTags, prototype, renderLayerName(layer), emissive, isChain1d, shellDepth);
                    emitCapped(stream1, stream1Sidecars, QuadLodBaker.bakeCellQuadsWithSidecars(
                            lodTable, match, x, y, z,
                            verticalRank, verticalRemaining, verticalStrandHash, isChain1d, group));
                }
            }
        }
    }

    private static void emitCapped(
            List<GeneralQuadLayout.GeneralQuad> stream1,
            List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> stream1Sidecars,
            List<QuadLodBaker.BakedQuadEntry> baked
    ) {
        for (QuadLodBaker.BakedQuadEntry entry : baked) {
            if (stream1.size() >= SubchunkExtractor.MAX_STREAM1_QUADS) {
                break;
            }
            stream1.add(entry.quad());
            if (stream1Sidecars != null) {
                stream1Sidecars.add(entry.sidecar());
            }
        }
    }

    private static String renderLayerName(int renderLayer) {
        return switch (renderLayer) {
            case GeneralQuadLayout.LAYER_OPAQUE -> "OPAQUE";
            case GeneralQuadLayout.LAYER_TRANSLUCENT -> "TRANSLUCENT";
            default -> "CUTOUT";
        };
    }
}
