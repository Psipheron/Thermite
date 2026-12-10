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
 * <p>Deliberately small. Only the entries needed to draw terrain are mapped; an
 * unmapped pipeline falls through to the vanilla artifact and keeps working.
 * That is what makes this safe to enable one program at a time — mapping a
 * program whose uniforms are not yet supplied would replace a working draw with a
 * broken one.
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
     * runs one program for both and distinguishes them with a define. Translucent
     * terrain stays unmapped for now because it belongs to {@code gbuffers_water},
     * whose uniform needs are larger.
     */
    private static final Map<String, String> BY_LOCATION = Map.of(
            "minecraft:pipeline/solid_terrain", "gbuffers_terrain",
            "minecraft:pipeline/cutout_terrain", "gbuffers_terrain");

    /**
     * Pack substitution is still experimental: the terrain shader does not yet
     * have the complete vertex-format and shadow-sampler inputs expected by packs.
     * Keep vanilla rendering as the safe default until that path is complete.
     * Set {@code -Dthermite.enableExperimentalPack=true} to opt in to testing the
     * current pack implementation; {@code -Dthermite.noPack=true} remains an
     * explicit force-vanilla override.
     */
    private static final boolean ENABLE_EXPERIMENTAL_PACK =
            Boolean.getBoolean("thermite.enableExperimentalPack");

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
     * True when pack artifacts are on the classpath and experimental substitution
     * has explicitly been enabled.
     *
     * <p>Probed once. A missing pack directory is the normal case — this is opt-in
     * — so it logs at debug, not warn. {@code prewarmPack} output has to be copied
     * into {@code /prewarm/pack/} for this to be true.
     */
    public static synchronized boolean isAvailable() {
        if (available != null) return available;
        // {@code -Dthermite.noPack=true} forces every pipeline back to vanilla.
        if (Boolean.getBoolean("thermite.noPack")) {
            LOG.info("thermite.noPack is set; ignoring pack artifacts and drawing every "
                    + "pipeline with vanilla shaders");
            available = false;
            return false;
        }
        // Avoid silently substituting an incomplete experimental terrain pipeline
        // merely because prewarm artifacts happen to be present in the build.
        if (!ENABLE_EXPERIMENTAL_PACK) {
            LOG.info("shader-pack substitution is experimental and disabled; set "
                    + "thermite.enableExperimentalPack=true to opt in, using vanilla shaders");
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
