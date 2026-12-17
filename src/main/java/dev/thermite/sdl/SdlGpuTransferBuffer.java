package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Java wrapper around an SDL3 {@code SDL_GPUTransferBuffer*}.
 *
 * <p>Created via {@link SdlGpuDevice#createTransferBuffer(int, int)}. The
 * transfer buffer is a staging area for CPU ↔ GPU data: upload buffers
 * ({@link SdlNative#SDL_GPU_TRANSFERBUFFERUSAGE_UPLOAD}) take writes
 * from the CPU via {@link #map(boolean)}, then the data is copied into
 * real GPU storage (vertex/index buffers, textures) through a
 * {@link SdlGpuCopyPass#uploadToBuffer} call.
 *
 * <p>Lifecycle: {@link #close()} releases the underlying SDL3 transfer
 * buffer. {@link AutoCloseable}, with idempotent {@code close()}.
 *
 * <p>What this class wraps:
 *
 * <ul>
 *   <li>{@code SDL_CreateGPUTransferBuffer} — allocates the staging
 *       storage.</li>
 *   <li>{@code SDL_MapGPUTransferBuffer} — exposes the CPU-writable
 *       memory (called from {@link #map(boolean)}).</li>
 *   <li>{@code SDL_UnmapGPUTransferBuffer} — releases the CPU view
 *       (called from {@link #unmap()}).</li>
 *   <li>{@code SDL_ReleaseGPUTransferBuffer} — frees the staging buffer
 *       (called from {@link #close()}).</li>
 * </ul>
 *
 * <p>The transfer buffer has its own lifetime relative to the copy pass
 * that consumes it: the copy-pass upload reads the data from the
 * staging area, so the transfer buffer must outlive the copy pass but
 * can be unmapped (or even released) once the copy command has been
 * encoded into a command buffer.
 */
public final class SdlGpuTransferBuffer implements AutoCloseable {

    private final SdlGpuDevice device;
    private final MemorySegment handle;
    private final int usage;
    private final int sizeBytes;
    private MemorySegment mappedPtr; // non-null while mapped
    private boolean closed;

    private SdlGpuTransferBuffer(SdlGpuDevice device, MemorySegment handle,
                                int usage, int sizeBytes) {
        this.device = device;
        this.handle = handle;
        this.usage = usage;
        this.sizeBytes = sizeBytes;
    }

    /**
     * Allocates a transfer buffer on {@code device}. See
     * {@link SdlGpuDevice#createTransferBuffer} for the public entry point.
     */
    static SdlGpuTransferBuffer create(SdlGpuDevice device, int usage, int sizeBytes) throws Throwable {
        if (sizeBytes <= 0) {
            throw new IllegalArgumentException("sizeBytes must be positive: " + sizeBytes);
        }
        MemorySegment info;
        MemorySegment handle;
        try (Arena tmp = Arena.ofConfined()) {
            // SDL_GPUTransferBufferCreateInfo: 4 + 4 + 4 + 4 padding = 16 bytes
            // (same layout as SDL_GPUBufferCreateInfo).
            info = tmp.allocate(SdlNative.SIZEOF_GPU_TRANSFER_BUFFER_CREATE_INFO);
            info.set(ValueLayout.JAVA_INT, 0, usage);       // usage (Uint32)
            info.set(ValueLayout.JAVA_INT, 4, sizeBytes);    // size (Uint32)
            info.set(ValueLayout.JAVA_INT, 8, 0);            // props (SDL_PropertiesID) — none
            // 12..15: trailing padding (already zero from allocate)
            handle = (MemorySegment) SDL_CreateGPUTransferBuffer.invokeExact(
                    device.handle(), info);
        }
        if (handle.equals(MemorySegment.NULL)) {
            throw SdlNative.fail("SDL_CreateGPUTransferBuffer",
                    "usage=" + usage + " size=" + sizeBytes);
        }
        return new SdlGpuTransferBuffer(device, handle, usage, sizeBytes);
    }

    /**
     * The {@link SdlGpuDevice} this transfer buffer was created on.
     */
    public SdlGpuDevice device() {
        return device;
    }

    /**
     * The raw {@code SDL_GPUTransferBuffer*} handle. Treat as opaque; do
     * not free — {@link #close()} does that.
     */
    public MemorySegment handle() {
        return handle;
    }

    /** The transfer buffer usage flag (upload or download). */
    public int usage() {
        return usage;
    }

    /** The size in bytes this transfer buffer was created with. */
    public int sizeBytes() {
        return sizeBytes;
    }

    /**
     * Maps the transfer buffer's storage into CPU address space, returning
     * a {@link MemorySegment} of size {@link #sizeBytes()} that can be
     * written to (for upload buffers) or read from (for download).
     *
     * <p><b>Two-step protocol</b>: the {@code SDL_MapGPUTransferBuffer}
     * downcall returns a bare pointer (a segment with {@code byteSize == 0});
     * any read/write against it IOOBEs. We call
     * {@link MemorySegment#reinterpret(long)} with the buffer's size to
     * share the address but with a defined read/write window. The resulting
     * segment inherits the lifetime of the transfer buffer (it points into
     * SDL3-owned memory), so it is automatically invalidated when the
     * transfer buffer is released via {@link #close()} or
     * {@link #unmap()}.
     *
     * @param cycle {@code true} lets SDL3 reuse the buffer's storage
     *              for the next upload cycle (cheaper, but the previous
     *              mapping becomes invalid as soon as the next cycle
     *              starts). {@code false} keeps the mapping stable until
     *              {@link #unmap()} is called. The v9 smoke test uses
     *              {@code false} for the one-shot vertex upload.
     * @return a {@link MemorySegment} of size {@link #sizeBytes()} into
     *         the transfer buffer's storage.
     * @throws IllegalStateException if the buffer is already mapped or
     *         already closed, or if SDL3's {@code SDL_MapGPUTransferBuffer}
     *         returns NULL.
     */
    public MemorySegment map(boolean cycle) throws Throwable {
        if (closed) {
            throw new IllegalStateException("transfer buffer is closed");
        }
        if (mappedPtr != null) {
            throw new IllegalStateException("transfer buffer already mapped");
        }
        MemorySegment ptr = (MemorySegment) SDL_MapGPUTransferBuffer.invokeExact(
                device.handle(), handle, cycle);
        if (ptr.equals(MemorySegment.NULL)) {
            throw SdlNative.fail("SDL_MapGPUTransferBuffer",
                    "usage=" + usage + " size=" + sizeBytes);
        }
        // Reinterpret gives the bare pointer a usable size window that
        // matches the transfer buffer's allocation. The segment points
        // into SDL3-managed memory that lives until unmap/release, so
        // we cache it and let close()/unmap() invalidate it.
        mappedPtr = ptr.reinterpret(sizeBytes);
        return mappedPtr;
    }

    /**
     * Unmaps the transfer buffer. The mapping returned by {@link #map(boolean)}
     * is invalid after this call. Safe to call when not mapped (no-op).
     */
    public void unmap() throws Throwable {
        if (closed) return;
        if (mappedPtr == null) return;
        SDL_UnmapGPUTransferBuffer.invokeExact(device.handle(), handle);
        mappedPtr = null;
    }

    /**
     * Releases the underlying SDL3 transfer buffer. Idempotent. If still
     * mapped, the mapping is implicitly invalidated by SDL3 on release
     * but we clear the cached pointer for clarity.
     */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        mappedPtr = null;
        try {
            SDL_ReleaseGPUTransferBuffer.invokeExact(device.handle(), handle);
        } catch (Throwable t) {
            System.err.println("[SdlGpuTransferBuffer] SDL_ReleaseGPUTransferBuffer threw: " + t);
        }
    }
}
