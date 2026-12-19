package dev.thermite.mixin;

import com.mojang.blaze3d.vertex.MeshData;

import dev.thermite.EntityCapture;
import dev.thermite.RenderTypeCensus;
import dev.thermite.WeatherCapture;

import net.minecraft.client.renderer.rendertype.RenderType;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Counts every batched draw and the pipeline it uses.
 *
 * <p>{@code RenderType.draw(MeshData)} is where a finished batch is handed to the
 * GPU, and it is the same call for chunk sections, entities, block entities,
 * particles, weather, text and the GUI. Nothing is modified: the census reads the
 * mesh's counts and the render type's pipeline identifiers.
 */
@Mixin(RenderType.class)
abstract class RenderTypeMixin {

    @Inject(method = "draw", at = @At("HEAD"))
    private void thermite$census(MeshData mesh, CallbackInfo ci) {
        RenderType type = (RenderType) (Object) this;
        RenderTypeCensus.record(type, mesh);
        // Weather and entities are not chunk geometry, so this is the only place
        // their batches and the matrix they were drawn with are in scope.
        WeatherCapture.observe(type, mesh);
        EntityCapture.observe(type, mesh);
    }
}
