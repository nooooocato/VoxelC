package dev.voxelc.adapter.control;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.testutil.FakeClientHost;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VoxelCControlControllerTest {

    @Test
    void handlesF7F8ShiftF8F9AndF10KeybindSemantics() {
        RecordingHooks hooks = new RecordingHooks();
        TerrainConfig config = new TerrainConfig();
        config.setViewMode(DebugViewMode.OFF);
        VoxelCControlController controller = new VoxelCControlController(config, hooks);

        // F7 toggles detailed F3 mode
        assertFalse(config.detailedF3Mode());
        assertTrue(controller.toggleDetailedF3());
        assertTrue(config.detailedF3Mode());
        assertFalse(controller.toggleDetailedF3());

        // F9 when OFF -> async queued shader reload (never blocks render thread)
        assertTrue(controller.reloadShaders());
        assertEquals(0, hooks.immediateReloads.get());
        assertEquals(1, hooks.queuedReloads.get());

        // F8 forward: OFF -> SHADED flips vanilla suppression false -> true -> triggers section rebuild
        assertEquals(DebugViewMode.SHADED, controller.cycleViewMode(false));
        assertTrue(controller.isVanillaSuppressionEffective());
        assertEquals(1, hooks.rebuilds.get());

        // F9 when active -> queues next-frame shader reload
        assertTrue(controller.reloadShaders());
        assertEquals(0, hooks.immediateReloads.get());
        assertEquals(2, hooks.queuedReloads.get());

        // F8 forward: SHADED -> NORMAL_MATERIAL flips vanilla suppression true -> false -> rebuilds
        assertEquals(DebugViewMode.NORMAL_MATERIAL, controller.cycleViewMode(false));
        assertFalse(controller.isVanillaSuppressionEffective());
        assertEquals(2, hooks.rebuilds.get());

        // F10 toggles manual vanilla suppression in debug view and triggers rebuild
        assertTrue(controller.toggleManualVanillaSuppression());
        assertTrue(controller.isVanillaSuppressionEffective());
        assertEquals(3, hooks.rebuilds.get());

        // Shift+F8 backward: NORMAL_MATERIAL -> SHADED (suppression stays true -> no extra rebuild)
        assertEquals(DebugViewMode.SHADED, controller.cycleViewMode(true));
        assertTrue(controller.isVanillaSuppressionEffective());
        assertEquals(3, hooks.rebuilds.get());

        // Shift+F8 backward: SHADED -> OFF (suppression true -> false -> rebuilds)
        assertEquals(DebugViewMode.OFF, controller.cycleViewMode(true));
        assertFalse(controller.isVanillaSuppressionEffective());
        assertEquals(4, hooks.rebuilds.get());
    }

    @Test
    void resetDefaultsPreservesStartupOnlyTerrainConfigFields() {
        RecordingHooks hooks = new RecordingHooks();
        TerrainConfig config = new TerrainConfig();
        config.setQuadArenaCapacitySlots(1_048_576);
        config.setMaxResidentSections(8_192);
        VoxelCControlController controller = new VoxelCControlController(config, hooks);

        controller.setViewMode(DebugViewMode.OFF);
        controller.applyConfigPatch(Map.of("maxFrustumDistance", 64, "detailedF3Mode", true));
        assertEquals(1, hooks.rebuilds.get());

        assertTrue(controller.resetDefaults());
        assertEquals(DebugViewMode.SHADED, controller.viewMode());
        assertEquals(TerrainConfig.DEFAULT_MAX_FRUSTUM_DISTANCE, config.maxFrustumDistance());
        assertFalse(config.detailedF3Mode());
        // Startup-only fields preserved
        assertEquals(1_048_576, config.quadArenaCapacitySlots());
        assertEquals(8_192, config.maxResidentSections());
        // Suppression flipped false -> true on reset to SHADED
        assertEquals(2, hooks.rebuilds.get());
    }

    @Test
    void applyConfigPatchIsAtomicOnValidationFailure() {
        RecordingHooks hooks = new RecordingHooks();
        TerrainConfig config = new TerrainConfig();
        config.setViewMode(DebugViewMode.OFF);
        VoxelCControlController controller = new VoxelCControlController(config, hooks);

        assertThrows(IllegalArgumentException.class, () ->
                controller.applyConfigPatch(Map.of(
                        "maxFrustumDistance", 48,
                        "unknownField", true
                ))
        );
        // Original value untouched because patch validation is atomic
        assertEquals(TerrainConfig.DEFAULT_MAX_FRUSTUM_DISTANCE, config.maxFrustumDistance());
    }

    @Test
    void failSafeOnFrameThrowableMarksInitFailedAndRestoresVanillaRendering() {
        RecordingHooks hooks = new RecordingHooks();
        TerrainConfig config = new TerrainConfig();
        config.setViewMode(DebugViewMode.OFF);
        VoxelCControlController controller = new VoxelCControlController(config, hooks);
        controller.setViewMode(DebugViewMode.SHADED);
        assertEquals(1, hooks.rebuilds.get());
        assertTrue(controller.isVanillaSuppressionEffective());

        RuntimeException boom = new RuntimeException("VK_ERROR_DEVICE_LOST");
        controller.onFrameThrowable(boom);

        assertEquals(CapabilityEvaluator.BackendStatus.INIT_FAILED, controller.backendStatus());
        assertEquals("VK_ERROR_DEVICE_LOST", controller.failureReason());
        assertEquals(DebugViewMode.OFF, controller.viewMode());
        assertFalse(controller.isVanillaSuppressionEffective());
        assertEquals(2, hooks.rebuilds.get());
        assertSame(boom, hooks.lastError.get());
    }

    @Test
    void fakeClientHostFixtureTracksSuppressionFlipAndActions() {
        FakeClientHost host = new FakeClientHost();
        host.setViewMode(DebugViewMode.SHADED);
        assertEquals(1, host.rebuildCount());
        assertTrue(host.reloadShaders());
        assertEquals(1, host.reloadCount());
        assertTrue(host.resetDefaults());
        assertEquals(2, host.rebuildCount());
        assertEquals(1, host.resetCount());
    }

    @Test
    void exposesAndPatchesCutoutLodConfigWithoutSectionRebuild() {
        RecordingHooks hooks = new RecordingHooks();
        TerrainConfig config = new TerrainConfig();
        VoxelCControlController controller = new VoxelCControlController(config, hooks);

        assertEquals(true, controller.configValues().get("cutoutLodEnabled"));
        assertEquals(36, controller.configValues().get("cutoutLodShell1MaxDist"));
        assertEquals(16, controller.configDefaults().get("cutoutLodOpaquePromoMaxPixels"));

        assertTrue(controller.applyConfigPatch(Map.of(
                "cutoutLodEnabled", false,
                "cutoutLodShell1MaxDist", 48,
                "cutoutLodShell2MaxDist", 28,
                "cutoutLodShell3MaxDist", 16,
                "cutoutLodClutterMaxDist", 64,
                "cutoutLodOpaquePromoMaxPixels", 20,
                "cutoutLodOverlayCullMaxPixels", 2
        )));
        assertFalse(config.cutoutLodEnabled());
        assertEquals(48, config.cutoutLodShell1MaxDist());
        assertEquals(28, config.cutoutLodShell2MaxDist());
        assertEquals(16, config.cutoutLodShell3MaxDist());
        assertEquals(64, config.cutoutLodClutterMaxDist());
        assertEquals(20, config.cutoutLodOpaquePromoMaxPixels());
        assertEquals(2, config.cutoutLodOverlayCullMaxPixels());
        assertEquals(0, hooks.rebuilds.get(), "Cutout LOD runtime tuning must not force section rebuild");
    }

    private static final class RecordingHooks implements VoxelCControlController.ClientRuntimeHooks {
        final AtomicInteger rebuilds = new AtomicInteger();
        final AtomicInteger immediateReloads = new AtomicInteger();
        final AtomicInteger queuedReloads = new AtomicInteger();
        final AtomicReference<Throwable> lastError = new AtomicReference<>();

        @Override
        public boolean rebuildSections() {
            rebuilds.incrementAndGet();
            return true;
        }

        @Override
        public boolean reloadShadersImmediate() {
            immediateReloads.incrementAndGet();
            return true;
        }

        @Override
        public boolean queueShaderReloadNextFrame() {
            queuedReloads.incrementAndGet();
            return true;
        }

        @Override
        public void onInitFailed(Throwable error) {
            lastError.set(error);
        }
    }
}
