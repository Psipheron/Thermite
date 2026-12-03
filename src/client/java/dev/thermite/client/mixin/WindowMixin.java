package dev.thermite.client.mixin;

import com.mojang.blaze3d.platform.Window;
import org.lwjgl.glfw.GLFW;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Removes the OpenGL client API from Minecraft's window.
 *
 * <p>{@code Window}'s constructor calls
 * {@code glfwWindowHint(GLFW_CLIENT_API, GLFW_OPENGL_API)} and then context
 * version / profile hints. With {@code GLFW_NO_API} those become inert and GLFW
 * creates a window with no GL context and no default framebuffer — which is what
 * bgfx needs to own the swapchain.
 *
 * <p>{@code @ModifyArg} rather than {@code @Inject} at HEAD because the
 * constructor issues several hints in fixed order and we only need to change the
 * value of the client-API one.
 */
@Mixin(Window.class)
public class WindowMixin {

    /**
     * Rewrite {@code glfwWindowHint(GLFW_CLIENT_API, GLFW_OPENGL_API)} to
     * {@code GLFW_NO_API}.
     *
     * <p>Ordinal 0 is the client-API hint. Guarding on the value rather than
     * trusting the ordinal alone makes a vanilla reorder fail loudly instead of
     * silently disabling the wrong hint.
     */
    @ModifyArg(
            method = "<init>",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/glfw/GLFW;glfwWindowHint(II)V",
                    ordinal = 0
            ),
            index = 1
    )
    private int thermite$forceNoApi(int value) {
        return value == GLFW.GLFW_OPENGL_API ? GLFW.GLFW_NO_API : value;
    }

    @Inject(method = "<init>", at = @At("TAIL"))
    private void thermite$noteWindow(CallbackInfo ci) {
        dev.thermite.client.bgfx.BgfxContext.onWindowCreated(
                ((Window) (Object) this).handle(),
                ((Window) (Object) this).getWidth(),
                ((Window) (Object) this).getHeight());
    }
}
