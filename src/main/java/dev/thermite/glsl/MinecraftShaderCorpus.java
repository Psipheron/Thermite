package dev.thermite.glsl;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Minecraft's shader assets, read out of the client jar.
 *
 * <p>Reading the jar keeps the tests honest about which GLSL they are claiming
 * to handle: it is the file the game loads, not a copy that might drift. The jar
 * is not part of the repository (it is Mojang's), which is why this is loaded at
 * run time from Loom's cache and overridable.
 *
 * <p>No Minecraft classes are referenced, so this belongs in the backend source
 * set alongside {@link GlslPrep}.
 */
public final class MinecraftShaderCorpus {

    /** Where the client jar lands after Loom has prepared a client. */
    private static final Path DEFAULT_JAR = Path.of(System.getProperty("user.home"),
            ".gradle", "caches", "fabric-loom", "1.21.11", "minecraft-client-only.jar");

    /** A vertex/fragment source pair, keyed by name without extension. */
    public record Pair(String vertex, String fragment) {}

    /**
     * @param includes include body by path as written after {@code minecraft:}
     *                 (e.g. {@code fog.glsl})
     * @param pairs    shader pairs by path without extension (e.g.
     *                 {@code core/terrain}), in name order
     * @param vertex   every vertex shader by path without extension, including the
     *                 ones that have no fragment shader of the same name
     * @param fragment every fragment shader, likewise
     */
    public record Corpus(Map<String, String> includes, Map<String, Pair> pairs,
                         Map<String, String> vertex, Map<String, String> fragment) {

        /**
         * One vertex shader by name, whether or not a fragment shader shares the
         * name. Vanilla pairs some stages across names — the lightmap is
         * {@code core/screenquad} + {@code core/lightmap} — so a corpus that only
         * knew pairs could not name them.
         */
        public String vertexOnly(String name) {
            return vertex.get(name);
        }

        /** One fragment shader by name; see {@link #vertexOnly}. */
        public String fragmentOnly(String name) {
            return fragment.get(name);
        }
    }

    private MinecraftShaderCorpus() {}

    /**
     * The jar to read: {@code -Dthermite.mcJar=…} if set, otherwise Loom's cache
     * for 1.21.11.
     *
     * @throws IllegalStateException if the jar is not readable, with the path and
     *                               the property that overrides it
     */
    public static Path locate() {
        Path jar = Path.of(System.getProperty("thermite.mcJar", DEFAULT_JAR.toString()));
        if (!Files.isReadable(jar)) {
            throw new IllegalStateException(
                    "Minecraft client jar not found at " + jar + "; pass "
                            + "-Dthermite.mcJar=/path/to/minecraft-client.jar");
        }
        return jar;
    }

    public static Corpus read(Path jar) throws IOException {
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
                if (!path.endsWith(".vsh") && !path.endsWith(".fsh") && !path.endsWith(".glsl")) {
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
        return new Corpus(Map.copyOf(includes), Map.copyOf(pairs), Map.copyOf(vertex),
                Map.copyOf(fragment));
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
