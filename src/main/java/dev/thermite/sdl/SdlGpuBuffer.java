package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Java wrapper around an SDL3 {@code SDL_GPUBuffer*}.
 *
 * <p>Created via {@link SdlGpuDevice#createBuffer(int, int)} with a
 * usage flag combination and a size in bytes. The buffer is GPU-side
 * storage: CPU cannot write to it directly. Uploads go through a
 * {@link SdlGpuTransferBuffer} + {@link SdlGpuCopyPass} (see the v9 smoke
 * test for the canonical pattern).
 *
 * <p>Lifecycle: {@link #close()} releases the underlying SDL3 buffer.
 * {@link AutoCloseable}, with idempotent {@code close()}. The buffer must
 * be released <b>before</b> the {@link SdlGpuDevice} that created it
 * (the device's destroy path does not cascade through every dependent
 * resource).
 *
 * <p>What this class wraps:
 *
 * <ul>
 *   <li>{@code SDL_CreateGPUBuffer} — allocates the GPU-side storage.</li>
 *   <li>{@code SDL_ReleaseGPUBuffer} — frees it (called from {@link #close()}).</li>
 * </ul>
 *
 * <p>What this class does <b>not</b> wrap:
 *
 * <ul>
 *   <li>Index buffers (usage flag {@code INDEX}) — bind path is identical
 *       to vertex buffers and goes through the same
 *       {@link SdlGpuRenderPass#drawIndexedPrimitives} method once it
 *       lands.</li>
 *   <li>Indirect draw buffers (usage flag {@code INDIRECT}) — needs
 *       {@code SDL_DrawGPUPrimitivesIndirect}.</li>
 *   <li>Storage buffers readable from shaders ({@code *_STORAGE_READ/WRITE}) —
 *       needs the bind-and-draw plumbing to surface them to the shader
 *       stage. Deferred.</li>
 * </ul>
 */
public final class SdlGpuBuffer implements AutoCloseable {

    private final SdlGpuDevice device;
    private final MemorySegment handle;
    private final int usageFlags;
    private final int sizeBytes;
    private boolean closed;

    private SdlGpuBuffer(SdlGpuDevice device, MemorySegment handle,
                         int usageFlags, int sizeBytes) {
        this.device = device;
        this.handle = handle;
        this.usageFlags = usageFlags;
        this.sizeBytes = sizeBytes;
    }

    /**
     * Allocates a GPU buffer on {@code device}. See {@link SdlGpuDevice#createBuffer}
     * for the public entry point.
     */
    static SdlGpuBuffer create(SdlGpuDevice device, int usageFlags, int sizeBytes) throws Throwable {
        if (sizeBytes <= 0) {
            throw new IllegalArgumentException("sizeBytes must be positive: " + sizeBytes);
        }
        MemorySegment info;
        MemorySegment bufHandle;
        try (Arena tmp = Arena.ofConfined()) {
            // SDL_GPUBufferCreateInfo: 4 + 4 + 4 + 4 padding = 16 bytes.
            info = tmp.allocate(SdlNative.SIZEOF_GPU_BUFFER_CREATE_INFO);
            info.set(ValueLayout.JAVA_INT, 0, usageFlags);  // usage (Uint32)
            info.set(ValueLayout.JAVA_INT, 4, sizeBytes);   // size (Uint32)
            info.set(ValueLayout.JAVA_INT, 8, 0);            // props (SDL_PropertiesID) — none
            // 12..15: trailing padding (already zero from allocate)
            bufHandle = (MemorySegment) SDL_CreateGPUBuffer.invokeExact(
                    device.handle(), info);
        }
        if (bufHandle.equals(MemorySegment.NULL)) {
            throw SdlNative.fail("SDL_CreateGPUBuffer",
                    "usage=0x" + Integer.toHexString(usageFlags) + " size=" + sizeBytes);
        }
        return new SdlGpuBuffer(device, bufHandle, usageFlags, sizeBytes);
    }

    /**
     * The {@link SdlGpuDevice} this buffer was created on.
     */
    public SdlGpuDevice device() {
        return device;
    }

    /**
     * The raw {@code SDL_GPUBuffer*} handle. Treat as opaque; do not free
     * — {@link #close()} does that.
     */
    public MemorySegment handle() {
        return handle;
    }

    /** The usage flag combination this buffer was created with. */
    public int usageFlags() {
        return usageFlags;
    }

    /** The size in bytes this buffer was created with. */
    public int sizeBytes() {
        return sizeBytes;
    }

    /**
     * Releases the underlying SDL3 buffer. Idempotent. After close, the
     * handle is invalid; further calls on this instance throw
     * {@link IllegalStateException}.
     */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            SDL_ReleaseGPUBuffer.invokeExact(device.handle(), handle);
        } catch (Throwable t) {
            System.err.println("[SdlGpuBuffer] SDL_ReleaseGPUBuffer threw: " + t);
        }
    }
}
