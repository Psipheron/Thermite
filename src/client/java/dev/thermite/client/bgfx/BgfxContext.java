package dev.thermite.client.bgfx;

import dev.thermite.client.bgfx.ffm.BgfxNative;
import dev.thermite.client.bgfx.pack.PackGbuffer;
import dev.thermite.client.bgfx.pack.PackPipelineMap;
import dev.thermite.client.bgfx.shader.BgfxShaderBlob;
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

    /**
     * View id for the final backbuffer pass.
     *
     * <p>bgfx executes views in <b>ascending id order</b> each frame (it walks its
     * used-view bitmask from bit 0 up). Offscreen render targets — the lightmap,
     * and anything vanilla renders-then-samples — must execute <em>before</em> the
     * backbuffer pass that samples them, so the backbuffer is given the highest id
     * and offscreen passes take 0, 1, 2... in submission order. Using 0 for the
     * backbuffer, as before, meant an offscreen pass either ran after it (sampling
     * stale content) or, worse, shared its view and drew onto the backbuffer.
     */
    public static final int VIEW_MAIN = 255;

    /**
     * View used only for GPU texture-to-texture blits.
     *
     * <p>bgfx orders blits before draws <em>within a view</em>, and executes views
     * in id order, so a copy must be issued on a view that runs before any pass
     * that samples its destination. It is placed just below the backbuffer and
     * above every ordinary offscreen pass (which take 0..253), so a same-frame
     * copy runs after the passes that produced its source and before the frame is
     * presented.
     */
    public static final int BLIT_VIEW = 254;

    /**
     * Next offscreen view id to hand out this frame. Reset to 0 at each frame
     * boundary by {@link #frame()}; a frame uses 0..253 for offscreen passes, 254
     * for texture blits, and 255 for the backbuffer.
     */
    private static int nextOffscreenView;

    /**
     * Allocates the view id for one render pass and returns it.
     *
     * <p>Passes are submitted in vanilla's record order, which is exactly the
     * order their views must execute in, so a monotonic counter reproduces it.
     * The counter resets every frame; a frame that exceeds 254 offscreen passes is
     * impossible in practice (and clamps to 253, sharing the last view, rather than
     * overrunning into the blit or backbuffer ids).
     */
    public static int allocView() {
        if (nextOffscreenView < BLIT_VIEW) {
            int v = nextOffscreenView++;
            if (v + 1 > peakViews) peakViews = v + 1;
            return v;
        }
        // Every pass past the limit would otherwise share BLIT_VIEW-1. submit()
        // rebinds that shared view's framebuffer on each draw, so at frame time
        // only the last pass's target survives and every collapsed draw renders
        // into it. Report it once so the collapse is visible rather than silent.
        if (VIEW_CLAMP_WARNED.compareAndSet(false, true)) {
            LOG.error("offscreen view limit ({}) exhausted; further passes this frame "
                    + "share view {} and their framebuffers will collide. "
                    + "Item/GUI-heavy frames are the usual cause.", BLIT_VIEW, BLIT_VIEW - 1);
        }
        return BLIT_VIEW - 1;
    }

    /** True once a frame has exhausted the offscreen view ids. */
    private static final java.util.concurrent.atomic.AtomicBoolean VIEW_CLAMP_WARNED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** Highest offscreen view id handed out this frame. */
    private static int peakViews;

    /**
     * {@link #peakViews} as it stood at the end of the last frame.
     *
     * <p>Separate because the counter is reset inside {@link #frame()} — before
     * the periodic log line that reports it runs — so reading {@code peakViews}
     * there would always print 0 regardless of how many views a frame used.
     * View-count exhaustion is silent apart from one log line, so a diagnostic
     * that cannot report a non-zero value is worse than no diagnostic.
     */
    private static int peakViewsLastFrame;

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

    /** Current backbuffer width in pixels. 0 before init. */
    public static int backbufferWidth() { return backbufferWidth; }

    /** Current backbuffer height in pixels. 0 before init. */
    public static int backbufferHeight() { return backbufferHeight; }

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
        // platformData is an EMBEDDED struct in bgfx_init_t, not a pointer to one.
        // Writing `platform.address()` here stores a heap address in the first
        // pointer slot (read as `ndt`) and leaves `nwh` (the window handle) NULL.
        // bgfx then takes its documented headless path ("Native window handle. If
        // NULL, bgfx will create a headless context"), which renders to an
        // offscreen target: draws are counted, nothing is presented, and
        // requestScreenShot bails on the null swapchain. Copy the bytes instead.
        MemorySegment.copy(platform, 0, init, BgfxNative.INIT_OFF_PLATFORM_DATA,
                BgfxNative.PLATFORM_DATA_SIZE);

        MemorySegment res = init.asSlice(BgfxNative.INIT_OFF_RESOLUTION, BgfxNative.RESOLUTION_SIZE);
        res.set(ValueLayout.JAVA_INT, BgfxNative.RES_OFF_WIDTH, backbufferWidth);
        res.set(ValueLayout.JAVA_INT, BgfxNative.RES_OFF_HEIGHT, backbufferHeight);
        // VSync only. Do NOT add RESET_CAPTURE here. In the Metal backend that
        // flag allocates a persistent off-screen capture target and diverts every
        // frame's colour attachment into it (renderer_mtl.cpp, setFrameBuffer:
        // `m_screenshotTarget != NULL ? m_screenshotTarget : currentDrawableTexture()`),
        // so `nextDrawable()` is never called, `m_drawableTexture` stays null, and
        // flip() returns early because `needPresent` is false. The result is a
        // black window with successful submits and no crash. RESET_CAPTURE is for
        // video capture via CallbackI::captureFrame; screenshots do not need it —
        // bgfx allocates a screenshot target on demand for one frame.
        res.set(ValueLayout.JAVA_INT, BgfxNative.RES_OFF_RESET, BgfxNative.RESET_VSYNC);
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
        // embedded font shader + atlas. Off by default: it makes every
        // bgfx_frame run the debug-text renderer on bgfx's own thread, which
        // crashes on this build (SIGSEGV at libbgfx+0x933c, inside
        // Context::renderThread) and is unrelated to anything the client draws.
        // Enable with -Dthermite.debugText=true only when bisecting.
        if (Boolean.getBoolean("thermite.debugText")) {
            BgfxNative.setDebug(BgfxNative.DEBUG_TEXT);
        }

        rendererName = BgfxNative.rendererName();
        LOG.info("bgfx initialised: {} ({}x{}) via {}",
                rendererName, backbufferWidth, backbufferHeight, BgfxNative.loadedFrom());
        // Depth convention and Y origin are the two capabilities that silently
        // produce a black or upside-down world, and neither is inferable from the
        // renderer name. Print them once, at startup, where they cost nothing.
        LOG.info("bgfx caps: {}", BgfxNative.describeCaps());
        initialised = true;

        // The pack's deferred targets, created up front when a pack is present.
        //
        // At init rather than lazily on the first pass, because the very first
        // frame's terrain draw asks for them: a sampler that resolves to "not yet
        // created" reads as unbound, which is exactly the state this exists to
        // remove. A build with no pack never calls this and allocates nothing.
        if (PackPipelineMap.isAvailable()) {
            PackGbuffer.ensure(backbufferWidth, backbufferHeight);
        }
    }

    /**
     * Creates one 16x16 texture and destroys it, to isolate texture handling from
     * everything else.
     *
     * <p>Exists because a fault inside bgfx's render thread reports no Java
     * stack; this reduces "does creating a texture crash?" to one call site.
     */
    private static void textureSelfTest() {
        int t = BgfxNative.createTexture2D(16, 16, false, 1,
                BgfxNative.TEXTURE_FORMAT_RGBA8, 0L, 0L);
        LOG.info("self-test: createTexture2D -> 0x{}", Integer.toHexString(t));
        if (t != 0xffff) {
            BgfxNative.destroyTexture(t);
            LOG.info("self-test: destroyTexture(0x{})", Integer.toHexString(t));
        }
    }

    /** Picks up a resize; bgfx owns the swapchain, so this is the only path. */
    public static void resize(int width, int height) {
        if (!initialised) return;
        int w = Math.max(1, width);
        int h = Math.max(1, height);
        if (w == backbufferWidth && h == backbufferHeight) return;

        backbufferWidth = w;
        backbufferHeight = h;
        // Mirror init(): VSync only, never RESET_CAPTURE. See init() for why that
        // flag blanks the window on Metal.
        BgfxNative.reset(w, h, BgfxNative.RESET_VSYNC, 0);
        BgfxNative.setViewRect(VIEW_MAIN, 0, 0, w, h);
        // The pack's targets are sized to the viewport, so they are rebound to the
        // new size here. bgfx_create_frame_buffer rejects attachments that disagree
        // on dimensions, and a stale-size frame buffer would render the world at the
        // old resolution into a corner of the new one.
        if (PackGbuffer.isReady()) {
            PackGbuffer.resetFailure();
            PackGbuffer.ensure(w, h);
        }
        LOG.info("bgfx reset to {}x{}", w, h);
    }

    /**
     * Repacks a vanilla ARGB colour into bgfx's RGBA order, forcing alpha opaque.
     *
     * <p>Vanilla treats its main target as opaque: the GL default framebuffer
     * ignores the alpha channel, and every GUI pipeline clears with alpha 0 and
     * does not write alpha ({@code isWriteAlpha()} is false). The bgfx swapchain,
     * by contrast, is an RGBA {@code CAMetalLayer} that macOS alpha-composites; a
     * frame whose alpha is 0 everywhere draws as solid black even though the
     * colour channels hold the whole image. Forcing alpha to 1 on every backbuffer
     * clear makes the presented surface opaque, reproducing GL semantics.
     *
     * <p>Both are packed ints but the channels are in different positions.
     * {@code Clear::set} in bgfx's {@code bgfx_p.h} splits the value as
     * {@code r = x>>24, g = x>>16, b = x>>8, a = x}, i.e. {@code 0xRRGGBBAA} —
     * note that the default {@code 0x000000ff} is opaque black, which only makes
     * sense in that order. Vanilla passes {@code 0xAARRGGBB} (ARGB), the same
     * order as {@code java.awt.Color#getRGB} and {@code RenderSystem.clearColor}.
     *
     * <p>Passing the value through unchanged does not fail: it silently rotates
     * the channels and drops alpha into blue, so an opaque dark-red UI colour
     * arrives as bright yellow.
     */
    static int toBgfxRgba(int argb) {
        int r = (argb >>> 16) & 0xff;
        int g = (argb >>> 8) & 0xff;
        int b = argb & 0xff;
        return (r << 24) | (g << 16) | (b << 8) | 0xff;
    }

    /**
     * Repacks vanilla ARGB into bgfx's RGBA order, <b>keeping the alpha</b>.
     *
     * <p>For offscreen targets only. {@link #toBgfxRgba} forces alpha opaque
     * because the backbuffer is presented through a compositing
     * {@code CAMetalLayer}; an offscreen target is never presented, and its alpha
     * is real data. Vanilla clears many intermediates to transparent black
     * ({@code 0x00000000}) and blends into them, so forcing alpha to 255 there
     * makes every later blend that reads the destination alpha composite against
     * an opaque backdrop.
     *
     * <p>This matters because a whole-surface offscreen clear used to be a CPU
     * pixel fill that wrote the requested alpha verbatim; routing it through
     * {@link #toBgfxRgba} silently changed that.
     */
    static int toBgfxRgbaKeepAlpha(int argb) {
        int a = (argb >>> 24) & 0xff;
        int r = (argb >>> 16) & 0xff;
        int g = (argb >>> 8) & 0xff;
        int b = argb & 0xff;
        return (r << 24) | (g << 16) | (b << 8) | a;
    }

    /**
     * The bgfx RGBA colour most recently set for the backbuffer clear.
     *
     * <p>bgfx holds a single clear per view, and both {@code clearDepthOnly} (which
     * only wants to touch depth) and a later colour clear rewrite it. This records
     * the colour so a depth-only clear can preserve it rather than blanking the
     * colour attachment to transparent black.
     */
    private static int pendingClearColour = 0x000000ff;

    /** Clears the whole backbuffer. Alpha 0.1 exit criterion. */
    public static void clearTo(int argb) {
        if (!initialised) return;
        pendingClearColour = toBgfxRgba(argb);
        BgfxNative.setViewRect(VIEW_MAIN, 0, 0, backbufferWidth, backbufferHeight);
        BgfxNative.setViewClear(VIEW_MAIN,
                BgfxNative.CLEAR_COLOR | BgfxNative.CLEAR_DEPTH, pendingClearColour, 1.0f, 0);
    }

    /**
     * Clears colour and depth to the given values.
     *
     * <p>Replaces, rather than adds to, any clear already set on the view: bgfx
     * evaluates the clear when the view is executed at {@code bgfx_frame}, so the
     * last call before the frame wins. That is the semantics vanilla expects from
     * an explicit clear at the start of a frame.
     *
     * @param argb colour in vanilla's ARGB order; see {@link #toBgfxRgba}
     */
    public static void clearColorAndDepth(int argb, float depth) {
        if (!initialised) return;
        pendingClearColour = toBgfxRgba(argb);
        BgfxNative.setViewRect(VIEW_MAIN, 0, 0, backbufferWidth, backbufferHeight);
        BgfxNative.setViewClear(VIEW_MAIN,
                BgfxNative.CLEAR_COLOR | BgfxNative.CLEAR_DEPTH, pendingClearColour, depth, 0);
    }

    /**
     * Clears only depth, leaving colour intact.
     *
     * <p>bgfx stores one clear per view and {@code setViewClear} <em>replaces</em>
     * it wholesale, so this cannot simply set a depth-only clear: that would wipe
     * the opaque colour clear set earlier in the same frame, and the backbuffer
     * would present with alpha 0 (a black window on macOS). Instead the depth-only
     * request is folded into the existing colour clear, so the colour target keeps
     * its opaque clear and only the depth value changes.
     */
    public static void clearDepthOnly(float depth) {
        if (!initialised) return;
        BgfxNative.setViewRect(VIEW_MAIN, 0, 0, backbufferWidth, backbufferHeight);
        BgfxNative.setViewClear(VIEW_MAIN,
                BgfxNative.CLEAR_COLOR | BgfxNative.CLEAR_DEPTH,
                pendingClearColour, depth, 0);
    }

    /**
     * Sets the view clear from a render pass's own clear description.
     *
     * <p>{@code argb} is vanilla's ARGB order (the same value as
     * {@code RenderPass.createRenderPass}'s clear colour); it is repacked to bgfx's
     * RGBA order here. Only the flags given are cleared, matching bgfx's per-view
     * clear semantics.
     */
    public static void clear(int flags, int argb, float depth) {
        if (!initialised) return;
        BgfxNative.setViewRect(VIEW_MAIN, 0, 0, backbufferWidth, backbufferHeight);
        BgfxNative.setViewClear(VIEW_MAIN, flags, toBgfxRgba(argb), depth, 0);
    }

    private static long framesPresented;

    /**
     * One vertex arena per distinct bgfx vertex layout, keyed by
     * {@link VertexLayoutBuilder.VbLayout#signature()}.
     *
     * <p>Keyed on the full attribute signature, not the stride. A bgfx dynamic
     * vertex buffer is created with one {@code VertexLayout} and every vertex in
     * it is decoded with that layout for the life of the handle, so two pipelines
     * that place their attributes differently must not share a slab even when the
     * total stride matches. Vanilla 1.21.11 has several such pairs — 28-byte
     * {@code gui_text} (Position, Color, UV, UV2) and {@code opaque_particle}
     * (Position, UV, Color, UV2) among them — and sharing put a pipeline's
     * geometry through the other's offsets: positions survived, but the UVs
     * sampled from wherever the other layout kept its texture coordinate.
     */
    private static final java.util.Map<String, ChunkVertexArena> CHUNK_ARENAS =
            new java.util.LinkedHashMap<>();

    /** The arena for a layout, created on first use. */
    static ChunkVertexArena chunkArena(VertexLayoutBuilder.VbLayout layout) {
        return CHUNK_ARENAS.computeIfAbsent(layout.signature(),
                key -> new ChunkVertexArena("stride" + layout.stride(), layout.stride()));
    }

    /**
     * Returns a range to the arena that issued it.
     *
     * <p>The range carries its arena directly rather than naming it by stride: a
     * stride can now be served by several arenas, so a lookup by stride would
     * return a range to the wrong slab and corrupt its free list.
     */
    static void freeArenaRange(ChunkVertexArena.Range range) {
        if (range == null) return;
        range.arena().free(range);
    }

    /** Arena occupancy, for the periodic log line. */
    static String arenaSummary() {
        if (CHUNK_ARENAS.isEmpty()) return "none";
        StringBuilder sb = new StringBuilder();
        for (ChunkVertexArena a : CHUNK_ARENAS.values()) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(a);
        }
        return sb.toString();
    }

    /** True while a GUI-atlas readback dump is in flight; see {@link #frame()}. */
    private static boolean atlasDumpStarted;

    /** True while the font-atlas validation dump is in flight; see {@link #frame()}. */
    private static boolean fontDumpStarted;

    /** Set once the GUI-atlas dump has finished, so the font control runs after it. */
    private static boolean guiDumpDone;

    /** Set once the font-atlas control dump has been issued. */
    private static boolean fontDumpDone;

    /** Blocks-atlas dump state, independent of the GUI/font chain above. */
    private static boolean blocksDumpStarted;
    private static boolean blocksDumpDone;

    /** Lightmap dump state, independent of the chains above. */
    private static boolean lightmapDumpStarted;
    private static boolean lightmapDumpDone;

    /** Item-atlas dump state, independent of the chains above. */
    private static boolean itemsDumpStarted;

    /** Which atlas generation the last items dump captured; see {@link #frame()}. */
    private static int itemsDumpGen = -1;

    /** The atlas handle/dimensions captured for the in-flight items dump. */
    private static int itemsDumpHandle;
    private static int itemsDumpW;
    private static int itemsDumpH;

    /** Next frame the repeating items-atlas series dump may fire; see {@link #frame()}. */
    private static long itemsDumpNextFrame;

    /** Sequence number of the last series dump, for the file name. */
    private static int itemsDumpSeq;

    /** Last reported per-frame item-atlas fill tally; see {@link #frame()}. */
    private static int lastItemsPasses = -1;
    private static int lastItemsDraws = -1;
    private static int lastItemsClears = -1;

    /**
     * Presents. Exactly once per game frame, on the render thread.
     *
     * <p>All drawing now arrives through {@link BgfxRenderPass}, which forwards
     * vanilla's commands straight into view 0. This method is only the frame
     * boundary: it must not issue draws of its own, or it will fight the pass
     * state for the backbuffer.
     *
     * <p>If nothing submitted this frame the backbuffer is left as-is, so a stale
     * image would persist. The clear below guarantees a defined result even in
     * that case, and is cheap because bgfx batches it into the same submit.
     */
    public static void frame() {
        if (!initialised) return;

        // bgfx's built-in callback writes Targa and appends ".tga" itself, so the
        // path passed here must carry no suffix.
        if (captureWanted()) {
            var out = java.nio.file.Path.of(System.getProperty("user.dir"),
                    "bgfx-frame-" + framesPresented);
            try {
                BgfxNative.requestScreenshot(0xffff, out);
                LOG.info("requested screenshot -> {}.tga (frame {})",
                        out.toAbsolutePath(), framesPresented);
            } catch (RuntimeException e) {
                LOG.error("requestScreenshot threw", e);
            }
        }

        // Dump the GUI atlas once, when tracing. Buttons and panel backgrounds
        // come entirely from this texture, so a black GUI is either an empty
        // atlas or a mis-sampled one; the readback distinguishes them.
        //
        // Two-stage because bgfx read-back is asynchronous: begin issues the GPU
        // blit into a CPU-readable staging texture, then each subsequent frame
        // polls until the read lands. A render target cannot be dumped directly
        // (READ_BACK is incompatible with RT), which is why the blit stage exists.
        if (Boolean.getBoolean("thermite.textureTrace")) {
            if (fontDumpStarted) {
                int r = BgfxNative.pollTextureDump();
                if (r != 0) {
                    LOG.info("font atlas dump {}",
                            r > 0 ? "written to font-atlas.tga" : "FAILED");
                    fontDumpStarted = false;
                }
            } else if (atlasDumpStarted) {
                int r = BgfxNative.pollTextureDump();
                if (r != 0) {
                    LOG.info("GUI atlas dump {}",
                            r > 0 ? "written to gui-atlas.tga" : "FAILED (read never completed)");
                    atlasDumpStarted = false;
                    guiDumpDone = true;
                }
            } else if (!guiDumpDone
                    && framesPresented >= guiAtlasCaptureFrame
                    && BgfxTexture.guiAtlasHandle != 0) {
                var out = java.nio.file.Path.of(System.getProperty("user.dir"), "gui-atlas");
                atlasDumpStarted = BgfxNative.beginTextureDump(
                        BgfxTexture.guiAtlasHandle,
                        BgfxTexture.guiAtlasWidth, BgfxTexture.guiAtlasHeight,
                        BLIT_VIEW, out);
                LOG.info("GUI atlas dump started={} at frame {} ({}x{}, handle=0x{})",
                        atlasDumpStarted, framesPresented, BgfxTexture.guiAtlasWidth,
                        BgfxTexture.guiAtlasHeight,
                        Integer.toHexString(BgfxTexture.guiAtlasHandle));
            } else if (guiDumpDone && !fontDumpDone
                    && BgfxTexture.fontAtlasHandle != 0) {
                // Control case: the font atlas is CPU-uploaded and demonstrably
                // non-empty (text renders from it), so if this dumps blank the
                // readback path is broken rather than the atlas render.
                fontDumpStarted = BgfxNative.beginTextureDump(
                        BgfxTexture.fontAtlasHandle,
                        BgfxTexture.fontAtlasWidth, BgfxTexture.fontAtlasHeight,
                        BLIT_VIEW,
                        java.nio.file.Path.of(System.getProperty("user.dir"), "font-atlas"));
                fontDumpDone = true;
                LOG.info("font atlas dump started={} ({}x{}, handle=0x{})",
                        fontDumpStarted, BgfxTexture.fontAtlasWidth,
                        BgfxTexture.fontAtlasHeight,
                        Integer.toHexString(BgfxTexture.fontAtlasHandle));
            }
        }

        // Dump the BLOCKS atlas (the texture every chunk face samples) once, at a
        // configurable frame. This is independent of the GUI/font chain above and
        // gated on its own property so it can run without textureTrace.
        //
        // "Terrain draws but is black" has two possible causes that need opposite
        // fixes: the atlas is empty (the sprite blit never wrote it) or it is full
        // but sampled wrong (bad UV/TextureSize/mip). The only way to tell them
        // apart is to read the atlas back and look — inferring from screenshots of
        // the finished frame cannot distinguish "black because empty" from "black
        // because mis-sampled".
        long blocksDumpFrame = Long.getLong("thermite.blocksDump", -1);
        if (blocksDumpFrame >= 0) {
            if (blocksDumpStarted) {
                int r = BgfxNative.pollTextureDump();
                if (r != 0) {
                    LOG.info("blocks atlas dump {}",
                            r > 0 ? "written to blocks-atlas.tga" : "FAILED (read never completed)");
                    blocksDumpStarted = false;
                    blocksDumpDone = true;
                }
            } else if (!blocksDumpDone
                    && framesPresented >= blocksDumpFrame
                    && BgfxTexture.blocksAtlasHandle != 0) {
                blocksDumpStarted = BgfxNative.beginTextureDump(
                        BgfxTexture.blocksAtlasHandle,
                        BgfxTexture.blocksAtlasWidth, BgfxTexture.blocksAtlasHeight,
                        BLIT_VIEW,
                        java.nio.file.Path.of(System.getProperty("user.dir"), "blocks-atlas"));
                LOG.info("blocks atlas dump started={} at frame {} ({}x{} mips={} handle=0x{})",
                        blocksDumpStarted, framesPresented,
                        BgfxTexture.blocksAtlasWidth, BgfxTexture.blocksAtlasHeight,
                        BgfxTexture.blocksAtlasMips,
                        Integer.toHexString(BgfxTexture.blocksAtlasHandle));
            }
        }

        // Item-atlas dump. GUI item icons are rasterised into this render target by
        // a set of "Immediate draw for X" passes and afterwards only sampled, so an
        // icon that is missing from the slot (rather than black) means this target
        // is empty or was cleared after being filled. Nothing else distinguishes
        // those two, so read it back and look.
        // The atlas is destroyed and recreated at a larger size when more icon
        // tiles are needed (512x512 -> 1024x1024, observed at a fixed frame). A
        // one-shot dump at an absolute frame therefore captures only one side of
        // that event and cannot answer the actual question: whether the icons
        // survive the resize, or whether the new atlas is never repopulated.
        //
        // So the dump fires N frames after *each* creation, keyed on
        // BgfxTexture.itemsAtlasGeneration (bumped on every create), and writes a
        // per-generation file. Two dumps then prove the whole story: a full atlas
        // before the resize and a blank one after is the resize bug; full both
        // times means the icons are lost later, in sampling rather than storage.
        // A REPORTED symptom is "the icons appear for a frame and then vanish",
        // which is a completely different failure from "the icons are never
        // drawn": a flash means the atlas held correct content at least once, so
        // something removes or overwrites it afterwards. A single dump per
        // generation cannot see that, because it always samples the same moment.
        //
        // -Dthermite.itemsDumpSeries=N instead dumps the atlas every N frames,
        // writing a numbered sequence, so the frame that erases the icons is
        // bracketed by a full image and an empty one. Only the transition
        // distinguishes "erased" from "never sampled again".
        long itemsDumpSeries = Long.getLong("thermite.itemsDumpSeries", -1);
        long itemsDumpDelay = Long.getLong("thermite.itemsDump", -1);
        if (itemsDumpSeries > 0) {
            if (itemsDumpStarted) {
                int r = BgfxNative.pollTextureDump();
                if (r != 0) {
                    LOG.info("items atlas series dump {} #{} (frame={} gen={} {}x{} handle=0x{})",
                            r > 0 ? "written" : "FAILED",
                            itemsDumpSeq, framesPresented, itemsDumpGen,
                            itemsDumpW, itemsDumpH, Integer.toHexString(itemsDumpHandle));
                    itemsDumpStarted = false;
                    itemsDumpNextFrame = framesPresented + itemsDumpSeries;
                }
            } else if (BgfxTexture.itemsAtlasHandle != 0
                    && framesPresented >= itemsDumpNextFrame) {
                if (framesPresented >= BgfxTexture.itemsAtlasCreatedFrame) {
                    itemsDumpGen = BgfxTexture.itemsAtlasGeneration;
                    itemsDumpHandle = BgfxTexture.itemsAtlasHandle;
                    itemsDumpW = BgfxTexture.itemsAtlasWidth;
                    itemsDumpH = BgfxTexture.itemsAtlasHeight;
                    itemsDumpSeq++;
                    itemsDumpStarted = BgfxNative.beginTextureDump(
                            itemsDumpHandle, itemsDumpW, itemsDumpH, BLIT_VIEW,
                            java.nio.file.Path.of(System.getProperty("user.dir"),
                                    "items-seq" + itemsDumpSeq + "-gen" + itemsDumpGen));
                } else {
                    // Atlas not created yet; retry shortly rather than spinning.
                    itemsDumpNextFrame = BgfxTexture.itemsAtlasCreatedFrame;
                }
            }
        } else if (itemsDumpDelay >= 0) {
            if (itemsDumpStarted) {
                int r = BgfxNative.pollTextureDump();
                if (r != 0) {
                    LOG.info("items atlas dump {} (gen {}, {}x{}, handle=0x{})",
                            r > 0 ? "written" : "FAILED (read never completed)",
                            itemsDumpGen, itemsDumpW, itemsDumpH,
                            Integer.toHexString(itemsDumpHandle));
                    itemsDumpStarted = false;
                }
            } else if (BgfxTexture.itemsAtlasHandle != 0
                    && BgfxTexture.itemsAtlasGeneration != itemsDumpGen
                    && framesPresented >= BgfxTexture.itemsAtlasCreatedFrame + itemsDumpDelay) {
                itemsDumpGen = BgfxTexture.itemsAtlasGeneration;
                itemsDumpHandle = BgfxTexture.itemsAtlasHandle;
                itemsDumpW = BgfxTexture.itemsAtlasWidth;
                itemsDumpH = BgfxTexture.itemsAtlasHeight;
                itemsDumpStarted = BgfxNative.beginTextureDump(
                        itemsDumpHandle, itemsDumpW, itemsDumpH, BLIT_VIEW,
                        java.nio.file.Path.of(System.getProperty("user.dir"),
                                "items-atlas-gen" + itemsDumpGen));
                LOG.info("items atlas dump started={} gen={} frame={} ({}x{} handle=0x{})",
                        itemsDumpStarted, itemsDumpGen, framesPresented,
                        itemsDumpW, itemsDumpH, Integer.toHexString(itemsDumpHandle));
            }
        }

        // Lightmap dump: the 16x16 lightmap is sampled by every lit surface as
        // `lightmap(UV2)`, where UV2.x is the block-light axis and UV2.y the
        // sky-light axis. "The world is lit by torches but never by daylight" is
        // either the sky axis of this texture being black or the UV2 y coordinate
        // being wrong; reading the texture back distinguishes them.
        long lightmapDumpFrame = Long.getLong("thermite.lightmapDump", -1);
        if (lightmapDumpFrame >= 0) {
            if (lightmapDumpStarted) {
                int r = BgfxNative.pollTextureDump();
                if (r != 0) {
                    LOG.info("lightmap dump {}",
                            r > 0 ? "written to lightmap.tga" : "FAILED (read never completed)");
                    lightmapDumpStarted = false;
                    lightmapDumpDone = true;
                }
            } else if (!lightmapDumpStarted && !lightmapDumpDone
                    && framesPresented >= lightmapDumpFrame
                    && BgfxTexture.lightmapHandle != 0) {
                int w = BgfxTexture.lightmapWidth;
                int h = BgfxTexture.lightmapHeight;
                lightmapDumpStarted = BgfxNative.beginTextureDump(
                        BgfxTexture.lightmapHandle, w, h, BLIT_VIEW,
                        java.nio.file.Path.of(System.getProperty("user.dir"), "lightmap"));
                LOG.info("lightmap dump started={} at frame {} ({}x{} handle=0x{})",
                        lightmapDumpStarted, framesPresented, w, h,
                        Integer.toHexString(BgfxTexture.lightmapHandle));
            }
        }

        // Reset offscreen view allocation for the next frame. Done before the
        // actual frame() so passes recorded after this point (none — frame() is
        // the last call of the game frame) start fresh next time.
        //
        // The peak is carried across the reset: the periodic log below runs after
        // this point, so reading `peakViews` directly there would always report 0.
        peakViewsLastFrame = peakViews;
        nextOffscreenView = 0;
        peakViews = 0;

        // Report and reset the per-frame item-atlas fill tally. This is what found
        // the icon bug: the atlas held 138,513 non-black pixels at one sample and
        // 2,432 (exactly one 64x64 icon) from the next frame onward, and the fix
        // was not in this tally at all — it was a clear in CommandEncoder being
        // applied to the whole texture instead of one icon slot. Kept because the
        // numbers still separate "something clears the target" (few draws, no
        // growth) from "every icon is re-drawn onto one shelf" (many draws, no
        // growth), which a readback alone cannot. Printed only when the tally
        // changes, so a steady state costs one line per transition.
        if (Boolean.getBoolean("thermite.itemsTrace")) {
            int p = BgfxRenderPass.ITEM_ATLAS_PASSES_THIS_FRAME.getAndSet(0);
            int d = BgfxRenderPass.ITEM_ATLAS_DRAWS_THIS_FRAME.getAndSet(0);
            int c = BgfxRenderPass.ITEM_ATLAS_CLEARS_THIS_FRAME.getAndSet(0);
            int rowLo = BgfxRenderPass.ITEM_ATLAS_MIN_ROW.getAndSet(Integer.MAX_VALUE);
            int rowHi = BgfxRenderPass.ITEM_ATLAS_MAX_ROW.getAndSet(-1);
            int slots = BgfxRenderPass.ITEM_ATLAS_ROWS_THIS_FRAME.size();
            BgfxRenderPass.ITEM_ATLAS_ROWS_THIS_FRAME.clear();
            if (p != lastItemsPasses || d != lastItemsDraws || c != lastItemsClears) {
                lastItemsPasses = p;
                lastItemsDraws = d;
                lastItemsClears = c;
                LOG.info("item-atlas fill frame={} passes={} draws={} clears={} "
                                + "slots={} rows={}..{} atlasGen={} {}x{}",
                        framesPresented, p, d, c, slots,
                        rowLo == Integer.MAX_VALUE ? -1 : rowLo, rowHi,
                        BgfxTexture.itemsAtlasGeneration,
                        BgfxTexture.itemsAtlasWidth, BgfxTexture.itemsAtlasHeight);
            }
        }

        BgfxNative.frame(false);
        framesPresented++;

        // Drain any completed capture readback from the previous frame and, if a
        // screenshot was requested for this frame, queue a blit+readback into a
        // Java-owned staging texture (see BgfxCapture for why this is needed at all).
        if (captureWanted()) {
            BgfxCapture.poll();
            BgfxCapture.maybeCapture(backbufferWidth, backbufferHeight,
                    BgfxTexture.mainColorHandle());
        }

        if (framesPresented % 300 == 0) {
            // numDraw/numPrims are the backend's own counts: if draws were issued
            // they appear here, and if the count is 0 the submit path is the
            // problem rather than the shaders.
            long stats = BgfxNative.stats();
            int numDraw = 0;
            int numPrims = 0;
            int drawCallsPeak = 0;
            if (stats != 0) {
                MemorySegment st = MemorySegment.ofAddress(stats)
                        .reinterpret(BgfxNative.STATS_SIZE);
                numDraw = st.get(ValueLayout.JAVA_INT, BgfxNative.STATS_OFF_NUM_DRAW);
                drawCallsPeak = st.get(ValueLayout.JAVA_INT,
                        BgfxNative.STATS_OFF_NUM_DRAW_CALLS_PEAK);
                // numPrims is per-topology (tri list, tri strip, line list, line
                // strip, point list). Sum them: reading only [0] reports 0 for a
                // frame whose geometry was submitted as strips.
                for (int i = 0; i < BgfxNative.STATS_NUM_PRIMS_LEN; i++) {
                    numPrims += st.get(ValueLayout.JAVA_INT,
                            BgfxNative.STATS_OFF_NUM_PRIMS + i * 4);
                }
            }
            // Pipelines with no bgfx program account for most "the screen is
            // blank" reports, and a per-draw warning would drown the log, so the
            // accumulated set is printed here instead: one line per distinct
            // pipeline that has been skipped so far.
            java.util.Set<String> skipped = BgfxRenderPass.unresolved();
            LOG.info("presented {} frames ({}x{}) numDraw={} numPrims={} drawCallsPeak={} "
                            + "unresolvedPipelines={} pools={} {}",
                    framesPresented, backbufferWidth, backbufferHeight, numDraw, numPrims,
                    drawCallsPeak, skipped.size(),
                    // Live dynamic-buffer pool occupancy. Exhaustion is silent
                    // otherwise: bgfx returns an invalid handle and the draw reads a
                    // stale stream, which presents as broken geometry rather than as
                    // an error. Caps are 4096 per pool.
                    java.util.Arrays.toString(BgfxNative.poolStats()),
                    arenaSummary());
            // Buffer churn: created minus closed is the number of BgfxBuffer
            // instances that still hold arena memory. If this climbs while the
            // arena log shows `live` growing and `blocked` rising, vanilla is
            // abandoning buffers and the arena is being filled with geometry no
            // draw will ever reference again.
            LOG.info("buffers created={} closed={} live={} peakViews={}/{}",
                    BgfxBuffer.CREATED.get(), BgfxBuffer.CLOSED.get(),
                    BgfxBuffer.CREATED.get() - BgfxBuffer.CLOSED.get(),
                    peakViewsLastFrame, BLIT_VIEW);
            for (String p : skipped) {
                LOG.info("  skipped (no bgfx program): {}", p);
            }
        }
    }

    /** Frames to capture, from {@code -Dthermite.captureFrames=120,240}. */
    private static final java.util.Set<Integer> CAPTURE_FRAMES =
            java.util.Arrays.stream(System.getProperty("thermite.captureFrames", "")
                            .split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .map(Integer::parseInt)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());

    /**
     * Capture a frame every N presented frames, from
     * {@code -Dthermite.captureEvery=N}; 0 disables it.
     *
     * <p>Exists because the terrain-corruption symptom is intermittent. A handful of
     * fixed frames can easily all land on the good state, and then the absence of a
     * capture says nothing. A time series makes the window where it appears
     * inspectable, and the frame number in the file name ties it to the log line
     * that reports that frame's arena occupancy.
     *
     * <p>Deliberately separate from {@link #CAPTURE_FRAMES}: that one is an exact
     * set, which cannot express "every N" without enumerating frames up front.
     */
    private static final int CAPTURE_EVERY =
            Integer.getInteger("thermite.captureEvery", 0);

    private static boolean captureWanted() {
        if (CAPTURE_FRAMES.contains((int) framesPresented)) return true;
        if (CAPTURE_EVERY > 0 && framesPresented > 0 && framesPresented % CAPTURE_EVERY == 0) {
            return true;
        }
        return consumeCaptureRequest();
    }

    /** Marker file that triggers a one-off capture; deleted once consumed. */
    private static final java.nio.file.Path CAPTURE_REQUEST =
            java.nio.file.Path.of(System.getProperty("user.dir"), "capture-request");

    /**
     * Captures a frame when {@code run/capture-request} exists, then deletes it.
     *
     * <p>Exact-frame capture for an intermittent fault: guessing frame numbers
     * wastes whole runs on the wrong moment, and a periodic series mostly lands on
     * frames that are fine. Creating the marker the instant the artefact appears on
     * screen pins the capture to a frame that visibly has it.
     *
     * <p>Usage, from the project root while the client is running:
     * {@code touch run/capture-request}. The next presented frame is written to
     * {@code run/bgfx-frame-<n>.tga} and the file is removed so it does not fire
     * again.
     *
     * <p>Checked every frame. That is one {@code stat} per frame, which is
     * negligible next to the draw calls it precedes.
     */
    private static boolean consumeCaptureRequest() {
        try {
            if (!Files.exists(CAPTURE_REQUEST)) return false;
            Files.deleteIfExists(CAPTURE_REQUEST);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Frame at which to dump the GUI atlas, from {@code -Dthermite.atlasDump=N}.
     *
     * <p>Default 2: the atlas is stitched during resource load, before the first
     * presented frame, so it already has content by then, and dumping late would
     * only capture the animated-sprite overlay.
     */
    private static final long guiAtlasCaptureFrame =
            Long.getLong("thermite.atlasDump", 2);

    public static long framesPresented() { return framesPresented; }

    public static void shutdown() {
        if (!initialised) return;
        initialised = false;
        // Before bgfx_shutdown: destroying a frame buffer after the device is gone
        // hands a dead context an index it no longer owns.
        PackGbuffer.destroy();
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
