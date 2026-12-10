package dev.thermite.client.bgfx.pack;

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
 * <p>Deliberately small. Only terrain is mapped; an unmapped pipeline falls
 * through to the vanilla artifact and keeps working. That is what makes this
 * safe to enable one program at a time — mapping a program whose uniforms are
 * not yet supplied would replace a working draw with a broken one.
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
    private static final Map<String, String> BY_LOCATION = Map.of(
            "minecraft:pipeline/solid_terrain", "gbuffers_terrain",
            "minecraft:pipeline/cutout_terrain", "gbuffers_terrain");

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
        // {@code -Dthermite.noPack=true} forces every pipeline back to vanilla.
        //
        // The two ways a pack frame can look wrong — its geometry lands in the
        // wrong place, or its shading is wrong — are indistinguishable from the
        // image alone, and from most logs too: both show the pack program bound
        // and every draw submitted. Flipping the substitution off draws the same
        // chunks with vanilla's terrain shader from the same vertex buffers, so
        // the difference between the two frames attributes the fault to the pack
        // or to the path underneath it. Cheaper and more decisive than reading
        // another thousand lines of the generated MSL.
        if (Boolean.getBoolean("thermite.noPack")) {
            LOG.info("thermite.noPack is set; ignoring pack artifacts and drawing every "
                    + "pipeline with vanilla shaders");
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
}
