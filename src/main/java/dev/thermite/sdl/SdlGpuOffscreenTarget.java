package dev.thermite.sdl;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static dev.thermite.sdl.SdlNative.*;

/**
 * An offscreen colour + depth target that renders one frame and copies the
 * pixels back to caller-owned memory as tightly packed RGBA8.
 *
 * <p>This is the reversible way to get SDL_GPU pixels into a host process that
 * draws with another API. Nothing here touches a window: no swapchain, no
 * {@code SDL_ClaimWindowForGPUDevice}, no {@code CAMetalLayer} on anyone's
 * content view. The render goes into a texture this class allocates, the copy
 * pass reads it into a download transfer buffer, and the fence wait makes the
 * bytes safe to touch on the CPU.
 *
 * <p><b>Colour format.</b> SDL3's swapchain format is {@code B8G8R8A8_UNORM},
 * whose in-memory byte order is BGRA — inconvenient for consumers that expect
 * RGBA (Metal texture views, Minecraft's {@code NativeImage}, PNG writers).
 * So the offscreen target asks for {@code R8G8B8A8_UNORM} when the device
 * supports it as a colour target, and only falls back to BGRA with a swap on
 * the readback path when it does not. Either way callers always receive RGBA.
 *
 * <p><b>Why the download goes into a texture we own.</b> Reading back a
 * swapchain image is unreliable: its usage flags are the platform's business
 * and the image handed out is not necessarily the frame just drawn. A texture
 * created with {@code COLOR_TARGET} usage, rendered into by this class, makes
 * the readback deterministic.
 *
 * <p><b>Two ways to use it.</b> {@link #renderToRgba} is the synchronous one:
 * render, wait, copy, return — simple, and it stalls the calling thread for the
 * length of a GPU frame, which is fine for a test or a screenshot. {@link #submit}
 * plus {@link PendingFrame#readRgba} is the pipelined one: submit a frame, keep
 * the {@link PendingFrame}, and drain it during the <em>next</em> frame. One
 * target cannot do that twice in a row (its download buffer is in use until the
 * fence signals), so a pipelined caller keeps two targets and alternates.
 *
 * <p>One frame in flight is enough to hide the wait on a render loop: the GPU
 * finishes this frame's work while the host draws the next one.
 *
 * <p><b>Threading.</b> Rendering and the fence wait are safe on any thread
 * that has not already acquired a command buffer from the device. In this
 * project that is the client thread, which under {@code -XstartOnFirstThread}
 * is also the macOS main thread.
 */
public final class SdlGpuOffscreenTarget implements AutoCloseable {

    /**
     * Records a scene into an already-open render pass. The pass is cleared and
     * bound to this target before the call; the callback only draws.
     */
    @FunctionalInterface
    public interface SceneRenderer {
        void drawInto(SdlGpuRenderPass pass, int width, int height) throws Throwable;
    }

    /**
     * Receives downloaded pixels while the readback buffer is still mapped.
     * Copy or upload inside the call; the memory is unmapped immediately after
     * it returns.
     */
    @FunctionalInterface
    public interface PixelSink {
        void accept(MemorySegment pixels, int byteSize) throws Throwable;
    }

    private final SdlGpuDevice device;
    private final SdlGpuTexture color;
    private final SdlGpuTexture depth;
    private final SdlGpuTransferBuffer download;
    private final int width;
    private final int height;
    private final int format;
    private final boolean bgra;
    private final int byteSize;
    private boolean closed;
    /** True while a submitted frame owns the download buffer (and its fence). */
    private boolean downloadBusy;

    private SdlGpuOffscreenTarget(SdlGpuDevice device, SdlGpuTexture color,
                                  SdlGpuTexture depth, SdlGpuTransferBuffer download,
                                  int width, int height, int format, boolean bgra) {
        this.device = device;
        this.color = color;
        this.depth = depth;
        this.download = download;
        this.width = width;
        this.height = height;
        this.format = format;
        this.bgra = bgra;
        this.byteSize = Math.multiplyExact(Math.multiplyExact(width, height), 4);
    }

    /**
     * Allocates the colour target, depth target and readback staging buffer.
     *
     * <p>A failed step releases whatever was created before it, so a failure
     * leaks nothing.
     *
     * @param device the device to allocate on
     * @param width  target width in pixels (must be positive)
     * @param height target height in pixels (must be positive)
     */
    public static SdlGpuOffscreenTarget create(SdlGpuDevice device, int width, int height)
            throws Throwable {
        // RGBA first: it makes the readback a straight memcpy for consumers
        // that want RGBA. BGRA is the fallback, and costs a per-pixel swap.
        boolean rgbaSupported = device.supportsTextureFormat(
                SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM,
                SDL_GPU_TEXTURETYPE_2D,
                SDL_GPU_TEXTUREUSAGE_COLOR_TARGET);
        return create(device, width, height, rgbaSupported
                ? SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM
                : SDL_GPU_TEXTUREFORMAT_B8G8R8A8_UNORM);
    }

    /**
     * The same target in a named format, when the device can render into it.
     *
     * <p>This exists so a frame can be measured in the format it is presented in. A pipeline is
     * built for one colour-attachment format, so a twin rendered into a different format needs a
     * second set of pipelines for every layer — and the layers that do not have one silently stop
     * being drawn. Asking for the swapchain's format instead means the same pipelines, the same
     * draw calls, and therefore a picture that is the presented frame rather than a relative of
     * it. If the device cannot render into that format, this falls back to the RGBA target and
     * the caller can compare {@link #format()} against what it asked for.
     *
     * @param wanted the format to use if it can be a colour target, e.g. the swapchain's
     */
    public static SdlGpuOffscreenTarget create(SdlGpuDevice device, int width, int height,
                                               int wanted) throws Throwable {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException(
                    "offscreen size must be positive: " + width + "x" + height);
        }
        int format = wanted;
        if (!device.supportsTextureFormat(wanted, SDL_GPU_TEXTURETYPE_2D,
                SDL_GPU_TEXTUREUSAGE_COLOR_TARGET)) {
            format = device.supportsTextureFormat(SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM,
                    SDL_GPU_TEXTURETYPE_2D, SDL_GPU_TEXTUREUSAGE_COLOR_TARGET)
                    ? SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM
                    : SDL_GPU_TEXTUREFORMAT_B8G8R8A8_UNORM;
        }
        boolean bgra = format == SDL_GPU_TEXTUREFORMAT_B8G8R8A8_UNORM;

        SdlGpuTexture color = null;
        SdlGpuTexture depth = null;
        SdlGpuTransferBuffer download = null;
        try {
            color = device.createTexture(
                    SDL_GPU_TEXTURETYPE_2D,
                    format,
                    SDL_GPU_TEXTUREUSAGE_COLOR_TARGET,
                    width, height,
                    /* layerCountOrDepth= */ 1,
                    /* numLevels=         */ 1,
                    SDL_GPU_SAMPLECOUNT_1);
            depth = device.createTexture2DDepth(width, height);
            download = device.createTransferBuffer(
                    SDL_GPU_TRANSFERBUFFERUSAGE_DOWNLOAD,
                    Math.multiplyExact(Math.multiplyExact(width, height), 4));
        } catch (Throwable t) {
            closeQuietly(download);
            closeQuietly(depth);
            closeQuietly(color);
            throw t;
        }
        return new SdlGpuOffscreenTarget(device, color, depth, download,
                width, height, format, bgra);
    }

    /** Width of the target in pixels. */
    public int width() {
        return width;
    }

    /** Height of the target in pixels. */
    public int height() {
        return height;
    }

    /**
     * The {@code SDL_GPUTextureFormat} of the colour target. A pipeline drawing
     * into this target must be created with the same format.
     */
    public int format() {
        return format;
    }

    /** Number of bytes {@link #renderToRgba} writes: {@code width * height * 4}. */
    public int byteSize() {
        return byteSize;
    }

    /**
     * The colour texture, for a scene that opens a second render pass into it.
     * The handle belongs to this target; do not close it.
     */
    public SdlGpuTexture colourTexture() {
        return color;
    }

    /**
     * The depth texture, for a scene that opens a second render pass into it.
     * The handle belongs to this target; do not close it.
     */
    public SdlGpuTexture depthTexture() {
        return depth;
    }

    /** Human-readable name of an SDL_GPU texture format, for log lines. */
    public static String formatName(int format) {
        if (format == SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM) return "R8G8B8A8_UNORM";
        if (format == SDL_GPU_TEXTUREFORMAT_B8G8R8A8_UNORM) return "B8G8R8A8_UNORM";
        return "format(" + format + ")";
    }

    /**
     * A submitted frame whose readback has not been drained yet.
     *
     * <p>{@link #readRgba} waits for the GPU, so the useful pattern is to
     * submit frame N, then drain frame N−1 during frame N: the wait then costs
     * nothing because the GPU has had a whole host frame to finish. Always
     * close it — the fence is a GPU object and leaks otherwise, and the
     * target's download buffer stays busy until then.
     */
    public final class PendingFrame implements AutoCloseable {

        private final MemorySegment fence;
        private boolean awaited;
        private boolean released;

        private PendingFrame(MemorySegment fence) {
            this.fence = fence;
        }

        /**
         * Blocks until this frame's GPU work is done, maps the readback buffer,
         * and hands the pixels to {@code sink} as RGBA8 (rows packed, first
         * pixel at the top-left).
         *
         * @throws IllegalStateException if this frame has already been closed
         *                               or the target has been closed
         */
        public void readRgba(PixelSink sink) throws Throwable {
            if (released) {
                throw new IllegalStateException("pending frame already released");
            }
            if (closed) {
                throw new IllegalStateException("offscreen target is closed");
            }
            device.waitForFence(fence);
            awaited = true;
            MemorySegment pixels = download.map(false);
            try {
                sink.accept(pixels, byteSize);
            } finally {
                download.unmap();
            }
        }

        /**
         * Releases this frame and frees the target's download buffer for the
         * next {@link #submit}. Idempotent.
         *
         * <p>A frame closed without being drained is waited on first: the GPU
         * may still be writing the download buffer, and putting a new copy into
         * a buffer that is in flight is the kind of use-after-submit SDL3 does
         * not diagnose.
         */
        @Override
        public void close() {
            if (released) return;
            released = true;
            try {
                if (!awaited) {
                    device.waitForFence(fence);
                }
                device.releaseFence(fence);
            } catch (Throwable t) {
                System.err.println("[SdlGpuOffscreenTarget] releasing pending frame failed: " + t);
            } finally {
                downloadBusy = false;
            }
        }
    }

    /**
     * Renders one frame into the target and copies it into {@code dstRgba},
     * blocking until the GPU is done.
     *
     * <p>The simple entry point; {@link #submit} is the pipelined one. On
     * return {@code dstRgba} holds {@link #byteSize()} bytes of RGBA8, rows
     * packed, first pixel at the top-left, ready to hand to an image uploader.
     *
     * @param clear the colour the target is cleared to before {@code scene} draws
     * @param scene the drawing callback, invoked between pass begin and end
     * @param dstRgba destination with at least {@link #byteSize()} writable bytes
     * @throws IllegalArgumentException if {@code dstRgba} is too small
     */
    public void renderToRgba(SdlGpuRenderPass.SdlFColor clear,
                             SceneRenderer scene,
                             MemorySegment dstRgba) throws Throwable {
        if (dstRgba.byteSize() < byteSize) {
            throw new IllegalArgumentException(
                    "destination holds " + dstRgba.byteSize() + " bytes, need " + byteSize);
        }
        try (PendingFrame frame = submit(clear, scene)) {
            frame.readRgba((pixels, size) -> copyToRgba(pixels, dstRgba));
        }
    }

    /**
     * Records and submits one frame — render pass plus download copy pass —
     * and returns without waiting for the GPU.
     *
     * <p>The command buffer is submitted on the error path too: acquiring one
     * and then abandoning it leaves SDL3 believing a buffer is still in flight.
     *
     * @param clear the colour the target is cleared to before {@code scene} draws
     * @param scene the drawing callback, invoked between pass begin and end
     * @throws IllegalStateException if the target has been closed, or if the
     *                               previous frame on this target has not been
     *                               drained and closed yet
     */
    public PendingFrame submit(SdlGpuRenderPass.SdlFColor clear,
                               SceneRenderer scene) throws Throwable {
        if (closed) {
            throw new IllegalStateException("offscreen target is closed");
        }
        if (downloadBusy) {
            // The download buffer is being read by the GPU until the previous
            // frame's fence signals, so encoding another copy into it would
            // race. This is why pipelined callers alternate between two targets.
            throw new IllegalStateException("previous frame on this target is still in flight");
        }
        SdlGpuCommandBuffer cmdbuf = device.acquireCommandBuffer();
        MemorySegment fence;
        try {
            recordFrame(cmdbuf, clear, scene);
            fence = cmdbuf.submitAndAcquireFence();
        } catch (Throwable t) {
            // Return the buffer to SDL3's pool rather than leaking it.
            submitQuietly(cmdbuf);
            throw t;
        }
        downloadBusy = true;
        return new PendingFrame(fence);
    }

    /** Records the render pass and the download copy pass into {@code cmdbuf}. */
    private void recordFrame(SdlGpuCommandBuffer cmdbuf,
                             SdlGpuRenderPass.SdlFColor clear,
                             SceneRenderer scene) throws Throwable {
        SdlGpuRenderPass pass = cmdbuf.beginRenderPass(
                new SdlGpuRenderPass.ColorTargetInfo[] {
                        SdlGpuRenderPass.ColorTargetInfo.forClear(
                                color.handle(), clear.r(), clear.g(), clear.b(), clear.a())
                },
                SdlGpuRenderPass.DepthStencilTargetInfo.forClearDepth(depth.handle(), 1.0f));
        boolean ended = false;
        try {
            scene.drawInto(pass, width, height);
            // A scene may open and end passes of its own on the same target; the
            // handle it was given is then already closed.
            if (!pass.ended()) {
                pass.end();
            }
            ended = true;
        } finally {
            if (!ended && !pass.ended()) {
                endQuietly(pass);
            }
        }

        SdlGpuCopyPass copy = cmdbuf.beginCopyPass();
        boolean copyEnded = false;
        try {
            copy.downloadFromTexture(color, download, 0, 0, 0, width, height);
            copy.end();
            copyEnded = true;
        } finally {
            if (!copyEnded) {
                endQuietly(copy);
            }
        }
    }

    /**
     * Copies the mapped download buffer into {@code dst}, swapping red and blue
     * when the target is BGRA. Alpha is passed through: the scenes rendered
     * here clear to alpha 1, and a caller that wants to composite over
     * something should decide for itself whether to ignore it.
     */
    private void copyToRgba(MemorySegment src, MemorySegment dst) {
        if (!bgra) {
            MemorySegment.copy(src, 0, dst, 0, byteSize);
            return;
        }
        for (int i = 0; i < byteSize; i += 4) {
            dst.set(ValueLayout.JAVA_BYTE, i, src.get(ValueLayout.JAVA_BYTE, i + 2));
            dst.set(ValueLayout.JAVA_BYTE, i + 1L, src.get(ValueLayout.JAVA_BYTE, i + 1L));
            dst.set(ValueLayout.JAVA_BYTE, i + 2L, src.get(ValueLayout.JAVA_BYTE, i));
            dst.set(ValueLayout.JAVA_BYTE, i + 3L, src.get(ValueLayout.JAVA_BYTE, i + 3L));
        }
    }

    private static void submitQuietly(SdlGpuCommandBuffer cmdbuf) {
        try {
            cmdbuf.submit();
        } catch (Throwable t) {
            // Either the submit itself failed or the buffer was already
            // submitted; both are best-effort at this point, and the original
            // exception is the one worth propagating.
            System.err.println("[SdlGpuOffscreenTarget] error-path submit failed: " + t);
        }
    }

    private static void endQuietly(SdlGpuRenderPass pass) {
        try {
            pass.end();
        } catch (Throwable t) {
            System.err.println("[SdlGpuOffscreenTarget] error-path render pass end failed: " + t);
        }
    }

    private static void endQuietly(SdlGpuCopyPass pass) {
        try {
            pass.end();
        } catch (Throwable t) {
            System.err.println("[SdlGpuOffscreenTarget] error-path copy pass end failed: " + t);
        }
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (Exception e) {
            System.err.println("[SdlGpuOffscreenTarget] cleanup failed: " + e);
        }
    }

    /** Releases the transfer buffer, depth target and colour target, in that order. */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        closeQuietly(download);
        closeQuietly(depth);
        closeQuietly(color);
    }
}
