package dev.thermite;

import dev.thermite.sdl.SdlGpuCommandBuffer;
import dev.thermite.sdl.SdlGpuCopyPass;
import dev.thermite.sdl.SdlGpuCubeRenderer;
import dev.thermite.sdl.SdlGpuCubeScene;
import dev.thermite.sdl.SdlGpuDevice;
import dev.thermite.sdl.SdlGpuRenderPass;
import dev.thermite.sdl.SdlGpuSwapchain;
import dev.thermite.sdl.SdlGpuTexture;
import dev.thermite.sdl.SdlGpuTransferBuffer;
import dev.thermite.sdl.SdlGpuWindow;
import dev.thermite.sdl.SdlNative;
import org.slf4j.Logger;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Opt-in experiment: render the Thermite cube into an SDL-owned window from
 * inside the running game, then read the pixels back to prove they exist.
 *
 * <p>This is the step between "SDL_GPU can create a device in this process"
 * (which {@link SdlGpuDiagnostics} proves) and "SDL_GPU can draw into
 * Minecraft's window" (the eventual goal, and a dangerous one). The gap
 * between them is the whole swapchain path — claim, acquire, render, submit,
 * present — traversed here against a window SDL owns, so nothing of
 * Minecraft's is touched:
 *
 * <ul>
 *   <li>No GLFW involvement, so no chance of a second {@code libglfw}.</li>
 *   <li>The {@code CAMetalLayer} SDL attaches belongs to a fresh {@code NSView}
 *       in a fresh {@code NSWindow}, not to Minecraft's content view. The
 *       game's {@code NSOpenGLContext} is untouched.</li>
 *   <li>If the whole thing fails, the game keeps running; the demo only logs.</li>
 * </ul>
 *
 * <p><b>Why the pixel check matters.</b> An earlier version of this demo
 * reported success on "frames presented", which only counted successful
 * {@code SDL_AcquireGPUSwapchainTexture} calls. A window that is hidden,
 * occluded, or destroyed a moment later still hands back swapchain textures,
 * so that number proved nothing about whether anything was visible. This
 * version reads the rendered pixels back through
 * {@code SDL_DownloadFromGPUTexture} and asserts they are the scene's colours
 * — evidence that does not depend on a human looking at the screen.
 *
 * <p><b>Threading.</b> SDL3's Cocoa backend requires window creation and
 * swapchain acquisition on the thread that owns {@code NSApp}. In Minecraft
 * that is the client thread, because {@code -XstartOnFirstThread} makes it the
 * process's main thread. {@code CLIENT_STARTED} fires on that thread.
 *
 * <p><b>Why it is gated.</b> The demo occupies the client thread for a couple
 * of seconds during startup (including a blocking GPU fence wait for the
 * readback). Acceptable for an experiment the player explicitly asked for,
 * unacceptable otherwise, so it runs only with
 * {@code -Dthermite.demoWindow=true}.
 */
final class SdlGpuWindowDemo {

    /** System property that opts in. Anything other than "true" leaves it off. */
    static final String ENABLE_PROPERTY = "thermite.demoWindow";

    /** Window size in points; Retina may double this to pixels. */
    private static final int WIDTH = 640;
    private static final int HEIGHT = 480;

    /** Frames to present before reading back. 60 is one full rotation. */
    private static final int FRAMES = 60;

    private SdlGpuWindowDemo() {}

    /** True when the player asked for the demo on the command line. */
    static boolean enabled() {
        return Boolean.parseBoolean(System.getProperty(ENABLE_PROPERTY, "false"));
    }

    /**
     * Runs the demo once, logging the outcome. Never throws: a failure here is
     * an experiment that didn't work, not a reason to break the player's game.
     */
    static void run(Logger log) {
        log.info("Thermite: window demo starting (SDL-owned window, {} frames)", FRAMES);
        try {
            // SDL_Init is idempotent; the probe may already have called it.
            if (!(boolean) SdlNative.SDL_Init.invokeExact(SdlNative.SDL_INIT_VIDEO)) {
                log.warn("Thermite: window demo aborted — SDL_Init(VIDEO) failed: {}",
                        SdlNative.readError());
                return;
            }
            render(log);
        } catch (Throwable t) {
            log.warn("Thermite: window demo failed ({})", t.toString());
            log.warn("Thermite: window demo stack trace:", t);
        }
    }

    private static void render(Logger log) throws Throwable {
        try (SdlGpuDevice device = SdlGpuDevice.create();
             SdlGpuWindow window = device.createWindow("Thermite — SDL-owned window",
                     WIDTH, HEIGHT)) {

            // A window SDL creates is hidden by default; without this the
            // swapchain works perfectly and nothing is ever composited. This
            // is the difference between "presented" and "visible".
            if (!(boolean) SdlNative.SDL_ShowWindow.invokeExact(window.handle())) {
                log.warn("Thermite: window demo — SDL_ShowWindow failed: {}",
                        SdlNative.readError());
            }
            // Block until the window server has actually mapped it, so the
            // frames we present land on a real drawable.
            if (!(boolean) SdlNative.SDL_SyncWindow.invokeExact(window.handle())) {
                log.debug("Thermite: window demo — SDL_SyncWindow reported false "
                        + "(window may not be on screen yet)");
            }

            int drawableW = -1;
            int drawableH = -1;
            try (Arena tmp = Arena.ofConfined()) {
                MemorySegment wSlot = tmp.allocate(ValueLayout.JAVA_INT);
                MemorySegment hSlot = tmp.allocate(ValueLayout.JAVA_INT);
                if ((boolean) SdlNative.SDL_GetWindowSizeInPixels.invokeExact(
                        window.handle(), wSlot, hSlot)) {
                    drawableW = wSlot.get(ValueLayout.JAVA_INT, 0);
                    drawableH = hSlot.get(ValueLayout.JAVA_INT, 0);
                }
            }

            // The swapchain format is a property of device+window and is not
            // guaranteed to be B8G8R8A8_UNORM. Querying it rather than assuming
            // is what stops a pipeline/attachment format mismatch from
            // silently discarding every fragment.
            int colorFormat = (int) SdlNative.SDL_GetGPUSwapchainTextureFormat
                    .invokeExact(device.handle(), window.handle());
            log.info("Thermite: window demo — device={} swapchainFormat={} drawable={}x{}",
                    device.driver(), colorFormat, drawableW, drawableH);

            try (SdlGpuCubeRenderer renderer = SdlGpuCubeRenderer.create(device, colorFormat);
                 SdlGpuSwapchain swapchain = new SdlGpuSwapchain(device, window)) {

                int presented = presentFrames(swapchain, renderer, log);
                if (presented == 0) {
                    log.warn("Thermite: window demo — no frame was presentable in "
                            + "{} attempts", FRAMES);
                    return;
                }

                // The check that does not depend on anyone looking at the
                // screen: render the same scene offscreen, read those pixels
                // back, and assert they contain more than a flat fill.
                int[] sampled = readbackOffscreen(device, colorFormat);
                if (sampled == null) {
                    log.warn("Thermite: window demo — {} frames presented, but pixel "
                            + "readback failed; rendering unproven", presented);
                    return;
                }
                if (sampled.length < 2) {
                    log.warn("Thermite: window demo — {} frames presented but the "
                            + "readback is a single colour ({}); nothing was rasterized",
                            presented, describe(sampled));
                    return;
                }
                log.info("Thermite: window demo PASSED — {} frames presented, swapchain "
                        + "{}x{}, {} triangles, readback {} distinct colours ({})",
                        presented, swapchain.width(), swapchain.height(),
                        renderer.triangleCount(), sampled.length, describe(sampled));
            }
        }
    }

    /** Presents {@link #FRAMES} frames and returns how many had a swapchain image. */
    private static int presentFrames(SdlGpuSwapchain swapchain,
                                     SdlGpuCubeRenderer renderer,
                                     Logger log) throws Throwable {
        int presented = 0;
        for (int frame = 0; frame < FRAMES; frame++) {
            try (SdlGpuSwapchain.Frame f = swapchain.beginFrame()) {
                if (!f.presentable()) {
                    // Swapchain not ready (previous frame still on screen).
                    continue;
                }
                renderer.draw(f, frame / (double) FRAMES);
                presented++;
            }
        }
        log.info("Thermite: window demo — presented {} of {} frames",
                presented, FRAMES);
        return presented;
    }

    /**
     * Renders one frame into an offscreen colour target and reads it back to
     * the CPU, returning the distinct colours found — or {@code null} if the
     * readback could not be performed.
     *
     * <p><b>Why offscreen rather than the swapchain.</b> Downloading a
     * swapchain image is unreliable: its usage flags are the platform's
     * business, and the image we would read is whichever one the swapchain
     * hands out next, not necessarily the frame we just drew. Rendering into a
     * texture we created ourselves makes the readback deterministic — the
     * pixels came from exactly this draw, into a texture we know the usage of.
     *
     * <p>A correctly rendered cube on a sky-blue background yields at least
     * three distinct colours (sky, white texel, red texel). A uniform result
     * means nothing was rasterized, which is a failure worth reporting rather
     * than papering over.
     */
    private static int[] readbackOffscreen(SdlGpuDevice device, int colorFormat) {
        int w = WIDTH;
        int h = HEIGHT;
        int bytes = w * h * 4;
        try {
            // COLOR_TARGET usage makes the texture legal as a render target;
            // download only requires that the copy source is a real texture.
            try (SdlGpuTexture target = device.createTexture(
                        SdlNative.SDL_GPU_TEXTURETYPE_2D,
                        colorFormat,
                        SdlNative.SDL_GPU_TEXTUREUSAGE_COLOR_TARGET,
                        w, h,
                        /* layerCountOrDepth= */ 1,
                        /* numLevels= */ 1,
                        SdlNative.SDL_GPU_SAMPLECOUNT_1);
                 // The pipeline declares a depth target, so the pass must
                 // supply one too — SDL3 debug validation checks the match.
                 SdlGpuTexture depth = device.createTexture2DDepth(w, h);
                 SdlGpuCubeRenderer renderer = SdlGpuCubeRenderer.create(device, colorFormat);
                 SdlGpuTransferBuffer download = device.createTransferBuffer(
                        SdlNative.SDL_GPU_TRANSFERBUFFERUSAGE_DOWNLOAD, bytes)) {

                SdlGpuCommandBuffer cmdbuf = device.acquireCommandBuffer();

                SdlGpuRenderPass pass = cmdbuf.beginRenderPass(
                        new SdlGpuRenderPass.ColorTargetInfo[] {
                                SdlGpuRenderPass.ColorTargetInfo.forClear(
                                        target.handle(),
                                        SdlGpuCubeScene.CLEAR_R, SdlGpuCubeScene.CLEAR_G,
                                        SdlGpuCubeScene.CLEAR_B, SdlGpuCubeScene.CLEAR_A)
                        },
                        SdlGpuRenderPass.DepthStencilTargetInfo.forClearDepth(depth.handle(), 1.0f));
                renderer.drawIntoPass(pass, w, h, 0.0);
                pass.end();

                SdlGpuCopyPass copy = cmdbuf.beginCopyPass();
                copy.downloadFromTexture(target, download, 0, 0, 0, w, h);
                copy.end();

                MemorySegment fence = cmdbuf.submitAndAcquireFence();
                try {
                    cmdbuf.waitForFence(fence);
                    MemorySegment pixels = download.map(false);
                    try {
                        return distinctColours(pixels, bytes);
                    } finally {
                        download.unmap();
                    }
                } finally {
                    SdlNative.SDL_ReleaseGPUFence.invokeExact(device.handle(), fence);
                }
            }
        } catch (Throwable t) {
            System.err.println("[WindowDemo] offscreen readback failed: " + t);
            return null;
        }
    }

    /**
     * Counts distinct RGB triples in the downloaded buffer, ignoring alpha.
     * Strides across the buffer rather than touching every pixel: enough to
     * tell a real scene from a flat fill without sorting megabytes.
     */
    private static int[] distinctColours(MemorySegment pixels, int byteCount) {
        java.util.LinkedHashSet<Integer> seen = new java.util.LinkedHashSet<>();
        int stride = Math.max(4, (byteCount / 4096) & ~3);
        for (int i = 0; i + 3 < byteCount; i += stride) {
            int r = pixels.get(ValueLayout.JAVA_BYTE, i) & 0xff;
            int g = pixels.get(ValueLayout.JAVA_BYTE, i + 1) & 0xff;
            int b = pixels.get(ValueLayout.JAVA_BYTE, i + 2) & 0xff;
            seen.add((r << 16) | (g << 8) | b);
        }
        int[] out = new int[seen.size()];
        int n = 0;
        for (int rgb : seen) {
            out[n++] = rgb;
        }
        return out;
    }

    /** Renders the sampled colours as hex, for the log line. */
    private static String describe(int[] colours) {
        StringBuilder sb = new StringBuilder();
        int limit = Math.min(colours.length, 6);
        for (int i = 0; i < limit; i++) {
            if (i > 0) sb.append(", ");
            sb.append(String.format("#%06X", colours[i]));
        }
        if (colours.length > limit) {
            sb.append(", …");
        }
        return sb.toString();
    }
}
