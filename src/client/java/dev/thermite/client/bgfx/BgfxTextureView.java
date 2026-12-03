package dev.thermite.client.bgfx;

import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;

/** A view over a {@link BgfxTexture}, optionally narrowed to a mip range. */
public final class BgfxTextureView extends GpuTextureView {

    private boolean closed;

    public BgfxTextureView(GpuTexture texture, int baseMipLevel, int mipLevels) {
        super(texture, baseMipLevel, mipLevels);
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
