package dev.thermite;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.DepthTestFunction;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.BufferBuilder;

import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;

import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Counts what the GUI draws, and with which shaders, before any of it is
 * implemented.
 *
 * <p>{@link RenderTypeCensus} counts {@code RenderType.draw}, and the GUI is not in
 * its list (claim 20): in 1.21.11 a screen collects render state, {@code GuiRenderer}
 * turns it into meshes, and each mesh becomes a {@code Draw} with its own
 * {@code RenderPipeline}, {@code TextureSetup}, scissor rectangle and index buffer.
 * So the funnel to count is {@code GuiRenderer.recordMesh}, which every mesh goes
 * through exactly once, immediately after it is built — and before anything else can
 * merge, sort or drop it.
 *
 * <p>The census records, per pipeline: vertex counts, how many draws, the vertex
 * format, the vertex/fragment shader pair, the depth and blend state, and which
 * textures are bound (by label and size, since a texture view has no name). It draws
 * nothing and changes nothing. It runs only when
 * {@code -Dthermite.guiCensus=true} ({@code -PthermiteGuiCensus}).
 *
 * <p>What the numbers decide: whether the HUD is one pass over one vertex format or
 * several over several. Measured in the world, it is five pipelines and three formats
 * — three of the pipelines share `core/position_tex_color` and differ only in blend,
 * and the vertex formats are 24, 28 and 16 bytes, none of them the terrain's 32 — so a
 * GUI pass needs its own layouts and one pipeline per blend state, not a reuse of the
 * section pass.
 */
public final class GuiCensus {

    static final String ENABLE_PROPERTY = "thermite.guiCensus";

    private static final Map<Key, Stat> STATS = new ConcurrentHashMap<>();
    private static long reportedAtNanos = System.nanoTime();
    private static final AtomicLong FRAMES = new AtomicLong();
    private static int ticks;

    /** How often to report, in client ticks. Ticks stop when the game is paused. */
    private static final int REPORT_EVERY_TICKS = 100;

    private GuiCensus() {}

    static boolean enabled() {
        return Boolean.parseBoolean(System.getProperty(ENABLE_PROPERTY, "false"));
    }

    /**
     * One pipeline as the GUI uses it: the same pipeline with another texture needs no
     * new code, so the texture's identity is described but not keyed on.
     */
    private record Key(String pipeline, String vertexShader, String fragmentShader,
                       String format, String mode, String blend, boolean noDepthTest,
                       boolean scissored) {}

    private static final class Stat {
        final AtomicLong meshes = new AtomicLong();
        final AtomicLong vertices = new AtomicLong();
        final AtomicLong textures = new AtomicLong();
        final Set<String> textureLabels = ConcurrentHashMap.newKeySet();
    }

    /**
     * Called from the mixin at the head of {@code GuiRenderer.recordMesh}, where the
     * builder still holds the geometry and the pipeline, texture setup and scissor
     * that will be used to draw it are all in hand.
     */
    public static void record(BufferBuilder builder, RenderPipeline pipeline,
                              TextureSetup textures, ScreenRectangle scissor) {
        if (!enabled() || pipeline == null) {
            return;
        }
        try {
            Key key = new Key(pipeline.getLocation().toString(),
                    pipeline.getVertexShader().toString(),
                    pipeline.getFragmentShader().toString(),
                    pipeline.getVertexFormat() == null ? "?" : pipeline.getVertexFormat().toString(),
                    pipeline.getVertexFormatMode() == null ? "?"
                            : pipeline.getVertexFormatMode().toString(),
                    pipeline.getBlendFunction().map(Object::toString).orElse("none"),
                    pipeline.getDepthTestFunction() == DepthTestFunction.NO_DEPTH_TEST,
                    scissor != null && !scissor.equals(ScreenRectangle.empty()));
            Stat stat = STATS.computeIfAbsent(key, k -> new Stat());
            stat.meshes.incrementAndGet();
            if (builder instanceof VertexCounter counter) {
                stat.vertices.addAndGet(counter.vertexCount());
            }
            for (GpuTextureView view : new GpuTextureView[] {texture(textures, 0),
                    texture(textures, 1), texture(textures, 2)}) {
                if (view == null) {
                    continue;
                }
                stat.textures.incrementAndGet();
                stat.textureLabels.add(describe(view));
            }
        } catch (Throwable ignored) {
            // A census that throws would break the frame it is measuring.
        }
    }

    /**
     * Called from the mixin at the head of {@code GuiRenderer.render}, once per GUI
     * frame. Draws per frame is the number a pass has to budget for; draws per second
     * only says how fast the game is running.
     */
    public static void frame() {
        if (enabled()) {
            FRAMES.incrementAndGet();
        }
    }

    private static GpuTextureView texture(TextureSetup setup, int index) {
        if (setup == null) {
            return null;
        }
        return switch (index) {
            case 0 -> setup.texure0();
            case 1 -> setup.texure1();
            case 2 -> setup.texure2();
            default -> null;
        };
    }

    /** A texture view as a name and a size: its label if the game set one. */
    private static String describe(GpuTextureView view) {
        var texture = view.texture();
        String label = texture == null ? null : texture.getLabel();
        return (label == null || label.isBlank() ? "unlabelled" : label) + " "
                + view.getWidth(0) + "x" + view.getHeight(0);
    }

    /** Called from a client tick: logs what was drawn since the last report. */
    public static void report(Logger log) {
        if (!enabled() || ++ticks % REPORT_EVERY_TICKS != 0) {
            return;
        }
        long now = System.nanoTime();
        double seconds = Math.max(1e-3, (now - reportedAtNanos) / 1e9);
        reportedAtNanos = now;
        List<Map.Entry<Key, Stat>> entries = new ArrayList<>(STATS.entrySet());
        STATS.clear();
        long frames = FRAMES.getAndSet(0);
        if (entries.isEmpty()) {
            log.info("Thermite: GUI census — nothing recorded in the last {} s",
                    Math.round(seconds));
            return;
        }
        entries.sort(Comparator.comparingLong(
                (Map.Entry<Key, Stat> e) -> e.getValue().vertices.get()).reversed());
        long totalMeshes = 0;
        long totalVertices = 0;
        for (Map.Entry<Key, Stat> entry : entries) {
            totalMeshes += entry.getValue().meshes.get();
            totalVertices += entry.getValue().vertices.get();
        }
        log.info("Thermite: GUI census — {} pipelines, {} GUI frames, {} draws/frame, "
                        + "{}/s draws, {}/s vertices over {} s",
                entries.size(), frames,
                String.format("%.1f", frames == 0 ? 0 : (double) totalMeshes / frames),
                Math.round(totalMeshes / seconds), Math.round(totalVertices / seconds),
                String.format("%.1f", seconds));
        for (Map.Entry<Key, Stat> entry : entries) {
            Stat stat = entry.getValue();
            Key key = entry.getKey();
            long meshes = stat.meshes.get();
            log.info("Thermite:   {} draws/frame, {} vertices/draw, {} textures/draw — "
                            + "{} [{} -> {}] {} {} blend={} noDepthTest={}{}",
                    String.format("%.1f", frames == 0 ? 0 : (double) meshes / frames),
                    meshes == 0 ? 0 : stat.vertices.get() / meshes,
                    meshes == 0 ? 0 : stat.textures.get() / meshes, key.pipeline(),
                    key.vertexShader(), key.fragmentShader(), key.format(), key.mode(),
                    key.blend(), key.noDepthTest(), key.scissored() ? " scissored" : "");
            log.info("Thermite:     textures: {}", String.join(", ", stat.textureLabels));
        }
    }
}
