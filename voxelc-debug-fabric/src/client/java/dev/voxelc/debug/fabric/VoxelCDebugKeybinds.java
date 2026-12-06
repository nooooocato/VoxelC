package dev.voxelc.debug.fabric;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;

/**
 * Registers and polls dev-only debug harness keybinds ({@code F6} quick-bookmark,
 * {@code Shift+F6} tick-trace toggle) strictly inside {@code voxelc-debug-fabric}.
 */
public final class VoxelCDebugKeybinds {

    private final KeyMapping bookmarkOrTraceKey;

    private VoxelCDebugKeybinds(KeyMapping bookmarkOrTraceKey) {
        this.bookmarkOrTraceKey = bookmarkOrTraceKey;
    }

    /** Registers {@code F6} with Fabric's {@link KeyMappingHelper}. */
    public static VoxelCDebugKeybinds register() {
        KeyMapping f6 = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.voxelc.bookmark_or_trace",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_F6,
                KeyMapping.Category.DEBUG
        ));
        return new VoxelCDebugKeybinds(f6);
    }

    /** Polls {@code F6} / {@code Shift+F6} clicks on the client tick. */
    public void poll(boolean shiftHeld, Runnable onQuickBookmark, Runnable onToggleTrace) {
        while (bookmarkOrTraceKey.consumeClick()) {
            if (shiftHeld) {
                if (onToggleTrace != null) {
                    onToggleTrace.run();
                }
            } else if (onQuickBookmark != null) {
                onQuickBookmark.run();
            }
        }
    }
}
