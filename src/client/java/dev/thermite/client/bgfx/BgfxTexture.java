package dev.thermite.client.bgfx;

import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.TextureFormat;

/**
 * A bgfx-backed texture handle.
 *
 * <p>Skeleton status: allocates the Java-side bookkeeping and records the format
 * mapping, but does not yet call {@code bgfx_create_texture_2d}. Uploads go
 * through {@link BgfxCommandEncoder#writeToTexture}, which is where the real
 * {@code bgfx_update_texture_2d} call belongs once the shader container format
 * exists to bind against.
 */
public final class BgfxTexture extends GpuTexture {

    private boolean closed;

    /** Set once a bgfx handle exists. Zero means "not allocated". */
    int handle;

    public BgfxTexture(String label, int usage, TextureFormat format,
                       int width, int height, int depthOrLayers, int mipLevels) {
        super(usage, label, format, width, height, depthOrLayers, mipLevels);
    }

    /**
     * Maps Minecraft's four-format enum onto bgfx's much larger one.
     *
     * <p>Only these four exist in 1.21.11, which keeps the mapping small. Note
     * {@code RED8I} is an integer format and needs {@code R8UI}, not {@code R8}:
     * vanilla uses it for the font/lightmap integer textures and sampling it as
     * normalized float silently returns a different value.
     */
    static int bgfxFormat(TextureFormat format) {
        return switch (format) {
            case RGBA8 -> dev.thermite.client.bgfx.ffm.BgfxNative.TEXTURE_FORMAT_RGBA8;
            case RED8 -> dev.thermite.client.bgfx.ffm.BgfxNative.TEXTURE_FORMAT_R8;
            case RED8I -> dev.thermite.client.bgfx.ffm.BgfxNative.TEXTURE_FORMAT_R8U;
            case DEPTH32 -> dev.thermite.client.bgfx.ffm.BgfxNative.TEXTURE_FORMAT_D32F;
        };
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        // TODO: bgfx::destroy(TextureHandle) once uploads are wired.
        handle = 0;
    }

    @Override
    public boolean isClosed() {
        return closed;
    }
}
