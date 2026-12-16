package dev.voxelc.debug.fabric.mixin;

import dev.voxelc.debug.fabric.DebugAutomationMixinBridge;
import net.minecraft.client.Options;
import net.minecraft.client.PreferredGraphicsApi;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Thin dev-only Mixin preventing temporary in-memory automation or Pose Lock option changes
 * (FOV, view bobbing, FOV effect scale, perspective) from being persisted to the user's
 * {@code options.txt} file, and enforcing onboarding-skip + Vulkan backend in memory when
 * automation is active.
 */
@Mixin(Options.class)
public abstract class OptionsAutomationMixin {

    @Inject(method = "load", at = @At("RETURN"))
    private void voxelc$enforceAutomationDefaultsOnLoad(CallbackInfo ci) {
        if (DebugAutomationMixinBridge.shouldSkipOnboarding()) {
            Options opts = (Options) (Object) this;
            opts.onboardAccessibility = false;
            opts.startedCleanly = true;
            opts.preferredGraphicsBackend().set(PreferredGraphicsApi.VULKAN);
        }
    }

    @Inject(method = "save", at = @At("HEAD"), cancellable = true)
    private void voxelc$suppressOptionsSaveDuringAutomation(CallbackInfo ci) {
        if (DebugAutomationMixinBridge.shouldSuppressOptionsSave()) {
            ci.cancel();
        }
    }
}
