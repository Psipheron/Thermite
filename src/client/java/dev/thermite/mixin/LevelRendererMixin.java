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

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void thermite$captureFrame(GraphicsResourceAllocator allocator,
                                       DeltaTracker tracker, boolean renderBlockOutline,
                                       Camera camera, Matrix4f first, Matrix4f second,
                                       Matrix4f third, GpuBufferSlice fogBuffer,
                                       Vector4f fogColour, boolean shouldRenderSky,
                                       CallbackInfo ci) {
        var minecraft = net.minecraft.client.Minecraft.getInstance();
        FrameState.capture(camera, first, second, third,
                minecraft.getWindow().getWidth(), minecraft.getWindow().getHeight());
    }
}
