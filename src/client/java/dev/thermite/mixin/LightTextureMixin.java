package dev.thermite.mixin;

import com.mojang.blaze3d.buffers.Std140Builder;

import dev.thermite.LightmapCapture;

import net.minecraft.client.renderer.LightTexture;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.nio.ByteBuffer;

/**
 * Arms the lightmap recorder exactly where the game starts filling its block.
 *
 * <p>The first version armed it at the head of {@code updateLightTexture} and disarmed
 * it at the tail, and that was wrong twice over: the method returns early when the
 * lightmap is not dirty (leaving the recorder armed for whatever uniform the frame
 * writes next, which the progress line then reported as {@code sky=1024.00
 * block=403.20 night=448.00}), and a time limit did not help because the next block
 * follows within the same millisecond.
 *
 * <p>Redirecting the builder creation is precise: this call site is reached only on
 * the path that actually builds {@code LightmapInfo}, and {@link LightmapCapture}
 * stops recording by itself after the block's thirteen values.
 */
@Mixin(LightTexture.class)
abstract class LightTextureMixin {

    @Redirect(method = "updateLightTexture",
            at = @At(value = "INVOKE",
                    target = "Lcom/mojang/blaze3d/buffers/Std140Builder;intoBuffer("
                            + "Ljava/nio/ByteBuffer;)Lcom/mojang/blaze3d/buffers/Std140Builder;"))
    private Std140Builder thermite$beginLightmap(ByteBuffer buffer) {
        LightmapCapture.begin();
        return Std140Builder.intoBuffer(buffer);
    }
}
