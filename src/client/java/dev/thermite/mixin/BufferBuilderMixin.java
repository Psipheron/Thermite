package dev.thermite.mixin;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;

import dev.thermite.GuiCapture;
import dev.thermite.VertexCounter;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Publishes {@code BufferBuilder}'s vertex count without consuming the builder.
 *
 * <p>See {@link VertexCounter} for why the count is needed before the mesh is built.
 * Nothing is modified: the field is only read.
 *
 * <p>Also copies a finished GUI mesh, at the return of {@code build}: that method hands
 * the geometry over as a {@link MeshData}, and {@link GuiCapture} keeps a copy for the
 * command buffer this renderer records. The return value is untouched, so the game's
 * own upload takes the same path as before.
 */
@Mixin(BufferBuilder.class)
abstract class BufferBuilderMixin implements VertexCounter {

    @Shadow
    private int vertices;

    @Override
    public int vertexCount() {
        return vertices;
    }

    @Inject(method = "build", at = @At("RETURN"))
    private void thermite$copyGuiMesh(CallbackInfoReturnable<MeshData> cir) {
        // Called even when the build produced nothing, so a recorder armed for a mesh
        // that never materialised cannot stay armed into the next build.
        GuiCapture.built(cir.getReturnValue());
    }
}
