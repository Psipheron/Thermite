package dev.thermite.mixin;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.BufferBuilder;

import dev.thermite.GuiCensus;

import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.gui.render.TextureSetup;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Counts every mesh the GUI records, where all of its draw state is still in hand.
 *
 * <p>{@code GuiRenderer.recordMesh} is called once per mesh with the finished
 * builder, the pipeline, the texture setup and the scissor rectangle, and immediately
 * builds the mesh from the builder. Injecting at its head is therefore the last point
 * that sees the geometry before it becomes opaque GPU data — and the count there is
 * one per draw, since the draws are these meshes. Nothing is modified: the head
 * injection returns and the method then does exactly what it did.
 */
@Mixin(GuiRenderer.class)
abstract class GuiRendererMixin {

    @Inject(method = "recordMesh", at = @At("HEAD"))
    private void thermite$recordMesh(BufferBuilder builder, RenderPipeline pipeline,
                                     TextureSetup textures, ScreenRectangle scissor,
                                     CallbackInfo ci) {
        GuiCensus.record(builder, pipeline, textures, scissor);
    }

    /**
     * One GUI frame: {@code render} is the entry point the game calls per frame, and
     * it is what the mesh counts are per.
     */
    @Inject(method = "render", at = @At("HEAD"))
    private void thermite$render(GpuBufferSlice fogUniforms, CallbackInfo ci) {
        GuiCensus.frame();
    }
}
