package dev.thermite;

import com.mojang.blaze3d.platform.NativeImage;

import dev.thermite.glsl.GlslPrep;
import dev.thermite.glsl.MinecraftShaderCorpus;
import dev.thermite.sdl.SdlGpuBuffer;
import dev.thermite.sdl.SdlGpuDevice;
import dev.thermite.sdl.SdlGpuFrameUploads;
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
     * A shader of this layer's own, with no uniform blocks at all.
     *
     * <p>Vanilla's {@code core/position_tex_color} needs {@code Projection} and
     * {@code DynamicTransforms} pushed per draw, and only four pushes per slot take effect in one
     * command buffer: drawing the sun first - which is vanilla's order, and the one that keeps a
     * cloud from taking the sun's light - spent one of them before the terrain, and the clouds came
     * out drawn with the sun's matrices, as pale slabs across the frame.
     *
     * <p>So the projection is applied here instead, on the CPU: the quad's four corners go in as
     * clip coordinates divided by w, and the shader's whole vertex stage is
     * {@code gl_Position = vec4(Position, 1.0)}. A sky sprite is a flat quad at one distance, so
     * there is nothing for an interpolated perspective divide to get right that this does not, and
     * the layer now costs no pushes at all.
     */
    private static final String VERTEX_GLSL = """
            #version 450 core
            layout(location = 0) in vec3 Position;
            layout(location = 1) in vec2 UV0;
            layout(location = 2) in vec4 Color;
            layout(location = 0) out vec2 texCoord;
            layout(location = 1) out vec4 spriteColour;
            void main() {
                gl_Position = vec4(Position, 1.0);
                texCoord = UV0;
                spriteColour = Color;
            }
            """;

    private static final String FRAGMENT_GLSL = """
            #version 450 core
            layout(location = 0) in vec2 texCoord;
            layout(location = 1) in vec4 spriteColour;
            layout(location = 0) out vec4 fragColor;
            uniform sampler2D Sampler0;
            void main() {
                fragColor = texture(Sampler0, texCoord) * spriteColour;
            }
            """;

    /** Position (clip/NDC), UV0, Color: 24 bytes, and no UV2 because nothing samples the lightmap. */
    /** The sun and the moon: two quads, eight vertices, twelve indices. */
    private static final int MAX_QUADS = 2;

    /** Both quads' indices: {@code (0,1,2, 2,3,0)} twice, the second quad's absolute. */
    private static final short[] INDICES = {0, 1, 2, 2, 3, 0, 4, 5, 6, 6, 7, 4};

    private static final SdlGpuVertexFormat.Layout LAYOUT = SdlGpuVertexFormat.Layout.of(
            new SdlGpuVertexFormat.Element("Position", SdlGpuVertexFormat.BufferType.FLOAT, 3),
            new SdlGpuVertexFormat.Element("UV0", SdlGpuVertexFormat.BufferType.FLOAT, 2),
            new SdlGpuVertexFormat.Element("Color", SdlGpuVertexFormat.BufferType.UBYTE, 4));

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
    /**
     * The sun and moon's vertices and indices, held across frames.
     *
     * <p>The four corners are camera-relative, so the vertices change every frame and the copy
     * does not; the indices never change. Creating two buffers and submitting two command
     * buffers per frame for twenty-four bytes of indices was the shape of the whole layer's
     * cost: measured at 0.23 ms of a 1.6 ms frame. The indices are uploaded once, both quads'
     * worth, and a one-quad frame simply draws the first six.
     */
    private final SdlGpuBuffer quadVertices;
    private final SdlGpuBuffer quadIndices;
    /**
     * The vertices the GPU already has, so a frame that does not move them copies nothing.
     *
     * <p>The quads are camera-relative in position and world-anchored in direction: standing
     * still leaves them byte for byte identical, and the sun moves 0.001 rad over a whole run.
     * Re-copying twenty-four bytes a frame is not the cost - paying a submission for it is,
     * and a submission that carries nothing is the one thing that must not happen.
     */
    private byte[] uploadedVertices = new byte[0];
    private int drawnFrames;

    private SkyLayer(Logger log, SdlGpuDevice device, SdlGpuShader vs, SdlGpuShader fs,
                     SdlGpuShaderCompiler.Compiled[] compiled, SdlGpuGraphicsPipeline pipeline,
                     SdlGpuTexture sun, SdlGpuTexture moon, SdlGpuSampler sampler,
                     SdlGpuTexture lightmap, SdlGpuBuffer quadVertices,
                     SdlGpuBuffer quadIndices) {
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
        this.quadVertices = quadVertices;
        this.quadIndices = quadIndices;
    }

    static SkyLayer create(Logger log, SdlGpuDevice device, SdlGpuShaderCompiler compiler,
                           SdlGpuSampler sampler, SdlGpuTexture lightmap, int colourFormat,
                           int depthFormat)
            throws Throwable {
        SdlGpuShaderCompiler.Compiled vsCompiled = compiler.compileGlsl("thermite_sky_sprite.vsh",
                VERTEX_GLSL, SdlGpuShaderCompiler.STAGE_VERTEX, "main");
        SdlGpuShaderCompiler.Compiled fsCompiled = compiler.compileGlsl("thermite_sky_sprite.fsh",
                FRAGMENT_GLSL, SdlGpuShaderCompiler.STAGE_FRAGMENT, "main");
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
                    // Depth tested, not written, and drawn after the clouds: a cloud writes no
                    // depth, so the sun is not painted out by one, while the terrain does, so a
                    // hill still hides the sun. The white *square* that used to appear when a
                    // cloud touched the sun was not blending at all - it was the mip chain, six
                    // levels of a 32x32 disc averaging to one texel (see the texture load).
                    /* depthWrite= */ false, /* depthTest= */ true);
            sun = load(device, log, "textures/environment/celestial/sun.png");
            moon = null;   // the phase's own sprite is chosen at draw time
        } catch (Throwable t) {
            vs.close();
            fs.close();
            throw t;
        }
        log.info("Thermite: sky layer ready — own shader pair, blocks vertex={} fragment={}, "
                        + "samplers {}, no uniform pushes", vsCompiled.uniformBlocks(),
                fsCompiled.uniformBlocks(), fsCompiled.samplers());
        SdlGpuBuffer quadVertices = null;
        SdlGpuBuffer quadIndices = null;
        try {
            quadVertices = device.createBuffer(SDL_GPU_BUFFERUSAGE_VERTEX,
                    MAX_QUADS * 4 * LAYOUT.pitch());
            quadIndices = device.createBuffer(SDL_GPU_BUFFERUSAGE_INDEX,
                    MAX_QUADS * 6 * Short.BYTES);
            // Both quads' indices, once: (0,1,2, 2,3,0) twice. The second quad's are absolute, so
            // the second draw adds no vertex offset.
            SdlGpuUpload.shorts(device, quadIndices, INDICES, "sky indices (once)");
            var cmdbuf = device.acquireCommandBuffer();
            var fence = cmdbuf.submitAndAcquireFence();
            try {
                cmdbuf.waitForFence(fence);
            } finally {
                SDL_ReleaseGPUFence.invokeExact(device.handle(), fence);
            }
        } catch (Throwable t) {
            if (quadVertices != null) {
                quadVertices.close();
            }
            if (quadIndices != null) {
                quadIndices.close();
            }
            pipeline.close();
            vs.close();
            fs.close();
            throw t;
        }
        return new SkyLayer(log, device, vs, fs,
                new SdlGpuShaderCompiler.Compiled[] {vsCompiled, fsCompiled}, pipeline, sun, moon,
                sampler, lightmap, quadVertices, quadIndices);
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
                // The full chain, down to 1x1. A sprite magnified across a 30-block quad aliases
                // badly at level 0 whatever the sampler does - the glow's rings are a couple of
                // texels wide and become hard terraces that meet the quad's edge - and `levels = 1`
                // is not "fewer mips", it is "unmipped". The first version of this asked for a
                // chain, wrote one level, and never generated the rest, which is the state a
                // white square comes from: levels 1..5 uninitialised, and a sampler free to pick
                // one of them.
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
                // What is actually uploaded, as a PNG, next to the sprite the game gave us: if the
                // two agree the texture is not the square's cause and the sampling is, and if they
                // do not it is a conversion - which was the first thing to rule out.
                dump(device, log, rgba, image.getWidth(), image.getHeight(),
                        "thermite-celestial-" + id.getPath().substring(
                                id.getPath().lastIndexOf('/') + 1) + "-upload.png");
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


    /** Writes tight RGBA bytes as a PNG, so what was uploaded can be looked at. */
    private static void dump(SdlGpuDevice device, Logger log, byte[] rgba, int width, int height,
                             String name) {
        try {
            NativeImage out = new NativeImage(NativeImage.Format.RGBA, width, height, false);
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int at = (y * width + x) * 4;
                    int r = rgba[at] & 0xFF;
                    int g = rgba[at + 1] & 0xFF;
                    int b = rgba[at + 2] & 0xFF;
                    int a = rgba[at + 3] & 0xFF;
                    // NativeImage packs ABGR, the same way getPixel returns it.
                    out.setPixel(x, y, (a << 24) | (b << 16) | (g << 8) | r);
                }
            }
            java.nio.file.Path path = Minecraft.getInstance().gameDirectory.toPath()
                    .resolve(name).toAbsolutePath();
            out.writeToFile(path.toFile());
            out.close();
            log.info("Thermite: sky sprite upload written to {}", path);
        } catch (Throwable t) {
            log.warn("Thermite: sky sprite upload dump failed ({})", String.valueOf(t));
        }
    }

    /** Draws the sun and moon for this frame, after the clouds and before the weather. */
    void draw(SdlGpuRenderPass pass, FrameState.Frame frame, BlockAtlas.Snapshot atlas)
            throws Throwable {
        draw(pass, frame, atlas, null);
    }

    /**
     * As above, staging this frame's vertices into {@code uploads} when it is not null.
     *
     * <p>The photographed frame passes null: it is recorded once, into a command buffer of its
     * own, and a buffer per frame is simpler than a frame's worth of queued copies there.
     */
    void draw(SdlGpuRenderPass pass, FrameState.Frame frame, BlockAtlas.Snapshot atlas,
              SdlGpuFrameUploads uploads) throws Throwable {
        SkyRenderState sky = SkyCapture.latest();
        if (sky == null || sun == null) {
            return;
        }
        SdlGpuTexture moonTexture = sky.moonPhase == null ? null : moonTexture(sky.moonPhase.name());

        int pitch = LAYOUT.pitch();
        byte[] vertices = new byte[2 * 4 * pitch];
        // `quad` writes nothing and returns the offset it was given when the body is behind the
        // eye, so the count of quads actually written is not the count of bodies asked for. It
        // used to be assumed: with the sun behind the camera and the moon up, the first quad
        // wrote nothing, the buffer length was 0, and `createBuffer` refused it - which threw out
        // of the frame loop and stopped the window for the rest of that run.
        int written = 0;
        int quads = 0;
        int afterSun = quad(vertices, written, frame, sky.sunAngle, 30f, 100f);
        if (afterSun > written) {
            written = afterSun;
            quads++;
        }
        if (moonTexture != null) {
            int afterMoon = quad(vertices, written, frame, sky.moonAngle, 20f, 100f);
            if (afterMoon > written) {
                written = afterMoon;
                quads++;
            }
        }
        // Where the two quads land, in screen pixels. "The sky layer draws nothing" and "the
        // sky layer draws the moon behind the camera" produce the same picture and are
        // different bugs; this tells them apart from the log rather than from a guess. It is
        // logged before the early return below, because a frame with nothing in the sky is a
        // state worth being able to see rather than a silence.
        if (drawnFrames % 120 == 0) {
            log.info("Thermite: sky layer — sun {} moon {}, {} of 2 quads written, "
                            + "angle sun={} moon={}",
                    box(vertices, 0, pitch, frame), moonTexture == null ? "none (no phase)"
                            : box(vertices, 4 * pitch, pitch, frame), quads, sky.sunAngle,
                    sky.moonAngle);
        }
        if (quads == 0) {
            return;
        }
        int indexCount = quads == 2 ? 12 : 6;
        SdlGpuBuffer vertexBuffer;
        SdlGpuBuffer indexBuffer;
        boolean created;
        if (uploads == null) {
            vertexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_VERTEX, written);
            indexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_INDEX,
                    indexCount * Short.BYTES);
            SdlGpuUpload.bytes(device, vertexBuffer, 0, vertices, 0, written, "sky vertices");
            SdlGpuUpload.shorts(device, indexBuffer,
                    java.util.Arrays.copyOf(INDICES, indexCount), "sky indices");
            created = true;
        } else {
            if (written != uploadedVertices.length
                    || !java.util.Arrays.equals(uploadedVertices, 0, written, vertices, 0, written)) {
                uploadedVertices = java.util.Arrays.copyOf(vertices, written);
                uploads.buffer(quadVertices, 0, vertices, 0, written, "sky vertices");
            }
            vertexBuffer = quadVertices;
            indexBuffer = quadIndices;
            created = false;
        }
        try {
            // No uniform push at all: the vertices are already in clip space and the shader has no
            // blocks to fill. That is what lets this layer be drawn first, where vanilla draws the
            // sky, without spending one of the four pushes the terrain and the clouds need.
            pass.bindGraphicsPipeline(pipeline.handle());
            pass.bindVertexBuffers(0, vertexBuffer, 0);
            pass.bindIndexBuffer(indexBuffer, 0, SDL_GPU_INDEXELEMENTSIZE_16BIT);
            pass.bindFragmentSamplers(0, sun, sampler);
            pass.drawIndexedPrimitives(6, 1, 0, 0, 0);
            if (quads == 2) {
                pass.bindFragmentSamplers(0, moonTexture, sampler);
                // The indices are absolute already (4, 5, 6, 6, 7, 4 for the second quad), so
                // the draw must not add a vertex offset on top: doing both read past the end
                // of the buffer and drew whatever was behind it, which is what the spikes were.
                pass.drawIndexedPrimitives(6, 1, 6, 0, 0);
            }
            drawnFrames++;
        } finally {
            if (created) {
                vertexBuffer.close();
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
            // View space, then the frame's own projection, then the divide - the shader adds no
            // matrix, so what is written is what the rasteriser sees.
            float vx = m[0] * rx + m[4] * ry + m[8] * rz2;
            float vy = m[1] * rx + m[5] * ry + m[9] * rz2;
            float vz = m[2] * rx + m[6] * ry + m[10] * rz2;
            float[] p = frame.projection();
            float cx = p[0] * vx + p[4] * vy + p[8] * vz + p[12];
            float cy = p[1] * vx + p[5] * vy + p[9] * vz + p[13];
            float cz = p[2] * vx + p[6] * vy + p[10] * vz + p[14];
            float cw = p[3] * vx + p[7] * vy + p[11] * vz + p[15];
            if (cw <= 1e-5f) {
                return offset;   // behind the eye: draw no quad this frame
            }
            putDirect(vertices, at, cx / cw, cy / cw, cz / cw);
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

    /** Writes a position that is already in clip space divided by w. */
    private static void putDirect(byte[] target, int at, float x, float y, float z) {
        putFloat(target, at, x);
        putFloat(target, at + 4, y);
        putFloat(target, at + 8, z);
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
        quadVertices.close();
        quadIndices.close();
        if (sun != null) {
            sun.close();
        }
        for (SdlGpuTexture texture : phases.values()) {
            texture.close();
        }
        phases.clear();
    }
}
