package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static dev.thermite.sdl.SdlGlfw.*;
import static dev.thermite.sdl.SdlNative.*;

/**
 * End-to-end smoke test for the SDL_GPU swapchain path on macOS via JDK 25 FFM.
 *
 * <p>Renders the {@link SdlGpuCubeScene} cube on a sky-blue background for 600
 * frames, through a GLFW-owned window. The point of the test is to exercise the
 * whole stack — window adoption, device creation, buffer/texture upload,
 * pipeline state, depth testing, back-face culling, per-frame uniform pushes,
 * and swapchain present — against a result that is obvious to a human: either a
 * checkered cube spins on screen, or it doesn't.
 *
 * <p>The scene itself lives in {@link SdlGpuCubeScene} and the drawing in
 * {@link SdlGpuCubeRenderer}, so this class is only the window and the loop.
 * That split is what lets the same cube be rendered into an SDL-owned window,
 * or into Minecraft's window, by changing only the window layer.
 *
 * <p>Run with {@code -XstartOnFirstThread} so the JVM main thread becomes the
 * macOS main thread — required by SDL3's Cocoa init. The Gradle
 * {@code runSmokeTest} task already passes that flag.
 */
public final class SdlGpuSmokeTest {

    /** Frames to render. 600 at 60 Hz ≈ 10 s, one full cube rotation. */
    private static final int MAX_FRAMES = 600;

    private static final int WINDOW_WIDTH = 800;
    private static final int WINDOW_HEIGHT = 600;

    private SdlGpuSmokeTest() {}

    public static void smokeTest() throws Throwable {
        // GLFW first: it owns NSApp. macOS Cocoa glue requires the main
        // thread, which -XstartOnFirstThread provides.
        if (!(boolean) GLFW_Init.invokeExact()) {
            throw new IllegalStateException("glfwInit failed");
        }
        try {
            // GLFW_NO_API keeps GLFW from installing an NSOpenGLContext on the
            // view's layer, which would block SDL_ClaimWindowForGPUDevice from
            // swapping in a CAMetalLayer.
            GLFW_WindowHint.invokeExact(GLFW_CLIENT_API, GLFW_NO_API);
            runWithWindow(WINDOW_WIDTH, WINDOW_HEIGHT, "Thermite v9 Smoke");
        } finally {
            GLFW_Terminate.invokeExact();
        }
    }

    private static void runWithWindow(int width, int height, String title) throws Throwable {
        MemorySegment glfwWindow;
        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment titleStr = tmp.allocateFrom(title);
            glfwWindow = (MemorySegment) GLFW_CreateWindow.invokeExact(
                    width, height, titleStr, MemorySegment.NULL, MemorySegment.NULL);
        }
        if (glfwWindow.equals(MemorySegment.NULL)) {
            throw new IllegalStateException("glfwCreateWindow returned NULL");
        }
        System.out.println("[Smoke] GLFW window created at 0x"
                + Long.toHexString(glfwWindow.address()));

        try {
            // Pull the NSWindow* out of the GLFW window so SDL3 can adopt it.
            MemorySegment nswindow = (MemorySegment) GLFW_GetCocoaWindow.invokeExact(glfwWindow);
            if (nswindow.equals(MemorySegment.NULL)) {
                throw new IllegalStateException("glfwGetCocoaWindow returned NULL");
            }
            System.out.println("[Smoke] NSWindow* = 0x"
                    + Long.toHexString(nswindow.address()));

            if (!(boolean) SDL_Init.invokeExact(SDL_INIT_VIDEO)) {
                throw SdlNative.fail("SDL_Init",
                        "VIDEO=0x" + Integer.toHexString(SDL_INIT_VIDEO));
            }
            int wasInit = (int) SDL_WasInit.invokeExact(0);
            if ((wasInit & SDL_INIT_VIDEO) == 0) {
                throw new IllegalStateException(
                        "SDL_Init returned true but VIDEO bit unset; WasInit=0x"
                                + Integer.toHexString(wasInit));
            }

            try (SdlGpuDevice device = SdlGpuDevice.create();
                 SdlGpuWindow window = device.claimWindow(nswindow)) {
                System.out.println("[Smoke] SDL_GPU device created at 0x"
                        + Long.toHexString(device.handle().address())
                        + ", driver=" + device.driver());
                System.out.println("[Smoke] SDL_Window adopted from NSWindow: 0x"
                        + Long.toHexString(window.handle().address()));

                renderScene(device, window, glfwWindow);
            } finally {
                SDL_Quit.invokeExact();
            }
        } finally {
            GLFW_DestroyWindow.invokeExact(glfwWindow);
        }
    }

    /**
     * Builds the renderer and runs the loop. Lifetimes nest so every GPU
     * object outlives the frames that reference it: renderer → swapchain →
     * loop. Closing runs in the reverse order.
     */
    private static void renderScene(SdlGpuDevice device, SdlGpuWindow window,
                                    MemorySegment glfwWindow) throws Throwable {
        try (SdlGpuCubeRenderer renderer = SdlGpuCubeRenderer.create(
                device, SDL_GPU_TEXTUREFORMAT_B8G8R8A8_UNORM)) {
            System.out.println("[Smoke] scene ready: " + renderer.triangleCount()
                    + " triangles, " + SdlGpuCubeScene.VERTICES.length / 5
                    + " vertices, pitch " + SdlGpuMesh.VERTEX_PITCH_BYTES + " bytes");

            try (SdlGpuSwapchain swapchain = new SdlGpuSwapchain(device, window)) {
                runRenderLoop(swapchain, glfwWindow, renderer);
            }
        }
    }

    /**
     * Renders {@link #MAX_FRAMES} frames or until the window is closed.
     * One rotation over the full run.
     */
    private static void runRenderLoop(SdlGpuSwapchain swapchain,
                                      MemorySegment glfwWindow,
                                      SdlGpuCubeRenderer renderer) throws Throwable {
        int framesPresented = 0;

        for (int frame = 0; frame < MAX_FRAMES; frame++) {
            GLFW_PollEvents.invokeExact();
            if ((boolean) GLFW_WindowShouldClose.invokeExact(glfwWindow)) {
                System.out.println("[Smoke] window close requested at frame " + frame);
                break;
            }

            try (SdlGpuSwapchain.Frame f = swapchain.beginFrame()) {
                if (!f.presentable()) {
                    // GPU still busy or window minimised: the frame still
                    // submits (empty) on close, which returns the command
                    // buffer to the pool.
                    continue;
                }

                renderer.draw(f, frame / (double) MAX_FRAMES);

                if (frame == 0) {
                    logFirstFrame(f, glfwWindow);
                } else if (frame % 60 == 0) {
                    System.out.println("[Smoke] frame " + frame + "/" + MAX_FRAMES
                            + " (" + (frame * 100 / MAX_FRAMES) + "%)");
                }
                framesPresented++;
            }
        }

        if (framesPresented == 0) {
            throw new IllegalStateException(
                    "no frame was presentable in " + MAX_FRAMES + " attempts");
        }
        System.out.println("[Smoke] rendered " + framesPresented + " frames; "
                + "swapchain " + swapchain.width() + "x" + swapchain.height());
        if (swapchain.width() != WINDOW_WIDTH || swapchain.height() != WINDOW_HEIGHT) {
            System.out.println("[Smoke] WARNING: swapchain size differs from the "
                    + WINDOW_WIDTH + "x" + WINDOW_HEIGHT + " GLFW window");
        }
    }

    /**
     * Logs where the window is and what the projector produces for cube
     * corners. If nothing appears on screen these numbers are the fastest way
     * to tell an off-screen window from a broken projection.
     */
    private static void logFirstFrame(SdlGpuSwapchain.Frame frame, MemorySegment glfwWindow) {
        System.out.println("[Smoke] first presentable frame: " + frame.width() + "x"
                + frame.height() + ", depth " + frame.depthTexture().width() + "x"
                + frame.depthTexture().height());

        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment xSlot = tmp.allocate(ValueLayout.JAVA_INT);
            MemorySegment ySlot = tmp.allocate(ValueLayout.JAVA_INT);
            GLFW_GetWindowPos.invokeExact(glfwWindow, xSlot, ySlot);
            System.out.println("[Smoke] window on-screen at ("
                    + xSlot.get(ValueLayout.JAVA_INT, 0) + ", "
                    + ySlot.get(ValueLayout.JAVA_INT, 0) + ")");
        } catch (Throwable t) {
            System.err.println("[Smoke] window position logging failed: " + t);
        }

        float aspect = (float) frame.width() / (float) frame.height();
        float[] pv = SdlGpuMatrix.multiply(
                SdlGpuMatrix.perspective((float) Math.toRadians(60.0), aspect, 0.1f, 100.0f),
                SdlGpuMatrix.view(0f, 0f, 4f));
        System.out.println("[Smoke] frame-0 NDC of cube corners (expect x,y in "
                + "[-1,1], z in [0,1]):");
        for (float[] c : SdlGpuCubeScene.CORNERS) {
            float[] ndc = SdlGpuMatrix.transformPointToNdc(pv, c[0], c[1], c[2]);
            System.out.printf("    (%+.0f,%+.0f,%+.0f) -> (%+.3f, %+.3f, %+.3f)%n",
                    c[0], c[1], c[2], ndc[0], ndc[1], ndc[2]);
        }
    }

    public static void main(String[] args) {
        try {
            smokeTest();
            System.exit(0);
        } catch (Throwable t) {
            System.err.println("[Smoke] FAILED: " + t.getMessage());
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }
}
