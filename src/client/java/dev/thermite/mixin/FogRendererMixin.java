package dev.thermite.mixin;

import dev.thermite.FogCapture;

import net.minecraft.client.renderer.fog.FogRenderer;

import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.ByteBuffer;

/**
 * Copies the fog out of the one method that fills vanilla's {@code Fog} block.
 *
 * <p>{@code FogRenderer.updateBuffer} takes the block's seven values as arguments
 * and does nothing but write them, so its head is the block's contents: the
 * distances are whatever {@code setupFog} decided for this frame's camera, and the
 * colour is the one {@code renderLevel} is about to receive as its own fog colour.
 * Nothing is modified.
 */
@Mixin(FogRenderer.class)
abstract class FogRendererMixin {

    @Inject(method = "updateBuffer", at = @At("HEAD"))
    private void thermite$captureFog(ByteBuffer buffer, int position, Vector4f fogColor,
                                     float environmentalStart, float environmentalEnd,
                                     float renderDistanceStart, float renderDistanceEnd,
                                     float skyEnd, float cloudEnd, CallbackInfo ci) {
        FogCapture.capture(fogColor, environmentalStart, environmentalEnd, renderDistanceStart,
                renderDistanceEnd, skyEnd, cloudEnd);
    }
}
