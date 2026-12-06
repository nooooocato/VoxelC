package dev.voxelc.adapter.render;

import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderReflection;
import dev.voxelc.compiler.api.ShaderTarget;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShaderHotReloadAwaitTest {

    @Test
    void failsFastWhenWorldFramesCannotExecute() throws Exception {
        try (ShaderPipelineManager manager = new ShaderPipelineManager(
                () -> new StubReloadCompiler(false, new AtomicInteger()),
                System::nanoTime,
                null)) {

            ShaderReloadOutcome noWorld = manager.reloadShadersAndAwait(
                    new ShaderReloadPrecheck(false, "net.minecraft.client.gui.screens.TitleScreen", false, true))
                    .get(1, TimeUnit.SECONDS);
            assertFalse(noWorld.ok());
            assertTrue(noWorld.lastError().contains("TitleScreen") || noWorld.lastError().contains("world"));
            assertEquals(0, noWorld.shaderRecompileCount());

            ShaderReloadOutcome pausedScreen = manager.reloadShadersAndAwait(
                    new ShaderReloadPrecheck(true, "net.minecraft.client.gui.screens.PauseScreen", false, true))
                    .get(1, TimeUnit.SECONDS);
            assertFalse(pausedScreen.ok());
            assertTrue(pausedScreen.lastError().contains("PauseScreen"));

            ShaderReloadOutcome iconified = manager.reloadShadersAndAwait(
                    new ShaderReloadPrecheck(true, null, true, true))
                    .get(1, TimeUnit.SECONDS);
            assertFalse(iconified.ok());
            assertTrue(iconified.lastError().toLowerCase().contains("iconified")
                    || iconified.lastError().toLowerCase().contains("minimized"));
            assertFalse(manager.pendingShaderReload());
        }
    }

    @Test
    void awaitsRealGpuSessionSwapAndIsaRefreshAndPreservesCountsOnFailure() throws Exception {
        AtomicLong clock = new AtomicLong(10_000_000L);
        AtomicBoolean failNextCompile = new AtomicBoolean(false);
        AtomicInteger invalidatedCount = new AtomicInteger();

        try (ShaderPipelineManager manager = new ShaderPipelineManager(
                () -> new StubReloadCompiler(failNextCompile.get(), invalidatedCount),
                () -> clock.addAndGet(5_000_000L),
                null)) {

            EnumMap<ComputePassId, byte[]> initialSpirv = new EnumMap<>(ComputePassId.class);
            for (ComputePassId id : ComputePassId.values()) {
                initialSpirv.put(id, new byte[]{1, 2, 3, 4});
            }
            CompiledPipelineBundle initialBundle = new CompiledPipelineBundle(
                    initialSpirv, "vert", "frag0", "frag1", "frag2", 2L);
            manager.hotReloadBridge().installSync(initialBundle, 1L, CompiledPipelineBundle::closeUnusedPrebuilt);
            manager.markReadyForTest();

            ShaderPipelineManager.CompileRequestContext ctx = new ShaderPipelineManager.CompileRequestContext(
                    HardwareSnapshot.UNKNOWN,
                    BackendProfile.BASELINE_SSBO,
                    0L,
                    () -> 0L,
                    false,
                    false,
                    32,
                    32);

            // 1. Successful reload: must NOT complete until notifyGpuPipelineSwapped fires!
            CompletableFuture<ShaderReloadOutcome> okReload =
                    manager.reloadShadersAndAwait(ShaderReloadPrecheck.READY);
            assertTrue(manager.consumePendingShaderReload());
            manager.triggerAsyncShaderCompile(false, () -> ctx).get(5, TimeUnit.SECONDS);
            assertEquals(1, invalidatedCount.get(), "Hot-reload must invalidate compiler source caches");
            assertFalse(okReload.isDone(), "Must not complete before render-thread poll");

            manager.pollCompletedShaderSwap(2L, err -> {});
            assertEquals(1, manager.shaderRecompileCount());
            assertEquals(1, manager.reloadAttemptCount());
            assertFalse(okReload.isDone(), "Must wait until GpuRenderSession swaps PSO and publishes ISA");

            CompiledPipelineBundle swappedBundle = manager.activeBundle();
            manager.notifyGpuPipelineSwapped(swappedBundle, 15);
            ShaderReloadOutcome okOutcome = okReload.get(1, TimeUnit.SECONDS);
            assertTrue(okOutcome.ok());
            assertEquals(1, okOutcome.shaderRecompileCount());
            assertEquals(1, okOutcome.reloadAttemptCount());
            assertTrue(okOutcome.compileDurationMs() >= 5L);
            assertEquals("", okOutcome.lastError());
            assertEquals(15, okOutcome.refreshedIsaPassCount());

            // 2. Failing reload: must complete on pollCompletedShaderSwap, keep old bundle, and NOT increment shaderRecompileCount!
            failNextCompile.set(true);
            CompletableFuture<ShaderReloadOutcome> failedReload =
                    manager.reloadShadersAndAwait(ShaderReloadPrecheck.READY);
            assertTrue(manager.consumePendingShaderReload());
            manager.triggerAsyncShaderCompile(false, () -> ctx).get(5, TimeUnit.SECONDS);
            manager.pollCompletedShaderSwap(3L, err -> {});

            assertTrue(failedReload.isDone(), "Failed reload must resolve without hanging for PSO swap");
            ShaderReloadOutcome failOutcome = failedReload.get(1, TimeUnit.SECONDS);
            assertFalse(failOutcome.ok());
            assertEquals(1, failOutcome.shaderRecompileCount(), "Failed reload must NOT increment shaderRecompileCount");
            assertEquals(2, failOutcome.reloadAttemptCount());
            assertTrue(failOutcome.lastError().contains("Simulated Slang syntax error"));
            assertEquals(0, failOutcome.refreshedIsaPassCount());
            assertEquals(ShaderPipelineManager.PipelineState.READY, manager.pipelineState());
            assertEquals(swappedBundle, manager.activeBundle());
        }
    }

    private static final class StubReloadCompiler implements ShaderCompilerBackend {
        private final boolean fail;
        private final AtomicInteger invalidatedCount;

        private StubReloadCompiler(boolean fail, AtomicInteger invalidatedCount) {
            this.fail = fail;
            this.invalidatedCount = invalidatedCount;
        }

        @Override
        public String backendId() {
            return "stub-reload";
        }

        @Override
        public String compilerVersionTag() {
            return "stub-1.0";
        }

        @Override
        public void invalidateSourceCaches() {
            invalidatedCount.incrementAndGet();
        }

        @Override
        public CompiledArtifact compile(CompileRequest request) {
            if (fail) {
                throw new IllegalStateException("Simulated Slang syntax error");
            }
            ShaderCompileOptions opts = request.options();
            byte[] payload = opts.target() == ShaderTarget.GLSL
                    ? "#version 460\nvoid main() {}\n".getBytes(StandardCharsets.UTF_8)
                    : new byte[]{0x03, 0x02, 0x23, 0x07, 0x01, 0x00, 0x05, 0x00};
            return new CompiledArtifact(
                    request.moduleName(),
                    request.entryPoint(),
                    opts.target(),
                    payload,
                    List.of(),
                    ShaderReflection.empty());
        }

        @Override
        public void close() {
        }
    }
}
