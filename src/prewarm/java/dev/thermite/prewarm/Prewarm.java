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

    /** Bumped whenever the transform or binding layout changes; invalidates the cache. */
    public static final int CACHE_FORMAT = 1;

    public record Job(String label, String asset, boolean vertex, List<String> defines) {}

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
                prewarm: %d pipelines, %d stages (%d compiled, %d cached, %d failed)
                  glsl->spirv  %6d ms (sum)
                  spirv->target %5d ms (sum)
                  metal        %6d ms (sum)
                  wall         %6d ms on %d threads
                """, pipelines.size(), jobs.size(), compiled, cached, failures.size(),
                glsl, cross, metalMs, wall, threads);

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
        if (Files.exists(out)) {
            return new long[]{0, 0, 0, 1};
        }
        try {
            GlslPrep.Result prepped = new GlslPrep(includes)
                    .transform(loadAsset(job.asset(), job.vertex()), 450);
            try (ShaderCompiler compiler = new ShaderCompiler()) {
                ShaderCompiler.Output result = compiler.compile(
                        job.label(), prepped.source(), job.vertex(), job.defines(), backend, 20100);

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

    private static void addJob(Map<String, Job> jobs, String asset, boolean vertex, List<String> defines) {
        if (asset == null || asset.isBlank()) return;
        List<String> sorted = new ArrayList<>(defines);
        Collections.sort(sorted);
        String label = asset.substring(asset.lastIndexOf('/') + 1)
                + (sorted.isEmpty() ? "" : "_" + String.join("_", sorted))
                + (vertex ? ".v" : ".f");
        Job job = new Job(label, asset, vertex, sorted);
        jobs.putIfAbsent(label, job);
    }

    private String cacheFile(Job job, ShaderCompiler.Backend backend) {
        return backend.name().toLowerCase() + "/" + sha(job.label() + "|" + job.defines()) + ".bin";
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

        new Prewarm(jar, out, threads).run(ShaderCompiler.Backend.MSL, metallib);
    }
}
