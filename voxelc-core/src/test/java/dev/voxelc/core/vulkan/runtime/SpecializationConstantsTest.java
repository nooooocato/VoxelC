package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkSpecializationInfo;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("contract")
class SpecializationConstantsTest {

    @Test
    void buildsVkSpecializationInfoWithExpectedEntriesAndLittleEndianData() {
        SpecializationConstants constants = SpecializationConstants.builder()
                .heavyTileChunkQuads(512)
                .enableCutoutAlphaMask(true)
                .enableTileLights(false)
                .enableDiagCounters(true)
                .enableTierATextures(true)
                .enableStaticBindless(true)
                .build();
        assertEquals(512, constants.heavyTileChunkQuads());
        assertTrue(constants.enableCutoutAlphaMask());
        assertTrue(constants.enableDiagCounters());
        assertTrue(constants.enableTierATextures());
        assertTrue(constants.enableStaticBindless());
        assertFalse(SpecializationConstants.DEFAULT.enableDiagCounters());
        assertFalse(SpecializationConstants.DEFAULT.enableTierATextures());
        assertFalse(SpecializationConstants.DEFAULT.enableStaticBindless());

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSpecializationInfo info = constants.toVkSpecializationInfo(stack);
            assertEquals(6, info.mapEntryCount());
            assertEquals(24, info.dataSize());

            var entries = info.pMapEntries();
            assertEquals(SpecializationConstants.ID_HEAVY_TILE_CHUNK_QUADS, entries.get(0).constantID());
            assertEquals(0, entries.get(0).offset());
            assertEquals(4L, entries.get(0).size());

            assertEquals(SpecializationConstants.ID_ENABLE_CUTOUT_ALPHA_MASK, entries.get(1).constantID());
            assertEquals(4, entries.get(1).offset());
            assertEquals(4L, entries.get(1).size());

            assertEquals(SpecializationConstants.ID_ENABLE_TILE_LIGHTS, entries.get(2).constantID());
            assertEquals(8, entries.get(2).offset());
            assertEquals(4L, entries.get(2).size());

            assertEquals(SpecializationConstants.ID_ENABLE_DIAG_COUNTERS, entries.get(3).constantID());
            assertEquals(12, entries.get(3).offset());
            assertEquals(4L, entries.get(3).size());

            assertEquals(SpecializationConstants.ID_ENABLE_TIER_A_TEXTURES, entries.get(4).constantID());
            assertEquals(16, entries.get(4).offset());
            assertEquals(4L, entries.get(4).size());

            assertEquals(SpecializationConstants.ID_ENABLE_STATIC_BINDLESS, entries.get(5).constantID());
            assertEquals(20, entries.get(5).offset());
            assertEquals(4L, entries.get(5).size());

            ByteBuffer data = info.pData().order(ByteOrder.LITTLE_ENDIAN);
            assertEquals(512, data.getInt(0));
            assertEquals(1, data.getInt(4));
            assertEquals(0, data.getInt(8));
            assertEquals(1, data.getInt(12));
            assertEquals(1, data.getInt(16));
            assertEquals(1, data.getInt(20));
        }

        assertThrows(IllegalArgumentException.class,
                () -> SpecializationConstants.builder().heavyTileChunkQuads(0).build());
        assertEquals(256, SpecializationConstants.fromHardware(HardwareSnapshot.UNKNOWN).build().heavyTileChunkQuads());
        SpecializationConstants diagOnly = SpecializationConstants.fromHardware(HardwareSnapshot.UNKNOWN)
                .enableDiagCounters(true)
                .build();
        assertTrue(diagOnly.enableDiagCounters());
        assertFalse(diagOnly.enableTierATextures());
        assertFalse(diagOnly.enableStaticBindless());
        assertEquals(
                java.util.Map.of(
                        "kHeavyTileChunkQuads", "512",
                        "kEnableCutoutAlphaMask", "1",
                        "kEnableTileLights", "0",
                        "kEnableDiagCounters", "1",
                        "kEnableTierATextures", "1",
                        "kEnableStaticBindless", "1"),
                constants.toMetadataMap());
    }

    @Test
    void spirvEmitsSpecConstantDecorationsForScalarTuningKnobs() {
        try (ShaderCompilerBackend backend = SharedTestShaderCompiler.backend()) {
            CompiledArtifact prefixSum = backend.compile(CompileRequest.classpath(
                    "passes/tile_prefix_sum", "tilePrefixSumMain", ShaderCompileOptions.spirv15()));
            Set<Integer> specIds = SpirvTestAssertions.extractSpecConstantIds(prefixSum.bytecode());
            assertTrue(specIds.contains(SpecializationConstants.ID_HEAVY_TILE_CHUNK_QUADS),
                    "tile_prefix_sum must emit SpecId 0 for kHeavyTileChunkQuads, found: " + specIds);

            CompiledArtifact larrabeeOpaque = backend.compile(CompileRequest.classpath(
                    "passes/raster_larrabee", "rasterLarrabeeMain", ShaderCompileOptions.spirv15()));
            Set<Integer> larrabeeOpaqueSpecIds = SpirvTestAssertions.extractSpecConstantIds(larrabeeOpaque.bytecode());
            assertTrue(larrabeeOpaqueSpecIds.contains(SpecializationConstants.ID_ENABLE_DIAG_COUNTERS),
                    "rasterLarrabeeMain must emit SpecId 3 for kEnableDiagCounters, found: " + larrabeeOpaqueSpecIds);

            CompiledArtifact larrabeeCutout = backend.compile(CompileRequest.classpath(
                    "passes/raster_larrabee", "rasterLarrabeeCutoutMain", ShaderCompileOptions.spirv15()));
            Set<Integer> larrabeeCutoutSpecIds = SpirvTestAssertions.extractSpecConstantIds(larrabeeCutout.bytecode());
            assertTrue(larrabeeCutoutSpecIds.contains(SpecializationConstants.ID_ENABLE_CUTOUT_ALPHA_MASK),
                    "rasterLarrabeeCutoutMain must emit SpecId 1 for kEnableCutoutAlphaMask, found: "
                            + larrabeeCutoutSpecIds);
            assertTrue(larrabeeCutoutSpecIds.contains(SpecializationConstants.ID_ENABLE_DIAG_COUNTERS),
                    "rasterLarrabeeCutoutMain must emit SpecId 3 for kEnableDiagCounters, found: "
                            + larrabeeCutoutSpecIds);

            CompiledArtifact blitVoxel = backend.compile(CompileRequest.classpath(
                    "passes/blit_voxel", "blitVoxelMain", ShaderCompileOptions.spirv15()));
            Set<Integer> blitVoxelSpecIds = SpirvTestAssertions.extractSpecConstantIds(blitVoxel.bytecode());
            assertTrue(blitVoxelSpecIds.contains(SpecializationConstants.ID_ENABLE_TIER_A_TEXTURES),
                    "blitVoxelMain must emit SpecId 4 for kEnableTierATextures, found: " + blitVoxelSpecIds);
            assertTrue(blitVoxelSpecIds.contains(SpecializationConstants.ID_ENABLE_STATIC_BINDLESS),
                    "blitVoxelMain must emit SpecId 5 for kEnableStaticBindless, found: " + blitVoxelSpecIds);

            CompiledArtifact quadSetupGeneral = backend.compile(CompileRequest.classpath(
                    "passes/quad_setup_general", "quadSetupGeneralMain", ShaderCompileOptions.spirv15()));
            Set<Integer> setupGeneralSpecIds = SpirvTestAssertions.extractSpecConstantIds(quadSetupGeneral.bytecode());
            assertTrue(setupGeneralSpecIds.contains(SpecializationConstants.ID_ENABLE_STATIC_BINDLESS),
                    "quadSetupGeneralMain must emit SpecId 5 for kEnableStaticBindless, found: " + setupGeneralSpecIds);

            CompiledArtifact translucent = backend.compile(CompileRequest.classpath(
                    "passes/raster_translucent", "rasterTranslucentMain", ShaderCompileOptions.spirv15()));
            Set<Integer> translucentSpecIds = SpirvTestAssertions.extractSpecConstantIds(translucent.bytecode());
            assertTrue(translucentSpecIds.contains(SpecializationConstants.ID_ENABLE_TIER_A_TEXTURES),
                    "rasterTranslucentMain must emit SpecId 4 for kEnableTierATextures, found: " + translucentSpecIds);

            String diagProbeSource = """
                    module test_diag_spec_probe;
                    import common.config;

                    [[vk::binding(0, 0)]] RWStructuredBuffer<uint> uOut;

                    [shader("compute")]
                    [numthreads(1, 1, 1)]
                    void probeMain()
                    {
                        if (kEnableDiagCounters != 0u)
                        {
                            uOut[0] = 1u;
                        }
                    }
                    """;
            CompiledArtifact diagProbe = backend.compile(CompileRequest.inline(
                    "test_diag_spec_probe", diagProbeSource, "probeMain",
                    ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
            Set<Integer> diagSpecIds = SpirvTestAssertions.extractSpecConstantIds(diagProbe.bytecode());
            assertTrue(diagSpecIds.contains(SpecializationConstants.ID_ENABLE_DIAG_COUNTERS),
                    "config.slang must emit SpecId 3 for kEnableDiagCounters, found: " + diagSpecIds);
        }
    }
}
