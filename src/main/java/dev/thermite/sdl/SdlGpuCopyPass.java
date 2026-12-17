package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Java wrapper around an SDL3 {@code SDL_GPUCopyPass*}.
 *
 * <p>Created via {@link SdlGpuCommandBuffer#beginCopyPass()}. Lifetime is
 * bounded: the pass is invalid after {@link #end()}; further calls throw
 * {@link IllegalStateException}. Like {@link SdlGpuCommandBuffer} and
 * {@link SdlGpuRenderPass}, this class is <b>not</b>
 * {@link AutoCloseable} — an SDL3-side error path that wraps the handle
 * in {@code close()} would mask the "submit anyway, the resource is
 * dead" semantic.
 *
 * <p>Available operations on a live copy pass:
 *
 * <ul>
 *   <li>{@link #uploadToBuffer(SdlGpuTransferBuffer, int, SdlGpuBuffer, int, int)} —
 *       encode a CPU-staging → GPU-buffer copy.</li>
 *   <li>{@link #end()} — close the copy pass.</li>
 * </ul>
 *
 * <p>What this class does <b>not</b> yet wrap (deferred):
 *
 * <ul>
 *   <li>{@code SDL_CopyGPUBufferToBuffer} — GPU → GPU buffer copy.</li>
 *   <li>{@code SDL_DownloadFromGPUBuffer} — GPU → transfer-buffer copy.</li>
 *   <li>{@code SDL_BlitGPUTexture} — texture-to-texture region blit.</li>
 *   <li>{@code SDL_DownloadFromGPUTexture} — readback.</li>
 * </ul>
 *
 * <p>{@code SDL_UploadToGPUTexture} (texture upload) is wired by
 * {@link #uploadToTexture(SdlGpuTransferBuffer, int, SdlGpuTexture, int, int, int, int)}
 * which the textured-cube smoke test uses to push a small RGBA8 image
 * onto a sampled cube-face texture.
 */
public final class SdlGpuCopyPass {

    private final SdlGpuCommandBuffer commandBuffer;
    private final MemorySegment handle;
    private boolean ended;

    SdlGpuCopyPass(SdlGpuCommandBuffer commandBuffer, MemorySegment handle) {
        this.commandBuffer = commandBuffer;
        this.handle = handle;
    }

    /**
     * The {@link SdlGpuCommandBuffer} this copy pass was begun from.
     */
    public SdlGpuCommandBuffer commandBuffer() {
        return commandBuffer;
    }

    /**
     * The raw {@code SDL_GPUCopyPass*} handle. Treat as opaque; do not
     * free — SDL3 invalidates it after {@code SDL_EndGPUCopyPass}.
     */
    public MemorySegment handle() {
        return handle;
    }

    /**
     * Encodes an upload from a CPU-side transfer buffer staging area into
     * a real GPU buffer.
     *
     * <p>Three structs are populated and passed to SDL3:
     *
     * <ol>
     *   <li>{@code SDL_GPUTransferBufferLocation} (16 bytes):
     *       {@code [transfer_buffer pointer, offset Uint32]}</li>
     *   <li>{@code SDL_GPUBufferRegion} (16 bytes):
     *       {@code [buffer pointer, offset Uint32, size Uint32]}</li>
     *   <li>{@code SDL_UploadToGPUBuffer} writes the third arg
     *       {@code cycle=false} directly; no struct required.</li>
     * </ol>
     *
     * <p>All three values live in a short-lived {@link Arena#ofConfined()}
     * for the duration of the SDL3 call.
     *
     * <p>The transfer buffer must be mapped (or have been mapped and
     * unmapped after the data was written) before this call; SDL3 reads
     * the staging area at the time of {@code submit()}, not at the time
     * of upload.
     *
     * @param transfer   source transfer buffer (CPU-mapped staging area)
     * @param transferOffset byte offset within the transfer buffer
     * @param target     destination GPU buffer
     * @param targetOffset    byte offset within the target buffer
     * @param sizeBytes  number of bytes to copy (must be positive; must
     *                   fit within both buffers at their respective offsets)
     * @throws IllegalStateException if this pass has already been ended
     */
    public void uploadToBuffer(SdlGpuTransferBuffer transfer, int transferOffset,
                               SdlGpuBuffer target, int targetOffset,
                               int sizeBytes) throws Throwable {
        checkLive();
        if (sizeBytes <= 0) {
            throw new IllegalArgumentException("sizeBytes must be positive: " + sizeBytes);
        }
        try (Arena tmp = Arena.ofConfined()) {
            // SDL_GPUTransferBufferLocation: ADDRESS + Uint32 + 4 pad = 16 bytes.
            MemorySegment loc = tmp.allocate(SdlNative.SIZEOF_GPU_TRANSFER_BUFFER_LOCATION);
            loc.set(ValueLayout.ADDRESS, 0, transfer.handle());
            loc.set(ValueLayout.JAVA_INT, 8, transferOffset);
            // 12..15: padding (already zero from allocate)

            // SDL_GPUBufferRegion: ADDRESS + Uint32 + Uint32 = 16 bytes,
            // no trailing padding (already 8-byte aligned).
            MemorySegment region = tmp.allocate(SdlNative.SIZEOF_GPU_BUFFER_REGION);
            region.set(ValueLayout.ADDRESS, 0, target.handle());
            region.set(ValueLayout.JAVA_INT, 8, targetOffset);
            region.set(ValueLayout.JAVA_INT, 12, sizeBytes);

            SDL_UploadToGPUBuffer.invokeExact(handle, loc, region, false);
        }
    }

    /**
     * Closes the copy pass. After this, the handle is invalid; the parent
     * command buffer can be submitted. Idempotent — second and later
     * calls throw {@link IllegalStateException}.
     */
    public void end() throws Throwable {
        checkLive();
        SDL_EndGPUCopyPass.invokeExact(handle);
        ended = true;
    }

    private void checkLive() {
        if (ended) {
            throw new IllegalStateException(
                    "copy pass already ended; SDL3 invalidates the handle after end()");
        }
    }
}
