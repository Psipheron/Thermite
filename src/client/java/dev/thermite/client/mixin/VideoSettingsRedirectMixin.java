package dev.thermite.client.mixin;

import dev.thermite.client.gui.ThermiteVideoScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Opens {@link ThermiteVideoScreen} instead of vanilla's Video Settings.
 *
 * <h2>Why the seam is {@code Minecraft.setScreen}, not the screen's constructor</h2>
 *
 * <p>Substituting from inside {@code VideoSettingsScreen}'s constructor does not
 * work, for two reasons that are both fatal rather than cosmetic:
 *
 * <ul>
 *   <li>Its constructor takes {@code (Screen, Minecraft, Options)}. An injector
 *       whose callback signature disagrees with the target's is not applied at
 *       all, and with {@code "required": true} in the mixin config that is a
 *       crash at startup rather than a silent miss.</li>
 *   <li>Even with the right signature, cancelling at the constructor's tail cannot
 *       stop the caller. The one call site, {@code OptionsScreen.method_47624},
 *       does {@code mc.setScreen(supplier.get())}: the constructor runs, we swap
 *       the screen, and then that {@code setScreen} replaces it with the vanilla
 *       object — except that object was cancelled mid-construction, so its
 *       {@code layout} and {@code options} are null and {@code init} NPEs. The
 *       result is a crash or an empty screen, never our menu.</li>
 * </ul>
 *
 * <p>Intercepting the argument at {@code Minecraft.setScreen} avoids both. It sits
 * downstream of every construction path, so nothing can overwrite the swap
 * afterwards, and it needs no constructor signature at all. There is exactly one
 * vanilla route to Video Settings
 * ({@code OptionsScreen} → {@code setScreen(new VideoSettingsScreen(this, mc, options))}),
 * so this is the complete set of screens that can arrive here.
 *
 * <p>{@code @ModifyVariable} with {@code argsOnly} replaces the parameter before
 * the method body runs. That is deliberately not "cancel and call setScreen
 * again": a re-entrant call would run vanilla's bookkeeping (the old screen's
 * {@code removed()}, {@code lastInputType}) twice, and could recurse if the
 * replacement were ever itself a {@code VideoSettingsScreen}.
 *
 * <h2>The parent</h2>
 *
 * <p>Taken from the field holding the screen being left, which is the same object
 * vanilla passes as the constructor's first argument: the call site is
 * {@code new VideoSettingsScreen(this, ...)} where {@code this} is the
 * {@code OptionsScreen} that is current at that moment. Reading it here therefore
 * returns what the constructor was given, without depending on how many arguments
 * the constructor has.
 */
@Mixin(Minecraft.class)
public class VideoSettingsRedirectMixin {

    /**
     * Swaps a vanilla Video Settings screen for ours as it is routed to the client.
     *
     * <p>Opt out with {@code -Dthermite.vanillaVideoSettings=true} to see the
     * original screen while bisecting. Vanilla's {@code enableVsync} is inert there
     * (it is {@code glfwSwapInterval}, and this window has no GL context), which is
     * the main reason the screen is replaced — a VSync switch that cannot do
     * anything is worse than none. Its frame-rate limit, by contrast, <em>does</em>
     * work, and our screen exposes it unchanged rather than moving it out of reach.
     * See {@link ThermiteVideoScreen}.
     *
     * <p>The replacement is not a superset of what it displaces. Vanilla's screen
     * carries about two dozen other options — graphics preset, render distance,
     * particles, mipmaps, GUI scale, gamma, fullscreen, clouds, ambient occlusion and
     * more — and with the swap in place they have no UI at all. That is a deliberate
     * trade while the screen is small, not an oversight, but it means a user who
     * wants any of them needs the escape hatch above. The opt-out is therefore load-
     * bearing rather than a debugging convenience.
     */
    @ModifyVariable(method = "setScreen", at = @At("HEAD"), argsOnly = true)
    private Screen thermite$replaceVideoSettings(Screen screen) {
        if (!(screen instanceof VideoSettingsScreen)) return screen;
        if (Boolean.getBoolean("thermite.vanillaVideoSettings")) return screen;
        // Current screen = the one being left = the parent vanilla would have
        // passed. Null is legal here: it is the same value vanilla hands the
        // constructor for a screen opened from the title screen.
        Screen parent = ((Minecraft) (Object) this).screen;
        return new ThermiteVideoScreen(parent);
    }
}
