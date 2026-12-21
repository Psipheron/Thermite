package dev.thermite.mixin;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;

import dev.thermite.FrameState;

import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.LevelRenderer;

import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Copies the camera and matrices out of the world-render call.
 *
 * <p>{@code LevelRenderer.renderLevel} is handed everything a section draw needs —
 * the camera, the view matrix, the projection and its culling twin — so reading
 * them here means the test uses the game's own values rather than rebuilding them
 * from yaw and pitch. Nothing is modified.
 */
@Mixin(LevelRenderer.class)
abstract class LevelRendererMixin {

    /**
     * The sections {@code cullTerrain} kept for this frame. Vanilla iterates it in
     * {@code prepareChunkRenders} to build the per-frame uniform array, which is
     * exactly the list of sections this frame will draw — so that is where it is
     * read, rather than at the head of {@code renderLevel}, where the cull has not
     * run yet and the field still holds the previous frame's list.
     */
    @Shadow
    private it.unimi.dsi.fastutil.objects.ObjectArrayList<
            net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection>
            visibleSections;

    @Inject(method = "prepareChunkRenders", at = @At("HEAD"))
    private void thermite$captureVisible(org.joml.Matrix4fc matrix, double cameraX,
                                         double cameraY, double cameraZ,
                                         org.spongepowered.asm.mixin.injection.callback
                                                 .CallbackInfoReturnable<
                                                 net.minecraft.client.renderer.chunk
                                                         .ChunkSectionsToRender> cir) {
        java.util.List<FrameState.Origin> origins = new java.util.ArrayList<>(
                visibleSections.size());
        for (var section : visibleSections) {
            var origin = section.getRenderOrigin();
            origins.add(new FrameState.Origin(origin.getX(), origin.getY(), origin.getZ()));
        }
        FrameState.captureVisible(origins);
    }

    /**
     * One world frame for the SDL window, at the tail of the world render.
     *
     * <p>Once per frame, whatever the HUD is doing: an open screen, F1 and the camera mode all
     * change whether the HUD draws, and the window must none of them.
     */
    @Inject(method = "renderLevel", at = @At("RETURN"))
    private void thermite$presentWindow(GraphicsResourceAllocator allocator,
                                        DeltaTracker tracker, boolean renderBlockOutline,
                                        Camera camera, Matrix4f first, Matrix4f second,
                                        Matrix4f third, GpuBufferSlice fogBuffer,
                                        Vector4f fogColour, boolean shouldRenderSky,
                                        CallbackInfo ci) {
        dev.thermite.WholeViewWindow.onWorldFrame();
    }

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void thermite$captureFrame(GraphicsResourceAllocator allocator,
                                       DeltaTracker tracker, boolean renderBlockOutline,
                                       Camera camera, Matrix4f first, Matrix4f second,
                                       Matrix4f third, GpuBufferSlice fogBuffer,
                                       Vector4f fogColour, boolean shouldRenderSky,
                                       CallbackInfo ci) {
        var minecraft = net.minecraft.client.Minecraft.getInstance();
        // The fog colour is the frame's own: FogRenderer derives it from the sky
        // colour, and the renderer that has no sky pass of its own clears to it.
        float[] sky = fogColour == null ? null
                : new float[] {fogColour.x, fogColour.y, fogColour.z, fogColour.w};
        FrameState.capture(camera, first, second, third,
                minecraft.getWindow().getWidth(), minecraft.getWindow().getHeight(), sky);
    }
}
