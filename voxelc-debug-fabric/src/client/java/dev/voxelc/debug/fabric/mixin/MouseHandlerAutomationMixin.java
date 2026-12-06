package dev.voxelc.debug.fabric.mixin;

import dev.voxelc.debug.fabric.DebugAutomationMixinBridge;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Thin Mixin preventing physical OS mouse cursor capture and warping when
 * {@code -Dvoxelc.automation=true} is active.
 */
@Mixin(MouseHandler.class)
public abstract class MouseHandlerAutomationMixin {

    @Inject(method = "grabMouse", at = @At("HEAD"), cancellable = true)
    private void voxelc$suppressAutomationMouseGrab(CallbackInfo ci) {
        if (DebugAutomationMixinBridge.shouldSuppressMouseGrab()) {
            ci.cancel();
        }
    }

    @Inject(method = "turnPlayer", at = @At("HEAD"), cancellable = true)
    private void voxelc$suppressMouseRotationDuringPoseLock(double movementTime, CallbackInfo ci) {
        if (DebugAutomationMixinBridge.isPoseLockActive()) {
            ci.cancel();
        }
    }
}
