package dev.thermite;

/**
 * Keeps the numbers the game itself puts into its {@code LightmapInfo} block.
 *
 * <p>1.21.11 does not build the lightmap on the CPU any more. It fills a std140
 * block — ambient light, sky factor, block factor, night vision, darkness, world
 * darkening, brightness, and two colours — and renders {@code core/lightmap} into a
 * 16×16 texture with it. Those numbers are the whole difference between a world lit
 * the way vanilla lights it and a world lit at one brightness for the frame, and
 * recomputing them means re-deriving half of {@code LightTexture.updateLightTexture}
 * (option values, mob-effect blends, environment attributes, dimension ambient
 * light) — a re-derivation that would be wrong in a way nobody could see until the
 * light was wrong.
 *
 * <p>So they are read instead. {@link dev.thermite.mixin.Std140BuilderMixin} records
 * every {@code putFloat}/{@code putVec3} made while
 * {@code LightTexture.updateLightTexture} is running, which is exactly the
 * {@code LightmapInfo} block and nothing else: seven floats, then the sky-light
 * colour, then the ambient colour. Recording stops by itself at thirteen values, so
 * a method that returns early cannot leave the recorder running into some other
 * uniform.
 */
public final class LightmapCapture {

    /** Seven floats and two vec3s: the whole block. */
    private static final int VALUES = 13;

    /**
     * One block being recorded. The deadline is what keeps a recording honest: the
     * game's own update returns early when the lightmap is not dirty, and a recorder
     * left armed would happily collect the next thirteen floats some other pass writes.
     */
    private static final class Recording {
        final float[] values = new float[VALUES];
        final long deadline = System.nanoTime() + 2_000_000L;
        int count;
    }

    /** The block being recorded, or null when not recording. */
    private static final ThreadLocal<Recording> RECORDING = new ThreadLocal<>();

    /** Whether a {@code putVec3(Vector3fc)} is running, so its three floats are not counted twice. */
    private static final ThreadLocal<Boolean> IN_VEC3 = ThreadLocal.withInitial(() -> false);

    private static volatile float[] latest;

    private LightmapCapture() {}

    /** Called at the head of {@code LightTexture.updateLightTexture}. */
    public static void begin() {
        RECORDING.set(new Recording());
        IN_VEC3.set(false);
    }

    /** Called at the tail, so a recording that filled up does not linger. */
    public static void end() {
        RECORDING.remove();
        IN_VEC3.set(false);
    }

    /** One {@code Std140Builder.putFloat} inside the lightmap update. */
    public static void putFloat(float value) {
        record(value);
    }

    /** One {@code Std140Builder.putVec3} inside the lightmap update. */
    public static void putVec3(float x, float y, float z) {
        record(x);
        record(y);
        record(z);
    }

    /** Marks that the {@code Vector3fc} overload is running, so its inner floats are skipped. */
    public static void enterVec3() {
        IN_VEC3.set(true);
    }

    public static void exitVec3() {
        IN_VEC3.set(false);
    }

    /** Whether the {@code (float, float, float)} overload should be ignored. */
    public static boolean inVec3() {
        return Boolean.TRUE.equals(IN_VEC3.get());
    }

    private static void record(float value) {
        Recording recording = RECORDING.get();
        if (recording == null) {
            return;
        }
        if (System.nanoTime() > recording.deadline) {
            // The block is filled in one burst; anything later is another pass's
            // uniform and must not be mistaken for the lightmap.
            RECORDING.remove();
            return;
        }
        recording.values[recording.count++] = value;
        if (recording.count == VALUES) {
            latest = recording.values;
            RECORDING.remove();
        }
    }

    /**
     * The last complete block, or null before the game has built one. Layout, in
     * order: ambient light factor, sky factor, block factor, night vision factor,
     * darkness scale, world darkening, brightness, sky-light colour (3), ambient
     * colour (3).
     */
    static float[] latest() {
        return latest;
    }
}
