package dev.voxelc.adapter.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.api.LodPreset;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.testutil.FakeClientHost;
import dev.voxelc.testutil.HardwareProbeFixtures;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class VoxelCControlControllerTest {

    @Test
    void handlesF7F8ShiftF8F9AndF10KeybindSemantics() {
        RecordingHooks hooks = new RecordingHooks();
        ConfigTable config = ConfigTable.defaults();
        config.setViewMode(DebugViewMode.OFF, ConfigKey.LAYER_SESSION);
        VoxelCControlController controller = new VoxelCControlController(config, hooks);

        // F7 toggles detailed F3 mode
        assertFalse(config.getBool(ConfigKey.DETAILED_F3_MODE));
        assertTrue(controller.toggleDetailedF3());
        assertTrue(config.getBool(ConfigKey.DETAILED_F3_MODE));
        assertFalse(controller.toggleDetailedF3());

        // F9 when OFF -> async queued shader reload (never blocks render thread)
        assertTrue(controller.reloadShaders());
        assertEquals(1, hooks.queuedReloads.get());

        // F8 forward: OFF -> SHADED flips vanilla suppression false -> true -> triggers section
        // rebuild
        assertEquals(DebugViewMode.SHADED, controller.cycleViewMode(false));
        assertTrue(controller.isVanillaSuppressionEffective());
        assertEquals(1, hooks.rebuilds.get());

        // F9 when active -> queues next-frame shader reload
        assertTrue(controller.reloadShaders());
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
    void resetDefaultsPreservesStartupOnlyFields() {
        RecordingHooks hooks = new RecordingHooks();
        ConfigTable config = ConfigTable.defaults();
        config.setInt(ConfigKey.QUAD_ARENA_CAPACITY_SLOTS, 1_048_576, ConfigKey.LAYER_USER);
        config.setInt(ConfigKey.MAX_RESIDENT_SECTIONS, 8_192, ConfigKey.LAYER_USER);
        VoxelCControlController controller = new VoxelCControlController(config, hooks);

        controller.setViewMode(DebugViewMode.OFF);
        int[] patchBits = new int[ConfigKey.COUNT];
        patchBits[ConfigKey.MAX_FRUSTUM_DISTANCE.ordinal()] = 64;
        patchBits[ConfigKey.DETAILED_F3_MODE.ordinal()] = 1;
        controller.applyConfigRawPatch(
                patchBits, ConfigKey.MAX_FRUSTUM_DISTANCE.bit() | ConfigKey.DETAILED_F3_MODE.bit());
        assertEquals(1, hooks.rebuilds.get());

        assertTrue(controller.resetDefaults());
        assertEquals(DebugViewMode.SHADED, controller.viewMode());
        assertEquals(
                ConfigKey.MAX_FRUSTUM_DISTANCE.defaultInt(),
                config.getInt(ConfigKey.MAX_FRUSTUM_DISTANCE));
        assertFalse(config.getBool(ConfigKey.DETAILED_F3_MODE));
        // Startup-only fields preserved
        assertEquals(1_048_576, config.getInt(ConfigKey.QUAD_ARENA_CAPACITY_SLOTS));
        assertEquals(8_192, config.getInt(ConfigKey.MAX_RESIDENT_SECTIONS));
        // Suppression flipped false -> true on reset to SHADED
        assertEquals(2, hooks.rebuilds.get());
    }

    @Test
    void applyConfigRawPatchIsAtomicOnValidationFailure() {
        RecordingHooks hooks = new RecordingHooks();
        ConfigTable config = ConfigTable.defaults();
        config.setViewMode(DebugViewMode.OFF, ConfigKey.LAYER_SESSION);
        VoxelCControlController controller = new VoxelCControlController(config, hooks);

        int[] badBits = new int[ConfigKey.COUNT];
        badBits[ConfigKey.MAX_FRUSTUM_DISTANCE.ordinal()] = 48;
        badBits[ConfigKey.QUAD_ARENA_CAPACITY_SLOTS.ordinal()] = 1024;
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        controller.applyConfigRawPatch(
                                badBits,
                                ConfigKey.MAX_FRUSTUM_DISTANCE.bit()
                                        | ConfigKey.QUAD_ARENA_CAPACITY_SLOTS.bit()));
        // Original value untouched because patch validation is atomic
        assertEquals(
                ConfigKey.MAX_FRUSTUM_DISTANCE.defaultInt(),
                config.getInt(ConfigKey.MAX_FRUSTUM_DISTANCE));
    }

    @Test
    void failSafeOnFrameThrowableMarksInitFailedAndRestoresVanillaRendering() {
        RecordingHooks hooks = new RecordingHooks();
        ConfigTable config = ConfigTable.defaults();
        config.setViewMode(DebugViewMode.OFF, ConfigKey.LAYER_SESSION);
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
    void exposesAndPatchesCutoutLodMasterToggleWithoutSectionRebuild() {
        RecordingHooks hooks = new RecordingHooks();
        ConfigTable config = ConfigTable.defaults();
        VoxelCControlController controller = new VoxelCControlController(config, hooks);

        assertEquals(1, controller.configRawBits()[ConfigKey.CUTOUT_LOD_ENABLED.ordinal()]);
        assertEquals(1, controller.configDefaultBits()[ConfigKey.CUTOUT_LOD_ENABLED.ordinal()]);

        controller.setCutoutLodEnabled(false);
        assertFalse(config.getBool(ConfigKey.CUTOUT_LOD_ENABLED));
        assertEquals(
                0, hooks.rebuilds.get(), "Cutout LOD master toggle must not force section rebuild");
    }

    @Test
    void autoRenderDistanceNeverShrinksHardwareClipmapHorizonRegardlessOfCallOrder() {
        RecordingHooks hooks = new RecordingHooks();
        ConfigTable config = ConfigTable.defaults();
        VoxelCControlController controller = new VoxelCControlController(config, hooks);
        var solved8Gb = AdaptiveParameterSolver.solve(HardwareProbeFixtures.pascal1070());
        assertEquals(128, solved8Gb.maxFrustumDistance());

        // Order A: tick syncs RD=16 BEFORE Vulkan probe applies 128-chunk baseline
        controller.applyAutoRenderDistance(16);
        controller.applyAutoBaseline(solved8Gb);
        assertEquals(128, config.getInt(ConfigKey.MAX_FRUSTUM_DISTANCE));
        assertEquals(128, config.getInt(ConfigKey.OUT_OF_FRUSTUM_RETENTION_DISTANCE));

        // Order B: user lowers Vanilla RD to 8 or raises to 32 AFTER baseline -> still keeps
        // 128-chunk horizon!
        controller.applyAutoRenderDistance(8);
        assertEquals(128, config.getInt(ConfigKey.MAX_FRUSTUM_DISTANCE));
        controller.applyAutoRenderDistance(32);
        assertEquals(128, config.getInt(ConfigKey.MAX_FRUSTUM_DISTANCE));

        // Order C: mobile TBDR (16-chunk baseline) with RD=12 -> stays at 16 (not 128)!
        var solvedMobile = AdaptiveParameterSolver.solve(HardwareProbeFixtures.armMaliTbdr());
        VoxelCControlController mobileCtrl =
                new VoxelCControlController(ConfigTable.defaults(), hooks);
        mobileCtrl.applyAutoRenderDistance(12);
        mobileCtrl.applyAutoBaseline(solvedMobile);
        assertEquals(16, mobileCtrl.config().getInt(ConfigKey.MAX_FRUSTUM_DISTANCE));
    }

    @Test
    void lodPresetAndThreeKnobsCoupleAndFallbackToCustom() {
        RecordingHooks hooks = new RecordingHooks();
        ConfigTable config = ConfigTable.defaults();
        VoxelCControlController controller = new VoxelCControlController(config, hooks);

        int[] presetBits = new int[ConfigKey.COUNT];
        presetBits[ConfigKey.LOD_PRESET.ordinal()] = LodPreset.EPIC_1024.configOrdinal();
        controller.applyConfigRawPatch(presetBits, ConfigKey.LOD_PRESET.bit());
        assertEquals(LodPreset.EPIC_1024.configOrdinal(), config.getInt(ConfigKey.LOD_PRESET));
        assertEquals(1024, config.getInt(ConfigKey.HORIZON_MAX_DISTANCE));
        assertEquals(1.25f, config.getFloat(ConfigKey.QUALITY_ERROR_PX));
        assertEquals(2, config.getInt(ConfigKey.VEGETATION_QUALITY));

        int[] knobBits = new int[ConfigKey.COUNT];
        knobBits[ConfigKey.HORIZON_MAX_DISTANCE.ordinal()] = 640;
        controller.applyConfigRawPatch(knobBits, ConfigKey.HORIZON_MAX_DISTANCE.bit());
        assertEquals(LodPreset.CUSTOM.configOrdinal(), config.getInt(ConfigKey.LOD_PRESET));
        assertEquals(640, config.getInt(ConfigKey.HORIZON_MAX_DISTANCE));

        // Hardware-aware VRAM safety cap on preset selection (TBDR / <4 GB caps horizon at 256c)
        controller.setHardwareSnapshot(
                new HardwareSnapshot(
                        "ARM Mali-G78",
                        0x13B5,
                        "TBDR",
                        "1.2.0",
                        16,
                        16,
                        32768,
                        3L << 30,
                        true,
                        false,
                        true,
                        false,
                        false,
                        false,
                        16,
                        8,
                        256,
                        8,
                        4));
        int[] vistaBits = new int[ConfigKey.COUNT];
        vistaBits[ConfigKey.LOD_PRESET.ordinal()] = LodPreset.VISTA_2048.configOrdinal();
        controller.applyConfigRawPatch(vistaBits, ConfigKey.LOD_PRESET.bit());
        assertEquals(
                256,
                config.getInt(ConfigKey.HORIZON_MAX_DISTANCE),
                "TBDR hardware snapshot must clamp VISTA_2048 horizon to 256c safety ceiling");
    }

    private static final class RecordingHooks
            implements VoxelCControlController.ClientRuntimeHooks {
        final AtomicInteger rebuilds = new AtomicInteger();
        final AtomicInteger queuedReloads = new AtomicInteger();
        final AtomicReference<Throwable> lastError = new AtomicReference<>();

        @Override
        public boolean rebuildSections() {
            rebuilds.incrementAndGet();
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
