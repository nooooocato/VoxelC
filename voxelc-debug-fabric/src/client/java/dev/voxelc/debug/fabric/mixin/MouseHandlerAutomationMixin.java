package dev.voxelc.debug.fabric.mixin;

import dev.voxelc.debug.fabric.DebugAutomationMixinBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Thin Mixin preventing physical OS mouse cursor capture/warping under automation, locking rotation
 * during Pose Lock, and routing mouse look + scroll wheel speed into Detached FreeCam.
 */
@Mixin(MouseHandler.class)
public abstract class MouseHandlerAutomationMixin {

    @Shadow @Final private Minecraft minecraft;

    @Shadow private double accumulatedDX;

    @Shadow private double accumulatedDY;

    @Inject(method = "grabMouse", at = @At("HEAD"), cancellable = true)
    private void voxelc$suppressAutomationMouseGrab(CallbackInfo ci) {
        if (DebugAutomationMixinBridge.shouldSuppressMouseGrab()) {
            ci.cancel();
        }
    }

    @Inject(method = "onScroll", at = @At("HEAD"), cancellable = true)
    private void voxelc$adjustFreeCamSpeedOnScroll(
            long window, double xOffset, double yOffset, CallbackInfo ci) {
        if (minecraft != null
                && (minecraft.gui == null || minecraft.gui.screen() == null)
                && DebugAutomationMixinBridge.onFreeCamMouseScroll(yOffset)) {
            ci.cancel();
        }
    }

    @Inject(method = "turnPlayer", at = @At("HEAD"), cancellable = true)
    private void voxelc$suppressMouseRotationDuringPoseLock(double movementTime, CallbackInfo ci) {
        if (DebugAutomationMixinBridge.isPoseLockActive()) {
            ci.cancel();
            return;
        }
        if (DebugAutomationMixinBridge.isInspectionFreeCamActive()) {
            double sens =
                    minecraft != null && minecraft.options != null
                            ? minecraft.options.sensitivity().get() * 0.6 + 0.2
                            : 0.5;
            double mult = sens * sens * sens * 8.0;
            double dx = accumulatedDX * mult;
            double dy = accumulatedDY * mult;
            if (minecraft != null && minecraft.options != null) {
                if (Boolean.TRUE.equals(minecraft.options.invertMouseX().get())) {
                    dx = -dx;
                }
                if (Boolean.TRUE.equals(minecraft.options.invertMouseY().get())) {
                    dy = -dy;
                }
            }
            DebugAutomationMixinBridge.onFreeCamLookDelta((float) (dx * 0.15), (float) (dy * 0.15));
            accumulatedDX = 0.0;
            accumulatedDY = 0.0;
            ci.cancel();
        }
    }
}
