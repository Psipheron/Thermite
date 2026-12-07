package dev.thermite.client.bgfx;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Records the Sodium compatibility constraint, now with measurements rather than
 * the assumptions this class originally shipped with.
 *
 * <h2>What the original analysis got right</h2>
 *
 * <p>Sodium 0.8.12 does not consume a graphics abstraction. {@code RenderDevice}
 * is an interface whose very signature is GL-shaped —
 * {@code GLCapabilities getCapabilities()} — and its sole implementor is
 * {@code GLRenderDevice}. {@code RenderDevice.INSTANCE} is a
 * {@code static final} assigned in {@code <clinit>} to {@code new GLRenderDevice()}.
 *
 * <h2>What it got wrong, and what is actually true</h2>
 *
 * <p>The original note said the constructor "needs GLCapabilities". It does not:
 * {@code GLRenderDevice}'s constructor only builds {@code GlStateTracker}, the two
 * command-list objects and {@code DeviceFunctions}. The failure is one level
 * deeper and is a null dereference:
 *
 * <pre>
 *   RenderDevice.&lt;clinit&gt;
 *     GLRenderDevice.&lt;init&gt;
 *       new DeviceFunctions(this)
 *         BufferStorageFunctions.pickBest(this)
 *           device.getCapabilities()  ->  GL.getCapabilities()  ->  null
 *           .getfield OpenGL44        ->  NullPointerException
 * </pre>
 *
 * <p>That NPE escapes a static initialiser, so {@code RenderDevice} becomes
 * permanently unusable: every later access throws
 * {@code NoClassDefFoundError: Could not initialize class RenderDevice}. This was
 * observed in-game, not inferred.
 *
 * <h2>The finding that changes the plan</h2>
 *
 * <p>Replacing {@code RenderDevice} with a bgfx-backed implementation <em>cannot
 * work on its own</em>. Measured against Sodium 0.8.12:
 *
 * <ul>
 *   <li><b>27 classes call {@code org.lwjgl.opengl.GL*} directly</b>, bypassing
 *       {@code RenderDevice} entirely. These are not just leaf helpers:
 *       {@code GlProgram}, {@code GlShader} and every {@code GlUniform*} variant
 *       are a second, separate GL path for shader compilation and uniform
 *       binding — the chunk shaders never go through {@code CommandList}.</li>
 *   <li><b>Sodium patches Minecraft with its own mixin that calls GL directly.</b>
 *       {@code net.caffeinemc.mods.sodium.mixin.core.MinecraftMixin} invokes
 *       {@code GL32C.glFenceSync}, {@code glClientWaitSync} and {@code glDeleteSync}
 *       from its {@code postRender} injection. With Sodium loaded under
 *       {@code GLFW_NO_API} this is what actually aborts the JVM:
 *       <pre>
 *   FATAL ERROR in native method: No context is current ...
 *     at org.lwjgl.opengl.GL32C.glFenceSync(Native Method)
 *     at Minecraft.handler$bbj000$sodium$postRender(Minecraft.java:6175)
 *       </pre>
 *       A {@code RenderDevice} substitution is never reached, because this runs
 *       from Minecraft's own tick before any chunk draw.</li>
 * </ul>
 *
 * <p>So the realistic options narrow to:
 *
 * <ol>
 *   <li><b>Keep a hidden GL context.</b> Let Sodium do everything it does today,
 *       render into FBOs, and present through bgfx. Smallest diff and the only
 *       option that survives Sodium's direct GL calls unmodified. The GL driver
 *       stays in the hot path — a compatibility shim, not a backend.</li>
 *   <li><b>Fork or patch Sodium.</b> Possible under PolyForm Shield for private
 *       use, but the licence restricts distributing a modified Sodium, and 27
 *       classes plus a mixin is a large surface to keep in step across Sodium
 *       versions.</li>
 *   <li><b>Own chunk rendering.</b> No Sodium, no licence entanglement, largest
 *       diff.</li>
 * </ol>
 *
 * <p>Option 1 is the only one that is both achievable and keeps Sodium's
 * optimisations, which was the stated goal. The scaffold under
 * {@code dev.thermite.client.sodium} exists so that if option 2 is ever taken,
 * the interfaces are already expressed; it is not on the current path.
 */
public final class Compat {
    private static final Logger LOG = LoggerFactory.getLogger("thermite/compat");

    public enum SodiumStrategy {
        /** Nothing decided yet; default while the backend is a skeleton. */
        UNDECIDED,
        /** Keep a hidden GL context so Sodium runs unmodified. */
        HIDDEN_GL_CONTEXT,
        /** Swap GLRenderDevice for a bgfx-backed RenderDevice. */
        REPLACE_GL_LAYER,
        /** No Sodium; own chunk renderer. */
        SKIP_SODIUM
    }

    /**
     * Chosen from config so one jar can serve all three. Deliberately a mutable
     * static rather than a constant: the decision is not made yet, and baking it
     * in would hide that.
     */
    public static SodiumStrategy sodiumStrategy = SodiumStrategy.UNDECIDED;

    /** True when a GL context exists, which is a precondition for Sodium. */
    private static boolean glAvailable;

    private Compat() {}

    public static void recordGlAvailability(boolean glContextPresent) {
        glAvailable = glContextPresent;
        if (!glContextPresent) {
            LOG.warn("no GL context: Sodium's RenderDevice cannot initialise "
                    + "(DeviceFunctions -> BufferStorageFunctions.pickBest dereferences a null "
                    + "GLCapabilities), and Sodium's MinecraftMixin calls glFenceSync directly, "
                    + "which aborts the JVM. strategy={} see Compat javadoc", sodiumStrategy);
        }
    }

    public static boolean isGlAvailable() {
        return glAvailable;
    }

    /** Whether Sodium is expected to load given the current strategy. */
    public static boolean sodiumExpectedToLoad() {
        return switch (sodiumStrategy) {
            case HIDDEN_GL_CONTEXT -> true;
            case REPLACE_GL_LAYER, SKIP_SODIUM -> false;
            case UNDECIDED -> glAvailable;
        };
    }
}
