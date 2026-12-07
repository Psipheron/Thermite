package dev.thermite.client.mixin;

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

    /**
     * End-of-frame presentation.
     *
     * <p>Deliberately does not clear. bgfx applies a view's clear when the view is
     * executed at {@code bgfx_frame}, not when {@code bgfx_set_view_clear} is
     * called, so a clear issued here replaces the one the render pass set earlier
     * in the same frame and wipes every draw that was just submitted.
     *
     * <p>Even guarding it with "did anything draw this frame" does not work: the
     * swapchain has two buffers, so a frame that skips the clear shows the pass's
     * output while the next one shows the fallback colour — the window strobes
     * between the two. Vanilla's own render pass sets the clear colour for the
     * main target before it records any draw, which is the correct place and the
     * only one needed.
     */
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
        BgfxContext.frame();
    }
}
