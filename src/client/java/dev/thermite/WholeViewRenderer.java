package dev.thermite;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.Window;

import dev.thermite.sdl.SdlGpuBuffer;
import dev.thermite.sdl.SdlGpuCommandBuffer;
import dev.thermite.sdl.SdlGpuDevice;
import dev.thermite.sdl.SdlGpuGraphicsPipeline;
import dev.thermite.sdl.SdlGpuOffscreenTarget;
import dev.thermite.sdl.SdlGpuPixels;
import dev.thermite.sdl.SdlGpuQuadIndex;
import dev.thermite.sdl.SdlGpuRenderPass;
import dev.thermite.sdl.SdlGpuSampler;
import dev.thermite.sdl.SdlGpuShader;
import dev.thermite.sdl.SdlGpuShaderCompiler;
import dev.thermite.sdl.SdlGpuTexture;
import dev.thermite.sdl.SdlGpuUpload;
import dev.thermite.sdl.SdlGpuVertexFormat;
import dev.thermite.sdl.SdlNative;
import dev.thermite.glsl.GlslPrep;
import dev.thermite.glsl.MinecraftShaderCorpus;

import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

import org.slf4j.Logger;

import java.io.File;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Draws the whole world with SDL_GPU and puts it on screen: render offscreen,
 * read the pixels back, upload them into a GL texture, and blit that over the
 * game's frame from the HUD, which runs after the world and before the vanilla
 * HUD elements.
 *
 * <p>This is the smallest step that makes Metal's world view visible in the live
 * game without claiming Minecraft's window. It is not the final architecture —
 * the final one owns the presentation — but it exercises every part a renderer
 * needs: the frame's section list, the game's camera, per-section geometry, depth,
 * and a full-screen composite.
 *
 * <p><b>The composite is checked, not assumed.</b> The offscreen frame is cleared
 * to magenta instead of black: vanilla's sky is never magenta, so if the game's
 * own framebuffer contains magenta in the shape of our image, then it is showing
 * pixels Metal produced. The grab happens from a client tick, which is the moment
 * the main render target holds the previous frame complete with its HUD pass; the
 * fraction of magenta is compared against the offscreen frame's own fraction, so
 * a stale or partly drawn overlay fails rather than passing on a single stray
 * pixel. The grabbed frame is written to {@code run/thermite-composited.png}.
 *
 * <p><b>One frame per HUD frame, synchronously.</b> Render, wait, read back,
 * upload, draw. The pipelined variant (submit this frame, drain the previous one)
 * is what the cube composite demo does, and it is worth having later; here the
 * simpler shape keeps buffer lifetimes trivial: every per-frame buffer is released
 * after the fence has signalled, so nothing is in flight when it is closed.
 *
 * <p>Gated by {@code -Dthermite.wholeView=true} ({@code -PthermiteWholeView}).
 */
final class WholeViewRenderer {

    static final String ENABLE_PROPERTY = "thermite.wholeView";

    /**
     * Offscreen size. Half the window's height: the blit scales it, the readback
     * is a quarter of the pixels, and the point is to see the world, not to ship
     * a resolution.
     */
    private static final int WIDTH = 854;
    private static final int HEIGHT = 480;

    /** The composite runs for this many frames and then reports and stops. */
    private static final int RUN_FRAMES = 150;

    /** Frames to keep drawing before asking for the framebuffer grab. */
    private static final int CAPTURE_FRAME = 30;

    /** Clear colour: magenta, which no vanilla sky is. */
    private static final SdlGpuRenderPass.SdlFColor CLEAR =
            new SdlGpuRenderPass.SdlFColor(1f, 0f, 1f, 1f);

    private static final int MARKER_RGB = 0xFF00FF;

    /** Minecraft's {@code BLOCK} format, the one section meshes are compiled in. */
    private static final SdlGpuVertexFormat.Layout LAYOUT = SdlGpuVertexFormat.Layout.of(
            new SdlGpuVertexFormat.Element("Position", SdlGpuVertexFormat.BufferType.FLOAT, 3),
            new SdlGpuVertexFormat.Element("Color", SdlGpuVertexFormat.BufferType.UBYTE, 4),
            new SdlGpuVertexFormat.Element("UV0", SdlGpuVertexFormat.BufferType.FLOAT, 2),
            new SdlGpuVertexFormat.Element("UV2", SdlGpuVertexFormat.BufferType.SHORT, 2),
            new SdlGpuVertexFormat.Element("Normal", SdlGpuVertexFormat.BufferType.BYTE, 3))
            .withPadding(1);

    private static final Identifier TEXTURE_ID =
            Identifier.fromNamespaceAndPath(ThermiteClient.MOD_ID, "sdl_world");

    private final Logger log;
    private boolean started;
    private boolean finished;
    private int frames;
    private long submitNanos;
    private long drainNanos;
    private int lastSections;
    private int lastNearPlane;
    private int lastCovered;

    private SdlGpuDevice device;
    private SdlGpuShaderCompiler compiler;
    private SdlGpuOffscreenTarget target;
    private SdlGpuShader vs;
    private SdlGpuShader fs;
    private SdlGpuGraphicsPipeline pipeline;
    private SdlGpuShaderCompiler.Compiled[] compiled;
    private SdlGpuTexture atlasTexture;
    private SdlGpuTexture lightmap;
    private SdlGpuSampler sampler;
    private DynamicTexture texture;
    private MemorySegment imagePixels;
    private int frameByteSize;
    private SdlGpuVertexFormat.Layout layout;

    private boolean capturePending;
    private int[] captureCounts;
    private BlockAtlas.Snapshot atlas;
    private boolean atlasRequested;
    private int atlasTicks;

    private WholeViewRenderer(Logger log) {
        this.log = log;
    }

    static boolean enabled() {
        return Boolean.parseBoolean(System.getProperty(ENABLE_PROPERTY, "false"));
    }

    static WholeViewRenderer arm(Logger log) {
        log.info("Thermite: whole view armed — {}x{} offscreen, composited over the world "
                + "for {} frames", WIDTH, HEIGHT, RUN_FRAMES);
        return new WholeViewRenderer(log);
    }

    /** One HUD frame: drain nothing, render, upload, blit. Never throws. */
    void renderHud(GuiGraphics graphics) {
        if (finished) {
            return;
        }
        try {
            if (!started) {
                if (!start()) {
                    return;
                }
            }
            FrameState.Frame frame = FrameState.latest();
            if (frame == null || frame.visible().isEmpty() || atlas == null) {
                return;   // not in a world yet, or the atlas has not been read
            }
            float[] pixels = renderFrame(frame, atlas);
            if (pixels == null) {
                return;
            }
            upload(pixels);
            lastCovered = countNonClear(pixels);
            drawOverlay(graphics);
            if (++frames == CAPTURE_FRAME) {
                capturePending = true;
            }
            if (frames >= RUN_FRAMES) {
                report();
                release();
                finished = true;
            }
        } catch (Throwable t) {
            log.warn("Thermite: whole view failed ({})", t.toString());
            log.warn("Thermite: whole view stack trace:", t);
            release();
            finished = true;
        }
    }

    /**
     * Client tick: reads the block atlas (its dump is asynchronous, so it is
     * requested on one tick and polled on later ones) and grabs the game's frame
     * once the composite has been on screen for a few frames.
     */
    void onClientTick() {
        if (!finished && atlas == null) {
            Minecraft minecraft = Minecraft.getInstance();
            atlasTicks++;
            try {
                if (!atlasRequested) {
                    if (BlockAtlas.requested()) {
                        atlasRequested = true;
                    } else {
                        BlockAtlas.request(minecraft);
                        return;
                    }
                }
                atlas = BlockAtlas.poll(minecraft);
            } catch (IllegalStateException early) {
                // The texture manager has not built the block atlas yet: ticks start
                // before the resource reload finishes. That is a "not yet", not a
                // failure, so retry; the timeout below catches a real one.
                if (atlasTicks > 1200) {
                    log.warn("Thermite: whole view — the block atlas never appeared ({})",
                            early.toString());
                    finished = true;
                }
            } catch (Throwable t) {
                log.warn("Thermite: whole view — atlas capture failed ({})", t.toString());
                finished = true;
            }
            return;
        }
        if (!capturePending) {
            return;
        }
        capturePending = false;
        try {
            RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
            Screenshot.takeScreenshot(main, this::analyseCapture);
        } catch (Throwable t) {
            log.warn("Thermite: whole view — framebuffer grab failed ({})", t.toString());
        }
    }

    private boolean start() throws Throwable {
        if (!(boolean) SdlNative.SDL_Init.invokeExact(SdlNative.SDL_INIT_VIDEO)) {
            log.warn("Thermite: whole view aborted — SDL_Init(VIDEO) failed: {}",
                    SdlNative.readError());
            finished = true;
            return false;
        }
        device = SdlGpuDevice.create();
        compiler = SdlGpuShaderCompiler.create();
        target = SdlGpuOffscreenTarget.create(device, WIDTH, HEIGHT);
        frameByteSize = target.byteSize();

        MinecraftShaderCorpus.Corpus corpus = MinecraftShaderCorpus.read(
                MinecraftShaderCorpus.locate());
        GlslPrep.Prepared prepared = GlslPrep.prepare(
                corpus.pairs().get("core/terrain").vertex(),
                corpus.pairs().get("core/terrain").fragment(), corpus.includes());
        SdlGpuShaderCompiler.Compiled vsCompiled = compiler.compileGlsl("core/terrain.vsh",
                prepared.vertex(), SdlGpuShaderCompiler.STAGE_VERTEX, "main");
        SdlGpuShaderCompiler.Compiled fsCompiled = compiler.compileGlsl("core/terrain.fsh",
                prepared.fragment(), SdlGpuShaderCompiler.STAGE_FRAGMENT, "main");
        compiled = new SdlGpuShaderCompiler.Compiled[] {vsCompiled, fsCompiled};
        vs = compiler.createShader(device, vsCompiled, vsCompiled.uniformBlocks().size());
        fs = compiler.createShader(device, fsCompiled, fsCompiled.uniformBlocks().size());
        pipeline = device.createGraphicsPipeline(SDL_GPU_PRIMITIVETYPE_TRIANGLELIST,
                target.format(), device.preferredDepthStencilFormat(),
                LAYOUT.toVertexInput(vsCompiled.reflection().inputs()), vs, fs,
                SDL_GPU_CULLMODE_NONE);
        layout = LAYOUT;

        atlasTexture = device.createTexture(SDL_GPU_TEXTURETYPE_2D,
                SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM, SDL_GPU_TEXTUREUSAGE_SAMPLER,
                atlas.width(), atlas.height(), 1, 1, SDL_GPU_SAMPLECOUNT_1);
        lightmap = device.createTexture(SDL_GPU_TEXTURETYPE_2D,
                SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM, SDL_GPU_TEXTUREUSAGE_SAMPLER,
                16, 16, 1, 1, SDL_GPU_SAMPLECOUNT_1);
        sampler = device.createSampler(SDL_GPU_FILTER_NEAREST, SDL_GPU_FILTER_NEAREST,
                SDL_GPU_SAMPLERMIPMAPMODE_NEAREST, SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE, false, false);
        SdlGpuUpload.rgba8Texture(device, atlasTexture, atlas.rgba(), atlas.width(),
                atlas.height(), "whole view atlas");
        byte[] white = new byte[16 * 16 * 4];
        java.util.Arrays.fill(white, (byte) 255);
        SdlGpuUpload.rgba8Texture(device, lightmap, white, 16, 16, "whole view lightmap");

        NativeImage image = new NativeImage(NativeImage.Format.RGBA, WIDTH, HEIGHT, false);
        imagePixels = MemorySegment.ofAddress(image.getPointer()).reinterpret(frameByteSize);
        texture = new DynamicTexture(() -> "thermite sdl world", image);
        Minecraft.getInstance().getTextureManager().register(TEXTURE_ID, texture);

        started = true;
        log.info("Thermite: whole view started — device={} target={} {}x{}, texture={}",
                device.driver(), SdlGpuOffscreenTarget.formatName(target.format()), WIDTH,
                HEIGHT, TEXTURE_ID);
        return true;
    }

    /** Renders the frame and returns its RGBA pixels, or null when nothing is visible. */
    private float[] renderFrame(FrameState.Frame frame, BlockAtlas.Snapshot atlas)
            throws Throwable {
        List<SectionMeshCapture.Captured> drawn = new ArrayList<>();
        List<FrameState.Origin> origins = new ArrayList<>();
        int nearPlane = 0;
        for (FrameState.Origin origin : frame.visible()) {
            SectionMeshCapture.Captured mesh = SectionMeshCapture.mesh(origin.x(), origin.y(),
                    origin.z(), "SOLID");
            if (mesh == null || mesh.vertexCount() <= 0 || !mesh.mode().equals("QUADS")) {
                continue;
            }
            if (mesh.vertexCount() % 4 != 0) {
                continue;
            }
            if (nearestCornerClipW(origin, frame) < 1f) {
                nearPlane++;
            }
            drawn.add(mesh);
            origins.add(origin);
        }
        lastSections = drawn.size();
        lastNearPlane = nearPlane;
        if (drawn.isEmpty()) {
            return null;
        }

        int vertexBytes = 0;
        int indexCount = 0;
        for (SectionMeshCapture.Captured mesh : drawn) {
            vertexBytes += mesh.vertices().length;
            indexCount += mesh.vertexCount() / 4 * 6;
        }
        byte[] vertices = new byte[vertexBytes];
        short[] indices = new short[indexCount];
        int[] vertexStart = new int[drawn.size()];
        int[] firstIndex = new int[drawn.size()];
        int[] indexLength = new int[drawn.size()];
        int vertexCursor = 0;
        int indexCursor = 0;
        for (int i = 0; i < drawn.size(); i++) {
            // Origin-baked vertices, so the shader needs one camera offset for the
            // entire frame rather than a uniform per section (SDL_GPU takes four pushes
            // per slot).
            byte[] baked = SectionMeshCapture.baked(drawn.get(i));
            System.arraycopy(baked, 0, vertices, vertexCursor, baked.length);
            short[] sectionIndices = SdlGpuQuadIndex.expand(drawn.get(i).vertexCount());
            System.arraycopy(sectionIndices, 0, indices, indexCursor, sectionIndices.length);
            vertexStart[i] = vertexCursor / layout.pitch();
            firstIndex[i] = indexCursor;
            indexLength[i] = sectionIndices.length;
            vertexCursor += baked.length;
            indexCursor += sectionIndices.length;
        }

        SdlGpuBuffer vertexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_VERTEX,
                vertices.length);
        SdlGpuBuffer indexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_INDEX,
                indices.length * Short.BYTES);
        try {
            SdlGpuUpload.bytes(device, vertexBuffer, vertices, "whole view vertices");
            SdlGpuUpload.shorts(device, indexBuffer, indices, "whole view indices");
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment pixels = arena.allocate(frameByteSize);
                long t0 = System.nanoTime();
                target.renderToRgba(CLEAR, (pass, width, height) -> {
                    SdlGpuCommandBuffer cmdbuf = pass.commandBuffer();
                    try (Arena tmp = Arena.ofConfined()) {
                        CameraGlobals globals = new CameraGlobals(0, 0, 0,
                                (float) -frame.cameraX(), (float) -frame.cameraY(),
                                (float) -frame.cameraZ());
                        for (int stage = 0; stage < compiled.length; stage++) {
                            for (int slot = 0; slot < compiled[stage].uniformBlocks().size();
                                    slot++) {
                                MemorySegment data = blockData(tmp,
                                        compiled[stage].uniformBlocks().get(slot), frame,
                                        globals, atlas);
                                if (stage == 0) {
                                    cmdbuf.pushVertexUniformData(slot, data,
                                            (int) data.byteSize());
                                } else {
                                    cmdbuf.pushFragmentUniformData(slot, data,
                                            (int) data.byteSize());
                                }
                            }
                        }
                    }
                    pass.bindGraphicsPipeline(pipeline.handle());
                    pass.bindVertexBuffers(0, vertexBuffer);
                    pass.bindIndexBuffer(indexBuffer, 0, SDL_GPU_INDEXELEMENTSIZE_16BIT);
                    pass.bindVertexSamplers(0, lightmap, sampler);
                    pass.bindFragmentSamplers(0, atlasTexture, sampler);
                    for (int i = 0; i < drawn.size(); i++) {
                        pass.drawIndexedPrimitives(indexLength[i], 1, firstIndex[i],
                                vertexStart[i], 0);
                    }
                }, pixels);
                submitNanos += System.nanoTime() - t0;
                return toFloats(pixels);
            }
        } finally {
            // renderToRgba waits on the frame's fence, so both buffers are idle here.
            vertexBuffer.close();
            indexBuffer.close();
        }
    }

    /** Width of the magenta frame painted round the image so the composite is visible. */
    private static final int BORDER = 24;

    private void upload(float[] pixels) {
        long t0 = System.nanoTime();
        // A border the shader never draws: if it shows up in the game's frame, then the
        // frame's pixels travelled Metal -> CPU -> GL -> window. Relying on holes in the
        // terrain would be a weaker test, because a repair can fill them.
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                if (x >= BORDER && x < WIDTH - BORDER && y >= BORDER && y < HEIGHT - BORDER) {
                    continue;
                }
                int i = (y * WIDTH + x) * 3;
                pixels[i] = 255f;
                pixels[i + 1] = 0f;
                pixels[i + 2] = 255f;
            }
        }
        for (int i = 0; i < WIDTH * HEIGHT; i++) {
            imagePixels.set(ValueLayout.JAVA_BYTE, i * 4L, (byte) pixels[i * 3]);
            imagePixels.set(ValueLayout.JAVA_BYTE, i * 4L + 1, (byte) pixels[i * 3 + 1]);
            imagePixels.set(ValueLayout.JAVA_BYTE, i * 4L + 2, (byte) pixels[i * 3 + 2]);
            imagePixels.set(ValueLayout.JAVA_BYTE, i * 4L + 3, (byte) 255);
        }
        texture.upload();
        drainNanos += System.nanoTime() - t0;
    }

    private void drawOverlay(GuiGraphics graphics) {
        if (frames < 3) {
            log.info("Thermite: whole view — blit into {}x{} gui units at frame {}",
                    graphics.guiWidth(), graphics.guiHeight(), frames);
        }
        graphics.blit(RenderPipelines.GUI_TEXTURED, TEXTURE_ID, 0, 0, 0f, 0f,
                graphics.guiWidth(), graphics.guiHeight(), WIDTH, HEIGHT);
        if (frames % 30 == 0) {
            int error = org.lwjgl.opengl.GL11.glGetError();
            log.info("Thermite: whole view — frame {} blit done, glGetError={}", frames,
                    error);
        }
    }

    /** Looks at the game's own frame: is our image in it? */
    private void analyseCapture(NativeImage image) {
        try {
            Window window = Minecraft.getInstance().getWindow();
            int guiScale = window.getGuiScale();
            int imageWidth = image.getWidth();
            int imageHeight = image.getHeight();
            int guiWidth = window.getGuiScaledWidth();
            int guiHeight = window.getGuiScaledHeight();
            MemorySegment pixels = MemorySegment.ofAddress(image.getPointer())
                    .reinterpret((long) imageWidth * imageHeight * 4);
            int x0 = 0;
            int y0 = 0;
            int x1 = Math.min(imageWidth, guiWidth * guiScale);
            int y1 = Math.min(imageHeight, guiHeight * guiScale);
            int total = 0;
            int magenta = 0;
            int distinct = 0;
            java.util.Set<Integer> colours = new java.util.HashSet<>();
            for (int y = y0; y < y1; y += 3) {
                for (int x = x0; x < x1; x += 3) {
                    long offset = ((long) y * imageWidth + x) * 4;
                    int r = pixels.get(ValueLayout.JAVA_BYTE, offset) & 0xFF;
                    int g = pixels.get(ValueLayout.JAVA_BYTE, offset + 1) & 0xFF;
                    int b = pixels.get(ValueLayout.JAVA_BYTE, offset + 2) & 0xFF;
                    total++;
                    if (r > 200 && g < 60 && b > 200) {
                        magenta++;
                    }
                    if (colours.size() < 4096) {
                        colours.add((r << 16) | (g << 8) | b);
                    }
                }
            }
            distinct = colours.size();
            captureCounts = new int[] {total, magenta, distinct};
            File file = new File(Minecraft.getInstance().gameDirectory,
                    "thermite-composited.png");
            image.writeToFile(file);
            log.info("Thermite: whole view — game frame {}x{} (gui scale {}), sampled {} px: "
                            + "{} magenta ({}%), {} distinct colours; written to {}",
                    imageWidth, imageHeight, guiScale, total, magenta,
                    total == 0 ? 0 : Math.round(100f * magenta / total), distinct,
                    file.getAbsolutePath());
            int expected = (int) Math.round(total * borderFraction());
            if (magenta < expected / 2) {
                log.error("Thermite: whole composite FAILED — the game's frame has {} magenta "
                                + "samples, expected about {} from the {} px border in the "
                                + "offscreen frame", magenta, expected, BORDER);
            } else if (distinct < 50) {
                log.error("Thermite: whole composite FAILED — the game's frame has only {} "
                        + "distinct colours, so the blit is drawing a flat image", distinct);
            } else {
                log.info("Thermite: whole composite PASSED — Metal's frame is in the game's "
                        + "window");
            }
        } catch (Throwable t) {
            log.warn("Thermite: whole view — capture analysis failed ({})", t.toString());
        }
    }

    private void report() {
        int magenta = countClear();
        log.info("Thermite: whole view — {} frames, {} sections last frame ({} near plane), "
                        + "{} px covered ({}%), {} px magenta; submit {} ms, upload {} ms "
                        + "per frame",
                frames, lastSections, lastNearPlane, lastCovered,
                Math.round(100f * lastCovered / (WIDTH * (long) HEIGHT)),
                WIDTH * (long) HEIGHT - lastCovered,
                frames == 0 ? 0 : Math.round(submitNanos / 1_000_000.0 / frames),
                frames == 0 ? 0 : Math.round(drainNanos / 1_000_000.0 / frames));
        if (captureCounts == null) {
            log.warn("Thermite: whole composite FAILED — no framebuffer grab happened");
        }
    }

    /** Fraction of the image the magenta border occupies. */
    private static float borderFraction() {
        float total = (float) WIDTH * HEIGHT;
        return 1f - (float) (WIDTH - 2 * BORDER) * (HEIGHT - 2 * BORDER) / total;
    }

    private int countNonClear(float[] pixels) {
        int covered = 0;
        for (int i = 0; i < pixels.length; i += 3) {
            if (pixels[i] > 24 || pixels[i + 1] > 24 || pixels[i + 2] > 24) {
                covered++;
            }
        }
        return covered;
    }

    private int countClear() {
        return WIDTH * HEIGHT - lastCovered;
    }

    private void release() {
        if (texture != null) {
            // release() closes the DynamicTexture, which closes its NativeImage, so
            // imagePixels dangles afterwards and must be dropped with it.
            try {
                Minecraft.getInstance().getTextureManager().release(TEXTURE_ID);
            } catch (Throwable t) {
                log.warn("Thermite: whole view — releasing {} failed ({})", TEXTURE_ID,
                        t.toString());
            }
            texture = null;
            imagePixels = null;
        }
        closeQuietly(pipeline);
        closeQuietly(vs);
        closeQuietly(fs);
        closeQuietly(sampler);
        closeQuietly(atlasTexture);
        closeQuietly(lightmap);
        closeQuietly(target);
        closeQuietly(compiler);
        closeQuietly(device);
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Throwable ignored) {
            // Shutting down; a close failure has nowhere to go.
        }
    }

    /** What {@code Globals} and the rest need: camera at the origin, offset baked in. */
    private record CameraGlobals(int blockX, int blockY, int blockZ,
                                 float offsetX, float offsetY, float offsetZ) {}

    private static MemorySegment blockData(Arena arena, String block, FrameState.Frame frame,
                                           CameraGlobals globals, BlockAtlas.Snapshot atlas) {
        switch (block) {
            case "ChunkSection" -> {
                MemorySegment data = arena.allocate(96);
                writeMatrix(data, 0, frame.view());
                data.set(ValueLayout.JAVA_FLOAT, 64, 1f);           // ChunkVisibility
                data.set(ValueLayout.JAVA_INT, 72, atlas.width());  // TextureSize
                data.set(ValueLayout.JAVA_INT, 76, atlas.height());
                data.set(ValueLayout.JAVA_INT, 80, 0);              // ChunkPosition
                data.set(ValueLayout.JAVA_INT, 84, 0);
                data.set(ValueLayout.JAVA_INT, 88, 0);
                return data;
            }
            case "Globals" -> {
                MemorySegment data = arena.allocate(64);
                data.set(ValueLayout.JAVA_INT, 0, globals.blockX());
                data.set(ValueLayout.JAVA_INT, 4, globals.blockY());
                data.set(ValueLayout.JAVA_INT, 8, globals.blockZ());
                data.set(ValueLayout.JAVA_FLOAT, 16, globals.offsetX());
                data.set(ValueLayout.JAVA_FLOAT, 20, globals.offsetY());
                data.set(ValueLayout.JAVA_FLOAT, 24, globals.offsetZ());
                data.set(ValueLayout.JAVA_FLOAT, 32, frame.windowWidth());
                data.set(ValueLayout.JAVA_FLOAT, 36, frame.windowHeight());
                data.set(ValueLayout.JAVA_FLOAT, 40, 1f);   // GlintAlpha
                data.set(ValueLayout.JAVA_FLOAT, 44, 0f);   // GameTime
                data.set(ValueLayout.JAVA_INT, 48, 0);      // MenuBlurRadius
                data.set(ValueLayout.JAVA_INT, 52, 0);      // UseRgss
                return data;
            }
            case "Projection" -> {
                MemorySegment data = arena.allocate(64);
                writeMatrix(data, 0, frame.projection());
                return data;
            }
            case "Fog" -> {
                MemorySegment data = arena.allocate(48);
                data.set(ValueLayout.JAVA_FLOAT, 0, 0f);    // FogColor alpha 0: no fog
                data.set(ValueLayout.JAVA_FLOAT, 4, 0f);
                data.set(ValueLayout.JAVA_FLOAT, 8, 0f);
                data.set(ValueLayout.JAVA_FLOAT, 12, 0f);
                return data;
            }
            case "DynamicTransforms" -> {
                MemorySegment data = arena.allocate(160);
                writeMatrix(data, 0, IDENTITY);
                data.set(ValueLayout.JAVA_FLOAT, 64, 1f);
                data.set(ValueLayout.JAVA_FLOAT, 68, 1f);
                data.set(ValueLayout.JAVA_FLOAT, 72, 1f);
                data.set(ValueLayout.JAVA_FLOAT, 76, 1f);
                writeMatrix(data, 96, IDENTITY);
                return data;
            }
            default -> throw new IllegalStateException("no uniform data for block " + block);
        }
    }

    private static final float[] IDENTITY = {1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f};

    private static void writeMatrix(MemorySegment dst, long offset, float[] m) {
        for (int i = 0; i < 16; i++) {
            dst.set(ValueLayout.JAVA_FLOAT, offset + (long) i * Float.BYTES, m[i]);
        }
    }

    private static float[] toFloats(MemorySegment pixels) {
        float[] out = new float[WIDTH * HEIGHT * 3];
        for (int i = 0; i < WIDTH * HEIGHT; i++) {
            out[i * 3] = pixels.get(ValueLayout.JAVA_BYTE, i * 4L) & 0xFF;
            out[i * 3 + 1] = pixels.get(ValueLayout.JAVA_BYTE, i * 4L + 1) & 0xFF;
            out[i * 3 + 2] = pixels.get(ValueLayout.JAVA_BYTE, i * 4L + 2) & 0xFF;
        }
        return out;
    }

    private static float nearestCornerClipW(FrameState.Origin origin, FrameState.Frame frame) {
        float[] viewProjection = multiply(frame.projection(), frame.view());
        float min = Float.MAX_VALUE;
        for (int corner = 0; corner < 8; corner++) {
            float x = (float) (origin.x() + ((corner & 1) == 0 ? 0 : 16) - frame.cameraX());
            float y = (float) (origin.y() + ((corner & 2) == 0 ? 0 : 16) - frame.cameraY());
            float z = (float) (origin.z() + ((corner & 4) == 0 ? 0 : 16) - frame.cameraZ());
            float clipW = viewProjection[3] * x + viewProjection[7] * y
                    + viewProjection[11] * z + viewProjection[15];
            min = Math.min(min, clipW);
        }
        return min;
    }

    private static float[] multiply(float[] a, float[] b) {
        float[] out = new float[16];
        for (int col = 0; col < 4; col++) {
            for (int row = 0; row < 4; row++) {
                float sum = 0;
                for (int k = 0; k < 4; k++) {
                    sum += a[k * 4 + row] * b[col * 4 + k];
                }
                out[col * 4 + row] = sum;
            }
        }
        return out;
    }
}
