package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Java wrapper around an SDL3 {@code SDL_GPUCommandBuffer*}.
 *
 * <p>Acquired via {@link SdlGpuDevice#acquireCommandBuffer()}. Lifetime is
 * bounded: the buffer is invalid after {@link #submit()} (success or
 * failure) per SDL3's docs. After submit, the only legal operation is
 * dropping the reference; further calls throw
 * {@link IllegalStateException}.
 *
 * <p>Available operations on a live buffer:
 *
 * <ul>
 *   <li>{@link #acquireSwapchainTexture(SdlGpuWindow)} — get the next
 *       swapchain image. Returns {@code null} when too many frames are in
 *       flight (a normal wait state per SDL3's docs, not an error); throws
 *       on {@code SDL_GetError}-level failures.</li>
 *   <li>{@link #waitAndAcquireSwapchainTexture(SdlGpuWindow)} — blocking
 *       variant; returns once the swapchain has a free image, which gives
 *       clean per-frame pacing in a render loop.</li>
 *   <li>{@link #beginRenderPass(SdlGpuRenderPass.ColorTargetInfo[])} or
 *       {@link #beginRenderPass(SdlGpuRenderPass.ColorTargetInfo[], SdlGpuRenderPass.DepthStencilTargetInfo)} —
 *       open a render pass with one or more colour targets and an
 *       optional depth/stencil target. Returns an
 *       {@link SdlGpuRenderPass}; the parent buffer cannot begin another
 *       render pass until this one is ended.</li>
 *   <li>{@link #insertDebugLabel(String)} — diagnostic marker visible in
 *       Metal's GPU capture and SDL's debug log. Always succeeds or throws
 *       on the underlying {@code SDL_InsertGPUDebugLabel} failure.</li>
 *   <li>{@link #submit()} — submit to the GPU. The buffer is invalid
 *       after this returns.</li>
 * </ul>
 *
 * <p>Future operations to add when the renderer needs them:
 * {@code SDL_GenerateMipmapsForGPUTexture}, {@code SDL_BlitGPUTexture},
 * texture-sampler binds, etc. Pipeline / shader / sampler / buffer / texture
 * wrappers all exist; the smoke test uses them to render a rotating depth-
 * tested cube.
 */
public final class SdlGpuCommandBuffer {

    private final SdlGpuDevice device;
    private final MemorySegment handle;
    private boolean submitted;

    SdlGpuCommandBuffer(SdlGpuDevice device, MemorySegment handle) {
        this.device = device;
        this.handle = handle;
    }

    /**
     * The {@link SdlGpuDevice} this command buffer was acquired from.
     */
    public SdlGpuDevice device() {
        return device;
    }

    /**
     * The raw {@code SDL_GPUCommandBuffer*} handle. Treat as opaque; do not
     * free — the SDL3 device owns it and it is invalid after submit.
     */
    public MemorySegment handle() {
        return handle;
    }

    /**
     * Acquire the next swapchain texture for {@code window}. Returns a
     * small record holding the texture handle and the size.
     *
     * <p><b>Three states.</b>
     *
     * <ul>
     *   <li><b>Normal success</b>: returns a {@link SwapchainTexture} with
     *       a non-null {@code texture}. The texture is owned by SDL3 and
     *       must not be freed; it is valid only for the lifetime of this
     *       command buffer (i.e. until {@link #submit()}).</li>
     *   <li><b>Wait state</b>: returns {@code null}. SDL3 fills the texture
     *       out-param with NULL when too many frames are in flight; this is
     *       not an error. The caller should skip the present for this
     *       frame, {@link #submit()} the (empty) command buffer, and try
     *       again next frame.</li>
     *   <li><b>Error</b>: throws {@link IllegalStateException} with the
     *       SDL3 last-error string.</li>
     * </ul>
     *
     * <p>Per SDL3's docs, this must be called from the thread that created
     * the window.
     *
     * @throws IllegalStateException if the SDL3 call fails.
     */
    public SwapchainTexture acquireSwapchainTexture(SdlGpuWindow window) throws Throwable {
        checkLive();
        return acquireSwapchainTexture(window, false);
    }

    /**
     * Blocking variant of {@link #acquireSwapchainTexture(SdlGpuWindow)}.
     * Calls {@code SDL_WaitAndAcquireGPUSwapchainTexture} instead of the
     * non-waiting variant, so the call does not return until the swapchain
     * has a free image to give us — i.e. the GPU has consumed the previous
     * frame's submission.
     *
     * <p>Use this in a fixed-N-frame render loop where you want one
     * iteration to correspond to one presented frame. With the non-waiting
     * variant, the renderer can outrun the swapchain and burn through all
     * pending images, at which point every subsequent acquire returns
     * NULL — the loop keeps "succeeding" but no frames are actually drawn.
     *
     * <p>Same three-state return semantics as the non-waiting variant.
     * Notably the "wait state" (true + NULL texture) is still reachable
     * here if the window is minimised / occluded — the function will block
     * for a swapchain image but will still return early when one is not
     * actually presentable.
     */
    public SwapchainTexture waitAndAcquireSwapchainTexture(SdlGpuWindow window) throws Throwable {
        checkLive();
        return acquireSwapchainTexture(window, true);
    }

    /**
     * Shared implementation for the waiting + non-waiting swapchain
     * acquires. The {@code wait} flag picks which downcall to invoke;
     * the out-param decoding + error handling is identical for both.
     */
    private SwapchainTexture acquireSwapchainTexture(SdlGpuWindow window, boolean wait) throws Throwable {
        // The texture pointer is owned by SDL3 and valid only until submit,
        // so we can stash the out-params in a confined arena that lives
        // until submit() — but the simplest approach is a per-call arena
        // here. The texture MemorySegment itself does not need to live past
        // the return because callers re-derive any data they need before
        // submit (typically by binding it to a render pass).
        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment texPtrSlot = tmp.allocate(ValueLayout.ADDRESS);
            MemorySegment wSlot = tmp.allocate(ValueLayout.JAVA_INT);
            MemorySegment hSlot = tmp.allocate(ValueLayout.JAVA_INT);
            // Pre-zero so a "true return + NULL out-param" is unambiguous
            // from "false return + undefined out-param".
            texPtrSlot.set(ValueLayout.ADDRESS, 0, MemorySegment.NULL);

            MethodHandle mh = wait
                    ? SDL_WaitAndAcquireGPUSwapchainTexture
                    : SDL_AcquireGPUSwapchainTexture;
            String opName = wait
                    ? "SDL_WaitAndAcquireGPUSwapchainTexture"
                    : "SDL_AcquireGPUSwapchainTexture";

            boolean ok = (boolean) mh.invokeExact(
                    handle, window.handle(), texPtrSlot, wSlot, hSlot);
            if (!ok) {
                throw SdlNative.fail(opName, "window=" + window.handle());
            }

            MemorySegment tex = texPtrSlot.get(ValueLayout.ADDRESS, 0);
            if (tex.equals(MemorySegment.NULL)) {
                return null; // wait state — too many frames in flight (or window minimised)
            }
            int w = wSlot.get(ValueLayout.JAVA_INT, 0);
            int h = hSlot.get(ValueLayout.JAVA_INT, 0);
            return new SwapchainTexture(tex, w, h);
        }
    }

    /**
     * Inserts a debug marker into this command buffer. Visible in Metal's
     * GPU capture and SDL3's debug log when debug-mode is enabled. Cheap
     * (single allocation in a confined arena).
     *
     * @param label human-readable marker; stored as UTF-8 in native memory
     *              for the duration of the SDL3 call.
     * @throws IllegalStateException if the buffer has already been submitted.
     */
    public void insertDebugLabel(String label) throws Throwable {
        checkLive();
        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment labelStr = tmp.allocateFrom(label);
            SDL_InsertGPUDebugLabel.invokeExact(handle, labelStr);
        }
    }

    /**
     * Pushes a small block of constant data to the vertex stage. This is
     * the per-draw uniform path — SDL3 owns the storage, so the caller
     * does <b>not</b> need to keep the buffer alive past submit; the
     * supplied {@code data} segment only needs to be valid for the
     * duration of this call.
     *
     * <p>For a column-major MVP matrix the typical payload is 16 floats
     * (64 bytes). The shader-side declaration must match:
     *
     * <pre>
     * vertex MyOut vsMain(MyIn in [[stage_in]],
     *                    constant float4x4&amp; mvp [[buffer(0)]]) {
     *   // ...
     * }
     * </pre>
     *
     * <p>and the corresponding {@code SDL_GPUShaderCreateInfo.num_uniform_buffers}
     * must be set to at least {@code slot + 1} at shader-creation time.
     * The v9 step-2 smoke test wires all three pieces together (shader +
     * {@link SdlGpuShader#create} + this push).
     *
     * <p>The push call itself does <b>not</b> bind to a specific draw or
     * pipeline; the data is consumed by the next vertex draw issued after
     * this call (within the same command buffer). Push the uniform, then
     * {@code bindGraphicsPipeline + draw*} — order matters.
     *
     * @param slot       the shader's uniform-buffer slot index (0 for the
     *                   first {@code [[buffer(0)]]} argument in the shader)
     * @param data       the data to push; must be at least {@code lengthBytes}
     *                   long and aligned for the GPU's consumption
     *                   (column-major float4x4 is fine at 4-byte alignment;
     *                   no extra padding needed from Java)
     * @param lengthBytes number of bytes to copy; SDL3 enforces no specific
     *                    upper bound but values ≪ 64 KB are typical
     * @throws IllegalStateException if the buffer has already been submitted
     */
    public void pushVertexUniformData(int slot, MemorySegment data, int lengthBytes) throws Throwable {
        checkLive();
        if (data == null) {
            throw new NullPointerException("data");
        }
        SDL_PushGPUVertexUniformData.invokeExact(handle, slot, data, lengthBytes);
    }

    /**
     * Pushes uniform data to a fragment-stage slot. Same contract as
     * {@link #pushVertexUniformData}: the slot is the fragment shader's
     * {@code [[buffer(slot)]]} index, the stage has its own slot space, and the
     * push applies to the next indexed draws in this command buffer.
     *
     * @param slot        the fragment shader's uniform-buffer slot index
     * @param data        the data to push, laid out per std140
     * @param lengthBytes number of bytes to copy
     * @throws IllegalStateException if the buffer has already been submitted
     */
    public void pushFragmentUniformData(int slot, MemorySegment data, int lengthBytes)
            throws Throwable {
        checkLive();
        if (data == null) {
            throw new NullPointerException("data");
        }
        SDL_PushGPUFragmentUniformData.invokeExact(handle, slot, data, lengthBytes);
    }

    /**
     * Fills every mip level above zero of {@code texture} from level zero.
     *
     * <p>The texture must have been created with more than one level and with
     * {@code SDL_GPU_TEXTUREUSAGE_SAMPLER}. The work runs on the GPU timeline of this
     * command buffer, so the levels are only readable once it has been submitted (and,
     * for a one-shot startup upload, waited on).
     *
     * @param texture the texture whose mips to generate
     * @throws IllegalStateException if this pass has already been ended
     */
    public void generateMipmaps(SdlGpuTexture texture) throws Throwable {
        checkLive();
        if (texture == null) {
            throw new NullPointerException("texture");
        }
        SDL_GenerateMipmapsForGPUTexture.invokeExact(handle, texture.handle());
    }

    /**
     * Submits this command buffer to the GPU. After submit, this object is
     * invalid and any further method call throws {@link IllegalStateException}.
     *
     * @throws IllegalStateException if submission fails (the SDL3 error
     *         string is included) or if this buffer was already submitted.
     */
    public void submit() throws Throwable {
        checkLive();
        if (!(boolean) SDL_SubmitGPUCommandBuffer.invokeExact(handle)) {
            throw SdlNative.fail("SDL_SubmitGPUCommandBuffer", "device=" + device.driver());
        }
        submitted = true;
    }

    /**
     * Submits this command buffer and returns a fence that signals when the
     * GPU has finished the submitted work. Like {@link #submit()}, the buffer
     * is invalid afterwards.
     *
     * <p>This is the only correct way to submit a command buffer whose copy
     * pass performs a download: {@code SDL_DownloadFromGPUTexture} runs on the
     * GPU timeline, so the transfer buffer's contents are undefined until the
     * fence signals. Use {@link #waitForFence(MemorySegment)} to block on it.
     *
     * <p>The caller owns the returned fence and must release it with
     * {@link SdlNative#SDL_ReleaseGPUFence}; leaking fences leaks GPU memory.
     *
     * @return the {@code SDL_GPUFence*}, never null
     * @throws IllegalStateException if submission fails
     */
    public MemorySegment submitAndAcquireFence() throws Throwable {
        checkLive();
        MemorySegment fence = (MemorySegment) SDL_SubmitGPUCommandBufferAndAcquireFence
                .invokeExact(handle);
        submitted = true;
        if (fence.equals(MemorySegment.NULL)) {
            throw SdlNative.fail("SDL_SubmitGPUCommandBufferAndAcquireFence",
                    "device=" + device.driver());
        }
        return fence;
    }

    /**
     * Blocks until {@code fence} signals, i.e. until the GPU has finished the
     * work submitted alongside it.
     *
     * <p>Blocking the render thread stalls the frame, so this is only
     * appropriate for diagnostic readback and for the occasional screenshot —
     * not for a steady-state render path. Delegates to
     * {@link SdlGpuDevice#waitForFence(MemorySegment)}, which can also be
     * called without a live command buffer.
     *
     * @param fence the fence previously returned by {@link #submitAndAcquireFence()}
     * @throws IllegalStateException if the wait fails
     */
    public void waitForFence(MemorySegment fence) throws Throwable {
        device.waitForFence(fence);
    }

    /**
     * Begins a render pass with the given colour targets and an optional
     * depth/stencil target. The convenience overload
     * {@link #beginRenderPass(SdlGpuRenderPass.ColorTargetInfo[])} calls
     * this with a {@code null} depth target.
     *
     * <p>Allocates a short-lived {@link Arena#ofConfined()} for both
     * descriptor arrays; both the colour-target
     * {@link SdlGpuRenderPass.ColorTargetInfo#writeTo} writes and the
     * depth-target {@link SdlGpuRenderPass.DepthStencilTargetInfo#writeTo}
     * write live for exactly the duration of
     * {@code SDL_BeginGPURenderPass}, which copies what it needs. The
     * arena is closed before this method returns.
     *
     * <p>The returned {@link SdlGpuRenderPass} is invalid after
     * {@link SdlGpuRenderPass#end()}, and this command buffer cannot
     * begin another render pass until its current one ends.
     *
     * @param colorTargets   one or more colour target descriptors; the
     *                       array's contents are copied into native memory
     *                       before the SDL3 call. Empty arrays are not
     *                       useful — SDL3 expects at least one target.
     * @param depthTarget    {@code null} for no depth/stencil attachment,
     *                       or a {@link SdlGpuRenderPass.DepthStencilTargetInfo}
     *                       for the depth attachment (v9 step-3+).
     * @return the new render pass handle.
     * @throws IllegalStateException if the buffer is already submitted or
     *         if {@code SDL_BeginGPURenderPass} fails.
     */
    public SdlGpuRenderPass beginRenderPass(
            SdlGpuRenderPass.ColorTargetInfo[] colorTargets,
            SdlGpuRenderPass.DepthStencilTargetInfo depthTarget) throws Throwable {
        checkLive();
        if (colorTargets.length == 0) {
            throw new IllegalArgumentException(
                    "beginRenderPass requires at least one color target");
        }
        MemorySegment passHandle;
        try (Arena tmp = Arena.ofConfined()) {
            // Colour target array.
            MemorySegment colorArray = tmp.allocate(
                    SdlNative.SIZEOF_GPU_COLOR_TARGET_INFO * colorTargets.length);
            for (int i = 0; i < colorTargets.length; i++) {
                MemorySegment element = colorTargets[i].writeTo(tmp);
                MemorySegment.copy(element, 0, colorArray,
                        i * SdlNative.SIZEOF_GPU_COLOR_TARGET_INFO,
                        SdlNative.SIZEOF_GPU_COLOR_TARGET_INFO);
            }
            // Depth/stencil target — optional, lays out to a single struct
            // when present and is NULL otherwise. The whole allocation is
            // dropped when the arena closes.
            MemorySegment depthPtr;
            if (depthTarget == null) {
                depthPtr = MemorySegment.NULL;
            } else {
                depthPtr = depthTarget.writeTo(tmp);
            }
            passHandle = (MemorySegment) SDL_BeginGPURenderPass.invokeExact(
                    handle, colorArray, colorTargets.length, depthPtr);
        }
        if (passHandle.equals(MemorySegment.NULL)) {
            throw SdlNative.fail("SDL_BeginGPURenderPass",
                    "targets=" + colorTargets.length
                            + (depthTarget != null ? " +depth" : ""));
        }
        return new SdlGpuRenderPass(this, passHandle);
    }

    /**
     * Begins a render pass with the given colour targets and no
     * depth/stencil target. Delegates to
     * {@link #beginRenderPass(SdlGpuRenderPass.ColorTargetInfo[], SdlGpuRenderPass.DepthStencilTargetInfo)}
     * with a {@code null} depth target. Kept as a convenience for the
     * no-depth case (e.g. sky / full-screen blits); most production
     * rendering will want the depth-target overload.
     *
     * @param colorTargets one or more colour target descriptors
     * @return the new render pass handle
     * @throws IllegalStateException if the buffer is already submitted or
     *         if {@code SDL_BeginGPURenderPass} fails.
     */
    public SdlGpuRenderPass beginRenderPass(
            SdlGpuRenderPass.ColorTargetInfo[] colorTargets) throws Throwable {
        return beginRenderPass(colorTargets, null);
    }

    /**
     * Begins a copy pass for transferring data between GPU resources (and
     * between transfer buffers and GPU buffers). Returns an
     * {@link SdlGpuCopyPass} that exposes {@link SdlGpuCopyPass#uploadToBuffer}
     * for staging-area → vertex-buffer uploads and {@link SdlGpuCopyPass#end()}
     * to close the pass.
     *
     * <p>A copy pass cannot be nested with a render pass on the same
     * command buffer. The returned pass is invalid after
     * {@link SdlGpuCopyPass#end()}; this command buffer cannot begin
     * another pass (copy or render) until the current one is closed.
     *
     * @return the new copy pass handle.
     * @throws IllegalStateException if the buffer is already submitted or
     *         if {@code SDL_BeginGPUCopyPass} fails.
     */
    public SdlGpuCopyPass beginCopyPass() throws Throwable {
        checkLive();
        MemorySegment passHandle = (MemorySegment) SDL_BeginGPUCopyPass.invokeExact(handle);
        if (passHandle.equals(MemorySegment.NULL)) {
            throw SdlNative.fail("SDL_BeginGPUCopyPass",
                    "device=" + device.driver());
        }
        return new SdlGpuCopyPass(this, passHandle);
    }

    private void checkLive() {
        if (submitted) {
            throw new IllegalStateException(
                    "command buffer already submitted; SDL3 invalidates the handle after submit");
        }
    }

    /**
     * Swapchain image returned by {@link #acquireSwapchainTexture(SdlGpuWindow)}.
     *
     * <p>The texture handle is opaque (it is an SDL3-managed
     * {@code SDL_GPUTexture*}) and is valid only until the originating
     * command buffer's {@code submit()} is called. Bind it to a render
     * pass before submit; do not retain the reference past the submit
     * boundary.
     */
    public record SwapchainTexture(MemorySegment texture, int width, int height) {

        /** True when this represents a real swapchain image; false for the wait state. */
        public boolean isPresent() {
            return !texture.equals(MemorySegment.NULL);
        }
    }
}
