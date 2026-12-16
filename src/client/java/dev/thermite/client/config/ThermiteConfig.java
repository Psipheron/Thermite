package dev.thermite.client.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Thermite's own video settings, persisted as JSON.
 *
 * <h2>Why this does not live in {@code options.txt}</h2>
 *
 * <p>Vanilla's {@code Options} serialises a fixed set of fields through its own
 * codec, and none of the settings stored here has a vanilla home. Storing them next
 * to vanilla's would mean either patching vanilla's serialiser or writing a second
 * file anyway, and a second file with an explicit schema can be validated and reset
 * independently.
 *
 * <p>Vanilla's own frame-rate limit is deliberately <em>not</em> duplicated here.
 * It is a real control on this backend ({@code RenderSystem.limitDisplayFPS} sleeps
 * between frames), so it stays in {@code options.txt} under vanilla's codec and is
 * surfaced unmodified on the General tab.
 *
 * <h2>Why every read is defensive</h2>
 *
 * <p>A corrupt or hand-edited file must not stop the client from starting. Every
 * failure path here falls back to a default and logs; none throws. The one place
 * that is deliberately clamped is frame latency, because a value outside bgfx's
 * supported range is silently clamped by the backend and a clamp is
 * indistinguishable from "the setting did nothing".
 */
public final class ThermiteConfig {

    private static final Logger LOG = LoggerFactory.getLogger("thermite/config");

    /**
     * The file, resolved at call time rather than class-init time.
     *
     * <p>{@code user.dir} is the run directory under Loom and the game directory in
     * a real install, which is where vanilla keeps {@code options.txt}. Reading it
     * lazily keeps this class loadable before the game directory exists, which
     * matters because the client entrypoint runs before resource loading.
     */
    private static Path file() {
        String dir = System.getProperty("user.dir", ".");
        return Path.of(dir, "config", "thermite-video.json");
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /** Set once the file has been read (or found absent); see {@link #load()}. */
    private static boolean loaded;

    // ---------------------------------------------------------------- values

    /**
     * Whether bgfx presents with vsync, i.e. whether it passes
     * {@code BGFX_RESET_VSYNC}.
     *
     * <p>On Metal this becomes {@code CAMetalLayer.displaySyncEnabled}, which is
     * the <em>only</em> thing that caps the frame rate to the display; everything
     * else in the frame path is uncapped. A change therefore requires a
     * {@code bgfx::reset}, because the layer flag is read from the resolution
     * struct when the swapchain is (re)created — there is no separate setter in
     * the public API.
     */
    private static boolean vsync = true;

    /**
     * bgfx's {@code Resolution::maxFrameLatency}: how many frames may be in flight
     * before {@code bgfx_frame} blocks.
     *
     * <p>Distinct from vsync, and the one that matters when vsync is <em>off</em>:
     * the drawable count bounds how far the CPU may run ahead of the GPU.
     *
     * <p><b>Applied only at startup.</b> Unlike vsync, this cannot be changed on a
     * live context: {@code bgfx_reset}'s fourth argument is a <em>texture format</em>,
     * not a latency, and {@code Context::reset} never writes
     * {@code m_init.resolution.maxFrameLatency} — only {@code bgfx_init} does. The
     * settings screen therefore labels this control "restart to apply" rather than
     * pretending it takes effect immediately.
     */
    private static int maxFrameLatency = 2;

    /**
     * Whether the shader pack's pipelines are substituted at all.
     *
     * <p><b>Experimental and extremely buggy.</b> Default off, and off is the
     * honest default: with it on, the pack's own GLSL is translated to MSL and
     * bound against vanilla's vertex buffers and render targets, and the parts of
     * that translation that are still wrong produce visible artefacts — geometry
     * in the wrong place, wrong shading, or both. This is the same path the
     * {@code -PwithPack} developer flag exercises; exposing it as a switch makes
     * it reachable without a rebuild, not stable.
     *
     * <p><b>Read once, at startup.</b> {@code PackPipelineMap.isAvailable()} caches
     * its answer on first use, and by then the world has already been routed to
     * either the gbuffer or the backbuffer — a mid-frame flip would leave one
     * target holding half a world. So the menu writes a value that takes effect at
     * the next start, and the label says so rather than appearing to do nothing.
     *
     * <p>Deliberately independent of {@link #shadows}: turning the pack off should
     * not silently take the shadow-map switch with it, and the two are exercised
     * separately when bisecting.
     */
    private static boolean shaders = false;

    /** Whether the pack's shadow map is written at all. */
    private static boolean shadows = true;

    /** Pack shadow ortho box size in blocks; see {@code PackShadow}. */
    private static float shadowDistance = 192.0f;

    /** Draw an FPS counter over the finished frame. */
    private static boolean showFps = true;

    /**
     * Fraction of the window's native resolution the GPU actually rasterises,
     * as a percentage.
     *
     * <p>This is a <b>render</b> scale, not a window size. The Metal drawable is
     * created smaller than the layer it is presented through, and the compositor
     * stretches it back to the window's true size on the way to the display. The
     * display therefore receives a full-resolution image at all times; what changes
     * is how many pixels the GPU shaded to produce it. At 4K with this at 50 the GPU
     * rasterises 1920x1080 and the screen still shows 3840x2160, each internal pixel
     * covering a 2x2 block of monitor pixels.
     *
     * <p>Cheaper than it looks, because the term it attacks is the one that is
     * actually dominant: measured at 4K, {@code gpuFrame} is 3.5-6.0 ms and almost
     * all of it is fill. A quarter of the pixels is roughly a quarter of that time.
     *
     * <p>Everything is scaled, GUI included, since the whole drawable shrinks. Text
     * at 100 is pixel-exact; below that it is upscaled like everything else. The
     * upscale is not smooth: the pinned bgfx sets
     * {@code CAMetalLayer.magnificationFilter} to {@code nearest} when it creates the
     * layer, so each internal pixel becomes a visible square block rather than a
     * blurred one. That is a harder-looking image than a bilinear stretch would give,
     * and it is not a choice this setting can make — the filter is set once on the
     * layer and bgfx exposes no way to change it.
     *
     * <p>Read at startup and on every reset, so a change from the settings screen takes
     * effect immediately.
     */
    private static int renderScale = 100;

    // ---------------------------------------------------------------- bounds

    /**
     * Lowest usable frame latency: <b>2</b>, not 1.
     *
     * <p>{@code SwapChainMtl::resize} clamps the drawable count to
     * {@code bx::clamp(..., 2, 3)}, so a configured 1 is silently a 2. Offering 1
     * would be a third of the slider's range doing nothing, and the symptom — "the
     * latency setting has no effect" — is indistinguishable from a broken control.
     */
    public static final int MIN_FRAME_LATENCY = 2;
    public static final int MAX_FRAME_LATENCY = 3;

    public static final float MIN_SHADOW_DISTANCE = 32.0f;
    public static final float MAX_SHADOW_DISTANCE = 512.0f;

    /**
     * Render-scale stops, as percentages.
     *
     * <p>A fixed list rather than a continuous range: a slider that can land on any
     * integer produces sizes nobody asked for, and a value the label rounds for
     * display is a value the drawable does not actually have. 50 and 75 are exact
     * halves and quarters; 67 and 83 are the two-thirds and five-sixths stops, which
     * are worth having on a 4K panel between 50 and 100 but do round to the nearest
     * pixel. {@link BgfxContext#drawableSize} rounds up, so the drawable is never
     * smaller than the ratio asked for and cannot be zero.
     *
     * <p>100 is first-class and must stay behaviourally identical to the unscaled
     * path, so the setting is safe to leave at its default.
     */
    public static final int[] RENDER_SCALE_STOPS = {50, 67, 75, 83, 100};

    public static final int MIN_RENDER_SCALE = RENDER_SCALE_STOPS[0];
    public static final int MAX_RENDER_SCALE = RENDER_SCALE_STOPS[RENDER_SCALE_STOPS.length - 1];

    // ---------------------------------------------------------------- accessors

    public static boolean vsync() { load(); return vsync; }

    public static int maxFrameLatency() {
        load();
        return Math.max(MIN_FRAME_LATENCY, Math.min(MAX_FRAME_LATENCY, maxFrameLatency));
    }

    public static boolean shadows() { load(); return shadows; }

    /**
     * Whether the shader pack's pipelines are substituted.
     *
     * <p><b>Experimental and extremely buggy</b>; see the field note. Read at
     * startup by {@code PackPipelineMap.isAvailable()}, which caches the answer.
     *
     * <h2>Precedence: launch flags override the stored setting</h2>
     *
     * <p>The stored value is the user's persistent preference; the launch flags are
     * a statement about <em>this run</em> and win over it in both directions, so a
     * developer can flip the pack on or off without editing the config file — or
     * having a stale one silently contradict the command they just typed.
     *
     * <ol>
     *   <li><b>Off flags beat everything.</b> {@code -Dthermite.noPack} (set by
     *       {@code -PnoPack}) and {@code -Dthermite.noShaders} force vanilla
     *       shading even when the config says on. Off wins over on when both flags
     *       are present: a run that asked to disable the experimental path must not
     *       enable it because another flag also appeared.</li>
     *   <li><b>On flag next.</b> {@code -Dthermite.shaders=true} (set by
     *       {@code -PwithPack}) forces substitution on even when the config says
     *       off, which is what makes a pack build work on a machine whose config
     *       has the experimental switch disabled.</li>
     *   <li><b>Stored setting last.</b> No flag present means the menu decides.</li>
     * </ol>
     *
     * <p>Only the literal string {@code "true"} is honoured for the on flag: a
     * property that exists but is empty or {@code "false"} is not an opt-in.
     */
    public static boolean shaders() {
        if (Boolean.getBoolean("thermite.noPack")
                || Boolean.getBoolean("thermite.noShaders")) {
            return false;
        }
        if ("true".equalsIgnoreCase(System.getProperty("thermite.shaders"))) return true;
        load();
        return shaders;
    }

    public static float shadowDistance() { load(); return shadowDistance; }

    public static boolean showFps() { load(); return showFps; }

    /**
     * The render scale in force, snapped to the nearest supported stop.
     *
     * <p>Snapped on read as well as on write so a hand-edited {@code 50.5} or a
     * file written by an older build cannot produce a drawable size the label does
     * not describe.
     */
    public static int renderScale() {
        load();
        return snapRenderScale(renderScale);
    }

    /** Nearest entry in {@link #RENDER_SCALE_STOPS} to {@code value}. */
    private static int snapRenderScale(int value) {
        int best = RENDER_SCALE_STOPS[0];
        int bestDelta = Math.abs(value - best);
        for (int stop : RENDER_SCALE_STOPS) {
            int delta = Math.abs(value - stop);
            if (delta < bestDelta) {
                best = stop;
                bestDelta = delta;
            }
        }
        return best;
    }

    /** True once the file has been consulted, whether or not it existed. */
    public static boolean isLoaded() { return loaded; }

    // ---------------------------------------------------------------- mutators

    /**
     * Sets vsync and persists.
     *
     * <p>The caller is responsible for re-applying it to bgfx; persisting alone
     * changes nothing until the next {@code bgfx::reset}, which is why the screen
     * calls {@code BgfxContext.applyVideoSettings()} straight after.
     */
    public static void setVsync(boolean value) {
        load();
        if (vsync == value) return;
        vsync = value;
        save();
    }

    public static void setMaxFrameLatency(int value) {
        load();
        int clamped = Math.max(MIN_FRAME_LATENCY, Math.min(MAX_FRAME_LATENCY, value));
        if (maxFrameLatency == clamped) return;
        maxFrameLatency = clamped;
        save();
    }

    public static void setShadows(boolean value) {
        load();
        if (shadows == value) return;
        shadows = value;
        save();
    }

    /**
     * Stores the pack-substitution preference.
     *
     * <p>Persists only. Nothing consumes this until the next start — see the
     * {@code shaders} field note — so the caller must not pretend otherwise.
     */
    public static void setShaders(boolean value) {
        load();
        if (shaders == value) return;
        shaders = value;
        save();
    }

    public static void setShadowDistance(float value) {
        load();
        float clamped = Math.max(MIN_SHADOW_DISTANCE, Math.min(MAX_SHADOW_DISTANCE, value));
        if (shadowDistance == clamped) return;
        shadowDistance = clamped;
        save();
    }

    public static void setShowFps(boolean value) {
        load();
        if (showFps == value) return;
        showFps = value;
        save();
    }

    /**
     * Stores the render scale.
     *
     * <p>Snaps to the nearest supported stop before storing, so the value in the
     * file is always one the slider can display. The caller is responsible for
     * re-applying it, exactly as for {@link #setVsync}: nothing changes on screen
     * until the swapchain is recreated at the new drawable size.
     */
    public static void setRenderScale(int value) {
        load();
        int snapped = snapRenderScale(value);
        if (renderScale == snapped) return;
        renderScale = snapped;
        save();
    }

    // ---------------------------------------------------------------- persistence

    /** Reads the file once. Absent, empty or malformed all fall back to defaults. */
    public static synchronized void load() {
        if (loaded) return;
        loaded = true;

        Path p = file();
        if (!Files.isRegularFile(p)) {
            LOG.info("no video config at {}; using defaults", p);
            return;
        }
        try {
            String text = Files.readString(p, StandardCharsets.UTF_8);
            JsonObject o = GSON.fromJson(text, JsonObject.class);
            if (o == null) {
                LOG.warn("video config {} is empty; using defaults", p);
                return;
            }
            // Each member is read independently so one bad field cannot discard
            // the rest of the file.
            if (o.has("vsync")) vsync = o.get("vsync").getAsBoolean();
            if (o.has("maxFrameLatency")) {
                maxFrameLatency = Math.max(MIN_FRAME_LATENCY,
                        Math.min(MAX_FRAME_LATENCY, o.get("maxFrameLatency").getAsInt()));
            }
            if (o.has("shaders")) shaders = o.get("shaders").getAsBoolean();
            if (o.has("shadows")) shadows = o.get("shadows").getAsBoolean();
            if (o.has("shadowDistance")) {
                shadowDistance = Math.max(MIN_SHADOW_DISTANCE,
                        Math.min(MAX_SHADOW_DISTANCE, o.get("shadowDistance").getAsFloat()));
            }
            if (o.has("showFps")) showFps = o.get("showFps").getAsBoolean();
            if (o.has("renderScale")) renderScale = snapRenderScale(o.get("renderScale").getAsInt());
            LOG.info("video config: vsync={} maxFrameLatency={} shaders={} shadows={} "
                            + "distance={} fps={} renderScale={}",
                    vsync, maxFrameLatency, shaders, shadows, shadowDistance, showFps,
                    renderScale);
        } catch (JsonParseException e) {
            LOG.warn("video config {} is malformed ({}); using defaults", p, e.getMessage());
        } catch (IOException e) {
            LOG.warn("could not read video config {}: {}", p, e.toString());
        } catch (RuntimeException e) {
            // A member of the wrong JSON type throws from getAsBoolean/getAsInt.
            LOG.warn("video config {} has an unexpected shape ({}); using defaults",
                    p, e.toString());
        }
    }

    /** Writes the whole file. Failures are logged, never thrown. */
    public static synchronized void save() {
        Path p = file();
        JsonObject o = new JsonObject();
        o.addProperty("vsync", vsync);
        o.addProperty("maxFrameLatency", maxFrameLatency);
        o.addProperty("shaders", shaders);
        o.addProperty("shadows", shadows);
        o.addProperty("shadowDistance", shadowDistance);
        o.addProperty("showFps", showFps);
        o.addProperty("renderScale", renderScale);

        try {
            Path parent = p.getParent();
            if (parent != null) Files.createDirectories(parent);
            Files.writeString(p, GSON.toJson(o) + System.lineSeparator(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOG.warn("could not write video config {}: {}", p, e.toString());
        }
    }
}
