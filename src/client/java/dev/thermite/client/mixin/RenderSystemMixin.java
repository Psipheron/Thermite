package dev.thermite.client.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.thermite.client.bgfx.BgfxContext;
import dev.thermite.client.bgfx.BgfxDevice;
import dev.thermite.client.bgfx.Compat;
import net.minecraft.client.renderer.DynamicUniforms;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces the GL device with a bgfx device.
 *
 * <p>{@code RenderSystem.initRenderer} is hardcoded to {@code new GlDevice(...)},
 * with no factory seam. {@code GlDevice}'s constructor opens with
 * {@code glfwMakeContextCurrent(handle)}, which fails outright when the window
 * was created with {@code GLFW_NO_API}:
 *
 * <pre>
 *   Window$WindowInitFailed: GLFW error 65546:
 *     Cannot make current with a window that has no OpenGL or OpenGL ES context
 *     at GlDevice.&lt;init&gt;(GlDevice.java:76)
 *     at RenderSystem.initRenderer(RenderSystem.java:205)
 * </pre>
 *
 * <p>So this cannot be "stub out the GL calls" — the constructor is prevented
 * from running. That also means the rest of {@code initRenderer}'s body is
 * skipped, and three pieces of it matter:
 *
 * <ul>
 *   <li>{@code DEVICE} — assigned here instead.</li>
 *   <li>{@code dynamicUniforms} — constructed here. Without it
 *       {@code GuiRenderer.draw} throws "Can't getDynamicUniforms() before
 *       device was initialized" on the very first frame.</li>
 *   <li>{@code apiDescription} — cosmetic, but read by the F3 overlay.</li>
 * </ul>
 */
@Mixin(RenderSystem.class)
public class RenderSystemMixin {

    @Inject(method = "initRenderer", at = @At("HEAD"), cancellable = true)
    private static void thermite$replaceGlDevice(long handle, int debugVerbosity, boolean debugSync,
                                                 com.mojang.blaze3d.shaders.ShaderSource shaderSource,
                                                 boolean debugLabel, CallbackInfo ci) {
        // bgfx has to come up before anything queries the device; Minecraft's
        // constructor calls GraphicsPreset.apply right after initRenderer.
        BgfxContext.initFromWindow(debugVerbosity > 0);
        Compat.recordGlAvailability(false);

        BgfxDevice device = new BgfxDevice();
        RenderSystemAccessor.thermite$setDevice(device);
        // Must be built from our device: its constructor allocates buffers.
        RenderSystemAccessor.thermite$setDynamicUniforms(new DynamicUniforms());
        RenderSystemAccessor.thermite$setApiDescription(
                device.getImplementationInformation());

        ci.cancel();
    }
}
