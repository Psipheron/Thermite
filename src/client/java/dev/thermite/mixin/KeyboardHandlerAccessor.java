package dev.thermite.mixin;

import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.input.KeyEvent;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Opens {@code KeyboardHandler.keyPress}, the game's own key callback.
 *
 * <p>It is what GLFW's key callback calls, and it is where a key is turned into a
 * {@code KeyMapping.set} - which is the only thing movement and binds read. Polling cannot
 * replace it: {@code KeyboardInput} asks {@code KeyMapping.isDown}, a field, and only an event
 * sets that field.
 */
@Mixin(KeyboardHandler.class)
public interface KeyboardHandlerAccessor {

    /**
     * {@code KeyboardHandler.keyPress(long window, int action, KeyEvent event)}.
     *
     * @param action {@code GLFW_PRESS} (1) or {@code GLFW_RELEASE} (0)
     */
    @Invoker("keyPress")
    void thermite$keyPress(long window, int action, KeyEvent event);
}
