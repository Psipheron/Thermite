package dev.thermite.mixin;

import com.mojang.blaze3d.opengl.GlDevice;

import dev.thermite.ThermiteIdentity;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Names the renderer in the debug screen for what is actually drawing the frame.
 *
 * <p>{@code F3}'s system line is built from the {@code GpuDevice}'s backend name and version -
 * "OpenGL 4.1" - and both come from the GL device, which is still the object the game renders
 * through even though its draws no longer reach the screen. The frame the player is looking at
 * comes from this renderer, so the line says so.
 *
 * <p>Only the two strings change; {@code getRenderer()} and {@code getVendor()} still describe the
 * hardware, which is the useful half of the line.
 */
@Mixin(GlDevice.class)
abstract class GlDeviceMixin {

    @Inject(method = "getBackendName", at = @At("HEAD"), cancellable = true)
    private void thermite$backendName(CallbackInfoReturnable<String> result) {
        if (ThermiteIdentity.claimsRenderer()) {
            result.setReturnValue(ThermiteIdentity.NAME);
        }
    }

    @Inject(method = "getVersion", at = @At("HEAD"), cancellable = true)
    private void thermite$backendVersion(CallbackInfoReturnable<String> result) {
        if (ThermiteIdentity.claimsRenderer()) {
            result.setReturnValue(ThermiteIdentity.VERSION_AND_BACKEND);
        }
    }
}
