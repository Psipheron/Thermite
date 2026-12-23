package dev.thermite.mixin;

import dev.thermite.SdlInputBridge;

import net.minecraft.client.MouseHandler;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Puts the SDL window's pointer motion into the movement the game already knows how to use.
 *
 * <p>{@code MouseHandler} keeps two accumulators, and everything downstream - turning the camera
 * in the world, and telling a screen that the mouse moved so a button highlights - is decided from
 * them. They are filled by the GLFW cursor callback, and only while GLFW's own window is the active
 * one, so with the pointer in another window they stay at zero: positions arrive, the cursor sits
 * where it is put, and nothing ever hovers.
 *
 * <p>Adding the delta here rather than at the callback keeps one code path: vanilla still decides
 * what a movement means, including the "no screen open means turn the camera" branch. There is no
 * double counting because GLFW fills these for a window that is not focused with nothing.
 */
@Mixin(MouseHandler.class)
abstract class MouseHandlerMixin {

    @Shadow
    private double accumulatedDX;

    @Shadow
    private double accumulatedDY;

    @Inject(method = "handleAccumulatedMovement", at = @At("HEAD"))
    private void thermite$addSdlMovement(CallbackInfo info) {
        if (!SdlInputBridge.active()) {
            return;
        }
        accumulatedDX += SdlInputBridge.takeDeltaX();
        accumulatedDY += SdlInputBridge.takeDeltaY();
    }
}
