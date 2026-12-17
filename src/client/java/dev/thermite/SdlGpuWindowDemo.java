package dev.thermite;

import dev.thermite.sdl.SdlGpuCubeRenderer;
import dev.thermite.sdl.SdlGpuDevice;
import dev.thermite.sdl.SdlGpuSwapchain;
import dev.thermite.sdl.SdlGpuWindow;
import dev.thermite.sdl.SdlNative;
import org.slf4j.Logger;

/**
 * Opt-in experiment: render the Thermite cube into an SDL-owned window from
 * inside the running game.
 *
 * <p>This is the step between "SDL_GPU can create a device in this process"
 * (which {@link SdlGpuDiagnostics} proves) and "SDL_GPU can draw into
 * Minecraft's window" (which is the eventual goal, and which is dangerous).
 * The gap between them is the whole swapchain path — claim, acquire, render,
 * submit, present — and it can be traversed here without touching anything
 * Minecraft owns, because the window is SDL's own:
 *
 * <ul>
 *   <li>No GLFW involvement, so no chance of a second {@code libglfw}.</li>
 *   <li>The {@code CAMetalLayer} SDL attaches belongs to a fresh {@code NSView}
 *       in a fresh {@code NSWindow}, not to Minecraft's content view. The
 *       game's {@code NSOpenGLContext} is untouched.</li>
 *   <li>If the whole thing fails, the game keeps running; the demo only ever
 *       logs.</li>
 * </ul>
 *
 * <p><b>Threading.</b> SDL3's Cocoa backend requires window creation and
 * swapchain acquisition on the thread that owns {@code NSApp}. In Minecraft
 * that is the client thread (the one that runs {@code Minecraft.run} and the
 * render loop), because {@code -XstartOnFirstThread} makes it the process's
 * main thread. {@code CLIENT_STARTED} fires on that thread, so everything here
 * stays on it — no hand-off, no locking.
 *
 * <p><b>Why it is gated.</b> Drawing {@link #FRAMES} frames back-to-back
 * occupies the client thread for a second or two during startup. That is
 * acceptable for an experiment the player explicitly asked for and
 * unacceptable otherwise, so the demo runs only when
 * {@code -Dthermite.demoWindow=true} is passed. Default off.
 */
final class SdlGpuWindowDemo {

    /** System property that opts in. Anything other than "true" leaves it off. */
    static final String ENABLE_PROPERTY = "thermite.demoWindow";

    /** Window size in points; Retina doubles this to pixels. */
    private static final int WIDTH = 640;
    private static final int HEIGHT = 480;

    /** Frames to present. 120 covers two full rotations at 60 Hz. */
    private static final int FRAMES = 120;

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

            // The swapchain format is a property of device+window and is not
            // guaranteed to be B8G8R8A8_UNORM. Querying it rather than assuming
            // is what stops a pipeline/attachment format mismatch from
            // silently discarding every fragment.
            int colorFormat = (int) SdlNative.SDL_GetGPUSwapchainTextureFormat
                    .invokeExact(device.handle(), window.handle());
            log.info("Thermite: window demo — device={} swapchainFormat={}",
                    device.driver(), colorFormat);

            try (SdlGpuCubeRenderer renderer = SdlGpuCubeRenderer.create(device, colorFormat);
                 SdlGpuSwapchain swapchain = new SdlGpuSwapchain(device, window)) {

                int presented = 0;
                int skipped = 0;
                for (int frame = 0; frame < FRAMES; frame++) {
                    try (SdlGpuSwapchain.Frame f = swapchain.beginFrame()) {
                        if (!f.presentable()) {
                            // Swapchain not ready (the previous frame is still
                            // on screen). Not an error — just don't draw.
                            skipped++;
                            continue;
                        }
                        renderer.draw(f, frame / (double) FRAMES);
                        presented++;
                    }
                }

                if (presented == 0) {
                    log.warn("Thermite: window demo — no frame was presentable "
                            + "in {} attempts ({} skipped)", FRAMES, skipped);
                    return;
                }
                log.info("Thermite: window demo PASSED — presented {} of {} frames "
                                + "({} skipped), swapchain {}x{}, {} triangles",
                        presented, FRAMES, skipped,
                        swapchain.width(), swapchain.height(), renderer.triangleCount());
            }
        }
    }
}
