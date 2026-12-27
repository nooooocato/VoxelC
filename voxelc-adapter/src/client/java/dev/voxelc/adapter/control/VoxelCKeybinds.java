package dev.voxelc.adapter.control;

import com.mojang.blaze3d.platform.InputConstants;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;

/**
 * Registers and polls the four VoxelC client keybinds (F7–F10) on Minecraft 26.3 / Fabric API (Spec
 * Section 3.1 &amp; 4.5).
 */
public final class VoxelCKeybinds {

    private final KeyMapping toggleDetailedF3Key;
    private final KeyMapping cycleViewModeKey;
    private final KeyMapping reloadShadersKey;
    private final KeyMapping toggleVanillaSuppressionKey;

    private VoxelCKeybinds(
            KeyMapping toggleDetailedF3Key,
            KeyMapping cycleViewModeKey,
            KeyMapping reloadShadersKey,
            KeyMapping toggleVanillaSuppressionKey) {
        this.toggleDetailedF3Key = toggleDetailedF3Key;
        this.cycleViewModeKey = cycleViewModeKey;
        this.reloadShadersKey = reloadShadersKey;
        this.toggleVanillaSuppressionKey = toggleVanillaSuppressionKey;
    }

    /**
     * Registers F7 (detailed F3), F8 (cycle view mode), F9 (reload shaders), and F10 (toggle manual
     * vanilla suppression) with Fabric's {@link KeyMappingHelper}.
     *
     * @return registered keybind bundle
     */
    public static VoxelCKeybinds register() {
        KeyMapping f7 =
                KeyMappingHelper.registerKeyMapping(
                        new KeyMapping(
                                "key.voxelc.toggle_detailed_f3",
                                InputConstants.Type.KEYBOARD,
                                InputConstants.KEY_F7,
                                KeyMapping.Category.DEBUG));
        KeyMapping f8 =
                KeyMappingHelper.registerKeyMapping(
                        new KeyMapping(
                                "key.voxelc.cycle_view_mode",
                                InputConstants.Type.KEYBOARD,
                                InputConstants.KEY_F8,
                                KeyMapping.Category.DEBUG));
        KeyMapping f9 =
                KeyMappingHelper.registerKeyMapping(
                        new KeyMapping(
                                "key.voxelc.reload_shaders",
                                InputConstants.Type.KEYBOARD,
                                InputConstants.KEY_F9,
                                KeyMapping.Category.DEBUG));
        KeyMapping f10 =
                KeyMappingHelper.registerKeyMapping(
                        new KeyMapping(
                                "key.voxelc.toggle_vanilla_suppression",
                                InputConstants.Type.KEYBOARD,
                                InputConstants.KEY_F10,
                                KeyMapping.Category.DEBUG));
        return new VoxelCKeybinds(f7, f8, f9, f10);
    }

    /**
     * Consumes pending keybind clicks on the client tick and dispatches them to {@code controller}.
     *
     * @param controller active VoxelC control controller
     * @param shiftHeld whether Left or Right Shift is currently held (for Shift+F8 backward cycle)
     */
    public void poll(VoxelCControlController controller, boolean shiftHeld) {
        poll(controller, () -> shiftHeld);
    }

    /**
     * Consumes pending keybind clicks on the client tick, querying {@code shiftHeldSupplier} lazily
     * only when a Shift-modified keybind actually fires (zero per-tick SDL keyboard-state allocs).
     */
    public void poll(VoxelCControlController controller, BooleanSupplier shiftHeldSupplier) {
        Objects.requireNonNull(controller, "controller");
        Objects.requireNonNull(shiftHeldSupplier, "shiftHeldSupplier");
        while (toggleDetailedF3Key.consumeClick()) {
            controller.toggleDetailedF3();
        }
        while (cycleViewModeKey.consumeClick()) {
            controller.cycleViewMode(shiftHeldSupplier.getAsBoolean());
        }
        while (reloadShadersKey.consumeClick()) {
            controller.reloadShaders();
        }
        while (toggleVanillaSuppressionKey.consumeClick()) {
            if (shiftHeldSupplier.getAsBoolean()) {
                controller.inspectCrosshair();
            } else {
                controller.toggleManualVanillaSuppression();
            }
        }
    }
}
