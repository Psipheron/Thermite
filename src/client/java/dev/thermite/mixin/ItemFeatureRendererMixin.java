package dev.thermite.mixin;

import com.mojang.blaze3d.vertex.PoseStack;

import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.minecraft.client.renderer.feature.ItemFeatureRenderer;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.world.item.ItemDisplayContext;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.List;

/**
 * Marks the window in which {@code ItemFeatureRenderer} draws one submitted item.
 *
 * <p>This is where the held item is actually built, not where it is submitted. In 1.21.11
 * {@code ItemInHandRenderer.renderHandsWithItems} only calls
 * {@code SubmitNodeCollector.submitItem(...)}, which stores a
 * {@code SubmitNodeStorage.ItemSubmit} — pose, display context, light and overlay, tint layers,
 * quads and render type — and the geometry is built here, later, after the hand window has
 * closed. The submit knows what it is: a held item's display context is
 * {@code FIRST_PERSON_LEFT_HAND} or {@code FIRST_PERSON_RIGHT_HAND}, where a dropped item's is
 * {@code GROUND} and a fixed one's is {@code FIXED}. So this hook replaces the proximity guess
 * (an item batch whose vertices sit within four blocks of the camera) with the game's own
 * statement about what it is drawing, and hands the submit's pose to the capture at the same
 * time.
 */
@Mixin(ItemFeatureRenderer.class)
public class ItemFeatureRendererMixin {

    /**
     * Wraps the executor's one {@code ItemRenderer.renderItem} call.
     *
     * <p>Everything the call draws — through {@code RenderType.draw}, which the capture already
     * hooks — is therefore known to belong to this submit, and the pose the executor has just
     * set on its {@code PoseStack} is the one vanilla would draw it with.
     */
    @Redirect(method = "render", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/entity/ItemRenderer;renderItem("
                    + "Lnet/minecraft/world/item/ItemDisplayContext;"
                    + "Lcom/mojang/blaze3d/vertex/PoseStack;"
                    + "Lnet/minecraft/client/renderer/MultiBufferSource;II[I"
                    + "Ljava/util/List;"
                    + "Lnet/minecraft/client/renderer/rendertype/RenderType;"
                    + "Lnet/minecraft/client/renderer/item/ItemStackRenderState$FoilType;)V"))
    private static void thermite$renderSubmittedItem(ItemDisplayContext context,
                                                     PoseStack poseStack,
                                                     MultiBufferSource buffer, int light,
                                                     int overlay, int[] tints,
                                                     List<BakedQuad> quads, RenderType type,
                                                     ItemStackRenderState.FoilType foil) {
        dev.thermite.HandCapture.beginItem(context, poseStack);
        try {
            ItemRenderer.renderItem(context, poseStack, buffer, light, overlay, tints, quads,
                    type, foil);
        } finally {
            dev.thermite.HandCapture.endItem();
        }
    }
}
