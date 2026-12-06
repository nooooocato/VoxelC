package dev.voxelc.debug.fabric.mixin;

import dev.voxelc.debug.fabric.DebugAutomationMixinBridge;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Thin Mixin suppressing pause-on-lost-focus strictly in memory (without mutating user
 * {@code options.txt}) when {@code -Dvoxelc.automation=true} is active.
 */
@Mixin(Minecraft.class)
public abstract class MinecraftAutomationMixin {

    @Inject(method = "pauseIfInactive", at = @At("HEAD"), cancellable = true)
    private void voxelc$suppressAutomationPauseOnLostFocus(CallbackInfo ci) {
        if (DebugAutomationMixinBridge.shouldSuppressFocusLossPause()) {
            ci.cancel();
        }
    }
}
