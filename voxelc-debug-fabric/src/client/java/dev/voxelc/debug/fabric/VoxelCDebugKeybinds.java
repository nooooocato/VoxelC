package dev.voxelc.debug.fabric;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;

/**
 * Registers and polls the dev-only {@code F6} quick-bookmark keybind inside {@code voxelc-debug-fabric}.
 */
public final class VoxelCDebugKeybinds {

    private final KeyMapping bookmarkKey;

    private VoxelCDebugKeybinds(KeyMapping bookmarkKey) {
        this.bookmarkKey = bookmarkKey;
    }

    /** Registers {@code F6} with Fabric's {@link KeyMappingHelper}. */
    public static VoxelCDebugKeybinds register() {
        return new VoxelCDebugKeybinds(KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.voxelc.quick_bookmark", InputConstants.Type.KEYBOARD, InputConstants.KEY_F6,
                KeyMapping.Category.DEBUG)));
    }

    /** Polls {@code F6} clicks on the client tick. */
    public void poll(Runnable onQuickBookmark) {
        while (bookmarkKey.consumeClick()) {
            if (onQuickBookmark != null) {
                onQuickBookmark.run();
            }
        }
    }
}
