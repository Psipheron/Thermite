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

    /** Whether the executor is drawing a submitted item, and which one. */
    private static volatile boolean inItem;
    private static volatile String itemContext = "";
    private static volatile float[] itemPose = new float[16];
    private static final float[] itemModelView = new float[16];
    private static volatile boolean ITEM_DUMPED;
    private static volatile boolean ITEM_LOGGED;
    private static volatile int itemSubmits;
    private static volatile long itemPoseNanos;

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

    /**
     * The window in which {@code ItemFeatureRenderer} draws one submitted item.
     *
     * <p>The arm reaches the capture inside {@code renderHandsWithItems}, but the held item does
     * not: {@code submitItem} stores a {@code SubmitNodeStorage.ItemSubmit} and the executor
     * builds and draws the geometry later, with the hand window already closed. The submit says
     * what it is - {@code displayContext()} is {@code FIRST_PERSON_LEFT_HAND} or
     * {@code FIRST_PERSON_RIGHT_HAND} for a held item - and it carries the pose vanilla places it
     * with. Both are read here, around the executor's own {@code ItemRenderer.renderItem} call,
     * so the batches created in between are known to be the held item's and can be given the
     * transform the game meant them to have.
     */
    public static void beginItem(net.minecraft.world.item.ItemDisplayContext context,
                                 com.mojang.blaze3d.vertex.PoseStack poseStack) {
        inItem = context == net.minecraft.world.item.ItemDisplayContext.FIRST_PERSON_LEFT_HAND
                || context == net.minecraft.world.item.ItemDisplayContext.FIRST_PERSON_RIGHT_HAND;
        if (!inItem) {
            return;
        }
        itemContext = context.name();
        itemPose = matrix(poseStack.last().pose());
        com.mojang.blaze3d.systems.RenderSystem.getModelViewMatrix().get(itemModelView);
        itemPoseNanos = System.nanoTime();
        itemSubmits++;
        describeSubmit();
    }

    public static void endItem() {
        inItem = false;
    }

    public static boolean inItem() {
        return inItem;
    }

    /** The display context of the item being drawn, e.g. {@code FIRST_PERSON_RIGHT_HAND}. */
    public static String itemContext() {
        return itemContext;
    }

    /** The submit's own pose, column-major: the placement vanilla gives the held item. */
    public static float[] itemPose() {
        return itemPose;
    }

    /** {@code ModelViewMat} as it stands while the submit is being drawn, column-major. */
    public static float[] itemModelView() {
        return itemModelView;
    }

    /**
     * The model view a held item has to be drawn with: the frame's own, with the submit's pose
     * multiplied in.
     *
     * <p>The arm's vertices arrive with their pose applied - the model submitter bakes it - but
     * the item's do not: `ItemRenderer` writes the quads in model space and vanilla places them
     * with the pose the executor set on its PoseStack. Drawn with the frame's model view alone a
     * wind charge filled a quarter of the window, which is a one-block model at unit scale an
     * arm's length from the eye. This is the missing factor.
     *
     * <p>Stale poses are refused: a frame that has not submitted an item for a second (a screen,
     * a third-person camera) falls back to the frame's own matrix rather than drawing the hand
     * with someone else's placement.
     */
    public static float[] itemModelView(float[] drawModelView) {
        if (itemPoseNanos == 0 || System.nanoTime() - itemPoseNanos > 1_000_000_000L) {
            return drawModelView;
        }
        return multiply(drawModelView, itemPose);
    }

    /** Column-major 4x4 product, {@code a * b}. */
    private static float[] multiply(float[] a, float[] b) {
        float[] out = new float[16];
        for (int column = 0; column < 4; column++) {
            for (int row = 0; row < 4; row++) {
                float sum = 0;
                for (int k = 0; k < 4; k++) {
                    sum += a[k * 4 + row] * b[column * 4 + k];
                }
                out[column * 4 + row] = sum;
            }
        }
        return out;
    }

    /** Column-major copy of a JOML matrix. */
    private static float[] matrix(org.joml.Matrix4f m) {
        float[] out = new float[16];
        m.get(out);
        return out;
    }

    /** Logs the first held-item submit, once: its pose and the model view beside it. */
    private static void describeSubmit() {
        if (ITEM_LOGGED) {
            return;
        }
        ITEM_LOGGED = true;
        LOG.info("Thermite: held item submit — {} #{}, pose {}, model view at the submit {}",
                itemContext, itemSubmits, java.util.Arrays.toString(itemPose),
                java.util.Arrays.toString(itemModelView));
    }

    /** Logs the first batch that looks like the held item, once, with both matrices. */
    public static void describeItem(String renderType, float[] drawModelView,
                                    float[] firstVertex) {
        if (ITEM_DUMPED) {
            return;
        }
        ITEM_DUMPED = true;
        LOG.info("Thermite: held item batch — {} of {}, last submit {}, model view at the draw {}, "
                        + "first vertex {}",
                itemContext, renderType, java.util.Arrays.toString(itemPose),
                java.util.Arrays.toString(drawModelView),
                java.util.Arrays.toString(firstVertex));
    }

    /** Counts batches taken while the hand was drawing, for the progress line. */
    public static void tookBatch() {
        handBatches++;
    }

    public static int handBatches() {
        return handBatches;
    }
}
