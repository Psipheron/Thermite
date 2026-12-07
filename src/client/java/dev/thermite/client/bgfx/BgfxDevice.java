package dev.thermite.client.bgfx;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.pipeline.CompiledRenderPipeline;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.GpuQuery;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.function.Supplier;

/**
 * The {@link GpuDevice} that replaces {@code GlDevice}.
 *
 * <p>Installed by {@code RenderSystemMixin} in place of
 * {@code new GlDevice(...)}, which cannot run without a GL context and therefore
 * cannot run at all under {@code GLFW_CLIENT_API=GLFW_NO_API}.
 *
 * <p>Skeleton status: every method exists and reports honest capability
 * information pulled from bgfx; resource creation produces Java-side handles
 * without allocating bgfx objects, because a draw cannot be expressed until the
 * shader container format is implemented. The draw path is stubbed.
 */
public final class BgfxDevice implements GpuDevice {

    /** Returned by {@link #timerQueryBegin()} until GPU timers are wired. */
    static final GpuQuery NO_QUERY = new GpuQuery() {
        @Override public OptionalLong getValue() { return OptionalLong.empty(); }
        @Override public void close() { }
    };

    private final CommandEncoder encoder;
    private boolean closed;

    public BgfxDevice() {
        this.encoder = new BgfxCommandEncoder(this);
    }

    // ---------------------------------------------------------------- factories

    @Override
    public CommandEncoder createCommandEncoder() {
        return encoder;
    }

    @Override
    public GpuSampler createSampler(AddressMode addressModeU, AddressMode addressModeV,
                                    FilterMode minFilter, FilterMode magFilter,
                                    int maxAnisotropy, OptionalDouble maxLod) {
        return new BgfxSampler(addressModeU, addressModeV, minFilter, magFilter,
                maxAnisotropy, maxLod);
    }

    @Override
    public GpuTexture createTexture(Supplier<String> label, int usage, TextureFormat format,
                                    int width, int height, int depthOrLayers, int mipLevels) {
        return createTexture(label.get(), usage, format, width, height, depthOrLayers, mipLevels);
    }

    @Override
    public GpuTexture createTexture(String label, int usage, TextureFormat format,
                                    int width, int height, int depthOrLayers, int mipLevels) {
        return new BgfxTexture(label, usage, format, width, height, depthOrLayers, mipLevels);
    }

    @Override
    public GpuTextureView createTextureView(GpuTexture texture) {
        return new BgfxTextureView(texture, 0, texture.getMipLevels());
    }

    @Override
    public GpuTextureView createTextureView(GpuTexture texture, int baseMipLevel, int mipLevels) {
        return new BgfxTextureView(texture, baseMipLevel, mipLevels);
    }

    @Override
    public GpuBuffer createBuffer(Supplier<String> label, int usage, long size) {
        return new BgfxBuffer(usage, size, null);
    }

    @Override
    public GpuBuffer createBuffer(Supplier<String> label, int usage, ByteBuffer initialData) {
        return new BgfxBuffer(usage, initialData.remaining(), initialData);
    }

    // ---------------------------------------------------------------- capability info

    @Override
    public String getImplementationInformation() {
        return "bgfx " + BgfxContext.rendererName() + " (thermite skeleton)";
    }

    @Override
    public List<String> getLastDebugMessages() {
        return List.of();
    }

    @Override
    public boolean isDebuggingEnabled() {
        return false;
    }

    @Override
    public String getVendor() {
        // bgfx exposes numeric vendor/device ids only; the string form lives in
        // its internal data. Report the renderer rather than invent a vendor.
        return BgfxContext.rendererName();
    }

    @Override
    public String getBackendName() {
        return BgfxContext.rendererName();
    }

    @Override
    public String getVersion() {
        return "bgfx (ffm)";
    }

    @Override
    public String getRenderer() {
        return BgfxContext.rendererName();
    }

    @Override
    public int getMaxTextureSize() {
        return dev.thermite.client.bgfx.ffm.BgfxNative.maxTextureSize();
    }

    @Override
    public int getUniformOffsetAlignment() {
        // bgfx has no uniform-buffer-object model (no UBO API at all), so there
        // is no offset alignment to report. Vanilla uses this to pack uniform
        // blocks back-to-back; 256 is the conservative value every backend
        // accepts, and is what the merged-uniform-block design in the prewarm
        // assumes.
        return 256;
    }

    @Override
    public int getMaxSupportedAnisotropy() {
        // BGFXCapsLimits carries no anisotropy field in 3.3.3; anisotropy is a
        // texture flag (BGFX_SAMPLER_MAX_ANISOTROPY) whose ceiling is backend-
        // defined. 1 means "no anisotropy", which is safe.
        return 1;
    }

    @Override
    public List<String> getEnabledExtensions() {
        return List.of();
    }

    // ---------------------------------------------------------------- pipelines

    @Override
    public CompiledRenderPipeline precompilePipeline(RenderPipeline pipeline, ShaderSource source) {
        // Resolve eagerly so an unbuildable program fails during resource load
        // rather than mid-frame. isValid() then reflects whether a bgfx program
        // actually exists, which is what vanilla's shader-load gate reads.
        boolean ok = BgfxPipelineResolver.resolve(pipeline) != null;
        return ok ? ValidPipeline.INSTANCE : InvalidPipeline.INSTANCE;
    }

    @Override
    public void clearPipelineCache() {
        // Programs are cached for the client lifetime; clearing would leak the
        // bgfx handles held by BgfxPipelineResolver, so this stays a no-op.
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        BgfxContext.shutdown();
    }

    /** Reports whether a bgfx program exists for the pipeline. */
    enum ValidPipeline implements CompiledRenderPipeline {
        INSTANCE;
        @Override public boolean isValid() { return true; }
    }

    enum InvalidPipeline implements CompiledRenderPipeline {
        INSTANCE;
        @Override public boolean isValid() { return false; }
    }
}
