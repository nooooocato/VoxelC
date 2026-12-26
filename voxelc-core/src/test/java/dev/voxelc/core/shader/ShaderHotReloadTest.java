package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.ShaderCompilationException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link ShaderReloadState} and {@link ShaderPackHotReloadBridge} (Spec 4.5). */
@Tag("integration")
final class ShaderHotReloadTest {

    private static final Executor DIRECT_EXECUTOR = Runnable::run;

    @Test
    void reloadStateSwapsAtomicallyAndDefersDestructionByFramesInFlight() {
        ShaderReloadState<String> state = new ShaderReloadState<>("v1");
        List<String> destroyed = new ArrayList<>();

        state.submitAsyncReload(DIRECT_EXECUTOR, () -> "v2").join();
        assertTrue(state.pollAndSwap(10L, 3, destroyed::add));
        assertEquals(Optional.of("v2"), state.activeHandle());
        assertEquals(2L, state.generation());
        assertTrue(state.lastError().isEmpty());
        assertTrue(destroyed.isEmpty(), "Superseded handle must not be destroyed immediately");
        assertEquals(1, state.pendingRetiredCount());

        // Still within 3 frames in flight (frame 12 - 10 = 2 < 3).
        assertFalse(state.pollAndSwap(12L, 3, destroyed::add));
        assertTrue(destroyed.isEmpty());

        // At frame 13 (13 - 10 >= 3), retired handle is destroyed.
        assertFalse(state.pollAndSwap(13L, 3, destroyed::add));
        assertEquals(List.of("v1"), destroyed);
        assertEquals(0, state.pendingRetiredCount());
    }

    @Test
    void failedReloadKeepsPreviousValidHandleLiveAndRecordsError() {
        ShaderReloadState<String> state = new ShaderReloadState<>("stable-v1");
        List<String> destroyed = new ArrayList<>();

        state.submitAsyncReload(
                        DIRECT_EXECUTOR,
                        () -> {
                            throw new ShaderCompilationException(
                                    "passes/clear", "syntax error", "line 10");
                        })
                .join();

        assertFalse(state.pollAndSwap(20L, 3, destroyed::add));
        assertEquals(Optional.of("stable-v1"), state.activeHandle());
        assertEquals(1L, state.generation());
        assertTrue(state.lastError().isPresent());
        assertTrue(state.lastError().get().contains("passes/clear"));
        assertTrue(destroyed.isEmpty());
    }

    @Test
    void bindlessLayoutTransitionZeroToNonZeroTriggersReloadAfterGenerationZero() {
        ShaderReloadState<String> emptyState = new ShaderReloadState<>();
        assertFalse(emptyState.observeBindlessLayout(0L));
        assertFalse(
                emptyState.observeBindlessLayout(12345L),
                "Generation 0 must not trigger reload before initial pipeline exists");

        ShaderReloadState<String> activeState = new ShaderReloadState<>("gen1");
        assertFalse(activeState.observeBindlessLayout(0L));
        assertTrue(
                activeState.observeBindlessLayout(99999L),
                "0 -> non-zero after generation 0 must trigger bindless reload");
        assertFalse(
                activeState.observeBindlessLayout(99999L),
                "Steady non-zero layout must not re-trigger reload");
    }

    @Test
    void hotReloadBridgeRunsOnNamedDaemonThreadAndFallsBackToPathAOnError() throws Exception {
        AtomicReference<String> threadName = new AtomicReference<>();
        AtomicReference<Boolean> threadDaemon = new AtomicReference<>();
        List<String> destroyed = new ArrayList<>();

        try (ShaderPackHotReloadBridge<String> bridge =
                new ShaderPackHotReloadBridge<>("path-a-init", () -> "path-a-fallback", 2)) {

            // 1. Successful async reload on VoxelC-Slang-Compiler daemon thread.
            bridge.requestReload(
                            () -> {
                                threadName.set(Thread.currentThread().getName());
                                threadDaemon.set(Thread.currentThread().isDaemon());
                                return "custom-pack-v1";
                            })
                    .get(5, TimeUnit.SECONDS);

            assertEquals(ShaderPackHotReloadBridge.COMPILER_THREAD_NAME, threadName.get());
            assertEquals(Boolean.TRUE, threadDaemon.get());
            assertTrue(bridge.pollRenderThread(1L, destroyed::add));
            assertEquals(Optional.of("custom-pack-v1"), bridge.activePack());
            assertFalse(bridge.isUsingFallback());

            // 2. Failing reload (duplicate pass ID / compile error) falls back immediately to Path
            // A.
            bridge.requestReload(
                            () -> {
                                throw new IllegalArgumentException(
                                        "Duplicate pass ID: custom_bloom");
                            })
                    .get(5, TimeUnit.SECONDS);

            assertTrue(bridge.pollRenderThread(2L, destroyed::add));
            assertEquals(Optional.of("path-a-fallback"), bridge.activePack());
            assertTrue(bridge.isUsingFallback());
            assertTrue(bridge.lastFallbackReason().orElse("").contains("Duplicate pass ID"));

            // 3. Bindless layout 0 -> non-zero triggers automatic reload.
            Optional<CompletableFuture<Void>> triggered =
                    bridge.onBindlessLayoutObserved(42L, () -> "custom-pack-bindless");
            assertTrue(triggered.isPresent());
            triggered.get().get(5, TimeUnit.SECONDS);
            assertTrue(bridge.pollRenderThread(4L, destroyed::add));
            assertEquals(Optional.of("custom-pack-bindless"), bridge.activePack());
            assertFalse(bridge.isUsingFallback());
            assertTrue(destroyed.contains("path-a-init"));
        }
    }
}
