package dev.thermite.client.mixin;

import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.thermite.client.bgfx.BgfxContext;
import org.lwjgl.glfw.GLFW;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Presents through bgfx instead of GLFW.
 *
 * <p>{@code RenderSystem.flipFrame} calls {@code glfwSwapBuffers(window)}, which
 * fails with error 65546 on a {@code GLFW_NO_API} window and spams the log once
 * per frame. bgfx owns the swapchain, so the presentation is
 * {@code bgfx_frame} instead.
 *
 * <p>Note this is the whole frame boundary: exactly one {@code bgfx_frame} call
 * per game frame, which is what bgfx's implicit-resource-lifetime model requires.
 * Anything that adds a second call (a second presentation path, a resize handler)
 * will corrupt the swapchain.
 */
@Mixin(RenderSystem.class)
public class FlipFrameMixin {

    @Redirect(
            method = "flipFrame",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/glfw/GLFW;glfwSwapBuffers(J)V")
    )
    private static void thermite$presentViaBgfx(long glfwWindow) {
        if (!BgfxContext.isInitialised()) {
            // Pre-init frames (loading screen before the renderer is up) still
            // need to avoid the GL call, but there is nothing to present yet.
            return;
        }
        BgfxContext.clearTo(0x00202020);
        BgfxContext.frame();
    }
}
