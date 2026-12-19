package dev.thermite;

/**
 * Keeps the numbers the game puts into its {@code Fog} block.
 *
 * <p>1.21.11 does not hold the fog in a few static fields any more: it builds a
 * 64-byte block — a colour and six distances — and writes it into a buffer that
 * {@code renderLevel} takes as an argument. Working those numbers back out means
 * re-deriving {@code FogRenderer.setupFog}: the environment attributes for the
 * camera's position, the atmospheric, water, lava and powder-snow overrides, the
 * blindness and darkness effects, and the render distance scaling on top. Each of
 * those is a way to be subtly wrong while still looking like fog.
 *
 * <p>So they are read instead. {@link dev.thermite.mixin.FogRendererMixin} copies
 * the arguments of {@code FogRenderer.updateBuffer}, which are exactly the seven
 * values the block is filled from — the block's own writer takes them as
 * parameters, so there is nothing in between to get wrong.
 *
 * <p>The layout is vanilla's, in the order {@code updateBuffer} writes it:
 * {@code FogColor}, {@code FogEnvironmentalStart}, {@code FogEnvironmentalEnd},
 * {@code FogRenderDistanceStart}, {@code FogRenderDistanceEnd}, {@code FogSkyEnd},
 * {@code FogCloudsEnd}.
 */
public final class FogCapture {

    /** {@code FogColor} (4) and the six distances. */
    private static final int VALUES = 10;

    private static volatile float[] latest;

    private FogCapture() {}

    /** Called at the head of {@code FogRenderer.updateBuffer}, on the render thread. */
    public static void capture(org.joml.Vector4f colour, float environmentalStart,
            float environmentalEnd, float renderDistanceStart, float renderDistanceEnd,
            float skyEnd, float cloudEnd) {
        latest = new float[] {colour.x, colour.y, colour.z, colour.w,
                environmentalStart, environmentalEnd, renderDistanceStart, renderDistanceEnd,
                skyEnd, cloudEnd};
    }

    /** The last block the game wrote, or null before the first frame. */
    static float[] latest() {
        return latest;
    }

    /**
     * The block as one line, for the progress report: the colour then the six
     * distances in the order the shader reads them.
     */
    static String describe() {
        float[] fog = latest;
        if (fog == null) {
            return "not captured";
        }
        if (fog.length != VALUES) {
            return "malformed (" + fog.length + " values)";
        }
        return String.format("colour=(%.2f,%.2f,%.2f,%.2f) env=%.2f..%.2f distance=%.2f..%.2f "
                        + "sky=%.2f clouds=%.2f", fog[0], fog[1], fog[2], fog[3], fog[4],
                fog[5], fog[6], fog[7], fog[8], fog[9]);
    }
}
