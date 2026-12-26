package dev.voxelc.debug.fabric.mixin;

import dev.voxelc.debug.fabric.DebugAutomationMixinBridge;
import net.minecraft.client.player.ClientInput;
import net.minecraft.client.player.KeyboardInput;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.phys.Vec2;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Suppresses player movement impulses while Detached Inspection FreeCam is active so
 * WASD/Space/Shift drives only the detached camera while the player entity stays anchored at the
 * freeze origin.
 */
@Mixin(KeyboardInput.class)
public abstract class KeyboardInputAutomationMixin extends ClientInput {

    @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
    private void voxelc$suppressPlayerInputDuringFreeCam(CallbackInfo ci) {
        if (DebugAutomationMixinBridge.isInspectionFreeCamActive()) {
            this.keyPresses = Input.EMPTY;
            this.moveVector = Vec2.ZERO;
            ci.cancel();
        }
    }
}
