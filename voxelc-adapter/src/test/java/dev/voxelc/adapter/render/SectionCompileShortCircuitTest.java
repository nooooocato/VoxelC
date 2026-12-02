package dev.voxelc.adapter.render;

import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.port.VulkanBackendPort;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import java.lang.reflect.Field;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for FR-1: vanilla {@code SectionCompiler} short-circuiting during VoxelC takeover
 * and debounced {@code allChanged()} section rebuild when leaving short-circuit state.
 */
final class SectionCompileShortCircuitTest {

    @AfterEach
    void resetHooks() {
        SectionCompileHooks.setVanillaCompileShortCircuited(false);
        SectionCompileHooks.setCompileListener(null);
    }

    @Test
    void shortCircuitPredicateRequiresEnabledTakeoverAndNoDiffCompare() {
        assertTrue(SectionCompileHooks.shouldShortCircuitVanillaCompile(true, true, false));
        assertFalse(SectionCompileHooks.shouldShortCircuitVanillaCompile(false, true, false));
        assertFalse(SectionCompileHooks.shouldShortCircuitVanillaCompile(true, false, false));
        assertFalse(SectionCompileHooks.shouldShortCircuitVanillaCompile(true, true, true));
    }

    @Test
    void exitingShortCircuitViaOffOrDiffTriggersForceRebuildOnce() throws Exception {
        AtomicInteger forceRebuildCalls = new AtomicInteger();
        VoxelCControlController.ClientRuntimeHooks hooks = new VoxelCControlController.ClientRuntimeHooks() {
            @Override
            public boolean rebuildSections() {
                return true;
            }

            @Override
            public boolean forceRebuildSections() {
                forceRebuildCalls.incrementAndGet();
                return true;
            }

            @Override
            public boolean reloadShadersImmediate() {
                return true;
            }

            @Override
            public boolean queueShaderReloadNextFrame() {
                return true;
            }
        };

        TerrainConfig config = new TerrainConfig();
        config.setViewMode(DebugViewMode.SHADED);
        config.setSuppressVanillaFullBlocks(false);
        VoxelCControlController controller = new VoxelCControlController(config, hooks);

        AtomicLong clock = new AtomicLong(1_000_000_000L);
        try (VoxelCLiveRenderer renderer = new VoxelCLiveRenderer(
                controller,
                fakeActiveBackendPort(),
                new TerrainCoordinator(),
                RefuxSlangBackend::new,
                clock::get)) {

            forceTakeoverReady(renderer);

            // Frame 1: active takeover without F10 diff -> short-circuit enabled, no rebuild triggered.
            clock.addAndGet(16_000_000L);
            renderer.onLevelRenderFrame(1280, 720);
            assertTrue(SectionCompileHooks.isVanillaCompileShortCircuited());
            assertEquals(0, forceRebuildCalls.get());

            // F10 Vanilla Diff toggled ON -> exits short-circuit and triggers one rebuild.
            config.setSuppressVanillaFullBlocks(true);
            clock.addAndGet(16_000_000L);
            renderer.onLevelRenderFrame(1280, 720);
            assertFalse(SectionCompileHooks.isVanillaCompileShortCircuited());
            assertEquals(1, forceRebuildCalls.get());

            // Subsequent frame in Diff mode -> debounced, must NOT trigger another rebuild.
            clock.addAndGet(16_000_000L);
            renderer.onLevelRenderFrame(1280, 720);
            assertFalse(SectionCompileHooks.isVanillaCompileShortCircuited());
            assertEquals(1, forceRebuildCalls.get());

            // Exit Diff mode -> re-enters short-circuit without triggering vanilla rebuild.
            config.setSuppressVanillaFullBlocks(false);
            clock.addAndGet(16_000_000L);
            renderer.onLevelRenderFrame(1280, 720);
            assertTrue(SectionCompileHooks.isVanillaCompileShortCircuited());
            assertEquals(1, forceRebuildCalls.get());

            // F8 toggled to OFF -> exits short-circuit and triggers one rebuild.
            config.setViewMode(DebugViewMode.OFF);
            clock.addAndGet(16_000_000L);
            renderer.onLevelRenderFrame(1280, 720);
            assertFalse(SectionCompileHooks.isVanillaCompileShortCircuited());
            assertEquals(2, forceRebuildCalls.get());

            // Subsequent OFF frame -> debounced.
            clock.addAndGet(16_000_000L);
            renderer.onLevelRenderFrame(1280, 720);
            assertEquals(2, forceRebuildCalls.get());

            // Return to SHADED -> re-enters short-circuit.
            config.setViewMode(DebugViewMode.SHADED);
            clock.addAndGet(16_000_000L);
            renderer.onLevelRenderFrame(1280, 720);
            assertTrue(SectionCompileHooks.isVanillaCompileShortCircuited());
            assertEquals(2, forceRebuildCalls.get());

            // Switch to overlay debug view WITHOUT vanilla suppression -> must exit short-circuit and rebuild.
            config.setViewMode(DebugViewMode.NORMAL_MATERIAL);
            clock.addAndGet(16_000_000L);
            renderer.onLevelRenderFrame(1280, 720);
            assertFalse(SectionCompileHooks.isVanillaCompileShortCircuited());
            assertEquals(3, forceRebuildCalls.get());
        }
        assertFalse(SectionCompileHooks.isVanillaCompileShortCircuited());
    }

    private static void forceTakeoverReady(VoxelCLiveRenderer renderer) throws Exception {
        setField(renderer, "capabilityProbed", true);
        Field managerField = VoxelCLiveRenderer.class.getDeclaredField("shaderManager");
        managerField.setAccessible(true);
        ShaderPipelineManager manager = (ShaderPipelineManager) managerField.get(renderer);
        manager.markReadyForTest();
        setField(renderer, "residentSections", 16);
        setField(renderer, "initialTakeoverReady", true);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static VulkanBackendPort fakeActiveBackendPort() {
        return new VulkanBackendPort() {
            @Override
            public boolean isVulkanBackendActive() {
                return true;
            }

            @Override
            public long physicalDeviceHandle() {
                return 0L;
            }

            @Override
            public long deviceHandle() {
                return 0L;
            }

            @Override
            public long currentCommandBufferHandle() {
                return 0L;
            }

            @Override
            public Set<String> enabledFeatures() {
                return Set.of("INT64_ATOMICS");
            }

            @Override
            public boolean isBufferInt64AtomicsEnabled() {
                return true;
            }

            @Override
            public boolean isSharedInt64AtomicsEnabled() {
                return false;
            }

            @Override
            public boolean isBindlessTexturesEnabled() {
                return false;
            }

            @Override
            public boolean isSubgroupSizeControlEnabled() {
                return false;
            }
        };
    }
}
