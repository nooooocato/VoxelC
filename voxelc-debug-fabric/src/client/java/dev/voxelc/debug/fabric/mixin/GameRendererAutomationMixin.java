package dev.voxelc.debug.fabric.mixin;

import dev.voxelc.debug.fabric.DebugAutomationMixinBridge;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Dev-only Mixin suppressing first-person hand rendering while Detached Inspection FreeCam is
 * active so FreeCam captures and bookmark playback stay free of hand clutter ({@code 0 B} in
 * release {@code voxelc.jar}).
 *
 * <p>Uses {@code priority = 900} so cancellation executes strictly before {@code
 * GameRendererMixin}'s Stream 2 {@code FIRST_PERSON_HAND} capture hooks (default priority {@code
 * 1000}).
 */
@Mixin(value = GameRenderer.class, priority = 900)
public abstract class GameRendererAutomationMixin {

    @Inject(method = "renderItemInHand", at = @At("HEAD"), cancellable = true)
    private void voxelc$suppressFirstPersonHandDuringFreeCam(CallbackInfo ci) {
        if (DebugAutomationMixinBridge.shouldSuppressFirstPersonHand()) {
            ci.cancel();
        }
    }
}
