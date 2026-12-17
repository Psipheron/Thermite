package dev.thermite.prewarm;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * An OptiFine/Iris shader pack on disk.
 *
 * <p>Different in three ways that matter, all of which are why this is not a
 * path-swap of {@link JarSource}:
 *
 * <ol>
 *   <li><b>Includes are resolved here, not by {@link GlslPrep}.</b> A pack uses
 *       OptiFine's {@code #include "/lib/x.glsl"}, root-relative to the
 *       {@code shaders/} directory; {@code GlslPrep} only knows
 *       {@code #moj_import <ns:path>}. Rather than teach it a second syntax,
 *       {@link #load} returns a fully flattened source and {@link #includes}
 *       returns an empty map. {@code GlslPrep} then does the jobs it is actually
 *       for: drop the version line, merge uniform blocks, assign varying
 *       locations.</li>
 *   <li><b>Entry points live under a dimension directory.</b> A pack has
 *       {@code world0/}, {@code world-1/}, {@code world1/}, each with its own
 *       {@code gbuffers_terrain.vsh} and so on. {@code world0} is the overworld;
 *       the others are the Nether and the End. For prewarm purposes they are
 *       three more entry points, not a dimension system.</li>
 *   <li><b>Includes are shared across the whole tree.</b> {@code gbuffers_terrain}
 *       pulls 94 files; the same file is reached by several routes. The guard has
 *       to be per-file, not per-directive, or a diamond include duplicates a
 *       declaration.</li>
 * </ol>
 *
 * <h2>Why flattening is safe</h2>
 *
 * <p>The alternative — passing the include map to {@code GlslPrep} and letting it
 * recurse — cannot work here: its {@code IMPORT} pattern matches only
 * {@code #moj_import}, and adding {@code #include} to it would mean the include
 * keys had to be resolvable from a flat map even though a pack's paths are
 * relative to the including file, not to a single directory. Root-relative and
 * file-relative forms both appear in the same pack, so resolution needs to know
 * which file is asking — which only the recursion knows.
 */
final class PackSource implements ShaderSource {

    /** {@code #include "..."} — the only include form a pack uses. */
    private static final Pattern INCLUDE = Pattern.compile("^\\s*#include\\s+\"([^\"]+)\"");
    /** A version directive, which every include carries and only one may survive. */
    private static final Pattern VERSION = Pattern.compile("^\\s*#version\\b.*$");

    private final Path shadersDir;
    private final Path dimensionDir;

    /**
     * No mutable state.
     *
     * <p>The chain of enclosing {@code #if}/{@code #ifdef} conditions has to be
     * threaded through the recursion because a pack opens
     * {@code #ifdef FRAGMENT_SHADER} in the program file and closes it after the
     * includes inside it — but it must reach {@link #flatten} as a parameter, not
     * an instance field. Prewarm calls {@link #load} from a thread pool, so a
     * field here is shared mutable state: two stages flattening at once corrupt
     * each other's chain and the run dies with
     * {@code ConcurrentModificationException} (or, worse, silently mis-dedups an
     * include). It was a field, and that is exactly what happened.
     *
     * <p>The chain is the <em>whole</em> condition text, not just its depth:
     * {@code jitter.glsl} is included once under
     * {@code [#ifdef FRAGMENT_SHADER, #ifdef TAA]} and once under
     * {@code [#ifdef VERTEX_SHADER, #ifdef TAA]}. Both are depth 2, so a depth
     * counter keys them identically and the second is wrongly deduped away — which
     * is the bug that replaced the depth counter.
     */

    /**
     * @param shadersDir the pack's {@code shaders/} directory, which is the root
     *                   that {@code #include "/lib/..."} is relative to
     * @param dimensionDir the entry-point directory to compile, e.g.
     *                     {@code shaders/world0}
     */
    PackSource(Path shadersDir, Path dimensionDir) {
        this.shadersDir = shadersDir.toAbsolutePath().normalize();
        this.dimensionDir = dimensionDir.toAbsolutePath().normalize();
    }

    /** Opens {@code <packRoot>/shaders}, picking the overworld directory. */
    static PackSource of(Path packRoot) throws IOException {
        Path shaders = packRoot.resolve("shaders");
        if (!Files.isDirectory(shaders)) {
            // A pack root may already be the shaders dir; accept both, because a
            // user unzipping a pack will point at whichever level the archive
            // happened to produce.
            shaders = packRoot;
        }
        if (!Files.isDirectory(shaders)) {
            throw new IOException("no shaders directory under " + packRoot);
        }
        return new PackSource(shaders, pickDimension(shaders));
    }

    /**
     * The entry-point directory to use.
     *
     * <p>{@code world0} is the overworld and is what Complementary and every
     * other pack uses for the vast majority of its programs. Falling back to the
     * shaders directory itself covers packs that keep their entries at the top
     * level (the Iris example pack does exactly that).
     */
    private static Path pickDimension(Path shaders) throws IOException {
        Path overworld = shaders.resolve("world0");
        if (Files.isDirectory(overworld)) return overworld;
        try (Stream<Path> s = Files.list(shaders)) {
            boolean hasEntries = s.anyMatch(p -> {
                String n = p.getFileName().toString();
                return n.endsWith(".vsh") || n.endsWith(".fsh");
            });
            if (hasEntries) return shaders;
        }
        throw new IOException("no entry points found under " + shaders);
    }

    /** Entry points in this dimension directory, as asset names without a suffix. */
    List<String> entries() throws IOException {
        Set<String> out = new TreeSet<>();
        try (Stream<Path> s = Files.list(dimensionDir)) {
            for (Path p : s.toList()) {
                String n = p.getFileName().toString();
                if (n.endsWith(".vsh") || n.endsWith(".fsh")) {
                    out.add(n.substring(0, n.lastIndexOf('.')));
                }
            }
        }
        return new ArrayList<>(out);
    }

    /** True when this asset has the given stage on disk. */
    boolean has(String asset, boolean vertex) {
        return Files.isRegularFile(entryFile(asset, vertex));
    }

    /**
     * The pack's {@code shaders.properties}, when present.
     *
     * <p>{@code shaders.properties} sits in the {@code shaders/} directory and
     * carries per-entry keys the runtime reads — most importantly
     * {@code alphaTest.<entry>=GREATER <value>}, which translates to bgfx's
     * {@code BGFX_STATE_ALPHA_REF} state bit. The file is not on the runtime
     * classpath (only the compiled artifacts ship in the jar), so the value has
     * to be carried through prewarm into a separate sidecar file the runtime can
     * load alongside {@code .layoutbin}. Returns null when the file is absent; a
     * missing file is the normal case for any pack that does not use per-entry
     * alpha testing.
     */
    Path propertiesPath() {
        Path p = shadersDir.resolve("shaders.properties");
        return Files.isRegularFile(p) ? p : null;
    }

    @Override
    public String load(String asset, boolean vertex) throws IOException {
        Path file = entryFile(asset, vertex);
        if (!Files.isRegularFile(file)) {
            throw new IOException("entry missing: " + shadersDir.relativize(file));
        }
        // Per-load, not per-instance: two stages of the same program share files,
        // but the guard only has to prevent a cycle *within* one expansion.
        Set<String> seen = new LinkedHashSet<>();
        StringBuilder out = new StringBuilder(8192);
        flatten(file, out, seen, new java.util.ArrayDeque<>(), 0);
        return out.toString();
    }

    /**
     * Inlines every {@code #include} reachable from {@code file}, in place.
     *
     * <h2>Why the guard counts conditional depth</h2>
     *
     * <p>A pack's program files are two shaders in one: a {@code #ifdef
     * FRAGMENT_SHADER} half and an {@code #ifdef VERTEX_SHADER} half, and each
     * includes the same utilities. Deduplicating on path alone therefore deletes
     * the vertex half's copy of an include whose first appearance was in the
     * fragment half — and since the two halves are mutually exclusive, the
     * surviving copy is in the branch that the preprocessor drops. The result is a
     * call to a function that is never defined, reported hundreds of lines away.
     *
     * <p>That is exactly what happened to {@code lib/antialiasing/jitter.glsl}:
     * {@code gbuffers_basic.vsh} calls {@code TAAJitter}, the definition was
     * included at fragment conditional depth 1 only, and the vertex stage failed
     * with "no matching overloaded function found".
     *
     * <p>So the guard is keyed on the file <em>and</em> the conditional depth at
     * which it is reached. Two occurrences at the same depth are a genuine diamond
     * include and collapse to one; two at different depths are in different
     * branches and both must be kept. This mirrors what the preprocessor does:
     * only one of them will survive conditional compilation anyway.
     *
     * <p>Duplicate includes are emitted as a comment rather than skipped silently,
     * so a reader debugging a flattened dump can see the collapse.
     *
     * <h2>Backslashes inside comments</h2>
     *
     * <p>A trailing {@code \} is a line continuation, and continuation splicing
     * happens <em>before</em> comment removal. Complementary's banner art contains
     * {@code /\__ \} inside a block comment, so the following line is spliced onto
     * it, the comment's closing {@code *}{@code /} moves, and an {@code #endif} is
     * swallowed — a cascade of "missing #endif" errors hundreds of lines from the
     * cause. Only one such line exists in the pack and it is decorative, so the
     * backslash is dropped.
     */
    private void flatten(Path file, StringBuilder out, Set<String> seen,
                         java.util.Deque<String> conditions, int depth) throws IOException {
        if (depth > 64) {
            throw new IOException("include depth exceeded at " + shadersDir.relativize(file));
        }
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String t = line.strip();
            if (t.startsWith("#if")) {
                conditions.addLast(t);
            } else if (t.startsWith("#endif")) {
                if (!conditions.isEmpty()) conditions.removeLast();
            }

            Matcher inc = INCLUDE.matcher(line);
            if (inc.find()) {
                Path target = resolve(file, inc.group(1));
                if (!Files.isRegularFile(target)) {
                    // Loud, because a silently-missing include produces a source
                    // that fails much later on an undeclared identifier with no
                    // mention of which file was absent.
                    throw new IOException("include not found: " + inc.group(1)
                            + " (from " + shadersDir.relativize(file) + ")");
                }
                // Keyed on the enclosing conditional chain as well as the path: see
                // the note above. Same chain is a real diamond; a different chain
                // means a different #if branch and both copies must be kept.
                String scope = String.join(" > ", conditions);
                String key = scope + "|" + target;
                if (!seen.add(key)) {
                    out.append("// [prewarm] duplicate include skipped: ")
                            .append(shadersDir.relativize(target))
                            .append(" in scope [").append(scope).append("]\n");
                    continue;
                }
                out.append("// --- begin include: ").append(inc.group(1))
                        .append(" (scope [").append(scope).append("]) ---\n");
                flatten(target, out, seen, conditions, depth + 1);
                out.append("// --- end include: ").append(inc.group(1)).append(" ---\n");
                continue;
            }
            // Only one #version may survive, and GlslPrep writes the real one. An
            // include carrying its own would otherwise land mid-file and be a
            // syntax error.
            if (VERSION.matcher(line).matches()) continue;
            out.append(stripTrailingBackslash(line)).append('\n');
        }
    }

    /**
     * Removes a trailing {@code \} so the line cannot continue into the next one.
     *
     * <p>See the note on {@link #flatten}: glslang splices continuations before
     * stripping comments, so a backslash inside a decorative block comment moves
     * the comment's end and eats a preprocessor directive.
     */
    private static String stripTrailingBackslash(String line) {
        if (!line.endsWith("\\")) return line;
        return line.substring(0, line.length() - 1);
    }

    /**
     * A pack mixes two include forms and they resolve differently.
     *
     * <p>{@code "/lib/common.glsl"} is root-relative to {@code shaders/} — the
     * leading slash means "from the pack root". {@code "common.glsl"} is relative
     * to the including file. Getting this backwards resolves to a sibling that
     * does not exist and the whole file fails, so both are handled explicitly
     * rather than by trimming slashes.
     */
    private Path resolve(Path from, String include) {
        if (include.startsWith("/")) {
            return shadersDir.resolve(include.substring(1)).normalize();
        }
        return from.getParent().resolve(include).normalize();
    }

    private Path entryFile(String asset, boolean vertex) {
        // An asset may be given with a leading dimension ("world0/x") or bare.
        Path base = asset.contains("/") ? shadersDir : dimensionDir;
        return base.resolve(asset + (vertex ? ".vsh" : ".fsh")).normalize();
    }

    /**
     * Empty: {@link #load} returns flattened source, so there is nothing left for
     * {@code GlslPrep} to inline. This is a deliberate difference from
     * {@link JarSource}, not an oversight.
     */
    @Override
    public Map<String, String> includes() {
        return Map.of();
    }

    @Override
    public String describe() {
        return "pack:" + shadersDir.getParent().getFileName() + "/"
                + shadersDir.relativize(dimensionDir);
    }
}
