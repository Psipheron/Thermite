package dev.thermite;

import com.mojang.blaze3d.vertex.MeshData;

import net.minecraft.client.renderer.rendertype.RenderType;

import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Counts what else a frame draws, and with which shaders, before any of it is
 * implemented.
 *
 * <p>{@code RenderType.draw(MeshData)} is the one funnel every batched draw goes
 * through: chunk sections, entities, block entities, particles, weather, text, and
 * the GUI. Every one of those is a {@code RenderPipeline} with its own vertex
 * format, shaders and blend state, and "draw the rest of the frame" is only
 * tractable if it is done in the order the shaders allow — so the first step is to
 * list them: for each render type, how many batches and vertices per second, which
 * vertex/fragment shader pair, and which vertex format.
 *
 * <p>This is a probe, not a renderer: it reads the mesh's counts and the pipeline's
 * identifiers and draws nothing. It runs only when
 * {@code -Dthermite.renderTypeCensus=true} ({@code -PthermiteRenderTypeCensus}).
 *
 * <p>What the numbers are used for: a render type whose shader is
 * {@code core/entity} (or {@code core/particle}, {@code rendertype_text}) and whose
 * format is the packed block-style layout can go through the same bridge the
 * terrain path uses; anything with a different format or a shader that needs
 * per-draw uniforms the SDL_GPU push budget cannot afford has to be handled
 * separately, and knowing which is which beforehand is the difference between one
 * increment and five.
 */
public final class RenderTypeCensus {

    static final String ENABLE_PROPERTY = "thermite.renderTypeCensus";

    private static final Map<Key, Stat> STATS = new ConcurrentHashMap<>();
    private static long reportedAtNanos = System.nanoTime();
    private static int ticks;

    /** How often to report, in client ticks. Ticks stop when the game is paused. */
    private static final int REPORT_EVERY_TICKS = 100;

    private RenderTypeCensus() {}

    static boolean enabled() {
        return Boolean.parseBoolean(System.getProperty(ENABLE_PROPERTY, "false"));
    }

    /**
     * One render type's shaders, pipeline and format: what has to be implemented to
     * draw it. Keyed by pipeline rather than by texture, because the same pipeline
     * with another texture needs no new code.
     */
    private record Key(String renderType, String pipeline, String vertexShader,
                       String fragmentShader, String format) {}

    /**
     * The short name of a render type: {@code RenderType.toString} carries the whole
     * render setup — layering, texture bindings, lambdas — which is several hundred
     * characters per line and hides the numbers behind it.
     */
    private static String shortName(RenderType type) {
        String text = String.valueOf(type);
        int cut = text.indexOf(":RenderSetup");
        if (cut > 0) {
            text = text.substring(0, cut);
        }
        return text.replace("RenderType[", "");
    }

    private static final class Stat {
        final AtomicLong batches = new AtomicLong();
        final AtomicLong vertices = new AtomicLong();
        final AtomicLong indices = new AtomicLong();

        void add(MeshData mesh) {
            batches.incrementAndGet();
            vertices.addAndGet(mesh.drawState().vertexCount());
            indices.addAndGet(mesh.drawState().indexCount());
        }
    }

    /** Called from the mixin at the head of {@code RenderType.draw}. */
    public static void record(RenderType type, MeshData mesh) {
        if (!enabled() || type == null || mesh == null) {
            return;
        }
        try {
            var pipeline = type.pipeline();
            Key key = new Key(shortName(type),
                    pipeline == null ? "?" : pipeline.getLocation().toString(),
                    pipeline == null ? "?" : pipeline.getVertexShader().toString(),
                    pipeline == null ? "?" : pipeline.getFragmentShader().toString(),
                    type.format() == null ? "?" : type.format().toString());
            STATS.computeIfAbsent(key, k -> new Stat()).add(mesh);
        } catch (Throwable ignored) {
            // A census that throws would break the frame it is measuring.
        }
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
        if (entries.isEmpty()) {
            log.info("Thermite: render type census — nothing drawn in the last {} s",
                    Math.round(seconds));
            return;
        }
        entries.sort(Comparator.comparingLong(
                (Map.Entry<Key, Stat> e) -> e.getValue().vertices.get()).reversed());
        long totalBatches = 0;
        long totalVertices = 0;
        for (Map.Entry<Key, Stat> entry : entries) {
            totalBatches += entry.getValue().batches.get();
            totalVertices += entry.getValue().vertices.get();
        }
        log.info("Thermite: render type census — {} render types, {} batches/s, {} "
                        + "vertices/s over {} s", entries.size(),
                Math.round(totalBatches / seconds), Math.round(totalVertices / seconds),
                String.format("%.1f", seconds));
        for (Map.Entry<Key, Stat> entry : entries) {
            Stat stat = entry.getValue();
            Key key = entry.getKey();
            log.info("Thermite:   {}/s vertices, {}/s batches — {} [{}; {} -> {}] {}",
                    Math.round(stat.vertices.get() / seconds),
                    Math.round(stat.batches.get() / seconds), key.renderType(),
                    key.pipeline(), key.vertexShader(), key.fragmentShader(), key.format());
        }
    }
}
