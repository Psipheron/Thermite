package dev.thermite.client.bgfx;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Records the Sodium compatibility constraint so the skeleton is not built on an
 * assumption that is expensive to unwind.
 *
 * <h2>The problem</h2>
 *
 * <p>Sodium 0.8.x does not consume a graphics abstraction. It <em>is</em> an
 * OpenGL renderer, and its GL usage is not confined to leaf classes:
 *
 * <ul>
 *   <li>{@code RenderDevice.INSTANCE} is
 *       {@code public static final RenderDevice INSTANCE = new GLRenderDevice()},
 *       and {@code GLRenderDevice}'s constructor needs
 *       {@code org.lwjgl.opengl.GLCapabilities} — which only exists after
 *       {@code GL.createCapabilities()}, i.e. only with a live GL context.</li>
 *   <li>{@code RenderDevice#getCapabilities()} returns {@code GLCapabilities},
 *       so GL is in the <em>interface</em> and every implementor is GL-shaped.</li>
 *   <li>Chunk geometry is uploaded through {@code GlBufferArena} /
 *       {@code MappedStagingBuffer} ({@code glMapBufferRange} + fences).</li>
 *   <li>Batching goes through {@code GL32C.nglMultiDrawElementsBaseVertex}.</li>
 * </ul>
 *
 * <p>Under {@code GLFW_CLIENT_API=GLFW_NO_API} there is no GL context, so
 * {@code GL.createCapabilities()} returns {@code null} and Sodium cannot build
 * its render device. "Run on top of Sodium" and "no OpenGL context" are
 * mutually exclusive as currently written.
 *
 * <h2>The three ways out</h2>
 *
 * <ol>
 *   <li><b>Hidden GL context.</b> Keep a real but never-presented GL context,
 *       let vanilla and Sodium render into FBOs, present via bgfx. Smallest
 *       diff, Sodium unmodified — but the GL driver stays in the hot path. A
 *       compatibility shim, not a backend.</li>
 *   <li><b>Replace Sodium's GL layer.</b> Provide a {@code BgfxRenderDevice} in
 *       place of {@code GLRenderDevice}. Feasible because Sodium's chunk
 *       pipeline drives {@code CommandList} / {@code DrawCommandList} /
 *       {@code MultiDrawBatch}, which are Sodium's own interfaces rather than
 *       GL calls. Needs {@code GlBufferArena} reimplemented on
 *       {@code bgfx::update} and multi-draw on {@code bgfx::submitIndirect}.</li>
 *   <li><b>Skip Sodium.</b> Own chunk meshing against bgfx directly. Largest
 *       diff, no license entanglement.</li>
 * </ol>
 *
 * <p>Option 2 is the only one that satisfies both goals, and it carries a
 * licensing question: Sodium 0.8.15+ is PolyForm Shield 1.0.0, which restricts
 * competing use, and a fork is arguably competing.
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
            LOG.warn("no GL context: Sodium cannot construct its render device "
                    + "(RenderDevice.INSTANCE = new GLRenderDevice() needs GLCapabilities). "
                    + "strategy={} see Compat javadoc", sodiumStrategy);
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
