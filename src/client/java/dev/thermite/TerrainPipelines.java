package dev.thermite;

import dev.thermite.sdl.SdlGpuDevice;
import dev.thermite.sdl.SdlGpuGraphicsPipeline;
import dev.thermite.sdl.SdlGpuShader;

import java.lang.foreign.MemorySegment;

import static dev.thermite.sdl.SdlNative.SDL_GPU_CULLMODE_BACK;
import static dev.thermite.sdl.SdlNative.SDL_GPU_PRIMITIVETYPE_TRIANGLELIST;

/**
 * The pipelines that draw {@link WholeViewScene}'s layers, for one colour format.
 *
 * <p>One pipeline per layer, because the layers differ in fixed-function state
 * rather than in geometry:
 *
 * <ul>
 *   <li>{@code SOLID} — opaque terrain, depth tested and written, no blending.</li>
 *   <li>{@code CUTOUT} — the same, with the fragment shader variant that has
 *       vanilla's {@code ALPHA_CUTOUT} define, so a leaf's transparent texels are
 *       discarded instead of drawn black.</li>
 *   <li>{@code TRANSLUCENT} — water, glass and ice: alpha blended, and depth is
 *       tested but not written, which is what lets water behind water show through
 *       instead of being rejected by it. Vanilla draws this layer last, back to
 *       front, and so does the scene.</li>
 * </ul>
 *
 * <p>Pipelines are bound to the colour format they were created for, so a renderer
 * that draws both into a swapchain and into an offscreen target (for its own pixel
 * check) needs one of these per format. The shaders are shared; only the pipelines
 * are owned here.
 */
final class TerrainPipelines implements AutoCloseable {

    private final SdlGpuGraphicsPipeline opaque;
    private final SdlGpuGraphicsPipeline cutout;
    private final SdlGpuGraphicsPipeline translucent;

    private TerrainPipelines(SdlGpuGraphicsPipeline opaque, SdlGpuGraphicsPipeline cutout,
                             SdlGpuGraphicsPipeline translucent) {
        this.opaque = opaque;
        this.cutout = cutout;
        this.translucent = translucent;
    }

    static TerrainPipelines create(SdlGpuDevice device, int colourFormat, int depthFormat,
                                   SdlGpuGraphicsPipeline.VertexInputDescription vertexInput,
                                   SdlGpuShader vs, SdlGpuShader fsOpaque, SdlGpuShader fsCutout)
            throws Throwable {
        SdlGpuGraphicsPipeline opaque = device.createGraphicsPipeline(
                SDL_GPU_PRIMITIVETYPE_TRIANGLELIST, colourFormat, depthFormat, vertexInput, vs,
                fsOpaque, SDL_GPU_CULLMODE_BACK);
        SdlGpuGraphicsPipeline cutout = null;
        SdlGpuGraphicsPipeline translucent = null;
        try {
            cutout = device.createGraphicsPipeline(SDL_GPU_PRIMITIVETYPE_TRIANGLELIST, colourFormat,
                    depthFormat, vertexInput, vs, fsCutout, SDL_GPU_CULLMODE_BACK);
            translucent = device.createGraphicsPipeline(SDL_GPU_PRIMITIVETYPE_TRIANGLELIST,
                    colourFormat, depthFormat, vertexInput, vs, fsOpaque, SDL_GPU_CULLMODE_BACK,
                    /* blend= */ true, /* depthWrite= */ false);
        } catch (Throwable t) {
            if (cutout != null) {
                cutout.close();
            }
            opaque.close();
            throw t;
        }
        return new TerrainPipelines(opaque, cutout, translucent);
    }

    /** The pipeline for one of {@link WholeViewScene#LAYERS}, by index. */
    MemorySegment handle(int layer) {
        return switch (layer) {
            case 0 -> opaque.handle();
            case 1 -> cutout.handle();
            case 2 -> translucent.handle();
            default -> throw new IllegalArgumentException("no pipeline for layer " + layer
                    + " (" + WholeViewScene.layerName(layer) + ")");
        };
    }

    @Override
    public void close() {
        translucent.close();
        cutout.close();
        opaque.close();
    }
}
