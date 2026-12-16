package dev.thermite.client.bgfx;

import dev.thermite.client.bgfx.ffm.BgfxNative;
import dev.thermite.client.bgfx.pack.PackComposite;
import dev.thermite.client.bgfx.pack.PackGbuffer;
import dev.thermite.client.bgfx.pack.PackPipelineMap;
import dev.thermite.client.bgfx.pack.PackShadow;
import dev.thermite.client.bgfx.pack.PackUniformMap;
import dev.thermite.client.bgfx.present.Presenter;
import dev.thermite.client.bgfx.shader.BgfxShaderBlob;
import dev.thermite.client.config.ThermiteConfig;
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
     *
     * <p>This is the <b>overlay</b> phase: GUI and anything else vanilla expects on
     * top of the finished world. See {@link #VIEW_PRESENT} for the phase beneath it.
     */
    public static final int VIEW_MAIN = 255;

    /**
     * View that copies the finished world image onto the backbuffer.
     *
     * <p>Only used when a shader pack is active, and it exists because a pack's
     * world rendering cannot write the presented target directly.
     *
     * <p>With a pack, the world draws into {@code PackGbuffer} rather than the
     * swapchain (its outputs are several attachments, and its {@code colortex0} is
     * the lit colour the pack's own composite stages read). Something therefore has
     * to copy that colour onto the presented target <em>after</em> the world and
     * <em>before</em> the GUI, which vanilla never needed and so has no view for.
     *
     * <p>The ordering is what makes this work: bgfx runs views in ascending id, so
     * the copy here lands after every gbuffer pass (ids below this) and before the
     * overlay phase at {@link #VIEW_MAIN}. The copy also owns the backbuffer's
     * colour clear; see {@code BgfxRenderPass.close()}, because a clear in the
     * overlay phase would erase this.
     */
    public static final int VIEW_PRESENT = 254;

    /**
     * View used only for GPU texture-to-texture blits.
     *
     * <p>bgfx orders blits before draws <em>within a view</em>, and executes views
     * in id order, so a copy must be issued on a view that runs before any pass
     * that samples its destination. It sits just below {@link #VIEW_PRESENT} and
     * above every ordinary offscreen pass (which take 0..252), so a same-frame
     * copy runs after the passes that produced its source.
     */
    public static final int BLIT_VIEW = 253;

    /**
     * True once the frame has drawn its first overlay pass (the GUI).
     *
     * <p>With a pack active, the world must render into {@code PackGbuffer} rather
     * than the presented target, and the finished {@code colortex0} is copied onto
     * the backbuffer afterwards. That needs a boundary between "world" and
     * "overlay", and vanilla already has one: the first pass whose label begins
     * {@code GUI } is the HUD, and everything recorded before it belongs to the
     * world (sky, terrain, entities, particles, clouds).
     *
     * <p>Deriving the boundary from vanilla's own pass labels rather than from a
     * per-pipeline allow-list matters because the world set is large and changes
     * between versions, while "the GUI comes last" is structural.
     */
    private static boolean overlayPhase;

    /** True when a pack is drawing the world into {@code PackGbuffer} instead. */
    public static boolean packWorldTarget() {
        return packWorldActive;
    }

    /**
     * Set once at startup from whether a pack is present and its targets exist.
     *
     * <p>Deliberately decided once rather than per pass: a mid-frame change of which
     * target the world writes to would leave the backbuffer holding half a world.
     */
    private static boolean packWorldActive;

    /** True while the overlay phase is running; see {@link #overlayPhase}. */
    public static boolean isOverlayPhase() {
        return overlayPhase;
    }

    /**
     * Enters the overlay phase, once per frame.
     *
     * <p>Called by the first overlay pass. The presentation copy is issued here
     * because this is the last moment at which the world image is complete and the
     * backbuffer is still untouched.
     */
    public static void beginOverlayPhase() {
        if (overlayPhase) return;
        overlayPhase = true;
        if (!packWorldActive) return;

        // Run the pack's deferred/composite chain, if it has one.
        //
        // This is the only point at which it can run: the world has finished
        // drawing into the gbuffer (so colortex0..N hold this frame's attachments)
        // and the present copy below has not been issued yet (so nothing has been
        // read out of colortex0). Views allocated here get ids above every world
        // pass's and below VIEW_PRESENT's, which is exactly the ordering required —
        // the chain consumes the gbuffer and writes colortex0, then the present
        // copy reads colortex0.
        //
        // Skipped when no world drew: the gbuffer holds the previous frame, and
        // running the chain over it would light a stale image with stale depth.
        if (worldDrawn) PackComposite.runChain();

        // Copy the finished world onto the presented target. This runs in
        // VIEW_PRESENT, whose id sits between the gbuffer passes and VIEW_MAIN, and
        // it owns the backbuffer's colour clear — see BgfxRenderPass.close(), which
        // suppresses the overlay phase's clear so it cannot erase this.
        //
        // Issued on EVERY frame that has an overlay, including one with no world at
        // all (the title screen, a loading screen). The blit with a null texture
        // only clears, and that clear is the backbuffer's only one: suppressing the
        // overlay's own clear means that without this a menu frame would show
        // whatever the swapchain last held, including the world from before the
        // player quit to the menu.
        int scene = worldDrawn ? PackGbuffer.sceneColorTexture()
                : BgfxNative.INVALID_HANDLE;
        if (scene == BgfxNative.INVALID_HANDLE) {
            Presenter.blit(VIEW_PRESENT, 0, backbufferWidth, backbufferHeight);
            if (worldDrawn) {
                // A world pass drew but its colour target is missing; the frame will
                // show the overlay over black. Report once rather than per frame.
                if (PRESENT_WARNED.compareAndSet(false, true)) {
                    LOG.error("pack world is active but colortex0 does not exist; "
                            + "the backbuffer will show only the overlay");
                }
            }
            return;
        }
        Presenter.blit(VIEW_PRESENT, scene, backbufferWidth, backbufferHeight);
    }

    /** True once the missing-scene-texture error has been reported. */
    private static final java.util.concurrent.atomic.AtomicBoolean PRESENT_WARNED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** True once this frame's first world pass has cleared the gbuffer. */
    private static boolean gbufferCleared;

    /**
     * View that carries this frame's frame-level colour clear onto the gbuffer.
     *
     * <p>Allocated on first use, which is at the top of the frame: vanilla issues its
     * clear before recording any pass, so the id sits below every world pass's and
     * the clear runs first — the ordering the world depends on, since every pass
     * composites over what the clear left behind.
     *
     * <p>One view per frame because bgfx holds exactly one clear per view and
     * evaluates it at frame time, so the last value written to it wins. Vanilla
     * re-clears colour occasionally (a dimension change, or the GUI beginning) and
     * relies on the newest call being the one that takes effect; rewriting this
     * view reproduces that, where allocating a view per call would replay every
     * clear in order and let an early one erase a later one's target state.
     *
     * <p>Depth-only clears do <b>not</b> come here — see {@link #routeClearToGbuffer}.
     */
    private static int gbufferClearView = -1;

    /** Flags currently set on {@link #gbufferClearView}. */
    private static int gbufferClearFlags;

    /** Colour and depth for {@link #gbufferClearView}, last write wins. */
    private static int gbufferClearColour = 0x000000ff;
    private static float gbufferClearDepth = 1.0f;

    /**
     * True once a world pass has submitted draws into the gbuffer this frame.
     *
     * <p>Distinguishes "the world rendered and colortex0 holds this frame's image"
     * from "no world pass ran at all", which is every menu, the title screen and
     * the loading screen. Without it the presentation copy would blit whatever
     * colortex0 still held — the last frame of the world the player quit from —
     * behind the main menu, and the overlay's own clear is suppressed exactly when
     * a present happens, so nothing would cover it.
     */
    private static boolean worldDrawn;

    /** True when the world has submitted draws this frame; see {@link #worldDrawn}. */
    public static void noteWorldDraw() {
        worldDrawn = true;
    }

    /** True when colortex0 holds this frame's world image. */
    public static boolean worldDrawnThisFrame() {
        return worldDrawn;
    }

    /**
     * Claims the gbuffer's clear for this frame, once.
     *
     * <p>The world's clear has to land on the gbuffer, not on the presented target:
     * the presented target is written by the copy at the phase boundary, which
     * happens strictly later, so a clear aimed there would erase the world it was
     * meant to precede. Vanilla issues its clear through the {@code clear*} helpers
     * below rather than through the pass, so the pass cannot simply carry it.
     *
     * @return true when the caller should clear, i.e. on the first world pass
     */
    static boolean claimGbufferClear() {
        if (gbufferCleared) return false;
        gbufferCleared = true;
        return true;
    }

    /**
     * Puts back the frame-level clear ownership; called at the frame boundary.
     *
     * <p>Resets the view id too, not just the flag: the next frame's clear must be
     * allocated a fresh id so it still lands below that frame's world passes. The
     * view id is not reusable across frames because the ids are relative to each
     * frame's own ascending allocation.
     */
    static void resetGbufferClear() {
        gbufferCleared = false;
        gbufferClearView = -1;
        gbufferClearFlags = 0;
        gbufferClearColour = 0x000000ff;
        gbufferClearDepth = 1.0f;
    }

    /**
     * True when a frame-level clear of the presented target must be suppressed.
     *
     * <p>With a pack, the presented target is written exactly once per frame by the
     * copy at the overlay boundary. Any clear that reaches {@code VIEW_MAIN} lands
     * after that copy, because {@code VIEW_MAIN} runs last, and would wipe the
     * frame.
     *
     * <p><b>Not</b> a licence to drop the clear. Vanilla's world clear is the only
     * clear the gbuffer gets, so dropping it makes every frame composite over the
     * previous one — measured as particles and sky smearing into a solid mass that
     * never clears. The clear is <em>redirected</em> to the gbuffer instead; see
     * {@link #routeClearToGbuffer}.
     */
    static boolean suppressBackbufferClear() {
        return packWorldActive;
    }

    /**
     * Issues vanilla's frame-level clear against {@code PackGbuffer}.
     *
     * <p>The clear cannot go through the world passes: vanilla issues it through
     * {@code CommandEncoder.clear*}, before any pass is recorded, and a bgfx clear
     * belongs to a <em>view</em>. So it gets a view of its own, allocated now —
     * {@link #allocView()} hands out ascending ids and this runs before the first
     * world pass, so that view is guaranteed to execute first, which is exactly the
     * ordering the clear needs.
     *
     * <p>A colour clear is claimed through {@link #claimGbufferClear()}, so a frame
     * whose world passes also declare clears still clears colour once. A depth-only
     * clear is never claimed: it cannot erase colour, and vanilla uses it mid-frame
     * to reset depth after the sky so the sky does not occlude the terrain. That
     * one gets a view of its own, allocated at the point of the call, because it has
     * to run <em>after</em> the passes recorded so far rather than before them.
     *
     * @return true when the clear was issued here, false when it was dropped
     */
    private static boolean routeClearToGbuffer(int flags, int bgfxColour, float depth) {
        if (!PackGbuffer.isReady()) return false;
        // Past the overlay boundary the gbuffer already holds the frame's finished
        // world, and the copy that put it on the presented target has been issued.
        // A clear landing here would erase the world behind the GUI, so these are
        // dropped rather than redirected. Vanilla clears the main target again when
        // it begins its GUI phase — on a pack that clear is not wanted.
        if (overlayPhase) return false;

        if ((flags & BgfxNative.CLEAR_COLOR) == 0) {
            // Depth-only. Not folded into the colour clear's view: this one is
            // issued mid-frame to reset depth <em>after</em> the sky has drawn, so
            // the sky does not occlude the terrain that follows. Sharing the
            // frame-start view would apply it before the sky instead. Allocating a
            // view here gives it a higher id than every pass recorded so far, which
            // is exactly "runs after what has already been drawn".
            int view = allocView();
            configureClearView(view);
            BgfxNative.setViewClear(view, BgfxNative.CLEAR_DEPTH, 0, depth, 0);
            return true;
        }

        if (!claimGbufferClear()) {
            // Colour was already cleared this frame. Re-clearing would blank the
            // world drawn since; vanilla's one frame-level clear is what the
            // gbuffer needs, so later colour clears are dropped.
            return true;
        }
        // Frame-level colour clear. One view, allocated on first use: vanilla
        // issues this before recording any pass, so the id is below every world
        // pass's and the clear runs first. bgfx holds one clear per view and
        // evaluates it at frame time, so re-clearing on this same view keeps
        // "last write wins" — the semantics a GL clear at that point produces.
        if (gbufferClearView < 0) gbufferClearView = allocView();
        gbufferClearFlags |= BgfxNative.CLEAR_COLOR | BgfxNative.CLEAR_DEPTH;
        gbufferClearColour = bgfxColour;
        gbufferClearDepth = depth;
        configureClearView(gbufferClearView);
        BgfxNative.setViewClear(gbufferClearView, gbufferClearFlags,
                gbufferClearColour, gbufferClearDepth, 0);
        return true;
    }

    /**
     * Points a clear-only view at the gbuffer and marks it used.
     *
     * <p>bgfx skips a view that was never marked used, and an unexecuted clear
     * leaves the target holding the previous frame's image — the exact failure the
     * whole redirect exists to prevent.
     */
    private static void configureClearView(int view) {
        BgfxNative.setViewFrameBuffer(view, PackGbuffer.frameBuffer());
        BgfxNative.setViewRect(view, 0, 0, PackGbuffer.width(), PackGbuffer.height());
        BgfxNative.setViewMode(view, BgfxNative.VIEW_MODE_SEQUENTIAL);
        BgfxNative.touch(view);
    }

    /** Next offscreen view id to hand out this frame. Reset at each frame boundary. */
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

    /**
     * The window's true size in pixels, which is what the swapchain layer presents
     * at.
     *
     * <p>Distinct from {@link #backbufferWidth}/{@link #backbufferHeight}, which are
     * the size of the texture bgfx actually rasterises into. With
     * {@link ThermiteConfig#renderScale()} below 100 the drawn surface is smaller
     * than the window and the compositor stretches it back up on presentation, so
     * the display still receives a full-resolution image. Keeping the two apart is
     * what lets a resize be told from a render-scale change: they are both
     * "backbuffer size differs", but only one of them means the window moved.
     */
    private static int nativeWidth;
    private static int nativeHeight;

    private static String rendererName = "none";

    /**
     * The {@code BGFX_RESET_*} flags bgfx currently holds.
     *
     * <p>Kept so a resize or a settings change re-applies exactly the flags in
     * force rather than a hardcoded set. It has to be one bit, {@code RESET_VSYNC},
     * that differs between the two configurations, and getting it wrong is not
     * visible as an error: the Metal backend reads it in
     * {@code SwapChainMtl::resize} and applies it to
     * {@code CAMetalLayer.displaySyncEnabled}, so a stale bit means the swapchain
     * keeps presenting at the old rate — exactly the "vsync is off in the menu but
     * the frame rate is still 60" symptom.
     */
    private static int resetFlags = BgfxNative.RESET_VSYNC;

    /** bgfx's {@code Resolution::maxFrameLatency} in force; see {@link #resetFlags}. */
    private static int maxFrameLatency = 2;

    /**
     * The render scale the live swapchain was created at.
     *
     * <p>Tracked separately from {@link ThermiteConfig#renderScale()} so a change can
     * be detected: the config is the request, this is what bgfx is actually running
     * at. They differ between a slider movement and the {@code bgfx_reset} that
     * applies it.
     */
    private static int appliedRenderScale = 100;

    /**
     * The drawable width for a native width at a render scale.
     *
     * <p>Rounded up rather than down: a drawable smaller than the exact ratio is
     * upscaled more than asked for, and it also means the extreme case cannot round
     * to zero. Floored at 1 so a 1-pixel window cannot produce an invalid size.
     *
     * <p>Scale 100 is handled separately and returns the native size exactly. That
     * keeps the default path byte-identical to the pre-scaling behaviour: the same
     * number reaches {@code bgfx_init}, so nothing about a 100% frame changes.
     *
     * <p>Public so the settings screen can print the resolution a given scale would
     * actually request. Computing it a second time there would eventually disagree
     * with this rounding, and the label would then promise a size the drawable does
     * not have.
     */
    public static int drawableSize(int nativeSize, int scale) {
        if (scale >= 100) return Math.max(1, nativeSize);
        // Ceiling division: (n * s + 99) / 100.
        return Math.max(1, (nativeSize * scale + 99) / 100);
    }

    /**
     * {@code RESET_VSYNC} or nothing, from a vsync preference.
     *
     * <p>Deliberately not a general flags builder: {@code RESET_CAPTURE} must never
     * appear here (it blanks the window on Metal; see {@link #init}), so the only
     * decision this makes is whether to include the vsync bit.
     */
    private static int resetFlagsFor(boolean vsync) {
        return vsync ? BgfxNative.RESET_VSYNC : 0;
    }

    /**
     * Clamps frame latency to the range the Metal backend will honour.
     *
     * <p>Read from {@code SwapChainMtl::resize}, which does
     * {@code setMaximumDrawableCount(bx::clamp(maxFrameLatency != 0 ? maxFrameLatency
     * : BGFX_CONFIG_MAX_FRAME_LATENCY, 2, 3))}. The lower bound is <b>2</b>: a
     * configured 1 is silently promoted, so clamping to 1 here would let the log
     * report a value the backend never used.
     */
    private static int clampLatency(int value) {
        return Math.max(2, Math.min(3, value));
    }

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
     * The window's true width in pixels, which is what the display receives.
     *
     * <p>The pair to show in the UI: "renders 1920x1080, presents {@code nativeWidth}
     * wide". Before init this is 0, and the caller should fall back to
     * {@link #backbufferWidth()}.
     */
    public static int nativeWidth() { return nativeWidth; }

    /** The window's true height in pixels; see {@link #nativeWidth()}. */
    public static int nativeHeight() { return nativeHeight; }

    /** The render scale the live swapchain was created at, as a percentage. */
    public static int activeRenderScale() { return appliedRenderScale; }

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

        nativeWidth = Math.max(1, width);
        nativeHeight = Math.max(1, height);
        appliedRenderScale = ThermiteConfig.renderScale();
        backbufferWidth = drawableSize(nativeWidth, appliedRenderScale);
        backbufferHeight = drawableSize(nativeHeight, appliedRenderScale);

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
        // VSync is configurable, and on Metal it is the ONLY thing that caps the
        // frame rate: the backend forwards this bit straight to
        // `CAMetalLayer.setDisplaySyncEnabled` (renderer_mtl.cpp, ~4973 in
        // SwapChainMtl::resize), so with it cleared `nextDrawable` stops waiting for
        // the display and the frame rate is bounded only by the GPU and by
        // maxFrameLatency below.
        //
        // Do NOT add RESET_CAPTURE here. In the Metal backend that flag allocates a
        // persistent off-screen capture target and diverts every frame's colour
        // attachment into it (renderer_mtl.cpp, setFrameBuffer:
        // `m_screenshotTarget != NULL ? m_screenshotTarget : currentDrawableTexture()`),
        // so `nextDrawable()` is never called, `m_drawableTexture` stays null, and
        // flip() returns early because `needPresent` is false. The result is a
        // black window with successful submits and no crash. RESET_CAPTURE is for
        // video capture via CallbackI::captureFrame; screenshots do not need it —
        // bgfx allocates a screenshot target on demand for one frame.
        resetFlags = resetFlagsFor(ThermiteConfig.vsync());
        res.set(ValueLayout.JAVA_INT, BgfxNative.RES_OFF_RESET, resetFlags);
        res.set(ValueLayout.JAVA_BYTE, BgfxNative.RES_OFF_NUM_BACK_BUFFERS, (byte) 1);
        // How many frames may be in flight before bgfx_frame blocks. 0 would mean
        // "bgfx's default", which on Metal is BGFX_CONFIG_MAX_FRAME_LATENCY; it is
        // set explicitly so the value in the config is the one in effect.
        //
        // This is the one place the value can be set: Context::reset never writes
        // maxFrameLatency (see BgfxContext.applyVideoSettings), so a change in the
        // settings screen takes effect at the next start, not immediately.
        maxFrameLatency = clampLatency(ThermiteConfig.maxFrameLatency());
        res.set(ValueLayout.JAVA_BYTE, BgfxNative.RES_OFF_MAX_FRAME_LATENCY,
                (byte) maxFrameLatency);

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
            // The world can only move offscreen if its targets actually exist; a
            // failure here falls back to drawing the world straight to the
            // backbuffer, which is the vanilla path and still a picture.
            packWorldActive = PackGbuffer.ensure(backbufferWidth, backbufferHeight);
            LOG.info("pack world target: {} ({})",
                    packWorldActive ? "offscreen gbuffer" : "backbuffer (vanilla path)",
                    PackGbuffer.describe());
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

    /**
     * Picks up a native-resolution change; bgfx owns the swapchain, so this is the
     * only path.
     *
     * <p>Takes the <b>window</b> size in pixels, not the drawable size. The drawable
     * is derived from it via the render scale, which is what keeps this method's
     * meaning stable regardless of the scale in force.
     */
    public static void resize(int width, int height) {
        if (!initialised) return;
        int nw = Math.max(1, width);
        int nh = Math.max(1, height);
        if (nw == nativeWidth && nh == nativeHeight) return;

        nativeWidth = nw;
        nativeHeight = nh;
        applySwapchainSize();
    }

    /**
     * Recreates the swapchain at the size implied by the current native size and
     * render scale, and re-sizes everything that depends on it.
     *
     * <p>The single place that turns "how big is the window" plus "what scale is
     * selected" into a reset, so a window resize and a scale change cannot diverge:
     * both arrive here and both end up at the same three consequences — the drawable
     * size, the main view's rect, and the pack's targets.
     */
    private static void applySwapchainSize() {
        appliedRenderScale = ThermiteConfig.renderScale();
        backbufferWidth = drawableSize(nativeWidth, appliedRenderScale);
        backbufferHeight = drawableSize(nativeHeight, appliedRenderScale);

        // Reset with the flags in force, NOT a hardcoded RESET_VSYNC.
        //
        // This is the path F11 fullscreen takes, and it is where the "vsync off
        // but still locked to 60" bug lived: Metal's SwapChainMtl::resize reads
        // these flags and applies them to CAMetalLayer.displaySyncEnabled, so
        // re-applying RESET_VSYNC here silently turned vsync back on for every
        // subsequent frame. RESET_CAPTURE still never appears; see init().
        //
        // The size passed is the DRAWN size, not the window size. bgfx calls
        // CAMetalLayer::setDrawableSize with it and the layer keeps its own bounds,
        // so the compositor stretches the smaller drawable across the window. That
        // is the entire render-scale mechanism.
        issueReset(backbufferWidth, backbufferHeight);
        BgfxNative.setViewRect(VIEW_MAIN, 0, 0, backbufferWidth, backbufferHeight);
        // The pack's targets are sized to the viewport, so they are rebound to the
        // new size here. bgfx_create_frame_buffer rejects attachments that disagree
        // on dimensions, and a stale-size frame buffer would render the world at the
        // old resolution into a corner of the new one.
        if (PackGbuffer.isReady()) {
            PackGbuffer.resetFailure();
            PackGbuffer.ensure(backbufferWidth, backbufferHeight);
        }
        LOG.info("bgfx reset: window {}x{} drawable {}x{} (scale {}%, reset=0x{} "
                        + "maxFrameLatency={})",
                nativeWidth, nativeHeight, backbufferWidth, backbufferHeight,
                appliedRenderScale, Integer.toHexString(resetFlags), maxFrameLatency);
    }

    /**
     * Re-applies vsync and the render scale from the config to the live swapchain.
     *
     * <p>Called by the video settings screen after a change. Either of them can only
     * take effect through {@code bgfx_reset} — Metal reads both from the resolution
     * struct in {@code SwapChainMtl::resize} and there is no separate setter — so
     * this issues one reset at the current window size with whatever changed.
     *
     * <p><b>Frame latency is deliberately not touched here.</b> It is not a
     * {@code bgfx_reset} parameter: that call's fourth argument is a
     * <em>texture format</em>, and {@code Context::reset} never writes
     * {@code maxFrameLatency} back into {@code m_init.resolution} (only
     * {@code init} does, via {@code bgfx.cpp}'s {@code _init.resolution.maxFrameLatency}
     * copy). Passing a latency number here was the bug this replaces: 1, 2 and 3
     * are {@code BC2}, {@code BC3} and {@code BC4}, i.e. a compressed-colour
     * swapchain. The latency setting is therefore applied at the next start; see
     * {@link ThermiteConfig#maxFrameLatency()}.
     *
     * <p>Safe to call at any point between frames. It is <em>not</em> safe in the
     * middle of one: {@code Context::reset} clears every view's framebuffer binding
     * ({@code m_view[ii].setFrameBuffer(BGFX_INVALID_HANDLE)}), so a reset after a
     * pass has been configured would send that pass to the backbuffer. Vanilla
     * processes screen input before it renders, so a button callback — which is
     * where this is called from — is always between frames.
     */
    public static void applyVideoSettings() {
        if (!initialised) return;
        int wanted = resetFlagsFor(ThermiteConfig.vsync());
        boolean flagsChanged = wanted != resetFlags;
        boolean scaleChanged = ThermiteConfig.renderScale() != appliedRenderScale;
        if (!flagsChanged && !scaleChanged) {
            // bgfx's reset is not free and it early-outs on an identical request
            // anyway; skipping it here keeps the log honest about what changed.
            return;
        }
        resetFlags = wanted;
        applySwapchainSize();
        LOG.info("applied vsync={} renderScale={}% (reset=0x{})", ThermiteConfig.vsync(),
                appliedRenderScale, Integer.toHexString(resetFlags));
    }

    /**
     * Issues {@code bgfx_reset} at the given size with the flags in force.
     *
     * <p>The one place a reset is issued, so the texture-format argument is stated
     * once: {@link BgfxNative#reset} passes {@code TextureFormat::Count}, meaning
     * "keep the format already in force". See
     * {@link BgfxNative#reset} for why anything else is a colour format rather than
     * a frame latency.
     *
     * <p>Must not be called while a frame is being recorded; see
     * {@link #applyVideoSettings}.
     */
    private static void issueReset(int w, int h) {
        BgfxNative.reset(w, h, resetFlags);
    }

    /** True when the swapchain is currently presenting with vsync; for the UI. */
    public static boolean vsyncActive() {
        return (resetFlags & BgfxNative.RESET_VSYNC) != 0;
    }

    /** Frame latency bgfx is using; for the UI. */
    public static int frameLatencyActive() {
        return maxFrameLatency;
    }

    /**
     * Checks the window's framebuffer size and resizes bgfx if it changed.
     *
     * <p>Exists because nothing else does: vanilla reports a resize through
     * {@code Window}, but the bgfx swapchain is not connected to that, so before
     * this an F11 fullscreen switch left the swapchain at the old size and the
     * world was drawn stretched into a corner (or the frame rate looked capped,
     * because the resize path that would have re-applied the flags never ran).
     * Called once per frame from {@link #frame()}, where a single GLFW query is
     * negligible.
     */
    public static void pollWindowSize() {
        if (!initialised || windowHandle == 0L) return;
        int[] fbw = new int[1];
        int[] fbh = new int[1];
        org.lwjgl.glfw.GLFW.glfwGetFramebufferSize(windowHandle, fbw, fbh);
        if (fbw[0] <= 0 || fbh[0] <= 0) return;
        resize(fbw[0], fbh[0]);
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
        if (routeClearToGbuffer(BgfxNative.CLEAR_COLOR | BgfxNative.CLEAR_DEPTH,
                pendingClearColour, 1.0f)) {
            return;
        }
        if (suppressBackbufferClear()) return;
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
        if (routeClearToGbuffer(BgfxNative.CLEAR_COLOR | BgfxNative.CLEAR_DEPTH,
                pendingClearColour, depth)) {
            return;
        }
        if (suppressBackbufferClear()) return;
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
        // Depth-only, so it never claims the colour clear: vanilla uses this
        // mid-frame to reset depth before the sky, and routing it to the gbuffer
        // gives the sky the far plane it expects. The presented target has no
        // depth attachment of its own to clear.
        if (routeClearToGbuffer(BgfxNative.CLEAR_DEPTH, pendingClearColour, depth)) return;
        if (suppressBackbufferClear()) return;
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
        if (suppressBackbufferClear()) return;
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

    /**
     * Shadow-map dump state.
     *
     * <p>Independent of the chains above because it answers a question none of them
     * can: whether anything was ever written into the shadow map. "A shadow covers
     * everything" has two causes that need opposite fixes — the map is empty (no
     * caster reached it, so every sample compares against the cleared 1.0 and reads
     * ... whatever) or the map has content but the lookup coordinate is wrong. Only
     * a readback separates them.
     *
     * <p>Dumps {@code shadowcolor0} rather than the depth attachment: bgfx's
     * read-back path blits through an RGBA8 staging texture, and a D32F source
     * cannot be blitted into it. The colour attachment holds the same draws'
     * coverage, so "is the map non-empty" is answered equally well — where the
     * depth target is the one that is empty, this reads black everywhere.
     */
    private static boolean shadowDumpStarted;
    private static boolean shadowDumpDone;

    /**
     * The previous frame's shadow tally, captured before {@link PackShadow#beginFrame}
     * resets it; see {@link #frame()}.
     *
     * <p>Same reasoning as {@link #peakViewsLastFrame}, and the same bug was
     * measured: reporting the live counter from the periodic log always printed
     * zero, which reads as "the map is never written" when in fact it is.
     */
    private static int shadowDrawsLastFrame;
    private static boolean shadowDrewLastFrame;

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
     * Worst-case frame timings since the last report, in milliseconds.
     *
     * <p>Accumulated every frame rather than sampled once per report interval. The
     * report runs every 300 frames, so a single reading describes whichever frame
     * the counter happened to stop on: a scene that alternates between 280 and
     * 70 fps reports one or the other, and there is no way to tell which from the
     * log. Averages are worse — they hide the low end, which is the number a player
     * actually feels. The maximum over the window is what makes a dip visible.
     */
    private static double winCpuFrameMax;
    private static double winCpuSubmitMax;
    private static double winGpuFrameMax;
    private static int winNumDrawMax;

    /** Resets the window aggregates; called each time they are reported. */
    private static void resetWindowMaxima() {
        winCpuFrameMax = 0;
        winCpuSubmitMax = 0;
        winGpuFrameMax = 0;
        winNumDrawMax = 0;
    }

    /**
     * Frame duration, in milliseconds, at which a frame is reported as a hitch.
     *
     * <p>250 ms by default. That is deliberately far above "one dropped frame":
     * measured over a 90 s session, a 33 ms threshold produced 87 lines, which is
     * log spam rather than a diagnostic. The symptom being chased is a 2-second
     * freeze, and 250 ms catches that whole class (5 lines in the same session)
     * while staying quiet on a merely busy frame.
     *
     * <p>Override with {@code -Dthermite.hitchMs=N} (or {@code -PhitchMs=N}); a
     * value of 0 or less disables the report entirely. Lower it only when the
     * question is about sub-100 ms stutter, and expect the log volume to rise
     * accordingly.
     */
    private static final double HITCH_MS =
            Integer.getInteger("thermite.hitchMs", 250);

    /**
     * JVM GC time and collection count at the previous hitch report.
     *
     * <p>Deltas, not absolutes: what matters is how much collection happened
     * <em>during</em> the frame that just stalled, not how much has happened since
     * startup. Comparing two consecutive hitch reports rather than every frame
     * keeps the {@code GarbageCollectorMXBean} reads to the handful of frames that
     * are actually interesting.
     */
    private static long hitchGcMillis = -1;
    private static long hitchGcCount = -1;

    /**
     * Total JVM collection time and count across all collectors, or {-1, -1}.
     *
     * <p>Summed over every collector rather than read from one: G1 reports several
     * beans ("G1 Young Generation", "G1 Old Generation", ...) and any of them can be
     * the one that stalled the frame. Reading a single named bean would miss the
     * pause in exactly the case that matters.
     *
     * <p>Returns {-1, -1} when the management API is unavailable. The caller must
     * treat that as "unknown", not as "no collection" — a diagnostic that silently
     * reports zero and is believed is worse than one that admits it does not know.
     */
    private static long[] gcTotals() {
        try {
            long millis = 0;
            long count = 0;
            for (var bean : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
                long t = bean.getCollectionTime();
                long c = bean.getCollectionCount();
                // -1 means "not supported by this collector"; adding it would
                // corrupt the total for every other collector.
                if (t > 0) millis += t;
                if (c > 0) count += c;
            }
            return new long[]{millis, count};
        } catch (Throwable t) {
            return new long[]{-1, -1};
        }
    }

    /**
     * Logs one line attributing a slow frame, at the moment it happens.
     *
     * <p>The pair {@code cpuFrame}/{@code cpuSubmit} is the whole point of the line.
     * They answer different questions and their <em>ratio</em> is the diagnostic:
     *
     * <ul>
     *   <li>Both large and nearly equal — the render thread was not running for most
     *       of the frame. Combined with a GC-time delta of comparable size, that is a
     *       stop-the-world pause inside the submission window. Without a GC delta it
     *       is the OS descheduling the thread: swap-in, another process, or the
     *       window server blocking {@code nextDrawable}.</li>
     *   <li>{@code cpuFrame} large, {@code cpuSubmit} small — the JVM was running but
     *       not submitting: the game thread (ticking, chunk meshing, the integrated
     *       server) occupied the frame, and the renderer was never the problem.</li>
     *   <li>{@code gpuFrame} large — genuinely GPU-bound. Not a hitch in the sense
     *       being chased here, but reported so it is not mistaken for one.</li>
     * </ul>
     *
     * <p>Draw counts are included because a hitch on a frame with a normal draw count
     * cannot be per-draw cost, which rules out the submission path without any
     * further measurement.
     */
    private static void reportHitch(double cpuFrame, double cpuSubmit, int numDraw,
                                    int drawCallsPeak) {
        long[] gc = gcTotals();
        String gcPart;
        if (gc[0] < 0) {
            gcPart = "gc=unavailable";
        } else if (hitchGcMillis < 0) {
            // First hitch since startup: no baseline to delta against, so report the
            // absolute totals. They are still useful — a total in the multiple seconds
            // early in a session is itself the finding.
            gcPart = String.format(Locale.ROOT, "gcTotal=%dms/%dCollections", gc[0], gc[1]);
        } else {
            long dMillis = gc[0] - hitchGcMillis;
            long dCount = gc[1] - hitchGcCount;
            // Classify rather than just print the numbers: the delta is the number the
            // reader would otherwise have to compare against cpuFrame by hand.
            String verdict;
            if (dMillis >= (long) (cpuFrame * 0.6)) {
                verdict = "JVM PAUSED for most of it";
            } else if (dMillis >= 10) {
                verdict = "JVM paused for part of it";
            } else {
                verdict = "NOT a JVM pause";
            }
            gcPart = String.format(Locale.ROOT, "gcSinceLastHitch=%dms/%dCollections (%s)",
                    dMillis, dCount, verdict);
        }
        hitchGcMillis = gc[0];
        hitchGcCount = gc[1];

        double submitShare = cpuFrame > 0 ? 100.0 * cpuSubmit / cpuFrame : 0.0;
        String regions = regionBreakdown();
        // Log format: when regions is empty the line ends with `| <gcPart>`;
        // when non-empty, the regions are appended between window state and GC.
        if (regions.isEmpty()) {
            LOG.warn("HITCH frame {}: cpuFrame={}ms cpuSubmit={}ms ({}% of frame) "
                            + "numDraw={} drawCallsPeak={} window={} | {}",
                    framesPresented,
                    String.format(Locale.ROOT, "%.1f", cpuFrame),
                    String.format(Locale.ROOT, "%.1f", cpuSubmit),
                    String.format(Locale.ROOT, "%.0f", submitShare),
                    numDraw, drawCallsPeak, windowState(), gcPart);
        } else {
            LOG.warn("HITCH frame {}: cpuFrame={}ms cpuSubmit={}ms ({}% of frame) "
                            + "numDraw={} drawCallsPeak={} window={} {} | {}",
                    framesPresented,
                    String.format(Locale.ROOT, "%.1f", cpuFrame),
                    String.format(Locale.ROOT, "%.1f", cpuSubmit),
                    String.format(Locale.ROOT, "%.0f", submitShare),
                    numDraw, drawCallsPeak, windowState(), regions, gcPart);
        }
    }

    /**
     * The window's visibility, focus and iconified state, as one short string.
     *
     * <p>Included in the hitch line because a hidden or unfocused window is the
     * leading untested explanation for a frame rate that collapses by 10x and stays
     * there: macOS throttles {@code CAMetalLayer} presentation for a window it does
     * not consider visible, which shows up as a large {@code waitSubmit} with an idle
     * CPU and GPU — measured here at 27 fps with {@code waitSubmit=31.5ms} on a 33 ms
     * frame, versus 300 fps seconds earlier with no draw-count or client-side change.
     *
     * <p>Nothing else in the client queries these attributes, so without this the
     * hypothesis cannot be confirmed or dismissed from a log. Queried only on a hitch
     * (or the periodic report), never per frame: three GLFW calls are cheap but
     * pointless when nothing is wrong.
     *
     * <p>{@code unknown} when the window handle is not available yet, which is honest
     * about a missing measurement rather than reporting a misleading {@code false}.
     */
    static String windowState() {
        if (windowHandle == 0L) return "unknown";
        try {
            boolean visible = org.lwjgl.glfw.GLFW.glfwGetWindowAttrib(
                    windowHandle, org.lwjgl.glfw.GLFW.GLFW_VISIBLE) != 0;
            boolean focused = org.lwjgl.glfw.GLFW.glfwGetWindowAttrib(
                    windowHandle, org.lwjgl.glfw.GLFW.GLFW_FOCUSED) != 0;
            boolean iconified = org.lwjgl.glfw.GLFW.glfwGetWindowAttrib(
                    windowHandle, org.lwjgl.glfw.GLFW.GLFW_ICONIFIED) != 0;
            return String.format(Locale.ROOT, "visible=%s focused=%s iconified=%s",
                    visible, focused, iconified);
        } catch (RuntimeException e) {
            return "unknown";
        }
    }

    // ------------------------------------------------------------------ frame-time regions

    /**
     * Named regions on the render thread, measured by
     * {@link #beginRegion} / {@link #endRegion}. Order in the enum is the order
     * they appear in the report.
     *
     * <p>One slot per region, not a stack. The hitch attribution needs a flat
     * "how long did the upload pass take" answer, not nested scopes, and a stack
     * would force every call site to pair correctly under exceptions. A flat
     * table with {@code accumulate} on entry and {@code record} on exit means a
     * missed endRegion only fails to record that one region for one frame, which
     * the next region simply starts with a stale reading — easier to reason about
     * than a corrupted stack.
     */
    public enum FrameRegion {
        /** Time inside {@code LevelRenderer.renderLevel} before upload pass. */
        LEVEL_BEFORE_UPLOADS,
        /** Time inside {@code LevelRenderer.renderLevel} after upload pass. */
        LEVEL_AFTER_UPLOADS,
        /** Vanilla game thread / everything not in {@code renderLevel}. */
        GAME_THREAD_OTHER,
        /** {@code BgfxContext.frame()} — submit path. */
        SUBMIT
    }

    /** Start timestamps, indexed by {@link FrameRegion#ordinal()}. -1 = idle. */
    private static final long[] regionStartNanos = new long[FrameRegion.values().length];

    /** Per-frame deltas, in nanoseconds, indexed by region ordinal. */
    private static final long[] regionDeltaNanos = new long[FrameRegion.values().length];

    /** When the current frame started, in nanoseconds. */
    private static long frameStartNanos;

    /** Current frame number for the timing log. */
    private static long regionFrame;

    /**
     * Marks the start of a named region on the render thread.
     *
     * <p>Called from mixins that bracket the parts of Minecraft's frame loop the
     * hitch analysis cares about. The current frame number is taken from the
     * argument so the region lifecycle is independent of {@link #frame()} having
     * already run for this frame — the mixin fires during the render frame, before
     * the present-time {@code BgfxContext.frame()} call.
     *
     * <p>{@code nanoTime} is ~25 ns. Five region pairs per frame is ~250 ns,
     * negligible next to the work they bracket.
     */
    public static void beginRegion(FrameRegion region, long frameNumber) {
        regionStartNanos[region.ordinal()] = System.nanoTime();
        if (region == FrameRegion.LEVEL_BEFORE_UPLOADS) {
            // First region of the frame: anchor the whole timing window here.
            frameStartNanos = regionStartNanos[region.ordinal()];
            regionFrame = frameNumber;
            for (int i = 0; i < regionDeltaNanos.length; i++) regionDeltaNanos[i] = 0;
        }
    }

    /**
     * Marks the end of a named region, accumulating its wall time.
     *
     * <p>Ignores a stray end before a matching begin: a region whose start
     * timestamp is -1 is left alone. That is the "missed begin is harmless"
     * guarantee documented at {@link FrameRegion}.
     */
    public static void endRegion(FrameRegion region) {
        long start = regionStartNanos[region.ordinal()];
        if (start < 0) return;
        long delta = System.nanoTime() - start;
        regionDeltaNanos[region.ordinal()] += delta;
        regionStartNanos[region.ordinal()] = -1L;
    }

    /**
     * Returns the start time the per-upload timing site should read, or {@code 0}
     * to disable the per-upload path entirely.
     *
     * <p>Implemented as a function rather than a static field so the encoder's
     * own check (`!= 0L`) is the gating test — no second branch in the hot path.
     * Returns {@code 0} when {@link #TIMING_ENABLED} is false, and the current
     * {@link System#nanoTime()} otherwise. The returned value is the {@code t0}
     * the caller's {@code try}/{@code finally} subtracts from.
     *
     * <p>Only the per-upload path uses this; the wider region timer is gated by
     * its own mixin-side check.
     */
    public static long timingUploadNanos() {
        return TIMING_ENABLED ? System.nanoTime() : 0L;
    }

    /**
     * Master switch for the per-upload timing site. Read once at class load so the
     * JIT can fold the branch.
     *
     * <p>Default off because the call site runs once per chunk section per frame,
     * and a nanoTime pair plus an instance increment, while small, is not free. Set
     * via {@code -Dthermite.timing=true} (Gradle: {@code -Ptiming}) for the run
     * whose hitch line is being interpreted.
     */
    private static final boolean TIMING_ENABLED =
            Boolean.getBoolean("thermite.timing");

    /**
     * Records one upload's wall time and byte count.
     *
     * <p>Called from {@link BgfxCommandEncoder#writeToBuffer} in a
     * {@code try}/{@code finally} so a throw is still attributed. The encoder
     * checks {@link #timingUploadNanos()} before calling here, so this method
     * can be unconditional — but the upload count and bytes are still useful
     * even when the timing flag is off, so we accept the cost unconditionally
     * and gate only the {@code System.nanoTime} read at the call site.
     *
     * <p>Counters live in {@link #counterNames} / {@link #counterValues} and are
     * flushed by {@link #regionBreakdown()} on the next hitch report.
     */
    public static void recordSectionUpload(long nanos, long bytes) {
        // Cheap: two additions and a counter increment. No String per call —
        // the names "sectionUploadNanos" / "sectionUploadCount" / "sectionUploadBytes"
        // are only emitted when a hitch line asks for the breakdown, which is
        // infrequent.
        sectionUploadNanosTotal += nanos;
        sectionUploadCount++;
        sectionUploadBytesTotal += bytes;
    }

    private static long sectionUploadNanosTotal;
    private static long sectionUploadCount;
    private static long sectionUploadBytesTotal;

    /**
     * Reports the per-upload counters recorded this frame, or empty when nothing
     * uploaded.
     *
     * <p>Called by {@link #regionBreakdown()} after the main region table. Clears
     * the counters so the next frame starts at zero — important when many frames
     * have zero uploads and the next hitch report is delayed.
     */
    private static String sectionUploadLine() {
        if (sectionUploadCount == 0) return "";
        long nanos = sectionUploadNanosTotal;
        long count = sectionUploadCount;
        long bytes = sectionUploadBytesTotal;
        sectionUploadNanosTotal = 0;
        sectionUploadCount = 0;
        sectionUploadBytesTotal = 0;
        return String.format(Locale.ROOT,
                " uploads=count=%d bytes=%d totalTime=%.1fms avg=%.3fms",
                count, bytes, nanos / 1_000_000.0,
                (nanos / 1_000_000.0) / Math.max(1, count));
    }

    /**
     * Records an integer counter for the frame — uploads, draw calls, anything.
     *
     * <p>Counters are reported alongside the region breakdown in the hitch line.
     * They are not reset until {@link beginRegion} starts the next frame's
     * {@code LEVEL_BEFORE_UPLOADS} region, so a counter recorded from a mixin can
     * land any time in the frame.
     */
    public static void recordCounter(String name, long value) {
        counterNames.add(name);
        counterValues.add(value);
    }

    private static final java.util.ArrayList<String> counterNames = new java.util.ArrayList<>(8);
    private static final java.util.ArrayList<Long> counterValues = new java.util.ArrayList<>(8);

    /**
     * Reports a one-line breakdown for a slow frame.
     *
     * <p>Called from {@link #frame()} after the {@link GarbageCollectorMXBean}
     * reading in {@link #reportHitch}. The mixin-populated regions are the answer
     * to the open question in {@code docs/frame-hitches.md}: when {@code cpuSubmit}
     * is small and GC is small, where did the time go? If {@code UPLOADS} is large,
     * chunk meshing/upload is the cause; if it is small, the time is on the game
     * thread outside {@code renderLevel}.
     *
     * <p>The threshold here is independent of {@link #HITCH_MS}: even a normal
     * frame whose upload pass took 30 ms is interesting, because it shows the
     * path is expensive per-call without yet being the cause of a hitch. The
     * default {@code 20.0} catches the case where the upload pass itself dominates
     * a frame, before bgfx has finished its submission.
     */
    private static final double REGION_REPORT_MS = 20.0;

    /**
     * Per-frame regions as a short string, or empty if nothing interesting happened.
     */
    static String regionBreakdown() {
        StringBuilder sb = new StringBuilder();
        long submitNanos = regionDeltaNanos[FrameRegion.SUBMIT.ordinal()];
        boolean any = false;
        for (long v : regionDeltaNanos) if (v / 1_000_000.0 >= REGION_REPORT_MS) { any = true; break; }
        String uploads = sectionUploadLine();
        if (!any && counterNames.isEmpty() && uploads.isEmpty()) return "";
        sb.append("regions=[");
        boolean first = true;
        appendRegion(sb, "beforeUploads", regionDeltaNanos[FrameRegion.LEVEL_BEFORE_UPLOADS.ordinal()], first); first = false;
        appendRegion(sb, "afterUploads", regionDeltaNanos[FrameRegion.LEVEL_AFTER_UPLOADS.ordinal()], first); first = false;
        appendRegion(sb, "submit", submitNanos, first);
        sb.append("]");
        if (!counterNames.isEmpty()) {
            sb.append(" counters=[");
            for (int i = 0; i < counterNames.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(counterNames.get(i)).append('=').append(counterValues.get(i));
            }
            counterNames.clear();
            counterValues.clear();
            sb.append(']');
        }
        // Per-upload counters land here (count, bytes, total ms, avg ms). Always
        // emitted when at least one upload fired this frame — even a non-hitch
        // frame's report uses this method, but the hitch line is the one that
        // proves or disproves the upload-churn hypothesis. The `uploads=` prefix
        // matches the `regions=[` / `counters=[` framing, so a reader skimming the
        // hitch line can find the number without a key.
        if (!uploads.isEmpty()) sb.append(uploads);
        return sb.toString();
    }

    private static void appendRegion(StringBuilder sb, String name, long nanos, boolean first) {
        if (nanos / 1_000_000.0 < REGION_REPORT_MS) return;
        if (!first) sb.append(',');
        sb.append(name).append('=').append(String.format(Locale.ROOT, "%.1fms", nanos / 1_000_000.0));
    }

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

        // Pick up a framebuffer-size change (F11 fullscreen, a window drag) before
        // anything is drawn. Nothing else reports it: vanilla's resize goes through
        // Window, and the bgfx swapchain is not wired to that.
        pollWindowSize();
        sampleFps();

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

        // Shadow-map dump. Gated on its own property; see the field note for what
        // question it answers and why the colour attachment is the one dumped.
        long shadowDumpFrame = Long.getLong("thermite.shadowDump", -1);
        if (shadowDumpFrame >= 0) {
            if (shadowDumpStarted) {
                int r = BgfxNative.pollTextureDump();
                if (r != 0) {
                    LOG.info("shadow map dump {} (drawsLastFrame={})",
                            r > 0 ? "written to shadow-color0.tga"
                                  : "FAILED (read never completed)",
                            shadowDrawsLastFrame);
                    shadowDumpStarted = false;
                    shadowDumpDone = true;
                }
            } else if (!shadowDumpDone && framesPresented >= shadowDumpFrame) {
                int h = PackShadow.colourTexture(0);
                if (h == 0 || h == BgfxNative.INVALID_HANDLE) {
                    if (!shadowDumpDone) {
                        LOG.warn("shadow map dump skipped: no colour attachment "
                                + "(shadows off, map failed to create)");
                        shadowDumpDone = true;
                    }
                } else {
                    shadowDumpStarted = BgfxNative.beginTextureDump(
                            h, 2048, 2048, BLIT_VIEW,
                            java.nio.file.Path.of(System.getProperty("user.dir"),
                                    "shadow-color0"));
                    LOG.info("shadow map dump started={} at frame {} (handle=0x{} drawsLastFrame={})",
                            shadowDumpStarted, framesPresented,
                            Integer.toHexString(h), shadowDrawsLastFrame);
                }
            }
        }

        // A frame that records world passes but never records a "GUI " pass (the
        // debug HUD disabled, a screenshot-only frame, or a dimension transition)
        // never calls beginOverlayPhase, so the chain and the present copy both
        // still have to happen here.
        //
        // This runs BEFORE the view-id reset below. allocView() hands out ascending
        // ids from a per-frame counter, and by this point the world's passes have
        // consumed 0..N; resetting first would hand the chain id 0 and make it
        // collide with a world pass's view, so at frame time only one of the two
        // would survive.
        if (BgfxContext.packWorldTarget() && !BgfxContext.isOverlayPhase() && worldDrawn) {
            PackComposite.runChain();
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

        // Start next frame's shadow pass, which has to claim view id 0.
        //
        // The id is what makes the whole approach work: bgfx runs views in ascending
        // order, and a draw is recorded into a view at submit time, so giving the
        // shadow pass the lowest id and submitting each caster inline (while its
        // world pass is recorded) means the map is complete before any gbuffer pass
        // samples it — with no draw recording or replay. Doing this after the reset
        // above is therefore required, not incidental: before it, the shadow view
        // would be numbered from the previous frame's counter and would run after
        // the gbuffer.
        //
        // Only when a pack's world target is active. Without one there are no
        // gbuffer passes, nothing samples shadowtex, and allocating a view plus two
        // 2048² colour targets and a 16 MiB depth map would be pure cost.
        //
        // Snapshot the previous frame's shadow tally BEFORE beginFrame() clears it.
        // beginFrame() runs at the end of the frame (it must, to claim view 0 for
        // the next one) and resets the counters there, so the periodic log below —
        // also at the end of the frame, but after this point — read 0 on every
        // frame regardless of what the map received. That is the same trap this
        // file documents for peakViews, and it cost a run: "draws=0" looked like
        // proof the map was empty while the readback held 129k written texels.
        shadowDrawsLastFrame = PackShadow.drawCount();
        shadowDrewLastFrame = PackShadow.drewAnything();

        if (packWorldTarget()) {
            float[] camera = PackUniformMap.cameraPosition();
            // NaN when there is no level: the matrices are only used to place
            // geometry, and a NaN sun angle would make every shadow coordinate NaN,
            // which reads as "everything shadowed". Zero is a valid midnight-ish
            // orientation that draws a plausible (wrong) map instead.
            float sunAngle = PackUniformMap.sunAngle();
            if (Float.isNaN(sunAngle)) sunAngle = 0.0f;
            PackShadow.beginFrame(sunAngle, camera[0], camera[1], camera[2]);
        }
        // New frame: the world draws first again, and the overlay phase has not
        // begun. Doing this here rather than at the first world pass keeps the two
        // in step even on a frame that records no world pass at all (a menu, or the
        // title screen), where a stale `true` would suppress the presented clear.
        //
        // Captured before the reset because the fallback below needs it: it decides
        // whether there is a world image to copy. Reading the field after the reset
        // always reported false, so that path cleared instead of presenting — a
        // frame that records world passes but no "GUI " label came out black.
        boolean worldDrewThisFrame = worldDrawn;
        overlayPhase = false;
        resetGbufferClear();
        worldDrawn = false;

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

        // Fallback for a frame that records no overlay pass at all — no "GUI "
        // label ever arrives, so beginOverlayPhase() never ran and the presented
        // target was never written. Vanilla's own clears are suppressed while a
        // pack is active, so without this the frame would present whatever the
        // swapchain last held. The copy is a black clear when there is no world,
        // which is the right background for whatever the frame does show.
        if (BgfxContext.packWorldTarget() && !BgfxContext.isOverlayPhase()) {
            int scene = worldDrewThisFrame
                    ? PackGbuffer.sceneColorTexture()
                    : BgfxNative.INVALID_HANDLE;
            Presenter.blit(BgfxContext.VIEW_PRESENT,
                    scene == BgfxNative.INVALID_HANDLE ? 0 : scene,
                    backbufferWidth, backbufferHeight);
        }

        // Return the post chain's ping-pong state to generation 0.
        //
        // The gbuffer always draws into generation 0, so the next frame's first
        // composite stage has to read it. Left where the last stage put it, the next
        // frame would sample the generation before the one the gbuffer just wrote —
        // measured as the whole image lagging a frame. Safe here even though the
        // present blit above has only just been issued: bgfx recorded the texture
        // handle into the blit command at that call, so changing which handle
        // postTexture() returns afterwards does not affect it.
        PackGbuffer.resetFlips();
        // depthtex1's copy is issued once per frame, at the opaque/translucent
        // boundary. Clearing the latch here makes the next frame take its own.
        PackGbuffer.resetOpaqueDepth();

        BgfxNative.frame(false);
        // The submit region is the wall-clock cost of bgfx_frame itself: the path
        // bgfx takes the Java-side draw record through to the command buffer.
        // Distinguish from cpuSubmit (which bgfx reports internally and includes the
        // time bgfx is also blocked on the previous frame's GPU work) — this is
        // the Java thread's view of how long bgfx's frame call holds it.
        endRegion(FrameRegion.SUBMIT);
        framesPresented++;

        // Drain any completed capture readback from the previous frame and, if a
        // screenshot was requested for this frame, queue a blit+readback into a
        // Java-owned staging texture (see BgfxCapture for why this is needed at all).
        if (captureWanted()) {
            BgfxCapture.poll();
            BgfxCapture.maybeCapture(backbufferWidth, backbufferHeight,
                    BgfxTexture.mainColorHandle());
        }

        // Accumulate the frame's timings BEFORE deciding whether to report. The
        // report block is gated on `framesPresented % 300`, so putting this inside it
        // would sample once per 300 frames instead of every frame — which is exactly
        // the flaw being fixed.
        //
        // One bgfx_get_stats call for both the timings and the counters: the pointer
        // is per-frame, and two calls could straddle a frame boundary.
        long stats = BgfxNative.stats();
        double[] timing = BgfxNative.frameTimingsMs(stats);
        if (timing[0] > winCpuFrameMax) winCpuFrameMax = timing[0];
        if (timing[1] > winCpuSubmitMax) winCpuSubmitMax = timing[1];
        if (timing[2] > winGpuFrameMax) winGpuFrameMax = timing[2];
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
        // The draw count is accumulated per frame for the same reason as the
        // timings: a bad frame's draw count is what matters, not the count on
        // whichever frame the report interval happens to end at.
        if (numDraw > winNumDrawMax) winNumDrawMax = numDraw;

        // Attribute a visibly-long frame AT THE MOMENT IT HAPPENS.
        //
        // The once-per-300-frames report below cannot do this. It reports the
        // worst frame of a window that may span four seconds, so by the time the
        // line is printed the evidence of what caused the stall is gone. Worse, a
        // window's worst frame and the GC log can only be correlated by hand, and
        // that correlation has already produced one wrong conclusion.
        //
        // The question this answers exactly: when a frame took over
        // HITCH_MS, did the JVM stop collecting, or was the time spent somewhere
        // else? `GarbageCollectorMXBean` is read here rather than from a log file
        // because it is the same numbers the GC log has, available at the point of
        // use, with no timestamp matching and no dependency on -PgcLog.
        //
        // `cpuSubmit` is reported alongside `cpuFrame` on purpose. They are
        // normally very different (submission is a slice of the frame). When a
        // stop-the-world pause lands inside submission they converge, so seeing
        // both values equal in a hitch line is the signature of a JVM pause rather
        // than slow draw submission. A hitch with a large cpuFrame, a small
        // cpuSubmit and no GC delta points at something outside both — the game
        // thread, the OS scheduler, or the window server — and is a different bug.
        if (timing[0] >= HITCH_MS) {
            reportHitch(timing[0], timing[1], numDraw, drawCallsPeak);
        }

        if (framesPresented % 300 == 0) {
            // Frame timing, to separate "CPU is issuing draws" from "GPU is filling
            // pixels". A frame rate that changes with view direction can be either,
            // and the two have completely different fixes, so it is measured rather
            // than assumed. cpuSubmit is the render thread's submission window and
            // is what batching would lower; gpuFrame is not.
            double[] t = timing;
            // Window aggregates, not a single instant. A once-per-300-frames sample
            // lands on whatever frame the counter happens to stop at, so a scene that
            // swings between 280 and 70 fps reports whichever of the two that frame
            // was — and averaging hides the low end entirely, which is the number
            // that hurts. The extremes over the window are what make a dip visible.
            LOG.info("timing: cpuFrame={}ms cpuSubmit={}ms gpuFrame={}ms waitRender={}ms "
                            + "waitSubmit={}ms | window worst cpuFrame={}ms cpuSubmit={}ms "
                            + "gpuFrame={}ms numDrawMax={}",
                    String.format("%.2f", t[0]), String.format("%.2f", t[1]),
                    String.format("%.2f", t[2]), String.format("%.2f", t[3]),
                    String.format("%.2f", t[4]),
                    String.format("%.2f", winCpuFrameMax),
                    String.format("%.2f", winCpuSubmitMax),
                    String.format("%.2f", winGpuFrameMax),
                    winNumDrawMax);
            resetWindowMaxima();
            if (BgfxRenderPass.DRAW_PROFILE) {
                long calls = Math.max(1, BgfxRenderPass.profCalls);
                LOG.info("drawProfile: calls={} bindVert={}us bindIdx={}us state+uniforms={}us "
                                + "submit={}us shadow={}us | perDraw: bindVert={}ns bindIdx={}ns "
                                + "state={}ns submit={}ns shadow={}ns",
                        BgfxRenderPass.profCalls,
                        BgfxRenderPass.profBindVertex / 1000,
                        BgfxRenderPass.profBindIndex / 1000,
                        BgfxRenderPass.profState / 1000,
                        BgfxRenderPass.profSubmit / 1000,
                        BgfxRenderPass.profShadow / 1000,
                        BgfxRenderPass.profBindVertex / calls,
                        BgfxRenderPass.profBindIndex / calls,
                        BgfxRenderPass.profState / calls,
                        BgfxRenderPass.profSubmit / calls,
                        BgfxRenderPass.profShadow / calls);
                BgfxRenderPass.profBindVertex = BgfxRenderPass.profBindIndex = 0;
                BgfxRenderPass.profState = BgfxRenderPass.profSubmit = 0;
                BgfxRenderPass.profShadow = 0;
                BgfxRenderPass.profCalls = 0;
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
                    // an error. Caps are 4096 per pool. Read from the same stats
                    // pointer the counters above came from.
                    java.util.Arrays.toString(BgfxNative.poolStats(stats)),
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
            // Shadow pass state. Read from the snapshot taken before beginFrame()
            // reset the counters; see shadowDrawsLastFrame. `draws=0` with a map
            // present means no caster reached it, which reads as "everything lit"
            // and is a different bug from a wrong lookup coordinate.
            if (packWorldTarget()) {
                float[] cam = PackUniformMap.cameraPosition();
                LOG.info("shadow: {} drewLastFrame={} drawsLastFrame={} cam=({}, {}, {}) sun={}",
                        PackShadow.describe(), shadowDrewLastFrame, shadowDrawsLastFrame,
                        cam[0], cam[1], cam[2], PackUniformMap.sunAngle());
            }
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

    // ------------------------------------------------------------------ fps

    /** Timestamp of the last FPS sample, in {@link System#nanoTime()} units. */
    private static long fpsSampleAt;

    /** Frames counted since {@link #fpsSampleAt}. */
    private static int fpsFrames;

    /** Smoothed frames-per-second, updated once per second. */
    private static double fps;

    /**
     * Updates the FPS estimate about once a second.
     *
     * <p>Averaged over a full second rather than per frame: an instantaneous
     * 1/dt reading is noisy enough to be unreadable at 500 FPS, where each frame
     * is 2 ms and a scheduler hiccup swings the number by hundreds. One second is
     * slow enough to be stable and fast enough to see a VSync toggle take effect.
     */
    private static void sampleFps() {
        long now = System.nanoTime();
        if (fpsSampleAt == 0L) {
            fpsSampleAt = now;
            return;
        }
        fpsFrames++;
        long elapsed = now - fpsSampleAt;
        if (elapsed < 1_000_000_000L) return;
        fps = fpsFrames * 1_000_000_000.0 / elapsed;
        fpsFrames = 0;
        fpsSampleAt = now;
    }

    /** Smoothed frames per second, or 0 before the first sample. */
    public static double fps() {
        return fps;
    }

    /** True once an FPS sample has been taken. */
    public static boolean hasFps() {
        return fps > 0.0;
    }

    public static void shutdown() {
        if (!initialised) return;
        initialised = false;
        // Before bgfx_shutdown: destroying a frame buffer after the device is gone
        // hands a dead context an index it no longer owns.
        PackComposite.destroy();
        PackShadow.destroy();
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
