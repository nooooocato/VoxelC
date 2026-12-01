package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkSpecializationInfo;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpecializationConstantsTest {

    @Test
    void buildsVkSpecializationInfoWithExpectedEntriesAndLittleEndianData() {
        SpecializationConstants constants = new SpecializationConstants(512, true, false);
        assertEquals(512, constants.heavyTileChunkQuads());
        assertTrue(constants.enableCutoutAlphaMask());

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSpecializationInfo info = constants.toVkSpecializationInfo(stack);
            assertEquals(3, info.mapEntryCount());
            assertEquals(12, info.dataSize());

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

            ByteBuffer data = info.pData().order(ByteOrder.LITTLE_ENDIAN);
            assertEquals(512, data.getInt(0));
            assertEquals(1, data.getInt(4));
            assertEquals(0, data.getInt(8));
        }

        assertThrows(IllegalArgumentException.class, () -> new SpecializationConstants(0, true, false));
        assertEquals(256, SpecializationConstants.from(HardwareSnapshot.UNKNOWN, true, false).heavyTileChunkQuads());
    }

    @Test
    void spirvEmitsSpecConstantDecorationsForScalarTuningKnobs() {
        try (ShaderCompilerBackend backend = new RefuxSlangBackend()) {
            CompiledArtifact prefixSum = backend.compile(CompileRequest.classpath(
                    "passes/tile_prefix_sum", "tilePrefixSumMain", ShaderCompileOptions.spirv15()));
            Set<Integer> specIds = extractSpecConstantIds(prefixSum.bytecode());
            assertTrue(specIds.contains(SpecializationConstants.ID_HEAVY_TILE_CHUNK_QUADS),
                    "tile_prefix_sum must emit SpecId 0 for kHeavyTileChunkQuads, found: " + specIds);

            CompiledArtifact larrabee = backend.compile(CompileRequest.classpath(
                    "passes/raster_larrabee", "rasterLarrabeeMain", ShaderCompileOptions.spirv15()));
            Set<Integer> larrabeeSpecIds = extractSpecConstantIds(larrabee.bytecode());
            assertTrue(larrabeeSpecIds.contains(SpecializationConstants.ID_ENABLE_CUTOUT_ALPHA_MASK),
                    "raster_larrabee must emit SpecId 1 for kEnableCutoutAlphaMask, found: " + larrabeeSpecIds);
        }
    }

    private static Set<Integer> extractSpecConstantIds(byte[] spirv) {
        ByteBuffer buf = ByteBuffer.wrap(spirv).order(ByteOrder.LITTLE_ENDIAN);
        int totalWords = spirv.length / Integer.BYTES;
        Set<Integer> specIds = new HashSet<>();
        int idx = 5;
        while (idx < totalWords) {
            int word0 = buf.getInt(idx * Integer.BYTES);
            int wc = word0 >>> 16;
            int opcode = word0 & 0xFFFF;
            if (wc < 1 || idx + wc > totalWords) {
                break;
            }
            // OpDecorate = 71, Decoration SpecId = 1: [word0, targetId, decoration=1, specId]
            if (opcode == 71 && wc >= 4) {
                int decoration = buf.getInt((idx + 2) * Integer.BYTES);
                if (decoration == 1) {
                    specIds.add(buf.getInt((idx + 3) * Integer.BYTES));
                }
            }
            idx += wc;
        }
        return specIds;
    }
}
