package dev.thermite.client.sodium;

import net.caffeinemc.mods.sodium.client.gl.device.CommandList;
import net.caffeinemc.mods.sodium.client.gl.device.DrawCommandList;
import net.caffeinemc.mods.sodium.client.gl.device.RenderDevice;
import net.caffeinemc.mods.sodium.client.gl.functions.DeviceFunctions;
import org.lwjgl.opengl.GLCapabilities;

/**
 * A {@code RenderDevice} with no GL behind it.
 *
 * <h2>Status: stub, not a backend</h2>
 *
 * <p>Every method exists so Sodium's own code paths type-check and can be
 * reached, and every method that would touch GL does nothing. Nothing is drawn
 * through this yet; it is the seam that makes the next step possible without
 * first solving chunk uploads.
 *
 * <p>Two decisions are baked in and worth naming:
 *
 * <ul>
 *   <li>{@link #getCapabilities()} returns {@code null}. That is honest — there
 *       is no GL context — and it is the value Sodium currently receives anyway
 *       under {@code GLFW_NO_API}, since {@code GL.getCapabilities()} is null
 *       there. Keeping it null means the failure mode does not change just
 *       because this class is installed, so an experiment comparing the two is
 *       measuring one variable.</li>
 *   <li>{@link #getDeviceFunctions()} cannot be constructed: Sodium's
 *       {@code DeviceFunctions} constructor runs
 *       {@code BufferStorageFunctions.pickBest(this)}, which dereferences
 *       {@code getCapabilities()} with no null check. Returning null is therefore
 *       deliberate, and any caller has to tolerate it. Fixing that is the job of
 *       the {@code GLRenderDevice} mixin described in {@link SodiumBridge}, not of
 *       inventing a fake capability table here.</li>
 * </ul>
 */
public final class SodiumRenderDevice implements RenderDevice {

    private static SodiumRenderDevice instance;

    private final CommandList commandList = new SodiumCommandList(this);
    private final DrawCommandList drawCommandList = new SodiumDrawCommandList();

    private boolean active;

    private SodiumRenderDevice() {}

    /**
     * The instance to install in place of {@code GLRenderDevice}.
     *
     * <p>Not installed automatically; see {@link SodiumBridge}. Holding it here
     * keeps the construction point single and lets a later mixin decide when.
     */
    public static synchronized SodiumRenderDevice get() {
        if (instance == null) instance = new SodiumRenderDevice();
        return instance;
    }

    @Override
    public CommandList createCommandList() {
        return commandList;
    }

    @Override
    public void makeActive() {
        active = true;
    }

    @Override
    public void makeInactive() {
        active = false;
    }

    /** True between {@link #makeActive()} and {@link #makeInactive()}. */
    public boolean isActive() {
        return active;
    }

    /**
     * Always null: there is no GL context to describe.
     *
     * @see SodiumBridge for why this is the value that decides whether Sodium
     *      can start at all
     */
    @Override
    public GLCapabilities getCapabilities() {
        return null;
    }

    /**
     * Always null: {@code DeviceFunctions}' constructor dereferences
     * {@code getCapabilities()}, so it cannot be built here. See the class
     * comment.
     */
    @Override
    public DeviceFunctions getDeviceFunctions() {
        return null;
    }

    @Override
    public int getSubTexelPrecisionBits() {
        // Irrelevant without GL; the values Sodium's chunk renderer uses are
        // 8 bits on every desktop GL driver. Reported so callers that shift by it
        // do not divide by zero.
        return 8;
    }
}
