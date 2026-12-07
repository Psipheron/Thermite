package dev.thermite.client.bgfx;

import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;

/**
 * A view over a {@link BgfxTexture}, optionally narrowed to a mip range.
 *
 * <p>bgfx has no separate view object: a {@code TextureHandle} is the whole
 * binding. So this forwards to the texture's handle and ignores the mip range,
 * which is correct for sampling — bgfx selects the mip from the sampler state,
 * not from the binding.
 */
public final class BgfxTextureView extends GpuTextureView {

    private boolean closed;

    public BgfxTextureView(GpuTexture texture, int baseMipLevel, int mipLevels) {
        super(texture, baseMipLevel, mipLevels);
    }

    /**
     * The bgfx texture handle behind this view, allocating on first use.
     *
     * <p>{@code GpuTextureView} stores its texture as {@code GpuTexture}, not
     * {@code BgfxTexture}, so this cast is the bridge. A view is only ever built
     * by {@code BgfxDevice}, which always wraps a {@code BgfxTexture}, so the
     * type check cannot fail in practice — but a null handle is a normal state
     * (texture creation failed) and callers must handle it.
     */
    public int textureHandle() {
        return texture() instanceof BgfxTexture t ? t.handle() : 0;
    }

    @Override
    public void close() {
        // Views own no resources; the underlying texture does.
        closed = true;
    }

    @Override
    public boolean isClosed() {
        return closed;
    }
}
