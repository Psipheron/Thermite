package dev.thermite;

import com.mojang.blaze3d.platform.NativeImage;

import dev.thermite.glsl.GlslPrep;
import dev.thermite.glsl.MinecraftShaderCorpus;
import dev.thermite.sdl.SdlGpuBuffer;
import dev.thermite.sdl.SdlGpuDevice;
import dev.thermite.sdl.SdlGpuGraphicsPipeline;
import dev.thermite.sdl.SdlGpuQuadIndex;
import dev.thermite.sdl.SdlGpuRenderPass;
import dev.thermite.sdl.SdlGpuSampler;
import dev.thermite.sdl.SdlGpuShader;
import dev.thermite.sdl.SdlGpuShaderCompiler;
import dev.thermite.sdl.SdlGpuTexture;
import dev.thermite.sdl.SdlGpuUpload;
import dev.thermite.sdl.SdlGpuVertexFormat;

import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;

import org.slf4j.Logger;

import java.io.InputStream;
import java.util.Optional;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Draws rain and snow, using the batch the game itself submitted this frame.
 *
 * <p>Vanilla's weather renderer emits its quads through {@code RenderType.draw}
 * like everything else; {@link WeatherCapture} copies that batch and the model-view
 * matrix it was drawn with, and this class draws it with {@code core/particle} —
 * the shader the game uses for it — inside the SDL_GPU pass.
 *
 * <p>The program is the first one here that is not the terrain program, and it
 * differs in two ways worth naming:
 *
 * <ul>
 *   <li>It samples the lightmap from the <b>vertex</b> stage ({@code Sampler2},
 *       indexed by the {@code UV2} attribute), so the lightmap is bound as a vertex
 *       sampler and the weather texture as the fragment one.</li>
 *   <li>It has no {@code Globals} or {@code ChunkSection} block: the vertex shader
 *       uses {@code ProjMat} and {@code ModelViewMat} only, which is how a batch
 *       whose vertices are already camera-relative gets placed. There is exactly one
 *       weather batch per frame, so its matrix is one uniform push, not a
 *       per-draw-uniform problem — that arrives with entities.</li>
 * </ul>
 *
 * <p>The vertex layout is the block format without {@code Normal}:
 * {@code Position@0 float3, UV0@12 float2, Color@20 ubyte4, UV2@24 short2}, pitch
 * 28. The texture comes from the resource pack by the name the render type used
 * ({@code textures/environment/rain.png} or {@code snow.png}), so a resource pack's
 * rain looks like its rain.
 */
final class WeatherLayer implements AutoCloseable {

    /** Block format without Normal: Position, UV0, Color, UV2. */
    /** The layout the bound pipeline was built for, so a different one is noticed. */
    private String pipelineLayout;

    private static final java.util.Set<String> REPORTED = new java.util.HashSet<>();

    private static final SdlGpuVertexFormat.Layout LAYOUT = SdlGpuVertexFormat.Layout.of(
            new SdlGpuVertexFormat.Element("Position", SdlGpuVertexFormat.BufferType.FLOAT, 3),
            new SdlGpuVertexFormat.Element("UV0", SdlGpuVertexFormat.BufferType.FLOAT, 2),
            new SdlGpuVertexFormat.Element("Color", SdlGpuVertexFormat.BufferType.UBYTE, 4),
            new SdlGpuVertexFormat.Element("UV2", SdlGpuVertexFormat.BufferType.SHORT, 2));

    private final Logger log;
    private final SdlGpuDevice device;
    private final SdlGpuShader vs;
    private final SdlGpuShader fs;
    private final SdlGpuGraphicsPipeline pipeline;
    private final SdlGpuShaderCompiler.Compiled[] compiled;
    private final SdlGpuTexture lightmap;
    private final SdlGpuSampler sampler;
    private final SdlGpuTexture rain;
    private final SdlGpuTexture snow;
    private boolean closed;
    private int drawnFrames;
    private int lastVertices;

    private WeatherLayer(Logger log, SdlGpuDevice device, SdlGpuShader vs, SdlGpuShader fs,
                         SdlGpuGraphicsPipeline pipeline,
                         SdlGpuShaderCompiler.Compiled[] compiled, SdlGpuTexture lightmap,
                         SdlGpuSampler sampler, SdlGpuTexture rain, SdlGpuTexture snow) {
        this.log = log;
        this.device = device;
        this.vs = vs;
        this.fs = fs;
        this.pipeline = pipeline;
        this.compiled = compiled;
        this.lightmap = lightmap;
        this.sampler = sampler;
        this.rain = rain;
        this.snow = snow;
    }

    /**
     * Compiles {@code core/particle}, uploads the weather textures and builds the
     * pipeline for {@code colourFormat}.
     *
     * @param lightmap the frame's lightmap, already on the GPU; weather samples it
     *                 from the vertex stage
     */
    static WeatherLayer create(Logger log, SdlGpuDevice device, SdlGpuShaderCompiler compiler,
                               int colourFormat, int depthFormat, SdlGpuTexture lightmap)
            throws Throwable {
        MinecraftShaderCorpus.Corpus corpus = MinecraftShaderCorpus.read(
                MinecraftShaderCorpus.locate());
        GlslPrep.Prepared prepared = GlslPrep.prepare(
                corpus.pairs().get("core/particle").vertex(),
                corpus.pairs().get("core/particle").fragment(), corpus.includes());
        SdlGpuShaderCompiler.Compiled vsCompiled = compiler.compileGlsl("core/particle.vsh",
                prepared.vertex(), SdlGpuShaderCompiler.STAGE_VERTEX, "main");
        SdlGpuShaderCompiler.Compiled fsCompiled = compiler.compileGlsl("core/particle.fsh",
                prepared.fragment(), SdlGpuShaderCompiler.STAGE_FRAGMENT, "main");
        SdlGpuShader vs = compiler.createShader(device, vsCompiled,
                vsCompiled.uniformBlocks().size());
        SdlGpuShader fs = null;
        SdlGpuGraphicsPipeline pipeline = null;
        SdlGpuTexture rain = null;
        SdlGpuTexture snow = null;
        SdlGpuSampler sampler = null;
        try {
            fs = compiler.createShader(device, fsCompiled, fsCompiled.uniformBlocks().size());
            // Blended, depth tested, not depth written: rain behind rain has to show
            // through, which is the same state the TRANSLUCENT terrain layer uses.
            pipeline = device.createGraphicsPipeline(SDL_GPU_PRIMITIVETYPE_TRIANGLELIST,
                    colourFormat, depthFormat,
                    LAYOUT.toVertexInput(vsCompiled.reflection().inputs()), vs, fs,
                    SDL_GPU_CULLMODE_NONE, /* blend= */ true, /* depthWrite= */ false,
                    /* depthTest= */ true);
            sampler = device.createSampler(SDL_GPU_FILTER_NEAREST, SDL_GPU_FILTER_NEAREST,
                    SDL_GPU_SAMPLERMIPMAPMODE_NEAREST,
                    SDL_GPU_SAMPLERADDRESSMODE_REPEAT, SDL_GPU_SAMPLERADDRESSMODE_REPEAT,
                    SDL_GPU_SAMPLERADDRESSMODE_REPEAT, false, false);
            rain = upload(device, "textures/environment/rain.png");
            snow = upload(device, "textures/environment/snow.png");
            log.info("Thermite: weather layer ready — core/particle blocks vertex={} fragment={}",
                    vsCompiled.uniformBlocks(), fsCompiled.uniformBlocks());
        } catch (Throwable t) {
            if (rain != null) {
                rain.close();
            }
            if (snow != null) {
                snow.close();
            }
            if (sampler != null) {
                sampler.close();
            }
            if (pipeline != null) {
                pipeline.close();
            }
            if (fs != null) {
                fs.close();
            }
            vs.close();
            throw t;
        }
        WeatherLayer layer = new WeatherLayer(log, device, vs, fs, pipeline,
                new SdlGpuShaderCompiler.Compiled[] {vsCompiled, fsCompiled}, lightmap, sampler,
                rain, snow);
        layer.pipelineLayout = LAYOUT.describe();
        return layer;
    }

    /**
     * Draws this frame's weather batch, if there is a fresh one. Called from inside
     * the frame's render pass, after the terrain layers: weather is drawn over the
     * world, which is also where vanilla puts it.
     *
     * @param atlas the block atlas, needed only if a compiled block asks for it;
     *              {@code core/particle} does not, but the shared uniform pusher
     *              handles every block the program declares
     */
    void draw(SdlGpuRenderPass pass, FrameState.Frame frame, BlockAtlas.Snapshot atlas)
            throws Throwable {
        WeatherCapture.Snapshot weather = WeatherCapture.latest();
        if (weather == null || !weather.fresh() || weather.vertexCount() <= 0) {
            return;
        }
        if (!weather.mode().equals("QUADS") || weather.vertexCount() % 4 != 0) {
            return;
        }
        if (weather.layout() != null && !weather.layout().describe().equals(pipelineLayout)) {
            // The game wrote a different vertex format than the pipeline was built for.
            // Say so once and draw nothing: a mismatched stride reads positions from the
            // wrong bytes and fans the quads out from the middle of the screen, which is
            // worse than a frame without rain.
            if (REPORTED.add("layout " + weather.layout().describe())) {
                log.warn("Thermite: weather vertices are {}, the pipeline was built for {} —"
                        + " not drawn", weather.layout().describe(), pipelineLayout);
            }
            return;
        }
        byte[] vertices = weather.vertices();
        short[] indices = SdlGpuQuadIndex.expand(weather.vertexCount());
        SdlGpuBuffer vertexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_VERTEX,
                vertices.length);
        SdlGpuBuffer indexBuffer = null;
        try {
            SdlGpuUpload.bytes(device, vertexBuffer, vertices, "weather vertices");
            indexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_INDEX,
                    indices.length * Short.BYTES);
            SdlGpuUpload.shorts(device, indexBuffer, indices, "weather indices");
            WholeViewScene.pushUniforms(pass.commandBuffer(), compiled, atlas, frame,
                    weather.modelView());
            pass.bindGraphicsPipeline(pipeline.handle());
            // Sampler2 in the vertex shader is the lightmap; Sampler0 in the fragment
            // shader is the weather texture.
            pass.bindVertexSamplers(0, lightmap, sampler);
            pass.bindFragmentSamplers(0, weather.textureHint().equals("snow") ? snow : rain,
                    sampler);
            pass.bindVertexBuffers(0, vertexBuffer);
            pass.bindIndexBuffer(indexBuffer, 0, SDL_GPU_INDEXELEMENTSIZE_16BIT);
            pass.drawIndexedPrimitives(indices.length, 1, 0, 0, 0);
            lastVertices = weather.vertexCount();
            drawnFrames++;
        } finally {
            // SDL_GPU frees a buffer once the command buffer using it has finished.
            vertexBuffer.close();
            if (indexBuffer != null) {
                indexBuffer.close();
            }
        }
    }

    /** Vertices in the last batch drawn, for progress lines. */
    int lastVertices() {
        return lastVertices;
    }

    int drawnFrames() {
        return drawnFrames;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        pipeline.close();
        vs.close();
        fs.close();
        sampler.close();
        rain.close();
        snow.close();
    }

    /** Reads a PNG out of the resource pack and uploads it as RGBA8. */
    private static SdlGpuTexture upload(SdlGpuDevice device, String path) throws Throwable {
        Identifier id = Identifier.withDefaultNamespace(path);
        Optional<net.minecraft.server.packs.resources.Resource> resource =
                Minecraft.getInstance().getResourceManager().getResource(id);
        if (resource.isEmpty()) {
            throw new IllegalStateException("no resource " + id);
        }
        try (InputStream in = resource.get().open(); NativeImage image = NativeImage.read(in)) {
            int width = image.getWidth();
            int height = image.getHeight();
            byte[] rgba = new byte[width * height * 4];
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    // NativeImage packs ARGB: red in bits 16..23 (see BlockAtlas).
                    int packed = image.getPixel(x, y);
                    int i = (y * width + x) * 4;
                    rgba[i] = (byte) ((packed >> 16) & 0xFF);
                    rgba[i + 1] = (byte) ((packed >> 8) & 0xFF);
                    rgba[i + 2] = (byte) (packed & 0xFF);
                    rgba[i + 3] = (byte) ((packed >> 24) & 0xFF);
                }
            }
            SdlGpuTexture texture = device.createTexture(SDL_GPU_TEXTURETYPE_2D,
                    SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM, SDL_GPU_TEXTUREUSAGE_SAMPLER,
                    width, height, 1, 1, SDL_GPU_SAMPLECOUNT_1);
            try {
                SdlGpuUpload.rgba8Texture(device, texture, rgba, width, height, path);
            } catch (Throwable t) {
                texture.close();
                throw t;
            }
            return texture;
        }
    }
}
