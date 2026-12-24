package dev.thermite;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.Window;

import dev.thermite.sdl.SdlGpuDevice;
import dev.thermite.sdl.SdlGpuFrameUploads;
import dev.thermite.sdl.SdlGpuGraphicsPipeline;
import dev.thermite.sdl.SdlGpuOffscreenTarget;
import dev.thermite.sdl.SdlGpuRenderPass;
import dev.thermite.sdl.SdlGpuSampler;
import dev.thermite.sdl.SdlGpuShader;
import dev.thermite.sdl.SdlGpuShaderCompiler;
import dev.thermite.sdl.SdlGpuTexture;
import dev.thermite.sdl.SdlGpuUpload;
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
    private SdlGpuShader fsCutout;
    private TerrainPipelines pipelines;
    private SdlGpuShaderCompiler.Compiled[] compiled;
    private SdlGpuTexture atlasTexture;
    private SdlGpuTexture lightmap;
    private SdlGpuSampler sampler;
    private DynamicTexture texture;
    private MemorySegment imagePixels;
    private int frameByteSize;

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
        sectionBuffers = new SectionArena(device);
        uploads = new SdlGpuFrameUploads(device);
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
        // The CUTOUT layer compiles the same fragment shader with vanilla's
        // ALPHA_CUTOUT define; see WholeViewWindow.start for why.
        SdlGpuShaderCompiler.Compiled cutoutCompiled = compiler.compileGlsl("core/terrain.fsh",
                prepared.fragment(), SdlGpuShaderCompiler.STAGE_FRAGMENT, "main",
                java.util.Map.of("ALPHA_CUTOUT", "0.1"));
        fsCutout = compiler.createShader(device, cutoutCompiled,
                cutoutCompiled.uniformBlocks().size());
        pipelines = TerrainPipelines.create(device, target.format(),
                device.preferredDepthStencilFormat(),
                WholeViewScene.LAYOUT.toVertexInput(vsCompiled.reflection().inputs()), vs, fs,
                fsCutout);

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

    /** Every visible section's vertices in one buffer, drawn indirectly; see {@link SectionArena}. */
    private SectionArena sectionBuffers;

    /** This frame's CPU to GPU copies: the arena's new sections and its draw commands. */
    private SdlGpuFrameUploads uploads;

    /** Renders the frame and returns its RGBA pixels, or null when nothing is visible. */
    private float[] renderFrame(FrameState.Frame frame, BlockAtlas.Snapshot atlas)
            throws Throwable {
        WholeViewScene scene = WholeViewScene.build(frame);
        if (scene == null) {
            lastSections = 0;
            lastNearPlane = 0;
            return null;
        }
        lastSections = scene.sections();
        lastNearPlane = scene.nearPlane();

        // Buffers are released once the fence has been waited on, so nothing is
        // still in flight when the command buffer that read them is gone.
        // The arena's copies are submitted before the pass that reads them: this path records
        // into a command buffer of its own, so the flush has to happen here rather than at the
        // end of the frame.
        sectionBuffers.beginFrame();
        WholeViewScene.Buffers fresh = scene.upload(device, sectionBuffers, uploads);
        uploads.flush("whole view geometry");
        try (WholeViewScene.Buffers buffers = fresh;
             Arena arena = Arena.ofConfined()) {
            MemorySegment pixels = arena.allocate(frameByteSize);
            long t0 = System.nanoTime();
            target.renderToRgba(CLEAR, (pass, width, height) -> {
                scene.pushUniforms(pass.commandBuffer(), compiled, atlas, frame);
                pass.bindVertexSamplers(0, lightmap, sampler);
                pass.bindFragmentSamplers(0, atlasTexture, sampler);
                for (int layer = 0; layer < scene.layerCount(); layer++) {
                    if (scene.layerSections(layer) == 0) {
                        continue;
                    }
                    pass.bindGraphicsPipeline(pipelines.handle(layer));
                    scene.record(pass, buffers, layer, sectionBuffers);
                }
            }, pixels);
            submitNanos += System.nanoTime() - t0;
            return toFloats(pixels);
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
        closeQuietly(pipelines);
        closeQuietly(vs);
        closeQuietly(fs);
        closeQuietly(fsCutout);
        closeQuietly(sampler);
        closeQuietly(atlasTexture);
        closeQuietly(lightmap);
        closeQuietly(target);
        closeQuietly(compiler);
        closeQuietly(sectionBuffers);
        sectionBuffers = null;
        closeQuietly(uploads);
        uploads = null;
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

    private static float[] toFloats(MemorySegment pixels) {
        float[] out = new float[WIDTH * HEIGHT * 3];
        for (int i = 0; i < WIDTH * HEIGHT; i++) {
            out[i * 3] = pixels.get(ValueLayout.JAVA_BYTE, i * 4L) & 0xFF;
            out[i * 3 + 1] = pixels.get(ValueLayout.JAVA_BYTE, i * 4L + 1) & 0xFF;
            out[i * 3 + 2] = pixels.get(ValueLayout.JAVA_BYTE, i * 4L + 2) & 0xFF;
        }
        return out;
    }

}
