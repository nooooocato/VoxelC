package dev.voxelc.debug.fabric.mixin;

import dev.voxelc.debug.fabric.DebugAutomationMixinBridge;
import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Locks {@link LocalPlayer#getWaterVision()} to {@code 1.0f} when deterministic underwater Pose
 * Lock is active so underwater fog distance does not drift across ticks.
 */
@Mixin(LocalPlayer.class)
public abstract class LocalPlayerAutomationMixin {

    @Inject(method = "getWaterVision", at = @At("HEAD"), cancellable = true)
    private void voxelc$lockUnderwaterVision(CallbackInfoReturnable<Float> cir) {
        if (DebugAutomationMixinBridge.isUnderwaterPoseLocked()) {
            cir.setReturnValue(1.0f);
        }
    }
}
