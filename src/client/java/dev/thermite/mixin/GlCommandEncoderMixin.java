package dev.thermite.mixin;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.opengl.GlCommandEncoder;
import com.mojang.blaze3d.opengl.GlRenderPass;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexFormat;

import dev.thermite.GlSuppression;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collection;

/**
 * Drops the game's draw calls and its present when {@link GlSuppression} is on.
 *
 * <p>These two are the whole of the game's rasterisation: {@code executeDraw} is one indexed or
 * non-indexed draw after the pipeline's state has been applied, {@code executeDrawMultiple} is the
 * multi-draw form, and {@code presentTexture} is the swap that puts the result on the game's
 * window. Everything this renderer draws comes from captures taken on the Java side of these calls,
 * so dropping them costs the picture nothing - and stops the GPU doing work whose result nobody
 * sees.
 *
 * <p>Cancelling at the head is deliberate: the method's own body is what applies pipeline state,
 * binds buffers and calls into GL, so returning before it leaves no GL call behind for a draw.
 */
@Mixin(GlCommandEncoder.class)
abstract class GlCommandEncoderMixin {

    @Inject(method = "executeDraw(Lcom/mojang/blaze3d/opengl/GlRenderPass;IIILcom/mojang/blaze3d/"
            + "vertex/VertexFormat$IndexType;I)V", at = @At("HEAD"), cancellable = true)
    private void thermite$dropDraw(GlRenderPass pass, int baseVertex, int firstIndex, int count,
                                   VertexFormat.IndexType indexType, int instanceCount,
                                   CallbackInfo info) {
        if (GlSuppression.dropDraw()) {
            info.cancel();
        }
    }

    @Inject(method = "executeDrawMultiple(Lcom/mojang/blaze3d/opengl/GlRenderPass;Ljava/util/"
            + "Collection;Lcom/mojang/blaze3d/buffers/GpuBuffer;Lcom/mojang/blaze3d/vertex/"
            + "VertexFormat$IndexType;Ljava/util/Collection;Ljava/lang/Object;)V",
            at = @At("HEAD"), cancellable = true)
    private void thermite$dropDrawMultiple(GlRenderPass pass,
                                           Collection<RenderPass.Draw<Object>> draws,
                                           GpuBuffer indexBuffer,
                                           VertexFormat.IndexType indexType,
                                           Collection<String> samplers, Object unused,
                                           CallbackInfo info) {
        if (GlSuppression.dropDraw()) {
            info.cancel();
        }
    }

    @Inject(method = "presentTexture(Lcom/mojang/blaze3d/textures/GpuTextureView;)V",
            at = @At("HEAD"), cancellable = true)
    private void thermite$dropPresent(GpuTextureView texture, CallbackInfo info) {
        if (GlSuppression.dropPresent()) {
            info.cancel();
        }
    }
}
