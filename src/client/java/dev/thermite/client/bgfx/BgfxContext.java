package dev.thermite.client.bgfx;

import dev.thermite.client.bgfx.ffm.BgfxNative;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/**
 * Owns the bgfx context for the lifetime of the client.
 *
 * <p>Threading contract: every bgfx call must happen on the Minecraft render
 * thread, and exactly one {@link #frame()} per game frame. The shipped bgfx
 * natives run a dedicated renderer backend thread, so violating this is
 * undefined behaviour on Metal and Vulkan rather than a clean error.
 *
 * <p>The window is created with {@code GLFW_CLIENT_API=GLFW_NO_API}, so there is
 * no GL context and no default framebuffer. bgfx owns the swapchain.
 *
 * <p>Speaks to bgfx through {@link BgfxNative} (java.lang.foreign) rather than
 * lwjgl-bgfx, because no LWJGL bgfx binding is compatible with both Minecraft's
 * pinned LWJGL 3.3.3 and a bgfx native new enough to initialise on this OS.
 */
public final class BgfxContext {
    private static final Logger LOG = LoggerFactory.getLogger("thermite/bgfx");

    /** bgfx view id used for the fullscreen pass that presents Minecraft's output. */
    public static final int VIEW_MAIN = 0;

    private static boolean initialised;
    private static int backbufferWidth;
    private static int backbufferHeight;
    private static String rendererName = "none";

    /** Captured by {@code WindowMixin} as soon as GLFW hands us a window. */
    private static long windowHandle;
    private static int windowWidth;
    private static int windowHeight;
    private static boolean windowCreated;

    /** Kept alive for the lifetime of the context; bgfx holds pointers into it. */
    private static Arena initArena;

    private BgfxContext() {}

    public static void onWindowCreated(long handle, int width, int height) {
        windowHandle = handle;
        windowWidth = width;
        windowHeight = height;
        windowCreated = true;
    }

    public static boolean hasWindow() { return windowCreated; }

    public static boolean isInitialised() { return initialised; }

    public static String rendererName() { return rendererName; }

    /**
     * Initialises bgfx against the already-created window. Must run on the render
     * thread, after the window exists and before any draw is issued.
     */
    public static void initFromWindow(boolean debug) {
        if (initialised) return;
        if (!windowCreated) {
            throw new IllegalStateException("bgfx init requested before the window was created");
        }
        init(windowHandle, windowWidth, windowHeight, debug);
    }

    static void init(long handle, int width, int height, boolean debug) {
        if (initialised) throw new IllegalStateException("bgfx already initialised");

        backbufferWidth = Math.max(1, width);
        backbufferHeight = Math.max(1, height);

        loadNative();
        BgfxNative.bind();

        // bgfx keeps pointers into this struct after init returns, so it lives in
        // a long-lived arena rather than a try-with-resources.
        initArena = Arena.ofShared();
        MemorySegment init = initArena.allocate(BgfxNative.INIT_SIZE, 8);
        MemorySegment platform = initArena.allocate(BgfxNative.PLATFORM_DATA_SIZE, 8);
        init.fill((byte) 0);
        platform.fill((byte) 0);

        // bgfx_init_ctor fills debug/limits/callback defaults. Without it the
        // struct's semantics differ and init can dereference garbage.
        BgfxNative.initCtor(init);

        applyPlatformData(platform, handle);
        writePointer(init, BgfxNative.INIT_OFF_PLATFORM_DATA, platform.address());

        MemorySegment res = init.asSlice(BgfxNative.INIT_OFF_RESOLUTION, BgfxNative.RESOLUTION_SIZE);
        res.set(ValueLayout.JAVA_INT, BgfxNative.RES_OFF_WIDTH, backbufferWidth);
        res.set(ValueLayout.JAVA_INT, BgfxNative.RES_OFF_HEIGHT, backbufferHeight);
        res.set(ValueLayout.JAVA_INT, BgfxNative.RES_OFF_RESET,
                BgfxNative.RESET_VSYNC | BgfxNative.RESET_CAPTURE);
        res.set(ValueLayout.JAVA_BYTE, BgfxNative.RES_OFF_NUM_BACK_BUFFERS, (byte) 1);

        // Always on: bgfx's trace output is the only diagnostic when it rejects a
        // shader chunk, and a silent 0xffff is otherwise unattributable.
        init.set(ValueLayout.JAVA_BOOLEAN, BgfxNative.INIT_OFF_DEBUG, true);

        // Pin the renderer. Left to autodetect, the native reports Noop on macOS
        // (Metal is weakly linked), which presents nothing.
        init.set(ValueLayout.JAVA_INT, BgfxNative.INIT_OFF_TYPE, preferredRenderer());

        if (!BgfxNative.init(init)) {
            throw new IllegalStateException("bgfx_init failed; see bgfx output above");
        }

        // BGFX_DEBUG_TEXT turns on bgfx's built-in overlay, which draws through an
        // embedded font shader + atlas. That is the only text path available while
        // custom samplers fail to build.
        BgfxNative.setDebug(BgfxNative.DEBUG_TEXT);

        rendererName = BgfxNative.rendererName();
        LOG.info("bgfx initialised: {} ({}x{}) via {}",
                rendererName, backbufferWidth, backbufferHeight, BgfxNative.loadedFrom());
        initialised = true;
    }

    /** Picks up a resize; bgfx owns the swapchain, so this is the only path. */
    public static void resize(int width, int height) {
        if (!initialised) return;
        int w = Math.max(1, width);
        int h = Math.max(1, height);
        if (w == backbufferWidth && h == backbufferHeight) return;

        backbufferWidth = w;
        backbufferHeight = h;
        BgfxNative.reset(w, h, BgfxNative.RESET_VSYNC | BgfxNative.RESET_CAPTURE, 0);
        BgfxNative.setViewRect(VIEW_MAIN, 0, 0, w, h);
        LOG.info("bgfx reset to {}x{}", w, h);
    }

    /** Clears the whole backbuffer. Alpha 0.1 exit criterion. */
    public static void clearTo(int rgba) {
        if (!initialised) return;
        BgfxNative.setViewRect(VIEW_MAIN, 0, 0, backbufferWidth, backbufferHeight);
        BgfxNative.setViewClear(VIEW_MAIN,
                BgfxNative.CLEAR_COLOR | BgfxNative.CLEAR_DEPTH, rgba, 1.0f, 0);
    }

    private static long framesPresented;

    /**
     * Presents. Exactly once per game frame, on the render thread.
     *
     * <p>Currently draws a self-test pattern through the full blit chain. That is
     * scaffolding: the real source is Minecraft's final render target, which
     * nothing populates yet.
     */
    public static void frame() {
        if (!initialised) return;

        dev.thermite.client.bgfx.present.LoginScreen.draw(
                VIEW_MAIN, backbufferWidth, backbufferHeight);

        // Text comes from bgfx's built-in overlay: it carries its own font shader
        // and atlas, so it works while custom sampler bindings do not.
        BgfxNative.dbgTextClear(true, false);
        BgfxNative.dbgTextPrintf(2, 1, 0x0f, "thermite " + rendererName);
        BgfxNative.dbgTextPrintf(2, 2, 0x07, "LOGIN");

        BgfxNative.frame(false);
        framesPresented++;
        // Periodic proof-of-life: confirms the frame loop is turning rather than
        // merely not crashing.
        if (framesPresented % 300 == 0) {
            LOG.info("presented {} frames ({}x{})", framesPresented,
                    backbufferWidth, backbufferHeight);
        }
        // One-shot verification capture: proves what is actually on screen when
        // no screen-capture tool is available.
        if (framesPresented == 120) {
            var out = java.nio.file.Path.of(System.getProperty("user.dir"), "bgfx-frame.png");
            BgfxNative.requestScreenshot(0xffff, out);
            LOG.info("requested screenshot -> {}", out);
        }
    }

    public static long framesPresented() { return framesPresented; }

    public static void shutdown() {
        if (!initialised) return;
        initialised = false;
        BgfxNative.shutdown();
        if (initArena != null) {
            initArena.close();
            initArena = null;
        }
        LOG.info("bgfx shut down");
    }

    // ------------------------------------------------------------------ native loading

    /**
     * Extracts {@code libbgfx} from the classpath and loads it.
     *
     * <p>Extraction rather than {@code System.loadLibrary}: the library lives
     * inside our jar under a platform path, and {@code System.load} needs a real
     * filesystem path on every platform.
     */
    private static void loadNative() {
        if (BgfxNative.isLoaded()) return;

        String name = BgfxNative.nativeFileName();
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        String platformDir = os.contains("mac")
                ? (arch.contains("aarch64") ? "macos/arm64" : "macos/x64")
                : os.contains("win")
                ? (arch.contains("aarch64") ? "windows/arm64" : "windows/x64")
                : (arch.contains("aarch64") ? "linux/arm64" : "linux/x64");
        String resource = "/native/" + platformDir + "/" + name;
        String libName = name.startsWith("lib") ? name : "lib" + name;

        try (InputStream in = BgfxContext.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException(
                        "no bgfx native bundled for " + platformDir + " (expected " + resource + ")");
            }
            Path dir = Files.createTempDirectory("thermite-bgfx");
            Path out = dir.resolve(libName);
            Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
            out.toFile().deleteOnExit();
            BgfxNative.load(out);
            LOG.info("loaded bgfx native from {}", resource);
        } catch (IOException e) {
            throw new IllegalStateException("failed to extract bgfx native", e);
        }
    }

    // ------------------------------------------------------------------ platform glue

    private static int preferredRenderer() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("mac")) return BgfxNative.RENDERER_TYPE_METAL;
        if (os.contains("win")) return BgfxNative.RENDERER_TYPE_DIRECT3D11;
        if (os.contains("linux")) return BgfxNative.RENDERER_TYPE_VULKAN;
        return BgfxNative.RENDERER_TYPE_NOOP;
    }

    /**
     * Fills in the OS window handle bgfx needs.
     *
     * <p>Differs per platform: {@code NSWindow} on macOS, {@code HWND} on Windows,
     * and a {@code Display*}+{@code Window} pair on X11. GLFW already knows all of
     * them, so this is dispatch rather than platform code of our own.
     */
    private static void applyPlatformData(MemorySegment data, long glfwWindow) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("mac")) {
            writePointer(data, BgfxNative.PD_OFF_NWH,
                    org.lwjgl.glfw.GLFWNativeCocoa.glfwGetCocoaWindow(glfwWindow));
        } else if (os.contains("win")) {
            writePointer(data, BgfxNative.PD_OFF_NWH,
                    org.lwjgl.glfw.GLFWNativeWin32.glfwGetWin32Window(glfwWindow));
        } else {
            writePointer(data, BgfxNative.PD_OFF_NDT,
                    org.lwjgl.glfw.GLFWNativeX11.glfwGetX11Display());
            writePointer(data, BgfxNative.PD_OFF_NWH,
                    org.lwjgl.glfw.GLFWNativeX11.glfwGetX11Window(glfwWindow));
        }
    }

    private static void writePointer(MemorySegment seg, int offset, long value) {
        seg.set(ValueLayout.JAVA_LONG, offset, value);
    }
}
