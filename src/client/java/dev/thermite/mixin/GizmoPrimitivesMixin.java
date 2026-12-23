package dev.thermite.mixin;

import net.minecraft.client.renderer.gizmos.DrawableGizmoPrimitives;
import net.minecraft.world.phys.Vec3;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Reads the gizmo lines the game emits, in world coordinates.
 *
 * <p>Hitboxes are gizmos in 1.21.11, not render types: {@code EntityHitboxDebugRenderer.emitGizmos}
 * pushes twelve edges per entity box into a {@code SimpleGizmoCollector}, which becomes a
 * {@code DrawableGizmoPrimitives}, whose {@code render} draws them. The mesh that eventually
 * reaches {@code RenderType.draw} cannot be read by this capture - it carries no index buffer and
 * its stride does not match its declared format - so the boxes are taken here instead, from the two
 * endpoints the game passes, and drawn by {@link dev.thermite.GizmoLayer}.
 *
 * <p>{@code addLine} is the whole of it: start, end, packed colour, width in pixels. {@code addLine}
 * is public and its arguments are plain, so nothing is reflected and nothing is guessed.
 */
@Mixin(DrawableGizmoPrimitives.class)
public class GizmoPrimitivesMixin {

    /** One frame's primitives were just created: the previous frame's lines are history. */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void thermite$gizmoBegin(CallbackInfo ci) {
        dev.thermite.GizmoCapture.begin();
    }

    @Inject(method = "addLine", at = @At("HEAD"))
    private void thermite$gizmoLine(Vec3 start, Vec3 end, int colour, float width,
                                    CallbackInfo ci) {
        dev.thermite.GizmoCapture.line(start.x, start.y, start.z, end.x, end.y, end.z,
                colour, width);
    }
}
