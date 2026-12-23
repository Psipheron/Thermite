package dev.thermite.mixin;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.Window;

import dev.thermite.SdlInputBridge;

import net.minecraft.client.Minecraft;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Answers the game's key polls from the window SDL owns, while it is in charge of input.
 *
 * <p>This is the single point every polled key passes through - {@code KeyboardInput} for
 * movement and {@code KeyMapping.isDown} for every bind - so redirecting it here replaces
 * GLFW's key state wholesale rather than patching each caller.
 *
 * <p>Cancelling is conditional on the window being the game's and the bridge being installed:
 * a poll about any other window, or a run where the SDL window is not up, still gets GLFW's
 * answer, because GLFW is still the thing that knows about that window.
 */
@Mixin(InputConstants.class)
abstract class InputConstantsMixin {

    @Inject(method = "isKeyDown(Lcom/mojang/blaze3d/platform/Window;I)Z", at = @At("HEAD"),
            cancellable = true)
    private static void thermite$answerFromSdlWindow(Window window, int key,
                                                     CallbackInfoReturnable<Boolean> result) {
        if (!SdlInputBridge.active()) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || window == null || minecraft.getWindow() != window) {
            return;
        }
        result.setReturnValue(SdlInputBridge.held(key));
    }
}
