package dev.thermite.mixin;

import dev.thermite.ParticleStorage;

import org.spongepowered.asm.mixin.Mixin;

/** See {@link ParticleStorage}: the type is package-private, the methods are not. */
@Mixin(targets = "net.minecraft.client.renderer.state.QuadParticleRenderState$Storage")
public abstract class QuadParticleStorageMixin implements ParticleStorage {
}
