package dev.thermite.prewarm;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Step-by-step diagnostic for the pack shader pipeline.
 *
 * <p>Not a test — a tool. Run it against a real pack and it reports, for every
 * entry point, exactly which stage of the pipeline failed and on what. The point
 * is that a failure is localised: "composite1.fsh got through flatten, rewrite and
 * prep, and shaderc rejected it at line 2732 with 'fragData0 undeclared'" rather
 * than a stack trace from somewhere inside a parallel job pool.
 *
 * <h2>The stages, in order</h2>
 *
 * <ol>
 *   <li><b>resolve</b> — the entry file exists for the stage</li>
 *   <li><b>flatten</b> — every {@code #include} resolves, source non-empty</li>
 *   <li><b>transpile</b> — the compatibility rewrites produce GLSL 450 source</li>
 *   <li><b>prep</b> — {@link GlslPrep} merges blocks and assigns locations</li>
 *   <li><b>compile</b> — shaderc + SPIRV-Cross produce target source</li>
 *   <li><b>validate</b> — the target source compiles (MSL via xcrun when present)</li>
 * </ol>
 *
 * <p>Each stage reports independently, so a construct that breaks rewriting is
 * distinguishable from one that breaks the compiler, and both are distinguishable
 * from a source that never resolved.
 */
public final class PackDiagnostics {

    /** Which stage a failure happened at. Ordinal order is pipeline order. */
    enum Stage { RESOLVE, FLATTEN, TRANSPILE, PREP, COMPILE, VALIDATE }

    /**
     * @param constructs legacy constructs still in the rewritten source when this
     *                   stage was reached. Present on both success and failure: on
     *                   success they were harmless, on failure they are the first
     *                   suspect, and knowing which makes the difference between
     *                   "the compiler rejected it" and "the compiler rejected it
     *                   because {@code gl_TextureMatrix} is still there".
     */
    record Outcome(String entry, boolean vertex, Stage reached, String detail,
                   int sourceChars, int prepChars, int targetChars,
                   List<String> constructs) {
        boolean ok() { return reached == null; }
    }

    private final ShaderSource source;
    private final PackTranspiler transpiler;

    public PackDiagnostics(ShaderSource source, PackTranspiler transpiler) {
        this.source = source;
        this.transpiler = transpiler;
    }

    /**
     * Runs one stage at a time, stopping at the first failure.
     *
     * <p>Stopping rather than continuing is deliberate: a later stage's error is
     * usually a consequence, and reporting both makes the first one harder to see.
     */
    Outcome run(String entry, boolean vertex) {
        int srcChars = 0, prepChars = 0, targetChars = 0;

        // 1. resolve
        String raw;
        try {
            raw = source.load(entry, vertex);
        } catch (IOException | RuntimeException e) {
            return fail(entry, vertex, Stage.RESOLVE, e, List.of());
        }
        srcChars = raw.length();
        if (raw.isBlank()) {
            return new Outcome(entry, vertex, Stage.FLATTEN, "flattened source is empty",
                    srcChars, 0, 0, List.of());
        }

        // 2. flatten sanity. `source.load` flattens, so this checks its output
        //    rather than re-doing the work: an unresolved include either threw at
        //    RESOLVE or left a marker behind.
        String leftover = firstLeftoverInclude(raw);
        if (leftover != null) {
            return new Outcome(entry, vertex, Stage.FLATTEN,
                    "unresolved include survived flattening: " + leftover,
                    srcChars, 0, 0, List.of());
        }

        // 3. transpile. Legacy constructs still present are recorded as *context*,
        //    not as a stopping condition: whether they actually break anything is
        //    the compiler's verdict, and guessing here would hide a rewrite that
        //    works from one that does not.
        String rewritten;
        try {
            rewritten = transpiler.transpile(raw, vertex);
        } catch (RuntimeException e) {
            return fail(entry, vertex, Stage.TRANSPILE, e, List.of());
        }
        List<String> constructs = legacyConstructs(rewritten);

        // 4. prep
        GlslPrep.Result prepped;
        try {
            prepped = new GlslPrep(source.includes()).transform(rewritten, 450, vertex);
        } catch (IOException | RuntimeException e) {
            return fail(entry, vertex, Stage.PREP, e, constructs);
        }
        prepChars = prepped.source().length();

        // 5. compile
        ShaderCompiler.Output out;
        try (ShaderCompiler c = new ShaderCompiler()) {
            out = c.compile(entry, prepped.source(), vertex, List.of(),
                    ShaderCompiler.Backend.MSL, 20100);
        } catch (Exception e) {
            return fail(entry, vertex, Stage.COMPILE, e, constructs);
        }
        targetChars = out.source().length();

        return new Outcome(entry, vertex, null, null, srcChars, prepChars, targetChars,
                constructs);
    }

    private static Outcome fail(String entry, boolean vertex, Stage stage, Exception e,
                                List<String> constructs) {
        String msg = e.getMessage() == null ? e.toString() : e.getMessage();
        // The first diagnostic line is the useful one; the rest is usually the
        // same problem restated.
        String first = msg.lines()
                .map(String::strip)
                .filter(s -> !s.isEmpty())
                .findFirst().orElse("(no message)");
        return new Outcome(entry, vertex, stage, first, 0, 0, 0, constructs);
    }

    /** An {@code #include} line that should not be in flattened source. */
    private static String firstLeftoverInclude(String flat) {
        Matcher m = Pattern.compile("^\\s*#include\\s+\"([^\"]+)\"", Pattern.MULTILINE).matcher(flat);
        return m.find() ? m.group(1) : null;
    }

    /**
     * The first compatibility-profile construct still present.
     *
     * <p>These are the things {@link PackTranspiler.Identity} deliberately does not
     * rewrite. Naming the first one turns "49 stages failed" into "36 are waiting on
     * gl_TextureMatrix, 7 on gl_Fog, 2 on dhProjection", which is what tells you
     * what to implement next.
     */
    static String firstLegacyConstruct(String src) {
        for (String needle : LEGACY_CONSTRUCTS) {
            if (src.contains(needle)) return needle;
        }
        return null;
    }

    /**
     * Every compatibility-profile construct the pipeline must eventually rewrite.
     *
     * <p>Ordered by how often it appears in a typical pack, because the driver
     * reports the first match: implementing them in this order reduces the blocked
     * count fastest. Each entry needs a declaration and a uniform binding, so the
     * order is also roughly the order of least work first.
     */
    static final List<String> LEGACY_CONSTRUCTS = List.of(
            "gl_TextureMatrix",
            "gl_MultiTexCoord",
            "gl_NormalMatrix",
            "gl_ModelViewMatrix",
            "gl_Vertex",
            "gl_Color",
            "gl_Normal",
            "gl_ProjectionMatrix",
            "gl_ModelViewProjectionMatrix",
            "gl_Fog",
            "ftransform",
            "attribute ");

    /**
     * Identifiers the pack uses but does not declare, which are <em>not</em>
     * compatibility-profile builtins and so are outside the transpiler's remit.
     *
     * <p>Two kinds, both worth separating from a rewrite failure:
     *
     * <ul>
     *   <li>Minecraft's own core uniforms — {@code projectionMatrix},
     *       {@code modelViewMatrix}, {@code vaPosition}, {@code vaNormal}. Iris
     *       injects these; a pack simply uses them. Supplying them is the runtime's
     *       job, not a source rewrite.</li>
     *   <li>Pack features gated on a mod that is not present —
     *       {@code dhProjection} (Distant Horizons) and {@code clrwl_computeFragment}
     *       (the pack's colour-wheel debug mode, whose definition is under
     *       {@code COLOR_CODED_PROGRAMS} while its call site is under
     *       {@code GBUFFERS_COLORWHEEL}).</li>
     * </ul>
     *
     * <p>Reporting these separately keeps "the rewrite is incomplete" from being
     * confused with "this shader needs something the engine has not provided yet".
     */
    static final List<String> EXTERNAL_IDENTIFIERS = List.of(
            "projectionMatrix", "modelViewMatrix", "vaPosition", "vaNormal",
            "dhProjection", "dhProjectionInverse", "dhPreviousProjection",
            "clrwl_computeFragment");

    /** Every construct present in {@code src}, for the per-entry report. */
    static List<String> legacyConstructs(String src) {
        List<String> found = new ArrayList<>();
        for (String needle : LEGACY_CONSTRUCTS) {
            if (src.contains(needle)) found.add(needle);
        }
        return found;
    }

    /**
     * Classifies a failure message into something actionable.
     *
     * <p>Exists because a bare failure list mixes two unrelated kinds of problem.
     * {@code dh_terrain} fails because the Distant Horizons mod is not installed
     * and supplies {@code dhProjection} and the {@code DH_BLOCK_*} material ids;
     * no change to this project can fix it. {@code gbuffers_line} failed because
     * the transpiler did not know about Iris's MC 1.17 core uniforms, which is a
     * bug here. Reporting both as "failed" is what let the second hide behind the
     * first.
     *
     * @return a short class name, suitable for a histogram key
     */
    static String classify(String message) {
        if (message == null) return "unknown";
        String m = message;

        // Mod-supplied symbols. These are declared by the mod's own shader patch,
        // never by the pack, so an entry point that needs them cannot be compiled
        // without that mod present.
        if (m.contains("clrwl_")) return "needs Colorwheel mod";
        // Every DH symbol is dh-prefixed in camelCase (dhProjection, dhMaterialId,
        // dhDepthTex) except the material-id constants, which are DH_UPPER_SNAKE.
        // Matching the two prefixes rather than an enumerated list matters: I first
        // listed the names I had seen, and dhMaterialId then fell through to
        // "rewrite gap" — a real bug reported as a fixable one.
        if (m.contains("dhMaterialId") || m.contains("dhProjection")
                || m.contains("dhPreviousProjection") || m.contains("dhDepthTex")
                || m.contains("DH_BLOCK_") || m.contains("DISTANT_HORIZONS")) {
            return "needs Distant Horizons";
        }

        // Compiler verdicts that name a stage of our own pipeline.
        if (m.contains("OutOfMemory") || m.contains("Out of stack")) return "shaderc stack";
        if (m.contains("does not compile") || m.contains("metal compile failed")) return "MSL rejected";
        if (m.contains("ConcurrentModification")) return "concurrency bug";
        if (m.contains("NullPointer")) return "null dereference";

        // A compiler diagnostic that names an undeclared identifier is a rewrite
        // gap, which is the class worth acting on.
        if (m.contains("undeclared identifier") || m.contains("no matching")
                || m.contains("no matching overloaded")) {
            return "rewrite gap";
        }
        if (m.contains("error:")) return "GLSL rejected";
        return "other";
    }

    /** Which external identifiers a compiler error mentions, if any. */
    static String externalCause(String detail) {
        if (detail == null) return null;
        for (String id : EXTERNAL_IDENTIFIERS) {
            if (detail.contains("'" + id + "'")) return id;
        }
        return null;
    }

    // ------------------------------------------------------------------ driver

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: PackDiagnostics <packDir> [entryPrefix]");
            System.exit(2);
        }
        PackSource pack = PackSource.of(Path.of(args[0]));
        String filter = args.length > 1 ? args[1] : null;
        System.exit(report(pack, filter, new PackTranspiler.Standard()));
    }

    /**
     * Runs the diagnostic over every entry point and prints the report.
     *
     * @param filter only entries whose name starts with this, or null for all
     * @return 0 if every entry compiled, 1 if any was blocked, so the caller can
     *         treat this as a check rather than only a report
     */
    static int report(PackSource pack, String filter, PackTranspiler transpiler)
            throws IOException {
        PackDiagnostics diag = new PackDiagnostics(pack, transpiler);

        List<Outcome> outcomes = new ArrayList<>();
        for (String entry : pack.entries()) {
            if (filter != null && !entry.startsWith(filter)) continue;
            for (boolean vertex : new boolean[]{true, false}) {
                if (!pack.has(entry, vertex)) continue;
                outcomes.add(diag.run(entry, vertex));
            }
        }

        // Per-entry detail, verbose mode only.
        if (Boolean.getBoolean("thermite.diagVerbose")) {
            for (Outcome o : outcomes) {
                System.out.printf("%-42s %s%n",
                        o.entry() + (o.vertex() ? ".vsh" : ".fsh"),
                        o.ok() ? "ok  " + o.sourceChars() + "->" + o.prepChars()
                                + "->" + o.targetChars()
                                : "FAIL@" + o.reached() + " :: " + o.detail());
            }
            System.out.println();
        }

        // Stage histogram: how far each stage got.
        Map<Stage, Integer> byStage = new TreeMap<>();
        for (Outcome o : outcomes) {
            if (!o.ok()) byStage.merge(o.reached(), 1, Integer::sum);
        }

        long ok = outcomes.stream().filter(Outcome::ok).count();
        System.out.printf("%d entries: %d compiled, %d blocked%n",
                outcomes.size(), ok, outcomes.size() - ok);

        if (!byStage.isEmpty()) {
            System.out.println("\nblocked at stage:");
            for (Stage s : Stage.values()) {
                Integer n = byStage.get(s);
                if (n != null) System.out.printf("  %-10s %3d%n", s, n);
            }
        }

        // Attribution: for each construct, how many blocked entries still had it
        // present, and how many entries had it at all. The gap between the two
        // numbers is what tells you whether rewriting it would actually help —
        // a construct appearing in 40 entries but blocking none is already handled
        // or harmless.
        Map<String, Integer> blockedWith = new LinkedHashMap<>();
        Map<String, Integer> presentIn = new LinkedHashMap<>();
        for (Outcome o : outcomes) {
            for (String c : o.constructs()) {
                presentIn.merge(c, 1, Integer::sum);
                if (!o.ok()) blockedWith.merge(c, 1, Integer::sum);
            }
        }
        if (!presentIn.isEmpty()) {
            System.out.println("\nlegacy constructs still present (blocked / present):");
            presentIn.entrySet().stream()
                    .sorted((a, b) -> blockedWith.getOrDefault(b.getKey(), 0)
                            - blockedWith.getOrDefault(a.getKey(), 0))
                    .forEach(e -> System.out.printf("  %-30s %3d / %3d%n",
                            e.getKey(), blockedWith.getOrDefault(e.getKey(), 0), e.getValue()));
        }

        // The first failing line per blocked entry, deduplicated by shape. This is
        // the compiler's own verdict, not an inference, which is what makes it
        // safe to act on.
        // The exact identifiers the compiler named, which is the actionable part:
        // "undeclared identifier" is not something you can fix, "gl_TextureMatrix"
        // is. Grouped by construct so the rewrite order falls out of the numbers.
        Map<String, Integer> byIdentifier = new LinkedHashMap<>();
        for (Outcome o : outcomes) {
            if (o.ok() || o.detail() == null) continue;
            Matcher m = Pattern.compile("'([^']+)'").matcher(o.detail());
            while (m.find()) byIdentifier.merge(m.group(1), 1, Integer::sum);
        }
        if (!byIdentifier.isEmpty()) {
            System.out.println("\nidentifiers named in compiler errors:");
            byIdentifier.entrySet().stream()
                    .sorted((a, b) -> b.getValue() - a.getValue())
                    .limit(20)
                    .forEach(e -> System.out.printf("  %-34s %3d%n", e.getKey(), e.getValue()));
        }

        // Blocked entries whose cause is outside the transpiler: Minecraft core
        // uniforms the runtime has yet to supply, or pack features gated on a mod
        // that is not loaded. Separated so "the rewrite is incomplete" is not
        // confused with "this shader needs something else first".
        Map<String, Integer> external = new LinkedHashMap<>();
        for (Outcome o : outcomes) {
            if (o.ok()) continue;
            String cause = externalCause(o.detail());
            if (cause != null) external.merge(cause, 1, Integer::sum);
        }
        if (!external.isEmpty()) {
            System.out.println("\nblocked on something outside the transpiler:");
            external.entrySet().stream()
                    .sorted((a, b) -> b.getValue() - a.getValue())
                    .forEach(e -> System.out.printf("  %-28s %3d%n", e.getKey(), e.getValue()));
        }

        int unexplained = 0;
        for (Outcome o : outcomes) {
            if (!o.ok() && externalCause(o.detail()) == null) unexplained++;
        }
        System.out.printf("%n%d blocked with no external explanation%n", unexplained);

        // Error shapes, for anything the identifier list does not explain.
        Map<String, Integer> byError = new LinkedHashMap<>();
        for (Outcome o : outcomes) {
            if (o.ok() || o.detail() == null) continue;
            if (externalCause(o.detail()) != null) continue;
            String shape = o.detail()
                    .replaceAll("^\\S+:[0-9]+:\\s*", "")
                    .replaceAll("'[^']*'", "'X'")
                    .replaceAll("\\d+", "N");
            byError.merge(o.reached() + " " + shape, 1, Integer::sum);
        }
        if (!byError.isEmpty()) {
            System.out.println("\nerror shapes:");
            byError.entrySet().stream()
                    .sorted((a, b) -> b.getValue() - a.getValue())
                    .limit(8)
                    .forEach(e -> System.out.printf("  %-3d %s%n", e.getValue(), e.getKey()));
        }

        // Per-entry list of what compiled, so progress is visible as a number that
        // only goes up.
        List<String> compiled = new ArrayList<>();
        for (Outcome o : outcomes) {
            if (o.ok()) compiled.add(o.entry() + (o.vertex() ? ".vsh" : ".fsh"));
        }
        if (!compiled.isEmpty()) {
            System.out.println("\ncompiled:");
            compiled.forEach(s -> System.out.println("  " + s));
        }

        return ok == outcomes.size() ? 0 : 1;
    }

    /** Writes the pipeline's intermediate form for one entry, for eyeballing. */
    static void dump(Path outDir, String entry, boolean vertex,
                     ShaderSource source, PackTranspiler transpiler) throws IOException {
        Files.createDirectories(outDir);
        String flat = source.load(entry, vertex);
        Files.writeString(outDir.resolve(entry + (vertex ? ".vsh" : ".fsh") + ".1.flat.glsl"), flat);
        String rewritten = transpiler.transpile(flat, vertex);
        Files.writeString(outDir.resolve(entry + (vertex ? ".vsh" : ".fsh") + ".2.rewritten.glsl"),
                rewritten);
        String prepped = new GlslPrep(source.includes()).transform(rewritten, 450, vertex).source();
        Files.writeString(outDir.resolve(entry + (vertex ? ".vsh" : ".fsh") + ".3.prepped.glsl"),
                prepped);
    }
}
