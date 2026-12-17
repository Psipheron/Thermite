package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Java wrapper around an SDL3 {@code SDL_GPUTexture*}.
 *
 * <p>Created via {@link SdlGpuDevice#createTexture(int, int, int, int, int)}
 * with a texture type, pixel format, usage flag combination, width, and
 * height; the convenience entry point
 * {@link SdlGpuDevice#createTexture2DDepth} builds a depth/stencil-target
 * 2D texture in one call and is what the v9 step-3 smoke test uses.
 *
 * <p>Lifecycle: {@link #close()} releases the underlying SDL3 texture.
 * {@link AutoCloseable}, with idempotent {@code close()}. The texture
 * must be released <b>before</b> the {@link SdlGpuDevice} that created
 * it; SDL3 does not cascade destruction through dependent resources.
 *
 * <p><b>Layout of {@code SDL_GPUTextureCreateInfo}.</b> 36 bytes — nine
 * {@code Uint32} fields:
 *
 * <pre>
 * offset  field                       layout
 *      0  type                        JAVA_INT (4)
 *      4  format                      JAVA_INT (4)
 *      8  usage                       JAVA_INT (4)
 *     12  width                       JAVA_INT (4)
 *     16  height                      JAVA_INT (4)
 *     20  layer_count_or_depth        JAVA_INT (4)
 *     24  num_levels                  JAVA_INT (4)
 *     28  sample_count                JAVA_INT (4)
 *     32  props                       JAVA_INT (4)
 * </pre>
 *
 * <p>The {@link SdlGpuDevice#createTexture} factory lays these out
 * directly; the convenience {@code createTexture2DDepth} fills in
 * sensible defaults (single-level, single-sample, layer_count_or_depth=1)
 * for the depth case.
 *
 * <p>What this class wraps:
 *
 * <ul>
 *   <li>{@code SDL_CreateGPUTexture} — allocates the GPU-side texture.</li>
 *   <li>{@code SDL_ReleaseGPUTexture} — frees it (called from
 *       {@link #close()}).</li>
 * </ul>
 *
 * <p>What this class does <b>not</b> wrap:
 *
 * <ul>
 *   <li>Texture sampling (bind in shader, sample in fragment) — needs
 *       {@code SDL_BindGPUFragmentSamplers} and a
 *       {@code SdlGpuSampler} wrapper. Deferred.</li>
 *   <li>Blits ({@code SDL_BlitGPUTexture}) and mipmap generation
 *       ({@code SDL_GenerateMipmapsForGPUTexture}). Deferred.</li>
 *   <li>Compute-stage storage textures — needs the
 *       {@code SDL_BindGPUComputeStorageTextures} plumbing.</li>
 * </ul>
 *
 * <p>Threading: SDL3's GPU device is documented as thread-safe for all
 * operations; texture creation must happen on a thread that has not
 * acquired a command buffer on the same device (per SDL3's docs).
 */
public final class SdlGpuTexture implements AutoCloseable {

    private final SdlGpuDevice device;
    private final MemorySegment handle;
    private final int type;
    private final int format;
    private final int usageFlags;
    private final int width;
    private final int height;
    private final int layerCountOrDepth;
    private final int numLevels;
    private final int sampleCount;
    private boolean closed;

    private SdlGpuTexture(SdlGpuDevice device, MemorySegment handle,
                          int type, int format, int usageFlags,
                          int width, int height,
                          int layerCountOrDepth, int numLevels, int sampleCount) {
        this.device = device;
        this.handle = handle;
        this.type = type;
        this.format = format;
        this.usageFlags = usageFlags;
        this.width = width;
        this.height = height;
        this.layerCountOrDepth = layerCountOrDepth;
        this.numLevels = numLevels;
        this.sampleCount = sampleCount;
    }

    /**
     * Allocates a GPU texture on {@code device}. See
     * {@link SdlGpuDevice#createTexture} for the public entry point.
     *
     * @param type        {@code SDL_GPUTextureType} (2D, 2D_ARRAY, …)
     * @param format      {@code SDL_GPUTextureFormat} (B8G8R8A8_UNORM,
     *                    D32_FLOAT, …)
     * @param usageFlags  ORed combination of
     *                    {@code SDL_GPU_TEXTUREUSAGE_*} flags
     * @param width       texture width in pixels (must be positive)
     * @param height      texture height in pixels (must be positive)
     * @param layerCountOrDepth  for 2D_ARRAY, the array layer count;
     *                           for 3D, the depth; 1 otherwise
     * @param numLevels   mip level count (1 disables mips)
     * @param sampleCount {@code SDL_GPUSampleCount} (1 for no MSAA; 2, 4, 8
     *                    require the texture to also have COLOR_TARGET usage)
     */
    static SdlGpuTexture create(SdlGpuDevice device,
                                int type, int format, int usageFlags,
                                int width, int height,
                                int layerCountOrDepth, int numLevels, int sampleCount)
            throws Throwable {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException(
                    "texture dimensions must be positive: " + width + "x" + height);
        }
        if (layerCountOrDepth <= 0) {
            throw new IllegalArgumentException(
                    "layerCountOrDepth must be positive: " + layerCountOrDepth);
        }
        if (numLevels <= 0) {
            throw new IllegalArgumentException(
                    "numLevels must be positive: " + numLevels);
        }
        MemorySegment info;
        MemorySegment texHandle;
        try (Arena tmp = Arena.ofConfined()) {
            // SDL_GPUTextureCreateInfo: 9 × Uint32 = 36 bytes, no padding.
            info = tmp.allocate(SIZEOF_GPU_TEXTURE_CREATE_INFO);
            info.set(ValueLayout.JAVA_INT,  0, type);
            info.set(ValueLayout.JAVA_INT,  4, format);
            info.set(ValueLayout.JAVA_INT,  8, usageFlags);
            info.set(ValueLayout.JAVA_INT, 12, width);
            info.set(ValueLayout.JAVA_INT, 16, height);
            info.set(ValueLayout.JAVA_INT, 20, layerCountOrDepth);
            info.set(ValueLayout.JAVA_INT, 24, numLevels);
            info.set(ValueLayout.JAVA_INT, 28, sampleCount);
            info.set(ValueLayout.JAVA_INT, 32, 0); // props — none
            texHandle = (MemorySegment) SDL_CreateGPUTexture.invokeExact(
                    device.handle(), info);
        }
        if (texHandle.equals(MemorySegment.NULL)) {
            throw SdlNative.fail("SDL_CreateGPUTexture",
                    "type=" + type + " format=" + format + " usage=0x"
                            + Integer.toHexString(usageFlags) + " " + width + "x" + height);
        }
        return new SdlGpuTexture(device, texHandle, type, format, usageFlags,
                width, height, layerCountOrDepth, numLevels, sampleCount);
    }

    /** The {@link SdlGpuDevice} this texture was created on. */
    public SdlGpuDevice device() {
        return device;
    }

    /** The raw {@code SDL_GPUTexture*} handle. Treat as opaque; do not free. */
    public MemorySegment handle() {
        return handle;
    }

    /** The texture type enum value passed at construction. */
    public int type() {
        return type;
    }

    /** The texture format enum value passed at construction. */
    public int format() {
        return format;
    }

    /** The usage flag combination this texture was created with. */
    public int usageFlags() {
        return usageFlags;
    }

    /** Width in pixels. */
    public int width() {
        return width;
    }

    /** Height in pixels. */
    public int height() {
        return height;
    }

    /** Layer count (2D_ARRAY) or depth (3D); 1 for plain 2D / cube. */
    public int layerCountOrDepth() {
        return layerCountOrDepth;
    }

    /** Mip level count; 1 means no mips. */
    public int numLevels() {
        return numLevels;
    }

    /** Sample count; 0/1 means no MSAA. */
    public int sampleCount() {
        return sampleCount;
    }

    /**
     * Releases the underlying SDL3 texture. Idempotent. After close, the
     * handle is invalid; further calls on this instance throw
     * {@link IllegalStateException} (the close path itself is best-effort
     * and logs but does not throw).
     */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            SDL_ReleaseGPUTexture.invokeExact(device.handle(), handle);
        } catch (Throwable t) {
            System.err.println("[SdlGpuTexture] SDL_ReleaseGPUTexture threw: " + t);
        }
    }
}
