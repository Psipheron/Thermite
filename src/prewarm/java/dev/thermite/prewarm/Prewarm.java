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
     */
    public static final int CACHE_FORMAT = 13;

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

    private final Path mcJar;
    private final Path outputDir;
    private final int threads;

    public Prewarm(Path mcJar, Path outputDir, int threads) {
        this.mcJar = mcJar;
        this.outputDir = outputDir;
        this.threads = threads;
    }

    public Stats run(ShaderCompiler.Backend backend, boolean buildMetallib) throws Exception {
        List<PipelineCensus.Program> pipelines = PipelineCensus.enumerate();

        // Distinct (asset, stage, defines) triples. Two pipelines sharing a shader
        // and defines share a compile; that is the whole point of keying on the
        // triple rather than on the pipeline name.
        Map<String, Job> jobs = new LinkedHashMap<>();
        for (PipelineCensus.Program p : pipelines) {
            addJob(jobs, p.vertexShader(), true, p.defines());
            addJob(jobs, p.fragmentShader(), false, p.defines());
        }
        jobs.remove(""); // pipelines may omit a stage

        // Post-effect shaders are not RenderPipeline constants: vanilla builds
        // them at runtime in PostChain from the JSON in assets/<ns>/post_effect/.
        // The census therefore never sees them, and without this pass the blur,
        // invert, spider and outline effects compile to nothing and have to be
        // skipped at draw time.
        int postEffects = addPostEffectJobs(jobs);

        Map<String, String> includes = loadIncludes();
        Files.createDirectories(outputDir);

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<long[]>> futures = new ArrayList<>();
        List<String> failures = Collections.synchronizedList(new ArrayList<>());
        MetalToolchain metal = buildMetallib && MetalToolchain.isAvailable()
                ? new MetalToolchain(outputDir.resolve(".metal-work")) : null;

        long wallStart = System.nanoTime();
        for (Job job : jobs.values()) {
            futures.add(pool.submit(() -> compileJob(job, includes, backend, metal, failures)));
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
        }
        return new Stats(pipelines.size(), jobs.size(), cached, compiled,
                failures.size(), glsl, cross, metalMs);
    }

    private long[] compileJob(Job job, Map<String, String> includes,
                              ShaderCompiler.Backend backend, MetalToolchain metal,
                              List<String> failures) {
        Path out = outputDir.resolve(cacheFile(job, backend));
        // The sidecars are part of the cache, not decoration: a stale pair is what
        // you get when the sidecar format changes, and reusing the shader while
        // reading a sidecar of a different vintage corrupts the uniform block
        // silently. Check all three files, not just the shader.
        if (Files.exists(out)
                && Files.exists(out.resolveSibling(out.getFileName() + ".layoutbin"))) {
            return new long[]{0, 0, 0, 1};
        }
        try {
            GlslPrep.Result prepped = new GlslPrep(includes)
                    .transform(loadAsset(job.asset(), job.vertex()), 450, job.vertex());
            // The Y-negated variant is produced after transform() so the uniform
            // block merge has already run: the flip only adds a wrapper around the
            // entry point, and the sidecar must describe the same merged block as
            // the unflipped artifact or the runtime would read the wrong offsets.
            String glsl = job.flipY() ? GlslPrep.flipClipY(prepped.source()) : prepped.source();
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
                return new long[]{result.glslNanos() / 1_000_000, result.crossNanos() / 1_000_000,
                        metalMs, 0};
            }
        } catch (Exception e) {
            failures.add(job.label() + ": " + e.getMessage());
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
            try (var fs = FileSystems.newFileSystem(mcJar)) {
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

    /**
     * RenderPipeline stores shader ids without a stage suffix, e.g.
     * {@code minecraft:core/terrain}; the jar entry is
     * {@code assets/minecraft/shaders/core/terrain.vsh}.
     */
    private String loadAsset(String path, boolean vertex) throws IOException {
        String p = path.startsWith("minecraft:") ? path.substring("minecraft:".length()) : path;
        String entry = "assets/minecraft/shaders/" + p + (vertex ? ".vsh" : ".fsh");
        try (var fs = FileSystems.newFileSystem(mcJar)) {
            Path f = fs.getPath(entry);
            try (InputStream in = Files.newInputStream(f)) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (NoSuchFileException e) {
            throw new IOException("shader asset missing: " + entry);
        }
    }

    private Map<String, String> loadIncludes() throws IOException {
        Map<String, String> out = new HashMap<>();
        try (var fs = FileSystems.newFileSystem(mcJar)) {
            Path dir = fs.getPath("assets/minecraft/shaders/include");
            if (!Files.exists(dir)) return out;
            try (var stream = Files.list(dir)) {
                for (Path p : stream.toList()) {
                    String name = p.getFileName().toString();
                    out.put(name, Files.readString(p));
                    out.put("minecraft:" + name, out.get(name));
                }
            }
        }
        return out;
    }

    public static void main(String[] args) throws Exception {
        Path jar = Path.of(args.length > 0 ? args[0] : "build/mc-client.jar");
        Path out = Path.of(args.length > 1 ? args[1] : "build/prewarm");
        int threads = args.length > 2 ? Integer.parseInt(args[2]) : Runtime.getRuntime().availableProcessors();
        boolean metallib = args.length > 3 && args[3].equals("--metallib");
        boolean dump = Arrays.asList(args).contains("--dump");

        if (dump) {
            PipelineCensus.dump();
            return;
        }

        new Prewarm(jar, out, threads).run(ShaderCompiler.Backend.MSL, metallib);
    }
}
