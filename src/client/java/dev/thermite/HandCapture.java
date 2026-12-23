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
    /** Every render type seen inside the hand window, with how often and what became of it. */
    private static final java.util.Map<String, Integer> SEEN =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>());
    private static volatile boolean dumped;
    private static volatile int pendingAtBegin;

    private HandCapture() {}

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger("thermite");

    public static void begin() {
        inHand = true;
        calls++;
        pendingAtBegin = dev.thermite.EntityCapture.handPendingSize();
        // Every hand render, against what was waiting when it started and what has been taken
        // so far. The window opens several times per presented frame, so a queue that one entry
        // fills and another empties is a thing only these numbers can show.
        if (calls % 200 == 0) {
            LOG.info("Thermite: hand window — entry #{} with {} waiting, {} taken so far",
                    calls, pendingAtBegin, handBatches);
        }
    }

    /** Notes one render type drawn while the hand was rendering, and what the capture did with it. */
    public static void note(String what) {
        SEEN.merge(what, 1, Integer::sum);
    }

    /** How many times the game entered the hand renderer at all. */
    public static int calls() {
        return calls;
    }

    public static void end() {
        inHand = false;
        if (!dumped && !SEEN.isEmpty()) {
            dumped = true;
            StringBuilder text = new StringBuilder();
            for (java.util.Map.Entry<String, Integer> entry : SEEN.entrySet()) {
                text.append(text.length() == 0 ? "" : "; ").append(entry.getValue()).append('x')
                        .append(' ').append(entry.getKey());
            }
            org.slf4j.LoggerFactory.getLogger("thermite").info(
                    "Thermite: hand window — {} queued at entry, render types: {}",
                    pendingAtBegin, text);
        }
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
