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
            dev.thermite.CloudCapture.begin();
            String key = "quads " + (quadCount / 500);
            if (REPORTED.add(key)) {
                org.slf4j.LoggerFactory.getLogger("thermite").info(
                        "Thermite: cloud renderer asked for ~{} quads", quadCount);
            }
        } catch (Throwable ignored) {
            // The capture must never break the frame it is observing.
        }
    }

    @Inject(method = "render", at = @At("RETURN"))
    private void thermite$endClouds(CallbackInfo ci) {
        dev.thermite.CloudCapture.end();
    }

    /**
     * The cells, as the mesh builder leaves them.
     *
     * <p>{@code buildMesh} fills a {@link java.nio.ByteBuffer} with three bytes per quad and the
     * renderer then copies that straight into a GPU buffer, so this is the only moment the data
     * exists somewhere readable. The quad count comes from the buffer's own position rather than
     * from the {@code quadCount} field: {@code render} assigns that field only after
     * {@code buildMesh} returns, so reading it here would lag one rebuild behind.
     */
    @Inject(method = "buildMesh", at = @At("RETURN"))
    private void thermite$captureCells(
            @org.spongepowered.asm.mixin.injection.Coerce Object position,
                                       java.nio.ByteBuffer buffer, int originX, int originZ,
                                       boolean maybe, int something, CallbackInfo ci) {
        int quads = buffer == null ? 0 : buffer.position() / dev.thermite.CloudCapture.BYTES_PER_QUAD;
        dev.thermite.CloudCapture.cells(buffer, quads);
    }
}
