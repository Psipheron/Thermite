package dev.thermite.mixin;

import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.MouseButtonInfo;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Opens the two mouse callbacks the game keeps private.
 *
 * <p>GLFW delivers the pointer through {@code glfwSetCursorPosCallback} and
 * {@code glfwSetMouseButtonCallback}, and the game's handlers for those are the private
 * {@code onMove} and {@code onButton}. A window that is not GLFW's cannot make GLFW deliver
 * anything, so the events have to be handed to the same methods - and to be handed to them
 * they have to be reachable.
 */
@Mixin(MouseHandler.class)
public interface MouseHandlerAccessor {

    /** {@code MouseHandler.onMove(long, double, double)}: a cursor position, in screen points. */
    @Invoker("onMove")
    void thermite$onMove(long window, double x, double y);

    /**
     * {@code MouseHandler.onButton(long, MouseButtonInfo, int)}: a button edge.
     *
     * @param action {@code GLFW_PRESS} (1) or {@code GLFW_RELEASE} (0)
     */
    @Invoker("onButton")
    void thermite$onButton(long window, MouseButtonInfo info, int action);
}
