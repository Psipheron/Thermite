package dev.thermite;

import dev.thermite.glsl.GlslPrep;
import dev.thermite.glsl.MinecraftShaderCorpus;
import dev.thermite.sdl.SdlGpuCommandBuffer;
import dev.thermite.sdl.SdlGpuCopyPass;
import dev.thermite.sdl.SdlGpuDevice;
import dev.thermite.sdl.SdlGpuGraphicsPipeline;
import dev.thermite.sdl.SdlGpuRenderPass;
import dev.thermite.sdl.SdlGpuShader;
import dev.thermite.sdl.SdlGpuShaderCompiler;
import dev.thermite.sdl.SdlGpuTexture;
import dev.thermite.sdl.SdlGpuTransferBuffer;
import dev.thermite.sdl.SdlGpuUpload;
import dev.thermite.sdl.SdlGpuVertexFormat;

import org.slf4j.Logger;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Map;

import static dev.thermite.sdl.SdlNative.*;

/**
 * The lightmap: the 16×16 texture every vanilla shader samples with a vertex's
 * {@code UV2}, rendered from the game's own {@code LightmapInfo} numbers.
 *
 * <p><b>Why this replaces a white texture.</b> Every pass so far uploaded a white
 * 16×16 texture, so every vertex asked for full brightness and the world was lit at
 * one brightness for the frame — patched with a single {@code ColorModulator} for
 * the day, which was measured at 1.55× too bright in the rain (claim 21) and could
 * never make a torch glow. The lightmap is what does both, and 1.21.11 builds it on
 * the GPU: {@code core/lightmap} takes a {@code LightmapInfo} block and paints the
 * 16×16 table (see {@code lightmap.fsh}) — the sky term at level 15 down one axis,
 * the block term at level 15 down the other, a cubic for the torch's warmth, night
 * vision, darkness, and a gamma curve.
 *
 * <p><b>Where the numbers come from.</b> {@link LightmapCapture} reads them out of
 * the block the game fills, through a mixin on {@code Std140Builder}. Nothing here
 * recomputes an option value, a mob-effect blend or an environment attribute: the
 * shader and the numbers are both vanilla's, so the table is vanilla's.
 */
final class LightmapLayer implements AutoCloseable {

    /** The table is 16×16: sky light along one axis, block light along the other. */
    private static final int SIZE = 16;

    /** {@code LightmapInfo} in std140: 7 floats, two vec3s, 64 bytes. */
    private static final int INFO_BYTES = 64;

    /** A fullscreen triangle: three vertices, no inputs. */
    private static final int VERTICES = 3;

    /**
     * Vanilla's {@code core/screenquad}, with one change: y is flipped.
     *
     * <p>That shader is written for GL, where {@code gl_Position.y = -1} is the bottom
     * of the target and texture coordinate {@code v = 0} is the bottom of the texture.
     * SDL_GPU keeps the two conventions apart: it samples with (0,0) at the
     * <em>top-left</em>, while NDC -1 is still the bottom of the render target. Rendering
     * vanilla's triangle unchanged therefore paints the table upside down, and the
     * first version of this pass did exactly that — the sky ramp came out
     * {@code [251 … 25]} from sky 0 to sky 15, and the world rendered almost black
     * because a daylight vertex (sky 15) sampled the dark end. Flipping y here makes
     * the table agree with the sampler.
     */
    private static final String VERTEX_GLSL = """
            #version 450 core
            layout(location = 0) out vec2 texCoord;
            void main() {
                vec2 uv = vec2(float((gl_VertexIndex << 1) & 2), float(gl_VertexIndex & 2));
                gl_Position = vec4(uv * 2.0 - 1.0, 0.0, 1.0);
                texCoord = uv;
                gl_Position.y = -gl_Position.y;
            }
            """;

    private final Logger log;
    private final SdlGpuDevice device;
    private final SdlGpuTexture texture;
    private final SdlGpuShader vs;
    private final SdlGpuShader fs;
    private final SdlGpuGraphicsPipeline pipeline;
    private final SdlGpuShaderCompiler.Compiled[] compiled;

    /** Set once, so the table is read back and written out as evidence. */
    private SdlGpuTransferBuffer download;
    private boolean dumped;
    private int rendered;

    private LightmapLayer(Logger log, SdlGpuDevice device, SdlGpuTexture texture, SdlGpuShader vs,
                          SdlGpuShader fs, SdlGpuGraphicsPipeline pipeline,
                          SdlGpuShaderCompiler.Compiled[] compiled) {
        this.log = log;
        this.device = device;
        this.texture = texture;
        this.vs = vs;
        this.fs = fs;
        this.pipeline = pipeline;
        this.compiled = compiled;
    }

    /**
     * Compiles {@code core/screenquad} + {@code core/lightmap} and allocates the
     * 16×16 target, which is also the texture the world samples.
     *
     * <p>The target is created white, so a frame drawn before the game has built its
     * first lightmap is lit the way it was before this class existed rather than black.
     */
    static LightmapLayer create(Logger log, SdlGpuDevice device, SdlGpuShaderCompiler compiler)
            throws Throwable {
        MinecraftShaderCorpus.Corpus corpus = MinecraftShaderCorpus.read(
                MinecraftShaderCorpus.locate());
        // The lightmap's stages live under two names: vanilla pairs
        // core/screenquad's vertex shader with core/lightmap's fragment shader.
        GlslPrep.Prepared prepared = GlslPrep.prepare(
                VERTEX_GLSL, corpus.fragmentOnly("core/lightmap"), corpus.includes());
        SdlGpuShaderCompiler.Compiled vsCompiled = compiler.compileGlsl("core/screenquad.vsh",
                prepared.vertex(), SdlGpuShaderCompiler.STAGE_VERTEX, "main");
        SdlGpuShaderCompiler.Compiled fsCompiled = compiler.compileGlsl("core/lightmap.fsh",
                prepared.fragment(), SdlGpuShaderCompiler.STAGE_FRAGMENT, "main");
        SdlGpuShader vs = compiler.createShader(device, vsCompiled,
                vsCompiled.uniformBlocks().size());
        SdlGpuShader fs = null;
        SdlGpuTexture texture = null;
        SdlGpuGraphicsPipeline pipeline = null;
        try {
            fs = compiler.createShader(device, fsCompiled, fsCompiled.uniformBlocks().size());
            // A colour target that is also sampled: written once per frame, read by
            // every world pass in the same command buffer.
            texture = device.createTexture(SDL_GPU_TEXTURETYPE_2D,
                    SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM,
                    SDL_GPU_TEXTUREUSAGE_COLOR_TARGET | SDL_GPU_TEXTUREUSAGE_SAMPLER,
                    SIZE, SIZE, 1, 1, SDL_GPU_SAMPLECOUNT_1);
            byte[] white = new byte[SIZE * SIZE * 4];
            java.util.Arrays.fill(white, (byte) 255);
            SdlGpuUpload.rgba8Texture(device, texture, white, SIZE, SIZE, "lightmap (white)");
            pipeline = device.createGraphicsPipeline(SDL_GPU_PRIMITIVETYPE_TRIANGLELIST,
                    SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM, device.preferredDepthStencilFormat(),
                    SdlGpuGraphicsPipeline.VertexInputDescription.empty(), vs, fs,
                    SDL_GPU_CULLMODE_NONE, /* blend= */ false, /* depthWrite= */ false,
                    /* depthTest= */ false);
            log.info("Thermite: lightmap layer ready — core/screenquad + core/lightmap, blocks "
                    + "vertex={} fragment={}", vsCompiled.uniformBlocks(),
                    fsCompiled.uniformBlocks());
        } catch (Throwable t) {
            if (texture != null) {
                texture.close();
            }
            if (fs != null) {
                fs.close();
            }
            vs.close();
            throw t;
        }
        return new LightmapLayer(log, device, texture, vs, fs, pipeline,
                new SdlGpuShaderCompiler.Compiled[] {vsCompiled, fsCompiled});
    }

    /** The 16×16 texture the world passes sample as {@code Sampler2}. */
    SdlGpuTexture texture() {
        return texture;
    }

    /**
     * Paints this frame's lightmap. Called once per frame, before the pass that reads
     * it: same command buffer, earlier render pass, so the world sees this frame's
     * table and not the last one's.
     */
    void render(SdlGpuCommandBuffer cmdbuf) throws Throwable {
        float[] info = LightmapCapture.latest();
        if (info == null) {
            // Nothing captured yet: the texture stays white, which is what the world
            // was lit with before.
            return;
        }
        SdlGpuRenderPass pass = cmdbuf.beginRenderPass(
                new SdlGpuRenderPass.ColorTargetInfo[] {
                        SdlGpuRenderPass.ColorTargetInfo.forClear(texture.handle(),
                                1f, 1f, 1f, 1f)
                }, null);
        boolean ended = false;
        try {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment block = arena.allocate(INFO_BYTES);
                for (int i = 0; i < 7; i++) {
                    block.set(ValueLayout.JAVA_FLOAT, i * 4L, info[i]);
                }
                writeVec3(block, 32, info[7], info[8], info[9]);    // SkyLightColor
                writeVec3(block, 48, info[10], info[11], info[12]); // AmbientColor
                for (int slot = 0; slot < compiled[1].uniformBlocks().size(); slot++) {
                    cmdbuf.pushFragmentUniformData(slot, block, INFO_BYTES);
                }
            }
            pass.bindGraphicsPipeline(pipeline.handle());
            pass.drawPrimitives(VERTICES, 1, 0, 0);
            pass.end();
            ended = true;
            rendered++;
        } finally {
            if (!ended) {
                pass.end();
            }
        }
    }

    /**
     * Copies the table back once and writes it as a PNG next to the other frames, so
     * what the world is lit with is a picture and not a claim. Also logs the two
     * corners that matter — full sky light with no block light, and full block light
     * with no sky light — which are daylight and a torch.
     */
    void dumpOnce(java.nio.file.Path png) {
        if (dumped || rendered == 0) {
            return;
        }
        dumped = true;
        try {
            download = device.createTransferBuffer(SDL_GPU_TRANSFERBUFFERUSAGE_DOWNLOAD,
                    SIZE * SIZE * 4);
            SdlGpuCommandBuffer cmdbuf = device.acquireCommandBuffer();
            SdlGpuCopyPass copy = cmdbuf.beginCopyPass();
            copy.downloadFromTexture(texture, download, 0, 0, 0, SIZE, SIZE);
            copy.end();
            MemorySegment fence = cmdbuf.submitAndAcquireFence();
            device.waitForFence(fence);
            device.releaseFence(fence);
            MemorySegment pixels = download.map(false);
            try {
                byte[] rgba = new byte[SIZE * SIZE * 4];
                MemorySegment.copy(pixels, 0, MemorySegment.ofArray(rgba), 0, rgba.length);
                writePng(rgba, png);
                // The sky ramp is the column at block 0: dark at sky 0, white at sky 15.
                // If that ramp is flat the table is not being lit by the sky, and the
                // numbers in the progress line say why.
                log.info("Thermite: lightmap — sky ramp (block 0) {}, torch corner {} {}, "
                                + "full-bright corner (15,15) {} (0,0) {}, written to {}",
                        ramp(rgba, true), hex(rgba, 0, 15), hex(rgba, 15, 0),
                        hex(rgba, 15, 15), hex(rgba, 0, 0), png);
            } finally {
                download.unmap();
            }
        } catch (Throwable t) {
            log.warn("Thermite: lightmap readback failed ({})", t.toString());
        } finally {
            if (download != null) {
                download.close();
                download = null;
            }
        }
    }

    /** Writes the 16×16 table as a PNG, so the evidence is a picture. */
    private static void writePng(byte[] rgba, java.nio.file.Path path) throws Throwable {
        com.mojang.blaze3d.platform.NativeImage image =
                new com.mojang.blaze3d.platform.NativeImage(
                        com.mojang.blaze3d.platform.NativeImage.Format.RGBA, SIZE, SIZE, false);
        try {
            MemorySegment dst = MemorySegment.ofAddress(image.getPointer())
                    .reinterpret((long) SIZE * SIZE * 4);
            MemorySegment.copy(MemorySegment.ofArray(rgba), 0, dst, 0, rgba.length);
            image.writeToFile(path.toFile());
        } finally {
            image.close();
        }
    }

    /** One axis of the table as grey levels, 0 at the origin and 15 at the far end. */
    private static String ramp(byte[] rgba, boolean skyAxis) {
        StringBuilder out = new StringBuilder("[");
        for (int level = 0; level < SIZE; level++) {
            if (level > 0) {
                out.append(' ');
            }
            int x = skyAxis ? 0 : level;
            int y = skyAxis ? level : 0;
            out.append(rgba[(y * SIZE + x) * 4] & 0xFF);
        }
        return out.append(']').toString();
    }

    /** The lightmap's own texel for a coordinate, as {@code #RRGGBB}. */
    private static String hex(byte[] rgba, int x, int y) {
        int i = (y * SIZE + x) * 4;
        return String.format("#%02X%02X%02X", rgba[i] & 0xFF, rgba[i + 1] & 0xFF,
                rgba[i + 2] & 0xFF);
    }

    /** The raw block the game built, for the progress line. */
    String describe() {
        float[] info = LightmapCapture.latest();
        if (info == null) {
            return "none";
        }
        return String.format("ambient=%.2f sky=%.2f block=%.2f night=%.2f darken=%.2f "
                        + "gamma=%.2f skyColour=(%.2f,%.2f,%.2f)",
                info[0], info[1], info[2], info[3], info[5], info[6], info[7], info[8], info[9]);
    }

    private static void writeVec3(MemorySegment block, long offset, float x, float y, float z) {
        block.set(ValueLayout.JAVA_FLOAT, offset, x);
        block.set(ValueLayout.JAVA_FLOAT, offset + 4, y);
        block.set(ValueLayout.JAVA_FLOAT, offset + 8, z);
    }

    @Override
    public void close() {
        if (download != null) {
            download.close();
            download = null;
        }
        pipeline.close();
        vs.close();
        fs.close();
        texture.close();
    }
}
