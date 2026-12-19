package dev.thermite;

import net.minecraft.client.renderer.state.QuadParticleRenderState;

/**
 * The two methods the capture needs from a particle layer's storage.
 *
 * <p>{@code QuadParticleRenderState$Storage} is package-private, so it cannot be named as a
 * type here. A mixin makes it implement this interface, and the methods are the class's own
 * — nothing is shadowed or reimplemented.
 */
public interface ParticleStorage {

    int count();

    void forEachParticle(QuadParticleRenderState.ParticleConsumer consumer);
}
