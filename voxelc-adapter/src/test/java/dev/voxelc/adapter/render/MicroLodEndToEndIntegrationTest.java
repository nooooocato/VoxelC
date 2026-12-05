package dev.voxelc.adapter.render;

import dev.voxelc.adapter.config.MicroLodGsonLoader;
import dev.voxelc.adapter.world.FluidQuadExtractor;
import dev.voxelc.adapter.world.SubchunkExtractor;
import dev.voxelc.adapter.world.VanillaModelPrototypeScanner;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.compiler.api.VirtualShaderOverlay;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.layout.StaticGeneralLodSidecarLayout;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.LodSlangTableGenerator;
import dev.voxelc.core.lod.ModelPrototype;
import dev.voxelc.core.meshing.SectionSnapshot;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end integration test across Adapter -> Core -> Shader Compiler for Micro-LOD V3:
 * JSON config reload -> {@link CompiledLodTable} -> Slang {@code VirtualShaderOverlay} ->
 * full compute pipeline SPIR-V compilation -> model prototype scan & Stream 1 extraction/sorting.
 */
@Tag("integration")
final class MicroLodEndToEndIntegrationTest {

    @Test
    void customJsonReloadDrivesSlangOverlayCompilationAndStream1Extraction(@TempDir Path tempDir) throws Exception {
        MicroLodGsonLoader loader = new MicroLodGsonLoader();
        CompiledLodTable baseTable = loader.activeTable();
        VirtualShaderOverlay baseOverlay = LodSlangTableGenerator.generateOverlay(baseTable);

        Path userConfig = tempDir.resolve("voxelc_micro_lod.json");
        Files.writeString(userConfig, """
                {
                  "globalTuning": {
                    "elevGainMin": 0.82,
                    "elevGainMax": 1.48,
                    "solidifyFogWeight": 0.65
                  },
                  "disabledBlocks": ["minecraft:beacon"],
                  "rules": [
                    {
                      "name": "crop_grid",
                      "stage1Dist": 36,
                      "stage2Dist": 56,
                      "solidifyDist": 76,
                      "farCullDist": 108
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        MicroLodGsonLoader.ReloadResult reloaded = loader.reload(List.of(), userConfig);
        assertTrue(reloaded.requiresRemesh(), "Distance & blacklist edits must request chunk remesh");
        CompiledLodTable customTable = reloaded.table();
        assertEquals(0.82f, customTable.globalTuning().elevGainMin(), 1e-4f);
        assertEquals(1.48f, customTable.globalTuning().elevGainMax(), 1e-4f);
        assertEquals(0.65f, customTable.globalTuning().solidifyFogWeight(), 1e-4f);

        VirtualShaderOverlay customOverlay = LodSlangTableGenerator.generateOverlay(customTable);
        assertNotEquals(baseOverlay.contentDigest(), customOverlay.contentDigest());
        String slangSrc = customOverlay.files().get(LodSlangTableGenerator.LOD_PROFILE_TABLE_PATH);
        assertNotNull(slangSrc);
        assertTrue(slangSrc.contains("0.82"), "Generated Slang must carry updated elevGainMin");

        CompiledPipelineBundle bundle = ShaderPipelineManager.compileAllShaders(
                SharedTestShaderCompiler::backend,
                System::nanoTime,
                HardwareSnapshot.UNKNOWN,
                true,
                true,
                BackendProfile.BASELINE_SSBO,
                customTable);
        try {
            assertTrue(bundle.isCompiled());
            for (ComputePassId pass : ComputePassId.values()) {
                byte[] spirv = bundle.computeSpirv().get(pass);
                assertNotNull(spirv, "Missing SPIR-V for pass " + pass);
                assertTrue(spirv.length >= 20, "Compiled SPIR-V unexpectedly tiny for pass " + pass);
            }
        } finally {
            bundle.closeUnusedPrebuilt();
        }

        VanillaModelPrototypeScanner scanner = VanillaModelPrototypeScanner.fromModelJsons(Map.of(
                "minecraft:block/wheat", "{\"parent\":\"minecraft:block/crop\"}",
                "minecraft:block/dandelion", "{\"parent\":\"minecraft:block/cross\"}",
                "minecraft:block/beacon", "{\"parent\":\"minecraft:block/cube_all\"}"));

        int[] palette = new int[256];
        Arrays.fill(palette, 0xFFFFFFFF);
        SubchunkExtractor.BlockClassification plantCell = new SubchunkExtractor.BlockClassification(
                false, false, FluidQuadExtractor.FluidKind.NONE, 0f, 1.0f, true, true, 0xFFFFFFFF,
                0f, 0f, false, 0, false, false);

        SubchunkExtractor.SubchunkSource source = new SubchunkExtractor.SubchunkSource() {
            @Override
            public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                return (y == 4 && z == 4 && x >= 1 && x <= 3)
                        ? plantCell
                        : SubchunkExtractor.BlockClassification.AIR;
            }

            @Override
            public int samplePackedLight(int x, int y, int z) {
                return 0xF0;
            }

            @Override
            public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(int x, int y, int z, QuadDirection dir) {
                return new SectionSnapshot.FaceMaterial(1, 0, false);
            }

            @Override
            public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(int x, int y, int z) {
                return List.of(
                        new SubchunkExtractor.StaticModelQuad(
                                x + 0.1f, y, z + 0.1f,
                                x + 0.9f, y + 1.0f, z + 0.9f,
                                x + 0.1f, y + 1.0f, z + 0.1f,
                                GeneralQuadLayout.LAYER_CUTOUT, false, null, 0xFFFFFFFF, 1,
                                0f, 0f, 1f, 0f, 0f, 1f, 0xFFFFFFFF, 0xFFFFFFFF),
                        new SubchunkExtractor.StaticModelQuad(
                                x + 0.1f, y, z + 0.9f,
                                x + 0.9f, y + 1.0f, z + 0.1f,
                                x + 0.1f, y + 1.0f, z + 0.9f,
                                GeneralQuadLayout.LAYER_CUTOUT, false, null, 0xFFFFFFFF, 1,
                                0f, 0f, 1f, 0f, 0f, 1f, 0xFFFFFFFF, 0xFFFFFFFF));
            }

            @Override
            public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                return false;
            }

            @Override
            public CompiledLodTable compiledLodTable() {
                return customTable;
            }

            @Override
            public ModelPrototype modelPrototype(int x, int y, int z) {
                return switch (x) {
                    case 1 -> scanner.resolveModelPrototype("minecraft:block/beacon");
                    case 2 -> scanner.resolveModelPrototype("minecraft:block/dandelion");
                    case 3 -> scanner.resolveModelPrototype("minecraft:block/wheat");
                    default -> ModelPrototype.UNKNOWN;
                };
            }

            @Override
            public String blockId(int x, int y, int z) {
                return switch (x) {
                    case 1 -> "minecraft:beacon";
                    case 2 -> "minecraft:dandelion";
                    case 3 -> "minecraft:wheat";
                    default -> "";
                };
            }

            @Override
            public Set<String> blockTags(int x, int y, int z) {
                return Set.of();
            }
        };

        SubchunkExtractor.ExtractedSection extracted = SubchunkExtractor.extract(source, palette);
        List<GeneralQuadLayout.GeneralQuad> stream1 = extracted.stream1Quads();
        List<StaticGeneralLodSidecarLayout.StaticGeneralLodSidecar> sidecars = extracted.stream1LodSidecars();
        assertEquals(6, stream1.size());
        assertEquals(6, sidecars.size());

        int prevBucket = -1;
        boolean sawProtected = false;
        for (int i = 0; i < stream1.size(); i++) {
            GeneralQuadLayout.GeneralQuad q = stream1.get(i);
            int slot = GeneralQuadLayout.hasLodSidecar(q.packedMeta())
                    ? StaticGeneralLodSidecarLayout.lodProfileId(sidecars.get(i).lodMeta())
                    : GeneralQuadLayout.CUTOUT_LOD_PROTECTED;
            if (slot == GeneralQuadLayout.CUTOUT_LOD_PROTECTED) {
                sawProtected = true;
            }
            int bucket = customTable.survivalBucket(slot);
            assertTrue(bucket >= prevBucket, "Stream 1 quads must remain sorted by survivalBucket");
            prevBucket = bucket;
        }
        assertTrue(sawProtected, "Blacklisted minecraft:beacon must be encoded in slot 0");

        SectionMetaLayout.Stream1Bounds bounds = SectionMetaLayout.computeSortedBounds(
                stream1, sidecars, customTable::survivalBucket);
        assertTrue(bounds.valid(), "Stream 1 bounds must validate as sorted");
        int end0 = bounds.boundsLow() & 0xFFFF;
        int end1 = (bounds.boundsLow() >>> 16) & 0xFFFF;
        int end2 = bounds.boundsHigh() & 0xFFFF;
        int end3 = (bounds.boundsHigh() >>> 16) & 0xFFFF;
        assertTrue(end0 >= 2, "Protected bucket 0 must contain at least the 2 blacklisted beacon quads");
        assertTrue(end1 >= end0 && end2 >= end1 && end3 >= end2 && end3 <= stream1.size());
    }
}
