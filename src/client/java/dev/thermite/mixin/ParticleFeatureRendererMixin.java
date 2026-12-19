package dev.thermite.mixin;

import dev.thermite.EntityCapture;
import dev.thermite.ParticleCapture;
import dev.thermite.ParticleQuads;

import net.minecraft.client.renderer.SubmitNodeCollection;
import net.minecraft.client.renderer.state.QuadParticleRenderState;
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
    private void thermite$captureParticles(SubmitNodeCollection collection, CallbackInfo ci) {
        EntityCapture.describeParticleGroups(collection);
        for (Object group : collection.getParticleGroupRenderers()) {
            if (!(group instanceof QuadParticleRenderState state)) {
                continue;
            }
            try {
                ((ParticleQuads) (Object) state).thermite$harvest(
                        new ParticleCapture.Sink() {
                            @Override
                            public ParticleCapture.QuadSink begin(
                                    net.minecraft.client.particle.SingleQuadParticle.Layer layer,
                                    int particles) {
                                return new ParticleCapture.QuadSink(particles);
                            }

                            @Override
                            public void end(
                                    net.minecraft.client.particle.SingleQuadParticle.Layer layer,
                                    ParticleCapture.QuadSink sink, int particles) {
                                try {
                                    EntityCapture.acceptParticles(sink.copy(particles),
                                            particles * 4, layer.textureAtlasLocation(),
                                            "particle " + layer.textureAtlasLocation().getPath());
                                } finally {
                                    sink.release();
                                }
                            }
                        });
            } catch (Throwable t) {
                EntityCapture.particleFailed(String.valueOf(t));
            }
        }
    }
}
