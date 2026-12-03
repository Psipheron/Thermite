package dev.thermite.client.bgfx;

import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.FilterMode;

import java.util.OptionalDouble;

/**
 * Sampler state. bgfx does not have sampler objects in the GL sense — filtering
 * and wrapping are encoded in the texture's flags and in the shader's own
 * sampler declarations — so this holds the state only, to be translated at bind
 * time once textures are real.
 */
public final class BgfxSampler extends GpuSampler {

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

    @Override public AddressMode getAddressModeU() { return addressU; }
    @Override public AddressMode getAddressModeV() { return addressV; }
    @Override public FilterMode getMinFilter() { return minFilter; }
    @Override public FilterMode getMagFilter() { return magFilter; }
    @Override public int getMaxAnisotropy() { return maxAnisotropy; }
    @Override public OptionalDouble getMaxLod() { return maxLod; }

    @Override
    public void close() {
        // No native resource while samplers are state-only.
    }
}
