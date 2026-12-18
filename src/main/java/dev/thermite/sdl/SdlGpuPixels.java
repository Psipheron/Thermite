package dev.thermite.sdl;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * CPU-side helpers for looking at tightly packed RGBA8 pixel data.
 *
 * <p>The point of these is evidence. "N frames presented" is not proof that
 * anything was rasterized (a hidden window still hands out swapchain images),
 * but a colour histogram is: a scene that drew a cube on a clear colour has
 * more than one colour in it, and a flat fill does not. Both the in-game demos
 * and the offscreen readback test use this to say something checkable about
 * what the GPU actually produced.
 *
 * <p>Everything here assumes 8-bit RGBA, four bytes per pixel, rows packed with
 * no padding, first pixel at the top-left — which is what
 * {@link SdlGpuOffscreenTarget#renderToRgba} produces.
 */
public final class SdlGpuPixels {

    private SdlGpuPixels() {}

    /**
     * Returns the distinct RGB triples found in {@code rgba}, as
     * {@code 0xRRGGBB} ints, ignoring alpha. The result keeps discovery order
     * (first colour seen first), so a log line is stable run to run.
     *
     * <p>Strides across the buffer instead of testing every pixel: enough to
     * tell a real scene from a flat fill without spending milliseconds sorting
     * a megabyte. {@code maxSamples} is a budget, not a guarantee — small
     * buffers are scanned densely.
     *
     * @param rgba       pixel data, RGBA8, tightly packed
     * @param byteCount  how many bytes of {@code rgba} are valid
     * @param maxSamples how many pixels to look at, at most
     */
    public static int[] distinctRgb(MemorySegment rgba, long byteCount, int maxSamples) {
        if (byteCount < 4 || maxSamples <= 0) {
            return new int[0];
        }
        // Step in whole pixels (4 bytes) so the samples stay aligned.
        long stride = Math.max(4L, (byteCount / maxSamples) & ~3L);
        java.util.LinkedHashSet<Integer> seen = new java.util.LinkedHashSet<>();
        for (long i = 0; i + 3 < byteCount; i += stride) {
            int r = rgba.get(ValueLayout.JAVA_BYTE, i) & 0xff;
            int g = rgba.get(ValueLayout.JAVA_BYTE, i + 1) & 0xff;
            int b = rgba.get(ValueLayout.JAVA_BYTE, i + 2) & 0xff;
            seen.add((r << 16) | (g << 8) | b);
        }
        int[] out = new int[seen.size()];
        int n = 0;
        for (int rgb : seen) {
            out[n++] = rgb;
        }
        return out;
    }

    /**
     * True when the sample contains a colour other than the first one seen —
     * i.e. the buffer is not a single flat fill. This is the weakest useful
     * assertion about a rendered frame; callers that know their scene should
     * assert on the specific colours instead.
     */
    public static boolean isNotFlat(int[] colours) {
        return colours.length >= 2;
    }

    /**
     * The distinct RGB triples inside one rectangle of a larger RGBA8 image.
     *
     * <p>Exists because a whole-frame histogram cannot answer "is our overlay
     * in the right place": a screenshot of the game contains the whole world,
     * so a rectangle is the only sample that can fail for the reason under
     * test. Out-of-bounds parts of the rectangle are clipped; a rectangle
     * entirely outside the image yields no colours.
     *
     * @param rgba       pixel data of the whole image, RGBA8, rows tightly packed
     * @param imageWidth row length in pixels of the whole image
     * @param imageHeight number of rows in the whole image
     * @param maxSamples sample budget; the rectangle is subsampled when bigger
     */
    public static int[] distinctRgbInRect(MemorySegment rgba,
                                          int imageWidth, int imageHeight,
                                          int x, int y, int rectWidth, int rectHeight,
                                          int maxSamples) {
        if (imageWidth <= 0 || imageHeight <= 0 || rectWidth <= 0 || rectHeight <= 0
                || maxSamples <= 0) {
            return new int[0];
        }
        int x0 = Math.max(0, x);
        int y0 = Math.max(0, y);
        int x1 = Math.min(imageWidth, x + rectWidth);
        int y1 = Math.min(imageHeight, y + rectHeight);
        if (x1 <= x0 || y1 <= y0) {
            return new int[0];
        }
        long pixels = (long) (x1 - x0) * (y1 - y0);
        long step = Math.max(1L, pixels / maxSamples);

        java.util.LinkedHashSet<Integer> seen = new java.util.LinkedHashSet<>();
        long visits = 0;
        for (int py = y0; py < y1; py++) {
            long rowStart = (long) py * imageWidth;
            for (int px = x0; px < x1; px++) {
                if (visits++ % step != 0) {
                    continue;
                }
                long off = (rowStart + px) * 4;
                int r = rgba.get(ValueLayout.JAVA_BYTE, off) & 0xff;
                int g = rgba.get(ValueLayout.JAVA_BYTE, off + 1) & 0xff;
                int b = rgba.get(ValueLayout.JAVA_BYTE, off + 2) & 0xff;
                seen.add((r << 16) | (g << 8) | b);
            }
        }
        int[] out = new int[seen.size()];
        int n = 0;
        for (int rgb : seen) {
            out[n++] = rgb;
        }
        return out;
    }

    /**
     * True when some sampled colour is within {@code tolerance} per channel of
     * {@code rgb}. Used to look for a known colour in a frame that has been
     * through a display pipeline, where an exact match is too strict.
     */
    public static boolean containsNear(int[] colours, int rgb, int tolerance) {
        int wantR = (rgb >> 16) & 0xff;
        int wantG = (rgb >> 8) & 0xff;
        int wantB = rgb & 0xff;
        for (int colour : colours) {
            if (Math.abs(((colour >> 16) & 0xff) - wantR) <= tolerance
                    && Math.abs(((colour >> 8) & 0xff) - wantG) <= tolerance
                    && Math.abs((colour & 0xff) - wantB) <= tolerance) {
                return true;
            }
        }
        return false;
    }

    /** Renders up to {@code limit} colours as {@code #RRGGBB} hex for a log
     * line, appending an ellipsis when there are more.
     */
    public static String describe(int[] colours, int limit) {
        StringBuilder sb = new StringBuilder();
        int shown = Math.min(colours.length, limit);
        for (int i = 0; i < shown; i++) {
            if (i > 0) sb.append(", ");
            sb.append(String.format("#%06X", colours[i]));
        }
        if (colours.length > shown) {
            sb.append(", …");
        }
        return sb.toString();
    }
}
