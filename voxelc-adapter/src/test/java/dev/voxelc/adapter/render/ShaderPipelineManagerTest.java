package dev.voxelc.adapter.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link ShaderPipelineManager} covering state transitions ({@code UNINITIALIZED ->
 * COMPILING_SHADERS -> READY / FALLBACK_ERROR}), seamless hot-reload preservation, and compile
 * macro construction.
 */
@Tag("integration")
final class ShaderPipelineManagerTest {

    @Test
    void transitionsFromUninitializedToCompilingToReadyAndPreservesReadyOnReloadFailure()
            throws Exception {
        AtomicLong clock = new AtomicLong(1_000_000L);
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch reloadStarted = new CountDownLatch(1);
        CountDownLatch releaseReload = new CountDownLatch(1);

        try (ShaderPipelineManager manager =
                new ShaderPipelineManager(
                        () -> {
                            if (calls.getAndIncrement() >= 1) {
                                reloadStarted.countDown();
                                try {
                                    releaseReload.await(5, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                throw new IllegalStateException("Simulated reload failure");
                            }
                            return null;
                        },
                        clock::get,
                        null)) {

            assertEquals(
                    ShaderPipelineManager.PipelineState.UNINITIALIZED, manager.pipelineState());

            ShaderPipelineManager.CompileRequestContext okCtx =
                    new ShaderPipelineManager.CompileRequestContext(
                            HardwareSnapshot.UNKNOWN,
                            BackendProfile.BASELINE_SSBO,
                            0L,
                            () -> 0L,
                            false,
                            false,
                            32,
                            32);

            // Inject a test compiler via package-private helper override: use immediate bundle
            // compilation
            // by supplying a valid dummy compiler isn't needed if we test via buildValidBundle +
            // hot reload.
            // Here we verify initial failure transitions UNINITIALIZED -> COMPILING_SHADERS ->
            // FALLBACK_ERROR
            // when compilerFactory returns null.
            manager.triggerAsyncShaderCompile(() -> okCtx).get(5, TimeUnit.SECONDS);
            manager.pollCompletedShaderSwap(1L, _ -> {});
            assertEquals(
                    ShaderPipelineManager.PipelineState.FALLBACK_ERROR, manager.pipelineState());
            assertFalse(manager.lastError().isEmpty());

            // Now install a valid bundle synchronously and verify READY + seamless reload failure
            // preservation
            EnumMap<ComputePassId, byte[]> spirv = new EnumMap<>(ComputePassId.class);
            for (ComputePassId id : ComputePassId.values()) {
                spirv.put(id, new byte[] {1, 2, 3, 4});
            }
            CompiledPipelineBundle validBundle =
                    new CompiledPipelineBundle(
                            spirv, "vert", "fragNoDepth", "fragDepth", "fragDiff", 1L);
            manager.hotReloadBridge()
                    .installSync(validBundle, 2L, CompiledPipelineBundle::closeUnusedPrebuilt);
            manager.markReadyForTest();
            assertEquals(ShaderPipelineManager.PipelineState.READY, manager.pipelineState());

            // Trigger failing async reload while READY: must keep READY both in-flight and after
            // failure
            var future = manager.triggerAsyncShaderCompile(() -> okCtx);
            assertTrue(reloadStarted.await(5, TimeUnit.SECONDS));
            assertEquals(ShaderPipelineManager.PipelineState.READY, manager.pipelineState());
            assertEquals(1, manager.reloadAttemptCount());
            assertEquals(0, manager.shaderRecompileCount());
            releaseReload.countDown();
            future.get(5, TimeUnit.SECONDS);
            manager.pollCompletedShaderSwap(3L, _ -> {});
            assertEquals(ShaderPipelineManager.PipelineState.READY, manager.pipelineState());
            assertEquals(0, manager.shaderRecompileCount());
            assertTrue(manager.activeBundle().isCompiled());
        }
    }

    @Test
    void buildComputeCompileMacrosExcludesTierBAndTierCKnobs() {
        HardwareSnapshot hw =
                new HardwareSnapshot(
                        "NVIDIA GeForce GTX 1070",
                        0x10DE,
                        "IMR_DESKTOP",
                        "1.3.0",
                        15,
                        32,
                        49152,
                        8L << 30,
                        true,
                        false,
                        true,
                        true,
                        24,
                        12,
                        512,
                        12,
                        8);
        Map<String, String> macros = ShaderPipelineManager.buildComputeCompileMacros(hw, true);
        assertEquals("12", macros.get("RASTER_BATCH_SIZE"));
        assertEquals("8", macros.get("TRANSLUCENT_BATCH_SIZE"));
        assertEquals("512", macros.get("CUTOUT_COMPACT_CAP"));
        assertFalse(macros.containsKey("USE_SHARED_INT64_ATOMICS"));
        assertFalse(macros.containsKey("MICRO_MAX_PIXELS"));
        assertFalse(macros.containsKey("HEAVY_TILE_CHUNK_QUADS"));
        assertEquals(
                BackendProfile.IMR_SSBO_MODERN_FP16,
                ShaderPipelineManager.clampToSupportedLiveProfile(
                        BackendProfile.IMR_SSBO_MODERN_FP16));
        assertEquals(
                BackendProfile.IMR_SSBO_MINMAX,
                ShaderPipelineManager.clampToSupportedLiveProfile(BackendProfile.IMR_SSBO_MINMAX));
    }
}
