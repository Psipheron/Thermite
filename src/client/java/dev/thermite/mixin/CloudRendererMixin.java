package dev.thermite.mixin;

import net.minecraft.client.renderer.CloudRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;

/**
 * Reports what the cloud renderer is asked to draw, so the SDL window's silence about clouds
 * has a measurement behind it.
 *
 * <p>Clouds do not reach {@code RenderType.draw}: {@code CloudRenderer.render} builds its own
 * mesh from the level's cloud cells and draws it from its own buffers, with the cell data
 * handed to the vertex shader as an {@code isamplerBuffer} - a buffer texture, which SDL_GPU
 * does not have and which would have to be uploaded as a wide 2D texture and fetched by
 * index. Before any of that is written, this says whether the method runs at all and how many
 * quads it is asked for.
 */
@Mixin(CloudRenderer.class)
public class CloudRendererMixin {

    @Shadow
    private int quadCount;

    private static final Set<String> REPORTED = new java.util.HashSet<>();

    @Inject(method = "render", at = @At("HEAD"))
    private void thermite$reportClouds(CallbackInfo ci) {
        try {
            String key = "quads " + (quadCount / 500);
            if (REPORTED.add(key)) {
                org.slf4j.LoggerFactory.getLogger("thermite").info(
                        "Thermite: cloud renderer asked for ~{} quads", quadCount);
            }
        } catch (Throwable ignored) {
            // The capture must never break the frame it is observing.
        }
    }
}
