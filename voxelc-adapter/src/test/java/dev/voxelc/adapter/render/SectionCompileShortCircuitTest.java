package dev.voxelc.adapter.render;

import dev.voxelc.adapter.TestHostPorts;
import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.backend.SkyAndCloudExtractor;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.testutil.StubShaderCompilerBackend;
import java.lang.reflect.Field;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for FR-1: vanilla {@code SectionCompiler} short-circuiting during VoxelC takeover
 * and debounced {@code allChanged()} section rebuild when leaving short-circuit state.
 */
final class SectionCompileShortCircuitTest {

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
            public boolean queueShaderReloadNextFrame() {
                return true;
            }
        };

        ConfigTable config = ConfigTable.defaults();
        config.setViewMode(DebugViewMode.SHADED, ConfigKey.LAYER_SESSION);
        config.setBool(ConfigKey.SUPPRESS_VANILLA_FULL_BLOCKS, false, ConfigKey.LAYER_SESSION);
        VoxelCControlController controller = new VoxelCControlController(config, hooks);

        SectionCompileHooks compileHooks = new SectionCompileHooks();
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        try (ClientFramePipeline renderer = new ClientFramePipeline(
                controller,
                TestHostPorts.fakeGraphicsPort(true, true, 0L, 0L),
                new TerrainCoordinator(),
                new RenderpearlCameraExtractor(),
                new SkyAndCloudExtractor(),
                compileHooks,
                StubShaderCompilerBackend::new,
                clock::get)) {

            forceTakeoverReady(renderer);

            // Frame 1: active takeover without F10 diff -> short-circuit enabled, no rebuild triggered.
            clock.addAndGet(16_000_000L);
            renderer.onLevelRenderFrame(1280, 720);
            assertTrue(compileHooks.isVanillaCompileShortCircuited());
            assertEquals(0, forceRebuildCalls.get());

            // F10 Vanilla Diff toggled ON -> exits short-circuit and triggers one rebuild.
            config.setBool(ConfigKey.SUPPRESS_VANILLA_FULL_BLOCKS, true, ConfigKey.LAYER_SESSION);
            clock.addAndGet(16_000_000L);
            renderer.onLevelRenderFrame(1280, 720);
            assertFalse(compileHooks.isVanillaCompileShortCircuited());
            assertEquals(1, forceRebuildCalls.get());

            // Subsequent frame in Diff mode -> debounced, must NOT trigger another rebuild.
            clock.addAndGet(16_000_000L);
            renderer.onLevelRenderFrame(1280, 720);
            assertFalse(compileHooks.isVanillaCompileShortCircuited());
            assertEquals(1, forceRebuildCalls.get());

            // Exit Diff mode -> re-enters short-circuit without triggering vanilla rebuild.
            config.setBool(ConfigKey.SUPPRESS_VANILLA_FULL_BLOCKS, false, ConfigKey.LAYER_SESSION);
            clock.addAndGet(16_000_000L);
            renderer.onLevelRenderFrame(1280, 720);
            assertTrue(compileHooks.isVanillaCompileShortCircuited());
            assertEquals(1, forceRebuildCalls.get());

            // F8 toggled to OFF -> exits short-circuit and triggers one rebuild.
            config.setViewMode(DebugViewMode.OFF, ConfigKey.LAYER_SESSION);
            clock.addAndGet(16_000_000L);
            renderer.onLevelRenderFrame(1280, 720);
            assertFalse(compileHooks.isVanillaCompileShortCircuited());
            assertEquals(2, forceRebuildCalls.get());

            // Subsequent OFF frame -> debounced.
            clock.addAndGet(16_000_000L);
            renderer.onLevelRenderFrame(1280, 720);
            assertEquals(2, forceRebuildCalls.get());

            // Return to SHADED -> re-enters short-circuit.
            config.setViewMode(DebugViewMode.SHADED, ConfigKey.LAYER_SESSION);
            clock.addAndGet(16_000_000L);
            renderer.onLevelRenderFrame(1280, 720);
            assertTrue(compileHooks.isVanillaCompileShortCircuited());
            assertEquals(2, forceRebuildCalls.get());

            // Switch to overlay debug view WITHOUT vanilla suppression -> must exit short-circuit and rebuild.
            config.setViewMode(DebugViewMode.NORMAL_MATERIAL, ConfigKey.LAYER_SESSION);
            clock.addAndGet(16_000_000L);
            renderer.onLevelRenderFrame(1280, 720);
            assertFalse(compileHooks.isVanillaCompileShortCircuited());
            assertEquals(3, forceRebuildCalls.get());
        }
        assertFalse(compileHooks.isVanillaCompileShortCircuited());
    }

    private static void forceTakeoverReady(ClientFramePipeline renderer) throws Exception {
        setField(renderer, "capabilityProbed", true);
        Field managerField = ClientFramePipeline.class.getDeclaredField("shaderManager");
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
}
