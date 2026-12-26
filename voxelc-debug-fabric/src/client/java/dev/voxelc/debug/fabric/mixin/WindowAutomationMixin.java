package dev.voxelc.debug.fabric.mixin;

import com.mojang.blaze3d.platform.Window;
import com.mojang.renderpearl.api.device.GpuBackend;
import dev.voxelc.debug.fabric.DebugAutomationMixinBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Thin Mixin applying unobtrusive SDL3 non-focusable window hints and flags when {@code
 * -Dvoxelc.automation=true} is active.
 */
@Mixin(Window.class)
public abstract class WindowAutomationMixin {

    @Inject(method = "createWindow", at = @At("HEAD"))
    private void voxelc$applyAutomationWindowHints(
            GpuBackend backend,
            int width,
            int height,
            String title,
            CallbackInfoReturnable<Long> cir) {
        DebugAutomationMixinBridge.onBeforeCreateWindow();
    }

    @ModifyArg(
            method = "createWindow",
            at =
                    @At(
                            value = "INVOKE",
                            target =
                                    "Lcom/mojang/renderpearl/api/device/GpuBackend;createWindow(Ljava/lang/String;IIJ)J"),
            index = 0)
    private String voxelc$adjustAutomationWindowTitle(String baseTitle) {
        return DebugAutomationMixinBridge.formatWindowTitle(baseTitle);
    }

    @ModifyArg(
            method = "createWindow",
            at =
                    @At(
                            value = "INVOKE",
                            target =
                                    "Lcom/mojang/renderpearl/api/device/GpuBackend;createWindow(Ljava/lang/String;IIJ)J"),
            index = 3)
    private long voxelc$adjustAutomationWindowFlags(long baseFlags) {
        return DebugAutomationMixinBridge.adjustWindowCreateFlags(baseFlags);
    }
}
