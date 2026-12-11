package dev.thermite.client.bgfx.pack;

import dev.thermite.client.bgfx.BgfxContext;
import dev.thermite.client.bgfx.ffm.BgfxNative;
import dev.thermite.client.config.ThermiteConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-frame shadow state: the matrices, the view, and which draws cast.
 *
 * <h2>Why the view's id is what makes this work</h2>
 *
 * <p>bgfx executes views in ascending id order, and a draw is recorded into a view
 * at the moment it is <em>submitted</em>. That gives a way to draw geometry twice
 * per frame without recording anything: allocate the shadow view at the top of the
 * frame — before any world pass, so its id is lower than all of them — and submit
 * each shadow draw inline while the world pass that owns it is being recorded.
 * Both draws land in bgfx's command list immediately; at frame time the shadow
 * view runs first, filling the map, and the gbuffer passes follow, by which point
 * the map is complete.
 *
 * <p>Recording the world's draws and replaying them after the fact would be the
 * alternative, and it cannot be done honestly: vanilla recycles its vertex and
 * index buffer handles within a frame, so a replay would read whatever those
 * handles hold by then. Submitting inline is both cheaper and correct.
 *
 * <h2>What casts</h2>
 *
 * <p>Opaque geometry only, for now: terrain, entities, blocks, and the like.
 * Translucent geometry is deliberately excluded because it also has to be
 * <em>lit</em> through the shadow it casts, which needs the second map
 * ({@code shadowtex1} with translucent geometry in it) that
 * {@link PackShadowMap} describes. Casting from water into the only map would
 * make everything under an ocean black.
 *
 * <p>Determined from the pack entry name, which is the one thing every draw in a
 * substituted pass already carries. That is a narrower question than the pipeline
 * location because the pack's own naming already separates the cases —
 * {@code gbuffers_water} and {@code gbuffers_entities} are distinct entries, and
 * a substitution is chosen per entry.
 */
public final class PackShadow {

    private static final Logger LOG = LoggerFactory.getLogger("thermite/pack");

    private PackShadow() {}

    /**
     * Entries whose geometry casts a shadow.
     *
     * <p>Every pack entry this renderer substitutes that draws opaque world
     * geometry. Listed explicitly rather than derived from "not water", because
     * the failure modes are asymmetric: forgetting an entry loses its shadow, which
     * looks like a bug in the shadow map, whereas including a translucent entry
     * darkens whole regions.
     */
    private static final java.util.Set<String> CASTERS = java.util.Set.of(
            "gbuffers_terrain",
            "gbuffers_entities",
            "gbuffers_block",
            "gbuffers_hand",
            "gbuffers_textured");

    /** This frame's matrices, or null when the map could not be created. */
    private static PackShadowMatrices.Set matrices;

    /** The view shadow draws are submitted into; {@code -1} until allocated. */
    private static int view = -1;

    /** True once a shadow draw has been submitted this frame. */
    private static boolean anyDrawn;

    /**
     * How many draws were submitted into the map this frame.
     *
     * <p>{@link #anyDrawn} answers "did the map get written" but not "was it
     * written the way the lookups expect". A single digit here against a thousand
     * camera draws means the caster set is effectively empty — one pipeline is
     * casting, so the map holds one chunk's geometry and every other surface
     * compares against cleared 1.0. That reads as "sunlit except where that one
     * chunk's shadow falls", which is a rectangle shape, not uniform darkness.
     */
    private static int drawCount;

    /**
     * The shadow distance in blocks to use when no launch override was given.
     *
     * <p><b>Must equal the pack's own {@code shadowDistance}</b>
     * ({@code lib/common.glsl}, a user setting) — here 192.0, the pack's default.
     * It is not a free parameter on our side, and 128.0 was wrong.
     *
     * <p>Two places in the pack depend on it agreeing with the ortho box
     * {@link PackShadowMatrices#build} derives from this number, and both fail
     * visibly when it does not:
     *
     * <ul>
     *   <li>{@code GetShadowPos} compresses the lookup by
     *       {@code distortFactor = distb * shadowMapBias + (1 - shadowMapBias)}
     *       with {@code shadowMapBias = 1 - 25.6 / shadowDistance}. That factor is
     *       computed from the pack's 192, so it reaches 1 only at 192 blocks. Fed a
     *       map that is only 128 blocks wide, every fragment past 128 lands where
     *       the compression expects the map to still extend, i.e. its coordinate
     *       collapses toward the map's centre — so a whole ring of the scene samples
     *       one interior texel and reads as one large uniform shadowed region with a
     *       straightish boundary. That is the reported "big rectangle".</li>
     *   <li>{@code shadowLength = shadowDistance * 0.9167 - lViewPos} gates the
     *       lookup at {@code 0.9167 * 192 = 176} blocks, not 117.</li>
     * </ul>
     *
     * <p>Ideally this would be read out of the pack's {@code common.glsl} rather
     * than duplicated, but the value is a compile-time {@code const} that the pack
     * has already folded into every artifact, so there is nothing to query at
     * runtime. Duplicating the default is therefore the only option; if the pack's
     * default ever changes, this constant has to change with it.
     *
     * <p>Overridable with {@code -Dthermite.shadowDistance=N} precisely because the
     * pack ships this as a <em>user setting</em>: a player who changed it in the
     * pack's options needs the box to follow, and a mismatch is otherwise invisible
     * apart from the shadow being subtly wrong in range. The in-game slider writes
     * the same value; see {@link #shadowDistance()}.
     */
    private static final float DEFAULT_SHADOW_DISTANCE =
            Float.parseFloat(System.getProperty("thermite.shadowDistance", "192.0"));

    /**
     * The shadow distance to build this frame's box with.
     *
     * <p>The launch-flag value wins when it was given, because that is a deliberate
     * per-run override used for bisecting; otherwise the in-game setting is used,
     * falling back to the pack's default. Read every frame rather than cached so a
     * slider drag takes effect without a restart.
     */
    private static float shadowDistance() {
        String override = System.getProperty("thermite.shadowDistance");
        if (override != null) return DEFAULT_SHADOW_DISTANCE;
        return ThermiteConfig.shadowDistance();
    }

    /**
     * The depth texture the pack samples as {@code shadowtex0}/{@code shadowtex1},
     * or 0 when no map exists this frame.
     *
     * <p>The pass needs this to bind the map into its own programs, which is why it
     * is exposed rather than kept inside {@link PackShadowMap} — the target owns the
     * handle, but only the pass knows which sampler wants it.
     */
    public static int depthTexture() {
        return matrices == null ? 0 : PackShadowMap.depthTexture();
    }

    /**
     * The colour attachment the pack samples as {@code shadowcolor0} ({@code n == 0})
     * or {@code shadowcolor1} ({@code n == 1}), or 0 when unavailable.
     */
    public static int colourTexture(int n) {
        return matrices == null ? 0 : PackShadowMap.colourTexture(n);
    }

    /**
     * True when a draw of {@code entry} should also be submitted to the shadow map.
     *
     * @param entry the pack entry name, e.g. {@code "gbuffers_terrain"}
     */
    public static boolean casts(String entry) {
        return matrices != null && entry != null && CASTERS.contains(entry);
    }

    /** The view to submit shadow draws into, allocating it on first use this frame. */
    public static int view() {
        return view;
    }

    /** This frame's matrices, or null when shadows are off. */
    public static PackShadowMatrices.Set matrices() {
        return matrices;
    }

    /** True when the shadow map exists and a view has been allocated for it. */
    public static boolean active() {
        return matrices != null && view >= 0;
    }

    /** Records that at least one shadow draw was submitted; see {@link #drewAnything}. */
    public static void noteDraw() {
        anyDrawn = true;
        drawCount++;
    }

    /** True when this frame's map was actually written. */
    public static boolean drewAnything() {
        return anyDrawn;
    }

    /** Draws submitted into the map this frame; see {@link #drawCount}. */
    public static int drawCount() {
        return drawCount;
    }

    /**
     * Starts a frame: builds the matrices and allocates the shadow view.
     *
     * <p>Must be called <b>before</b> the first world pass of the frame, because
     * the view id has to sort below every draw that will be submitted into it.
     * Doing it after the first pass would still work for the draws that follow but
     * would silently drop the geometry drawn earlier, which is the kind of partial
     * shadow map that looks like a culling bug.
     *
     * @param sunAngle     day phase in {@code [0,1)}
     * @param cameraX      camera world position, for the grid snap
     * @param cameraY      ditto
     * @param cameraZ      ditto
     */
    public static void beginFrame(float sunAngle, float cameraX, float cameraY, float cameraZ) {
        matrices = null;
        view = -1;
        anyDrawn = false;
        drawCount = 0;

        if (Boolean.getBoolean("thermite.noShadows")) return;
        // The in-game setting, not only the launch flag: -Dthermite.noShadows is
        // kept as the override for a bisect run, but the menu is what a normal
        // player uses, and both must be able to disable the pass.
        if (!ThermiteConfig.shadows()) return;
        if (!PackShadowMap.ensure()) return;

        matrices = PackShadowMatrices.build(sunAngle, shadowDistance(),
                cameraX, cameraY, cameraZ, !BgfxNative.homogeneousDepth());

        view = BgfxContext.allocView();
        BgfxNative.setViewFrameBuffer(view, PackShadowMap.frameBuffer());
        BgfxNative.setViewRect(view, 0, 0, PackShadowMap.size(), PackShadowMap.size());
        // Sequential: the shadow pass is a plain depth fill with no ordering
        // requirement of its own, but keeping every pass sequential means the one
        // place that decides execution order stays "ascending view id".
        BgfxNative.setViewMode(view, BgfxNative.VIEW_MODE_SEQUENTIAL);
        // Depth to 1 (nothing occludes) and both colour targets to black.
        //
        // The colour clear is not cosmetic. Those two attachments are RGBA8, and an
        // unwritten texel holds whatever the previous frame left there. Where the
        // map has no occluder the depth comparison reports "lit", so
        // {@code SampleShadow} multiplies {@code shadowcolor0} by zero and the value
        // cannot contribute — but that reasoning only holds for the paths that use
        // it that way, and it is not worth depending on. A cleared target makes the
        // map's meaning unambiguous from the first frame.
        BgfxNative.setViewClear(view,
                BgfxNative.CLEAR_COLOR | BgfxNative.CLEAR_DEPTH, 0, 1.0f, 0);
        BgfxNative.touch(view);
    }

    /**
     * The grid-snapped sun direction, for a caller that wants to place geometry.
     *
     * <p>Not used by the renderer itself; exposed so a diagnostic can tell "the
     * matrices are wrong" from "the map is empty" without re-deriving the rotation.
     */
    static byte[] modelView() {
        return matrices == null ? null : matrices.modelView();
    }


    /** Releases the map on shutdown. */
    public static void destroy() {
        matrices = null;
        view = -1;
        PackShadowMap.destroy();
    }

    /** Diagnostics, for the startup and periodic logs. */
    public static String describe() {
        if (matrices == null) return "off";
        return PackShadowMap.describe() + " view=" + view
                + " drew=" + anyDrawn + " draws=" + drawCount
                + " dist=" + shadowDistance();
    }

    /**
     * Logs once when a shadow-capable entry is seen but the map is unavailable.
     *
     * <p>Separate from {@link #casts} so the message is emitted from the draw path
     * with the entry in hand, and only once — a per-draw warning would drown the
     * log at 686 draws a frame.
     */
    private static final java.util.concurrent.atomic.AtomicBoolean WARNED =
            new java.util.concurrent.atomic.AtomicBoolean();

    static void warnDisabledOnce() {
        if (!WARNED.compareAndSet(false, true)) return;
        LOG.warn("pack shadows are unavailable (map creation failed or "
                + "-Dthermite.noShadows); shadow lookups will read the 1x1 fallback "
                + "texture, which reports every fragment as fully lit");
    }
}
