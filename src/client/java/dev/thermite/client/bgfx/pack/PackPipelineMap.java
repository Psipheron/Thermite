package dev.thermite.client.bgfx.pack;

import dev.thermite.client.bgfx.BgfxPipelineResolver;
import dev.thermite.client.config.ThermiteConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Which vanilla pipeline a shader pack program replaces.
 *
 * <h2>Why this is a table and not a rewrite</h2>
 *
 * <p>Iris does not add shaders, it <em>substitutes</em> them: {@code gbuffers_terrain}
 * takes over the draw calls that would have used {@code minecraft:pipeline/solid_terrain}
 * and {@code .../cutout_terrain}. The pack's naming is its own (one entry per
 * concept) and vanilla's is per-render-type (solid/cutout/translucent variants),
 * so the mapping is many-to-one and has to be stated explicitly somewhere.
 *
 * <p>Deliberately small. Terrain, the sky dome and the sun/moon quads are mapped;
 * an unmapped pipeline falls through to the vanilla artifact and keeps working.
 * That is what makes this safe to enable one program at a time — mapping a
 * program whose uniforms are not yet supplied would replace a working draw with
 * a broken one.
 */
public final class PackPipelineMap {

    private static final Logger LOG = LoggerFactory.getLogger("thermite/pack");

    /**
     * Where pack artifacts live inside the jar.
     *
     * <p>A second root beside {@code /prewarm/msl/}, which holds the vanilla
     * corpus. Separate because they are built by different Gradle tasks, keyed
     * differently (pack artifacts by entry name, vanilla by pipeline location),
     * and a pack is absent most of the time — {@code prewarmPack} output is not
     * shipped by default.
     */
    public static final String RESOURCE_ROOT = "/prewarm/pack/";

    private PackPipelineMap() {}

    /**
     * Vanilla pipeline location to pack entry name.
     *
     * <p>Keyed on {@code RenderPipeline.getLocation()}, which is the same string
     * the vanilla artifact cache is keyed on, so both lookups agree on identity.
     *
     * <p>Terrain maps to {@code gbuffers_terrain} for both solid and cutout: Iris
     * runs one program for both and distinguishes them with a define.
     *
     * <h2>Why the sky dome and the sun/moon quads are safe to map</h2>
     *
     * <p>Two conditions have to hold, and for these two pipelines both do.
     *
     * <p><b>The program's output buffers must be a prefix of the attachment set
     * {@link PackGbuffer} builds</b> ({@code {0,6,4,3,8}}). Both entries declare
     * {@code DRAWBUFFERS:0}, i.e. one output, which is slot 0 = {@code colortex0}
     * under any reading of the list. A program whose list is not a prefix — water's
     * {@code 03} wants {@code colortex3} in slot 1 where the union puts
     * {@code colortex6} — writes its outputs into the wrong textures, and that is a
     * separate piece of work.
     *
     * <p><b>The vertex attributes the program declares must be ones vanilla's
     * pipeline for that draw actually supplies.</b> This is the condition that
     * eliminates most of the candidates, and it is not obvious from the pack source
     * because the pack reads compatibility-profile builtins whose presence depends
     * on the format. Checked against the compiled artifacts rather than the GLSL:
     *
     * <ul>
     *   <li>{@code gbuffers_skybasic} declares {@code a_position} and
     *       {@code a_color0}. {@code pipeline/sky} is
     *       {@code DefaultVertexFormat.POSITION} / {@code TRIANGLE_FAN}, so
     *       {@code a_color0} reads zero — and that is harmless because the shader
     *       overwrites the colour with {@code GetSky(...)} without reading
     *       {@code glColor} first. Its only sampler is {@code noisetex}, which it
     *       uses for dither and which falls through to the placeholder.</li>
     *   <li>{@code gbuffers_skytextured} declares {@code a_position},
     *       {@code a_texcoord0} and {@code a_color0}. {@code pipeline/celestial} is
     *       {@code POSITION_TEX} / {@code QUADS} and binds {@code Sampler0}, which
     *       {@link #SAMPLER_ALIAS} maps to {@code tex}. The missing colour is again
     *       harmless — the shader multiplies the sampled texel by
     *       {@code glColor.rgb}, and vanilla's celestial pass carries its tint in
     *       {@code ColorModulator}, so the sun/moon keeps its texel colour and
     *       loses only a constant tint. That is a shading difference, not a
     *       misplaced draw.</li>
     * </ul>
     *
     * <h2>Why the other sky-adjacent pipelines are NOT mapped</h2>
     *
     * <p>Each was checked and each fails one of the two conditions above, or
     * produces a visibly wrong frame rather than a slightly off one:
     *
     * <ul>
     *   <li><b>{@code pipeline/sunrise_sunset}</b> (→ {@code gbuffers_skybasic}).
     *       {@code POSITION_COLOR} / {@code TRIANGLE_FAN}, so the attributes would
     *       be fine — but that pipeline draws the horizon <em>glow quad</em>, not
     *       the dome, and {@code gbuffers_skybasic} replaces the fragment colour
     *       with a full-sky gradient computed from the view direction. The glow
     *       would come out as a second, wrongly-shaped sky over the first.</li>
     *   <li><b>{@code pipeline/clouds} and {@code .../flat_clouds}</b>
     *       (→ {@code gbuffers_clouds}). Two independent blockers. The program body
     *       is {@code #if CLOUD_STYLE_DEFINE != 50 discard; #else ...}, and the
     *       shipped default is {@code CLOUD_STYLE_DEFINE -1} resolving to
     *       {@code CLOUD_STYLE_DEFAULT 3}, so <b>every fragment discards</b>:
     *       mapping it deletes the clouds. Style 50 in turn wants vanilla's own
     *       cloud geometry to be <em>replaced</em> by quads generated in the vertex
     *       stage from {@code gl_VertexID} and an {@code isamplerBuffer} of face
     *       data, which the {@code CLOUDS_SNIPPET} pipeline
     *       ({@code DefaultVertexFormat.EMPTY}) does not provide and this renderer
     *       has no path to supply.</li>
     *   <li><b>{@code pipeline/stars}</b> (→ {@code gbuffers_skybasic}).
     *       {@code POSITION} / {@code QUADS}, so the star pass supplies no colour
     *       at all. The program detects the star pass with either
     *       {@code renderStage == MC_RENDER_STAGE_STARS} (gated on
     *       {@code IS_IRIS}/{@code IS_ANGELICA}, neither of which this renderer
     *       defines) or, failing that, {@code glColor.r > 0.0 && < 0.51} — which on
     *       a missing colour attribute reads zero and is false. Either way vanilla's
     *       stars are never discarded, so the pack's own star field would draw
     *       <em>on top of</em> vanilla's.</li>
     * </ul>
     *
     * <h2>Why water is NOT mapped, though it looks like it should be</h2>
     *
     * <p>Vanilla draws water with {@code minecraft:pipeline/translucent_terrain}, so
     * leaving it unmapped means water uses vanilla shading while every surrounding
     * surface is pack-rendered. Mapping it to {@code gbuffers_water} was tried and
     * reverted: the pack's water surface samples buffers this renderer cannot
     * provide, and the result is a per-pixel noise pattern (measured: a "QR code"
     * checker over the water area) rather than a plausible water surface.
     *
     * <p>The reason it does not degrade gently is specific and worth recording.
     * {@code gbuffers_water}'s reflection path is <b>unconditional</b>:
     *
     * <pre>
     *   #if WATER_REFLECT_QUALITY &gt;= 0
     *       vec4 reflection = GetReflection(..., depthtex1, ...);
     *       color.rgb = mix(color.rgb, reflection.rgb, fresnelM);
     *   #endif
     * </pre>
     *
     * <p>Every shipped profile sets {@code WATER_REFLECT_QUALITY} to at least 1
     * ({@code shaders.properties}, POTATO included), so there is no configuration in
     * which that branch is skipped. {@code depthtex1} and the reflection target are
     * produced by gbuffer passes this renderer does not run, so they read as
     * uninitialised and the mix injects that garbage at full strength.
     *
     * <p>Contrast terrain: {@code gbuffers_terrain} declares {@code noisetex} too,
     * but only reads it inside paths gated on features that are off by default, so
     * an unbound sampler there costs nothing. The difference is not "how many
     * samplers" — it is whether an unbound sampler is reachable from the default
     * configuration.
     *
     * <p>So water needs the same substrate god rays do: a readable depth texture and
     * a reflection render target, i.e. the gbuffer/composite chain. Until that
     * exists, vanilla water is the better picture.
     */
    private static final Map<String, String> BY_LOCATION = Map.ofEntries(
            Map.entry("minecraft:pipeline/solid_terrain", "gbuffers_terrain"),
            Map.entry("minecraft:pipeline/cutout_terrain", "gbuffers_terrain"),
            // The sky dome. DRAWBUFFERS:0, and the only thing it samples is
            // `noisetex` for dithering, which has no honest source and resolves to
            // the cleared placeholder. See the class note above for why the
            // missing colour attribute is harmless here.
            Map.entry("minecraft:pipeline/sky", "gbuffers_skybasic"),
            // The sun and moon quads. DRAWBUFFERS:0, and Sampler0 is the celestial
            // texture — aliased to `tex`, which is the one sampler this program
            // declares. It classifies sun vs moon by texture height in the
            // non-Iris branch, so the bind has to be the real texture; see
            // BgfxRenderPass#warnCelestialWithoutTex.
            Map.entry("minecraft:pipeline/celestial", "gbuffers_skytextured"));

    /**
     * Vanilla sampler name to the pack's name for the same texture.
     *
     * <p>Needed because the render pass binds textures by <em>vanilla's</em> names
     * ({@code bindTexture("Sampler0", ...)}), and the pack declares its own
     * ({@code uniform sampler2D tex}). Without this the lookup finds no stage and
     * the sampler is dropped, so every pack texture read returns the stage's default
     * and terrain samples an empty atlas.
     *
     * <p>{@code Sampler0} is the block/sprite atlas in every vanilla terrain
     * pipeline, and {@code tex} is the pack's name for it
     * ({@code shaders/lib/uniforms.glsl}: {@code uniform sampler2D tex}). That
     * correspondence is exact.
     *
     * <p>{@code Sampler2} is deliberately <b>not</b> mapped. It is vanilla's
     * lightmap, and a pack does not read a lightmap texture: it computes lighting
     * itself from the lightmap <em>coordinate</em> attribute. Binding it to any pack
     * sampler ({@code noisetex} is the tempting wrong answer, since both are
     * auxiliary textures) would feed lightmap texels into unrelated shader maths.
     */
    private static final Map<String, String> SAMPLER_ALIAS = Map.of(
            "Sampler0", "tex");

    /**
     * The pack's sampler name for a vanilla one, or the input unchanged.
     *
     * <p>Returns the input when there is no alias, so an unmapped name behaves
     * exactly as before. It then simply will not be found in the pack's sampler
     * table and is skipped, which is the safe direction.
     */
    public static String packSamplerName(String vanillaName) {
        return SAMPLER_ALIAS.getOrDefault(vanillaName, vanillaName);
    }

    /**
     * Vanilla's name for a pack sampler, or the input unchanged.
     *
     * <p>The inverse of {@link #packSamplerName}, needed to answer "did the pass
     * already bind this pack sampler under its vanilla name?". Without it a
     * fallback would overwrite a real binding: the pass binds {@code Sampler0},
     * which maps to {@code tex}, and a check against the pack's name alone would
     * not see it.
     */
    public static String vanillaSamplerName(String packName) {
        for (var e : SAMPLER_ALIAS.entrySet()) {
            if (e.getValue().equals(packName)) return e.getKey();
        }
        return packName;
    }

    /** Pack entries actually loaded, for the startup log. */
    private static final Map<String, String> ACTIVE = new LinkedHashMap<>();

    private static Boolean available;

    /**
     * The value {@link ThermiteConfig#shaders()} returned when {@link #isAvailable()}
     * first ran, or null before it has.
     *
     * <p>Separate from {@link #available} on purpose. {@code available} answers "are
     * pack pipelines actually in use", which is false both when the setting is off
     * <em>and</em> when it is on but no artifacts were found. The settings screen
     * needs the narrower question — "what did the setting say at startup" — to tell
     * a pending change ("restart to apply") from a change that took effect.
     */
    private static Boolean enabledAtStartup;

    /** What the shaders setting said when the pack decision was made; see above. */
    public static Boolean packEnabledAtStartup() {
        return enabledAtStartup;
    }

    /**
     * The pack entry that replaces {@code location}, or null to keep vanilla.
     *
     * @param location {@code RenderPipeline.getLocation()}
     */
    public static String entryFor(String location) {
        if (!isAvailable()) return null;
        return BY_LOCATION.get(location);
    }

    /**
     * True when pack artifacts are on the classpath.
     *
     * <p>Probed once. A missing pack directory is the normal case — this is opt-in
     * — so it logs at debug, not warn. {@code prewarmPack} output has to be copied
     * into {@code /prewarm/pack/} for this to be true.
     *
     * <p>Probes for an actual artifact rather than for the directory entry.
     * {@code ClassLoader.getResourceAsStream("dir/")} happens to return non-null
     * for both a directory classpath and this build's jar, because Gradle writes
     * directory entries — but that is a side effect of how the jar was packaged,
     * not a guaranteed property of the format. A jar repacked without directory
     * entries (several shading and fat-jar tools drop them) would make this probe
     * return false and silently disable every pack program, while the artifacts
     * sat right there next to it. Asking for a file that must exist cannot fail
     * that way.
     */
    public static synchronized boolean isAvailable() {
        if (available != null) return available;
        // What the setting said at startup, recorded before the artifact probe so
        // the settings screen can distinguish "off" from "on but no pack present".
        // Deliberately the *effective* value, launch flags included: if -PnoPack is
        // active, that is what the frame is doing and what the menu should report.
        boolean enabled = ThermiteConfig.shaders();
        enabledAtStartup = enabled;
        // One gate, not three. ThermiteConfig.shaders() owns the precedence between
        // the stored setting and the launch flags (-PnoPack / -PwithPack), because
        // spreading that decision across two files is how a flag ends up half
        // honoured: it would log "disabled by flag" here while the menu still
        // reported on, or vice versa.
        //
        // The flag that disables substitution (noPack) exists because the two ways
        // a pack frame can look wrong — its geometry lands in the wrong place, or
        // its shading is wrong — are indistinguishable from the image alone, and
        // from most logs too: both show the pack program bound and every draw
        // submitted. Flipping the substitution off draws the same chunks with
        // vanilla's terrain shader from the same vertex buffers, so the difference
        // between the two frames attributes the fault to the pack or to the path
        // underneath it.
        if (!enabled) {
            LOG.info("shaders are disabled ({}); drawing every pipeline with vanilla shaders",
                    Boolean.getBoolean("thermite.noPack")
                            ? "-PnoPack"
                            : Boolean.getBoolean("thermite.noShaders")
                            ? "-Dthermite.noShaders"
                            : "off in the video settings");
            available = false;
            return false;
        }
        boolean ok = false;
        for (String entry : new java.util.LinkedHashSet<>(BY_LOCATION.values())) {
            if (PackProgramLoader.exists(entry)) {
                ok = true;
                break;
            }
        }
        if (ok) {
            LOG.info("pack artifacts found at {}; substituting {} pipeline(s): {}",
                    RESOURCE_ROOT, BY_LOCATION.size(), BY_LOCATION);
        } else {
            LOG.debug("no pack artifacts at {}; using vanilla shaders only", RESOURCE_ROOT);
        }
        available = ok;
        return ok;
    }

    static void noteActive(String entry, String artifact) {
        ACTIVE.putIfAbsent(entry, artifact);
    }

    /** Entry name to artifact stem, in first-loaded order. */
    public static Map<String, String> active() {
        return Map.copyOf(ACTIVE);
    }

    /** Built post-process programs, keyed by entry name. */
    private static final Map<String, BgfxPipelineResolver.Program> POST_PROGRAMS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The program for a composite/post entry, or null.
     *
     * <p>Separate from the {@code BY_LOCATION} path because these entries have no
     * vanilla pipeline behind them: nothing in vanilla's frame draws a fullscreen
     * triangle into an offscreen target, so there is no pipeline to substitute into
     * and no vertex format to inherit. {@link PackProgramLoader#buildFullscreen}
     * supplies the layout instead.
     *
     * <p>Cached, like the substituted programs, because a pack program is a device
     * object rather than a per-frame one and a composite chain asks for the same
     * three or four entries every frame.
     *
     * @return a built program, or null when the entry's artifacts are absent or
     *         failed to load — the caller then skips the stage, which leaves that
     *         colortex holding whatever it held
     */
    public static BgfxPipelineResolver.Program programFor(String entry) {
        if (!isAvailable()) return null;
        BgfxPipelineResolver.Program cached = POST_PROGRAMS.get(entry);
        if (cached != null) return cached.handle() == 0 ? null : cached;

        int handle = PackProgramLoader.create(entry, false);
        if (handle == 0) {
            POST_PROGRAMS.put(entry, BgfxPipelineResolver.emptyProgram());
            return null;
        }
        BgfxPipelineResolver.Program built = PackProgramLoader.buildFullscreen(handle, entry);
        if (built.handle() == 0) {
            POST_PROGRAMS.put(entry, BgfxPipelineResolver.emptyProgram());
            return null;
        }
        POST_PROGRAMS.put(entry, built);
        LOG.info("pack post-process program ready for '{}'", entry);
        return built;
    }
}
