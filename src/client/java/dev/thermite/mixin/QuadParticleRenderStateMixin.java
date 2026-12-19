package dev.thermite.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;

import dev.thermite.ParticleCapture;
import dev.thermite.ParticleQuads;
import dev.thermite.ParticleStorage;

import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.QuadParticleRenderState;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Map;

/**
 * Hands the particle state's own quads to the capture.
 *
 * <p>The state holds, per layer, a {@code Storage} with a {@code float[]} and an
 * {@code int[]} per particle, and the quad maths lives in its {@code renderRotatedQuad}. Both
 * are private or protected, so this exposes one method that walks the map and calls them with
 * a consumer the capture supplies - the vertices then come from the game's code, not from a
 * copy of it kept in sync by hand.
 */
@Mixin(QuadParticleRenderState.class)
public abstract class QuadParticleRenderStateMixin implements ParticleQuads {

    @Shadow
    @Final
    private Map<SingleQuadParticle.Layer, ?> particles;

    @Shadow
    protected abstract void renderRotatedQuad(VertexConsumer consumer, float f0, float f1,
                                              float f2, float f3, float f4, float f5, float f6,
                                              float f7, float f8, float f9, float f10, float f11,
                                              int light, int colour);

    private static final java.util.Set<String> REPORTED = new java.util.HashSet<>();

    @Override
    public void thermite$harvest(ParticleCapture.Sink sink) throws Throwable {
        if (REPORTED.add("harvest " + particles.size())) {
            StringBuilder text = new StringBuilder();
            for (Map.Entry<SingleQuadParticle.Layer, ?> e : particles.entrySet()) {
                text.append(((ParticleStorage) e.getValue()).count()).append(' ');
            }
            org.slf4j.LoggerFactory.getLogger("thermite")
                    .info("Thermite: particle harvest — {} layer(s), counts {}", particles.size(),
                            text);
        }
        for (Map.Entry<SingleQuadParticle.Layer, ?> entry : particles.entrySet()) {
            ParticleStorage storage = (ParticleStorage) entry.getValue();
            int count = storage.count();
            if (count <= 0) {
                continue;
            }
            ParticleCapture.QuadSink target = sink.begin(entry.getKey(), count);
            if (target == null) {
                continue;
            }
            storage.forEachParticle((f0, f1, f2, f3, f4, f5, f6, f7, f8, f9, f10, f11, light,
                            colour) -> renderRotatedQuad(target, f0, f1, f2, f3, f4, f5, f6, f7,
                            f8, f9, f10, f11, light, colour));
            sink.end(entry.getKey(), target, count);
        }
    }
}
