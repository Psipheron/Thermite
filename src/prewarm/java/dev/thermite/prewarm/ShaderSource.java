package dev.thermite.prewarm;

import java.io.IOException;
import java.util.Map;

/**
 * Where shader sources come from.
 *
 * <p>Prewarm was previously hardwired to the vanilla client jar: {@code loadAsset}
 * opened a zip filesystem and {@code loadIncludes} listed
 * {@code assets/minecraft/shaders/include}. That coupling is the only thing that
 * stopped a shader pack from being compiled by the same machinery, so it is
 * behind an interface instead.
 *
 * <p>Two implementations, and they differ in more than plumbing:
 *
 * <ul>
 *   <li>{@link JarSource} — vanilla. Assets are addressed by shader id
 *       ({@code minecraft:core/terrain}) and the stage suffix is appended.
 *       Includes are the flat {@code include/} directory.</li>
 *   <li>{@link PackSource} — an OptiFine/Iris pack on disk. Assets are entry
 *       files under a dimension directory, includes are root-relative paths
 *       across the whole tree, and the same file may be reached by several
 *       routes.</li>
 * </ul>
 *
 * <p>An implementation must be safe to call from several threads: prewarm
 * compiles jobs on a pool. Both shipped implementations read immutable state
 * established at construction.
 */
public interface ShaderSource {

    /**
     * The source of one stage.
     *
     * @param asset the source-specific identifier. For a jar that is the shader
     *              id without a stage suffix ({@code minecraft:core/terrain});
     *              for a pack it is the path relative to the pack's
     *              {@code shaders/} directory without a suffix
     *              ({@code world0/gbuffers_terrain}).
     * @param vertex true for the vertex stage; the suffix is appended by the
     *               implementation, since a jar and a pack disagree on it
     *               ({@code .vsh} both, but the jar resolves it inside the zip)
     */
    String load(String asset, boolean vertex) throws IOException;

    /**
     * The include table, keyed the way that source's own {@code #include} /
     * {@code #moj_import} directives resolve.
     *
     * <p>Values are whole files, not parsed. {@link GlslPrep} performs the
     * recursive inlining and guards against cycles.
     */
    Map<String, String> includes() throws IOException;

    /** Stable, human-readable form for log lines. */
    String describe();
}
