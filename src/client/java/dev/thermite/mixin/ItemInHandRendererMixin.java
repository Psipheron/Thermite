package dev.thermite.mixin;

import net.minecraft.client.renderer.ItemInHandRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Marks the window in which the game draws the held item and the arm.
 *
 * <p>Vanilla draws the hand in {@code GameRenderer.renderItemInHand}, after
 * {@code LevelRenderer.renderLevel} has returned - so after the terrain, the clouds, the weather
 * and the particles - and it clears the main render target's depth texture to 1.0 four instructions
 * before the call, which is why the hand is never hidden by the world. Here the hand is captured
 * through the same entity funnel as everything else, so the capture has to know which batches are
 * the hand's: they are the ones taken between this method's head and its return.
 */
@Mixin(ItemInHandRenderer.class)
public class ItemInHandRendererMixin {

    @Inject(method = "renderHandsWithItems", at = @At("HEAD"))
    private void thermite$handBegin(CallbackInfo ci) {
        dev.thermite.HandCapture.begin();
    }

    @Inject(method = "renderHandsWithItems", at = @At("RETURN"))
    private void thermite$handEnd(CallbackInfo ci) {
        dev.thermite.HandCapture.end();
    }
}
