package dev.thermite.mixin;

import dev.thermite.EntityCapture;

import net.minecraft.client.renderer.SubmitNodeCollection;
import net.minecraft.client.renderer.feature.ParticleFeatureRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Field;
import java.util.List;

/**
 * Finds out where particles are drawn, since they are not where everything else is.
 *
 * <p>Every other kind of geometry reaches the GPU through {@code RenderType.draw}, and the
 * capture hooks that. Thirty-two spawned particles produced no batch there at all, so they
 * take this path instead: {@code ParticleEngine.extract} builds a
 * {@code ParticlesRenderState}, which submits {@code ParticleGroupRenderState}s to a
 * {@code SubmitNodeCollection}, which this renderer draws. Nothing here is modified: the
 * group states are counted and their classes printed once, so the next step is written in
 * the log rather than guessed at.
 */
@Mixin(ParticleFeatureRenderer.class)
abstract class ParticleFeatureRendererMixin {

    @Inject(method = "render", at = @At("HEAD"))
    private void thermite$describeParticles(SubmitNodeCollection collection, CallbackInfo ci) {
        EntityCapture.describeParticleGroups(collection);
    }
}
