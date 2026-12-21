package dev.thermite;

import dev.thermite.glsl.GlslPrep;
import dev.thermite.glsl.MinecraftShaderCorpus;
import dev.thermite.sdl.SdlGpuBuffer;
import dev.thermite.sdl.SdlGpuDevice;
import dev.thermite.sdl.SdlGpuGraphicsPipeline;
import dev.thermite.sdl.SdlGpuRenderPass;
import dev.thermite.sdl.SdlGpuShader;
import dev.thermite.sdl.SdlGpuShaderCompiler;
import dev.thermite.sdl.SdlGpuUpload;
import dev.thermite.sdl.SdlGpuVertexFormat;

import org.slf4j.Logger;

import java.util.Map;

import static dev.thermite.sdl.SdlNative.*;

/**
 * The sky disc: vanilla's graded sky, which the flat fill cannot be.
 *
 * <p>Vanilla's sky is {@code core/sky} - a fragment shader whose whole body is
 * {@code ColorModulator} put through {@code apply_fog} with {@code FogSkyEnd} for all four
 * distances - drawn over a disc of radius {@code SKY_DISC_RADIUS} at {@code y = 16}. Because
 * the fog colour and the sky colour differ, the disc is the sky colour overhead and the fog
 * colour at the horizon, with everything between interpolated: that gradient is the haze that
 * hides the edge of the sun's quad. A single flat colour cannot, which is why the sun's square
 * is visible here and not in vanilla.
 *
 * <p>It is drawn *under* the sun and moon and *over* the solid fill, so a failure here leaves
 * the flat sky that was there before rather than a hole where the sky should be.
 */
final class SkyDisc implements AutoCloseable {

    private static final String PROGRAM = "core/sky";

    /** {@code sky.vsh} declares {@code Position} and nothing else. */
    private static final SdlGpuVertexFormat.Layout LAYOUT = SdlGpuVertexFormat.Layout.of(
            new SdlGpuVertexFormat.Element("Position", SdlGpuVertexFormat.BufferType.FLOAT, 3));

    /** Vanilla's {@code SKY_DISC_RADIUS}. */
    private static final float RADIUS = 512f;

    /** Vanilla builds the disc at {@code y = 16}; a disc at the camera would be edge-on. */
    private static final float HEIGHT = 16f;

    private static final int SEGMENTS = 64;

    private final SdlGpuShaderCompiler.Compiled[] compiled;
    private final SdlGpuShader vs;
    private final SdlGpuShader fs;
    private final SdlGpuGraphicsPipeline pipeline;
    private final SdlGpuBuffer vertices;
    private final SdlGpuBuffer indices;
    private final int indexCount;
    private int drawnFrames;

    private SkyDisc(SdlGpuShaderCompiler.Compiled[] compiled, SdlGpuShader vs, SdlGpuShader fs,
                    SdlGpuGraphicsPipeline pipeline, SdlGpuBuffer vertices, SdlGpuBuffer indices,
                    int indexCount) {
        this.compiled = compiled;
        this.vs = vs;
        this.fs = fs;
        this.pipeline = pipeline;
        this.vertices = vertices;
        this.indices = indices;
        this.indexCount = indexCount;
    }

    static SkyDisc create(Logger log, SdlGpuDevice device, SdlGpuShaderCompiler compiler,
                          int colourFormat, int depthFormat) throws Throwable {
        MinecraftShaderCorpus.Corpus corpus = MinecraftShaderCorpus.read(
                MinecraftShaderCorpus.locate());
        MinecraftShaderCorpus.Pair shaders = corpus.pairs().get(PROGRAM);
        if (shaders == null) {
            throw new IllegalStateException("no shader pair " + PROGRAM + " in the client jar");
        }
        GlslPrep.Prepared prepared = GlslPrep.prepare(shaders.vertex(), shaders.fragment(),
                corpus.includes());
        SdlGpuShaderCompiler.Compiled vsCompiled = compiler.compileGlsl(PROGRAM + ".vsh",
                prepared.vertex(), SdlGpuShaderCompiler.STAGE_VERTEX, "main", Map.of());
        SdlGpuShaderCompiler.Compiled fsCompiled = compiler.compileGlsl(PROGRAM + ".fsh",
                prepared.fragment(), SdlGpuShaderCompiler.STAGE_FRAGMENT, "main", Map.of());
        SdlGpuShader vs = compiler.createShader(device, vsCompiled,
                vsCompiled.uniformBlocks().size());
        SdlGpuShader fs;
        try {
            fs = compiler.createShader(device, fsCompiled, fsCompiled.uniformBlocks().size());
        } catch (Throwable t) {
            vs.close();
            throw t;
        }
        SdlGpuGraphicsPipeline pipeline = null;
        SdlGpuBuffer vertexBuffer = null;
        SdlGpuBuffer indexBuffer = null;
        try {
            pipeline = device.createGraphicsPipeline(SDL_GPU_PRIMITIVETYPE_TRIANGLELIST,
                    colourFormat, depthFormat,
                    LAYOUT.toVertexInput(vsCompiled.reflection().inputs()),
                    vs, fs, SDL_GPU_CULLMODE_NONE,
                    // The disc writes the sky itself; it is the background and must not blend
                    // with whatever the clear left behind.
                    /* blend= */ false, /* depthWrite= */ false, /* depthTest= */ false);

            // A fan as a list: one centre vertex, then the rim, then a triangle per segment.
            int pitch = LAYOUT.pitch();
            byte[] vertexData = new byte[(SEGMENTS + 2) * pitch];
            putXYZ(vertexData, 0, 0f, HEIGHT, 0f);
            for (int i = 0; i <= SEGMENTS; i++) {
                double angle = 2.0 * Math.PI * i / SEGMENTS;
                putXYZ(vertexData, (i + 1) * pitch, (float) (Math.cos(angle) * RADIUS), HEIGHT,
                        (float) (Math.sin(angle) * RADIUS));
            }
            short[] indexData = new short[SEGMENTS * 3];
            for (int i = 0; i < SEGMENTS; i++) {
                indexData[i * 3] = (short) (i + 1);
                indexData[i * 3 + 1] = (short) (i + 2);
                indexData[i * 3 + 2] = 0;
            }
            vertexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_VERTEX, vertexData.length);
            SdlGpuUpload.bytes(device, vertexBuffer, 0, vertexData, 0, vertexData.length,
                    "sky disc vertices");
            indexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_INDEX,
                    indexData.length * Short.BYTES);
            SdlGpuUpload.shorts(device, indexBuffer, indexData, "sky disc indices");
        } catch (Throwable t) {
            if (pipeline != null) {
                pipeline.close();
            }
            if (vertexBuffer != null) {
                vertexBuffer.close();
            }
            fs.close();
            vs.close();
            throw t;
        }
        log.info("Thermite: sky disc ready — {} blocks vertex={} fragment={}, {} segments",
                PROGRAM, vsCompiled.uniformBlocks(), fsCompiled.uniformBlocks(), SEGMENTS);
        return new SkyDisc(new SdlGpuShaderCompiler.Compiled[] {vsCompiled, fsCompiled}, vs, fs,
                pipeline, vertexBuffer, indexBuffer, SEGMENTS * 3);
    }

    private static void putXYZ(byte[] target, int at, float x, float y, float z) {
        int[] bits = {Float.floatToRawIntBits(x), Float.floatToRawIntBits(y),
                Float.floatToRawIntBits(z)};
        for (int i = 0; i < 3; i++) {
            int v = bits[i];
            target[at + i * 4] = (byte) v;
            target[at + i * 4 + 1] = (byte) (v >> 8);
            target[at + i * 4 + 2] = (byte) (v >> 16);
            target[at + i * 4 + 3] = (byte) (v >> 24);
        }
    }

    /** Draws the disc for this frame with {@code colour} as {@code ColorModulator}. */
    void draw(SdlGpuRenderPass pass, FrameState.Frame frame, BlockAtlas.Snapshot atlas,
              float[] colour) throws Throwable {
        // The camera's rotation, not the identity: the disc is a fixed shape in the world,
        // so it has to turn with the view. Built in camera space with the identity it stayed
        // put while the camera turned, and the fog gradient appeared to follow the view -
        // "the fog depends on where I look", which is what a world-anchored effect must never
        // do.
        WholeViewScene.pushUniforms(pass.commandBuffer(), compiled, atlas, frame,
                SkyLayer.rotationOnly(frame), colour);
        pass.bindGraphicsPipeline(pipeline.handle());
        pass.bindVertexBuffers(0, vertices, 0);
        pass.bindIndexBuffer(indices, 0, SDL_GPU_INDEXELEMENTSIZE_16BIT);
        pass.drawIndexedPrimitives(indexCount, 1, 0, 0, 0);
        drawnFrames++;
    }

    @Override
    public void close() {
        if (pipeline != null) {
            pipeline.close();
        }
        if (vertices != null) {
            vertices.close();
        }
        if (indices != null) {
            indices.close();
        }
        vs.close();
        fs.close();
    }
}
