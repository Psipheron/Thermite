package dev.thermite.mixin;

import com.mojang.blaze3d.buffers.Std140Builder;

import dev.thermite.LightmapCapture;

import org.joml.Vector3fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Records the values written into a std140 block while the lightmap is being built.
 *
 * <p>{@code LightTexture.updateLightTexture} fills exactly one block —
 * {@code LightmapInfo} — and then renders {@code core/lightmap} with it. Hooking the
 * builder means the values are the game's own, not a re-derivation: see
 * {@link LightmapCapture} for why that distinction matters.
 *
 * <p>Both {@code putVec3} overloads are hooked: the game calls the
 * {@code Vector3fc} one, which may or may not delegate to the three-float one
 * depending on the JOML path taken, and a double count would corrupt the block.
 */
@Mixin(Std140Builder.class)
abstract class Std140BuilderMixin {

    /*
     * The cloud renderer builds CloudInfo through this same builder, so while it is inside its
     * render call the values belong to it and not to the lightmap. Both putVec3 hooks and both
     * putVec4 overloads are covered: the game chooses between the JOML and the three-float
     * forms per call site.
     */
    @Inject(method = "putVec4(Lorg/joml/Vector4fc;)Lcom/mojang/blaze3d/buffers/Std140Builder;",
            at = @At("HEAD"))
    private void thermite$putVec4(org.joml.Vector4fc value,
                                  CallbackInfoReturnable<Std140Builder> cir) {
        if (dev.thermite.CloudCapture.inRender()) {
            dev.thermite.CloudCapture.putVec4(value.x(), value.y(), value.z(), value.w());
        }
    }

    @Inject(method = "putVec4(FFFF)Lcom/mojang/blaze3d/buffers/Std140Builder;", at = @At("HEAD"))
    private void thermite$putVec4Floats(float x, float y, float z, float w,
                                        CallbackInfoReturnable<Std140Builder> cir) {
        if (dev.thermite.CloudCapture.inRender()) {
            dev.thermite.CloudCapture.putVec4(x, y, z, w);
        }
    }

    @Inject(method = "putFloat(F)Lcom/mojang/blaze3d/buffers/Std140Builder;", at = @At("HEAD"))
    private void thermite$putFloat(float value, CallbackInfoReturnable<Std140Builder> cir) {
        LightmapCapture.putFloat(value);
    }

    @Inject(method = "putVec3(Lorg/joml/Vector3fc;)Lcom/mojang/blaze3d/buffers/Std140Builder;",
            at = @At("HEAD"))
    private void thermite$putVec3Head(Vector3fc value, CallbackInfoReturnable<Std140Builder> cir) {
        if (dev.thermite.CloudCapture.inRender()) {
            dev.thermite.CloudCapture.putVec3(value.x(), value.y(), value.z());
            return;
        }
        LightmapCapture.putVec3(value.x(), value.y(), value.z());
        LightmapCapture.enterVec3();
    }

    @Inject(method = "putVec3(Lorg/joml/Vector3fc;)Lcom/mojang/blaze3d/buffers/Std140Builder;",
            at = @At("RETURN"))
    private void thermite$putVec3Return(Vector3fc value, CallbackInfoReturnable<Std140Builder> cir) {
        LightmapCapture.exitVec3();
    }

    @Inject(method = "putVec3(FFF)Lcom/mojang/blaze3d/buffers/Std140Builder;", at = @At("HEAD"))
    private void thermite$putVec3Floats(float x, float y, float z,
                                        CallbackInfoReturnable<Std140Builder> cir) {
        if (dev.thermite.CloudCapture.inRender()) {
            dev.thermite.CloudCapture.putVec3(x, y, z);
            return;
        }
        if (!LightmapCapture.inVec3()) {
            LightmapCapture.putVec3(x, y, z);
        }
    }
}
