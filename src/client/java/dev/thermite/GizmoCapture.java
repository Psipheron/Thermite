package dev.thermite;

import java.util.ArrayList;
import java.util.List;

/**
 * The gizmo lines and points the game emits, in world coordinates.
 *
 * <p>Hitboxes do not reach {@code RenderType.draw} in a form this backend can use. The batch
 * capture sees them - 10148 vertices of {@code Position, Color, Normal, LineWidth} - but with no
 * index buffer at all and a stride that does not match the declared 23-byte format: read at that
 * stride the second position comes out as {@code (3147776, -440473963420645850000, 6.5e9)}. Drawn
 * as quads that is the fan of coloured polygons an F3+B frame has been showing.
 *
 * <p>The data behind them is plain and public: {@code DrawableGizmoPrimitives.addLine(Vec3, Vec3,
 * int, float)} is called once per box edge, with the two ends and a packed colour. So the boxes
 * are read from there and drawn by {@link GizmoLayer}, which is a shorter road than the mesh and
 * says less about the game's internals.
 *
 * <p>One instance of the primitives is built per frame, so the constructor clears the capture and
 * every {@code addLine} appends to it; the frame draws what the last one collected.
 */
public final class GizmoCapture {

    /**
     * One line segment in world coordinates.
     *
     * @param x1     start, world
     * @param colour packed ARGB as the gizmo carries it
     * @param width  vanilla's line width, in pixels
     */
    public record Segment(double x1, double y1, double z1, double x2, double y2, double z2,
                          int colour, float width) {}

    private static final List<Segment> SEGMENTS = new ArrayList<>();
    private static volatile List<Segment> latest = List.of();
    private static volatile int frames;

    private GizmoCapture() {}

    /** Called when a frame's gizmo primitives are created: the previous frame's are history. */
    public static void begin() {
        synchronized (SEGMENTS) {
            if (!SEGMENTS.isEmpty()) {
                latest = List.copyOf(SEGMENTS);
                SEGMENTS.clear();
                frames++;
            }
        }
    }

    /** One hitbox edge, as the game hands it over. */
    public static void line(double x1, double y1, double z1, double x2, double y2, double z2,
                            int colour, float width) {
        synchronized (SEGMENTS) {
            if (SEGMENTS.size() < 20000) {
                SEGMENTS.add(new Segment(x1, y1, z1, x2, y2, z2, colour, width));
            }
        }
    }

    public static List<Segment> segments() {
        return latest;
    }

    public static int frames() {
        return frames;
    }

    /** What the last frame collected, for the progress line. */
    public static String describe() {
        List<Segment> segments = latest;
        if (segments.isEmpty()) {
            return "no gizmo lines";
        }
        Segment first = segments.get(0);
        return String.format("%d lines x%d frames, first (%.2f, %.2f, %.2f)-(%.2f, %.2f, %.2f) "
                        + "colour %08x width %.2f", segments.size(), frames,
                first.x1(), first.y1(), first.z1(), first.x2(), first.y2(), first.z2(),
                first.colour(), first.width());
    }
}
