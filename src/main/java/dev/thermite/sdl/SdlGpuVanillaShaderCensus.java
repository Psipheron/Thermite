package dev.thermite.sdl;

import dev.thermite.glsl.GlslPrep;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Compiles every vanilla shader pair through the real pipeline and reports what
 * happens.
 *
 * <p>This is the shader pipeline's first contact with shaders it was not written
 * for. {@link SdlGpuGlslPipelineTest} proves the pipeline works on the cube's
 * GLSL; this census takes Minecraft's own {@code assets/minecraft/shaders} out of
 * the client jar, prepares each vertex/fragment pair with {@link GlslPrep}, and
 * compiles both stages — shaderc to SPIR-V, SDL_shadercross to MSL, then Metal's
 * own compiler through {@code SDL_CreateGPUShader}. A shader that survives all
 * of that is one the renderer could actually bind.
 *
 * <p><b>Why a census rather than one shader.</b> "It compiles terrain.vsh" is a
 * weak claim with 40 other pairs in the jar, and the failures are the useful
 * part: each one is a construct the preparation pass does not handle, named
 * specifically. The test fails unless every pair compiles, or is on the
 * allowlist below with a reason.
 *
 * <p>Needs the Minecraft client jar (it is in Loom's cache after any client
 * build) and both shader libraries. Run with
 * {@code ./gradlew runVanillaShaderCensus}; override the jar with
 * {@code -Dthermite.mcJar=/path/to/minecraft-client.jar}.
 */
public final class SdlGpuVanillaShaderCensus {

    /** Where the client jar lands after Loom has prepared a client. */
    private static final Path DEFAULT_JAR = Path.of(System.getProperty("user.home"),
            ".gradle", "caches", "fabric-loom", "1.21.11", "minecraft-client-only.jar");

    /**
     * Pairs that are expected to fail, with the reason. Empty means the whole
     * corpus is expected to compile; adding an entry is a decision, not a
     * formality — it is a shader the renderer cannot use yet.
     */
    private static final Map<String, String> ALLOWED_FAILURES = Map.of();

    /**
     * The define sets vanilla compiles each source with, as far as they are
     * known. A pair with no entry is compiled once, with no defines.
     *
     * <p>Two reasons this is a list rather than one map per shader. Some shaders
     * cannot compile without a define at all: {@code rendertype_end_portal.fsh}
     * indexes its colour array with {@code PORTAL_LAYERS} outside any
     * {@code #ifdef}, and vanilla passes 15 for the end portal and 16 for the
     * end gateway — the same source, two programs. Others use their defines
     * inside {@code #ifdef} and still compile bare, but the branch vanilla
     * actually ships would then be untested; so each conditional shader is
     * compiled both ways (or, for {@code entity}, with every flag on at once).
     *
     * <p>This is not every combination vanilla uses — {@code entity}'s four
     * independent flags make sixteen programs, and the census compiles two. The
     * claim it supports is "every source, and every conditional branch, compiles",
     * not "every program in {@code RenderPipelines} compiles".
     */
    private static final Map<String, List<Map<String, String>>> PIPELINE_VARIANTS = Map.of(
            "core/rendertype_end_portal", List.of(
                    Map.of("PORTAL_LAYERS", "15"),
                    Map.of("PORTAL_LAYERS", "16")),
            "core/terrain", List.of(Map.of(), Map.of("ALPHA_CUTOUT", "1")),
            "core/block", List.of(Map.of(), Map.of("ALPHA_CUTOUT", "1")),
            "core/entity", List.of(Map.of(), Map.of(
                    "APPLY_TEXTURE_MATRIX", "1",
                    "EMISSIVE", "1",
                    "NO_CARDINAL_LIGHTING", "1",
                    "PER_FACE_LIGHTING", "1")));

    private SdlGpuVanillaShaderCensus() {}

    public static void main(String[] args) throws Throwable {
        Path jar = Path.of(System.getProperty("thermite.mcJar", DEFAULT_JAR.toString()));
        if (!Files.isReadable(jar)) {
            throw new IllegalStateException(
                    "Minecraft client jar not found at " + jar + "; pass "
                            + "-Dthermite.mcJar=/path/to/minecraft-client.jar");
        }
        if (!(boolean) SDL_Init.invokeExact(SDL_INIT_VIDEO)) {
            throw SdlNative.fail("SDL_Init",
                    "VIDEO=0x" + Integer.toHexString(SDL_INIT_VIDEO));
        }
        try {
            run(jar);
        } finally {
            SDL_Quit.invokeExact();
        }
    }

    private static void run(Path jar) throws Throwable {
        Corpus corpus = Corpus.read(jar);
        System.out.println("[Census] " + corpus.pairs.size() + " shader pairs and "
                + corpus.includes.size() + " includes from " + jar);

        try (SdlGpuDevice device = SdlGpuDevice.create();
             SdlGpuShaderCompiler compiler = SdlGpuShaderCompiler.create()) {
            List<String> failures = new ArrayList<>();
            int compiled = 0;
            int skipped = 0;
            int programs = 0;
            for (Map.Entry<String, Pair> entry : corpus.pairs.entrySet()) {
                String name = entry.getKey();
                Pair pair = entry.getValue();
                GlslPrep.Prepared prepared;
                try {
                    prepared = GlslPrep.prepare(pair.vertex, pair.fragment, corpus.includes);
                } catch (RuntimeException e) {
                    failures.add(name + ": prepare: " + e.getMessage());
                    continue;
                }
                List<Map<String, String>> variants =
                        PIPELINE_VARIANTS.getOrDefault(name, List.of(Map.of()));
                List<String> pairFailures = new ArrayList<>();
                for (Map<String, String> defines : variants) {
                    programs++;
                    try {
                        String detail = compilePair(device, compiler, name, prepared, defines);
                        System.out.printf("[Census] ok   %-46s %-34s %s%n", name,
                                variants.size() > 1 ? formatDefines(defines) : "", detail);
                    } catch (Throwable t) {
                        pairFailures.add(name + " " + formatDefines(defines) + ": "
                                + firstLine(t.getMessage()));
                    }
                }
                if (pairFailures.isEmpty()) {
                    if (ALLOWED_FAILURES.containsKey(name)) {
                        // The allowlist is a list of things that do not work. One
                        // that starts working is a stale claim, not a pass.
                        failures.add(name + ": allowlisted as expected to fail, but compiled"
                                + " — remove the entry");
                    } else {
                        compiled++;
                    }
                } else if (ALLOWED_FAILURES.containsKey(name)) {
                    System.out.printf("[Census] skip %-46s %s%n", name,
                            ALLOWED_FAILURES.get(name));
                    skipped++;
                } else {
                    failures.addAll(pairFailures);
                }
            }

            System.out.println("[Census] " + compiled + " of " + corpus.pairs.size()
                    + " pairs (" + programs + " programs, counting define variants) compiled"
                    + " through GLSL -> SPIR-V -> MSL -> SDL_GPUShader"
                    + (skipped == 0 ? "" : ", " + skipped + " allowlisted"));
            if (!failures.isEmpty()) {
                for (String failure : failures) {
                    System.out.println("[Census] FAILED " + failure);
                }
                throw new IllegalStateException(failures.size() + " of " + corpus.pairs.size()
                        + " pairs failed to compile; see the list above");
            }
            System.out.println("[Census] PASSED — every prepared pair compiled in every "
                    + "known define variant" + (skipped == 0 ? ""
                    : "; " + skipped + " allowlisted pairs still fail"));
        }
    }

    /**
     * Compiles both stages and creates the device shaders, which is the check
     * that matters: SDL_shadercross's MSL output goes through Metal's own
     * compiler, so a shader constructed here is one Metal accepted.
     */
    private static String compilePair(SdlGpuDevice device, SdlGpuShaderCompiler compiler,
                                      String name, GlslPrep.Prepared prepared,
                                      Map<String, String> defines) throws Throwable {
        SdlGpuShaderCompiler.Compiled vertex = compiler.compileGlsl(
                name + ".vsh", prepared.vertex(), SdlGpuShaderCompiler.STAGE_VERTEX, "main",
                defines);
        SdlGpuShaderCompiler.Compiled fragment = compiler.compileGlsl(
                name + ".fsh", prepared.fragment(), SdlGpuShaderCompiler.STAGE_FRAGMENT, "main",
                defines);

        SdlGpuShader vs = compiler.createShader(device, vertex);
        try {
            SdlGpuShader fs = compiler.createShader(device, fragment);
            fs.close();
        } finally {
            vs.close();
        }

        return "v=" + vertex.spirvBytes() + "B f=" + fragment.spirvBytes() + "B"
                + " blocks v" + prepared.vertexStage().uniformBlocks().size()
                + "/f" + prepared.fragmentStage().uniformBlocks().size()
                + " samplers v" + prepared.vertexStage().samplers().size()
                + "/f" + prepared.fragmentStage().samplers().size()
                + " varyings " + prepared.varyings().size();
    }

    private static String formatDefines(Map<String, String> defines) {
        if (defines.isEmpty()) {
            return "(no defines)";
        }
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> e : new java.util.TreeMap<>(defines).entrySet()) {
            if (out.length() > 0) {
                out.append(' ');
            }
            out.append(e.getKey()).append('=').append(e.getValue());
        }
        return out.toString();
    }

    private static String firstLine(String message) {
        if (message == null) return "(no message)";
        int nl = message.indexOf('\n');
        return nl < 0 ? message : message.substring(0, nl);
    }

    /** A vertex/fragment source pair. */
    private record Pair(String vertex, String fragment) {}

    /** The shaders and includes read out of the jar, plus the pairs derived from them. */
    private record Corpus(Map<String, String> includes, Map<String, Pair> pairs) {

        static Corpus read(Path jar) throws IOException {
            Map<String, String> includes = new TreeMap<>();
            Map<String, String> vertex = new TreeMap<>();
            Map<String, String> fragment = new TreeMap<>();
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String path = entry.getName();
                    if (!path.startsWith("assets/minecraft/shaders/") || entry.isDirectory()) {
                        continue;
                    }
                    if (!path.endsWith(".vsh") && !path.endsWith(".fsh")
                            && !path.endsWith(".glsl")) {
                        continue;
                    }
                    String body = readEntry(zip, entry);
                    String relative = path.substring("assets/minecraft/shaders/".length());
                    if (relative.startsWith("include/")) {
                        includes.put(relative.substring("include/".length()), body);
                    } else if (relative.endsWith(".vsh")) {
                        vertex.put(strip(relative, ".vsh"), body);
                    } else if (relative.endsWith(".fsh")) {
                        fragment.put(strip(relative, ".fsh"), body);
                    }
                }
            }
            Map<String, Pair> pairs = new LinkedHashMap<>();
            vertex.keySet().stream().sorted(Comparator.naturalOrder()).forEach(name -> {
                String frag = fragment.get(name);
                if (frag != null) {
                    pairs.put(name, new Pair(vertex.get(name), frag));
                }
            });
            return new Corpus(Map.copyOf(includes), Map.copyOf(pairs));
        }

        private static String readEntry(ZipFile zip, ZipEntry entry) throws IOException {
            try (InputStream in = zip.getInputStream(entry)) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }

        private static String strip(String value, String suffix) {
            return value.endsWith(suffix)
                    ? value.substring(0, value.length() - suffix.length())
                    : value;
        }
    }
}
