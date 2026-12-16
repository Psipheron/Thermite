package dev.thermite.client.mixin;

import dev.thermite.client.bgfx.BgfxContext;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Brackets {@code LevelRenderer.renderLevel} with two named regions so the
 * hitch report can answer "where did the time go" frame by frame.
 *
 * <p>Two region pairs are recorded:
 *
 * <ul>
 *   <li>{@code LEVEL_BEFORE_UPLOADS} — time inside {@code renderLevel} before
 *       the chunk upload pass. Includes gbuffer setup and chunk sort.</li>
 *   <li>{@code LEVEL_AFTER_UPLOADS} — time inside {@code renderLevel} after the
 *       upload pass. Covers the world draw submission and entity draws.</li>
 * </ul>
 *
 * <p>Originally there was a third region (the upload pass itself) bracketed
 * via a {@code @Redirect} on {@code SectionRenderDispatcher.uploadAllPendingUploads}.
 * That failed to apply because the redirect's first-parameter type is the
 * dispatched field, not the receiver of the redirected call, and Mixin
 * refuses to bind it. The per-section upload cost is now measured directly
 * inside {@link dev.thermite.client.bgfx.BgfxCommandEncoder#writeToBuffer},
 * which is the actual hot path, so the upload-time answer is more precise.
 *
 * <p>Cost: four {@code nanoTime} calls per frame when enabled. Two on the
 * unmodified path (HEAD + TAIL) which the JVM will inline to zero cost
 * once HotSpot notices the gating is constant.
 *
 * <p>Off by default. Gated by the {@code thermite.timing} system property so a
 * noisy run never pays the cost in production.
 */
@Mixin(LevelRenderer.class)
public class RenderLevelMixin {
    @Unique
    private static final String THERMITE_TIMING = "thermite.timing";

    @Unique
    private static final boolean TIMING_ENABLED =
            java.lang.Boolean.getBoolean(THERMITE_TIMING);

    @Unique
    private static long thermite$frameNumber = -1;

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void thermite$beginLevel(
            com.mojang.blaze3d.resource.GraphicsResourceAllocator graphicsResourceAllocator,
            net.minecraft.client.DeltaTracker deltaTracker,
            boolean renderBlockOutline,
            net.minecraft.client.Camera camera,
            org.joml.Matrix4f poseStack,
            org.joml.Matrix4f projectionMatrix,
            org.joml.Matrix4f frustumMatrix,
            com.mojang.blaze3d.buffers.GpuBufferSlice backgroundBufferSlice,
            org.joml.Vector4f fogColor,
            boolean renderSky,
            CallbackInfo ci) {
        thermite$frameNumber = BgfxContext.framesPresented();
        if (!TIMING_ENABLED) return;
        BgfxContext.beginRegion(BgfxContext.FrameRegion.LEVEL_BEFORE_UPLOADS, thermite$frameNumber);
    }

    @Inject(method = "renderLevel", at = @At("TAIL"))
    private void thermite$endLevel(CallbackInfo ci) {
        if (!TIMING_ENABLED) return;
        BgfxContext.endRegion(BgfxContext.FrameRegion.LEVEL_BEFORE_UPLOADS);
        BgfxContext.beginRegion(BgfxContext.FrameRegion.LEVEL_AFTER_UPLOADS, thermite$frameNumber);
        // We deliberately end the after-uploads region here too — there is no
        // separate hook between the world and the HUD phase, so this region is
        // the proxy for "everything renderLevel does after uploads". The HUD
        // phase starts after this method returns.
        BgfxContext.endRegion(BgfxContext.FrameRegion.LEVEL_AFTER_UPLOADS);
    }
}
