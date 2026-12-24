package dev.thermite;

/**
 * Turns the game's rasterisation into bookkeeping.
 *
 * <p>Every draw the game issues - the world, the HUD, the hand, the shadow pass - and the present
 * that puts its frame on screen go through {@code GlCommandEncoder}. Each of those is a GL call
 * (or a hundred: a state setup, a bind, a {@code glDrawElements}), and once this renderer draws the
 * frame, none of them is looked at by anybody. This class is the switch that stops them being
 * issued at all, instead of being issued into a window nobody looks at.
 *
 * <p>What it does not stop, and what that means: clears, buffer writes and texture uploads are not
 * rasterisation and are left alone. The game still prepares a frame - it has to, because the frame
 * is what this renderer reads - so the cost that remains is the CPU-side preparation, the uniform
 * writes for blocks this renderer then ignores, and any texture the game decides is dirty. Those
 * are the next things to measure, in that order.
 */
public final class GlSuppression {

    /** {@code -Dthermite.noGlDraws=true}: the command encoder's draws and presents return early. */
    public static final String ENABLE_PROPERTY = "thermite.noGlDraws";

    private static volatile boolean enabled;
    private static long draws;
    private static long presents;
    private static boolean reported;

    private GlSuppression() {}

    /** Whether the GL draws are being dropped. Set before the first frame. */
    public static boolean enabled() {
        return enabled;
    }

    public static void enable(boolean on) {
        enabled = on;
    }

    /** Called by the mixin when it drops a draw; returns whether the command should be dropped. */
    public static boolean dropDraw() {
        if (!enabled) {
            return false;
        }
        draws++;
        return true;
    }

    /** Called by the mixin when it drops a present. */
    public static boolean dropPresent() {
        if (!enabled) {
            return false;
        }
        presents++;
        return true;
    }

    /** How many draw calls and presents have been dropped, for the progress line. */
    public static String describe() {
        if (!enabled) {
            return "GL draws issued";
        }
        return draws + " GL draws dropped, " + presents + " presents dropped";
    }

    /** Logged once, by the window, when the switch is on. */
    static void report(org.slf4j.Logger log) {
        if (!enabled || reported) {
            return;
        }
        reported = true;
        log.info("Thermite: GL rasterisation suppressed — the command encoder's draws and presents "
                + "return without issuing anything; clears, buffer writes and texture uploads "
                + "still run, and are the next thing to measure");
    }
}
