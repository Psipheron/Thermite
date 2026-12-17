package dev.thermite.sdl;

/**
 * Frame lifecycle helper for swapchain rendering: acquires a command buffer,
 * acquires the swapchain image, keeps a depth texture sized to the swapchain,
 * and submits when the frame closes.
 *
 * <p>Typical use:
 *
 * <pre>{@code
 * try (SdlGpuSwapchain swap = new SdlGpuSwapchain(device, window)) {
 *     while (running) {
 *         try (SdlGpuSwapchain.Frame frame = swap.beginFrame()) {
 *             if (!frame.presentable()) continue;   // window minimised / GPU behind
 *             SdlGpuRenderPass pass = frame.beginRenderPass(0.4f, 0.6f, 0.9f, 1f);
 *             pass.bindGraphicsPipeline(pipeline.handle());
 *             pass.setViewport(0, 0, frame.width(), frame.height(), 0, 1);
 *             mesh.bind(pass);
 *             mesh.draw(pass);
 *             pass.end();
 *         }   // submits here
 *     }
 * }
 * }</pre>
 *
 * <p><b>Why a Frame object rather than a flat begin/end pair.</b> The
 * command buffer must be submitted on every path — including the paths where
 * the swapchain acquire returned nothing, or where a draw threw. Tying
 * submission to {@code close()} makes that automatic under try-with-resources
 * and removes the hand-written error-path submission the smoke test used to
 * carry.
 *
 * <p><b>Depth texture lifetime.</b> One depth texture is retained and reused
 * across frames, reallocated only when the swapchain dimensions change. This
 * matches how the smoke test behaved and avoids a texture create/destroy per
 * frame.
 */
public final class SdlGpuSwapchain implements AutoCloseable {

    private final SdlGpuDevice device;
    private final SdlGpuWindow window;
    private SdlGpuTexture depthTexture;
    private int swapWidth;
    private int swapHeight;
    private boolean closed;

    public SdlGpuSwapchain(SdlGpuDevice device, SdlGpuWindow window) {
        this.device = device;
        this.window = window;
    }

    public SdlGpuDevice device() {
        return device;
    }

    public SdlGpuWindow window() {
        return window;
    }

    /**
     * Depth texture sized to the most recently acquired swapchain image, or
     * {@code null} before the first presentable frame. Callers that need the
     * current depth texture handle (e.g. to build a render pass descriptor
     * after inspecting the frame) can read it here, though
     * {@link Frame#depthTexture()} is usually more convenient.
     */
    public SdlGpuTexture depthTexture() {
        return depthTexture;
    }

    /** Width of the last presented swapchain image, or 0 before the first. */
    public int width() {
        return swapWidth;
    }

    /** Height of the last presented swapchain image, or 0 before the first. */
    public int height() {
        return swapHeight;
    }

    /**
     * Acquires a command buffer and, if the GPU is ready, a swapchain image.
     * The returned {@link Frame} submits its command buffer when closed, so
     * callers should always use try-with-resources.
     *
     * @throws IllegalStateException if the device has been closed
     */
    public Frame beginFrame() throws Throwable {
        if (closed) {
            throw new IllegalStateException("swapchain is closed");
        }
        SdlGpuCommandBuffer cmdbuf = device.acquireCommandBuffer();
        SdlGpuCommandBuffer.SwapchainTexture tex = cmdbuf.waitAndAcquireSwapchainTexture(window);
        if (tex != null) {
            ensureDepth(tex.width(), tex.height());
            swapWidth = tex.width();
            swapHeight = tex.height();
        }
        return new Frame(cmdbuf, tex, depthTexture);
    }

    /**
     * Reallocates the depth texture when the swapchain size changed. Keeping
     * this separate from {@link #beginFrame()} makes the resize path obvious
     * and gives {@link Frame} a stable depth handle for its whole lifetime.
     */
    private void ensureDepth(int width, int height) throws Throwable {
        if (depthTexture != null
                && depthTexture.width() == width
                && depthTexture.height() == height) {
            return;
        }
        SdlGpuTexture old = depthTexture;
        depthTexture = device.createTexture2DDepth(width, height);
        if (old != null) {
            old.close();
        }
    }

    /**
     * Closes the retained depth texture. Must be called before the device is
     * closed; the smoke test's try-with-resources nesting handles ordering.
     */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (depthTexture != null) {
            depthTexture.close();
            depthTexture = null;
        }
    }

    // ── Frame ──────────────────────────────────────────────────────────────

    /**
     * One frame's worth of command buffer plus (optionally) a swapchain image.
     * Closing submits the command buffer and, when the image was presentable,
     * records the frame's final present.
     *
     * <p>{@link #presentable()} is false when the GPU was too far behind to
     * hand out an image (or the window is minimised). In that case the frame
     * still submits — submitting an empty command buffer is how SDL_GPU
     * returns the buffer to the pool — but there is nothing to draw into and
     * {@link #swapchainTexture()} is null.
     */
    public static final class Frame implements AutoCloseable {

        private final SdlGpuCommandBuffer cmdbuf;
        private final SdlGpuCommandBuffer.SwapchainTexture tex;
        private final SdlGpuTexture depth;
        private boolean closed;

        private Frame(SdlGpuCommandBuffer cmdbuf,
                      SdlGpuCommandBuffer.SwapchainTexture tex,
                      SdlGpuTexture depth) {
            this.cmdbuf = cmdbuf;
            this.tex = tex;
            this.depth = depth;
        }

        /** True when this frame has a swapchain image to render into. */
        public boolean presentable() {
            return tex != null;
        }

        /** The underlying command buffer, for uniform pushes and debug labels. */
        public SdlGpuCommandBuffer commandBuffer() {
            return cmdbuf;
        }

        /** The swapchain image descriptor, or {@code null} if not presentable. */
        public SdlGpuCommandBuffer.SwapchainTexture swapchainTexture() {
            return tex;
        }

        /** Width of this frame's swapchain image. Only valid when presentable. */
        public int width() {
            return tex == null ? 0 : tex.width();
        }

        /** Height of this frame's swapchain image. Only valid when presentable. */
        public int height() {
            return tex == null ? 0 : tex.height();
        }

        /**
         * The depth texture sized to this frame, or {@code null} if the
         * frame is not presentable. Stable for the frame's lifetime.
         */
        public SdlGpuTexture depthTexture() {
            return depth;
        }

        /**
         * Begins a render pass writing to this frame's swapchain image and
         * depth texture. The colour target is cleared to {@code clearR/G/B/A}
         * and depth to 1.0 (far plane), matching what the smoke test did.
         *
         * @throws IllegalStateException if the frame is not presentable
         */
        public SdlGpuRenderPass beginRenderPass(
                float clearR, float clearG, float clearB, float clearA) throws Throwable {
            if (tex == null) {
                throw new IllegalStateException(
                        "frame is not presentable; check presentable() before beginning a pass");
            }
            return cmdbuf.beginRenderPass(
                    new SdlGpuRenderPass.ColorTargetInfo[] {
                            SdlGpuRenderPass.ColorTargetInfo.forClear(
                                    tex.texture(), clearR, clearG, clearB, clearA),
                    },
                    depth == null
                            ? null
                            : SdlGpuRenderPass.DepthStencilTargetInfo.forClearDepth(
                                    depth.handle(), 1.0f));
        }

        /**
         * Submits this frame's command buffer now, rather than waiting for
         * {@link #close()}. After this call, {@code close()} is a no-op.
         * Throws on submit failure.
         */
        public void submit() throws Throwable {
            if (closed) return;
            closed = true;
            cmdbuf.submit();
        }

        /**
         * Submits the command buffer if it has not been submitted already.
         * Because this runs during try-with-resources unwinding, failures
         * are reported to stderr rather than thrown — throwing here would
         * replace the exception that caused the unwinding. Call
         * {@link #submit()} explicitly inside the try body when you want
         * submit failures to propagate.
         */
        @Override
        public void close() {
            if (closed) return;
            closed = true;
            try {
                cmdbuf.submit();
            } catch (Throwable t) {
                System.err.println("[SdlGpuSwapchain] frame submit on close failed: " + t);
            }
        }
    }
}
