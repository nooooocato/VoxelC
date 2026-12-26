package dev.voxelc.debug.fabric.mixin;

import dev.voxelc.debug.fabric.DebugAutomationMixinBridge;
import net.minecraft.client.Camera;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Eliminates residual {@link Camera#fovModifier} / {@code oldFovModifier} exponential decay tail
 * while deterministic Pose Lock is active, preventing spurious sub-pixel radial zoom on stationary
 * temporal probes immediately after teleport or creative-flight pose locks.
 */
@Mixin(Camera.class)
public abstract class CameraAutomationMixin {

    @Shadow private float fovModifier;

    @Shadow private float oldFovModifier;

    @Shadow private boolean detached;

    @Shadow private float depthFar;

    @Shadow
    protected abstract void setRotation(float yRot, float xRot);

    @Shadow
    protected abstract void setPosition(double x, double y, double z);

    @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
    private void voxelc$freezeEnvironmentProbeDuringFreeCam(CallbackInfo ci) {
        if (DebugAutomationMixinBridge.isInspectionFreeCamActive()) {
            ci.cancel();
        }
    }

    @Inject(
            method = "update",
            at =
                    @At(
                            value = "INVOKE",
                            target = "Lnet/minecraft/client/Camera;alignWithEntity(F)V",
                            shift = At.Shift.AFTER))
    private void voxelc$applyDetachedInspectionFreeCam(CallbackInfo ci) {
        if (DebugAutomationMixinBridge.isInspectionFreeCamActive()) {
            this.setRotation(
                    DebugAutomationMixinBridge.freeCamYaw(),
                    DebugAutomationMixinBridge.freeCamPitch());
            this.setPosition(
                    DebugAutomationMixinBridge.freeCamX(),
                    DebugAutomationMixinBridge.freeCamY(),
                    DebugAutomationMixinBridge.freeCamZ());
            this.detached = true;
            this.depthFar = Math.max(this.depthFar, 16_384.0f);
        }
    }

    @Inject(method = "tickFov", at = @At("HEAD"), cancellable = true)
    private void voxelc$freezeFovModifierTickDuringPoseLock(CallbackInfo ci) {
        if (DebugAutomationMixinBridge.isPoseLockActive()) {
            float mod = DebugAutomationMixinBridge.activePoseFovModifier();
            this.fovModifier = mod;
            this.oldFovModifier = mod;
            ci.cancel();
        }
    }

    @Inject(method = "calculateFov", at = @At("HEAD"))
    private void voxelc$snapFovModifierDuringPoseLock(
            float partialTick, CallbackInfoReturnable<Float> cir) {
        if (DebugAutomationMixinBridge.isPoseLockActive()) {
            float mod = DebugAutomationMixinBridge.activePoseFovModifier();
            this.fovModifier = mod;
            this.oldFovModifier = mod;
        }
    }
}
