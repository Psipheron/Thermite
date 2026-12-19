package dev.thermite.sdl;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * One-shot CPU → GPU upload helpers for the SDL_GPU renderer.
 *
 * <p>SDL_GPU has no direct CPU-writable GPU buffers. Every upload follows the
 * same three-step protocol, which these helpers encapsulate:
 *
 * <ol>
 *   <li>Create a {@link SdlGpuTransferBuffer} large enough for the data.</li>
 *   <li>{@link SdlGpuTransferBuffer#map} it, write the bytes, unmap.</li>
 *   <li>Open a {@link SdlGpuCopyPass} on a fresh command buffer, encode the
 *       copy, end the pass, submit.</li>
 * </ol>
 *
 * <p>Each helper allocates, uploads, and releases its own staging buffer, so
 * callers never hold one across frames. For per-frame dynamic geometry
 * (e.g. chunk meshes that change every tick) a caller-owned persistent
 * staging buffer would be better; that variant can be added when the
 * renderer needs it.
 *
 * <p>All methods block until the upload's command buffer has been submitted,
 * but not until the GPU has finished consuming it. SDL3 keeps the transfer
 * buffer alive internally until the copy completes, so it is safe to release
 * the Java wrapper as soon as the copy pass has been submitted.
 */
public final class SdlGpuUpload {

    private SdlGpuUpload() {}

    // ── Buffers ────────────────────────────────────────────────────────────

    /**
     * Uploads {@code data} into {@code target} as {@code float32} elements.
     * The transfer buffer is sized from {@code data.length}, so the two can
     * never disagree.
     *
     * @param target destination GPU buffer (must have been created with a
     *               vertex or index usage flag)
     * @param data   the floats to upload, copied verbatim
     * @param label  debug label attached to the upload's command buffer
     */
    public static void floats(SdlGpuDevice device, SdlGpuBuffer target,
                              float[] data, String label) throws Throwable {
        int byteCount = data.length * Float.BYTES;
        try (SdlGpuTransferBuffer staging = device.createTransferBuffer(
                SdlNative.SDL_GPU_TRANSFERBUFFERUSAGE_UPLOAD, byteCount)) {
            MemorySegment mapped = staging.map(false);
            try {
                for (int i = 0; i < data.length; i++) {
                    mapped.set(ValueLayout.JAVA_FLOAT, i * (long) Float.BYTES, data[i]);
                }
            } finally {
                staging.unmap();
            }
            copyToBuffer(device, staging, target, byteCount, label);
        }
    }

    /**
     * Uploads {@code data} into {@code target} as {@code uint16} elements.
     * Used for 16-bit index buffers; the smoke test and any chunk mesh with
     * fewer than 65,536 vertices per draw can use this rather than the
     * 32-bit index path.
     */
    public static void shorts(SdlGpuDevice device, SdlGpuBuffer target,
                              short[] data, String label) throws Throwable {
        int byteCount = data.length * Short.BYTES;
        try (SdlGpuTransferBuffer staging = device.createTransferBuffer(
                SdlNative.SDL_GPU_TRANSFERBUFFERUSAGE_UPLOAD, byteCount)) {
            MemorySegment mapped = staging.map(false);
            try {
                for (int i = 0; i < data.length; i++) {
                    mapped.set(ValueLayout.JAVA_SHORT, i * (long) Short.BYTES, data[i]);
                }
            } finally {
                staging.unmap();
            }
            copyToBuffer(device, staging, target, byteCount, label);
        }
    }

    /** Uploads raw bytes into {@code target}. */
    public static void bytes(SdlGpuDevice device, SdlGpuBuffer target,
                             byte[] data, String label) throws Throwable {
        bytes(device, target, 0, data, 0, data.length, label);
    }

    /**
     * Uploads {@code length} bytes from {@code data} starting at {@code offset}.
     *
     * <p>The whole-array version above is this with the whole array, and exists because
     * callers usually have exactly that. The range matters for the whole view, whose
     * vertex array is a reusable scratch buffer that is normally larger than the frame
     * uses. The copy is a bulk {@code MemorySegment.copy} rather than a loop of
     * {@code mapped.set} calls: at 200 MB a rebuild the loop was 200 million bounds-checked
     * writes, and the bulk copy is a {@code memcpy}.
     */
    public static void bytes(SdlGpuDevice device, SdlGpuBuffer target, int targetOffset,
                             byte[] data, int offset, int length, String label) throws Throwable {
        try (SdlGpuTransferBuffer staging = device.createTransferBuffer(
                SdlNative.SDL_GPU_TRANSFERBUFFERUSAGE_UPLOAD, length)) {
            MemorySegment mapped = staging.map(false);
            try {
                MemorySegment.copy(MemorySegment.ofArray(data), offset, mapped, 0, length);
            } finally {
                staging.unmap();
            }
            copyToBuffer(device, staging, target, targetOffset, length, label);
        }
    }

    // ── Textures ───────────────────────────────────────────────────────────

    /**
     * Uploads tightly-packed RGBA8 pixels into a 2D texture's mip level 0.
     * {@code pixels} must be exactly {@code width * height * 4} bytes,
     * left-to-right and top-to-bottom.
     *
     * @param pixels raw RGBA8 bytes
     */
    public static void rgba8Texture(SdlGpuDevice device, SdlGpuTexture target,
                                    byte[] pixels, int width, int height,
                                    String label) throws Throwable {
        int expected = width * height * 4;
        if (pixels.length != expected) {
            throw new IllegalArgumentException(
                    "RGBA8 upload needs exactly " + expected + " bytes for "
                    + width + "x" + height + ", got " + pixels.length);
        }
        try (SdlGpuTransferBuffer staging = device.createTransferBuffer(
                SdlNative.SDL_GPU_TRANSFERBUFFERUSAGE_UPLOAD, expected)) {
            MemorySegment mapped = staging.map(false);
            try {
                for (int i = 0; i < expected; i++) {
                    mapped.set(ValueLayout.JAVA_BYTE, i, pixels[i]);
                }
            } finally {
                staging.unmap();
            }
            copyToTexture(device, staging, target, 0, 0, width, height, label);
        }
    }

    // ── Generic escape hatches ─────────────────────────────────────────────

    /**
     * Encodes one buffer-to-buffer copy in a one-shot command buffer. Use
     * this directly when you already hold a mapped-then-unmapped staging
     * buffer (e.g. persistent per-frame uploads) and don't want
     * {@link #floats}'s allocation.
     */
    public static void copyToBuffer(SdlGpuDevice device,
                                    SdlGpuTransferBuffer staging, SdlGpuBuffer target,
                                    int byteCount, String label) throws Throwable {
        copyToBuffer(device, staging, target, 0, byteCount, label);
    }

    /** As above, into the target at {@code targetOffset}. */
    public static void copyToBuffer(SdlGpuDevice device,
                                    SdlGpuTransferBuffer staging, SdlGpuBuffer target,
                                    int targetOffset, int byteCount, String label)
            throws Throwable {
        SdlGpuCommandBuffer cmdbuf = device.acquireCommandBuffer();
        try {
            SdlGpuCopyPass copy = cmdbuf.beginCopyPass();
            try {
                copy.uploadToBuffer(staging, 0, target, targetOffset, byteCount);
                copy.end();
            } catch (Throwable t) {
                closeQuietly(copy, "copy pass");
                throw t;
            }
            cmdbuf.insertDebugLabel(label);
            cmdbuf.submit();
        } catch (Throwable t) {
            submitQuietly(cmdbuf);
            throw t;
        }
    }

    /**
     * Encodes one texture upload from an already-staged transfer buffer.
     * Counterpart of {@link #copyToBuffer} for the texture path.
     */
    public static void copyToTexture(SdlGpuDevice device,
                                     SdlGpuTransferBuffer staging, SdlGpuTexture target,
                                     int mipLevel, int layer, int width, int height,
                                     String label) throws Throwable {
        SdlGpuCommandBuffer cmdbuf = device.acquireCommandBuffer();
        try {
            SdlGpuCopyPass copy = cmdbuf.beginCopyPass();
            try {
                copy.uploadToTexture(staging, 0, target, mipLevel, layer, width, height);
                copy.end();
            } catch (Throwable t) {
                closeQuietly(copy, "copy pass");
                throw t;
            }
            cmdbuf.insertDebugLabel(label);
            cmdbuf.submit();
        } catch (Throwable t) {
            submitQuietly(cmdbuf);
            throw t;
        }
    }

    // ── Error-path helpers ──────────────────────────────────────────────────

    /**
     * Ends a copy pass during exception unwinding without masking the
     * original failure. A pass left open would block later command-buffer
     * submissions, so we always try to close it.
     */
    private static void closeQuietly(SdlGpuCopyPass copy, String what) {
        try {
            copy.end();
        } catch (Throwable endErr) {
            System.err.println("[SdlGpuUpload] " + what + ".end() on error path failed: " + endErr);
        }
    }

    /**
     * Submits a command buffer during exception unwinding. Submitting frees
     * the command buffer for reuse; skipping it would leak the handle.
     */
    private static void submitQuietly(SdlGpuCommandBuffer cmdbuf) {
        try {
            cmdbuf.submit();
        } catch (Throwable submitErr) {
            System.err.println("[SdlGpuUpload] cmdbuf.submit() on error path failed: " + submitErr);
        }
    }
}
