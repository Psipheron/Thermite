package dev.thermite.prewarm;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Vanilla shaders, read from the Minecraft client jar.
 *
 * <p>This is the behaviour {@link Prewarm} had inline before the
 * {@link ShaderSource} seam existed, moved without changes: an asset is a
 * shader id whose {@code .vsh}/{@code .fsh} lives under
 * {@code assets/minecraft/shaders/}, and includes are the flat
 * {@code include/} directory, registered under both its bare name and a
 * {@code minecraft:}-prefixed one.
 *
 * <p>The jar is opened once at construction rather than per read. The original
 * code opened a new {@code FileSystem} for every asset, which is correct but
 * wasteful: prewarm compiles ~200 stages per run.
 */
final class JarSource implements ShaderSource {

    private final Path jar;
    private final FileSystem fs;
    private final Map<String, String> includes;

    JarSource(Path jar) throws IOException {
        this.jar = jar;
        this.fs = FileSystems.newFileSystem(jar);
        this.includes = readIncludes();
    }

    @Override
    public String load(String asset, boolean vertex) throws IOException {
        String p = asset.startsWith("minecraft:") ? asset.substring("minecraft:".length()) : asset;
        String entry = "assets/minecraft/shaders/" + p + (vertex ? ".vsh" : ".fsh");
        Path f = fs.getPath(entry);
        try (InputStream in = Files.newInputStream(f)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            throw new IOException("shader asset missing: " + entry);
        }
    }

    @Override
    public Map<String, String> includes() {
        return includes;
    }

    @Override
    public String describe() {
        return "jar:" + jar.getFileName();
    }

    private Map<String, String> readIncludes() throws IOException {
        Map<String, String> out = new HashMap<>();
        Path dir = fs.getPath("assets/minecraft/shaders/include");
        if (!Files.exists(dir)) return out;
        try (var stream = Files.list(dir)) {
            for (Path p : stream.toList()) {
                String name = p.getFileName().toString();
                out.put(name, Files.readString(p));
                out.put("minecraft:" + name, out.get(name));
            }
        }
        return out;
    }
}
