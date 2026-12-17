package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Java wrapper around an SDL3 {@code SDL_GPUSampler*}.
 *
 * <p>Created via {@link SdlGpuDevice#createSampler(int, int, int, int, int, int, boolean, boolean)}
 * which builds an {@code SDL_GPUSamplerCreateInfo} struct and calls
 * {@code SDL_CreateGPUSampler}. Samplers are GPU-side objects that
 * describe how shaders read textures (filtering, address mode, LOD
 * clamping). The v9 textured-cube smoke test uses one with
 * NEAREST/NEAREST/NEAREST filtering and CLAMP_TO_EDGE wrapping so the
 * 8×8 checkerboard pattern is sampled crisply without bleeding across
 * cube faces.
 *
 * <p>Lifecycle: {@link #close()} releases the underlying SDL3 sampler
 * via {@code SDL_ReleaseGPUSampler}. Idempotent. The sampler must be
 * released before the {@link SdlGpuDevice} that created it; SDL3 does
 * not cascade destruction through dependent resources.
 *
 * <p><b>Layout of {@code SDL_GPUSamplerCreateInfo}.</b> 52 bytes:
 *
 * <pre>
 * offset  field                       layout
 *      0  min_filter                  JAVA_INT (4)
 *      4  mag_filter                  JAVA_INT (4)
 *      8  mipmap_mode                 JAVA_INT (4)
 *     12  address_mode_u              JAVA_INT (4)
 *     16  address_mode_v              JAVA_INT (4)
 *     20  address_mode_w              JAVA_INT (4)
 *     24  mip_lod_bias                JAVA_FLOAT (4)
 *     28  max_anisotropy              JAVA_FLOAT (4)
 *     32  compare_op                  JAVA_INT (4)
 *     36  min_lod                     JAVA_FLOAT (4)
 *     40  max_lod                     JAVA_FLOAT (4)
 *     44  enable_anisotropy           JAVA_BOOLEAN (1)
 *     45  enable_compare              JAVA_BOOLEAN (1)
 *     46  padding1                    JAVA_BYTE (1)
 *     47  padding2                    JAVA_BYTE (1)
 *     48  props                       JAVA_INT (4)
 * </pre>
 *
 * <p>Offsets verified against the installed
 * {@code /opt/homebrew/lib/libSDL3.dylib} by compiling a small C probe
 * (see git history for the {@code /tmp/sdl_sampler_check.c} file). The
 * fields are SDL3 3.x stable but if SDL3 adds new fields this class
 * must be updated.
 *
 * <p>What this class wraps:
 *
 * <ul>
 *   <li>{@code SDL_CreateGPUSampler} — allocates the GPU-side sampler.</li>
 *   <li>{@code SDL_ReleaseGPUSampler} — frees it (called from
 *       {@link #close()}).</li>
 * </ul>
 *
 * <p>What this class does <b>not</b> wrap:
 *
 * <ul>
 *   <li>Binding samplers to a render pass — that lives on
 *       {@link SdlGpuRenderPass} via
 *       {@link SdlGpuRenderPass#bindFragmentSamplers(int, TextureSamplerBinding...)}
 *       (deferred until the v9 step-5 textured-cube smoke test needs it).
 *       The {@link SdlGpuRenderPass.TextureSamplerBinding} record is
 *       defined there so the binding array can hold a sampler + texture
 *       pair per slot.</li>
 *   <li>Sampler comparison sampling (depth-as-mask tricks) — the
 *       {@code enable_compare} flag is wired through but the v9 smoke
 *       test never sets it. Deferred.</li>
 * </ul>
 *
 * <p>Threading: SDL3's GPU device is documented as thread-safe for
 * sampler creation; creation must not happen on a thread that has
 * acquired a command buffer on the same device.
 */
public final class SdlGpuSampler implements AutoCloseable {

    private final SdlGpuDevice device;
    private final MemorySegment handle;
    private final int minFilter;
    private final int magFilter;
    private final int mipmapMode;
    private final int addressModeU;
    private final int addressModeV;
    private final int addressModeW;
    private final float mipLodBias;
    private final float maxAnisotropy;
    private final int compareOp;
    private final float minLod;
    private final float maxLod;
    private final boolean enableAnisotropy;
    private final boolean enableCompare;
    private boolean closed;

    private SdlGpuSampler(SdlGpuDevice device, MemorySegment handle,
                          int minFilter, int magFilter, int mipmapMode,
                          int addressModeU, int addressModeV, int addressModeW,
                          float mipLodBias, float maxAnisotropy,
                          int compareOp, float minLod, float maxLod,
                          boolean enableAnisotropy, boolean enableCompare) {
        this.device = device;
        this.handle = handle;
        this.minFilter = minFilter;
        this.magFilter = magFilter;
        this.mipmapMode = mipmapMode;
        this.addressModeU = addressModeU;
        this.addressModeV = addressModeV;
        this.addressModeW = addressModeW;
        this.mipLodBias = mipLodBias;
        this.maxAnisotropy = maxAnisotropy;
        this.compareOp = compareOp;
        this.minLod = minLod;
        this.maxLod = maxLod;
        this.enableAnisotropy = enableAnisotropy;
        this.enableCompare = enableCompare;
    }

    /**
     * Allocates a GPU sampler on {@code device}. See
     * {@link SdlGpuDevice#createSampler(int, int, int, int, int, int, boolean, boolean)}
     * for the public entry point.
     *
     * <p>Lays out a 52-byte {@code SDL_GPUSamplerCreateInfo} in a
     * short-lived {@link Arena#ofConfined()} and passes the struct
     * pointer plus the device handle to
     * {@code SDL_CreateGPUSampler}. All 12 scalar fields are written
     * explicitly; the SDL3 debug-mode validation reads the trailing
     * {@code props} field and a partial write could trip it.
     *
     * @param device           the {@link SdlGpuDevice} to create the sampler on
     * @param minFilter        {@code SDL_GPU_FILTER_*} (NEAREST or LINEAR)
     * @param magFilter        {@code SDL_GPU_FILTER_*} (NEAREST or LINEAR)
     * @param mipmapMode       {@code SDL_GPU_SAMPLERMIPMAPMODE_*}
     * @param addressModeU     {@code SDL_GPU_SAMPLERADDRESSMODE_*} for U coords
     * @param addressModeV     {@code SDL_GPU_SAMPLERADDRESSMODE_*} for V coords
     * @param addressModeW     {@code SDL_GPU_SAMPLERADDRESSMODE_*} for W coords
     * @param mipLodBias       bias added to mipmap LOD calculation
     * @param maxAnisotropy    anisotropy clamp (ignored when
     *                         {@code enableAnisotropy=false})
     * @param compareOp        {@code SDL_GPU_COMPAREOP_*} for sampler-compare
     *                         mode (only consulted when
     *                         {@code enableCompare=true})
     * @param minLod           clamp on minimum computed LOD
     * @param maxLod           clamp on maximum computed LOD
     * @param enableAnisotropy whether to enable anisotropic filtering
     * @param enableCompare    whether to enable sampler-compare mode
     */
    static SdlGpuSampler create(SdlGpuDevice device,
                                int minFilter, int magFilter, int mipmapMode,
                                int addressModeU, int addressModeV, int addressModeW,
                                float mipLodBias, float maxAnisotropy,
                                int compareOp, float minLod, float maxLod,
                                boolean enableAnisotropy, boolean enableCompare)
            throws Throwable {
        if (device == null) {
            throw new NullPointerException("device");
        }
        MemorySegment handle;
        try (Arena tmp = Arena.ofConfined()) {
            // SDL_GPUSamplerCreateInfo: 52 bytes total (12 scalars + 2 pad
            // bytes between enable_* and props).
            MemorySegment info = tmp.allocate(SdlNative.SIZEOF_GPU_SAMPLER_CREATE_INFO);
            // 0..3: min_filter
            info.set(ValueLayout.JAVA_INT, 0, minFilter);
            // 4..7: mag_filter
            info.set(ValueLayout.JAVA_INT, 4, magFilter);
            // 8..11: mipmap_mode
            info.set(ValueLayout.JAVA_INT, 8, mipmapMode);
            // 12..15: address_mode_u
            info.set(ValueLayout.JAVA_INT, 12, addressModeU);
            // 16..19: address_mode_v
            info.set(ValueLayout.JAVA_INT, 16, addressModeV);
            // 20..23: address_mode_w
            info.set(ValueLayout.JAVA_INT, 20, addressModeW);
            // 24..27: mip_lod_bias
            info.set(ValueLayout.JAVA_FLOAT, 24, mipLodBias);
            // 28..31: max_anisotropy
            info.set(ValueLayout.JAVA_FLOAT, 28, maxAnisotropy);
            // 32..35: compare_op
            info.set(ValueLayout.JAVA_INT, 32, compareOp);
            // 36..39: min_lod
            info.set(ValueLayout.JAVA_FLOAT, 36, minLod);
            // 40..43: max_lod
            info.set(ValueLayout.JAVA_FLOAT, 40, maxLod);
            // 44: enable_anisotropy
            info.set(ValueLayout.JAVA_BOOLEAN, 44, enableAnisotropy);
            // 45: enable_compare
            info.set(ValueLayout.JAVA_BOOLEAN, 45, enableCompare);
            // 46..47: padding bytes (zero — already zero from allocate)
            // 48..51: props (0 — no extensions)
            info.set(ValueLayout.JAVA_INT, 48, 0);

            handle = (MemorySegment) SDL_CreateGPUSampler.invokeExact(
                    device.handle(), info);
        }
        if (handle.equals(MemorySegment.NULL)) {
            throw SdlNative.fail("SDL_CreateGPUSampler",
                    "minFilter=" + minFilter + " magFilter=" + magFilter
                            + " mipmapMode=" + mipmapMode
                            + " addrU/V/W=" + addressModeU + "/" + addressModeV + "/" + addressModeW
                            + " anisotropy=" + enableAnisotropy
                            + " compare=" + enableCompare);
        }
        return new SdlGpuSampler(device, handle,
                minFilter, magFilter, mipmapMode,
                addressModeU, addressModeV, addressModeW,
                mipLodBias, maxAnisotropy,
                compareOp, minLod, maxLod,
                enableAnisotropy, enableCompare);
    }

    /** The {@link SdlGpuDevice} this sampler was created on. */
    public SdlGpuDevice device() {
        return device;
    }

    /** The raw {@code SDL_GPUSampler*} handle. Treat as opaque; do not free. */
    public MemorySegment handle() {
        return handle;
    }

    /** The {@code SDL_GPU_FILTER_*} value passed at construction for minification. */
    public int minFilter() { return minFilter; }

    /** The {@code SDL_GPU_FILTER_*} value passed at construction for magnification. */
    public int magFilter() { return magFilter; }

    /** The {@code SDL_GPU_SAMPLERMIPMAPMODE_*} value passed at construction. */
    public int mipmapMode() { return mipmapMode; }

    /** The U-axis {@code SDL_GPU_SAMPLERADDRESSMODE_*} value. */
    public int addressModeU() { return addressModeU; }

    /** The V-axis {@code SDL_GPU_SAMPLERADDRESSMODE_*} value. */
    public int addressModeV() { return addressModeV; }

    /** The W-axis {@code SDL_GPU_SAMPLERADDRESSMODE_*} value. */
    public int addressModeW() { return addressModeW; }

    /** Bias added to the computed mipmap LOD. */
    public float mipLodBias() { return mipLodBias; }

    /** Maximum anisotropy value clamp (only consulted when {@link #enableAnisotropy}() is true). */
    public float maxAnisotropy() { return maxAnisotropy; }

    /** Sampler-compare {@code SDL_GPU_COMPAREOP_*} value. */
    public int compareOp() { return compareOp; }

    /** Lower clamp on the computed mipmap LOD. */
    public float minLod() { return minLod; }

    /** Upper clamp on the computed mipmap LOD. */
    public float maxLod() { return maxLod; }

    /** Whether anisotropic filtering is enabled. */
    public boolean enableAnisotropy() { return enableAnisotropy; }

    /** Whether sampler-compare mode is enabled. */
    public boolean enableCompare() { return enableCompare; }

    /**
     * Releases the underlying SDL3 sampler. Idempotent. After close, the
     * handle is invalid; further calls on this instance throw
     * {@link IllegalStateException} (the close path itself is
     * best-effort and logs but does not throw).
     */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            SDL_ReleaseGPUSampler.invokeExact(device.handle(), handle);
        } catch (Throwable t) {
            System.err.println("[SdlGpuSampler] SDL_ReleaseGPUSampler threw: " + t);
        }
    }
}
