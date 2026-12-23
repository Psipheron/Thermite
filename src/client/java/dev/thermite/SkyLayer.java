package dev.thermite;

import com.mojang.blaze3d.platform.NativeImage;

import dev.thermite.glsl.GlslPrep;
import dev.thermite.glsl.MinecraftShaderCorpus;
import dev.thermite.sdl.SdlGpuBuffer;
import dev.thermite.sdl.SdlGpuDevice;
import dev.thermite.sdl.SdlGpuGraphicsPipeline;
import dev.thermite.sdl.SdlGpuRenderPass;
import dev.thermite.sdl.SdlGpuSampler;
import dev.thermite.sdl.SdlGpuShader;
import dev.thermite.sdl.SdlGpuShaderCompiler;
import dev.thermite.sdl.SdlGpuTexture;
import dev.thermite.sdl.SdlGpuUpload;
import dev.thermite.sdl.SdlGpuVertexFormat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.SkyRenderState;
import net.minecraft.resources.Identifier;

import org.slf4j.Logger;

import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Draws the sun and the moon.
 *
 * <p>The sky is its own renderer in this version - {@code SkyRenderer} owns a buffer per element
 * and draws them with pipelines of its own, so none of it reaches the render-type funnel and none
 * of it is in the capture. {@link SkyCapture} keeps the state it extracts (the sun and moon
 * angles, the moon phase), and this draws two quads from that state.
 *
 * <p>The geometry is vanilla's, read out of the class rather than guessed: {@code renderSun}
 * translates to {@code (0, 100, 0)}, scales by {@code (30, 1, 30)} and draws a four-vertex,
 * six-index quad, inside a pose that has already been rotated by {@code Y(-90)} and then
 * {@code X(sunAngle)} (radians). The moon is the same shape at {@code (20, 1, 20)}, and its texture is
 * chosen by the phase.
 *
 * <p>Both are drawn before the world, with the depth test and the depth write off: they are the
 * background, and the terrain in front of them must win without a fight.
 */
final class SkyLayer implements AutoCloseable {

    /**
     * {@code core/position_tex_color}, not {@code core/rendertype_text}: the text shader ends
     * with {@code apply_fog}, so the discs were fogged like any quad at radius 100. That is
     * normally nothing - the fog starts at 403 blocks - but rain shrinks the fog distances,
     * and once they fall under 100 the sun and moon are tinted toward the fog colour and the
     * edge of each quad turns into a visible border. It got worse when it rained because it
     * was the fog, and no amount of mipmapping fixes a quad whose border is a different colour.
     */
    private static final String PROGRAM = "core/position_tex_color";

    /** Position, UV0, Color: what {@code position_tex_color} declares, at 24 bytes. */
    private static final SdlGpuVertexFormat.Layout LAYOUT = SdlGpuVertexFormat.Layout.of(
            new SdlGpuVertexFormat.Element("Position", SdlGpuVertexFormat.BufferType.FLOAT, 3),
            new SdlGpuVertexFormat.Element("UV0", SdlGpuVertexFormat.BufferType.FLOAT, 2),
            new SdlGpuVertexFormat.Element("Color", SdlGpuVertexFormat.BufferType.UBYTE, 4),
            new SdlGpuVertexFormat.Element("UV2", SdlGpuVertexFormat.BufferType.SHORT, 2));

    private final Logger log;
    private final SdlGpuDevice device;
    private final SdlGpuShader vs;
    private final SdlGpuShader fs;
    private final SdlGpuShaderCompiler.Compiled[] compiled;
    private final SdlGpuGraphicsPipeline pipeline;
    private final SdlGpuTexture sun;
    private final SdlGpuTexture moon;
    private final Map<String, SdlGpuTexture> phases = new HashMap<>();
    private final SdlGpuSampler sampler;
    private final SdlGpuTexture lightmap;
    private int drawnFrames;

    private SkyLayer(Logger log, SdlGpuDevice device, SdlGpuShader vs, SdlGpuShader fs,
                     SdlGpuShaderCompiler.Compiled[] compiled, SdlGpuGraphicsPipeline pipeline,
                     SdlGpuTexture sun, SdlGpuTexture moon, SdlGpuSampler sampler,
                     SdlGpuTexture lightmap) {
        this.log = log;
        this.device = device;
        this.vs = vs;
        this.fs = fs;
        this.compiled = compiled;
        this.pipeline = pipeline;
        this.sun = sun;
        this.moon = moon;
        this.sampler = sampler;
        this.lightmap = lightmap;
    }

    static SkyLayer create(Logger log, SdlGpuDevice device, SdlGpuShaderCompiler compiler,
                           SdlGpuSampler sampler, SdlGpuTexture lightmap, int colourFormat,
                           int depthFormat)
            throws Throwable {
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
        SdlGpuGraphicsPipeline pipeline;
        SdlGpuTexture sun = null;
        SdlGpuTexture moon = null;
        try {
            pipeline = device.createGraphicsPipeline(SDL_GPU_PRIMITIVETYPE_TRIANGLELIST,
                    colourFormat, depthFormat,
                    LAYOUT.toVertexInput(vsCompiled.reflection().inputs()),
                    vs, fs, SDL_GPU_CULLMODE_NONE,
                    // Additive, not alpha: the celestial sprites have no transparency at
                    // all - `sun.png` and `moon/full_moon.png` are palette PNGs with a
                    // palette and no `tRNS` chunk, so the moon arrives as a disc on an
                    // opaque black square. Vanilla blends them additively, which makes the
                    // black contribute nothing; alpha blending makes it a black square with
                    // a moon in it, which is exactly what was on screen.
                    SdlGpuGraphicsPipeline.BlendState.of(SDL_GPU_BLENDFACTOR_SRC_ALPHA,
                            SDL_GPU_BLENDFACTOR_ONE, SDL_GPU_BLENDFACTOR_ONE,
                            SDL_GPU_BLENDFACTOR_ONE_MINUS_SRC_ALPHA),
                    // Depth tested, but not depth writing: the sun and moon are drawn after the
                    // clouds (see WholeViewWindow), and the clouds do not write depth either, so
                    // this keeps the hills in front of the sun while letting the sun through a
                    // cloud. Depth testing off, which is what this was, drew the sun over the
                    // clouds; drawing it *before* them let a 75%-alpha cloud wash the sun out to
                    // a white patch. Neither is what a cloud in front of the sun should look
                    // like, and this is the one that keeps the sun visible.
                    /* depthWrite= */ false, /* depthTest= */ true);
            sun = load(device, log, "textures/environment/celestial/sun.png");
            moon = null;   // the phase's own sprite is chosen at draw time
        } catch (Throwable t) {
            vs.close();
            fs.close();
            throw t;
        }
        log.info("Thermite: sky layer ready — {} blocks vertex={} fragment={}, samplers {}",
                PROGRAM, vsCompiled.uniformBlocks(), fsCompiled.uniformBlocks(),
                fsCompiled.samplers());
        return new SkyLayer(log, device, vs, fs,
                new SdlGpuShaderCompiler.Compiled[] {vsCompiled, fsCompiled}, pipeline, sun, moon,
                sampler, lightmap);
    }

    /** The moon's sprite for one phase, from the celestials atlas's source directory. */
    private SdlGpuTexture moonTexture(String phase) {
        String name = phase.toLowerCase(java.util.Locale.ROOT);
        SdlGpuTexture cached = phases.get(name);
        if (cached != null) {
            return cached;
        }
        try {
            SdlGpuTexture texture = load(device, log,
                    "textures/environment/celestial/moon/" + name + ".png");
            if (texture != null) {
                phases.put(name, texture);
            }
            return texture;
        } catch (Throwable t) {
            log.warn("Thermite: sky layer — no moon sprite for {} ({})", name, String.valueOf(t));
            return null;
        }
    }

    private static SdlGpuTexture load(SdlGpuDevice device, Logger log, String path)
            throws Throwable {
        Identifier id = Identifier.withDefaultNamespace(path);
        Optional<net.minecraft.server.packs.resources.Resource> resource =
                Minecraft.getInstance().getResourceManager().getResource(id);
        if (resource.isEmpty()) {
            log.warn("Thermite: sky layer — no resource {}", id);
            return null;
        }
        try (InputStream in = resource.get().open(); NativeImage image = NativeImage.read(in)) {
            // What was read, on disk, so it can be compared with the client jar's own copy
            // rather than inferred from a picture of it.
            try {
                java.nio.file.Path copy = net.minecraft.client.Minecraft.getInstance().gameDirectory.toPath()
                        .resolve("thermite-celestial-" + path.substring(path.lastIndexOf('/') + 1))
                        .toAbsolutePath();
                image.writeToFile(copy.toFile());
                log.info("Thermite: sky sprite {} read at {}x{} ({} kinds of pixel), written to {}",
                        path, image.getWidth(), image.getHeight(), image.format(), copy);
            } catch (Throwable t) {
                log.warn("Thermite: sky sprite dump failed ({})", String.valueOf(t));
            }
            try (var arena = java.lang.foreign.Arena.ofConfined()) {
                // Mip levels, because the sprite is magnified many times over: a 32x32 disc
                // stretched across a 60-block quad is a couple of dozen pixels per texel, so
                // without levels the glow's rings come out as wide flat terraces that meet the
                // quad's edge at full strength - the square. Generating them needs the texture
                // to be a colour target as well, which SDL asserts on.
                int levels = 1 + Integer.numberOfTrailingZeros(
                        Integer.highestOneBit(Math.max(image.getWidth(), image.getHeight())));
                SdlGpuTexture texture = device.createTexture(SDL_GPU_TEXTURETYPE_2D,
                        SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM,
                        SDL_GPU_TEXTUREUSAGE_SAMPLER | SDL_GPU_TEXTUREUSAGE_COLOR_TARGET,
                        image.getWidth(), image.getHeight(), 1, levels, SDL_GPU_SAMPLECOUNT_1);
                byte[] rgba = new byte[image.getWidth() * image.getHeight() * 4];
                int lastX = image.getWidth() - 1;
                int lastY = image.getHeight() - 1;
                for (int y = 0; y < image.getHeight(); y++) {
                    for (int x = 0; x < image.getWidth(); x++) {
                        int argb = image.getPixel(x, y);
                        int at = (y * image.getWidth() + x) * 4;
                        // The glow does not reach zero at the sprite's edge: the sun's outer
                        // ring is (1,1,0) and its next is (2,2,0), so drawn additively over a
                        // night sky the quad's boundary is a visible green-tinged square with
                        // the disc inside it. Fade the last two texels to black on the way to
                        // the GPU - the sprite has no alpha to do it for us, and a hard edge
                        // in a texture this small is a hard edge on screen.
                        float fade = Math.min(1f, Math.min(Math.min(x, y),
                                Math.min(lastX - x, lastY - y)) / 2f);
                        rgba[at] = (byte) (int) (((argb >> 16) & 0xFF) * fade);
                        rgba[at + 1] = (byte) (int) (((argb >> 8) & 0xFF) * fade);
                        rgba[at + 2] = (byte) (int) ((argb & 0xFF) * fade);
                        rgba[at + 3] = (byte) (argb >> 24);
                    }
                }
                SdlGpuUpload.rgba8Texture(device, texture, rgba, image.getWidth(),
                        image.getHeight(), id.toString());
                var cmdbuf = device.acquireCommandBuffer();
                cmdbuf.generateMipmaps(texture);
                java.lang.foreign.MemorySegment fence = cmdbuf.submitAndAcquireFence();
                try {
                    cmdbuf.waitForFence(fence);
                } finally {
                    SDL_ReleaseGPUFence.invokeExact(device.handle(), fence);
                }
                return texture;
            }
        }
    }

    /** Draws the sun and moon for this frame, before the world. */
    void draw(SdlGpuRenderPass pass, FrameState.Frame frame, BlockAtlas.Snapshot atlas)
            throws Throwable {
        SkyRenderState sky = SkyCapture.latest();
        if (sky == null || sun == null) {
            return;
        }
        SdlGpuTexture moonTexture = sky.moonPhase == null ? null : moonTexture(sky.moonPhase.name());

        int pitch = LAYOUT.pitch();
        byte[] vertices = new byte[2 * 4 * pitch];
        int written = quad(vertices, 0, frame, sky.sunAngle, 30f, 100f);
        int count = 4;
        if (moonTexture != null) {
            written = quad(vertices, written, frame, sky.moonAngle, 20f, 100f);
            count = 8;
        }
        // Where the two quads land, in screen pixels. "The sky layer draws nothing" and "the
        // sky layer draws the moon behind the camera" produce the same picture and are
        // different bugs; this tells them apart from the log rather than from a guess.
        if (drawnFrames % 120 == 0) {
            log.info("Thermite: sky layer — sun {} moon {}, angle sun={} moon={}",
                    box(vertices, 0, pitch, frame), moonTexture == null ? "none (no phase)"
                            : box(vertices, 4 * pitch, pitch, frame), sky.sunAngle,
                    sky.moonAngle);
        }
        short[] indices = {0, 1, 2, 2, 3, 0, 4, 5, 6, 6, 7, 4};

        SdlGpuBuffer vertexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_VERTEX, written);
        SdlGpuBuffer indexBuffer = null;
        try {
            SdlGpuUpload.bytes(device, vertexBuffer, 0, vertices, 0, written, "sky vertices");
            int indexCount = count == 8 ? 12 : 6;
            indexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_INDEX,
                    indexCount * Short.BYTES);
            SdlGpuUpload.shorts(device, indexBuffer,
                    java.util.Arrays.copyOf(indices, indexCount), "sky indices");
            WholeViewScene.pushUniforms(pass.commandBuffer(), compiled, atlas, frame,
                    WholeViewScene.IDENTITY);
            pass.bindGraphicsPipeline(pipeline.handle());
            pass.bindVertexBuffers(0, vertexBuffer, 0);
            pass.bindIndexBuffer(indexBuffer, 0, SDL_GPU_INDEXELEMENTSIZE_16BIT);
            if (!compiled[0].samplers().isEmpty()) {
                pass.bindVertexSamplers(0, new SdlGpuRenderPass.TextureSamplerBinding[] {
                        new SdlGpuRenderPass.TextureSamplerBinding(lightmap, sampler)});
            }
            pass.bindFragmentSamplers(0, sun, sampler);
            pass.drawIndexedPrimitives(6, 1, 0, 0, 0);
            if (count == 8) {
                pass.bindFragmentSamplers(0, moonTexture, sampler);
                // The indices are absolute already (4, 5, 6, 6, 7, 4 for the second quad), so
                // the draw must not add a vertex offset on top: doing both read past the end
                // of the buffer and drew whatever was behind it, which is what the spikes were.
                pass.drawIndexedPrimitives(6, 1, 6, 0, 0);
            }
            drawnFrames++;
        } finally {
            vertexBuffer.close();
            if (indexBuffer != null) {
                indexBuffer.close();
            }
        }
    }

    /**
     * One quad, at {@code radius} in y and {@code halfSize} across, rotated by vanilla's sky pose.
     *
     * <p>The pose is {@code X(angle) * Y(-90)}, the angle in radians, applied to a quad that has been scaled and
     * translated to {@code (0, radius, 0)} - and then the frame's view matrix, because the sky is
     * camera-relative like everything else this renderer draws.
     */
    private static int quad(byte[] vertices, int offset, FrameState.Frame frame, float angle,
                            float halfSize, float radius) {
        // `SkyRenderState.sunAngle` and `moonAngle` are radians, not revolutions: the log
        // reads sun=0.068 moon=3.210, a difference of pi, and a difference of pi is the half
        // turn that puts the two bodies opposite each other - which is how vanilla draws
        // them. Read as revolutions the pair came out 51 degrees apart, so both discs were
        // drawn in the same part of the sky and the moon, at full vertex colour, read as a
        // second sun.
        float radians = angle;
        float cosY = (float) Math.cos(Math.toRadians(-90.0));
        float sinY = (float) Math.sin(Math.toRadians(-90.0));
        float cosX = (float) Math.cos(radians);
        float sinX = (float) Math.sin(radians);
        // The sky is camera-relative in *position* and world-anchored in *direction*: the
        // disc must not move with the player, but it must sit at a fixed place in the world,
        // so the camera's rotation applies and its translation does not. Using the identity
        // pinned the sun to the middle of the view no matter which way the camera turned;
        // using the whole view matrix a second time threw it out of the frame.
        float[] m = rotationOnly(frame);
        int pitch = LAYOUT.pitch();
        float[][] corners = {{-1, -1}, {1, -1}, {1, 1}, {-1, 1}};
        float[][] uv = {{0, 0}, {1, 0}, {1, 1}, {0, 1}};
        for (int i = 0; i < 4; i++) {
            float x = corners[i][0] * halfSize;
            float y = radius;
            float z = corners[i][1] * halfSize;
            // X(angle) first, then Y(-90), because that is the order vanilla multiplies the
            // pose in: `mulPose(Y, -90)` then `mulPose(X, angle)` composes as Y*X*v, not
            // X*Y*v. The order decides the arc's plane - with X applied last the radius term
            // stays on z and the sun travels north to south, which is what was drawn;
            // applying Y last puts it on x, which is east to west.
            float x1 = x;
            float y1 = y * cosX - z * sinX;
            float z1 = y * sinX + z * cosX;
            // Y(-90): x' = x cos + z sin, z' = -x sin + z cos
            float rx = x1 * cosY + z1 * sinY;
            float ry = y1;
            float rz2 = -x1 * sinY + z1 * cosY;
            int at = offset + i * pitch;
            put(vertices, at, m, rx, ry, rz2);
            putFloat(vertices, at + 12, uv[i][0]);
            putFloat(vertices, at + 16, uv[i][1]);
            vertices[at + 24] = (byte) 240;
            vertices[at + 25] = 0;
            vertices[at + 26] = (byte) 240;
            vertices[at + 27] = 0;
            // Dimmed by the rain. Vanilla's rain does not leave the sun at full white: the
            // sky greys over and the disc goes with it, which is why a bright sun in the rain
            // reads as wrong even though its position is right.
            int light = (int) (255 * brightness());
            vertices[at + 20] = (byte) light;
            vertices[at + 21] = (byte) light;
            vertices[at + 22] = (byte) light;
            vertices[at + 23] = (byte) 255;
        }
        return offset + 4 * pitch;
    }

    /**
     * How bright the sky is, as a factor the discs' vertex colour is multiplied by.
     *
     * <p>Read from the level's own rain level rather than inferred: rain greys the sky and
     * takes the sun with it, and a disc drawn at full white in the rain is the one thing that
     * still looks like a clear day.
     */
    private static float brightness() {
        try {
            var minecraft = Minecraft.getInstance();
            if (minecraft == null || minecraft.level == null) {
                return 1f;
            }
            float rain = minecraft.level.getRainLevel(1f);
            float thunder = minecraft.level.getThunderLevel(1f);
            // Full rain takes the disc out entirely. Dimming it to a third is not enough:
            // the discs are blended additively, so a third of a very bright sprite added to a
            // grey sky still reads as bright - the rain has to reach zero or it does not show.
            return Math.max(0f, 1f - 1.5f * rain - 0.3f * thunder);
        } catch (Throwable t) {
            return 1f;
        }
    }

    /** The frame's view matrix without its translation, so a direction stays a direction. */
    private static float[] ROTATION_ONLY;

    static float[] rotationOnly(FrameState.Frame frame) {
        float[] cached = ROTATION_ONLY;
        float[] view = frame.view();
        if (cached != null && cached[0] == view[0] && cached[5] == view[5]
                && cached[10] == view[10] && cached[1] == view[1]) {
            return cached;
        }
        float[] rotation = view.clone();
        rotation[12] = 0f;
        rotation[13] = 0f;
        rotation[14] = 0f;
        ROTATION_ONLY = rotation;
        return rotation;
    }

    /** Screen bounding box of one quad, or why it is not on screen. */
    private static String box(byte[] vertices, int base, int pitch, FrameState.Frame frame) {
        float[] p = frame.projection();
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        int behind = 0;
        for (int v = 0; v < 4; v++) {
            int at = base + v * pitch;
            float x = readFloat(vertices, at);
            float y = readFloat(vertices, at + 4);
            float z = readFloat(vertices, at + 8);
            float w = p[3] * x + p[7] * y + p[11] * z + p[15];
            if (w <= 0f) {
                behind++;
                continue;
            }
            float sx = (p[0] * x + p[4] * y + p[8] * z + p[12]) / w;
            float sy = (p[1] * x + p[5] * y + p[9] * z + p[13]) / w;
            minX = Math.min(minX, (sx * 0.5f + 0.5f) * frame.windowWidth());
            maxX = Math.max(maxX, (sx * 0.5f + 0.5f) * frame.windowWidth());
            minY = Math.min(minY, (1f - (sy * 0.5f + 0.5f)) * frame.windowHeight());
            maxY = Math.max(maxY, (1f - (sy * 0.5f + 0.5f)) * frame.windowHeight());
        }
        if (behind == 4) {
            return "all four vertices behind the camera";
        }
        return String.format("[%d, %d, %d, %d]%s", Math.round(minX), Math.round(minY),
                Math.round(maxX), Math.round(maxY), behind == 0 ? "" : " (" + behind + " behind)");
    }

    private static float readFloat(byte[] data, int at) {
        int bits = (data[at] & 0xFF) | (data[at + 1] & 0xFF) << 8
                | (data[at + 2] & 0xFF) << 16 | (data[at + 3] & 0xFF) << 24;
        return Float.intBitsToFloat(bits);
    }

    /** Writes the view-space position of a world-relative point. */
    private static void put(byte[] target, int offset, float[] m, float x, float y, float z) {
        putFloat(target, offset, m[0] * x + m[4] * y + m[8] * z + m[12]);
        putFloat(target, offset + 4, m[1] * x + m[5] * y + m[9] * z + m[13]);
        putFloat(target, offset + 8, m[2] * x + m[6] * y + m[10] * z + m[14]);
    }

    private static void putFloat(byte[] target, int offset, float value) {
        int bits = Float.floatToIntBits(value);
        target[offset] = (byte) bits;
        target[offset + 1] = (byte) (bits >>> 8);
        target[offset + 2] = (byte) (bits >>> 16);
        target[offset + 3] = (byte) (bits >>> 24);
    }

    @Override
    public void close() {
        pipeline.close();
        vs.close();
        fs.close();
        if (sun != null) {
            sun.close();
        }
        for (SdlGpuTexture texture : phases.values()) {
            texture.close();
        }
        phases.clear();
    }
}
