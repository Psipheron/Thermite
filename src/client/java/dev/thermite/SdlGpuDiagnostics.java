package dev.thermite;

import dev.thermite.sdl.NativeLibraries;
import dev.thermite.sdl.SdlGpuDevice;
import dev.thermite.sdl.SdlNative;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;

/**
 * Read-only capability probe for running SDL_GPU inside Minecraft.
 *
 * <p>Produces a {@link Result} describing how far the chain got, and
 * {@link #log(Result, Logger)} renders it as a block of log lines. Nothing here
 * mutates renderer state: the probe never claims the window and never leaves a
 * GPU device alive.
 *
 * <p>The awkward part is obtaining the game's window handle. Minecraft holds a
 * {@code long} GLFW window id, but SDL_GPU wants an {@code NSWindow*}. The
 * conversion is {@code glfwGetCocoaWindow}, and it only works against the same
 * GLFW instance that created the window — so we call it through LWJGL's Java
 * binding ({@code GLFWNativeCocoa}) rather than loading our own GLFW. Loading a
 * second {@code libglfw} produces duplicate Objective-C classes and is the
 * hazard documented in {@code SdlGlfw}.
 */
final class SdlGpuDiagnostics {

    private SdlGpuDiagnostics() {}

    /** Outcome of the probe. Fields are null/zero when the step was not reached. */
    record Result(
            boolean sdl3Loaded,
            String sdl3Version,
            boolean windowHandleReachable,
            long glfwWindowId,
            long nsWindowPointer,
            int windowWidth,
            int windowHeight,
            boolean sdlVideoInit,
            boolean gpuDeviceCreated,
            String gpuDriver,
            String preferredDepthFormat,
            String failure) {

        boolean allGood() {
            return failure == null
                    && sdl3Loaded && windowHandleReachable
                    && sdlVideoInit && gpuDeviceCreated;
        }
    }

    /** Runs every probe step, stopping at the first one that cannot proceed. */
    static Result probe(Minecraft minecraft) {
        // ── 1. SDL3 loaded? ────────────────────────────────────────────────
        if (!NativeLibraries.sdlAvailable()) {
            return fail("SDL3 library not found (install with `brew install sdl3`)");
        }

        // Version doubles as proof we loaded a real SDL3: a wrong dylib would
        // either fail symbol resolution earlier or report an implausible value.
        String version;
        try {
            int encoded = (int) SdlNative.SDL_GetVersion.invokeExact();
            int[] parts = SdlNative.decodeVersion(encoded);
            version = parts[0] + "." + parts[1] + "." + parts[2];
            if (parts[0] != 3) {
                return new Result(true, version, false, 0L, 0L, 0, 0,
                        false, false, null, null,
                        "loaded library reports major version " + parts[0]
                        + ", expected 3 — is this really SDL3?");
            }
        } catch (Throwable t) {
            return new Result(true, null, false, 0L, 0L, 0, 0, false, false,
                    null, null, "SDL_GetVersion failed: " + t);
        }

        // ── 2. The game's window ──────────────────────────────────────────
        // We never load GLFW ourselves (see SdlGlfw); the game already owns it.
        // Whether the handle is usable is answered directly by the
        // glfwGetCocoaWindow call below, not inferred from a symbol lookup.
        long windowId;
        int width;
        int height;
        try {
            windowId = minecraft.getWindow().handle();
            width = minecraft.getWindow().getWidth();
            height = minecraft.getWindow().getHeight();
        } catch (Throwable t) {
            return new Result(true, version, false, 0L, 0L, 0, 0, false, false,
                    null, null, "could not read Minecraft window: " + t);
        }
        if (windowId == 0L) {
            return new Result(true, version, false, 0L, 0L, 0, 0, false, false,
                    null, null, "Minecraft has no window handle yet");
        }

        long nsWindow;
        try {
            nsWindow = org.lwjgl.glfw.GLFWNativeCocoa.glfwGetCocoaWindow(windowId);
        } catch (Throwable t) {
            return new Result(true, version, true, windowId, 0L, width, height,
                    false, false, null, null, "glfwGetCocoaWindow failed: " + t);
        }
        if (nsWindow == 0L) {
            return new Result(true, version, true, windowId, 0L, width, height,
                    false, false, null, null,
                    "glfwGetCocoaWindow returned NULL — not a Cocoa window?");
        }

        // ── 3. Can SDL3 initialise video here? ────────────────────────────
        // SDL_Init(SDL_INIT_VIDEO) inside a live Cocoa app is the step most
        // likely to conflict, so it gets its own clear failure message.
        try {
            if (!(boolean) SdlNative.SDL_Init.invokeExact(SdlNative.SDL_INIT_VIDEO)) {
                return new Result(true, version, true, windowId, nsWindow, width, height,
                        false, false, null, null,
                        "SDL_Init(SDL_INIT_VIDEO) failed: " + SdlNative.readError());
            }
        } catch (Throwable t) {
            return new Result(true, version, true, windowId, nsWindow, width, height,
                    false, false, null, null, "SDL_Init threw: " + t);
        }

        // ── 4. Can SDL_GPU create a device? ───────────────────────────────
        String driver;
        String depthFormat;
        try (SdlGpuDevice device = SdlGpuDevice.create()) {
            driver = device.driver();
            depthFormat = describeDepthFormat(device.preferredDepthStencilFormat());
        } catch (Throwable t) {
            return new Result(true, version, true, windowId, nsWindow, width, height,
                    true, false, null, null,
                    "SDL_CreateGPUDeviceWithProperties failed: " + t.getMessage());
        }

        return new Result(true, version, true, windowId, nsWindow, width, height,
                true, true, driver, depthFormat, null);
    }

    /** Builds a Result that failed before any window work happened. */
    private static Result fail(String reason) {
        return new Result(false, null, false, 0L, 0L, 0, 0, false, false, null, null, reason);
    }

    private static String describeDepthFormat(int format) {
        if (format == SdlNative.SDL_GPU_TEXTUREFORMAT_D32_FLOAT) return "D32_FLOAT";
        if (format == SdlNative.SDL_GPU_TEXTUREFORMAT_D24_UNORM) return "D24_UNORM";
        if (format == SdlNative.SDL_GPU_TEXTUREFORMAT_D16_UNORM) return "D16_UNORM";
        return "none(" + format + ")";
    }

    /** Renders the probe result as a compact, greppable log block. */
    static void log(Result r, Logger log) {
        log.info("Thermite: SDL3 {} ({})",
                r.sdl3Version() == null ? "?" : r.sdl3Version(),
                r.sdl3Loaded() ? "loaded" : "NOT LOADED");
        if (r.windowHandleReachable()) {
            log.info("Thermite: window id=0x{} NSWindow*=0x{} size={}x{}",
                    Long.toHexString(r.glfwWindowId()),
                    Long.toHexString(r.nsWindowPointer()),
                    r.windowWidth(), r.windowHeight());
        } else {
            log.info("Thermite: window handle NOT reachable");
        }
        log.info("Thermite: SDL video init {}, SDL_GPU device {}",
                r.sdlVideoInit() ? "ok" : "failed",
                r.gpuDeviceCreated() ? "ok (" + r.gpuDriver() + ", depth "
                        + r.preferredDepthFormat() + ")" : "failed");

        if (r.allGood()) {
            log.info("Thermite: probe PASSED — SDL_GPU can see the game window "
                    + "and create a Metal device. Next step: claim the window and present.");
        } else {
            log.warn("Thermite: probe STOPPED at: {}", r.failure());
        }
    }
}
