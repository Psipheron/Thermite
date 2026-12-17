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
 *   <li>{@link #uploadToTexture(SdlGpuTransferBuffer, int, SdlGpuTexture, int, int, int, int)} —
 *       encode a CPU-staging → GPU-texture copy of a tightly-packed
 *       {@code width×height} 2D region at the given mip/level.</li>
 *   <li>{@link #downloadFromTexture(SdlGpuTexture, SdlGpuTransferBuffer, int, int, int, int, int)} —
 *       encode a GPU-texture → CPU-staging copy, for reading rendered pixels
 *       back. Asynchronous: the data is only valid once the submit fence
 *       signals.</li>
 *   <li>{@link #end()} — close the copy pass.</li>
 * </ul>
 *
 * <p>What this class does <b>not</b> yet wrap (deferred):
 *
 * <ul>
 *   <li>{@code SDL_CopyGPUBufferToBuffer} — GPU → GPU buffer copy.</li>
 *   <li>{@code SDL_DownloadFromGPUBuffer} — GPU → transfer-buffer copy.</li>
 *   <li>{@code SDL_BlitGPUTexture} — texture-to-texture region blit.</li>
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
     * Encodes an upload from a CPU-side transfer buffer staging area into
     * a 2D texture's mip-level/array-layer. Two structs are populated and
     * passed to {@code SDL_UploadToGPUTexture}:
     *
     * <ol>
     *   <li>{@code SDL_GPUTextureTransferInfo} (24 bytes, verified by C
     *       probe): {@code transfer_buffer} pointer + 4 Uint32 fields
     *       (offset, pixels_per_row, rows_per_layer) + 4 bytes trailing
     *       padding to 8-byte alignment.</li>
     *   <li>{@code SDL_GPUTextureRegion} (40 bytes, verified by C
     *       probe): {@code texture} pointer + 8 Uint32 fields
     *       (mip_level, layer, x, y, z, w, h, d); no trailing padding.</li>
     * </ol>
     *
     * <p>This overload targets the common <b>tightly-packed 2D region
     * starting at origin (0,0,0)</b> case. It sets
     * {@code pixels_per_row=0} and {@code rows_per_layer=0} in the
     * transfer info — per the {@code SDL_GPUTextureTransferInfo} header
     * comment, these zeroes tell SDL3 the source data is contiguous and
     * let it derive pitch from {@code width × bytes_per_pixel}. It sets
     * {@code x=y=z=0, d=1, w=width, h=height} in the region so the upload
     * covers the full {@code width×height} area at the given mip/level.
     * A future 3D / non-zero-origin / sub-region overload would expose
     * the extra fields; for v9 the smoke test only needs this shape.
     *
     * <p>The transfer buffer must be mapped (or have been mapped and
     * unmapped after the data was written) before this call; SDL3 reads
     * the staging area at the time of {@code submit()}, not at the time
     * of upload.
     *
     * <p>The {@code cycle} flag is passed as {@code false}: the typical
     * v9 case is "upload data and let the GPU keep reading it as a
     * sampled texture for many frames." Setting {@code cycle=true} tells
     * SDL3 the staging buffer is single-use and it may rotate or free
     * the buffer after the upload completes — useful for transient
     * uploads but requires the caller to remap/repopulate the staging
     * area every frame.
     *
     * @param transfer       source transfer buffer (CPU-mapped staging area)
     * @param transferOffset byte offset within the transfer buffer
     * @param target         destination GPU texture
     * @param mipLevel       mip level to write into (0 for base level)
     * @param layer          array-layer index (0 for non-array textures;
     *                       for 2D_ARRAY, the slice; for CUBE, the face
     *                       0..5; for CUBE_ARRAY, the slice×6 + face)
     * @param width          width of the region in pixels (must be &gt; 0)
     * @param height         height of the region in pixels (must be &gt; 0)
     * @throws IllegalStateException if this pass has already been ended
     * @throws IllegalArgumentException if {@code width <= 0} or
     *         {@code height <= 0} or {@code mipLevel < 0} or
     *         {@code layer < 0}
     */
    public void uploadToTexture(SdlGpuTransferBuffer transfer, int transferOffset,
                                SdlGpuTexture target, int mipLevel, int layer,
                                int width, int height) throws Throwable {
        checkLive();
        if (width <= 0) {
            throw new IllegalArgumentException("width must be positive: " + width);
        }
        if (height <= 0) {
            throw new IllegalArgumentException("height must be positive: " + height);
        }
        if (mipLevel < 0) {
            throw new IllegalArgumentException("mipLevel must be >= 0: " + mipLevel);
        }
        if (layer < 0) {
            throw new IllegalArgumentException("layer must be >= 0: " + layer);
        }
        try (Arena tmp = Arena.ofConfined()) {
            // SDL_GPUTextureTransferInfo: 24 bytes total. Both struct
            // pointers live for the duration of the SDL3 call (the arena
            // is closed when the try-with-resources exits, after the
            // invokeExact returns).
            MemorySegment ti = tmp.allocate(SdlNative.SIZEOF_GPU_TEXTURE_TRANSFER_INFO);
            // 0..7: transfer_buffer pointer (ADDRESS)
            ti.set(ValueLayout.ADDRESS, 0, transfer.handle());
            // 8..11: offset (Uint32)
            ti.set(ValueLayout.JAVA_INT, 8, transferOffset);
            // 12..15: pixels_per_row — 0 = contiguous, SDL3 derives pitch
            ti.set(ValueLayout.JAVA_INT, 12, 0);
            // 16..19: rows_per_layer — 0 = contiguous
            ti.set(ValueLayout.JAVA_INT, 16, 0);
            // 20..23: trailing padding to 8-byte alignment (already zero from allocate)

            // SDL_GPUTextureRegion: 40 bytes total. Same arena scope.
            MemorySegment region = tmp.allocate(SdlNative.SIZEOF_GPU_TEXTURE_REGION);
            // 0..7: texture pointer (ADDRESS)
            region.set(ValueLayout.ADDRESS, 0, target.handle());
            // 8..11: mip_level (Uint32)
            region.set(ValueLayout.JAVA_INT, 8, mipLevel);
            // 12..15: layer (Uint32)
            region.set(ValueLayout.JAVA_INT, 12, layer);
            // 16..19: x (Uint32) — origin x, 0 for full-region upload
            region.set(ValueLayout.JAVA_INT, 16, 0);
            // 20..23: y (Uint32) — origin y, 0 for full-region upload
            region.set(ValueLayout.JAVA_INT, 20, 0);
            // 24..27: z (Uint32) — origin z, 0 for 2D texture
            region.set(ValueLayout.JAVA_INT, 24, 0);
            // 28..31: w (Uint32) — region width in pixels
            region.set(ValueLayout.JAVA_INT, 28, width);
            // 32..35: h (Uint32) — region height in pixels
            region.set(ValueLayout.JAVA_INT, 32, height);
            // 36..39: d (Uint32) — region depth (1 for 2D texture)
            region.set(ValueLayout.JAVA_INT, 36, 1);

            SDL_UploadToGPUTexture.invokeExact(handle, ti, region, false);
        }
    }

    /**
     * Encodes a download from a GPU texture region into a CPU-visible
     * transfer buffer. The mirror of
     * {@link #uploadToTexture(SdlGpuTransferBuffer, int, SdlGpuTexture, int, int, int, int)},
     * and note the argument order of the underlying SDL3 call is reversed:
     * {@code SDL_DownloadFromGPUTexture(pass, region, transfer)}.
     *
     * <p><b>The data is not readable yet.</b> SDL3 performs the copy on the
     * GPU timeline, so the transfer buffer's contents are undefined until
     * the command buffer's fence signals. The required sequence is:
     *
     * <ol>
     *   <li>encode the download in a copy pass, {@link #end()} the pass;</li>
     *   <li>submit with
     *       {@link SdlGpuCommandBuffer#submitAndAcquireFence()} and await
     *       the fence;</li>
     *   <li>then {@code map()} the transfer buffer and read the texels.</li>
     * </ol>
     *
     * <p>The downloaded bytes are tightly packed when
     * {@code pixels_per_row}/{@code rows_per_layer} are left 0, i.e.
     * {@code width * height * bytesPerPixel}, with no row padding.
     *
     * @param source         the texture to read from; must have been created
     *                       with an appropriate usage (a swapchain texture
     *                       qualifies — SDL3 keeps a copy path for it)
     * @param transfer       destination transfer buffer, created with
     *                       {@link SdlNative#SDL_GPU_TRANSFERBUFFERUSAGE_DOWNLOAD}
     * @param transferOffset byte offset within the transfer buffer
     * @param mipLevel       mip level to read
     * @param layer          array layer to read (0 for a plain 2D texture)
     * @param width          width of the region in pixels (must be positive)
     * @param height         height of the region in pixels (must be positive)
     * @throws IllegalStateException if this pass has already been ended
     * @throws IllegalArgumentException if any dimension is not positive
     */
    public void downloadFromTexture(SdlGpuTexture source, SdlGpuTransferBuffer transfer,
                                    int transferOffset, int mipLevel, int layer,
                                    int width, int height) throws Throwable {
        checkLive();
        if (width <= 0) {
            throw new IllegalArgumentException("width must be positive: " + width);
        }
        if (height <= 0) {
            throw new IllegalArgumentException("height must be positive: " + height);
        }
        if (mipLevel < 0) {
            throw new IllegalArgumentException("mipLevel must be >= 0: " + mipLevel);
        }
        if (layer < 0) {
            throw new IllegalArgumentException("layer must be >= 0: " + layer);
        }
        try (Arena tmp = Arena.ofConfined()) {
            // SDL_GPUTextureRegion: 40 bytes. Source side here.
            MemorySegment region = tmp.allocate(SdlNative.SIZEOF_GPU_TEXTURE_REGION);
            region.set(ValueLayout.ADDRESS, 0, source.handle());
            region.set(ValueLayout.JAVA_INT, 8, mipLevel);
            region.set(ValueLayout.JAVA_INT, 12, layer);
            region.set(ValueLayout.JAVA_INT, 16, 0);          // x
            region.set(ValueLayout.JAVA_INT, 20, 0);          // y
            region.set(ValueLayout.JAVA_INT, 24, 0);          // z
            region.set(ValueLayout.JAVA_INT, 28, width);
            region.set(ValueLayout.JAVA_INT, 32, height);
            region.set(ValueLayout.JAVA_INT, 36, 1);          // d

            // SDL_GPUTextureTransferInfo: 24 bytes. Destination side.
            MemorySegment ti = tmp.allocate(SdlNative.SIZEOF_GPU_TEXTURE_TRANSFER_INFO);
            ti.set(ValueLayout.ADDRESS, 0, transfer.handle());
            ti.set(ValueLayout.JAVA_INT, 8, transferOffset);
            ti.set(ValueLayout.JAVA_INT, 12, 0);              // pixels_per_row: packed
            ti.set(ValueLayout.JAVA_INT, 16, 0);              // rows_per_layer: packed

            SDL_DownloadFromGPUTexture.invokeExact(handle, region, ti);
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
