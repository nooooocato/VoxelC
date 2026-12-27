package dev.voxelc.debug.fabric;

import com.mojang.blaze3d.platform.InputConstants;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;

/**
 * Registers and polls dev-only hotkeys inside {@code voxelc-debug-fabric}:
 *
 * <ul>
 *   <li>{@code F6}: Quick-save scene bookmark
 *   <li>{@code \}: Toggle Streaming Freeze + Detached Inspection FreeCam
 *   <li>{@code ]}: Cycle LOD Mask presets ({@code ALL, L0, L1, L0|L1, L1|L2, L2|L3}; {@code
 *       Shift+]} reverses)
 *   <li>{@code [}: Crosshair 4-layer LOD X-Ray
 * </ul>
 */
public final class VoxelCDebugKeybinds {

    private final KeyMapping bookmarkKey;
    private final KeyMapping toggleFreezeFreeCamKey;
    private final KeyMapping cycleLodMaskKey;
    private final KeyMapping crosshairLodXRayKey;

    private VoxelCDebugKeybinds(
            KeyMapping bookmarkKey,
            KeyMapping toggleFreezeFreeCamKey,
            KeyMapping cycleLodMaskKey,
            KeyMapping crosshairLodXRayKey) {
        this.bookmarkKey = bookmarkKey;
        this.toggleFreezeFreeCamKey = toggleFreezeFreeCamKey;
        this.cycleLodMaskKey = cycleLodMaskKey;
        this.crosshairLodXRayKey = crosshairLodXRayKey;
    }

    /** Registers dev-only debug keybinds with Fabric's {@link KeyMappingHelper}. */
    public static VoxelCDebugKeybinds register() {
        KeyMapping bookmark =
                KeyMappingHelper.registerKeyMapping(
                        new KeyMapping(
                                "key.voxelc.quick_bookmark",
                                InputConstants.Type.KEYBOARD,
                                InputConstants.KEY_F6,
                                KeyMapping.Category.DEBUG));
        KeyMapping freezeCam =
                KeyMappingHelper.registerKeyMapping(
                        new KeyMapping(
                                "key.voxelc.toggle_freeze_freecam",
                                InputConstants.Type.KEYBOARD,
                                InputConstants.KEY_BACKSLASH,
                                KeyMapping.Category.DEBUG));
        KeyMapping cycleMask =
                KeyMappingHelper.registerKeyMapping(
                        new KeyMapping(
                                "key.voxelc.cycle_lod_mask",
                                InputConstants.Type.KEYBOARD,
                                InputConstants.KEY_RBRACKET,
                                KeyMapping.Category.DEBUG));
        KeyMapping xray =
                KeyMappingHelper.registerKeyMapping(
                        new KeyMapping(
                                "key.voxelc.crosshair_lod_xray",
                                InputConstants.Type.KEYBOARD,
                                InputConstants.KEY_LBRACKET,
                                KeyMapping.Category.DEBUG));
        return new VoxelCDebugKeybinds(bookmark, freezeCam, cycleMask, xray);
    }

    /** Polls {@code F6} clicks on the client tick (legacy 1-arg overload). */
    public void poll(Runnable onQuickBookmark) {
        poll(onQuickBookmark, null, null, null, false);
    }

    /** Polls all dev-only debug hotkeys on the client tick. */
    public void poll(
            Runnable onQuickBookmark,
            Runnable onToggleFreezeFreeCam,
            Consumer<Boolean> onCycleLodMask,
            Runnable onCrosshairLodXRay,
            boolean shiftHeld) {
        poll(
                onQuickBookmark,
                onToggleFreezeFreeCam,
                onCycleLodMask,
                onCrosshairLodXRay,
                () -> shiftHeld);
    }

    /** Polls all dev-only debug hotkeys on the client tick with lazy Shift evaluation. */
    public void poll(
            Runnable onQuickBookmark,
            Runnable onToggleFreezeFreeCam,
            Consumer<Boolean> onCycleLodMask,
            Runnable onCrosshairLodXRay,
            BooleanSupplier shiftHeldSupplier) {
        while (bookmarkKey.consumeClick()) {
            if (onQuickBookmark != null) {
                onQuickBookmark.run();
            }
        }
        while (toggleFreezeFreeCamKey.consumeClick()) {
            if (onToggleFreezeFreeCam != null) {
                onToggleFreezeFreeCam.run();
            }
        }
        while (cycleLodMaskKey.consumeClick()) {
            if (onCycleLodMask != null) {
                onCycleLodMask.accept(
                        shiftHeldSupplier != null && shiftHeldSupplier.getAsBoolean());
            }
        }
        while (crosshairLodXRayKey.consumeClick()) {
            if (onCrosshairLodXRay != null) {
                onCrosshairLodXRay.run();
            }
        }
    }
}
