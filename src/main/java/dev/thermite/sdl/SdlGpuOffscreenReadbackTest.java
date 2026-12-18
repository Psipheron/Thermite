package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Standalone test for the offscreen render + readback path
 * ({@link SdlGpuOffscreenTarget}), with no window of any kind.
 *
 * <p>It exists to answer one question cheaply: does the path that will feed
 * pixels into Minecraft's OpenGL frame actually produce correct pixels? No
 * swapchain, no GLFW, no Cocoa window — so it runs in a plain JVM and cannot
 * be confounded by anything window-related.
 *
 * <p>Two assertions, both able to fail for the reason under test:
 *
 * <ol>
 *   <li>The readback is not a flat fill — a clear-only pass would be.</li>
 *   <li>One of the sampled colours is the scene's sky-blue clear colour, so the
 *       clear ran with the values we passed rather than some default.</li>
 * </ol>
 *
 * <p>Run with {@code ./gradlew runOffscreenReadback}. Exit code 0 on success,
 * 1 with a specific message on failure.
 */
public final class SdlGpuOffscreenReadbackTest {

    private static final int WIDTH = 320;
    private static final int HEIGHT = 240;

    private SdlGpuOffscreenReadbackTest() {}

    public static void main(String[] args) throws Throwable {
        // SDL_INIT_VIDEO is required even though this test creates no window:
        // the Metal driver is reached through the video subsystem, and
        // SDL_CreateGPUDeviceWithProperties fails with "Video subsystem not
        // initialized" without it. Initialising the subsystem does not open
        // anything on screen.
        if (!(boolean) SDL_Init.invokeExact(SDL_INIT_VIDEO)) {
            throw SdlNative.fail("SDL_Init",
                    "VIDEO=0x" + Integer.toHexString(SDL_INIT_VIDEO));
        }
        try {
            run();
        } finally {
            SDL_Quit.invokeExact();
        }
    }

    private static void run() throws Throwable {
        int encoded = (int) SDL_GetVersion.invokeExact();
        int[] v = SdlNative.decodeVersion(encoded);
        System.out.println("[Offscreen] SDL " + v[0] + "." + v[1] + "." + v[2]);

        try (SdlGpuDevice device = SdlGpuDevice.create();
             SdlGpuOffscreenTarget target = SdlGpuOffscreenTarget.create(device, WIDTH, HEIGHT)) {
            System.out.println("[Offscreen] device=" + device.driver()
                    + " targetFormat=" + SdlGpuOffscreenTarget.formatName(target.format())
                    + " size=" + target.width() + "x" + target.height());

            try (SdlGpuCubeRenderer renderer =
                         SdlGpuCubeRenderer.create(device, target.format())) {
                try (Arena arena = Arena.ofConfined()) {
                    MemorySegment pixels = arena.allocate(target.byteSize());
                    target.renderToRgba(
                            new SdlGpuRenderPass.SdlFColor(
                                    SdlGpuCubeScene.CLEAR_R, SdlGpuCubeScene.CLEAR_G,
                                    SdlGpuCubeScene.CLEAR_B, SdlGpuCubeScene.CLEAR_A),
                            (pass, w, h) -> renderer.drawIntoPass(pass, w, h, 0.0),
                            pixels);

                    int[] colours = SdlGpuPixels.distinctRgb(
                            pixels, target.byteSize(), 4096);
                    System.out.println("[Offscreen] " + colours.length
                            + " distinct colours: " + SdlGpuPixels.describe(colours, 8));

                    if (!SdlGpuPixels.isNotFlat(colours)) {
                        throw new IllegalStateException(
                                "readback is a flat fill (" + colours.length
                                        + " distinct colour) — nothing was rasterized");
                    }
                    if (!containsClearColour(colours)) {
                        throw new IllegalStateException(
                                "readback has no pixel near the sky-blue clear colour "
                                        + describeClear() + " — the clear did not run as asked");
                    }
                    System.out.println("[Offscreen] PASSED — " + renderer.triangleCount()
                            + " triangles rendered offscreen at " + WIDTH + "x" + HEIGHT
                            + ", pixels read back as RGBA8");
                }
            }
        }
    }

    /** True when some sampled colour is within a rounding step of the clear colour. */
    private static boolean containsClearColour(int[] colours) {
        int wantR = Math.round(SdlGpuCubeScene.CLEAR_R * 255f);
        int wantG = Math.round(SdlGpuCubeScene.CLEAR_G * 255f);
        int wantB = Math.round(SdlGpuCubeScene.CLEAR_B * 255f);
        for (int rgb : colours) {
            if (Math.abs(((rgb >> 16) & 0xff) - wantR) <= 2
                    && Math.abs(((rgb >> 8) & 0xff) - wantG) <= 2
                    && Math.abs((rgb & 0xff) - wantB) <= 2) {
                return true;
            }
        }
        return false;
    }

    private static String describeClear() {
        return String.format("#%02X%02X%02X",
                Math.round(SdlGpuCubeScene.CLEAR_R * 255f),
                Math.round(SdlGpuCubeScene.CLEAR_G * 255f),
                Math.round(SdlGpuCubeScene.CLEAR_B * 255f));
    }
}
