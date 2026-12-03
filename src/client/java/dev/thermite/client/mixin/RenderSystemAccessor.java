package dev.thermite.client.mixin;

import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.DynamicUniforms;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Writes {@code RenderSystem}'s private statics.
 *
 * <p>Vanilla only assigns these inside {@code initRenderer}, which we cancel, so
 * an accessor is the least invasive way to fill them in. Accessors fail at load
 * time if a field is renamed, which is preferable to a silent null later.
 */
@Mixin(RenderSystem.class)
public interface RenderSystemAccessor {

    @Accessor("DEVICE")
    static void thermite$setDevice(GpuDevice device) {
        throw new AssertionError("mixin accessor not applied");
    }

    @Accessor("DEVICE")
    static GpuDevice thermite$getDevice() {
        throw new AssertionError("mixin accessor not applied");
    }

    @Accessor("dynamicUniforms")
    static void thermite$setDynamicUniforms(DynamicUniforms uniforms) {
        throw new AssertionError("mixin accessor not applied");
    }

    @Accessor("apiDescription")
    static void thermite$setApiDescription(String description) {
        throw new AssertionError("mixin accessor not applied");
    }
}
