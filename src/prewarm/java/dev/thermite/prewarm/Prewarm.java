package dev.thermite.prewarm;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.*;

/**
 * Drives the whole prewarm: census -> preprocess -> GLSL->SPIRV->target source
 * -> (optionally) Metal compile -> cache artifacts on disk.
 *
 * <p>Run as a standalone main against the Minecraft classpath. It deliberately
 * touches no game state beyond {@code RenderPipelines} class initialisation, so
 * it runs headless in CI.
 */
public final class Prewarm {

    /**
     * Bumped whenever the transform or binding layout changes; invalidates the
     * cache. v2: MSL is now rewritten for bgfx ({@code _mtl_u} block name,
     * {@code a_*} attribute names) — v1 artifacts are unusable by the backend.
     * v3: the {@code .layoutbin} sidecar gained a per-member vec4 count byte.
     * v2 sidecars are the same length as their successors only by accident, so
     * parsing one as v3 walks off the end of the buffer.
     * v4: attribute renaming now rewrites {@code in.Position}-style member
     * accesses as well as the declarations. v3 shaders named the struct member
     * {@code a_position} but still read {@code in.Position}, so they did not
     * compile.
     * v5: the sidecar records each member's source block name, so the runtime can
     * resolve vanilla's {@code setUniform("Projection", ...)} onto the members of
     * that block. v4 sidecars parse as garbage under the v5 reader.
     * v6: the sidecar records each member's std140 offset <em>within its own
     * source block</em>, because vanilla passes one slice per block built with
     * {@code Std140Builder} and the merged offset is meaningless against it. v5
     * sidecars carry only the merged offset, so every multi-block pipeline would
     * extract the wrong bytes.
     * v7: every {@code constant _mtl_u& <temp>} parameter (not just the entry
     * point's) is renamed, and the sidecar gained the sampler-name to
     * {@code [[texture(N)]]} stage map. The multi-parameter rename fixes shaders
     * whose helper functions read the block via their own temp — those produced
     * uncompilable MSL that only surfaced once draws were actually submitted.
     * v8: the block-parameter rename also rewrites bare {@code <temp>} references
     * (helpers called as {@code f(param, _152)}), not just {@code <temp>.} member
     * reads; v7 left those call sites dangling.
     * v9: varyings get explicit {@code layout(location = N)} derived from the name.
     * glslang numbers vertex outputs and fragment inputs independently, so a pair
     * that GL links by name (sprite atlases) collided by location and Metal
     * rejected the pipeline — leaving every atlas black.
     * v10: the sidecar gained sidecar-kind 3 for integer {@code _mtl_u} members
     * ({@code ivec3 CameraBlockPos}, {@code ivec3 ChunkPosition}). bgfx's Metal
     * backend asserts and aborts on those once a uniform handle exists, so the
     * runtime must skip them; v9 sidecars mark them Vec4 and crash the client.
     * v11: post-effect shaders ({@code post_effect/*.json}) are compiled too.
     * v12: sidecar-kind 3 (integer, no handle) is now kind 4 (integer-as-Vec4).
     * The runtime registers a bgfx Vec4 uniform for the member and reinterprets
     * the std140 bytes as int32s before {@code bgfx_set_uniform}, so GLSL
     * {@code ivec3} members (terrain's {@code ChunkPosition},
     * {@code CameraBlockPos}, the fragment's {@code TextureSize}) are now
     * actually populated. v11 sidecars mark them kind 3 and the runtime
     * silently skips them — exactly the bug that left the world rendering at
     * the origin.
     * v13: {@code gl_ModelViewMatrix} no longer maps to {@code u_modelView}.
     * That name is one of bgfx's predefined uniforms, so
     * {@code bgfx_create_uniform} returned an invalid handle for it, the member
     * kept its zero value, and every terrain vertex collapsed to the origin —
     * terrain drew nothing while unmapped water looked fine. It is now
     * {@code u_thermiteModelView}. The key carries no source text, so a bump is
     * the only thing that invalidates the v12 artifacts that still embed the old
     * name.
     * v15: {@code gl_TextureMatrix[N]} is emitted as one scalar
     * {@code u_textureMatrixN} uniform per index instead of a
     * {@code uniform mat4 u_textureMatrix[N]} array. SPIRV-Cross hoists the array
     * out of {@code _mtl_u} into its own Metal constant-buffer argument, and bgfx
     * fills only {@code _mtl_u} at {@code [[buffer(0)]]}, so the array form was
     * unreachable: every texture coordinate came out (0,0), terrain sampled a
     * single texel (flat black) and cutout foliage never discarded. The scalar
     * form stays inside the block and is bound by name like any other member.
     * v16: the pack's {@code shadow.vsh} carries the GL viewport depth transform
     * ({@code z_win = 0.5z + 0.5w}) on its clip position, because Metal performs
     * none and the pack splits the transform between writer and reader rather
     * than applying it on both sides. The key carries no source text, so without
     * the bump the v15 {@code shadow.v} artifact (written at {@code 0.2z}) is
     * reused against readers that query {@code 0.1z + 0.5} and the whole world
     * stays shadowed.
     */
    public static final int CACHE_FORMAT = 16;

    /**
     * Per-stage tracing, off by default.
     *
     * <p>Enabled with {@code -Dthermite.prewarmVerbose=true} or {@code --verbose}.
     * The summary line answers "how many", which is the wrong question when
     * something regresses: it says 10 stages failed without saying which stage of
     * the pipeline they failed in, whether they are even fixable, or how long the
     * successful ones took. Those three are what actually localise a fault.
     */
    private static boolean verbose =
            Boolean.getBoolean("thermite.prewarmVerbose");

    /**
     * One shader stage to compile.
     *
     * @param flipY true for the clip-space-Y-negated variant of a vertex shader,
     *              which offscreen (render-target) passes use so a sampled target
     *              has OpenGL's storage orientation. See {@link GlslPrep#flipClipY}.
     */
    public record Job(String label, String asset, boolean vertex, List<String> defines,
                      boolean flipY) {}

    public record Stats(int programs, int stages, int cached, int compiled, int failed,
                        long glslMillis, long crossMillis, long metalMillis) {}

    private final ShaderSource source;
    private final Path outputDir;
    private final int threads;

    /**
     * Per-entry alpha-test reference values, populated by {@link #run} when the
     * source is a pack. {@code null} for vanilla, where the sidecar is never
     * written.
     *
     * <p>The map is populated before any worker thread runs and read only inside
     * {@link #compileJob}, so a single instance field is enough — prewarm is
     * single-threaded against its own state once the executor is started.
     */
    private Map<String, Float> alphaRefByEntry;

    /**
     * The client jar, when the source is one. Only the post-effect scan needs it:
     * post effects are declared by {@code assets/<ns>/post_effect/*.json}, which
     * lives beside the shaders rather than in them, so {@link ShaderSource} — which
     * models shader files — cannot express it. Null for a pack.
     */
    private final Path jarPath;

    /**
     * Vanilla: compile every {@code RenderPipelines} constant out of the client jar.
     */
    public Prewarm(Path mcJar, Path outputDir, int threads) throws IOException {
        this(new JarSource(mcJar), mcJar, outputDir, threads);
    }

    public Prewarm(ShaderSource source, Path outputDir, int threads) {
        this(source, null, outputDir, threads);
    }

    private Prewarm(ShaderSource source, Path jarPath, Path outputDir, int threads) {
        this.source = source;
        this.jarPath = jarPath;
        this.outputDir = outputDir;
        this.threads = threads;
    }

    public Stats run(ShaderCompiler.Backend backend, boolean buildMetallib) throws Exception {
        return run(backend, buildMetallib, null);
    }

    /**
     * @param transpiler null for the vanilla corpus, which needs no rewrite
     *                   beyond what {@link GlslPrep} does. A shader pack supplies
     *                   one; see {@link PackTranspiler}.
     */
    public Stats run(ShaderCompiler.Backend backend, boolean buildMetallib,
                     PackTranspiler transpiler) throws Exception {
        List<PipelineCensus.Program> pipelines;
        Map<String, Job> jobs = new LinkedHashMap<>();
        int postEffects = 0;

        if (source instanceof PackSource pack) {
            // A pack has no RenderPipeline constants: the census enumerates a
            // class the pack never touches. Its entry points are files.
            pipelines = List.of();
            for (String entry : pack.entries()) {
                if (pack.has(entry, true)) addJob(jobs, entry, true, List.of());
                if (pack.has(entry, false)) addJob(jobs, entry, false, List.of());
            }
        } else {
            pipelines = PipelineCensus.enumerate();
            for (PipelineCensus.Program p : pipelines) {
                addJob(jobs, p.vertexShader(), true, p.defines());
                addJob(jobs, p.fragmentShader(), false, p.defines());
            }
            // Post-effect shaders are not RenderPipeline constants: vanilla builds
            // them at runtime in PostChain from the JSON in assets/<ns>/post_effect/.
            // The census therefore never sees them, and without this pass the blur,
            // invert, spider and outline effects compile to nothing and have to be
            // skipped at draw time.
            postEffects = addPostEffectJobs(jobs);
        }
        jobs.remove(""); // pipelines may omit a stage

        // Per-entry alpha-test reference values, parsed once from the pack's
        // {@code shaders.properties}. The runtime reads them back from the
        // {@code .alphabin} sidecar written by {@link #compileJob}; this field
        // is populated here so the worker threads only ever read a stable value.
        //
        // Every line shipped by Complementary 5.10.1 has the form
        // {@code alphaTest.<entry>=GREATER 0.0001} or {@code =GREATER 0.004};
        // the compare op is always {@code GREATER} and the value is in [0, 1]. A
        // real pack with a different compare would need the sidecar to carry one
        // more byte; that's not wired here.
        alphaRefByEntry = source instanceof PackSource pack
                ? parseAlphaTest(pack)
                : Map.of();

        Map<String, String> includes = source.includes();
        Files.createDirectories(outputDir);

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<long[]>> futures = new ArrayList<>();
        List<String> failures = Collections.synchronizedList(new ArrayList<>());
        MetalToolchain metal = buildMetallib && MetalToolchain.isAvailable()
                ? new MetalToolchain(outputDir.resolve(".metal-work")) : null;

        long wallStart = System.nanoTime();
        for (Job job : jobs.values()) {
            futures.add(pool.submit(
                    () -> compileJob(job, includes, backend, metal, failures, transpiler)));
        }

        long glsl = 0, cross = 0, metalMs = 0;
        int compiled = 0, cached = 0;
        for (Future<long[]> f : futures) {
            long[] r = f.get();
            glsl += r[0];
            cross += r[1];
            metalMs += r[2];
            if (r[3] == 1) cached++;
            else if (r[3] == 0) compiled++;
        }
        pool.shutdown();
        long wall = (System.nanoTime() - wallStart) / 1_000_000;

        System.out.printf("""
                prewarm: %d pipelines (%d post-effect shaders), %d stages
                         (%d compiled, %d cached, %d failed)
                  glsl->spirv  %6d ms (sum)
                  spirv->target %5d ms (sum)
                  metal        %6d ms (sum)
                  wall         %6d ms on %d threads
                """, pipelines.size(), postEffects, jobs.size(), compiled, cached,
                failures.size(), glsl, cross, metalMs, wall, threads);

        if (!failures.isEmpty()) {
            System.out.println("failures:");
            failures.stream().sorted().forEach(f -> System.out.println("  " + f));

            // Classify, because "10 stages failed" is not actionable: a stage that
            // needs a mod the client does not have is a different problem from one
            // the transpiler got wrong, and only the second is a bug here.
            java.util.Map<String, Integer> byClass = new java.util.TreeMap<>();
            for (String f : failures) {
                String cls = PackDiagnostics.classify(f);
                // Collapse to a count per stage name so 9 stages + 3 .flipy
                // variants read as 9, not 12.
                byClass.merge(cls, 1, Integer::sum);
            }
            System.out.println("failure classes:");
            byClass.forEach((k, v) -> System.out.printf("  %-28s %3d%n", k, v));
        }
        return new Stats(pipelines.size(), jobs.size(), cached, compiled,
                failures.size(), glsl, cross, metalMs);
    }

    private long[] compileJob(Job job, Map<String, String> includes,
                              ShaderCompiler.Backend backend, MetalToolchain metal,
                              List<String> failures, PackTranspiler transpiler) {
        Path out = outputDir.resolve(cacheFile(job, backend));
        // The sidecars are part of the cache, not decoration: a stale pair is what
        // you get when the sidecar format changes, and reusing the shader while
        // reading a sidecar of a different vintage corrupts the uniform block
        // silently. Check all three files, not just the shader.
        if (Files.exists(out)
                && Files.exists(out.resolveSibling(out.getFileName() + ".layoutbin"))) {
            return new long[]{0, 0, 0, 1};
        }
        long jobStart = System.nanoTime();
        try {
            String raw = source.load(job.asset(), job.vertex());
            int flatChars = raw.length();
            // A pack needs its compatibility-profile constructs rewritten before
            // GlslPrep sees them; vanilla does not. Order matters: the transpiler
            // runs first because it decides which outputs exist, and GlslPrep then
            // assigns locations to whatever it produced.
            if (transpiler != null) {
                raw = transpiler.transpile(raw, job.vertex());
            }
            int rewrittenChars = raw.length();
            GlslPrep.Result prepped = new GlslPrep(includes)
                    .transform(raw, 450, job.vertex());
            // Clip-position corrections are applied after transform() so the
            // uniform block merge has already run: the wrapper only renames the
            // entry point, and the sidecar must describe the same merged block as
            // the unwrapped artifact or the runtime would read the wrong offsets.
            //
            // Both flags are passed rather than selecting one, because they are
            // not alternatives: the shadow writer renders into a sampled depth
            // target (needs the viewport depth transform) and its mirrored variant
            // needs the clip-Y negation, and a wrapper that renames `main` cannot
            // be applied twice. See GlslPrep.wrapClipPosition.
            boolean shadowWriter = job.vertex() && isShadowWriter(job.asset());
            String glsl = GlslPrep.wrapClipPosition(prepped.source(), job.flipY(), shadowWriter);
            try (ShaderCompiler compiler = new ShaderCompiler()) {
                ShaderCompiler.Output result = compiler.compile(
                        job.label(), glsl, job.vertex(), job.defines(), backend, 20100);

                long metalMs = 0;
                byte[] payload = result.source().getBytes(StandardCharsets.UTF_8);
                if (metal != null && backend == ShaderCompiler.Backend.MSL) {
                    MetalToolchain.Artifact art = metal.compile(job.label(), result.source(), "macos-metal2.1");
                    payload = art.metallib();
                    metalMs = art.millis();
                }

                Files.createDirectories(out.getParent());
                Files.write(out, payload);
                Files.writeString(out.resolveSibling(out.getFileName() + ".layout"),
                        renderLayout(prepped));
                Files.write(out.resolveSibling(out.getFileName() + ".layoutbin"),
                        renderLayoutBin(prepped, result.source()));
                // Alpha-test sidecar. Written when the entry has a configured
                // alphaTest.* line; absence is the normal case and the runtime
                // falls through to its no-alpha-test path. One file per stage
                // because the cache key is per stage, but the value is the same
                // for both stages of one entry.
                String entryBase = job.asset().contains("/")
                        ? job.asset().substring(job.asset().lastIndexOf('/') + 1)
                        : job.asset();
                Float ref = alphaRefByEntry.get(entryBase);
                if (ref != null) {
                    Files.write(out.resolveSibling(out.getFileName() + ".alphabin"),
                            renderAlphaBin(ref));
                }
                // Draw-buffers sidecar. Lists the colortex numbers the compiled
                // program writes, in slot order. The runtime uses this to build
                // the per-attachment-order framebuffer (water writes colortex3 in
                // slot 1, terrain writes colortex6 in slot 1, the union attachment
                // map is wrong for both). Absence means the program writes one
                // attachment (slot 0, colortex0), which is the default.
                //
                // The comment lives in #include'd files (Complementary keeps each
                // entry's DRAWBUFFERS variant in program/<entry>.glsl, while the
                // entry .fsh just says '#include "/program/<entry>.glsl"'). The
                // raw pre-transpile GLSL therefore never has the comment in it,
                // so the scan runs over the flattened source produced by
                // GlslPrep, which is what the program actually compiles from.
                String drawbuffers = resolvedDrawbuffers(prepped.source());
                if (drawbuffers != null) {
                    Files.writeString(out.resolveSibling(out.getFileName() + ".drawbin"),
                            drawbuffers);
                }
                if (metal == null && backend == ShaderCompiler.Backend.MSL) {
                    // bgfx compiles MSL on its own render thread, so a shader that
                    // fails to compile aborts the whole client with a BGFX FATAL
                    // instead of returning an invalid handle. Validating here turns
                    // that runtime abort into a build-time failure with a line
                    // number.
                    String err = MetalToolchain.validateSource(result.source());
                    if (err != null) {
                        failures.add(job.label() + ": MSL does not compile: " + err);
                        return new long[]{0, 0, 0, 2};
                    }
                }
                if (verbose) {
                    System.out.printf(
                            "ok   %-40s flat=%d rewritten=%d prepped=%d msl=%d "
                                    + "uniforms=%dB slots=%d samplers=%d in %dms%n",
                            job.label(), flatChars, rewrittenChars, glsl.length(),
                            result.source().length(), prepped.blockSize(),
                            prepped.members().size(),
                            result.source().split("\\[\\[texture\\(", -1).length - 1,
                            (System.nanoTime() - jobStart) / 1_000_000);
                }
                return new long[]{result.glslNanos() / 1_000_000, result.crossNanos() / 1_000_000,
                        metalMs, 0};
            }
        } catch (Exception e) {
            // A null message is common (NPE, or a wrapper with no detail) and
            // "label: null" is unactionable, so the type is always included and a
            // null message falls back to the first stack frame instead.
            String detail = e.getMessage();
            if (detail == null) {
                StackTraceElement[] trace = e.getStackTrace();
                detail = trace.length > 0 ? "at " + trace[0] : "(no message)";
            }
            failures.add(job.label() + ": " + e.getClass().getSimpleName() + ": " + detail);
            return new long[]{0, 0, 0, 2};
        }
    }

    private static String renderLayout(GlslPrep.Result r) {
        StringBuilder sb = new StringBuilder("# block bytes: ").append(r.blockSize()).append('\n');
        for (GlslPrep.UniformMember m : r.members()) {
            sb.append(String.format("%-40s %-8s @%-4d %s%n",
                    m.block() + "." + m.name(), m.type(), m.offset(), m.size()));
        }
        return sb.toString();
    }

    /**
     * Parses {@code shaders.properties} for {@code alphaTest.<entry>=GREATER <value>}
     * lines and returns the per-entry reference value, in [0, 1].
     *
     * <p>The file is a Java {@code .properties} file (whitespace-separated key/value,
     * backslash line continuations, no JSON). The pack's lines we care about look
     * like
     *
     * <pre>
     *     alphaTest.gbuffers_weather = GREATER 0.0001
     * </pre>
     *
     * <p>Every line shipped by Complementary 5.10.1 has the compare op {@code GREATER}.
     * A pack with a different compare op would need the sidecar to encode it; that's
     * a follow-up, not the current case.
     *
     * <p>Lines whose entry name is not a current pack entry are kept in the map; the
     * runtime ignores them. Lines that don't parse (wrong number of fields, missing
     * value) are silently dropped so a malformed line never blocks a build.
     */
    private static Map<String, Float> parseAlphaTest(PackSource pack) throws IOException {
        Path props = pack.propertiesPath();
        if (props == null) return Map.of();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^\\s*alphaTest\\.([A-Za-z0-9_]+)\\s*=\\s*(\\w+)\\s+([0-9]*\\.?[0-9]+)\\s*$")
                .matcher("");
        Map<String, Float> out = new LinkedHashMap<>();
        try (java.util.stream.Stream<String> lines = Files.lines(props, StandardCharsets.UTF_8)) {
            for (String line : (Iterable<String>) lines::iterator) {
                m.reset(line);
                if (m.find()) {
                    String entry = m.group(1);
                    String op = m.group(2);
                    if (!"GREATER".equalsIgnoreCase(op)) continue;
                    try {
                        out.put(entry, Float.parseFloat(m.group(3)));
                    } catch (NumberFormatException ignored) { }
                }
            }
        }
        return out;
    }

    /**
     * Binary form of an alpha-test reference value, for the runtime.
     *
     * <p>Format (little-endian):
     *
     * <pre>
     *   u8  compare  0 = GREATER (the only op encoded today)
     *   u8  _pad
     *   u16 _pad
     *   f32 ref      the value the shader samples the alpha test against
     * </pre>
     *
     * <p>Total 8 bytes, the alignment a uniform slot can carry. The runtime multiplies
     * the reference value by 255 and packs the result into bgfx's
     * {@code BGFX_STATE_ALPHA_REF(ref)} state bit, which is a 16-bit field at bits 8..23
     * of the 64-bit state mask ({@code defines.h}, the {@code BGFX_STATE_ALPHA_REF} macro
     * shifts a uint16 left by 8).
     */
    private static byte[] renderAlphaBin(float ref) {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(8)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put((byte) 0);   // compare: 0 = GREATER
        b.put((byte) 0);
        b.putShort((short) 0);
        b.putFloat(ref);
        return b.array();
    }

    /**
     * Binary form of {@link #renderLayout}, for the runtime.
     *
     * <p>Three pieces of information the runtime cannot reconstruct itself:
     *
     * <ul>
     *   <li><b>bgfx uniform type and set-count.</b> bgfx's Metal backend reflects
     *       {@code _mtl_u} and looks each member's name up in its uniform registry
     *       ({@code renderer_mtl.cpp}, {@code processArguments}); if no
     *       {@code bgfx_create_uniform} was made under that name it logs "User
     *       defined uniform 'X' is not found, it won't be set" and leaves a hole in
     *       the constant buffer. So every member needs a handle, created with the
     *       type Metal will reflect: {@code float4x4} is {@code Mat4}, everything
     *       else is {@code Vec4}. The count passed to {@code bgfx_set_uniform} is
     *       always 1 (one matrix or one vec4), which is also how much
     *       {@code g_uniformTypeSize} copies.</li>
     *   <li><b>Per-block std140 offset.</b> vanilla builds each uniform block with
     *       {@code Std140Builder} and passes it as a <em>separate</em> slice
     *       ({@code setUniform("Projection", ...)}), so the merged MSL offset is
     *       useless against it. The datum lives at its std140 offset inside its own
     *       block, which is what gets recorded here.</li>
     *   <li><b>Sampler name to texture stage.</b> SPIRV-Cross assigns
     *       {@code [[texture(N)]]} by declaration order per stage, not by the
     *       pipeline's sampler-name order: {@code core/gui} declares only
     *       {@code Sampler2} and it lands on {@code texture(0)}. The runtime binds
     *       textures by stage index, so it needs the actual N for each name.</li>
     * </ul>
     *
     * <p>Format (little-endian):
     *
     * <pre>
     *   u32 blockBytes          (merged struct size; informational)
     *   u16 memberCount
     *   repeat:
     *     u16 nameLen
     *     u8[] name             (exact _mtl_u member name)
     *     u8  kind              0 = Vec4, 1 = Mat4, 2 = Mat3, 4 = integer-as-Vec4
     *     u16 blockOffset       (std140 byte offset inside the source block)
     *     u16 blockLen
     *     u8[] block            (source block name)
     *   u16 samplerCount
     *   repeat:
     *     u16 nameLen
     *     u8[] name             (sampler name, e.g. Sampler0)
     *     u8  stage             (texture(N) index)
     * </pre>
     */
    private static byte[] renderLayoutBin(GlslPrep.Result r, String msl) {
        // std140 offset of each member within its own block. Members arrive in
        // declaration order grouped by block, so a running offset per block name
        // reproduces exactly what Std140Builder lays out on the vanilla side.
        Map<String, Integer> blockCursor = new LinkedHashMap<>();
        Map<String, Integer> blockOffset = new LinkedHashMap<>();
        for (GlslPrep.UniformMember m : r.members()) {
            int cur = blockCursor.getOrDefault(m.block(), 0);
            cur = alignUp(cur, GlslPrep.std140Align(m.type()));
            blockOffset.put(m.block() + "\u0000" + m.name(), cur);
            blockCursor.put(m.block(), cur + GlslPrep.std140Size(m.type()));
        }

        List<Map.Entry<String, Integer>> samplers = parseSamplerStages(msl);

        int size = 4 + 2;
        for (GlslPrep.UniformMember m : r.members()) {
            size += 2 + m.name().length() + 1 + 2 + 2 + m.block().length();
        }
        size += 2;
        for (Map.Entry<String, Integer> s : samplers) {
            size += 2 + s.getKey().length() + 1;
        }

        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(size)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.putInt(r.blockSize());
        b.putShort((short) r.members().size());
        for (GlslPrep.UniformMember m : r.members()) {
            b.putShort((short) m.name().length());
            b.put(m.name().getBytes(StandardCharsets.UTF_8));
            b.put((byte) uniformKind(m.type()));
            b.putShort((short) (int) blockOffset.get(m.block() + "\u0000" + m.name()));
            b.putShort((short) m.block().length());
            b.put(m.block().getBytes(StandardCharsets.UTF_8));
        }
        b.putShort((short) samplers.size());
        for (Map.Entry<String, Integer> s : samplers) {
            b.putShort((short) s.getKey().length());
            b.put(s.getKey().getBytes(StandardCharsets.UTF_8));
            b.put((byte) (int) s.getValue());
        }
        return b.array();
    }

    /**
     * Sidecar kind for a member: 0 Vec4, 1 Mat4, 2 Mat3, 3 (reserved/unused),
     * 4 <b>integer-as-Vec4</b>.
     *
     * <p>Kind 4 is the runtime path for GLSL {@code int}/{@code ivecN}/
     * {@code uint}/{@code uvecN} members: the runtime registers a bgfx Vec4
     * uniform for them, but the std140 source bytes are int32s, so the binding
     * code reinterprets them as float32s before {@code bgfx_set_uniform}. The
     * shader-side declaration is rewritten to the matching float type by
     * {@code ShaderCompiler.rewriteIntegerUniformMembers} so the bits are read
     * back as float and existing {@code float3}/{@code float2} casts still
     * type-check.
     *
     * <p>Without this kind the world would never draw: the terrain vertex
     * shader's {@code in.a_position + float3(ChunkPosition - CameraBlockPos) +
     * CameraOffset} would have both integer terms pinned at zero (the bgfx
     * Metal backend's original loop would not register any non-Float4/
     * Mat4/Mat3 member, and the patched bgfx is what lets the runtime reach
     * it), every chunk would be drawn at the world origin behind the camera,
     * and {@code float2(_mtl_u.TextureSize)} on the fragment side would read
     * zero so sampling would clamp to a degenerate mip rect.
     */
    private static int uniformKind(String type) {
        return switch (type) {
            case "mat4" -> 1;
            case "mat3" -> 2;
            default -> isIntegerType(type) ? 4 : 0;
        };
    }

    /** True for GLSL scalar/vector integer types, which bgfx cannot bind. */
    private static boolean isIntegerType(String type) {
        return switch (type) {
            case "int", "ivec2", "ivec3", "ivec4",
                 "uint", "uvec2", "uvec3", "uvec4" -> true;
            default -> false;
        };
    }

    /**
     * Pair each {@code texture(N)} argument with the sampler argument that feeds
     * it. SPIRV-Cross emits {@code texture2d<float> NAME [[texture(N)]], sampler
     * NAMESmplr [[sampler(N)]]}, so the texture name is the sampler name the
     * runtime is asked to bind.
     */
    private static List<Map.Entry<String, Integer>> parseSamplerStages(String msl) {
        Map<String, Integer> stages = new LinkedHashMap<>();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\\b(\\w+)\\s*\\[\\[texture\\((\\d+)\\)\\]\\]")
                .matcher(msl);
        while (m.find()) {
            stages.putIfAbsent(m.group(1), Integer.parseInt(m.group(2)));
        }
        return new ArrayList<>(stages.entrySet());
    }

    private static int alignUp(int v, int a) {
        return (v + a - 1) / a * a;
    }

    /**
     * Picks the right {@code /* DRAWBUFFERS:N *\/} comment from the post-transpile
     * GLSL and returns the digit string {@code N}, which is the slot order this
     * program writes.
     *
     * <p>The pack author emits one or more of these comments — one for each
     * program variant they want selectable by GL state (compatibility profile
     * lets the driver pick the active one). The runtime has to pick the same one
     * the OpenGL driver would, which is the comment whose digit-string length
     * matches the count the program actually writes. Concretely:
     *
     * <ul>
     *   <li>If the program has one {@code gl_FragData[]} write, it matches
     *       {@code DRAWBUFFERS:0} (length 1).</li>
     *   <li>If it has two, it matches {@code DRAWBUFFERS:01} (length 2), not
     *       {@code DRAWBUFFERS:012} (length 3).</li>
     * </ul>
     *
     * <p>vanilla's resolver is the same: {@code DrawBuffers.loadDrawBuffers}
     * picks the last comment whose length equals the program slot count, which is
     * how {@code DRAWBUFFERS:01}, {@code DRAWBUFFERS:012}, and
     * {@code DRAWBUFFERS:0123} all coexist in one source file (water, terrain,
     * gbuffers_terrain_ext, etc.).
     *
     * <p>This helper does not have the program slot count to compare against —
     * the SPV/MSL is the only authoritative count, and we are scanning GLSL
     * before that — so it returns the comment's digit string. The runtime reads
     * it back and picks the actual attachments by index, so an entry that
     * declares a single variant writes one attachment by default (no sidecar).
     *
     * <p>Returns {@code null} when no comment is present, which is the right
     * answer for vanilla and for any pack program that only ever writes one
     * attachment — the runtime then defaults to {@code colortex0} and skips the
     * per-attachment framebuffer cache entirely.
     *
     * <p>If multiple comments match, the last one wins, matching vanilla.
     */
    private static String resolvedDrawbuffers(String glsl) {
        // The GLSL spec only allows integer constants here; allowing longer digit
        // runs than 8 would be a malformed pack. Cap at 8 because the runtime
        // presently only allocates up to {@code colortex7} and the cache is
        // indexed by that N. Anything larger is dropped, which is the safe
        // failure: the comment is ignored and the program runs with one
        // attachment, same as no comment at all.
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("/\\*\\s*DRAWBUFFERS:([0-9]{1,8})\\s*\\*/")
                .matcher(glsl);
        String last = null;
        while (m.find()) last = m.group(1);
        return last;
    }

    /**
     * True when this asset is a pack's shadow-map writer, i.e. its
     * {@code shadow.vsh}.
     *
     * <p>Matched on the extension-less stem, which is what {@link PackSource} hands
     * out: {@link PackSource#entries} strips the suffix, so the asset for
     * {@code world0/shadow.vsh} is {@code "shadow"} and {@link PackSource#load}
     * re-appends {@code .vsh}. Matching on {@code "shadow.vsh"} here would silently
     * never fire.
     *
     * <p>Deliberately exact rather than a prefix test: {@code shadowcomp} starts
     * with {@code shadow} and that entry point reads the map rather than writing
     * it, so a prefix match would apply the depth transform to a fullscreen pass.
     */
    private static boolean isShadowWriter(String asset) {
        if (asset == null) return false;
        int slash = asset.lastIndexOf('/');
        String base = slash < 0 ? asset : asset.substring(slash + 1);
        return base.equals("shadow");
    }

    private static void addJob(Map<String, Job> jobs, String asset, boolean vertex, List<String> defines) {
        if (asset == null || asset.isBlank()) return;
        List<String> sorted = new ArrayList<>(defines);
        Collections.sort(sorted);
        String label = asset.substring(asset.lastIndexOf('/') + 1)
                + (sorted.isEmpty() ? "" : "_" + String.join("_", sorted))
                + (vertex ? ".v" : ".f");
        // A fragment shader has no clip-space output, so there is nothing to flip;
        // only vertex stages get a second, Y-negated artifact. Bumping CACHE_FORMAT
        // is not needed for the extra file, because the flip is part of the label
        // and therefore already part of the key.
        addOne(jobs, new Job(label, asset, vertex, sorted, false));
        if (vertex) {
            addOne(jobs, new Job(label + ".flipy", asset, vertex, sorted, true));
        }
    }

    private static void addOne(Map<String, Job> jobs, Job job) {
        Job existing = jobs.putIfAbsent(job.label(), job);
        if (existing != null && !existing.asset().equals(job.asset())) {
            // The cache key is derived from the label alone, so two assets that
            // share a basename would silently share one artifact. Nothing in the
            // vanilla corpus collides today; say so loudly if that changes.
            System.out.printf("prewarm: asset name collision on '%s': %s vs %s%n",
                    job.label(), existing.asset(), job.asset());
        }
    }

    /**
     * Adds the shaders named by {@code assets/<ns>/post_effect/*.json}.
     *
     * <p>These are the one part of the shader corpus the pipeline census cannot
     * see. Vanilla does not declare post effects as {@code RenderPipeline}
     * constants; {@code PostChain} reads the JSON at runtime and builds a pipeline
     * per pass with {@code RenderPipeline.builder(baseSnippet)}
     * {@code .withVertexShader(..).withFragmentShader(..)}, with no shader defines
     * at all. The census enumerates fields of {@code RenderPipelines}, so the blur,
     * invert, spider, creeper and outline passes never appear, and the runtime
     * later asks for a program that was never compiled.
     *
     * <p>Nothing else needs to change for them: the runtime keys artifacts on the
     * shader id plus defines, which is exactly what the JSON supplies, so a plain
     * compile of each referenced asset is enough for the lookup to hit.
     *
     * <p>Parsed with a regex rather than a JSON library. The prewarm compiles
     * against LWJGL only, and the two keys being read are unambiguous in the
     * format vanilla emits.
     *
     * @return the number of distinct shader assets added
     */
    private int addPostEffectJobs(Map<String, Job> jobs) {
        java.util.regex.Pattern ref = java.util.regex.Pattern
                .compile("\"(?:vertex_shader|fragment_shader)\"\\s*:\\s*\"([^\"]+)\"");
        int before = jobs.size();
        Path root;
        try {
            // The whole jar is walked: post effects may live in any namespace, and
            // the set is small enough that a full scan costs nothing.
            try (var fs = FileSystems.newFileSystem(jarPath)) {
                root = fs.getPath("assets");
                if (!Files.exists(root)) return 0;
                List<Path> found = new ArrayList<>();
                try (var walk = Files.walk(root)) {
                    walk.filter(p -> {
                        String s = p.toString().replace('\\', '/');
                        return s.contains("/post_effect/") && s.endsWith(".json");
                    }).forEach(found::add);
                }
                for (Path p : found) {
                    String json;
                    try (InputStream in = Files.newInputStream(p)) {
                        json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    } catch (IOException e) {
                        System.out.printf("prewarm: could not read %s: %s%n", p, e.getMessage());
                        continue;
                    }
                    java.util.regex.Matcher m = ref.matcher(json);
                    while (m.find()) {
                        // The key name is part of the match, so the stage comes
                        // from the JSON field itself rather than from position.
                        addJob(jobs, m.group(1), m.group().startsWith("\"vertex_shader\""),
                                List.of());
                    }
                }
            }
        } catch (IOException e) {
            System.out.printf("prewarm: post_effect scan failed: %s%n", e.getMessage());
            return 0;
        }
        return jobs.size() - before;
    }

    private String cacheFile(Job job, ShaderCompiler.Backend backend) {
        // CACHE_FORMAT participates in the key: bumping it must invalidate old
        // artifacts, which is the whole reason it exists.
        //
        // Deliberately NOT keyed on the pack. The runtime recomputes this hash to
        // find the artifact ({@code PackProgramLoader.artifactStem}) and it has no
        // idea which pack produced the files — a shipped jar carries exactly one.
        // Adding the pack name here would make every lookup miss. Cross-pack reuse
        // is prevented at the task level instead: {@code prewarmPack} clears its
        // output directory first, because two packs using one output tree otherwise
        // share artifacts under identical entry names (measured: Bliss reported "81
        // cached" of 123 and silently inherited Complementary's shaders).
        return backend.name().toLowerCase() + "/"
                + sha(job.label() + "|" + job.defines() + "|v" + CACHE_FORMAT) + ".bin";
    }

    private static String sha(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static void main(String[] args) throws Exception {
        java.util.List<String> rest = new java.util.ArrayList<>(Arrays.asList(args));
        String backendArg = takeOption(rest, "--backend");
        String packArg = takeOption(rest, "--pack");
        String outArg = takeOption(rest, "--out");
        String threadsArg = takeOption(rest, "--threads");
        String transpilerArg = takeOption(rest, "--transpiler");
        boolean metallib = rest.remove("--metallib");
        boolean dump = rest.remove("--dump");
        boolean diagnose = rest.remove("--diagnose");
        if (rest.remove("--verbose")) verbose = true;

        if (dump) {
            PipelineCensus.dump();
            return;
        }

        ShaderCompiler.Backend backend = backendArg == null
                ? ShaderCompiler.Backend.MSL
                : ShaderCompiler.Backend.valueOf(backendArg.toUpperCase(java.util.Locale.ROOT));
        int threads = threadsArg != null
                ? Integer.parseInt(threadsArg)
                : Runtime.getRuntime().availableProcessors();

        if (packArg != null) {
            // A pack directory, not a jar. The census does not apply — a pack
            // declares none of the RenderPipeline constants — so the jobs come from
            // the pack's own entry points.
            Path out = Path.of(outArg != null ? outArg : "build/prewarm");
            PackSource pack = PackSource.of(Path.of(packArg));
            // Identity is the default because it is the control: a stage that
            // compiles under Identity but not under Standard means the rewrite is
            // at fault, which is a far narrower question than "why does this fail".
            PackTranspiler transpiler = "standard".equalsIgnoreCase(transpilerArg)
                    ? new PackTranspiler.Standard()
                    : new PackTranspiler.Identity();
            System.out.printf("prewarm: %s, transpiler=%s, backend=%s%n",
                    pack.describe(), transpiler.name(), backend);
            if (diagnose) {
                // Localises a failure to one stage per entry instead of writing
                // artifacts. Exits non-zero when anything is blocked, so it works
                // as a check as well as a report.
                System.exit(PackDiagnostics.report(pack, null, transpiler));
            }
            new Prewarm(pack, out, threads).run(backend, metallib, transpiler);
            return;
        }

        // Vanilla: a positional jar path is still accepted, since the Gradle task
        // and any existing script pass it that way.
        Path jar = Path.of(outArg != null ? rest.getFirst() : (rest.isEmpty()
                ? "build/mc-client.jar" : rest.getFirst()));
        Path out = Path.of(outArg != null ? outArg : "build/prewarm");
        new Prewarm(jar, out, threads).run(backend, metallib);
    }

    /** Removes {@code --name value} from the list and returns the value. */
    private static String takeOption(java.util.List<String> args, String name) {
        int i = args.indexOf(name);
        if (i < 0 || i + 1 >= args.size()) return null;
        String value = args.get(i + 1);
        args.remove(i + 1);
        args.remove(i);
        return value;
    }
}

