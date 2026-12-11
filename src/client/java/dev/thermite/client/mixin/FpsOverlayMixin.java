package dev.thermite.client.mixin;

import dev.thermite.client.bgfx.BgfxContext;
import dev.thermite.client.config.ThermiteConfig;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphics;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Draws Thermite's FPS readout over the in-game HUD.
 *
 * <h2>Why this exists at all</h2>
 *
 * <p>The video settings screen offers an "FPS Counter" toggle, and a toggle that
 * writes a value nothing reads is worse than no toggle: it is exactly the
 * inert-control problem that screen was written to remove. This is the reader.
 *
 * <h2>Why the value comes from {@link BgfxContext}</h2>
 *
 * <p>Not because vanilla's {@code Minecraft.getFps} is wrong — it is not. Both
 * counters measure frames per wall-clock second, and the frame-rate limit sits
 * <em>inside</em> the tick that both of them count, so the two report the same rate
 * (the limit included) up to sampling noise. An earlier version of this comment
 * claimed they differ by the cap; that was wrong, and the bytecode confirms it:
 * {@code runTick} calls {@code limitDisplayFPS} at the end of the frame and clears a
 * separate {@code frames} counter once a second, so the sleep depresses both numbers
 * equally.
 *
 * <p>The real reasons are narrower. {@code BgfxContext} counts actual
 * {@code bgfx_frame} calls, so the readout measures the renderer's own present path
 * rather than a client-side tick counter that would keep reporting a stale value if
 * presentation ever diverged from ticking; and it is available before vanilla's
 * counter has produced its first one-second sample. {@link FlipFrameMixin} issues
 * exactly one {@code bgfx_frame} per game frame, so in practice the number agrees
 * with vanilla — which is the point: this readout is a check that the two paths are
 * still in step, not a different measurement.
 *
 * <h2>Placement</h2>
 *
 * <p>Top-left with a dark backdrop, deliberately not top-right: vanilla's debug
 * overlay and several HUD mods use the right side, and the point of this counter
 * is to be readable next to a world without the full debug screen.
 *
 * <p>Injected at the head of {@code Gui.render}. That is deliberately <em>before</em>
 * the method's own {@code hideGui} check, so the check is repeated here
 * explicitly: at {@code HEAD} we run whether or not vanilla is about to return
 * early, and skipping the check would leave the counter on screen when the player
 * presses F1. The level-loading case needs no handling — vanilla returns before
 * drawing the HUD there and this is drawn over the loading screen, which is
 * harmless and only lasts a moment.
 */
@Mixin(Gui.class)
public class FpsOverlayMixin {

    @Inject(method = "render", at = @At("HEAD"))
    private void thermite$drawFps(GuiGraphics g, DeltaTracker delta, CallbackInfo ci) {
        net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
        if (mc == null || mc.font == null) return;
        // F1 must hide this along with the rest of the HUD. Vanilla checks the same
        // flag, but only after this injection point; see the class note.
        if (mc.options != null && mc.options.hideGui) return;
        if (!ThermiteConfig.showFps()) return;
        if (!BgfxContext.hasFps()) return;

        String text = String.format("%.0f fps", BgfxContext.fps());
        // Explicit backdrop rather than drawStringWithBackdrop: that helper derives
        // its fill from vanilla's chat-opacity setting, which a player can set to
        // fully transparent — the readout would then be unreadable against snow or
        // a bright sky, which is the one thing the backdrop exists to prevent.
        int x = 4;
        int y = 4;
        int w = mc.font.width(text);
        // 9 is the font's line height; +1 on each side gives the usual one-pixel pad.
        g.fill(x - 2, y - 1, x + w + 2, y + 9 + 1, 0x90000000);
        g.drawString(mc.font, text, x, y, 0xFFF2F2F4, false);
    }
}
