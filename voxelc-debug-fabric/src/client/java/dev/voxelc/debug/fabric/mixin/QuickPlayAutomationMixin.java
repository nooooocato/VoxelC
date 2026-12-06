package dev.voxelc.debug.fabric.mixin;

import dev.voxelc.debug.fabric.DebugAutomationMixinBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.client.quickplay.QuickPlay;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Thin Mixin auto-creating the deterministic {@code voxelc_autotest} superflat world when
 * {@code QuickPlay} boots in automation auto-world mode and the save does not yet exist.
 */
@Mixin(QuickPlay.class)
public abstract class QuickPlayAutomationMixin {

    @Inject(method = "joinSingleplayerWorld", at = @At("HEAD"), cancellable = true)
    private static void voxelc$autoCreateTestWorldIfMissing(
            Minecraft mc,
            String worldId,
            CallbackInfo ci) {
        if (DebugAutomationMixinBridge.tryCreateAutoTestWorldIfMissing(mc, worldId)) {
            ci.cancel();
        }
    }
}
