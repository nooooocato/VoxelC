package dev.voxelc.debug.fabric.mixin;

import dev.voxelc.debug.fabric.DebugAutomationMixinBridge;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Locks {@link LocalPlayer#getWaterVision()} during underwater Pose Lock and keeps the player
 * entity anchored at the freeze origin while Detached Inspection FreeCam is active.
 */
@Mixin(LocalPlayer.class)
public abstract class LocalPlayerAutomationMixin {

    @Inject(method = "aiStep", at = @At("HEAD"))
    private void voxelc$anchorPlayerDuringFreeCam(CallbackInfo ci) {
        if (DebugAutomationMixinBridge.isInspectionFreeCamActive()) {
            LocalPlayer self = (LocalPlayer) (Object) this;
            double ax = DebugAutomationMixinBridge.freeCamAnchorX();
            double ay = DebugAutomationMixinBridge.freeCamAnchorY();
            double az = DebugAutomationMixinBridge.freeCamAnchorZ();
            self.setPos(ax, ay, az);
            self.setDeltaMovement(Vec3.ZERO);
        }
    }

    @Inject(method = "getWaterVision", at = @At("HEAD"), cancellable = true)
    private void voxelc$lockUnderwaterVision(CallbackInfoReturnable<Float> cir) {
        if (DebugAutomationMixinBridge.isUnderwaterPoseLocked()) {
            cir.setReturnValue(1.0f);
        }
    }
}
