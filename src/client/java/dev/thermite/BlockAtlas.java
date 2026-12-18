package dev.thermite;

import com.mojang.blaze3d.platform.NativeImage;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * The game's block atlas, as CPU-side RGBA bytes.
 *
 * <p>The stitched atlas only exists as a GPU texture — the source PNGs are
 * per-block — so getting its pixels back means asking the game to read its own
 * texture out. {@link TextureAtlas#dumpContents} does exactly that: it copies the
 * texture into a buffer and writes a PNG. This class calls it, waits for the file
 * (the copy is asynchronous), and reads the PNG back.
 *
 * <p>The returned bytes are RGBA in memory order, which is what
 * {@link dev.thermite.sdl.SdlGpuUpload#rgba8Texture} expects and what the
 * {@code R8G8B8A8_UNORM} SDL format means.
 */
final class BlockAtlas {

    /**
     * @param rgba    width × height × 4 bytes, row-major, top row first
     * @param sprite  the sprite used as a reference (block/redstone_block)
     * @param u0/v0/u1/v1 that sprite's atlas coordinates
     */
    record Snapshot(int width, int height, byte[] rgba,
                    String sprite, float u0, float v0, float u1, float v1) {

        /** RGBA at a texel, as 0..255 components. */
        int[] texel(int x, int y) {
            int i = (y * width + x) * 4;
            return new int[] {rgba[i] & 0xFF, rgba[i + 1] & 0xFF, rgba[i + 2] & 0xFF,
                    rgba[i + 3] & 0xFF};
        }

        /** Average colour of a block of texels, for comparisons that should not hinge on one. */
        int[] average(int x0, int y0, int x1, int y1) {
            long r = 0, g = 0, b = 0, a = 0;
            int n = 0;
            for (int y = Math.max(0, y0); y <= Math.min(height - 1, y1); y++) {
                for (int x = Math.max(0, x0); x <= Math.min(width - 1, x1); x++) {
                    int[] t = texel(x, y);
                    r += t[0];
                    g += t[1];
                    b += t[2];
                    a += t[3];
                    n++;
                }
            }
            return new int[] {(int) (r / n), (int) (g / n), (int) (b / n), (int) (a / n)};
        }
    }

    private static final String REFERENCE_SPRITE = "block/redstone_block";

    private static volatile Path pendingDir;
    private static volatile long pendingSinceNanos;

    private BlockAtlas() {}

    /**
     * Queues the dump and returns immediately.
     *
     * <p>{@link TextureAtlas#dumpContents} copies the texture on the GPU and writes
     * the PNG from a completion callback, so the file does not exist when it
     * returns — and blocking here would deadlock, because the callback needs the
     * render thread that is doing the waiting. Hence request/poll across ticks.
     */
    static void request(Minecraft client) throws Exception {
        var texture = client.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
        if (!(texture instanceof TextureAtlas atlas)) {
            throw new IllegalStateException("block atlas is "
                    + (texture == null ? "absent" : texture.getClass().getName()));
        }
        Path dir = Files.createTempDirectory("thermite-atlas");
        atlas.dumpContents(TextureAtlas.LOCATION_BLOCKS, dir);
        pendingDir = dir;
        pendingSinceNanos = System.nanoTime();
    }

    /** True once a dump has been requested. */
    static boolean requested() {
        return pendingDir != null;
    }

    /**
     * @return the captured atlas, or null while the dump is still in flight
     * @throws IllegalStateException if the dump has not produced a file in 20 s
     */
    static Snapshot poll(Minecraft client) {
        Path dir = pendingDir;
        if (dir == null) {
            return null;
        }
        try {
            Optional<Path> png = firstPng(dir);
            if (png.isEmpty()) {
                if (System.nanoTime() - pendingSinceNanos > 20_000_000_000L) {
                    pendingDir = null;
                    throw new IllegalStateException("atlas dump produced no PNG in " + dir);
                }
                return null;
            }
            Snapshot snapshot = read(client, png.get());
            pendingDir = null;
            return snapshot;
        } catch (IllegalStateException e) {
            pendingDir = null;
            throw e;
        } catch (Exception e) {
            pendingDir = null;
            throw new IllegalStateException("atlas read failed: " + e, e);
        }
    }

    /**
     * @throws IllegalStateException if the atlas, the dump or the read fails
     */
    static Snapshot capture(Minecraft client) {
        try {
            request(client);
            long deadline = System.nanoTime() + 20_000_000_000L;
            Snapshot snapshot;
            while (true) {
                snapshot = poll(client);
                if (snapshot != null) {
                    return snapshot;
                }
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException("atlas dump did not complete");
                }
                Thread.sleep(50);
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("atlas capture failed: " + e, e);
        }
    }

    private static Snapshot read(Minecraft client, Path png) throws Exception {
        try {
            var texture = client.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
            if (!(texture instanceof TextureAtlas atlas)) {
                throw new IllegalStateException("block atlas is "
                        + (texture == null ? "absent" : texture.getClass().getName()));
            }
            NativeImage image = NativeImage.read(Files.newInputStream(png));
            try {
                int width = image.getWidth();
                int height = image.getHeight();
                byte[] rgba = new byte[width * height * 4];
                for (int y = 0; y < height; y++) {
                    for (int x = 0; x < width; x++) {
                        // NativeImage.getPixel packs ARGB: red in bits 16..23, blue in
                        // 0..7. The first version assumed ABGR and turned the atlas's
                        // red redstone block blue; the reference-sprite check caught
                        // it, which is why that check compares *hues* and not just two
                        // sources that could be wrong together.
                        int packed = image.getPixel(x, y);
                        int i = (y * width + x) * 4;
                        rgba[i] = (byte) ((packed >> 16) & 0xFF);
                        rgba[i + 1] = (byte) ((packed >> 8) & 0xFF);
                        rgba[i + 2] = (byte) (packed & 0xFF);
                        rgba[i + 3] = (byte) ((packed >> 24) & 0xFF);
                    }
                }
                TextureAtlasSprite sprite = atlas.getSprite(
                        Identifier.withDefaultNamespace(REFERENCE_SPRITE));
                if (sprite == null) {
                    throw new IllegalStateException("no sprite " + REFERENCE_SPRITE);
                }
                return new Snapshot(width, height, rgba, REFERENCE_SPRITE,
                        sprite.getU0(), sprite.getV0(), sprite.getU1(), sprite.getV1());
            } finally {
                image.close();
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("atlas capture failed: " + e, e);
        }
    }

    /**
     * Average colour of a sprite in its own PNG, straight out of the resource pack.
     *
     * <p>This is the reference the atlas bytes are checked against: the same sprite
     * from two different sources, so a channel swap in either the dump or the
     * readback shows up as a mismatch. Redstone is chosen because it is strongly
     * red, which no R/B swap survives.
     */
    static int[] spriteOwnAverageColour(Minecraft client) {
        Identifier id = Identifier.fromNamespaceAndPath("minecraft",
                "textures/" + REFERENCE_SPRITE + ".png");
        Optional<net.minecraft.server.packs.resources.Resource> resource =
                client.getResourceManager().getResource(id);
        if (resource.isEmpty()) {
            throw new IllegalStateException("no resource " + id);
        }
        try (InputStream in = resource.get().open(); NativeImage image = NativeImage.read(in)) {
            long r = 0, g = 0, b = 0;
            int n = 0;
            for (int y = 0; y < image.getHeight(); y++) {
                for (int x = 0; x < image.getWidth(); x++) {
                    int packed = image.getPixel(x, y);
                    if (((packed >> 24) & 0xFF) < 128) {
                        continue;
                    }
                    r += (packed >> 16) & 0xFF;
                    g += (packed >> 8) & 0xFF;
                    b += packed & 0xFF;
                    n++;
                }
            }
            if (n == 0) {
                throw new IllegalStateException("sprite " + id + " is fully transparent");
            }
            return new int[] {(int) (r / n), (int) (g / n), (int) (b / n)};
        } catch (Exception e) {
            throw new IllegalStateException("reading " + id + " failed: " + e, e);
        }
    }

    /** The dumped PNG, if {@code dumpContents} has written it yet. */
    private static Optional<Path> firstPng(Path dir) throws Exception {
        try (Stream<Path> files = Files.list(dir)) {
            return files
                    .filter(path -> path.getFileName().toString().endsWith(".png"))
                    .filter(path -> {
                        try {
                            return Files.size(path) > 0;
                        } catch (Exception e) {
                            return false;
                        }
                    })
                    .min(Comparator.comparing(Path::toString));
        }
    }
}
