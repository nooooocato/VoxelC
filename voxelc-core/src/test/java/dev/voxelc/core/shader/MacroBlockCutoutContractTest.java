package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderReflection;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.inspect.SpirvInspector;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.core.material.BindlessTextureRegistry;
import dev.voxelc.core.material.MacroMaskRegistry;
import dev.voxelc.core.material.TierATextureArrayPoolManager;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.runtime.SpecializationConstants;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

/**
 * Contract tests for Phase 4 Task 1:
 *
 * <ul>
 *   <li>In-place Set 0 slots 9 ({@code uMacroMaskWords}) and 14 ({@code uMacroMaskHeaders}) with
 *       {@code COUNT = 18}
 *   <li>Set 2 binding 2 ({@code g_AlphaArrays[]}) bound by {@code RASTER_LARRABEE_CUTOUT} and
 *       stripped from opaque PSO
 *   <li>Uniform-warp fast path ({@code WaveActiveAllEqual}) guarding bindless indexing
 *   <li>Resolution-scaled initial Tier A array pool capacities ({@code 64 / 16 / 8 / 4})
 *   <li>Clean retirement of {@code SpecializationConstants} ID 1 ({@code kEnableCutoutAlphaMask})
 * </ul>
 */
@Tag("contract")
final class MacroBlockCutoutContractTest {

    private static ShaderCompilerBackend compiler;

    @BeforeAll
    static void setUp() {
        compiler = SharedTestShaderCompiler.backend();
    }

    @AfterAll
    static void tearDown() {
        if (compiler != null) {
            compiler.close();
        }
    }

    @Test
    void set0Slots9And14ReplaceReservedAndLegacyCutoutMaskInPlace() {
        assertEquals(20, EngineGraphResource.SET0_BINDING_COUNT);
        EngineGraphResource slot9 = EngineGraphResource.bySet0Binding(9);
        EngineGraphResource slot14 = EngineGraphResource.bySet0Binding(14);
        assertEquals(EngineGraphResource.MACRO_MASK_WORDS, slot9);
        assertEquals("uMacroMaskWords", slot9.slangName());
        assertEquals(ArenaPoolId.MACRO_MASK_WORD, slot9.arenaPoolId());

        assertEquals(EngineGraphResource.MACRO_MASK_HEADERS, slot14);
        assertEquals("uMacroMaskHeaders", slot14.slangName());
        assertEquals(ArenaPoolId.MACRO_MASK_HEADER, slot14.arenaPoolId());
    }

    @Test
    void specializationConstantsRetiresId1WithoutShiftingRemainingIds() {
        assertArrayEquals(new int[] {0, 2, 3, 4, 5, 6}, SpecializationConstants.constantIds());
    }

    @Test
    void cutoutLarrabeeBindsSet0MacroMasksAndSet2AlphaArraysWhileOpaquePsoStripsThem() {
        CompiledArtifact cutoutSpv =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/raster_larrabee",
                                ComputePassId.RASTER_LARRABEE_CUTOUT.entryPoint(),
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        ShaderReflection cutoutRefl = SpirvInspector.inspect(cutoutSpv.bytecode());
        Set<String> cutoutBindings =
                cutoutRefl.bindings().stream()
                        .map(b -> b.set() + ":" + b.binding() + "=" + b.name())
                        .collect(Collectors.toSet());

        assertTrue(
                cutoutBindings.contains("0:9=uMacroMaskWords"),
                "RASTER_LARRABEE_CUTOUT must bind Set 0 slot 9 uMacroMaskWords, got "
                        + cutoutBindings);
        assertTrue(
                cutoutBindings.contains("0:14=uMacroMaskHeaders"),
                "RASTER_LARRABEE_CUTOUT must bind Set 0 slot 14 uMacroMaskHeaders, got "
                        + cutoutBindings);
        assertTrue(
                cutoutBindings.contains("2:2=g_AlphaArrays"),
                "RASTER_LARRABEE_CUTOUT must bind Set 2 slot 2 g_AlphaArrays, got "
                        + cutoutBindings);
        assertTrue(
                containsSpirvOpcode(cutoutSpv.bytecode(), 339), // OpGroupNonUniformAllEqual = 339
                "RASTER_LARRABEE_CUTOUT must emit OpGroupNonUniformAllEqual (WaveActiveAllEqual uniform-warp fast path)");

        CompiledArtifact opaqueSpv =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/raster_larrabee",
                                ComputePassId.RASTER_LARRABEE.entryPoint(),
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        ShaderReflection opaqueRefl = SpirvInspector.inspect(opaqueSpv.bytecode());
        Set<String> opaqueBindings =
                opaqueRefl.bindings().stream()
                        .map(b -> b.set() + ":" + b.binding())
                        .collect(Collectors.toSet());
        assertFalse(opaqueBindings.contains("0:9"), "Opaque PSO must strip uMacroMaskWords");
        assertFalse(opaqueBindings.contains("0:14"), "Opaque PSO must strip uMacroMaskHeaders");
        assertFalse(opaqueBindings.contains("2:2"), "Opaque PSO must strip g_AlphaArrays");
    }

    @Test
    void tierAPoolManagerScalesInitialLayerCapacityInverselyByResolution() {
        assertEquals(64, TierATextureArrayPoolManager.recommendedInitialLayers(16, 16));
        assertEquals(64, TierATextureArrayPoolManager.recommendedInitialLayers(64, 64));
        assertEquals(16, TierATextureArrayPoolManager.recommendedInitialLayers(128, 128));
        assertEquals(16, TierATextureArrayPoolManager.recommendedInitialLayers(256, 256));
        assertEquals(8, TierATextureArrayPoolManager.recommendedInitialLayers(512, 512));
        assertEquals(4, TierATextureArrayPoolManager.recommendedInitialLayers(1024, 1024));

        BindlessTextureRegistry bindless =
                new BindlessTextureRegistry(
                        new BindlessTextureRegistry.BindlessBackend() {
                            @Override
                            public void updateDescriptorSlot(int slot, long view, long sampler) {}

                            @Override
                            public void updateColorArrayPool(int poolId, long view, long sampler) {}

                            @Override
                            public void updateAlphaArrayPool(int poolId, long view, long sampler) {}
                        });
        TierATextureArrayPoolManager manager =
                new TierATextureArrayPoolManager(
                        bindless,
                        new TierATextureArrayPoolManager.TierAArrayBackend() {
                            private long nextHandle = 1L;

                            @Override
                            public TierATextureArrayPoolManager.PoolGpuHandle createPool(
                                    TierATextureArrayPoolManager.PoolKey key,
                                    int mipLevels,
                                    int layerCapacity) {
                                long id = nextHandle++;
                                return new TierATextureArrayPoolManager.PoolGpuHandle(
                                        id, id, id, layerCapacity, mipLevels);
                            }

                            @Override
                            public TierATextureArrayPoolManager.PoolGpuHandle growAndCopyPool(
                                    TierATextureArrayPoolManager.PoolKey key,
                                    TierATextureArrayPoolManager.PoolGpuHandle oldPool,
                                    int newLayerCapacity,
                                    int copyLayerCount,
                                    long currentFrame) {
                                return createPool(key, oldPool.mipLevels(), newLayerCapacity);
                            }

                            @Override
                            public void retirePool(
                                    TierATextureArrayPoolManager.PoolGpuHandle pool,
                                    long currentFrame) {}
                        });

        TierATextureArrayPoolManager.LayerAllocation lowRes =
                manager.allocateLayers(
                        TierATextureArrayPoolManager.PoolKind.COLOR,
                        16,
                        16,
                        VK10.VK_FORMAT_R8G8B8A8_SRGB,
                        1);
        assertEquals(
                64,
                manager.poolHandle(TierATextureArrayPoolManager.PoolKind.COLOR, lowRes.poolId())
                        .layerCapacity());

        TierATextureArrayPoolManager.LayerAllocation medRes =
                manager.allocateLayers(
                        TierATextureArrayPoolManager.PoolKind.COLOR,
                        256,
                        256,
                        VK10.VK_FORMAT_BC7_SRGB_BLOCK,
                        1);
        assertEquals(
                16,
                manager.poolHandle(TierATextureArrayPoolManager.PoolKind.COLOR, medRes.poolId())
                        .layerCapacity());

        TierATextureArrayPoolManager.LayerAllocation ultraRes =
                manager.allocateLayers(
                        TierATextureArrayPoolManager.PoolKind.COLOR,
                        1024,
                        1024,
                        VK10.VK_FORMAT_BC7_SRGB_BLOCK,
                        1);
        assertEquals(
                4,
                manager.poolHandle(TierATextureArrayPoolManager.PoolKind.COLOR, ultraRes.poolId())
                        .layerCapacity());
    }

    @Test
    void macroMaskRegistryBakesAndSerializesDirtyHeadersAndWords() {
        MacroMaskRegistry registry = new MacroMaskRegistry();
        byte[] alpha = new byte[16 * 16];
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
                alpha[y * 16 + x] = (byte) (x < 8 ? 255 : 0);
            }
        }
        int id =
                registry.registerOrGet(
                        "minecraft:block/oak_leaves",
                        GeneralQuadLayout.ALPHA_CUTOFF_0_5,
                        16,
                        16,
                        alpha,
                        false);
        assertEquals(1, id);
        assertEquals(0.5f, registry.opaqueRatio(id), 1e-5f);

        MacroMaskHeaderLayout.MacroMaskEntry entry = registry.getEntry(id);
        assertEquals(2, entry.header().gridW());
        assertEquals(2, entry.header().gridH());
        assertEquals(MacroMaskHeaderLayout.MaskClassification.OPAQUE, entry.classifyCell(0, 0));
        assertEquals(MacroMaskHeaderLayout.MaskClassification.EMPTY, entry.classifyCell(1, 0));

        ByteBuffer hdrBuf =
                ByteBuffer.allocate(MacroMaskHeaderLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer wordBuf = ByteBuffer.allocate(Integer.BYTES * 4).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(1, registry.writeDirtyHeadersTo(hdrBuf, 0));
        assertEquals(1, registry.writeDirtyWordsTo(wordBuf, 0));
        registry.markClean();
        assertEquals(0, registry.writeDirtyHeadersTo(hdrBuf, 0));
        assertEquals(0, registry.writeDirtyWordsTo(wordBuf, 0));
    }

    private static boolean containsSpirvOpcode(byte[] spirv, int targetOpcode) {
        ByteBuffer buf = ByteBuffer.wrap(spirv).order(ByteOrder.LITTLE_ENDIAN);
        int pos = 20; // skip 5-word SPIR-V header
        while (pos + 4 <= spirv.length) {
            int word0 = buf.getInt(pos);
            int opcode = word0 & 0xFFFF;
            int wordCount = word0 >>> 16;
            if (wordCount <= 0) {
                break;
            }
            if (opcode == targetOpcode) {
                return true;
            }
            pos += wordCount * 4;
        }
        return false;
    }
}
