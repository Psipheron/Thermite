package dev.thermite.client.bgfx;

import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.FilterMode;

import java.util.OptionalDouble;

/**
 * Sampler state. bgfx does not have sampler objects in the GL sense — filtering
 * and wrapping are encoded in {@code BGFX_SAMPLER_*} flag bits that are supplied
 * alongside the texture at bind time ({@code bgfx_set_texture}'s {@code _flags}) —
 * so this holds the state and exposes the packed flags.
 */
public final class BgfxSampler extends GpuSampler {

    // BGFX_SAMPLER_* bits, from bgfx's defines.h. U/V wrap share a two-bit group;
    // point/anisotropic filtering is one bit per axis. CLAMP/BORDER are 2 and 3 in
    // the wrap groups, so a clamp mode must not be written as 1 (1 is mirror).
    private static final int U_CLAMP = 0x00000002;
    private static final int V_CLAMP = 0x00000008;
    private static final int MIN_POINT = 0x00000040;
    private static final int MAG_POINT = 0x00000100;
    private static final int MIP_POINT = 0x00000400;

    private final AddressMode addressU;
    private final AddressMode addressV;
    private final FilterMode minFilter;
    private final FilterMode magFilter;
    private final int maxAnisotropy;
    private final OptionalDouble maxLod;

    public BgfxSampler(AddressMode addressU, AddressMode addressV,
                       FilterMode minFilter, FilterMode magFilter,
                       int maxAnisotropy, OptionalDouble maxLod) {
        this.addressU = addressU;
        this.addressV = addressV;
        this.minFilter = minFilter;
        this.magFilter = magFilter;
        this.maxAnisotropy = maxAnisotropy;
        this.maxLod = maxLod;
    }

    /**
     * Packs this sampler's state into {@code BGFX_SAMPLER_*} flags for
     * {@code bgfx_set_texture}.
     *
     * <p>Only wrap and filtering are encoded. bgfx's default (all-zero) is repeat
     * wrap with linear filtering, which is why GUI atlases look blurry unless the
     * point/clamp bits are set — vanilla samples GUI with nearest filtering and
     * clamped edges.
     */
    int bgfxFlags() {
        int flags = 0;
        if (addressU == AddressMode.CLAMP_TO_EDGE) flags |= U_CLAMP;
        if (addressV == AddressMode.CLAMP_TO_EDGE) flags |= V_CLAMP;
        if (minFilter == FilterMode.NEAREST) flags |= MIN_POINT;
        if (magFilter == FilterMode.NEAREST) flags |= MAG_POINT;
        // Mip filtering follows the min filter: a nearest-min sampler with mips
        // should also select mip levels pointwise rather than blending them.
        if (minFilter == FilterMode.NEAREST) flags |= MIP_POINT;
        // A sampler declared without mipmaps must not blend between levels.
        // Vanilla signals "no mipmaps" through SamplerCache.getSampler(..., false)
        // as maxLod = 0 (mipmaps=true passes OptionalDouble.empty()). bgfx has no
        // LOD-clamp field on bgfx_set_texture, so MIP_POINT is the only encoding
        // available here: it stops the trilinear blend between levels that smears
        // one level into the next. Without it a no-mip sampler still *selects*
        // mips on a mipped texture and the result is blur rather than the
        // crisp level-0 sample the pipeline asked for.
        if (maxLod.isPresent() && maxLod.getAsDouble() <= 0.0) flags |= MIP_POINT;
        return flags;
    }

    @Override public AddressMode getAddressModeU() { return addressU; }
    @Override public AddressMode getAddressModeV() { return addressV; }
    @Override public FilterMode getMinFilter() { return minFilter; }
    @Override public FilterMode getMagFilter() { return magFilter; }
    @Override public int getMaxAnisotropy() { return maxAnisotropy; }
    @Override public OptionalDouble getMaxLod() { return maxLod; }

    @Override
    public void close() {
        // No native resource: sampler state is folded into the texture bind flags.
    }
}
