package dev.thermite.mixin;

import com.mojang.blaze3d.textures.GpuTexture;

import net.minecraft.client.renderer.texture.ReloadableTexture;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * Makes the textures the game uploads from a file readable as copy sources.
 *
 * <p>A {@code ReloadableTexture} — the vignette, the GUI's icons, every plain PNG — is
 * created with {@code COPY_DST | TEXTURE_BINDING}: the game uploads into it and never
 * reads it back, so it is not a legal copy source and
 * {@code TextureUtil.writeAsPNG} fails on it. The HUD needs the vignette's pixels, and
 * the only route from another device's texture to this renderer's is the game's own
 * dump, so the flag is added where the texture is created. It changes nothing the game
 * does with these textures.
 */
@Mixin(ReloadableTexture.class)
abstract class ReloadableTextureMixin {

    @ModifyArg(method = "doLoad", at = @At(value = "INVOKE",
            target = "Lcom/mojang/blaze3d/systems/GpuDevice;createTexture("
                    + "Ljava/util/function/Supplier;ILcom/mojang/blaze3d/textures/"
                    + "TextureFormat;IIII)Lcom/mojang/blaze3d/textures/GpuTexture;"),
            index = 1)
    private int thermite$copySource(int usage) {
        return usage | GpuTexture.USAGE_COPY_SRC;
    }
}
