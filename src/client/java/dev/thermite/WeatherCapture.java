package dev.thermite;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.MeshData;

import net.minecraft.client.renderer.rendertype.RenderType;

import java.nio.ByteBuffer;

/**
 * Keeps the last weather batch the game handed to the GPU, so the SDL_GPU window
 * can draw rain and snow itself.
 *
 * <p>Weather is not chunk-section geometry and never goes through
 * {@code RenderSection.upload}; it is a {@code RenderType} whose finished batch is
 * handed to {@code RenderType.draw} every frame — the same funnel
 * {@link RenderTypeCensus} counts. Measured in the rain it is also the largest
 * single item the terrain pass does not draw (958k vertices/s against 26k for
 * entities), and the cheapest: {@code core/particle} with
 * {@code Position, UV0, Color, UV2}, which is the block format without
 * {@code Normal}.
 *
 * <p><b>Why the model-view matrix is captured too.</b> Terrain is drawn with the
 * camera at the origin and the world position baked into the vertices. Weather is
 * not: vanilla translates the pose stack to the camera and lets
 * {@code ModelViewMat} place the quads, so the matrix that was current at the draw
 * <em>is</em> part of the geometry's meaning. Copying it here means the frame the
 * swapchain presents uses the same transform vanilla did.
 *
 * <p>The batch is valid only inside `draw`, so the vertices are copied. At the
 * measured rate that is about half a megabyte a frame.
 */
public final class WeatherCapture {

    /** Same switch as the renderer it feeds. */
    static final String ENABLE_PROPERTY = WholeViewWindow.ENABLE_PROPERTY;

    private static final java.util.Set<String> REPORTED = new java.util.HashSet<>();
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger("thermite");

    /** Largest batch copied, in bytes. A weather batch is a few hundred kilobytes. */
    private static final int MAX_BYTES = 8 * 1024 * 1024;

    /**
     * One frame's weather batch.
     *
     * @param vertices    packed vertices, in the layout's own format
     * @param vertexCount vertices in the batch
     * @param modelView   {@code ModelViewMat} at the draw, column-major
     * @param textureHint the render type's texture, for choosing rain or snow
     * @param nanos       when it was captured, so a stale batch can be dropped
     */
    public record Snapshot(byte[] vertices, int vertexCount, String mode, float[] modelView,
                           dev.thermite.sdl.SdlGpuVertexFormat.Layout layout,
                    String textureHint, long nanos) {

        boolean fresh() {
            return System.nanoTime() - nanos < 500_000_000L;
        }
    }

    private static volatile Snapshot latest;

    private WeatherCapture() {}

    static boolean enabled() {
        return Boolean.parseBoolean(System.getProperty(ENABLE_PROPERTY, "false"));
    }

    static Snapshot latest() {
        return latest;
    }

    /** Called from the {@code RenderType.draw} mixin for every batch. */
    public static void observe(RenderType type, MeshData mesh) {
        if (!enabled() || type == null || mesh == null) {
            return;
        }
        try {
            String text = String.valueOf(type);
            if (!text.startsWith("RenderType[weather") && !text.startsWith("weather")) {
                return;
            }
            ByteBuffer buffer = mesh.vertexBuffer();
            if (buffer == null) {
                return;
            }
            int length = buffer.remaining();
            if (length <= 0 || length > MAX_BYTES) {
                return;
            }
            byte[] vertices = new byte[length];
            buffer.duplicate().get(vertices);
            float[] modelView = new float[16];
            var matrix = RenderSystem.getModelViewMatrix();
            matrix.get(modelView);
            // What the game actually wrote, in the game's own words. The layout this capture
            // unpacks is the block format without Normal at 28 bytes; if the weather format
            // differs by so much as one byte per vertex, every position read past the first
            // is a fraction of the one before and the quads fan out from the middle of the
            // screen - which is what the rain looked like.
            if (REPORTED.add("format " + mesh.drawState().format())) {
                LOG.info("Thermite: weather {} vertices, {} indices, vertexFormat {}, layout {}",
                        mesh.drawState().vertexCount(), mesh.drawState().indexCount(),
                        mesh.drawState().format(),
                        MinecraftVertexFormats.layout(mesh.drawState().format()).describe());
            }
            // The layout comes from the format the game wrote, not from an assumption about
            // it: a format one byte different per vertex reads every position after the first
            // from the wrong place, and the quads fan out from the middle of the screen.
            var layout = MinecraftVertexFormats.layout(mesh.drawState().format());
            latest = new Snapshot(vertices, mesh.drawState().vertexCount(),
                    String.valueOf(mesh.drawState().mode()), modelView, layout, textureHint(text),
                    System.nanoTime());
        } catch (Throwable ignored) {
            // The capture must never break the frame it is observing.
        }
    }

    /** {@code "rain"} or {@code "snow"}, from the texture the render type draws with. */
    private static String textureHint(String renderTypeText) {
        if (renderTypeText.contains("snow")) {
            return "snow";
        }
        return "rain";
    }
}
