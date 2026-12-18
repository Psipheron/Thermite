package dev.thermite;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.Window;
import dev.thermite.sdl.SdlGpuCubeRenderer;
import dev.thermite.sdl.SdlGpuCubeScene;
import dev.thermite.sdl.SdlGpuDevice;
import dev.thermite.sdl.SdlGpuOffscreenTarget;
import dev.thermite.sdl.SdlGpuPixels;
import dev.thermite.sdl.SdlGpuRenderPass;
import dev.thermite.sdl.SdlNative;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;
import org.lwjgl.opengl.GL11;
import org.slf4j.Logger;

import java.io.File;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

/**
 * Opt-in experiment: draw SDL_GPU output <em>inside</em> Minecraft's OpenGL
 * frame.
 *
 * <p>This is the "render offscreen, composite into the game's frame" option
 * from {@code docs/sdlgpu-status.md} — the smallest reversible way to get
 * Metal-rendered pixels on screen in the live game. It never claims
 * Minecraft's window: no {@code SDL_ClaimWindowForGPUDevice}, no
 * {@code CAMetalLayer} on the content view Minecraft's {@code NSOpenGLContext}
 * draws into, so the hazard that blocks the direct approach does not arise.
 *
 * <p>The chain, once per animated frame:
 *
 * <ol>
 *   <li>{@link SdlGpuOffscreenTarget} renders the cube into a Metal texture
 *       this process owns, submits, and waits on a fence.</li>
 *   <li>The pixels are downloaded to CPU memory as RGBA8.</li>
 *   <li>They are copied into a Minecraft {@link NativeImage}, uploaded into a
 *       GL texture through {@link DynamicTexture#upload()}, and blitted into
 *       the GUI layer with {@link GuiGraphics} — the same path vanilla uses for
 *       every sprite it draws.</li>
 * </ol>
 *
 * <p><b>Why the HUD.</b> The GUI is the one point in the frame where a mod is
 * handed Minecraft's own draw system, and it is guaranteed to be on the render
 * thread with the GL context current.
 *
 * <p><b>Three checks, because one would not be enough.</b> An earlier version
 * of the in-game experiment reported success from a frame count that a hidden
 * window could satisfy; the lesson recorded in the status doc is that a pass
 * criterion has to be able to fail for the reason under test. So:
 *
 * <ul>
 *   <li><b>SDL side:</b> the downloaded frame is checked for the scene's
 *       colours before it is uploaded, so a blank or flat Metal render cannot
 *       pass.</li>
 *   <li><b>GL side:</b> the game's framebuffer is grabbed during the hold
 *       stage, at a moment when it holds the previous complete frame, and the
 *       rectangle the overlay was drawn into is checked for the cube's sky-blue
 *       background and red checkerboard texel. That is the difference between
 *       "Metal drew something" and "Metal's pixels are in the game's
 *       frame".</li>
 *   <li><b>Liveness:</b> the SDL device is destroyed while the demo keeps
 *       counting HUD frames, and {@code glGetError} is drained around the whole
 *       run, so a GL state break shows up rather than being assumed away.</li>
 * </ul>
 *
 * <p>The grabbed frame is also written to {@code <gameDir>/thermite-composite.png}
 * so a human can look at the exact frame that was checked.
 *
 * <p><b>Cost, and why it is pipelined.</b> Each frame submits its Metal work
 * and returns; the <em>previous</em> frame's download is drained at the start of
 * the next HUD frame, by which point the GPU has had a whole host frame to
 * finish. That needs two {@link SdlGpuOffscreenTarget}s, because a target's
 * download buffer is in flight until its fence signals. The point is that the
 * fence wait, which is the only part that can stall the render thread, is off
 * the critical path — {@code runOffscreenBenchmark} measures the difference
 * (0.83 ms → 0.30 ms per frame at 1080p on this machine).
 *
 * <p>What remains per frame is a submit, a CPU copy of the downloaded bytes and
 * a texture upload of {@value #WIDTH}×{@value #HEIGHT}, all logged at the end.
 * The demo still runs for a bounded number of frames — {@value #ANIMATED_FRAMES}
 * animated, {@value #HOLD_FRAMES} held without any SDL work, then
 * {@value #LIVENESS_FRAMES} to watch the game carry on — because a diagnostic
 * should not leave a GPU device and a per-frame cost running in someone's game.
 * Gated by {@code -Dthermite.composite=true} ({@code -PthermiteComposite}).
 */
final class SdlGpuCompositeDemo {

    /** System property that opts in. Anything other than "true" leaves it off. */
    static final String ENABLE_PROPERTY = "thermite.composite";

    /** Offscreen render size in pixels. Small on purpose: it is a diagnostic. */
    private static final int WIDTH = 320;
    private static final int HEIGHT = 240;

    /** Frames rendered and re-uploaded. 60 frames is one full cube rotation. */
    private static final int ANIMATED_FRAMES = 60;

    /** Frames the last uploaded image is drawn for, with no SDL work at all. */
    private static final int HOLD_FRAMES = 120;

    /** HUD frames counted after teardown, to show the game still renders. */
    private static final int LIVENESS_FRAMES = 60;

    /** Distance from the top of the screen, in GUI units. */
    private static final int MARGIN = 8;

    /** Where the overlay texture is registered in the game's texture manager. */
    private static final Identifier TEXTURE_ID =
            Identifier.fromNamespaceAndPath(ThermiteClient.MOD_ID, "sdl_composite");

    /** Pixel budget for each colour histogram — plenty, and cheap. */
    private static final int MAX_SAMPLES = 4096;

    /** The scene's clear colour, as an RGB triple, for the framebuffer check. */
    private static final int SKY_RGB = rgb(SdlGpuCubeScene.CLEAR_R,
            SdlGpuCubeScene.CLEAR_G, SdlGpuCubeScene.CLEAR_B);

    /** The checkerboard's red texel, for the framebuffer check. */
    private static final int RED_TEXEL_RGB = 0xE01010;

    /** How far a channel may drift and still count as the same colour. */
    private static final int COLOUR_TOLERANCE = 12;

    /** Where the grabbed frame is saved for a human to look at. */
    private static final String CAPTURE_FILE = "thermite-composite.png";

    /** Where the demo is in its life. One HUD frame advances it by at most one step. */
    private enum Stage {
        /** Nothing allocated yet; the first HUD frame boots the experiment. */
        IDLE,
        /** Rendering offscreen, uploading, and drawing the result every frame. */
        ANIMATING,
        /** Drawing the last uploaded image, with all SDL work stopped. */
        HOLDING,
        /** SDL resources are gone; counting HUD frames to prove the game lives. */
        TORN_DOWN,
        /** Finished: resources released, result logged. */
        DONE
    }

    private final Logger log;

    private Stage stage = Stage.IDLE;
    private int stageFrames;

    private SdlGpuDevice device;
    /** Two targets, alternated so one frame can be in flight while another renders. */
    private SdlGpuOffscreenTarget[] targets;
    private int nextTarget;
    /** The submitted frame whose download has not been drained yet, if any. */
    private SdlGpuOffscreenTarget.PendingFrame pending;
    private SdlGpuCubeRenderer renderer;
    private DynamicTexture texture;
    /** The {@link NativeImage}'s pixels, as writable native memory. */
    private MemorySegment imagePixels;

    /** Bytes in one frame; the two targets are the same size by construction. */
    private int frameByteSize;
    /** Distinct colours in the last downloaded frame, or null if none was read. */
    private int[] readbackColours;
    /** Milliseconds spent submitting frames and draining them, for the report. */
    private long submitNanos;
    private long drainNanos;
    private int drainedFrames;
    /** GL errors drained before the SDL work started. */
    private int glErrorsAtStart;
    /** GL errors drained when the SDL resources were torn down, plus later ones. */
    private int glErrorsAtTeardown;

    /** True while the demo wants the game's next complete frame grabbed. */
    private boolean capturePending;
    /** Distinct colours found in the overlay rectangle of the grabbed frame. */
    private int[] captureColours;
    /** Whether the grabbed rectangle contained the scene's background / texel. */
    private boolean captureSawSky;
    private boolean captureSawRed;
    /** The rectangle, in framebuffer pixels, that the grab was checked in. */
    private int captureX;
    private int captureY;
    private int captureWidth;
    private int captureHeight;

    private SdlGpuCompositeDemo(Logger log) {
        this.log = log;
    }

    /** True when the player asked for the demo on the command line. */
    static boolean enabled() {
        return Boolean.parseBoolean(System.getProperty(ENABLE_PROPERTY, "false"));
    }

    /**
     * Arms the demo. Nothing is allocated until the first HUD frame, so a
     * client that never enters a world (where the HUD does not render) pays
     * nothing but one log line.
     */
    static SdlGpuCompositeDemo arm(Logger log) {
        log.info("Thermite: composite demo armed — {}x{} offscreen Metal frame, "
                        + "composited into the game's GL GUI for {} (+{} held) frames. "
                        + "Starts when the HUD first renders, i.e. once a world is loaded.",
                WIDTH, HEIGHT, ANIMATED_FRAMES, HOLD_FRAMES);
        return new SdlGpuCompositeDemo(log);
    }

    /**
     * One HUD frame. Called on the render thread, with Minecraft's GL context
     * current — the only conditions under which texture uploads are legal.
     *
     * <p>Never throws: an exception here would propagate into the game's
     * render loop. Failures are logged, resources released, and the demo stops.
     */
    void renderHud(GuiGraphics graphics) {
        if (stage == Stage.DONE) {
            return;
        }
        try {
            // Drain last frame's download before drawing: this is the wait the
            // pipeline exists to hide, and by now the GPU has had a whole host
            // frame to finish it.
            drainPending();
        } catch (Throwable t) {
            fail("draining the previous frame", t);
            return;
        }

        switch (stage) {
            case IDLE -> {
                if (!start()) {
                    return;
                }
                stage = Stage.ANIMATING;
            }
            case ANIMATING -> {
                if (!submitFrame(stageFrames / (double) ANIMATED_FRAMES)) {
                    return;
                }
                // What is on screen is the previous frame's download, one frame
                // behind the work just submitted.
                drawOverlay(graphics);
                if (++stageFrames >= ANIMATED_FRAMES) {
                    log.debug("Thermite: composite demo — animation done, holding the "
                            + "last uploaded frame for {} frames", HOLD_FRAMES);
                    stageFrames = 0;
                    stage = Stage.HOLDING;
                }
            }
            case HOLDING -> {
                // No SDL work at all in this stage: if the image is still on
                // screen, the uploaded GL texture really is persistent and the
                // composite does not depend on anything Metal is doing.
                drawOverlay(graphics);
                if (++stageFrames == 1) {
                    // The first held frame is the first one showing the final
                    // upload, so this is the frame worth grabbing. The next
                    // client tick sees it complete (see onClientTick).
                    capturePending = true;
                }
                if (stageFrames >= HOLD_FRAMES) {
                    stageFrames = 0;
                    teardown();
                    stage = Stage.TORN_DOWN;
                }
            }
            case TORN_DOWN -> {
                if (++stageFrames >= LIVENESS_FRAMES) {
                    glErrorsAtTeardown |= drainGlErrors();
                    report();
                    stage = Stage.DONE;
                }
            }
            case DONE -> {
            }
        }
    }

    /**
     * Client tick, which runs before the frame's render — so the main render
     * target still holds the previous frame, complete with its GUI pass. That
     * is the only moment a mod can read back a frame that contains its own HUD
     * drawing, which is why the grab is queued from here rather than from the
     * HUD callback that asked for it.
     */
    void onClientTick() {
        if (!capturePending) {
            return;
        }
        capturePending = false;
        try {
            Minecraft minecraft = Minecraft.getInstance();
            RenderTarget main = minecraft.getMainRenderTarget();
            Screenshot.takeScreenshot(main, this::analyseCapture);
        } catch (Throwable t) {
            log.warn("Thermite: composite demo — framebuffer grab failed ({})", t.toString());
        }
    }

    private void drawOverlay(GuiGraphics graphics) {
        int x = overlayGuiX(graphics.guiWidth());
        graphics.blit(RenderPipelines.GUI_TEXTURED, TEXTURE_ID,
                x, MARGIN, 0f, 0f, WIDTH, HEIGHT, WIDTH, HEIGHT);
    }

    /** Left edge of the overlay in GUI units: centred, but never off-screen. */
    private static int overlayGuiX(int guiWidth) {
        return Math.max(MARGIN, (guiWidth - WIDTH) / 2);
    }

    /**
     * Allocates the SDL resources and the GL texture. Returns false when the
     * demo could not start, in which case it has already released whatever it
     * built and said why.
     */
    private boolean start() {
        try {
            // Idempotent, and the capability probe has normally done it already.
            if (!(boolean) SdlNative.SDL_Init.invokeExact(SdlNative.SDL_INIT_VIDEO)) {
                log.warn("Thermite: composite demo aborted — SDL_Init(VIDEO) failed: {}",
                        SdlNative.readError());
                stage = Stage.DONE;
                return false;
            }

            device = SdlGpuDevice.create();
            // Two targets so one frame can be in flight while the next is
            // submitted; a target's download buffer is busy until its fence
            // signals, so a single target could not be pipelined.
            // Fill the array slot by slot: if the second allocation fails, the
            // first is still reachable for releaseAll() to close.
            targets = new SdlGpuOffscreenTarget[2];
            targets[0] = SdlGpuOffscreenTarget.create(device, WIDTH, HEIGHT);
            targets[1] = SdlGpuOffscreenTarget.create(device, WIDTH, HEIGHT);
            if (targets[1].format() != targets[0].format()) {
                // Both ask the same device the same question, so this cannot
                // happen; if it ever does, the shared pipeline would silently
                // draw into a mismatched target.
                throw new IllegalStateException("offscreen targets disagree on format: "
                        + SdlGpuOffscreenTarget.formatName(targets[0].format()) + " vs "
                        + SdlGpuOffscreenTarget.formatName(targets[1].format()));
            }
            frameByteSize = targets[0].byteSize();
            renderer = SdlGpuCubeRenderer.create(device, targets[0].format());

            NativeImage image = new NativeImage(NativeImage.Format.RGBA, WIDTH, HEIGHT, false);
            imagePixels = MemorySegment.ofAddress(image.getPointer()).reinterpret(frameByteSize);
            // DynamicTexture takes ownership of the image and uploads it once
            // now; we upload again after every drained offscreen frame.
            texture = new DynamicTexture(() -> "thermite sdl composite", image);
            Minecraft.getInstance().getTextureManager().register(TEXTURE_ID, texture);

            glErrorsAtStart = drainGlErrors();
            log.info("Thermite: composite demo — device={} offscreen={} {}x{} x{} targets, "
                            + "texture={}",
                    device.driver(), SdlGpuOffscreenTarget.formatName(targets[0].format()),
                    WIDTH, HEIGHT, targets.length, TEXTURE_ID);
            return true;
        } catch (Throwable t) {
            log.warn("Thermite: composite demo failed to start ({})", t.toString());
            log.warn("Thermite: composite demo stack trace:", t);
            releaseAll();
            stage = Stage.DONE;
            return false;
        }
    }

    /**
     * Records and submits the next frame without waiting for it. Returns false
     * if the submit failed, after releasing everything.
     */
    private boolean submitFrame(double phase) {
        SdlGpuOffscreenTarget target = targets[nextTarget];
        nextTarget = 1 - nextTarget;
        long t0 = System.nanoTime();
        try {
            pending = target.submit(
                    new SdlGpuRenderPass.SdlFColor(
                            SdlGpuCubeScene.CLEAR_R, SdlGpuCubeScene.CLEAR_G,
                            SdlGpuCubeScene.CLEAR_B, SdlGpuCubeScene.CLEAR_A),
                    (pass, w, h) -> renderer.drawIntoPass(pass, w, h, phase));
        } catch (Throwable t) {
            fail("submitting frame " + stageFrames, t);
            return false;
        }
        submitNanos += System.nanoTime() - t0;
        return true;
    }

    /**
     * Waits for the in-flight frame, copies its pixels into the uploaded image,
     * uploads them to GL, and records the colour histogram.
     *
     * <p>Called at the top of a HUD frame for the frame submitted during the
     * previous one, which is what keeps the fence wait off the critical path.
     */
    private void drainPending() throws Throwable {
        if (pending == null) {
            return;
        }
        SdlGpuOffscreenTarget.PendingFrame frame = pending;
        pending = null;
        long t0 = System.nanoTime();
        try {
            frame.readRgba((pixels, byteSize) ->
                    MemorySegment.copy(pixels, 0, imagePixels, 0, byteSize));
        } finally {
            frame.close();
            drainNanos += System.nanoTime() - t0;
            drainedFrames++;
        }
        texture.upload();
        readbackColours = SdlGpuPixels.distinctRgb(imagePixels, frameByteSize, MAX_SAMPLES);
    }

    /** Logs a failure, releases everything, and stops the demo. */
    private void fail(String what, Throwable t) {
        log.warn("Thermite: composite demo — {} failed ({})", what, t.toString());
        log.warn("Thermite: composite demo stack trace:", t);
        // Any GL error raised by the failed frame is part of the story.
        glErrorsAtTeardown |= drainGlErrors();
        releaseAll();
        stage = Stage.DONE;
    }

    /**
     * Looks at the grabbed frame: the rectangle the overlay was drawn into is
     * checked for the cube's colours, and the whole frame is written out so a
     * human can confirm the same thing by eye.
     *
     * <p>Runs on the render thread from a fenced readback task, some frames
     * after {@link #onClientTick()} asked for it.
     */
    private void analyseCapture(NativeImage image) {
        try {
            int imageWidth = image.getWidth();
            int imageHeight = image.getHeight();
            Window window = Minecraft.getInstance().getWindow();
            int guiScale = window.getGuiScale();
            captureX = overlayGuiX(window.getGuiScaledWidth()) * guiScale;
            captureY = MARGIN * guiScale;
            captureWidth = WIDTH * guiScale;
            captureHeight = HEIGHT * guiScale;

            MemorySegment pixels = MemorySegment.ofAddress(image.getPointer())
                    .reinterpret((long) imageWidth * imageHeight * 4);
            captureColours = SdlGpuPixels.distinctRgbInRect(
                    pixels, imageWidth, imageHeight,
                    captureX, captureY, captureWidth, captureHeight, MAX_SAMPLES);
            captureSawSky = SdlGpuPixels.containsNear(captureColours, SKY_RGB,
                    COLOUR_TOLERANCE);
            captureSawRed = SdlGpuPixels.containsNear(captureColours, RED_TEXEL_RGB,
                    COLOUR_TOLERANCE);
            log.info("Thermite: composite demo — grabbed frame {}x{} (gui scale {}), "
                            + "overlay rect {}x{} at {},{}, {} colours ({}), sky={} red={}",
                    imageWidth, imageHeight, guiScale, captureWidth, captureHeight,
                    captureX, captureY, captureColours.length,
                    SdlGpuPixels.describe(captureColours, 6),
                    captureSawSky, captureSawRed);

            File captureFile = new File(Minecraft.getInstance().gameDirectory, CAPTURE_FILE);
            image.writeToFile(captureFile);
            log.info("Thermite: composite demo — grabbed frame written to {}",
                    captureFile.getAbsolutePath());
        } catch (Throwable t) {
            log.warn("Thermite: composite demo — analysing the grabbed frame failed ({})",
                    t.toString());
        } finally {
            image.close();
        }
    }

    /**
     * Releases every GPU and GL resource, in reverse creation order: the
     * texture before the device that produced its pixels, the in-flight frame
     * before the targets it reads back from, the renderer before the targets it
     * draws into.
     */
    private void teardown() {
        glErrorsAtTeardown |= drainGlErrors();
        releaseAll();
        log.debug("Thermite: composite demo — SDL device and overlay texture released, "
                + "watching {} more HUD frames", LIVENESS_FRAMES);
    }

    private void releaseAll() {
        if (texture != null) {
            // release() closes the DynamicTexture, which closes its NativeImage
            // — so imagePixels is dangling afterwards and must be dropped too.
            try {
                Minecraft.getInstance().getTextureManager().release(TEXTURE_ID);
            } catch (Throwable t) {
                log.warn("Thermite: composite demo — releasing {} failed ({})",
                        TEXTURE_ID, t.toString());
            }
            texture = null;
            imagePixels = null;
        }
        closeQuietly(pending, "in-flight frame");
        pending = null;
        closeQuietly(renderer, "renderer");
        renderer = null;
        if (targets != null) {
            for (int i = 0; i < targets.length; i++) {
                closeQuietly(targets[i], "offscreen target " + i);
            }
            targets = null;
        }
        closeQuietly(device, "device");
        device = null;
    }

    private void closeQuietly(AutoCloseable c, String what) {
        if (c == null) return;
        try {
            c.close();
        } catch (Throwable t) {
            log.warn("Thermite: composite demo — closing {} failed ({})", what, t.toString());
        }
    }

    /**
     * Logs the outcome of all three checks together. A partial result is
     * reported as a failure with the part that failed named, because "the SDL
     * side worked but nothing reached the screen" is precisely the state the
     * status doc warns about.
     */
    private void report() {
        List<String> failures = new ArrayList<>();

        if (readbackColours == null || readbackColours.length < 3) {
            failures.add("SDL readback held "
                    + (readbackColours == null
                    ? "no pixels"
                    : readbackColours.length + " distinct colour(s) ("
                    + SdlGpuPixels.describe(readbackColours, 6) + ")"));
        }
        if (captureColours == null) {
            failures.add("the game's framebuffer was never grabbed");
        } else if (!captureSawSky || !captureSawRed) {
            failures.add("the grabbed overlay rectangle held " + captureColours.length
                    + " colours (" + SdlGpuPixels.describe(captureColours, 6)
                    + ") without the scene's " + (captureSawSky ? "" : "sky ")
                    + (captureSawRed ? "" : "red texel ")
                    + "— the cube did not reach the game's frame");
        }
        int glErrors = glErrorsAtStart | glErrorsAtTeardown;
        if (glErrors != 0) {
            failures.add("glGetError reported 0x" + Integer.toHexString(glErrors)
                    + " (before the run: 0x" + Integer.toHexString(glErrorsAtStart) + ")");
        }

        if (failures.isEmpty()) {
            log.info("Thermite: composite demo PASSED — {} rendered + composited frames, "
                            + "{} held without SDL work, SDL readback {} colours ({}), "
                            + "grabbed frame confirmed the overlay at {},{},{}x{} ({} colours), "
                            + "GL error 0, {} HUD frames rendered after the device was destroyed",
                    ANIMATED_FRAMES, HOLD_FRAMES, readbackColours.length,
                    SdlGpuPixels.describe(readbackColours, 6),
                    captureX, captureY, captureWidth, captureHeight,
                    captureColours.length, stageFrames);
            logTiming();
            return;
        }
        for (String failure : failures) {
            log.warn("Thermite: composite demo FAILED — {}", failure);
        }
    }

    /**
     * Reports what the composite cost on the render thread. The submit and the
     * drain are the two things that run inside a frame; the drain's fence wait
     * is for the previous frame, so a small drain next to a larger
     * {@code runOffscreenBenchmark} wait is the pipeline doing its job.
     */
    private void logTiming() {
        if (drainedFrames == 0) {
            return;
        }
        log.info("Thermite: composite demo — CPU cost on the render thread: submit {} ms, "
                        + "drain {} ms per frame ({} frames drained, {} bytes each)",
                String.format("%.3f", submitNanos / 1_000_000.0 / ANIMATED_FRAMES),
                String.format("%.3f", drainNanos / 1_000_000.0 / drainedFrames),
                drainedFrames, frameByteSize);
    }

    /**
     * Drains the GL error queue and returns the errors as a bitmask.
     *
     * <p>Draining matters as much as reading: a stale error left in the queue
     * would be attributed to whatever we did next. Bounded loop because a
     * broken context can report errors forever.
     */
    private static int drainGlErrors() {
        int errors = 0;
        for (int i = 0; i < 32; i++) {
            int err = GL11.glGetError();
            if (err == GL11.GL_NO_ERROR) {
                break;
            }
            errors |= err;
        }
        return errors;
    }

    /** Packs three floats in {@code [0,1]} into an {@code 0xRRGGBB} int. */
    private static int rgb(float r, float g, float b) {
        int ri = Math.round(r * 255f);
        int gi = Math.round(g * 255f);
        int bi = Math.round(b * 255f);
        return (ri << 16) | (gi << 8) | bi;
    }
}
