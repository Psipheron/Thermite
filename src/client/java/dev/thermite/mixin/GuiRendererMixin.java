package dev.thermite.mixin;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.BufferBuilder;

import dev.thermite.GuiCapture;
import dev.thermite.GuiCensus;

import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.gui.render.TextureSetup;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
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
 *
 * <p>The same point arms {@link GuiCapture}, which copies the mesh's geometry at
 * {@code BufferBuilder.build} so the SDL window can draw the HUD itself.
 */
@Mixin(GuiRenderer.class)
abstract class GuiRendererMixin {

    @Inject(method = "recordMesh", at = @At("HEAD"))
    private void thermite$recordMesh(BufferBuilder builder, RenderPipeline pipeline,
                                     TextureSetup textures, ScreenRectangle scissor,
                                     CallbackInfo ci) {
        GuiCensus.record(builder, pipeline, textures, scissor);
        GuiCapture.arm(pipeline, textures);
    }

    /**
     * Makes the item atlas readable.
     *
     * <p>The hotbar's item icons are drawn from a texture {@code GuiRenderer} renders
     * items into: created as a colour target and a sample source, with no
     * {@code COPY_SRC}, so the game refuses to copy it out
     * ({@code IllegalArgumentException: Texture needs USAGE_COPY_SRC to be a source for a
     * copy}). The flag costs nothing and is what lets {@link dev.thermite.GuiLayer} read
     * the atlas the game itself rendered — the alternative is to render the items a
     * second time in a second renderer, which is not the same pixels.
     *
     * <p>Only the colour atlas: the depth texture created beside it is
     * {@code DEPTH32} and has nothing to dump.
     */
    @ModifyArg(method = "createAtlasTextures", at = @At(value = "INVOKE",
            target = "Lcom/mojang/blaze3d/systems/GpuDevice;createTexture("
                    + "Ljava/lang/String;ILcom/mojang/blaze3d/textures/TextureFormat;IIII)"
                    + "Lcom/mojang/blaze3d/textures/GpuTexture;",
            ordinal = 0), index = 1)
    private int thermite$itemAtlasCopySource(int usage) {
        return usage | com.mojang.blaze3d.textures.GpuTexture.USAGE_COPY_SRC;
    }

    /**
     * One GUI frame: {@code render} is the entry point the game calls per frame, and
     * it is what the mesh counts are per.
     */
    @Inject(method = "render", at = @At("HEAD"))
    private void thermite$render(GpuBufferSlice fogUniforms, CallbackInfo ci) {
        GuiCensus.frame();
    }

    /**
     * The end of a GUI frame: everything recorded since the previous one is this
     * frame's HUD, and {@link GuiCapture} keeps it as the frame to draw. A boundary
     * here rather than on our own frame rate is what stops one presented frame from
     * drawing a queue of HUDs on top of each other.
     */
    @Inject(method = "render", at = @At("RETURN"))
    private void thermite$frameBoundary(GpuBufferSlice fogUniforms, CallbackInfo ci) {
        GuiCapture.frameBoundary();
    }
}
