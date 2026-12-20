package dev.thermite.mixin;

import dev.thermite.SkyCapture;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.state.SkyRenderState;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Copies the sky state the game extracts each frame.
 *
 * <p>{@code SkyRenderer} draws its dome, stars, sun and moon from buffers of its own, so none of
 * it reaches {@code RenderType.draw} and none of it is in the capture. The extract step is where
 * the numbers that build those buffers are in scope, which makes it the hook the sky layer needs.
 */
@Mixin(SkyRenderer.class)
abstract class SkyRendererMixin {

    @Inject(method = "extractRenderState", at = @At("RETURN"))
    private void thermite$captureSky(ClientLevel level, float partialTick, Camera camera,
                                     SkyRenderState state, CallbackInfo ci) {
        SkyCapture.observe(state);
    }
}
