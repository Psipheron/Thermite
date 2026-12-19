package dev.thermite.mixin;

import com.mojang.blaze3d.vertex.BufferBuilder;

import dev.thermite.VertexCounter;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Publishes {@code BufferBuilder}'s vertex count without consuming the builder.
 *
 * <p>See {@link VertexCounter} for why the count is needed before the mesh is built.
 * Nothing is modified: the field is only read.
 */
@Mixin(BufferBuilder.class)
abstract class BufferBuilderMixin implements VertexCounter {

    @Shadow
    private int vertices;

    @Override
    public int vertexCount() {
        return vertices;
    }
}
