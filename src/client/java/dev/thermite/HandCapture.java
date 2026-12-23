package dev.thermite;

/**
 * Whether the game is inside {@code ItemInHandRenderer.renderHandsWithItems}, i.e. drawing the
 * held item and the arm.
 *
 * <p>The hand is not a different render type or a different program: it is the same entity funnel
 * as every mob, drawn with a pose of its own. What makes it different is *when* vanilla draws it -
 * after the whole level, the clouds, the weather and the particles, and against a depth buffer it
 * has just cleared - so the backend has to be able to tell its batches from the world's and draw
 * them last. This flag is that distinction, set from a mixin at the head and tail of the method
 * that draws them.
 */
public final class HandCapture {

    private static volatile boolean inHand;
    private static volatile int handBatches;
    private static volatile int calls;

    private HandCapture() {}

    public static void begin() {
        inHand = true;
        calls++;
    }

    /** How many times the game entered the hand renderer at all. */
    public static int calls() {
        return calls;
    }

    public static void end() {
        inHand = false;
    }

    public static boolean inHand() {
        return inHand;
    }

    /** Counts batches taken while the hand was drawing, for the progress line. */
    public static void tookBatch() {
        handBatches++;
    }

    public static int handBatches() {
        return handBatches;
    }
}
