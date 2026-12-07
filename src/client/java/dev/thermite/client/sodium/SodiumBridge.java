package dev.thermite.client.sodium;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

/**
 * The only class in the mod that is safe to load when Sodium is absent.
 *
 * <h2>Why everything else in this package is unreachable without Sodium</h2>
 *
 * <p>{@link SodiumRenderDevice} names Sodium types in its signatures
 * ({@code RenderDevice}, {@code CommandList}, ...). On an install without Sodium
 * loading that class throws {@code NoClassDefFoundError}, so discovery,
 * reflection and the decision to install anything all live here, behind a check
 * that never references a Sodium type directly.
 *
 * <h2>The seam is not {@code RenderDevice.INSTANCE}</h2>
 *
 * <p>{@code RenderDevice.INSTANCE} is a {@code static final} assigned in
 * {@code <clinit>} to {@code new GLRenderDevice()}. That constructor does
 * <em>not</em> call GL — it builds {@code GlStateTracker}, the command lists and
 * {@code DeviceFunctions}. The failure is one level deeper and is a null
 * dereference, observed in-game:
 *
 * <pre>
 *   RenderDevice.&lt;clinit&gt; -> GLRenderDevice.&lt;init&gt; -> new DeviceFunctions(this)
 *     -> BufferStorageFunctions.pickBest(this) -> getCapabilities() -> GL.getCapabilities()
 *     -> null, then .getfield OpenGL44 -> NullPointerException
 * </pre>
 *
 * <p>Because that NPE escapes a static initialiser, {@code RenderDevice} is left
 * permanently unusable and every later access reports
 * {@code NoClassDefFoundError: Could not initialize class RenderDevice} — which is
 * what {@link #describeRenderDevice()} prints.
 *
 * <p>Substituting the device would not be enough anyway: Sodium's own
 * {@code MinecraftMixin} calls {@code GL32C.glFenceSync} directly from its
 * {@code postRender} injection, before any chunk draw, and under
 * {@code GLFW_NO_API} that aborts the JVM. See {@code Compat} for the measurement
 * and the options that follow from it. This class exists so the diagnostic is
 * one line in the log rather than a stack trace hunt.
 */
public final class SodiumBridge {
    private static final Logger LOG = LoggerFactory.getLogger("thermite/sodium");

    /** Sodium class names, kept as strings so this class has no hard reference. */
    private static final String RENDER_DEVICE =
            "net.caffeinemc.mods.sodium.client.gl.device.RenderDevice";

    /** Cached result of {@link #isPresent()}; null until first call. */
    private static Boolean present;

    private SodiumBridge() {}

    /**
     * True when Sodium's rendering classes are on the classpath.
     *
     * <p>Not {@code FabricLoader.isModLoaded}: the integration links against the
     * classes, so classpath presence is the property that actually matters. A dev
     * launch with Sodium only in {@code modRuntimeOnly} is present; a production
     * install without Sodium is not.
     */
    public static boolean isPresent() {
        if (present != null) return present;
        try {
            Class.forName(RENDER_DEVICE, false, SodiumBridge.class.getClassLoader());
            present = Boolean.TRUE;
        } catch (ClassNotFoundException | LinkageError e) {
            present = Boolean.FALSE;
        }
        return present;
    }

    /**
     * Reads {@code RenderDevice.INSTANCE} and reports what it is.
     *
     * <p>Reflective on purpose: naming {@code RenderDevice} here would make this
     * class fail to load on an install without Sodium, which is exactly the case
     * it has to tolerate.
     *
     * @return the instance's class name, or null when unavailable
     */
    public static String describeRenderDevice() {
        if (!isPresent()) return null;
        try {
            Class<?> rd = Class.forName(RENDER_DEVICE, true, SodiumBridge.class.getClassLoader());
            Field inst = rd.getField("INSTANCE");
            Object value = inst.get(null);
            String name = value == null ? "null" : value.getClass().getName();
            LOG.info("Sodium RenderDevice.INSTANCE = {} (final={})",
                    name, Modifier.isFinal(inst.getModifiers()));
            return name;
        } catch (ReflectiveOperationException | LinkageError e) {
            // LinkageError covers ExceptionInInitializerError: <clinit> constructs
            // GLRenderDevice, so a failure there surfaces here rather than as a
            // plain ClassNotFoundException.
            LOG.warn("could not read Sodium RenderDevice.INSTANCE: {}", e.toString());
            return null;
        }
    }

    /**
     * Reports whether {@code RenderDevice} can answer {@code getCapabilities()}.
     *
     * <p>That is the real gate on Sodium working at all: the answer feeds
     * {@code BufferStorageFunctions.pickBest}, which dereferences it without a
     * null check. Invoked through a {@link MethodHandle} because the receiver type
     * is {@code RenderDevice}, again to avoid a hard reference.
     *
     * @return true/false for the capability answer, or null when unavailable
     */
    public static Boolean capabilitiesUsable() {
        if (!isPresent()) return null;
        try {
            Class<?> rd = Class.forName(RENDER_DEVICE, true, SodiumBridge.class.getClassLoader());
            Object instance = rd.getField("INSTANCE").get(null);
            if (instance == null) return Boolean.FALSE;

            MethodHandle caps = MethodHandles.publicLookup().findVirtual(
                    rd, "getCapabilities",
                    MethodType.methodType(org.lwjgl.opengl.GLCapabilities.class));
            Object result = caps.invoke(instance);
            return result != null;
        } catch (Throwable t) {
            // Includes NoClassDefFoundError for GLCapabilities when the class is
            // not present on this classpath at all.
            LOG.warn("RenderDevice.getCapabilities() unusable: {}", t.toString());
            return Boolean.FALSE;
        }
    }

    /**
     * One-line summary for the startup log, so each run says which state it saw.
     *
     * @return e.g. {@code "sodium present, RenderDevice=GLRenderDevice, caps=null"}
     */
    public static String summary() {
        if (!isPresent()) return "sodium absent";
        return "sodium present, RenderDevice=" + describeRenderDevice()
                + ", caps=" + capabilitiesUsable();
    }
}
