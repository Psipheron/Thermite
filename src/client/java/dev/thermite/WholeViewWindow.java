package dev.thermite;

import com.mojang.blaze3d.platform.NativeImage;

import dev.thermite.glsl.GlslPrep;
import dev.thermite.glsl.MinecraftShaderCorpus;
import dev.thermite.sdl.SdlGpuCommandBuffer;
import dev.thermite.sdl.SdlGpuDevice;
import dev.thermite.sdl.SdlGpuFrameUploads;
import dev.thermite.sdl.SdlGpuGraphicsPipeline;
import dev.thermite.sdl.SdlGpuOffscreenTarget;
import dev.thermite.sdl.SdlGpuRenderPass;
import dev.thermite.sdl.SdlGpuSampler;
import dev.thermite.sdl.SdlGpuShader;
import dev.thermite.sdl.SdlGpuShaderCompiler;
import dev.thermite.sdl.SdlGpuSwapchain;
import dev.thermite.sdl.SdlGpuTexture;
import dev.thermite.sdl.SdlGpuUpload;
import dev.thermite.sdl.SdlGpuWindow;
import dev.thermite.sdl.SdlNative;

import net.minecraft.client.Minecraft;

import org.slf4j.Logger;

import java.io.File;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.HashSet;
import java.util.Set;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Draws the game's world with SDL_GPU into a window SDL itself owns, and
 * presents it through that window's swapchain — the thing the composite
 * renderer only imitates. Nothing here touches Minecraft's OpenGL window: the
 * world in the SDL window comes from Metal, and the game keeps drawing its own
 * frame beside it.
 *
 * <p>This is {@link SdlGpuWindowDemo}'s proven path (claim, show, sync, query
 * the swapchain format, acquire, draw, present) with the cube replaced by
 * {@link WholeViewScene}: the game camera, the visible sections from the frame
 * that is about to render, and the vanilla {@code core/terrain} shaders with the
 * block atlas.
 *
 * <p><b>What the checks here can and cannot show.</b> Frames presented with a
 * swapchain image of the expected size prove the claim→acquire→present path ran.
 * They do not prove what the window's face shows: macOS will not let a process
 * read another window's pixels without Screen Recording permission. The frame
 * content is instead checked by rendering the identical scene — same pipeline
 * settings, same uniforms, same geometry, same viewport — into an offscreen
 * target once, and measuring that: the world is framed by a magenta border the
 * shader never draws, so the fraction of magenta is expected to be the border's
 * share of the frame, and a flat or misplaced image fails that check. Because
 * both paths share {@link WholeViewScene}, a frame that passes offscreen is the
 * frame the swapchain was asked to present.
 *
 * <p><b>The magenta border is also the point.</b> No vanilla sky is magenta, so a
 * window framed in magenta is unambiguously ours rather than the game's own
 * rendering, and the world is drawn inside it at the game window's aspect ratio
 * so the view is not stretched by the SDL window's size.
 *
 * <p><b>One frame per HUD frame.</b> The HUD callback runs after the world's
 * sections for this frame are known and before the game's own HUD draws, which
 * is where a per-frame hook exists that also has the game's frame state. The
 * geometry is rebuilt and re-uploaded only when the visible sections or their
 * vertex counts change, so a still view costs one uniform push set, one pass and
 * one present per frame instead of a 6 MB upload.
 *
 * <p>Gated by {@code -Dthermite.wholeViewWindow=true}
 * ({@code -PthermiteWholeViewWindow}). It reads the save's world, so it refuses
 * to run anywhere but the disposable save named by
 * {@code -Dthermite.testWorld}.
 */
public final class WholeViewWindow {

    static final String ENABLE_PROPERTY = "thermite.wholeViewWindow";

    /**
     * Window size in points, chosen to match the game window's 16:9 aspect so
     * the frame's projection is not stretched. Retina doubles this to pixels;
     * the swapchain size is whatever the window server hands back.
     */
    private static final int WIDTH = 854;
    private static final int HEIGHT = 480;

    /**
     * Where the window is put, in screen points. A known position is what makes
     * "is the window on screen?" answerable from outside the process — two
     * windows of the same size can be told apart by where they are — and it
     * keeps the window off the game's own frame instead of on top of it.
     */
    private static final int WINDOW_X = 60;
    private static final int WINDOW_Y = 60;

    /**
     * Side of the magenta marker square in the top-left corner, in pixels of the
     * presented frame. The marker is the frame's evidence: no vanilla sky is
     * magenta, and its share of the frame is a number the reference check compares
     * against. It used to be a border round the world, which also framed the image
     * and covered the edges of the view; a corner square does not get in the way.
     */
    private static final int MARKER = 64;

    /**
     * Whether to paint the marker square, {@code -Dthermite.marker=true}.
     *
     * <p>Off by default now that it has done its work: it is a diagnostic, and a permanent
     * magenta square in the corner of the player's screen is not something a renderer should
     * leave behind. The reference check still counts magenta, so switching it off keeps the
     * check meaningful - a frame with any magenta in it is still a frame with a stray clear
     * colour in it.
     */
    private static final boolean MARKER_SHOWN =
            Boolean.parseBoolean(System.getProperty("thermite.marker", "false"));

    /** Gap between the marker and the corner, in pixels. */
    private static final int MARKER_INSET = 8;

    /** Clear colour: magenta, which no vanilla sky is. */
    private static final SdlGpuRenderPass.SdlFColor CLEAR =
            new SdlGpuRenderPass.SdlFColor(1f, 0f, 1f, 1f);

    /**
     * Frame at which the offscreen twin of the presented frame is measured. Late
     * enough that the viewpoint teleport has reached the client camera and the
     * sections around it have finished compiling: at frame 60 the camera could
     * still be standing where the player logged in, which is a valid frame but not
     * a representative one.
     */
    /**
     * Which presented frame becomes the reference frame.
     *
     * <p>150 by default - a HUD frame needs no particular amount of world. The debug-layer
     * diagnostic takes it later, because the first frame the world is streamed into is not a
     * frame worth photographing: at 150 this run's reference held 1,179 drawn sections and the
     * picture came out black, which is a fact about the world's streaming, not about the
     * renderer.
     */
    private static final int REFERENCE_FRAME =
            Integer.getInteger("thermite.referenceFrame", 150);

    /** Frames between progress lines. */
    private static final int REPORT_FRAMES = 120;

    /** When the diagnostic opens a screen, chosen to be before the reference frame. */
    private static final int SCREEN_FRAME = 60;

    /**
     * Least time between geometry rebuilds, in milliseconds.
     *
     * <p>Packing a frame's meshes costs one copy of every visible vertex: at render
     * distance 28 with all three layers that is about 2 million vertices and 60 MB,
     * and while the view streams the set of visible sections changes every frame, so
     * an unthrottled rebuild ran at 95 ms per frame. The geometry is world-space and
     * does not depend on the camera, so a rebuild a few times a second is visually
     * indistinguishable — what it misses is a section that appeared or vanished since
     * the last one, which the next rebuild picks up.
     */
    private static final long REBUILD_INTERVAL_NANOS = 250_000_000L;

    /** The section-mesh generation the current geometry was built from. */
    private long builtGeneration = -1;

    private final Logger log;
    private boolean started;
    private boolean finished;
    private boolean worldChecked;
    private boolean positioned;
    private long positionedAtNanos;
    private boolean capturePending;
    private int frames;
    private int presented;
    private int skipped;
    /**
     * What our own hook cost, summed since the last progress line, and how many frames that
     * was over. The window presents once per world frame on the game's render thread, so the
     * frame rate the line reports is the game's frame rate minus whatever this costs - and
     * "the frame rate went down" is only answerable if the two are counted apart.
     */
    private long hookNanos;
    private long geometryNanos;
    private long hookFrames;
    /** The same two counters at the last progress line, for the rate over that interval. */
    private long hookFramesAtReport;
    private long reportNanos;
    /**
     * Nanoseconds in each part of the frame since the last progress line.
     *
     * <p>The hook is the whole of this renderer's cost on a machine where the frame rate is
     * bounded by two cores, so the line has to say which part of it is worth cutting: a stage
     * that is a fifth of a millisecond does not matter how silly it looks, and one that is a
     * millisecond is a quarter of the frame rate.
     */
    private long skyNanos;
    private long terrainNanos;
    private long cloudNanos;
    private long weatherNanos;
    private long entityNanos;
    private long gizmoNanos;
    private long handNanos;
    private long guiNanos;
    private long acquireNanos;

    /** Capture cost and allocations per frame: both run before anything is recorded. */
    private long captureGuiNanos;
    private long captureGuiBytes;
    private long captureEntitiesNanos;
    private long captureEntitiesBytes;

    /** Bytes this thread has allocated so far, or 0 when the JVM cannot say. */
    private static long allocated() {
        return THREADS == null ? 0
                : THREADS.getThreadAllocatedBytes(Thread.currentThread().getId());
    }

    /** What shared this thread with the last frame, for the slow-frame line. */
    private int ticksSinceFrame;
    private int dumpsAtLastFrame;
    private long geometryAtLastFrame;
    /** One slow-frame line per distinct cost band, so a stutter is reported once, not per frame. */
    private static final java.util.Set<Long> SLOW_FRAMES = new java.util.HashSet<>();

    /** When the previous frame entered the hook, for the frame period it was called at. */
    private long lastHookEntryNanos;
    /** The frame periods of the reporting interval, sorted at the line so they can be read. */
    private final long[] periods = new long[1024];
    private int periodCount;
    /**
     * The render thread's allocation counter, for the figure that decides whether a player
     * without ZGC sees pauses.
     *
     * <p>G1's stop-the-world collections are made of allocation: an idle young generation is not
     * collected. So "how many bytes does a frame allocate on the render thread" is the number that
     * says whether the hitches will come back for someone running the default flags - and it can
     * only be read per thread, which is why it is here and not in a heap summary.
     */
    private static final com.sun.management.ThreadMXBean THREADS =
            java.lang.management.ManagementFactory.getThreadMXBean()
                    instanceof com.sun.management.ThreadMXBean threads ? threads : null;
    private long allocatedAtReport = -1;

    /** Collection count and time at the last progress line; -1 until the first line reads them. */
    private long gcCountAtReport = -1;
    private long gcMillisAtReport;
    private boolean referenceChecked;
    /** Frames that were ready to be photographed but were not worth photographing. */
    private int referenceDeferred;
    private long startNanos;

    private SdlGpuDevice device;
    private SdlGpuWindow window;
    /** The window's own keyboard and pointer, pumped once per frame. */
    private dev.thermite.sdl.SdlGpuInput input;
    /** The held keys as the last line reported them, so a line means a change. */
    private String inputHeld = "";
    /** Whether the window has asked for the keyboard yet; it has to ask, not just be shown. */
    private boolean raised;
    /** When the window last asked for the keyboard, so it asks at most once a second. */
    private long lastRaiseNanos;
    /** When the input state was last written down. */
    private long lastInputReportNanos;
    /** The vsync state the swapchain is presenting with; asked of the game every frame. */
    private Boolean vsyncApplied;

    /** When the swapchain's own size and format were last reported. */
    private long lastPresentReportNanos;
    private int lastPresentWidth;
    private int lastPresentHeight;
    /**
     * This frame's queue of CPU → GPU copies, flushed once per frame.
     *
     * <p>Every small dynamic piece of the frame - the sky fill's colour, the marker's, the sun
     * and moon's vertices - used to arrive as its own command buffer submission, because
     * SDL_GPU cannot write GPU memory from the CPU. Batching them is what turns four
     * submissions a frame into one.
     */
    private SdlGpuFrameUploads uploads;
    private SdlGpuSwapchain swapchain;
    private SdlGpuShaderCompiler compiler;
    private SdlGpuShaderCompiler.Compiled[] compiled;
    private SdlGpuShader vs;
    private SdlGpuShader fs;
    private SdlGpuShader fsCutout;
    private int swapFormat;
    private TerrainPipelines pipelines;
    private WeatherLayer weather;
    private EntityLayer entities;
    private LightmapLayer lightmapLayer;
    private GuiLayer gui;
    private static final java.util.Set<Long> SKY_TIMED = new java.util.HashSet<>();

    private static final java.util.Set<String> PACKED_SPAWNED = new java.util.HashSet<>();

    /** Spawns one particle at a known offset, so the capture's axes can be read off. */
    private static final boolean PARTICLE_PROBE =
            Boolean.parseBoolean(System.getProperty("thermite.particleProbe", "false"));

    /** True when this frame has no terrain geometry, so it is sky and HUD alone. */
    private boolean skyOnly;

    private SolidFill sky;
    /** The graded sky disc, drawn over the flat fill so a failure leaves the fill standing. */
    private SkyDisc skyDisc;
    /** The sun and moon, drawn from the sky state the game extracts. */
    private SkyLayer skyLayer;
    /** The clouds, drawn from the cells and the block the game's own cloud renderer builds. */
    private CloudLayer clouds;
    private GizmoLayer gizmos;
    private SdlGpuSampler sampler;
    private SdlGpuSampler samplerNoMips;
    private boolean mipmapsGenerated;
    private SdlGpuTexture atlasTexture;
    private SdlGpuTexture lightmap;

    private WholeViewScene scene;

    /** Every visible section's vertices in one GPU buffer, drawn indirectly; see {@link SectionArena}. */
    private SectionArena sectionBuffers;
    private WholeViewScene.Buffers buffers;
    private long lastBuildNanos;

    /**
     * The reference frame twice — with and without the GUI — kept until the game's own
     * frame has been written, so the two can be compared against the same picture.
     */
    private byte[] referenceWithGui;
    private byte[] referenceWithoutGui;
    private int referenceWidth;
    private int referenceHeight;
    private long referenceTakenMillis;
    private boolean referenceCompared;
    private boolean screenOpened;
    private boolean hitboxesOn;
    private boolean debugLayersDone;

    /**
     * Which gate a frame stopped at, when it stopped at one.
     *
     * <p>"The window only updates in F5" is a statement about a gate, and there are five of
     * them; counting them per progress line says which one, instead of another round of
     * guessing at a picture.
     */
    private final int[] stalled = new int[5];

    /** {@code no-frame/no-visible/no-atlas/not-started/no-geometry}, in that order. */
    private String stalledText() {
        return stalled[0] + "/" + stalled[1] + "/" + stalled[2] + "/" + stalled[3] + "/"
                + stalled[4];
    }
    private double speckleWith;
    private double speckleWithout;

    private BlockAtlas.Snapshot atlas;
    private boolean atlasRequested;
    private int atlasTicks;

    /** {@code -Dthermite.openInventory=true}: open the inventory mid-run, for the GUI pass. */
    /**
     * Whether the game's own GL window keeps rendering beside the SDL one.
     *
     * <p>Always true today - nothing has been removed from the GL path yet, and the
     * reference frame is drawn by it. The flag is here so that dual-window stays a
     * deliberate mode once GL starts coming out, rather than a property of not having
     * finished: with it set, a frame can still be compared against vanilla's.
     */
    /**
     * Turns on the two things a script cannot press: the hitbox overlay, and particles.
     *
     * <p>The particles are exercised here; the hitboxes are not. F3+B is a keypress
     * this cannot press, and the note that used to say both were drawn through the
     * render-type funnel was a claim nothing measured — in this version hitboxes are
     * gizmos, emitted by {@code EntityHitboxDebugRenderer.emitGizmos} and rendered from
     * {@code DrawableGizmoPrimitives}, which is a path worth testing but is not this one.
     */
    /**
     * The sun and the moon, on by default.
     *
     * <p>Drawn after the clouds and depth tested, which is what keeps a cloud off the sun without
     * keeping a hill from hiding it: a cloud writes no depth, so the sun passes over it, while the
     * terrain does write depth, so a ridge in front of the sun still wins. That is a deliberate
     * difference from vanilla's order — vanilla draws the sky first and lets a cloud blend over the
     * sun — and it is the behaviour asked for: a cloud must not paint the sun out.
     * {@code -Dthermite.skyLayer=false} turns them off.
     */
    private static final boolean SKY_LAYER =
            Boolean.parseBoolean(System.getProperty("thermite.skyLayer", "true"));

    /**
     * Whether to draw the clouds. Opt-in for the same reason as the sun and the moon: this is
     * the first path in the backend with no vertex buffer at all, and a failure looks like a
     * white slab across the sky rather than like a rendering bug.
     */
    /**
     * The clouds, on by default.
     *
     * <p>The cells and the {@code CloudInfo} block are the game's own, decoded in Java
     * ({@code CloudLayer}, {@code CloudCapture}) and drawn through {@code core/position_color} with
     * vanilla's translucent blend, and they were switched on by a flag while they were being
     * verified. They are verified: the frame shows the same cloud bank the game's own frame does.
     * The flag is still read, so {@code -Dthermite.clouds=false} turns them off.
     */
    private static final boolean CLOUD_LAYER =
            Boolean.parseBoolean(System.getProperty("thermite.clouds", "true"));

    /** Re-aims the camera up every frame, for photographing the sun and the moon. */
    private static final boolean LOOK_UP =
            Boolean.parseBoolean(System.getProperty("thermite.lookUp", "false"));

    private static final boolean DEBUG_LAYERS =
            Boolean.parseBoolean(System.getProperty("thermite.debugLayers", "false"));

    /**
     * Takes the game's keyboard polls away from GLFW and answers them from this window.
     *
     * <p>Off by default and opt-in per run, because it is the first half of "one window" and
     * the second half does not exist yet: with this on, the game keeps running while this
     * window has the keyboard, and the mouse is untouched - the player can walk, and cannot
     * turn. See docs/one-window.md.
     */
    private static final boolean SDL_INPUT =
            Boolean.parseBoolean(System.getProperty("thermite.sdlInput", "false"));

    /**
     * Drops the game's own draw calls and its present, so no GL rasterisation is issued at all.
     *
     * <p>On with the claimed window, because the frame is then presented by this renderer into
     * the same window and the game's own draw is not merely invisible but wasted.
     */
    private static final boolean NO_GL_DRAWS =
            Boolean.parseBoolean(System.getProperty("thermite.noGlDraws", "false"));

    /**
     * Draws into the game's own {@code NSWindow} instead of one SDL creates.
     *
     * <p>This is the "one window" step: {@code SdlGpuDevice.claimWindow} builds an SDL window
     * handle around the window GLFW already owns and claims it for the device, so the frame this
     * renderer draws lands in the window the player is looking at. Input, the cursor, resizing and
     * focus stay exactly as they were, because the window is GLFW's and nothing about it changed -
     * which is also why the SDL input bridge is pointless here and is forced off.
     *
     * <p>Kept independent of {@link #NO_GL_DRAWS} while the two are measured apart: dropping the
     * game's draws also stops whatever the game does with its textures on the way to a draw, and
     * a creative menu with no item icons in it is the symptom of that, not of the window.
     */
    private static final boolean CLAIMED_WINDOW =
            Boolean.parseBoolean(System.getProperty("thermite.claimWindow", "false"));

    /**
     * How often to photograph the window's own frame, in frames; 0 never.
     *
     * <p>The reference frame is written once per run, and a picture of a menu needs a frame with
     * a menu in it. A live window cannot be screenshotted from inside the process any other way:
     * this is the same offscreen render the reference frame uses, on a timer.
     */
    private static final int SNAPSHOT_EVERY =
            Integer.getInteger("thermite.snapshotEvery", 0);

    private static final boolean DUAL_WINDOW =
            Boolean.parseBoolean(System.getProperty("thermite.dualWindow", "true"));

    /**
     * Turns on F3+B's hitbox overlay, which is a keypress this cannot press.
     *
     * <p>F3+B is not a render path with a flag of its own: it toggles the
     * {@code ENTITY_HITBOXES} debug entry, which is what makes the debug renderer emit its
     * gizmos. Toggling that entry is the same state the keypress writes, so the lines drawn are
     * the ones a human would see rather than a lookalike.
     */
    /** Spawns block-break particles too, the kind that samples the block atlas. */
    private static final boolean BLOCK_PARTICLES =
            Boolean.parseBoolean(System.getProperty("thermite.blockParticles", "false"));

    private static final boolean HITBOXES =
            Boolean.parseBoolean(System.getProperty("thermite.hitboxes", "false"));

    private static final boolean OPEN_INVENTORY =
            Boolean.parseBoolean(System.getProperty("thermite.openInventory", "false"));

    private WholeViewWindow(Logger log) {
        this.log = log;
    }

    static boolean enabled() {
        return Boolean.parseBoolean(System.getProperty(ENABLE_PROPERTY, "false"));
    }

    /** The armed renderer, so the world-render hook can find it. */
    private static volatile WholeViewWindow current;

    /**
     * One world frame, called from the tail of {@code LevelRenderer.renderLevel}.
     *
     * <p>The window used to be driven from a HUD element, which meant it inherited every
     * condition on the HUD: an open screen, F1, and - visibly - the camera mode, so the window
     * only updated in one of the three views. The end of the world render is the one point that
     * runs exactly once per frame whatever the HUD is doing.
     */
    public static void onWorldFrame() {
        WholeViewWindow renderer = current;
        if (renderer != null) {
            renderer.renderHud();
        }
    }

    static WholeViewWindow arm(Logger log) {
        log.info("Thermite: SDL window view armed — {}x{} points SDL-owned window, {} px magenta "
                        + "marker in the corner, reference frame at {} (or later, while a "
                        + "texture is still loading), dual window {}", WIDTH, HEIGHT, MARKER,
                REFERENCE_FRAME, DUAL_WINDOW ? "on" : "off");
        WholeViewWindow renderer = new WholeViewWindow(log);
        current = renderer;
        return renderer;
    }

    /** One world frame: build this frame's scene and present it in the SDL window. */
    void renderHud() {
        if (finished) {
            return;
        }
        long hookStarted = System.nanoTime();
        try {
            FrameState.Frame frame = FrameState.latest();
            if (frame == null || atlas == null) {
                stalled[frame == null ? 0 : 2]++;
                return;   // not in a world yet, or the atlas has not been read
            }
            // An empty visible list is not "not ready yet" - it is a frame pointed at the sky,
            // with no terrain sections in the frustum. Bailing out on it froze the window the
            // moment the camera went above the last section's edge, which the gates read as
            // `0/1745/733/0/0`: 1745 frames thrown away for saying "there is no terrain here",
            // and the sky, which is exactly what those frames are for, went with them.
            if (frame.visible().isEmpty()) {
                stalled[1]++;
            }
            if (!started && !start()) {
                stalled[3]++;
                return;
            }
            long geometryStarted = System.nanoTime();
            boolean geometryReady = ensureGeometry(frame);
            geometryNanos += System.nanoTime() - geometryStarted;
            if (!geometryReady) {
                // A frame with no terrain in it is still a frame: the sky, the discs and the
                // HUD are all it needs. Returning here is what froze the window above the
                // horizon - the geometry builder has nothing to build, says so with a null,
                // and the whole frame goes with it.
                skyOnly = true;
                stalled[4]++;
            } else {
                skyOnly = false;
            }
            long acquireStarted = System.nanoTime();
            SdlGpuSwapchain.Frame acquired = swapchain.beginFrame();
            acquireNanos += System.nanoTime() - acquireStarted;
            try (SdlGpuSwapchain.Frame present = acquired) {
                if (!present.presentable()) {
                    // The previous frames are still on screen; SDL_GPU hands out
                    // nothing rather than making us wait.
                    skipped++;
                    return;
                }
                draw(present, frame);
                presented++;
                // The swapchain can be recreated under us - a move to another display, a resize,
                // the layer's drawable settling - and if its format changes, every pipeline built
                // for the old one silently stops drawing. Once a second, say what the texture we
                // are drawing into actually is.
                if (System.nanoTime() - lastPresentReportNanos > 1_000_000_000L) {
                    lastPresentReportNanos = System.nanoTime();
                    int liveFormat = (int) SDL_GetGPUSwapchainTextureFormat.invokeExact(
                            device.handle(), window.handle());
                    // Unconditional while the mapping is being worked out: the question is not
                    // only whether the swapchain moved, but how the game's GUI units relate to it.
                    var window = Minecraft.getInstance().getWindow();
                    int guiScale = Math.max(1, window.getGuiScale());
                    log.info("Thermite: swapchain — present {}x{} format {} (built for {}x{}, {}), "
                                    + "frame window {}x{}, gui scale {}, gui units {}x{}",
                            present.width(), present.height(),
                            SdlGpuOffscreenTarget.formatName(liveFormat), WIDTH, HEIGHT,
                            SdlGpuOffscreenTarget.formatName(swapFormat),
                            frame.windowWidth(), frame.windowHeight(), guiScale,
                            window.getWidth() / guiScale, window.getHeight() / guiScale);
                    lastPresentWidth = present.width();
                    lastPresentHeight = present.height();
                }
            }
            followVsync();
            pollInput();
            frames++;
            // The reference frame is what the check measures, so it waits until every
            // batch this frame wanted to draw had a texture: the item atlas is dumped
            // through the game's own texture atlas and lands a few frames in, and a
            // frame that skipped it would be measured as if items were not being drawn.
            if (frames == REFERENCE_FRAME + 60) {
                // The table the world is lit with, as a 16x16 PNG: the sky-light corner
                // and the block-light corner are daylight and a torch.
                lightmapLayer.dumpOnce(new File(Minecraft.getInstance().gameDirectory,
                        "thermite-lightmap.png").toPath());
            }
            if (!referenceChecked && frames >= REFERENCE_FRAME
                    && (entities.lastSkippedTexture() == 0
                            || frames > REFERENCE_FRAME + 600)) {
                if (!frameWorthPhotographing()) {
                    referenceDeferred++;
                    if (referenceDeferred == 1 || referenceDeferred % REPORT_FRAMES == 0) {
                        log.info("Thermite: SDL window view — not photographing this frame yet "
                                + "({} deferred): a screen is open or the game produced no hand, "
                                + "and a screen is exactly what hides the hand", referenceDeferred);
                    }
                    if (referenceDeferred < 1200) {
                        return;
                    }
                    log.warn("Thermite: SDL window view — photographing after {} deferred frames "
                            + "anyway: no frame arrived in first person with no screen open, so "
                            + "the hand cannot appear in this run's picture", referenceDeferred);
                }
                referenceChecked = true;
                analyseReference(frame);
                // The game's own window, for comparison: the same moment, the same
                // world, drawn by Minecraft's GL renderer instead of this one.
                capturePending = true;
            }
            if (SNAPSHOT_EVERY > 0 && frames % SNAPSHOT_EVERY == 0) {
                analyseReference(frame);
            }
            if (frames % REPORT_FRAMES == 0) {
                report();
            }
        } catch (Throwable t) {
            log.warn("Thermite: SDL window view failed ({})", t.toString());
            log.warn("Thermite: SDL window view stack trace:", t);
            release();
            finished = true;
        } finally {
            long hookEnded = System.nanoTime();
            hookNanos += hookEnded - hookStarted;
            hookFrames++;
            if (lastHookEntryNanos != 0 && periodCount < periods.length) {
                long period = hookStarted - lastHookEntryNanos;
                periods[periodCount++] = period;
                // A frame that took more than three times the median is the thing being felt, and
                // "the renderer is slow" and "the game was slow around us" are distinguishable:
                // the hook's own time is measured, and the tick and the texture dumps that share
                // this thread are counted.
                if (period > 12_000_000L && SLOW_FRAMES.add(period / 4_000_000L)) {
                    log.info("Thermite: slow frame — {} ms total, {} ms of it this renderer, "
                                    + "{} client ticks and {} texture dumps since the last frame, "
                                    + "geometry {} ms",
                            period / 1_000_000L, (hookEnded - hookStarted) / 1_000_000L,
                            ticksSinceFrame, (gui == null ? -1 : gui.dumps())
                                    - dumpsAtLastFrame,
                            (geometryNanos - geometryAtLastFrame) / 1_000_000L);
                }
                geometryAtLastFrame = geometryNanos;
                ticksSinceFrame = 0;
                dumpsAtLastFrame = gui == null ? 0 : gui.dumps();
            }
            lastHookEntryNanos = hookStarted;
        }
    }

    /**
     * Client tick: refuses to run outside the disposable save, and reads the
     * block atlas (whose dump is asynchronous, so it is requested on one tick
     * and polled on later ones).
     */
    void onClientTick() {
        if (finished) {
            return;
        }
        ticksSinceFrame++;
        Minecraft minecraft = Minecraft.getInstance();
        if (gui != null) {
            // Between frames, on the same thread: the only place the game's own GL
            // textures may be read without leaving the game's frame half-bound.
            gui.serviceTextures();
        }
        if (!worldChecked) {
            String folder = SectionDrawTest.saveFolder(minecraft);
            if (folder.equals("<no world>")) {
                return;
            }
            worldChecked = true;
            String expected = System.getProperty(SectionDrawTest.TEST_WORLD_PROPERTY,
                    "Thermite Test");
            if (!expected.equals(folder)) {
                finished = true;
                log.error("Thermite: SDL window view REFUSED — this client opened save \"{}\", "
                        + "but the renderer only runs in the disposable save \"{}\". Pass "
                        + "-D{}=<save> if you really mean it. Nothing was drawn.", folder,
                        expected, SectionDrawTest.TEST_WORLD_PROPERTY);
                return;
            }
            log.info("Thermite: SDL window view in disposable save \"{}\"", folder);
        }
        if (!positioned) {
            // Where the player logs in is wherever the save left them, which for this
            // save is a spot inside the terrain the earlier tests teleported to. A
            // camera buried in the ground sees no sky and no grass, so the view is
            // moved to forty blocks above the surface and the world put at noon: the
            // point of the window is to show Minecraft, and the game's own window is
            // showing whatever the player's position and the time of day make of it.
            if (!SectionDrawTest.positionForView(log, minecraft)) {
                return;
            }
            var server = minecraft.getSingleplayerServer();
            if (server != null) {
                server.overworld().setDayTime(6000L);   // noon
            }
            positioned = true;
            positionedAtNanos = System.nanoTime();
            return;   // let the sections around the new position compile
        }
        if (capturePending) {
            capturePending = false;
            grabGameFrame();
            return;
        }
        // Once the game's own frame has been written: is the HUD where vanilla puts it?
        compareWithGameFrame();
        // Opt-in: open the inventory a few seconds in, so a screen's pipelines — which the
        // HUD never uses — are exercised without a human at the keyboard.
        // With the diagnostic on, the screen is opened *before* the reference frame: the
        // frame that gets compared against the game's own is then a frame with a screen
        // open, which is the only way "the inventory draws" becomes a number. Opening it
        // later measured the HUD and said nothing about a screen.
        // Continuous while the diagnostic is on: a flame burst spawned once has burned out by
        // the time a later frame is photographed.
        if (LOOK_UP && minecraft.player != null) {
            // Outside the debug-layer block: aiming the camera at the sky is how the sun and the
            // moon are photographed, and it used to require the particle diagnostic to be on.
            minecraft.player.setXRot(-70.0f);
        }
        if (DEBUG_LAYERS && frames > 20 && minecraft.player != null && minecraft.level != null) {
            var player = minecraft.player;
            // Three blocks in front of the camera, not at the player's feet: a burst spawned
            // at the player and left to drift is somewhere else by the time a frame is
            // measured, which is exactly how "the particles are drawn" and "the particles are
            // on screen" came apart. This puts them where the camera is looking.
            // Look up only when asked: the sun and the moon are in the sky, and a frame
            // taken staring at the sea says nothing about either - but a diagnostic that
            // re-aims the camera at -70 degrees every frame takes the camera away from
            // whoever is using the client. This is opt-in (`-PthermiteLookUp`) for that
            // reason; without it the camera belongs to the person holding the mouse.

            // Three blocks ahead *horizontally* and half a block above the eye, so the burst
            // is neither inside the ground (which the depth test hides, correctly) nor beside
            // the camera (which the near plane clips). Both of those were measured here: along
            // the look vector it goes underground as the camera pitches down, and above the
            // head it lands at z = +0.05 in camera space, right on the near plane.
            var look = player.getLookAngle();
            double horizontal = Math.sqrt(look.x * look.x + look.z * look.z);
            var at = horizontal < 1.0e-4 ? player.getEyePosition().add(0, 0.5, 0)
                    : player.getEyePosition().add(look.x / horizontal * 3.0, 0.5,
                            look.z / horizontal * 3.0);
            // Every frame, not once: flames live about a second, so a burst spawned at frame
            // 20 has burned out by the time frame 360 is photographed, and a picture of a
            // frame with no particles in it says nothing about whether particles draw.
            if (PARTICLE_PROBE) {
                // One particle, three blocks due east of the eye, and nothing else: whatever
                // the capture writes for it says which way the capture's axes point.
                var east = player.getEyePosition().add(3.0, 0.0, 0.0);
                minecraft.level.addParticle(net.minecraft.core.particles.ParticleTypes.FLAME,
                        east.x, east.y, east.z, 0.0, 0.0, 0.0);
                if (PACKED_SPAWNED.add("probe " + (frames / 40))) {
                    log.info("Thermite: particle probe spawned 3 blocks east of the eye at {}",
                            east);
                }
            }
            if (PACKED_SPAWNED.add("spawn")) {
                log.info("Thermite: particle burst spawned at {} (player at {} {} {}, "
                                + "yaw {} pitch {} eye {} {} {})",
                        at, player.getX(), player.getY(), player.getZ(),
                        player.getYRot(), player.getXRot(),
                        player.getEyePosition().x, player.getEyePosition().y,
                        player.getEyePosition().z);
            }
            for (int i = 0; i < 8; i++) {
                minecraft.level.addParticle(net.minecraft.core.particles.ParticleTypes.FLAME,
                        at.x + (i - 4) * 0.15, at.y + (i % 3) * 0.15, at.z,
                        0.0, 0.01, 0.0);
            }
            // Block-break particles as well, because they are not the flames' route: they sample
            // the *block* atlas at block coordinates, they are harvested from a different layer,
            // and the run that fixed the flames' double draw still showed this kind twice. A
            // burst of the same shape, so one picture says whether the two kinds behave alike.
            if (BLOCK_PARTICLES) {
                var option = new net.minecraft.core.particles.BlockParticleOption(
                        net.minecraft.core.particles.ParticleTypes.BLOCK,
                        net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState());
                for (int i = 0; i < 6; i++) {
                    minecraft.level.addParticle(option,
                            at.x + (i - 3) * 0.2, at.y + 0.2, at.z,
                            0.0, 0.0, 0.0);
                }
            }
            // A thrown item, because that is the shape the packed normal broke: the ender
            // pearl, snowball and potion all draw as core/rendertype_item_entity_translucent_cull
            // with the 36-byte format.
            if (!debugLayersDone) {
                debugLayersDone = true;
                try {
                    var pearl = new net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl(
                            net.minecraft.world.entity.EntityType.ENDER_PEARL, minecraft.level);
                    pearl.setPos(player.getX() + 2.0, player.getY() + 1.0, player.getZ());
                    minecraft.level.addFreshEntity(pearl);
                } catch (Throwable t) {
                    log.warn("Thermite: could not spawn an ender pearl for the diagnostic ({})",
                            t.toString());
                }
                log.info("Thermite: SDL window view — 8 particles per frame and one ender "
                        + "pearl spawned, to exercise the particle and item-entity programs; "
                        + "the line program is exercised by whatever vanilla draws as lines");
            }
        }
        if (HITBOXES && !hitboxesOn && frames > 20) {
            hitboxesOn = true;
            boolean on = minecraft.debugEntries.toggleStatus(
                    net.minecraft.client.gui.components.debug.DebugScreenEntries.ENTITY_HITBOXES);
            log.info("Thermite: SDL window view — hitbox overlay toggled {}, as F3+B does",
                    on ? "on" : "off");
        }
        if (OPEN_INVENTORY && !screenOpened && frames > 130 && minecraft.player != null) {
            screenOpened = true;
            log.info("Thermite: SDL window view — opening the inventory to exercise a screen's "
                    + "GUI pipelines");
            minecraft.setScreen(new net.minecraft.client.gui.screens.inventory.InventoryScreen(
                    minecraft.player));
        }
        if (System.nanoTime() - positionedAtNanos < 3_000_000_000L) {
            return;   // the world is still streaming in around the new viewpoint
        }
        if (atlas != null) {
            return;
        }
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
            // Ticks start before the resource reload has built the block atlas;
            // that is a "not yet", not a failure. The timeout catches a real one.
            if (atlasTicks > 1200) {
                log.warn("Thermite: SDL window view — the block atlas never appeared ({})",
                        early.toString());
                finished = true;
            }
        } catch (Throwable t) {
            log.warn("Thermite: SDL window view — atlas capture failed ({})", t.toString());
            finished = true;
        }
    }

    private boolean start() throws Throwable {
        if (!(boolean) SdlNative.SDL_Init.invokeExact(SdlNative.SDL_INIT_VIDEO)) {
            log.warn("Thermite: SDL window view aborted — SDL_Init(VIDEO) failed: {}",
                    SdlNative.readError());
            finished = true;
            return false;
        }
        device = SdlGpuDevice.create();
        sectionBuffers = new SectionArena(device);
        GlSuppression.enable(NO_GL_DRAWS);
        GlSuppression.report(log);
        if (CLAIMED_WINDOW) {
            long glfwWindow = Minecraft.getInstance().getWindow().handle();
            long cocoaWindow = org.lwjgl.glfw.GLFWNativeCocoa.glfwGetCocoaWindow(glfwWindow);
            if (cocoaWindow == 0L) {
                log.warn("Thermite: SDL window view aborted — GLFW has no Cocoa window for {}",
                        glfwWindow);
                finished = true;
                return false;
            }
            window = device.claimWindow(java.lang.foreign.MemorySegment.ofAddress(cocoaWindow));
            // The claimed window is the one the player sees, so the debug screen should name this
            // renderer. An SDL-owned window beside the game's leaves GLFW's answer true for the
            // game's own frame, so nothing is claimed there.
            ThermiteIdentity.claimsRenderer(true);
            log.info("Thermite: SDL window view — drawing into the game's own window "
                    + "(NSWindow {}) rather than one SDL created, and the debug screen will say "
                    + "{} {}", Long.toHexString(cocoaWindow), ThermiteIdentity.NAME,
                    ThermiteIdentity.VERSION_AND_BACKEND);
        } else {
            window = device.createWindow("Thermite — Minecraft on SDL_GPU", WIDTH, HEIGHT);
        }
        if (!SDL_INPUT && !CLAIMED_WINDOW) {
            input = dev.thermite.sdl.SdlGpuInput.create(window);
        }

        if (!CLAIMED_WINDOW
                && !(boolean) SDL_SetWindowPosition.invokeExact(window.handle(), WINDOW_X,
                        WINDOW_Y)) {
            log.warn("Thermite: SDL window view — SDL_SetWindowPosition failed: {}",
                    SdlNative.readError());
        }
        if (CLAIMED_WINDOW) {
            // The window is on screen because the game put it there; showing or focusing it is
            // the game's business, and SDL_ShowWindow on an adopted window is at best redundant.
            log.info("Thermite: SDL window view — claimed the game's window; it keeps its input, "
                    + "its cursor and its size, and this renderer presents into it");
        }
        // SDL hides the windows it creates: without these two calls the swapchain
        // works perfectly and nothing is ever composited.
        if (!(boolean) SDL_ShowWindow.invokeExact(window.handle())) {
            log.warn("Thermite: SDL window view — SDL_ShowWindow failed: {}",
                    SdlNative.readError());
        }
        if (!(boolean) SDL_SyncWindow.invokeExact(window.handle())) {
            log.debug("Thermite: SDL window view — SDL_SyncWindow reported false");
        }
        if (SDL_INPUT) {
            // The window keeps the keyboard and the game is answered from it instead of from
            // GLFW (see InputConstantsMixin). The game would otherwise pause the moment its
            // own window loses focus - "pause on lost focus" is on by default - which shows
            // the pause menu and stops the world.
            input = dev.thermite.sdl.SdlGpuInput.create(window);
            SdlInputBridge.windowSize(WIDTH, HEIGHT);
            SdlInputBridge.install(input);
            Minecraft.getInstance().options.pauseOnLostFocus = false;
            int[] geometry = input.geometry();
            log.info("Thermite: SDL window view — the game's key polls are answered from this "
                            + "window; pause on lost focus is off for this run. {}. The window is "
                            + "at {},{} {}x{} points, and cursor positions SDL reports are "
                            + "relative to it, so a click belongs to it only inside those bounds",
                    SdlInputBridge.selfCheck(Minecraft.getInstance().getWindow()),
                    geometry == null ? 0 : geometry[0], geometry == null ? 0 : geometry[1],
                    geometry == null ? 0 : geometry[2], geometry == null ? 0 : geometry[3]);
        } else {
            // Showing the window makes it key, which takes the keyboard, the mouse and
            // the game's mouse capture with it: the game's own window is where GLFW
            // handles input, so hand focus straight back. Without this the player has to
            // click back into the game window before any key or mouse movement does
            // anything, which looks like "the SDL window has no controls".
            org.lwjgl.glfw.GLFW.glfwFocusWindow(Minecraft.getInstance().getWindow().handle());
        }
        int[] drawable = windowSizeInPixels(window);
        // Not guaranteed to be RGBA8, and a pipeline built for the wrong format
        // silently discards every fragment, so this is queried, not assumed.
        swapFormat = (int) SDL_GetGPUSwapchainTextureFormat.invokeExact(device.handle(),
                window.handle());

        compiler = SdlGpuShaderCompiler.create();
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
        // Vanilla compiles the same fragment shader with ALPHA_CUTOUT defined for the
        // CUTOUT layer; without the define the transparent parts of a leaf or a
        // flower texture become opaque black, which is why the first version of this
        // renderer had no grass in the world.
        SdlGpuShaderCompiler.Compiled cutoutCompiled = compiler.compileGlsl("core/terrain.fsh",
                prepared.fragment(), SdlGpuShaderCompiler.STAGE_FRAGMENT, "main",
                java.util.Map.of("ALPHA_CUTOUT", "0.1"));
        fsCutout = compiler.createShader(device, cutoutCompiled,
                cutoutCompiled.uniformBlocks().size());
        pipelines = TerrainPipelines.create(device, swapFormat,
                device.preferredDepthStencilFormat(),
                WholeViewScene.LAYOUT.toVertexInput(vsCompiled.reflection().inputs()), vs, fs,
                fsCutout);
        sky = SolidFill.create(device, compiler, swapFormat,
                device.preferredDepthStencilFormat());
        skyDisc = SkyDisc.create(log, device, compiler, swapFormat,
                device.preferredDepthStencilFormat());
        // Mips, as vanilla's atlases have them: a two-texel-wide leaf block minified into
        // one pixel of distant terrain aliases without them, which is the speckle that
        // covers every far hill. The level count is the atlas's own size, and the levels
        // are generated on the GPU once, here, rather than per frame.
        int atlasLevels = 1 + Integer.numberOfTrailingZeros(
                Integer.highestOneBit(Math.max(1, Math.max(atlas.width(), atlas.height()))));
        // SDL_GPU refuses to generate mips for a texture that is not also a colour
        // target ("GenerateMipmaps texture must be created with SAMPLER and COLOR_TARGET
        // usage flags!", asserted in SDL_gpu.c), so the atlas is created as both.
        atlasTexture = device.createTexture(SDL_GPU_TEXTURETYPE_2D,
                SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM,
                SDL_GPU_TEXTUREUSAGE_SAMPLER | SDL_GPU_TEXTUREUSAGE_COLOR_TARGET,
                atlas.width(), atlas.height(), 1, atlasLevels, SDL_GPU_SAMPLECOUNT_1);
        // Minification reads the mips with a linear filter; magnification stays nearest so
        // a block seen close up keeps its texels. The sampler without mips is kept for the
        // reference frame's A/B, so "mips help" is measured on the same view.
        // Anisotropic: vanilla asks for 16x (GlStateManager/RenderSystem.setShaderTexture
        // with the atlas's own sampler state). Without it a plane seen at a grazing angle —
        // the ground, a grass plant's diagonal quads — takes its mip level from the
        // longest axis, so the level jumps as the camera turns and the texels crawl and
        // pop. This is the shimmer, not the mip levels themselves.
        sampler = device.createSampler(SDL_GPU_FILTER_LINEAR, SDL_GPU_FILTER_NEAREST,
                SDL_GPU_SAMPLERMIPMAPMODE_LINEAR, SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE, true, false);
        samplerNoMips = device.createSampler(SDL_GPU_FILTER_NEAREST, SDL_GPU_FILTER_NEAREST,
                SDL_GPU_SAMPLERMIPMAPMODE_NEAREST, SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE, false, false);
        // The sun and moon are opt-in until their placement is verified: the quads are vanilla's
        // geometry, but a wrong pose or a wrong index offset draws them as spikes across the
        // frame rather than as a disc, and that is worse than no moon at all.
        if (SKY_LAYER) {
        }
        SdlGpuUpload.rgba8Texture(device, atlasTexture, atlas.rgba(), atlas.width(),
                atlas.height(), "sdl window atlas");
        mipmapsGenerated = generateAtlasMipmaps();
        log.info("Thermite: SDL window view — atlas {}x{} uploaded with {} mip levels, {}",
                atlas.width(), atlas.height(), atlasLevels,
                mipmapsGenerated ? "generated on the GPU" : "NOT generated");
        // The lightmap is not a white placeholder any more: it is the table vanilla
        // renders from the game's own LightmapInfo numbers, and every world pass
        // samples it as Sampler2. Created here so the weather and entity layers get
        // its handle; painted each frame before the passes that read it.
        lightmapLayer = LightmapLayer.create(log, device, compiler);
        lightmap = lightmapLayer.texture();
        // After the sampler *and* the lightmap: the sky program fetches the lightmap in its
        // vertex stage, and creating the layer before either existed left a null in the
        // sampler binding, which is a NullPointerException on the first sky draw.
        if (SKY_LAYER) {
            skyLayer = SkyLayer.create(log, device, compiler, sampler, lightmap, swapFormat,
                    device.preferredDepthStencilFormat());
        }
        if (CLOUD_LAYER) {
            clouds = CloudLayer.create(log, device, compiler, swapFormat,
                    device.preferredDepthStencilFormat());
        }
        // The hitbox boxes, read from the game's gizmos rather than from the mesh they end up in:
        // see GizmoCapture.
        gizmos = GizmoLayer.create(log, device, compiler, swapFormat,
                device.preferredDepthStencilFormat());
        // After the lightmap exists: the particle vertex shader samples it.
        weather = WeatherLayer.create(log, device, compiler, swapFormat,
                device.preferredDepthStencilFormat(), lightmap);
        entities = EntityLayer.create(log, device, compiler, swapFormat,
                device.preferredDepthStencilFormat(), lightmap, atlasTexture);
        gui = GuiLayer.create(log, device, compiler, sampler, lightmap,
                device.preferredDepthStencilFormat());

        uploads = new SdlGpuFrameUploads(device);
        swapchain = new SdlGpuSwapchain(device, window);
        started = true;
        startNanos = System.nanoTime();
        log.info("Thermite: SDL window view started — device={} swapchainFormat={} "
                        + "window={}x{} points at {},{}, drawable={}x{} px, atlas={}x{}",
                device.driver(), SdlGpuOffscreenTarget.formatName(swapFormat), WIDTH, HEIGHT,
                windowPosition(window)[0], windowPosition(window)[1], drawable[0], drawable[1],
                atlas.width(), atlas.height());
        return true;
    }

    /**
     * Grabs the game's own frame and writes it beside ours, so the two can be
     * compared rather than described. Taken from a client tick, which is the only
     * point where the main render target holds a complete frame — after the world
     * and the HUD, before the next frame clears it.
     */
    private void grabGameFrame() {
        try {
            Minecraft minecraft = Minecraft.getInstance();
            var main = minecraft.getMainRenderTarget();
            net.minecraft.client.Screenshot.takeScreenshot(main, image -> {
                try {
                    File file = new File(minecraft.gameDirectory, "thermite-gl-frame.png");
                    image.writeToFile(file);
                    log.info("Thermite: SDL window view — the game's own frame is {}x{}, "
                                    + "written to {}", image.getWidth(), image.getHeight(),
                            file.getAbsolutePath());
                } catch (Throwable t) {
                    log.warn("Thermite: SDL window view — writing the game's frame failed ({})",
                            t.toString());
                } finally {
                    image.close();
                }
            });
        } catch (Throwable t) {
            log.warn("Thermite: SDL window view — the game's frame could not be grabbed ({})",
                    t.toString());
        }
    }

    /** Where the window manager actually put the window, in points. */
    private static int[] windowPosition(SdlGpuWindow window) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment x = arena.allocate(ValueLayout.JAVA_INT);
            MemorySegment y = arena.allocate(ValueLayout.JAVA_INT);
            if ((boolean) SDL_GetWindowPosition.invokeExact(window.handle(), x, y)) {
                return new int[] {x.get(ValueLayout.JAVA_INT, 0), y.get(ValueLayout.JAVA_INT, 0)};
            }
        } catch (Throwable t) {
            log0("SDL_GetWindowPosition failed: " + t);
        }
        return new int[] {-1, -1};
    }

    /** The window's drawable size in pixels, or {@code {-1,-1}} if it cannot be read. */
    private static int[] windowSizeInPixels(SdlGpuWindow window) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment w = arena.allocate(ValueLayout.JAVA_INT);
            MemorySegment h = arena.allocate(ValueLayout.JAVA_INT);
            if ((boolean) SDL_GetWindowSizeInPixels.invokeExact(window.handle(), w, h)) {
                return new int[] {w.get(ValueLayout.JAVA_INT, 0), h.get(ValueLayout.JAVA_INT, 0)};
            }
        } catch (Throwable t) {
            log0("SDL_GetWindowSizeInPixels failed: " + t);
        }
        return new int[] {-1, -1};
    }

    private static void log0(String message) {
        System.err.println("[WholeViewWindow] " + message);
    }

    /**
     * Rebuilds and re-uploads the geometry when the visible sections or their
     * vertex counts changed, and keeps the previous buffers otherwise. The old
     * buffers are released through SDL_GPU, which defers the free until the
     * command buffer that used them has finished.
     */
    private boolean ensureGeometry(FrameState.Frame frame) throws Throwable {
        long generation = SectionMeshCapture.generation();
        if (buffers != null) {
            if (WholeViewScene.signature(frame) == scene.signature()) {
                builtGeneration = generation;
                return true;
            }
            // A section whose mesh the game rebuilt - a block placed or broken - is drawn at once.
            // The interval below exists for the other kind of change: a camera move that brings a
            // different set of sections into view, where repacking two million vertices per frame
            // is exactly what the cache is there to prevent. Throttling both was a quarter of a
            // second between putting a block down and seeing it, while the server already had it.
            boolean meshChanged = generation != builtGeneration;
            if (!meshChanged && System.nanoTime() - lastBuildNanos < REBUILD_INTERVAL_NANOS) {
                return true;   // keep the last frame's geometry; see REBUILD_INTERVAL_NANOS
            }
        }
        WholeViewScene rebuilt = WholeViewScene.build(frame);
        if (rebuilt == null) {
            return false;
        }
        WholeViewScene.Buffers fresh = rebuilt.upload(device, sectionBuffers, uploads);
        if (buffers != null) {
            buffers.close();
        }
        buffers = fresh;
        scene = rebuilt;
        lastBuildNanos = System.nanoTime();
        builtGeneration = SectionMeshCapture.generation();
        return true;
    }

    /**
     * Fills the atlas's mip levels once, and waits for them.
     *
     * <p>The work is a GPU operation on a command buffer of its own, submitted before the
     * first frame that samples the atlas. Waiting once at startup is what keeps level 0
     * and the generated levels from being read in the same submission that filled them.
     */
    private boolean generateAtlasMipmaps() {
        try {
            SdlGpuCommandBuffer cmdbuf = device.acquireCommandBuffer();
            cmdbuf.generateMipmaps(atlasTexture);
            MemorySegment fence = cmdbuf.submitAndAcquireFence();
            try {
                cmdbuf.waitForFence(fence);
            } finally {
                SdlNative.SDL_ReleaseGPUFence.invokeExact(device.handle(), fence);
            }
            return true;
        } catch (Throwable t) {
            log.warn("Thermite: SDL window view — atlas mipmap generation failed ({})",
                    t.toString());
            return false;
        }
    }

    private void draw(SdlGpuSwapchain.Frame present, FrameState.Frame frame) throws Throwable {
        // The push counter covers this pass: what one frame's worth of passes costs
        // in uniform pushes, against the four per slot that take effect.
        WholeViewScene.resetPushes();
        sectionBuffers.beginFrame();
        entities.uploads(uploads);
        long captureStarted = System.nanoTime();
        long captureAllocated = allocated();
        entities.beginFrame();
        captureEntitiesNanos += System.nanoTime() - captureStarted;
        captureEntitiesBytes += allocated() - captureAllocated;
        gui.uploads(uploads);
        captureStarted = System.nanoTime();
        captureAllocated = allocated();
        gui.beginFrame();
        captureGuiNanos += System.nanoTime() - captureStarted;
        captureGuiBytes += allocated() - captureAllocated;
        // This frame's lightmap first: an earlier pass in the same command buffer, so
        // the world below samples this frame's table rather than the last one's.
        lightmapLayer.render(present.commandBuffer());
        // The cells are uploaded outside the pass: an upload submits a command buffer of its
        // own, and only when the capture has a new mesh to give.
        boolean drawClouds = clouds != null && clouds.prepare(device);
        boolean drawGizmos = gizmos.prepare(device, frame);
        SdlGpuRenderPass pass = present.beginRenderPass(CLEAR.r(), CLEAR.g(), CLEAR.b(),
                CLEAR.a());
        boolean ended = false;
        try {
            recordFrame(pass, frame, viewport(present.width(), present.height(), frame),
                    swapFormat, present.width(), present.height(), true, !skyOnly, drawClouds,
                    drawGizmos, uploads, sky, pipelines, sampler);
            int[] marker = marker(present.width(), present.height());
            pass.setViewport(marker[0], marker[1], marker[2], marker[3], 0f, 1f);
            sky.draw(pass, CLEAR.r(), CLEAR.g(), CLEAR.b(), 1f, uploads);
            pass.end();
            ended = true;
        } finally {
            if (!ended) {
                try {
                    pass.end();
                } catch (Throwable endError) {
                    // Unwinding: the original failure is the one worth reporting.
                    log0("pass.end on the error path failed: " + endError);
                }
            }
        }
        // After the pass is recorded and before the frame is submitted: copies take effect only
        // for the command buffers submitted after them, so this is the one moment that is both
        // late enough to carry every layer's data and early enough to be seen by them.
        uploads.flush("frame geometry");
    }

    /**
     * Records one whole frame into a pass, in vanilla's order.
     *
     * <p>Both the swapchain pass and the offscreen twin that gets photographed come through
     * here, and that is the point of the method. They used to be two lists of draw calls, and
     * they disagreed: the twin drew the sky fill but not the disc, the terrain, the weather,
     * the entities and the GUI, and none of the sun, the moon, the clouds or the hand. Every
     * PNG a run has written therefore showed a frame with those layers missing — which is how
     * "the held item does not render" survived several commits of looking at the picture: the
     * picture was never asked to draw it.
     *
     * <p>Two passes are the caller's job rather than this one's: the lightmap's, which comes
     * earlier in the command buffer, and the clouds' upload, which submits a command buffer of
     * its own. So the clouds arrive here as a boolean, not as a call.
     *
     * @param format    the colour attachment's format; a pipeline belongs to one format
     * @param terrain   whether to draw the section meshes: a frame with no geometry still has a
     *                  sky, and the window presents it
     * @param drawClouds whether {@link CloudLayer#prepare} had cells to give this frame
     * @param fill      the pipeline the sky is filled with
     * @param layers    the terrain's pipelines, which belong to {@code format}
     * @param textures  the sampler the terrain's lightmap and atlas are bound with
     */
    private void recordFrame(SdlGpuRenderPass pass, FrameState.Frame frame, int[] viewport,
                             int format, int width, int height, boolean withGui,
                             boolean terrain, boolean drawClouds, boolean drawGizmos,
                             SdlGpuFrameUploads frameUploads, SolidFill fill,
                             TerrainPipelines layers, SdlGpuSampler textures)
            throws Throwable {
        pass.setViewport(viewport[0], viewport[1], viewport[2], viewport[3], 0f, 1f);
        long skyStarted = System.nanoTime();
        float[] skyColour = skyFillColour(frame);
        if (skyColour != null) {
            if (frameUploads == null) {
                fill.draw(pass, skyColour[0], skyColour[1], skyColour[2], 1f);
            } else {
                fill.draw(pass, skyColour[0], skyColour[1], skyColour[2], 1f, frameUploads);
            }
            if (fill == sky) {
                // Over the fill and under the discs: `core/sky` is the sky colour put
                // through the fog with FogSkyEnd, so the disc is sky overhead and fog at the
                // horizon, which is the haze vanilla has and a flat fill cannot.
                skyDisc.draw(pass, frame, atlas, skyColour);
                if (skyLayer != null) {
                    // With the sky, before the terrain and the clouds: see the note below.
                    skyLayer.draw(pass, frame, atlas, frameUploads);
                }
            }
        }
        skyNanos += System.nanoTime() - skyStarted;
        long skyTaken = (System.nanoTime() - skyStarted) / 1_000_000L;
        if (skyTaken > 100 && SKY_TIMED.add(skyTaken / 500)) {
            // A frame that freezes while the sun is in view has to be attributed: this
            // is the part of the frame that only changes when the sun is on screen.
            log.warn("Thermite: sky pass took {} ms (fill, disc, sun and moon)", skyTaken);
        }
        if (terrain && scene != null && buffers != null) {
            long terrainStarted = System.nanoTime();
            scene.pushUniforms(pass.commandBuffer(), compiled, atlas, frame);
            pass.bindVertexSamplers(0, lightmap, textures);
            pass.bindFragmentSamplers(0, atlasTexture, textures);
            for (int layer = 0; layer < scene.layerCount(); layer++) {
                if (scene.layerSections(layer) == 0) {
                    continue;
                }
                pass.bindGraphicsPipeline(layers.handle(layer));
                scene.record(pass, buffers, layer, sectionBuffers);
            }
            terrainNanos += System.nanoTime() - terrainStarted;
        }
        if (format != swapFormat) {
            // Everything below owns pipelines built for the swapchain's format. Metal keeps the
            // attachment format out of the pipeline, so recording them elsewhere happens to work
            // — which is exactly why it must not be relied on: a Vulkan or D3D12 pipeline would
            // reject it. The target asks for the swapchain's format for this reason, and if it
            // could not have it, the frame says what it left out.
            if (!FORMAT_NOTED) {
                FORMAT_NOTED = true;
                log.info("Thermite: recording into a {} target — the layers over the terrain "
                                + "were built for the swapchain's {}, so they are not recorded",
                        SdlGpuOffscreenTarget.formatName(format),
                        SdlGpuOffscreenTarget.formatName(swapFormat));
            }
            return;
        }
        if (drawClouds) {
            // After the terrain, which the clouds are depth-tested against; before the
            // weather and the entities, which are nearer and must draw over them.
            long cloudStarted = System.nanoTime();
            clouds.draw(pass, frame, atlas);
            cloudNanos += System.nanoTime() - cloudStarted;
        }
        long weatherStarted = System.nanoTime();
        weather.draw(pass, frame, atlas);
        weatherNanos += System.nanoTime() - weatherStarted;
        long entityStarted = System.nanoTime();
        entities.draw(pass, frame, atlas);
        entityNanos += System.nanoTime() - entityStarted;
        if (drawGizmos) {
            // With the entities, which is where vanilla draws the debug gizmos: over the world and
            // under the hand.
            long gizmoStarted = System.nanoTime();
            gizmos.draw(pass, frame, atlas);
            gizmoNanos += System.nanoTime() - gizmoStarted;
        }
        // The held item and the arm, after the world, the clouds, the weather and the
        // particles - which is where vanilla draws them, against a depth buffer it clears
        // first. See EntityLayer#drawHand.
        long handStarted = System.nanoTime();
        entities.drawHand(pass, frame, atlas);
        handNanos += System.nanoTime() - handStarted;
        // The GUI last, over the whole frame: it is screen-space, so it goes over the
        // world's viewport rather than inside it, and its pipelines do not test or
        // write depth.
        if (!withGui) {
            return;
        }
        if (net.minecraft.client.Minecraft.getInstance().screen != null) {
            // A screen replaces the world with a dimmed (and, in vanilla, blurred)
            // copy of it. The blur is unreachable from here, but the dim is not.
            gui.drawDim(pass, format, width, height);
        }
        long guiStarted = System.nanoTime();
        gui.draw(pass, frame, format, width, height);
        guiNanos += System.nanoTime() - guiStarted;
    }

    /** Whether the "this target's format is not the swapchain's" line has been logged. */
    private boolean FORMAT_NOTED;


    /**
     * The rectangle the world is drawn in: the swapchain image inset by
     * {@link #BORDER}, shrunk further on one axis so the frame's own aspect
     * ratio is kept and the view is not stretched by the SDL window's size.
     *
     * @return {@code {x, y, width, height}} in pixels
     */
    /**
     * The colour the sky is filled with.
     *
     * <p>Not the fog colour, which is what it used to be: the fog is what distant terrain
     * fades into, and the sky colour is what the game extracts into {@code SkyRenderState} -
     * a different colour, and the one vanilla's own sky pass paints. Filling with the fog
     * colour is why the daytime sky read as a flat blue that was not quite right.
     */
    /**
     * What {@code frame.view()} actually is: its translation and its basis lengths.
     *
     * <p>Everything that bakes a matrix relies on this being a plain world-to-camera matrix -
     * its translation the negated eye, its basis three unit vectors. A point at the eye came out
     * of it 447 blocks away, so that assumption is being checked here rather than assumed again:
     * a translation that is not {@code -eye}, or basis lengths that are not 1, says immediately
     * what kind of matrix it is.
     */
    private static String viewDescription(FrameState.Frame frame) {
        float[] m = frame.view();
        float x = (float) Math.sqrt(m[0] * m[0] + m[1] * m[1] + m[2] * m[2]);
        float y = (float) Math.sqrt(m[4] * m[4] + m[5] * m[5] + m[6] * m[6]);
        float z = (float) Math.sqrt(m[8] * m[8] + m[9] * m[9] + m[10] * m[10]);
        return String.format("t=(%.1f,%.1f,%.1f) basis=(%.3f,%.3f,%.3f)", m[12], m[13], m[14],
                x, y, z);
    }

    private static float[] skyFillColour(FrameState.Frame frame) {
        // The sky colour, and the disc grades it: filling with the fog colour instead made
        // the whole sky the fog's pale grey-blue, because the disc does not cover every pixel
        // that the fill does - the fill is what a frame falls back to everywhere the disc is
        // clipped. Below the horizon is the fog colour, and that band is the disc's own lower
        // edge, which is where vanilla puts it too.
        var sky = SkyCapture.latest();
        if (sky != null && sky.skyColor != 0) {
            int rgb = sky.skyColor;
            return new float[] {((rgb >> 16) & 0xFF) / 255f, ((rgb >> 8) & 0xFF) / 255f,
                    (rgb & 0xFF) / 255f};
        }
        return frame.skyColour();
    }

    private static int[] viewport(int width, int height, FrameState.Frame frame) {
        int innerWidth = Math.max(1, width);
        int innerHeight = Math.max(1, height);
        float aspect = projectionAspect(frame);
        int w = innerWidth;
        int h = Math.round(innerWidth / aspect);
        if (h > innerHeight) {
            h = innerHeight;
            w = Math.round(innerHeight * aspect);
        }
        w = Math.max(1, Math.min(w, innerWidth));
        h = Math.max(1, Math.min(h, innerHeight));
        return new int[] {(width - w) / 2, (height - h) / 2, w, h};
    }

    /** The marker square's rectangle: {@code {x, y, width, height}} in pixels. */
    private static int[] marker(int width, int height) {
        if (!MARKER_SHOWN) {
            // A zero-sized viewport: the marker's draw covers nothing, and the reference check
            // expects no magenta at all.
            return new int[] {0, 0, 0, 0};
        }
        return new int[] {MARKER_INSET, MARKER_INSET, Math.min(MARKER, width),
                Math.min(MARKER, height)};
    }

    /**
     * The aspect ratio the frame's projection was built for, taken from the
     * matrix itself: {@code m11/m00} is the aspect for a perspective projection,
     * because {@code m00 = f/aspect} and {@code m11 = f}.
     *
     * <p>The matrix is the right source rather than the window size, because the
     * projection is what the draw actually uses: if the two disagreed, matching
     * the window would stretch the world. The first run of this renderer did
     * stretch it, from a bug of its own — {@code frame.windowWidth() /
     * frame.windowHeight()} is integer division on two ints, which came out
     * {@code 1}, and the world was drawn in a 912×912 square inside a 1708×960
     * frame. Reading the ratio from the matrix cannot divide two ints.
     */
    static float projectionAspect(FrameState.Frame frame) {
        float[] projection = frame.projection();
        float aspect = projection[0] == 0f ? 1f : projection[5] / projection[0];
        return Float.isFinite(aspect) && aspect > 0.05f && aspect < 20f ? aspect : 1f;
    }

    /**
     * Whether this frame is one worth photographing.
     *
     * <p>Two conditions, and both are about the hand. Vanilla draws the arm and the held item
     * only in first person, and only while no screen is open — a screen replaces the frame with
     * a dimmed world and no hand at all. Every reference frame this harness has written so far
     * happened to catch the inventory open, so the picture behind the window contained no hand
     * by construction, and four commits of looking at it could not have found one.
     *
     * <p>"A screen is not open" is read from the game. "Vanilla produced a hand" is read from
     * the capture rather than guessed from the camera mode: a hand batch this frame is direct
     * evidence that the game itself decided to draw one, whatever the camera is doing.
     *
     * <p>{@code -PthermiteOpenInventory} is the documented exception — that switch exists to
     * photograph a screen, so it keeps the frame where it is.
     */
    private boolean frameWorthPhotographing() {
        if (OPEN_INVENTORY) {
            return true;
        }
        return Minecraft.getInstance().screen == null && entities.handInFrame() > 0;
    }

    /**
     * Renders the scene the window just presented into an offscreen target of
     * the same size, reads it back and measures it — the only view of those
     * pixels this process is allowed to have. The frame is also written to
     * {@code run/thermite-sdl-window-frame.png}.
     */
    private void analyseReference(FrameState.Frame frame) {
        try {
            int width = swapchain.width() > 0 ? swapchain.width() : WIDTH;
            int height = swapchain.height() > 0 ? swapchain.height() : HEIGHT;
            // The swapchain's own format, not RGBA: the frame is measured against the pixels
            // the window presented, so it is rendered with the window's pipelines rather than
            // with a second set built for a different attachment format.
            try (SdlGpuOffscreenTarget target = SdlGpuOffscreenTarget.create(device, width,
                    height, swapFormat)) {
                // Only a device that cannot render into the swapchain's format lands here with
                // its own pipelines, and then the reference frame is incomplete by construction.
                boolean ownPipelines = target.format() != swapFormat;
                TerrainPipelines referencePipelines = ownPipelines
                        ? TerrainPipelines.create(device, target.format(),
                                device.preferredDepthStencilFormat(),
                                WholeViewScene.LAYOUT.toVertexInput(
                                        compiled[0].reflection().inputs()),
                                vs, fs, fsCutout)
                        : pipelines;
                SolidFill referenceSky = ownPipelines
                        ? SolidFill.create(device, compiler, target.format(),
                                device.preferredDepthStencilFormat())
                        : sky;
                try {
                    int[] viewport = viewport(target.width(), target.height(), frame);
                    try (Arena arena = Arena.ofConfined()) {
                        MemorySegment pixels = arena.allocate(target.byteSize());
                        renderReference(target, referenceSky, referencePipelines, viewport,
                                frame, target.format(), true, sampler, pixels);
                        analyse(pixels, width, height, viewport, frame);
                        // The same frame without the HUD, kept for the comparison against
                        // the game's own frame: "the HUD is where vanilla puts it" is only
                        // a measurement if the version without it is measured too.
                        MemorySegment without = arena.allocate(target.byteSize());
                        renderReference(target, referenceSky, referencePipelines, viewport,
                                frame, target.format(), false, sampler, without);
                        // And once more with the atlas sampled without its mip levels, so
                        // the speckle the mips are supposed to remove is measured on the
                        // same view rather than asserted.
                        MemorySegment noMips = arena.allocate(target.byteSize());
                        renderReference(target, referenceSky, referencePipelines, viewport,
                                frame, target.format(), true, samplerNoMips, noMips);
                        speckleWith = speckle(pixels, width, height);
                        speckleWithout = speckle(noMips, width, height);
                        logSpeckle(width, height);

                        keepReference(copy(pixels), copy(without), width, height);
                    }
                } finally {
                    if (ownPipelines) {
                        referencePipelines.close();
                        referenceSky.close();
                    }
                }
            }
        } catch (Throwable t) {
            log.warn("Thermite: SDL window view — reference frame failed ({})", t.toString());
            log.warn("Thermite: SDL window view — reference frame stack trace:", t);
        }
    }

    /**
     * Renders the reference frame — the twin of what the window presented — into the
     * offscreen target, with or without the GUI.
     *
     * <p>The twin goes through the same {@link #recordFrame} the window does, so the picture
     * written beside the game's own frame contains every layer the window presented. The
     * variant without the GUI is what makes the HUD check a measurement: both images come
     * from the same frame, the same tick and the same code path, and differ only in whether
     * the GUI is drawn.
     */
    private void renderReference(SdlGpuOffscreenTarget target, SolidFill referenceSky,
                                 TerrainPipelines referencePipelines, int[] viewport,
                                 FrameState.Frame frame, int colourFormat, boolean withGui,
                                 SdlGpuSampler textureSampler, MemorySegment pixels)
            throws Throwable {
        // The cells are uploaded outside the pass, exactly as the window does it: an upload
        // submits a command buffer of its own. Idempotent within a frame.
        boolean drawClouds = clouds != null && clouds.prepare(device);
        boolean drawGizmos = gizmos.prepare(device, frame);
        // The photographed frame submits its own command buffer, and a copy queued into the
        // window's batch would land after that submission - and after any arena the batch still
        // refers to has been retired. Both layers fall back to their own one-shot uploads here,
        // which is what the photographed frame wants anyway.
        entities.uploads(null);
        gui.uploads(null);
        try {
            target.renderToRgba(CLEAR, (pass, w, h) -> {
                recordFrame(pass, frame, viewport, colourFormat, w, h, withGui, !skyOnly,
                        drawClouds, drawGizmos, null, referenceSky, referencePipelines,
                        textureSampler);
                int[] marker = marker(w, h);
                pass.setViewport(marker[0], marker[1], marker[2], marker[3], 0f, 1f);
                referenceSky.draw(pass, CLEAR.r(), CLEAR.g(), CLEAR.b(), 1f);
            }, pixels);
        } finally {
            entities.uploads(uploads);
            gui.uploads(uploads);
        }
    }

    /**
     * How speckled a band of the frame is: the fraction of horizontally adjacent pixel
     * pairs whose luminance differs by more than 12 levels.
     *
     * <p>This is the artifact mipmaps remove. A leaf or grass texture minified into one
     * pixel without a mip chain picks one texel out of four or sixteen, so neighbouring
     * pixels jump between unrelated texels; with mips the level is filtered first and the
     * jumps shrink. The band is the middle of the frame — far enough that blocks are
     * sub-pixel, near enough that the terrain still fills it.
     */
    private void logSpeckle(int width, int height) {
        log.info("Thermite: SDL window view — distant terrain speckle in band [{}] of {}x{}: "
                        + "{}% of adjacent pixel pairs differ by more than 12 levels with "
                        + "mipmaps, {}% without them (atlas mips {}, {} levels)",
                band(width, height), width, height, String.format("%.1f", speckleWith * 100),
                String.format("%.1f", speckleWithout * 100),
                mipmapsGenerated ? "generated" : "not generated", atlasTexture.numLevels());
    }

    private static String band(int width, int height) {
        return (width / 8) + ", " + (height / 4) + ", " + (3 * width / 4) + ", "
                + (height / 4);
    }

    /** Fraction of adjacent pixel pairs in the band that differ by more than 12 levels. */
    static double speckle(MemorySegment pixels, int width, int height) {
        int x0 = width / 8;
        int x1 = width - width / 8;
        int y0 = height / 4;
        int y1 = height / 2;
        long noisy = 0;
        long total = 0;
        for (int y = y0; y < y1; y++) {
            float previous = Float.NaN;
            for (int x = x0; x < x1; x++) {
                long offset = ((long) y * width + x) * 4;
                float lum = 0.2126f * (pixels.get(ValueLayout.JAVA_BYTE, offset) & 0xFF)
                        + 0.7152f * (pixels.get(ValueLayout.JAVA_BYTE, offset + 1) & 0xFF)
                        + 0.0722f * (pixels.get(ValueLayout.JAVA_BYTE, offset + 2) & 0xFF);
                if (!Float.isNaN(previous)) {
                    total++;
                    if (Math.abs(lum - previous) > 12f) {
                        noisy++;
                    }
                }
                previous = lum;
            }
        }
        return total == 0 ? 0 : (double) noisy / total;
    }

    /** A tight copy of an RGBA image, so it outlives the arena that held it. */    /** A tight copy of an RGBA image, so it outlives the arena that held it. */
    private static byte[] copy(MemorySegment pixels) {
        return pixels.reinterpret(Long.MAX_VALUE).asSlice(0, pixels.byteSize()).toArray(
                ValueLayout.JAVA_BYTE);
    }

    /** Keeps the two reference images for the comparison against the game's frame. */
    private void keepReference(byte[] withGui, byte[] withoutGui, int width, int height) {
        referenceWithGui = withGui;
        referenceWithoutGui = withoutGui;
        referenceWidth = width;
        referenceHeight = height;
        referenceTakenMillis = System.currentTimeMillis();
        referenceCompared = false;
    }

    private void analyse(MemorySegment pixels, int width, int height, int[] viewport,
                         FrameState.Frame frame) {
        int total = 0;
        int magenta = 0;
        Set<Integer> colours = new HashSet<>();
        for (int y = 0; y < height; y += 3) {
            for (int x = 0; x < width; x += 3) {
                long offset = ((long) y * width + x) * 4;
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
        File file = new File(Minecraft.getInstance().gameDirectory,
                "thermite-sdl-window-frame.png");
        writePng(pixels, width, height, file);
        int[] marker = marker(width, height);
        float expected = (float) marker[2] * marker[3] / ((float) width * height);
        float[] projection = frame.projection();
        log.info("Thermite: SDL window view — projection m22={} m32={} (m32 about -0.1 is a "
                        + "standard OpenGL depth range, about -0.05 reversed)", projection[10],
                projection[11]);
        log.info("Thermite: SDL window view — reference frame {}x{}, world viewport "
                        + "{}x{}+{}+{} (projection aspect {}, window {}x{}), sampled {} px: {} "
                        + "magenta ({}%, expected {}%), {} distinct colours; written to {}",
                width, height, viewport[2], viewport[3], viewport[0], viewport[1],
                String.format("%.3f", projectionAspect(frame)), frame.windowWidth(),
                frame.windowHeight(), total, magenta, Math.round(100f * magenta / total),
                Math.round(100f * expected), colours.size(), file.getAbsolutePath());
        if (total == 0) {
            log.error("Thermite: SDL window view FAILED — the reference frame is empty");
        } else if (magenta < Math.round(total * expected) / 2) {
            log.error("Thermite: SDL window view FAILED — the reference frame has {} magenta "
                            + "samples, but the {}x{} marker should cover about {}", magenta,
                    MARKER, MARKER, Math.round(total * expected));
        } else if (magenta > Math.round(total * expected) * 2) {
            // The sky pass covers the viewport, so magenta inside it means the sky
            // was not drawn and the clear colour is showing through the world.
            log.error("Thermite: SDL window view FAILED — the reference frame has {} magenta "
                            + "samples against the {} the marker accounts for ({}), so the "
                            + "magenta clear colour is showing inside the world viewport: the "
                            + "sky was not drawn", magenta, Math.round(total * expected),
                    MARKER_SHOWN ? "the " + MARKER + "x" + MARKER + " marker" : "no marker drawn");
        } else if (colours.size() < 50) {
            log.error("Thermite: SDL window view FAILED — the reference frame has only {} "
                    + "distinct colours, so the world is not being drawn", colours.size());
        } else {
            log.info("Thermite: SDL window view PASSED — the presented frame's twin holds "
                    + "Minecraft's world{}", MARKER_SHOWN
                            ? ", marked by the " + MARKER + " px magenta square"
                            : " with no magenta showing through it");
        }
    }

    /**
     * Compares the two reference frames against the game's own frame, region by region,
     * once that frame has been written.
     *
     * <p>The regions are the parts of the HUD whose position is vanilla's own arithmetic:
     * the hotbar is {@code 182x22} GUI units at the bottom centre, the crosshair is
     * {@code 16x16} at the centre. "The HUD is drawn" and "the HUD is drawn where vanilla
     * puts it" are different claims, so the metric is the fraction of pixels in those
     * regions that agree with the game's frame to within 24 levels per channel — computed
     * for the reference frame with the GUI and for the same frame without it.
     */
    private void compareWithGameFrame() {
        if (referenceCompared || referenceWithGui == null) {
            return;
        }
        File file = new File(Minecraft.getInstance().gameDirectory, "thermite-gl-frame.png");
        if (!file.isFile() || file.lastModified() < referenceTakenMillis) {
            return;   // not written yet
        }
        try (NativeImage image = NativeImage.read(new java.io.FileInputStream(file))) {
            int width = Math.min(referenceWidth, image.getWidth());
            int height = Math.min(referenceHeight, image.getHeight());
            int[] game = new int[width * height];
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    game[y * width + x] = image.getPixel(x, y);
                }
            }
            var window = Minecraft.getInstance().getWindow();
            int scale = Math.max(1, window.getGuiScale());
            Region[] regions = {
                    new Region("hotbar", (width - 182 * scale) / 2, height - 22 * scale,
                            182 * scale, 22 * scale),
                    new Region("crosshair", width / 2 - 8 * scale, height / 2 - 8 * scale,
                            16 * scale, 16 * scale),
                    // The inventory's own panel: vanilla's 176x166 GUI units, centred. With a
                    // screen open this region is the one that can fail for the reason under
                    // test — the panel is drawn by core/gui, which no HUD frame exercises.
                    new Region("screen panel", width / 2 - 88 * scale, height / 2 - 83 * scale,
                            176 * scale, 166 * scale),
                    new Region("whole frame", 0, 0, width, height)};
            for (Region region : regions) {
                String with = agreement(referenceWithGui, width, height, game, region);
                String without = agreement(referenceWithoutGui, width, height, game, region);
                log.info("Thermite: SDL window view — {} [{}, {}, {}, {}] (GUI scale {}): {} of "
                                + "pixels within 24 levels of the game's own frame with the GUI, "
                                + "{} without it", region.name(), region.x(), region.y(),
                        region.width(), region.height(), scale, with, without);
            }
            referenceCompared = true;
            // The two images were ~13 MB of heap kept only for this comparison.
            referenceWithGui = null;
            referenceWithoutGui = null;
        } catch (Throwable t) {
            log.warn("Thermite: SDL window view — comparing with the game's frame failed ({})",
                    t.toString());
        }
    }

    /** A named rectangle of the frame, in pixels. */
    private record Region(String name, int x, int y, int width, int height) {}

    /** Fraction of a region's pixels within 24 levels per channel of the game's frame. */
    private static String agreement(byte[] pixels, int width, int height, int[] game,
                                    Region region) {
        if (pixels == null) {
            return "no frame";
        }
        int close = 0;
        int total = 0;
        int y0 = region.y();
        int x0 = region.x();
        int regionHeight = region.height();
        int regionWidth = region.width();
        for (int y = Math.max(0, y0); y < Math.min(height, y0 + regionHeight); y++) {
            for (int x = Math.max(0, x0); x < Math.min(width, x0 + regionWidth); x++) {
                int at = (y * width + x) * 4;
                int r = pixels[at] & 0xFF;
                int g = pixels[at + 1] & 0xFF;
                int b = pixels[at + 2] & 0xFF;
                int packed = game[y * width + x];
                int gr = (packed >> 16) & 0xFF;
                int gg = (packed >> 8) & 0xFF;
                int gb = packed & 0xFF;
                total++;
                if (Math.abs(r - gr) <= 24 && Math.abs(g - gg) <= 24 && Math.abs(b - gb) <= 24) {
                    close++;
                }
            }
        }
        return total == 0 ? "empty" : String.format("%.1f%%", 100.0 * close / total);
    }

    private static void writePng(MemorySegment pixels, int width, int height, File file) {
        NativeImage image = new NativeImage(NativeImage.Format.RGBA, width, height, false);
        try {
            MemorySegment dst = MemorySegment.ofAddress(image.getPointer())
                    .reinterpret((long) width * height * 4);
            MemorySegment.copy(pixels, 0, dst, 0, (long) width * height * 4);
            image.writeToFile(file);
        } catch (Throwable t) {
            log0("writing " + file + " failed: " + t);
        } finally {
            image.close();
        }
    }

    /**
     * Takes this frame's keyboard and pointer snapshot and names the change.
     *
     * <p>One line per change of the held set, not per frame: a frame is 11 ms and a held
     * key is a state, so a line per frame would be the log of the renderer rather than
     * the log of the input. A line here is the only evidence that the SDL side works at
     * all - SDL_GetKeyboardState reads a table that a pump fills, so a missing pump
     * prints "nothing held" however hard a key is pressed.
     */
    /**
     * Keeps the swapchain's present mode in step with the game's own vsync option.
     *
     * <p>The option reaches GLFW's swap interval, and GLFW has not presented this window since it
     * was claimed - so an "unlimited" frame rate stayed pinned to the display's refresh rate at
     * exactly 60, with the hardware idle. Asked once a frame and changed only when it changes.
     */
    private void followVsync() {
        try {
            boolean vsync = Minecraft.getInstance().options.enableVsync().get();
            if (vsyncApplied != null && vsync == vsyncApplied) {
                return;
            }
            vsyncApplied = vsync;
            boolean accepted = device.setPresentMode(window, vsync);
            log.info("Thermite: swapchain — presenting {}, the game's vsync option is {}, {}",
                    vsync ? "VSYNC" : "IMMEDIATE", vsync, accepted ? "accepted" : "REFUSED");
        } catch (Throwable t) {
            log.warn("Thermite: swapchain — the present mode could not be set ({})", t.toString());
        }
    }

    private void pollInput() {
        if (input == null) {
            return;
        }
        try {
            if (SDL_INPUT && !raised) {
                // Showing a window does not decide who holds the keyboard: the game's own
                // window is created and focused afterwards and takes it back. SDL reports no
                // keys and no pointer motion for a window without focus, so ask once, on the
                // first frame the window draws, and say whether the ask worked.
                raised = true;
                boolean asked = input.raise();
                input.poll();
                log.info("Thermite: window input — asked for the keyboard ({}), the window is {}",
                        asked, input.focused() ? "focused" : "NOT focused yet");
            }
            input.poll();
            // Once a second, the five facts that decide whether input can work at all: whether
            // this window has the keyboard, whether the game has the pointer, whether a screen is
            // open, and how many keys SDL can see. A frame cannot be interrogated for these, and
            // "the keys do nothing" has five different causes behind it.
            if (SDL_INPUT && System.nanoTime() - lastInputReportNanos > 1_000_000_000L) {
                lastInputReportNanos = System.nanoTime();
                Minecraft minecraft = Minecraft.getInstance();
                int down = 0;
                for (int scancode = 0; scancode < input.heldCount(); scancode++) {
                    if (input.held(scancode)) {
                        down++;
                    }
                }
                log.info("Thermite: input state — window {}, keys held {}, pointer {}, grabbed {}, "
                                + "screen {}, relative {}, polls {}",
                        input.focused() ? "focused" : "NOT focused", down,
                        input.buttons(), minecraft.mouseHandler != null
                                && minecraft.mouseHandler.isMouseGrabbed(),
                        minecraft.screen == null ? "none"
                                : minecraft.screen.getClass().getSimpleName(),
                        SdlInputBridge.relative(), input.polls());
            }
            // The pointer's mode first: the position is only a position when it is not locked.
            SdlInputBridge.followGrab(Minecraft.getInstance());
            SdlInputBridge.forwardMouse(Minecraft.getInstance());
            SdlInputBridge.forwardKeys(Minecraft.getInstance());
            // The game takes the keyboard back whenever it grabs the pointer - which is what
            // closing a menu does - and SDL then reports no keys and no motion at all. Taking it
            // back is the only way the window stays usable, and once a second is enough: a
            // window server that refuses does not need asking sixty times.
            if (SDL_INPUT && !input.focused()
                    && System.nanoTime() - lastRaiseNanos > 1_000_000_000L) {
                lastRaiseNanos = System.nanoTime();
                input.raise();
                input.poll();
            }
            String held = input.describeHeld();
            if (!held.equals(inputHeld)) {
                log.info("Thermite: window input — {} ({} polls, buttons {}, window {})",
                        held, input.polls(), input.buttons(),
                        input.focused() ? "focused" : "NOT focused: SDL reports no keys");
                inputHeld = held;
            }
        } catch (Throwable t) {
            log.warn("Thermite: window input failed ({})", t.toString());
            input = null;
        }
    }

    /**
     * How unevenly the frames arrived, not how many of them did.
     *
     * <p>A mean frame rate hides the thing that is felt: a run that averages 140 fps and drops to
     * 68 once a second looks like a smooth run in a one-number summary and stutters in the window.
     * The period is taken from hook entry to hook entry, so it is the whole frame - the game's work
     * and ours - and the max says what the worst one was.
     */
    private String periodDescription() {
        if (periodCount == 0) {
            return "no frame periods yet";
        }
        long[] sorted = java.util.Arrays.copyOf(periods, periodCount);
        java.util.Arrays.sort(sorted);
        long over10 = 0;
        for (long period : sorted) {
            if (period > 10_000_000L) {
                over10++;
            }
        }
        return String.format(java.util.Locale.ROOT,
                "frame period p50 %d ms, p95 %d ms, worst %d ms, %d of %d frames over 10 ms",
                sorted[periodCount / 2] / 1_000_000L,
                sorted[Math.min(periodCount - 1, periodCount * 95 / 100)] / 1_000_000L,
                sorted[periodCount - 1] / 1_000_000L, over10, periodCount);
    }

    /**
     * Collections and collection milliseconds since the last line, from the JVM's own counters.
     *
     * <p>The renderer allocates a copy of every visible vertex every frame, plus a batch list, so
     * a run of frames that take twice as long as the rest has a candidate cause that is neither
     * the game nor the GPU, and this is the number that says whether it is the collector.
     */
    /**
     * Bytes the render thread allocated per frame since the last line.
     *
     * <p>Only the render thread: the game's own worker threads and the client tick are not this
     * renderer's allocations, and mixing them in would hide a frame loop that allocates.
     */
    private String allocationDescription() {
        if (THREADS == null) {
            return "allocation not measured on this JVM";
        }
        if (!THREADS.isThreadAllocatedMemoryEnabled()) {
            THREADS.setThreadAllocatedMemoryEnabled(true);
        }
        long now = THREADS.getThreadAllocatedBytes(Thread.currentThread().getId());
        if (now < 0 || allocatedAtReport < 0 || hookFrames == 0) {
            allocatedAtReport = now;
            return "allocation counters starting";
        }
        long perFrame = (now - allocatedAtReport) / hookFrames;
        allocatedAtReport = now;
        return String.format(java.util.Locale.ROOT, "render thread allocates %.1f kB a frame",
                perFrame / 1024.0);
    }

    private String gcDescription() {
        long count = 0;
        long millis = 0;
        for (java.lang.management.GarbageCollectorMXBean bean
                : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
            count += Math.max(0, bean.getCollectionCount());
            millis += Math.max(0, bean.getCollectionTime());
        }
        // The collector by name, so a run's log says which one produced its pauses: the same
        // build with G1 and with ZGC is two different sets of numbers, and "GC 1 collection in
        // 103 ms" means something different in each.
        StringBuilder names = new StringBuilder();
        for (java.lang.management.GarbageCollectorMXBean bean
                : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
            names.append(names.length() == 0 ? "" : " / ").append(bean.getName());
        }
        String text = gcCountAtReport < 0
                ? "GC " + names + " counters starting"
                : String.format(java.util.Locale.ROOT, "GC %s %d collections in %d ms", names,
                        count - gcCountAtReport, millis - gcMillisAtReport);
        gcCountAtReport = count;
        gcMillisAtReport = millis;
        return text;
    }

    /**
     * The parts of the hook, in milliseconds per frame, so the largest one is the one to cut.
     *
     * <p>The bake is inside the terrain time and is printed separately: it is the per-vertex
     * cost of adding a section's origin to every vertex it draws, which is the price of the
     * single uniform push per frame.
     */
    private String stagesDescription() {
        if (hookFrames == 0) {
            return "stages none";
        }
        double count = hookFrames;
        return String.format(java.util.Locale.ROOT,
                "stages: sky %.2f, terrain %.2f (bake %.2f), clouds %.2f, weather %.2f, "
                        + "entities %.2f, gizmos %.2f, hand %.2f, gui %.2f, acquire %.2f ms",
                skyNanos / 1e6 / count, terrainNanos / 1e6 / count,
                SectionMeshCapture.takeBakedNanos() / 1e6 / count,
                cloudNanos / 1e6 / count, weatherNanos / 1e6 / count,
                entityNanos / 1e6 / count, gizmoNanos / 1e6 / count,
                handNanos / 1e6 / count, guiNanos / 1e6 / count,
                acquireNanos / 1e6 / count)
                + String.format(java.util.Locale.ROOT,
                        "; captured entities %.2f ms/%.0f kB, GUI %.2f ms/%.0f kB",
                        captureEntitiesNanos / 1e6 / count, captureEntitiesBytes / 1024.0 / count,
                        captureGuiNanos / 1e6 / count, captureGuiBytes / 1024.0 / count);
    }

    private void report() {
        if (scene == null) {
            // The first progress line arrives before the world's first scene exists; the full
            // report needs it, and a NullPointerException there ended the whole run (the frame
            // loop catches Throwable, and a failed report is indistinguishable from a failed
            // frame). A line that says so is enough for the scene - but the clouds keep their own
            // counts whether a world frame arrived or not, and a screen left open is exactly when
            // the window sits in this state for minutes, so those counts are worth printing.
            long idleNanos = System.nanoTime() - startNanos;
            log.info("Thermite: SDL window view — {} frames, {} fps, no scene yet, clouds: {}",
                    frames, Math.round(idleNanos == 0 ? 0 : frames * 1e9 / idleNanos),
                    clouds == null ? "no cloud pass" : clouds.describe());
            return;
        }
        // Two rates, because they answer different questions. "Since start" is dragged down by
        // the seconds before the first frame presented - the atlas dump, the shader compiles, the
        // chunk load - and never recovers within a run, so it cannot say whether the frame rate
        // just changed. "This second" is the frames in the last reporting interval.
        long now = System.nanoTime();
        long elapsedNanos = now - startNanos;
        double fps = elapsedNanos == 0 ? 0 : frames * 1e9 / elapsedNanos;
        long intervalNanos = now - (reportNanos == 0 ? startNanos : reportNanos);
        int intervalFrames = frames - (int) hookFramesAtReport;
        double recentFps = intervalNanos <= 0 ? 0 : intervalFrames * 1e9 / intervalNanos;
        double hookMs = hookFrames == 0 ? 0 : hookNanos / 1_000_000.0 / hookFrames;
        double geometryMs = hookFrames == 0 ? 0 : geometryNanos / 1_000_000.0 / hookFrames;
        // The descriptions come first: all three read the counters the resets below clear.
        String period = periodDescription();
        String collections = gcDescription();
        String allocation = allocationDescription();
        String stages = stagesDescription();
        reportNanos = now;
        hookFramesAtReport = frames;
        hookNanos = 0;
        geometryNanos = 0;
        hookFrames = 0;
        periodCount = 0;
        skyNanos = 0;
        terrainNanos = 0;
        cloudNanos = 0;
        weatherNanos = 0;
        entityNanos = 0;
        gizmoNanos = 0;
        handNanos = 0;
        guiNanos = 0;
        acquireNanos = 0;
        captureGuiNanos = 0;
        captureGuiBytes = 0;
        captureEntitiesNanos = 0;
        captureEntitiesBytes = 0;
        FrameState.Frame frame = FrameState.latest();
        int visible = frame == null ? 0 : frame.visible().size();
        StringBuilder layers = new StringBuilder();
        for (int layer = 0; layer < scene.layerCount(); layer++) {
            if (layer > 0) {
                layers.append(", ");
            }
            layers.append(scene.layerSections(layer)).append(' ')
                    .append(WholeViewScene.layerName(layer));
        }
        log.info("Thermite: SDL window view — {} frames ({} presented, {} skipped), {} sections "
                        + "visible, {} drawn ({}; {} near plane, {} with no mesh), {} vertices, "
                        + "{} stored meshes ({} KiB, {}), section arena {} ({}, {} uploads; {}), "
                        + "weather {} frames ({} vertices last), "
                        + "entities {}/{} batches ({} vertices last), hand {} calls / {} in frame, particle facing min {}, delta {}, view {}, "
                        + "{} without a texture, "
                        + "{} stale ({} calls), lightmap {}, fog {}, sky {}, clouds: {}, {}, {}, input {}, "
                        + "GUI {}, gizmos {} {} , pushes {}, "
                        + "heap {}, swapchain {}x{}, {} fps this second ({} since start, {} ms "
                        + "per frame), our hook {} ms a frame ({} ms of it geometry), {}, {}, "
                        + "{}, {}, {}, gates {}",
                frames, presented, skipped, visible, scene.sections(), layers,
                scene.nearPlane(), Math.max(0, visible - scene.layerSections(0)
                        - scene.nearPlane()), scene.vertexCount(), SectionMeshCapture.held(),
                SectionMeshCapture.heldBytes() / 1024, SectionMeshCapture.describeBound(),
                sectionBuffers == null ? -1 : sectionBuffers.bytes() / 1024 / 1024,
                sectionBuffers == null ? "no arena" : "MiB on the GPU",
                sectionBuffers == null ? 0 : sectionBuffers.uploads(),
                sectionBuffers == null ? "none" : sectionBuffers.describe(),
                weather.drawnFrames(),
                weather.lastVertices(), entities.lastBatches(), entities.lastCaptured(),
                entities.lastVertices(), HandCapture.calls(), entities.handInFrame(),
                entities.facingReport(),
                entities.deltaReport(),
                viewDescription(frame),
                entities.lastSkippedTexture(),
                EntityCapture.stale(),
                entities.callCounts(),
                lightmapLayer.describe(), fogDescription(frame), SkyCapture.describe(),
                clouds == null ? "no cloud pass" : clouds.describe(), CloudCapture.describe(),
                GlSuppression.describe(),
                SdlInputBridge.active() ? SdlInputBridge.describe() : "input from GLFW",
                gui.describe(),
                gizmos.describe(), GizmoCapture.describe(),
                WholeViewScene.pushCounts(), heapDescription(),
                swapchain.width(), swapchain.height(),
                Math.round(recentFps), Math.round(fps),
                Math.round(1000.0 / Math.max(1.0, recentFps)),
                String.format(java.util.Locale.ROOT, "%.2f", hookMs),
                String.format(java.util.Locale.ROOT, "%.2f", geometryMs),
                period, collections, allocation, stages,
                uploads == null ? "uploads none" : uploads.describe(),
                stalledText());
    }

    /**
     * Heap in use against its ceiling, and - every ten seconds - what of it survives a
     * collection.
     *
     * <p>The two answer different questions and the difference is the whole memory
     * story. If the heap sits near its ceiling and the live set is a fraction of it, the
     * renderer is *churning*: it is allocating and dropping hundreds of megabytes a
     * second, and GC has no choice but to run flat out. If the live set is the whole
     * heap, it is holding the memory and something has to be freed. Forcing the
     * collection is the only way to tell them apart, which is why it is here and not
     * left to a profiler: it has to be the same process that drew the frames.
     */
    /**
     * Whether this reporting line forces a collection to measure the live set.
     *
     * <p>Off by default, and it was on: a full collection every ten seconds is a hitch in the very
     * thing being measured, and a player watching the window sees a stutter on a ten-second
     * clock. The live-set figure is worth having when memory is the question -
     * {@code -Dthermite.heapProbe=true} - and not otherwise.
     */
    private static final boolean HEAP_PROBE = Boolean.getBoolean("thermite.heapProbe");

    private String heapDescription() {
        Runtime runtime = Runtime.getRuntime();
        long usedMiB = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024);
        long maxMiB = runtime.maxMemory() / (1024 * 1024);
        long now = System.nanoTime();
        if (!HEAP_PROBE || now - lastCollectionNanos < 10_000_000_000L) {
            return usedMiB + "/" + maxMiB + " MiB";
        }
        lastCollectionNanos = now;
        System.gc();
        long liveMiB = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024);
        return usedMiB + "/" + maxMiB + " MiB, " + liveMiB + " live after a collection, rss "
                + residentMiB() + " MiB";
    }

    private long lastCollectionNanos = System.nanoTime();

    /** The process' resident size in MiB, or -1 when it cannot be read. */
    private long residentMiB = -1;
    private long lastResidentNanos;

    /**
     * The process' resident set size, from {@code ps}.
     *
     * <p>The heap line says what the JVM thinks it holds; RSS says what the operating system has
     * actually given the process, which is where a leak in native memory - a GPU texture, a
     * buffer, an arena - shows up and a heap graph does not. Read once every ten seconds because
     * spawning a process is not free.
     */
    private long residentMiB() {
        long now = System.nanoTime();
        if (now - lastResidentNanos < 10_000_000_000L) {
            return residentMiB;
        }
        lastResidentNanos = now;
        try {
            Process process = new ProcessBuilder("ps", "-o", "rss=", "-p",
                    Long.toString(ProcessHandle.current().pid())).redirectErrorStream(true).start();
            String text = new String(process.getInputStream().readAllBytes()).trim();
            process.waitFor();
            if (!text.isEmpty()) {
                residentMiB = Long.parseLong(text.split("\s+")[0]) / 1024;
            }
        } catch (Throwable t) {
            residentMiB = -1;
        }
        return residentMiB;
    }

    /**
     * The captured fog, plus whether its colour is the same one this frame was
     * rendered with. The two are written by the same {@code FogRenderer.setupFog}
     * call, so a difference means the two captures came from different frames and
     * the frame is being lit and fogged with values that do not belong together.
     */
    private static String fogDescription(FrameState.Frame frame) {
        float[] fog = FogCapture.latest();
        float[] sky = frame == null ? null : frame.skyColour();
        if (fog == null || sky == null) {
            return FogCapture.describe() + (sky == null ? " (frame has no fog colour)" : "");
        }
        boolean same = Math.abs(fog[0] - sky[0]) < 1e-3f
                && Math.abs(fog[1] - sky[1]) < 1e-3f
                && Math.abs(fog[2] - sky[2]) < 1e-3f;
        return FogCapture.describe() + (same ? " (colour = the frame's fog colour)"
                : " (colour DIFFERS from the frame's fog colour)");
    }

    private void release() {
        closeQuietly(buffers);
        buffers = null;
        scene = null;
        closeQuietly(sectionBuffers);
        sectionBuffers = null;
        closeQuietly(uploads);
        uploads = null;
        closeQuietly(swapchain);
        closeQuietly(weather);
        closeQuietly(entities);
        closeQuietly(gizmos);
        gizmos = null;
        closeQuietly(lightmapLayer);
        closeQuietly(gui);
        closeQuietly(pipelines);
        closeQuietly(sky);
        closeQuietly(skyLayer);
        skyLayer = null;
        closeQuietly(vs);
        closeQuietly(fs);
        closeQuietly(fsCutout);
        closeQuietly(sampler);
        closeQuietly(atlasTexture);
        SdlInputBridge.uninstall();
        closeQuietly(input);
        input = null;
        closeQuietly(window);
        closeQuietly(compiler);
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
}
