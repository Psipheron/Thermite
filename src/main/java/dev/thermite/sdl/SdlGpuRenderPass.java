package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Java wrapper around an SDL3 {@code SDL_GPURenderPass*}.
 *
 * <p>Created via {@link SdlGpuCommandBuffer#beginRenderPass(SdlGpuRenderPass.ColorTargetInfo[])}
 * or {@link SdlGpuCommandBuffer#beginRenderPass(SdlGpuRenderPass.ColorTargetInfo[], SdlGpuRenderPass.DepthStencilTargetInfo)}.
 * Like {@link SdlGpuCommandBuffer}, a render pass is invalid after
 * {@link #end()} per SDL3's docs; subsequent calls throw
 * {@link IllegalStateException}. The class is <b>not</b>
 * {@link AutoCloseable} for the same reason.
 *
 * <p>Available operations on a live render pass:
 *
 * <ul>
 *   <li>{@link #bindGraphicsPipeline(MemorySegment)} — bind a graphics
 *       pipeline. Takes a raw {@code SDL_GPUGraphicsPipeline*} handle;
 *       callers that hold an {@link SdlGpuGraphicsPipeline} pass
 *       {@link SdlGpuGraphicsPipeline#handle()}. Pass
 *       {@link MemorySegment#NULL} to unbind.</li>
 *   <li>{@link #setViewport(float, float, float, float, float, float)} —
 *       install a rasterizer viewport on this pass. <b>Required</b> after
 *       {@code beginRenderPass}; without it every draw rasterizes into a
 *       zero-area rectangle (Metal has no default viewport).</li>
 *   <li>{@link #bindVertexBuffers(int, SdlGpuBuffer...)} — bind vertex
 *       buffers to the first slot and onward. Pitch, attribute formats,
 *       and stride come from the pipeline's vertex-input state.</li>
 *   <li>{@link #bindIndexBuffer(SdlGpuBuffer, int, int)} — bind an index
 *       buffer with an offset and an element size ({@link SdlNative#SDL_GPU_INDEXELEMENTSIZE_16BIT}
 *       or {@link SdlNative#SDL_GPU_INDEXELEMENTSIZE_32BIT}).</li>
 *   <li>{@link #bindFragmentSamplers(int, TextureSamplerBinding...)} —
 *       bind one or more (texture, sampler) pairs to the fragment stage's
 *       sampler slots starting at {@code firstSlot}. The v9 textured-cube
 *       smoke test uses the {@code (SdlGpuTexture, SdlGpuSampler)}
 *       convenience overload to expose its checkerboard pattern to the
 *       fragment shader. Fragment-sampler slot range is independent of
 *       the vertex-sampler range; the shader declares the count via
 *       {@code SDL_GPUShaderCreateInfo.num_samplers} at creation time.</li>
 *   <li>{@link #drawPrimitives(int, int, int, int)} — non-indexed draw.
 *       Equivalent to {@code SDL_DrawGPUPrimitives} with named parameters.</li>
 *   <li>{@link #drawIndexedPrimitives(int, int, int, int, int)} — indexed
 *       draw (the smoke test uses this).</li>
 *   <li>{@link #end()} — close the render pass. The handle is invalid
 *       afterwards; the parent command buffer can be submitted.</li>
 * </ul>
 *
 * <p><b>Layout of {@code SDL_GPUColorTargetInfo}.</b> The C struct
 * ({@code SDL_gpu.h} lines 2020-2041 in SDL3.4.14) is 64 bytes. The
 * {@link ColorTargetInfo} record mirrors its fields; {@link #writeTo} lays
 * them out into native memory with the SDL3 layout, including the trailing
 * padding bytes that SDL3 expects. The offset table:
 *
 * <pre>
 * offset  field                     layout
 *      0  texture                   ADDRESS (8)
 *      8  mip_level                 JAVA_INT (4)
 *     12  layer_or_depth_plane      JAVA_INT (4)
 *     16  clear_color (SDL_FColor)  4 × JAVA_FLOAT (16)
 *     32  load_op                   JAVA_INT (4)
 *     36  store_op                  JAVA_INT (4)
 *     40  resolve_texture           ADDRESS (8)
 *     48  resolve_mip_level         JAVA_INT (4)
 *     52  resolve_layer             JAVA_INT (4)
 *     56  cycle                     JAVA_BOOLEAN (1)
 *     57  cycle_resolve_texture     JAVA_BOOLEAN (1)
 *     58  padding1                  JAVA_BYTE (1)
 *     59  padding2                  JAVA_BYTE (1)
 *     60..63 trailing padding to 8-byte alignment (zeroed by writeTo)
 * </pre>
 *
 * <p>Threading: must be created and ended on the thread that owns the
 * command buffer (the macOS main thread under
 * {@code -XstartOnFirstThread}).
 */
public final class SdlGpuRenderPass {

    private final SdlGpuCommandBuffer commandBuffer;
    private final MemorySegment handle;
    private boolean ended;
    // Index buffer state. SDL3's debug-mode validation trips an
    // assertion if you call SDL_DrawGPUIndexedPrimitives without a
    // preceding SDL_BindGPUIndexBuffer; tracking it on the Java side
    // gives a clear error message instead of a Metal-side abort.
    private MemorySegment indexBufferHandle;
    private int indexElementSize = -1;

    /**
     * One reusable {@code SDL_GPUBufferBinding} struct, and one for the sampler pairs.
     *
     * <p>Every bind used to open a confined {@link Arena} and allocate in it, so a frame of 700
     * section draws was 700 arena allocations and 700 frees on the render thread - the FFM
     * overhead, not the driver call, being what a bind actually cost. A confined arena's
     * allocate-and-close is cheap but it is not free, and it is paid per draw. These are
     * allocated once per pass and written in place; the pass is used on one thread.
     */
    private final MemorySegment binding =
            Arena.ofAuto().allocate(SdlNative.SIZEOF_GPU_BUFFER_BINDING);
    private final MemorySegment samplerBindings = Arena.ofAuto().allocate(
            16L * SdlNative.SIZEOF_GPU_TEXTURE_SAMPLER_BINDING);
    /** Larger arrays, allocated only if a call ever binds more than the ones above hold. */
    private MemorySegment bindings;
    private MemorySegment samplers;

    SdlGpuRenderPass(SdlGpuCommandBuffer commandBuffer, MemorySegment handle) {
        this.commandBuffer = commandBuffer;
        this.handle = handle;
    }

    /**
     * The {@link SdlGpuCommandBuffer} this render pass was begun from.
     * Pipeline bindings and draw calls issued on this pass are recorded
     * into that buffer's command stream.
     */
    public SdlGpuCommandBuffer commandBuffer() {
        return commandBuffer;
    }

    /**
     * The raw {@code SDL_GPURenderPass*} handle. Treat as opaque; do not
     * free — SDL3 invalidates it after {@code SDL_EndGPURenderPass}.
     */
    public MemorySegment handle() {
        return handle;
    }

    /**
     * Binds a graphics pipeline to this render pass. Until a pipeline is
     * bound, {@link #drawPrimitives} is undefined behaviour on SDL3's side
     * (Metal will warn; Vulkan/D3D12 will fault). Pass
     * {@link MemorySegment#NULL} to unbind.
     *
     * <p>The argument is a raw {@code SDL_GPUGraphicsPipeline*} handle.
     * Callers that hold an {@link SdlGpuGraphicsPipeline} pass
     * {@link SdlGpuGraphicsPipeline#handle()}.
     *
     * @throws IllegalStateException if this pass has already been ended.
     */
    public void bindGraphicsPipeline(MemorySegment pipelineHandle) throws Throwable {
        checkLive();
        SDL_BindGPUGraphicsPipeline.invokeExact(handle, pipelineHandle);
    }

    /**
     * Sets the rasterizer viewport on this render pass. Six floats —
     * {@code x, y, w, h, min_depth, max_depth} — laid out into a
     * {@link SdlNative#SIZEOF_GPU_VIEWPORT}-byte native struct and
     * passed to {@code SDL_SetGPUViewport}.
     *
     * <p><b>Without this call, draws into this pass will produce no
     * visible pixels.</b> {@code SDL_BeginGPURenderPass} does not install
     * a default viewport; Metal's {@code MTLRenderCommandEncoder.viewport}
     * is whatever was set last, and before any set call it is a
     * zero-area rectangle. The clear colour still appears because the
     * load-op is attachment-state (not viewport-dependent), so the
     * "just blue background, no cube" failure mode of v9 step-4 was
     * the smoking gun that the viewport was never being set.
     *
     * <p>Layout of {@code SDL_GPUViewport} ({@code SDL_gpu.h} line 1382,
     * verified by inspection — six {@code float} fields, naturally 4-byte
     * aligned, total 24 bytes):
     *
     * <pre>
     * offset  field       layout
     *      0  x           JAVA_FLOAT (4)
     *      4  y           JAVA_FLOAT (4)
     *      8  w           JAVA_FLOAT (4)
     *     12  h           JAVA_FLOAT (4)
     *     16  min_depth   JAVA_FLOAT (4)
     *     20  max_depth   JAVA_FLOAT (4)
     * </pre>
     *
     * <p>For a full-window pass call this with
     * {@code (0, 0, swapW, swapH, 0, 1)} so the entire swapchain image
     * is the rasterization target. For a split-screen / debug-overlay
     * pass, set a smaller viewport before the relevant draws. The
     * setting persists until {@link #end()} or another {@code setViewport}
     * call on the same pass.
     *
     * @throws IllegalStateException if this pass has already been ended.
     */
    public void setViewport(float x, float y, float w, float h,
                            float minDepth, float maxDepth) throws Throwable {
        checkLive();
        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment vp = tmp.allocate(SdlNative.SIZEOF_GPU_VIEWPORT);
            vp.set(ValueLayout.JAVA_FLOAT, 0,  x);
            vp.set(ValueLayout.JAVA_FLOAT, 4,  y);
            vp.set(ValueLayout.JAVA_FLOAT, 8,  w);
            vp.set(ValueLayout.JAVA_FLOAT, 12, h);
            vp.set(ValueLayout.JAVA_FLOAT, 16, minDepth);
            vp.set(ValueLayout.JAVA_FLOAT, 20, maxDepth);
            SDL_SetGPUViewport.invokeExact(handle, vp);
        }
    }

    /**
     * Issues a non-indexed draw of {@code numVertices} primitives.
     * Equivalent to {@code SDL_DrawGPUPrimitives(rp, numVertices,
     * numInstances, firstVertex, firstInstance)}.
     *
     * @param numVertices    vertices in the draw (3 for a triangle)
     * @param numInstances   instance count (1 for non-instanced draws)
     * @param firstVertex    index of the first vertex in the bound vertex buffer
     * @param firstInstance  index of the first instance
     * @throws IllegalStateException if this pass has already been ended.
     */
    public void drawPrimitives(int numVertices, int numInstances,
                               int firstVertex, int firstInstance) throws Throwable {
        checkLive();
        SDL_DrawGPUPrimitives.invokeExact(handle, numVertices, numInstances,
                firstVertex, firstInstance);
    }

    /**
     * Binds one or more vertex buffers to this render pass at consecutive
     * slots starting at {@code firstSlot}. Each binding is a
     * {@link SdlGpuBuffer} (the GPU-side buffer) at offset 0 within its
     * own storage; non-zero offsets need a per-buffer overload that hasn't
     * landed yet.
     *
     * <p>Lays out a contiguous array of {@code numBindings} SDL3
     * {@code SDL_GPUBufferBinding} structs into a short-lived confined
     * arena and passes the array to {@code SDL_BindGPUVertexBuffers}. The
     * struct layout per element is:
     *
     * <pre>
     * offset  field      layout
     *      0  buffer     ADDRESS (8) — the GPU buffer handle
     *      8  offset     JAVA_INT (4) — start offset within the buffer
     *     12..15 padding to 8-byte alignment
     * </pre>
     *
     * <p>Trailing padding zeroed so SDL3's debug-mode validation does not
     * see uninitialised memory. The v9 smoke test binds a single
     * {@link SdlGpuBuffer} at slot 0; for the textured-cube iteration it
     * binds the position+UV combined buffer at slot 0.
     *
     * @param firstSlot index of the first vertex buffer slot to bind
     *                  (typically {@code 0})
     * @param buffers   the GPU buffers to bind, in slot order; each
     *                  contributes one {@code SDL_GPUBufferBinding} entry.
     *                  Null entries throw {@link NullPointerException}.
     * @throws IllegalStateException if this pass has already been ended
     *         or if the SDL3 call fails.
     */
    public void bindVertexBuffers(int firstSlot, SdlGpuBuffer... buffers) throws Throwable {
        checkLive();
        if (buffers.length == 0) {
            throw new IllegalArgumentException(
                    "bindVertexBuffers requires at least one buffer");
        }
        MemorySegment array = bindingArray(buffers.length);
        for (int i = 0; i < buffers.length; i++) {
            writeBinding(array, i, buffers[i], 0);
        }
        SDL_BindGPUVertexBuffers.invokeExact(handle, firstSlot, array, buffers.length);
    }

    /**
     * Binds one vertex buffer at a byte offset: every vertex of the draw that follows
     * starts {@code offsetBytes} into it.
     *
     * <p>Offset bindings are what let a frame pack several meshes of the same vertex
     * format into one buffer — the GUI's five meshes into one upload — instead of one
     * buffer and one transfer per mesh. The pitch still comes from the pipeline.
     *
     * @param firstSlot   index of the vertex buffer slot (typically {@code 0})
     * @param buffer      the buffer to bind
     * @param offsetBytes byte offset of the first vertex this slot reads
     * @throws IllegalStateException if this pass has already been ended
     */
    public void bindVertexBuffers(int firstSlot, SdlGpuBuffer buffer, int offsetBytes)
            throws Throwable {
        checkLive();
        if (buffer == null) {
            throw new NullPointerException("buffer");
        }
        if (offsetBytes < 0) {
            throw new IllegalArgumentException("negative vertex buffer offset " + offsetBytes);
        }
        writeBinding(binding, 0, buffer, offsetBytes);
        SDL_BindGPUVertexBuffers.invokeExact(handle, firstSlot, binding, 1);
    }

    /**
     * Binds an index buffer to this render pass. The index buffer is a
     * regular {@link SdlGpuBuffer} created with
     * {@link SdlNative#SDL_GPU_BUFFERUSAGE_INDEX}; its contents are
     * indices (Uint16 for {@link SdlNative#SDL_GPU_INDEXELEMENTSIZE_16BIT},
     * Uint32 for {@code 32BIT}) consumed by
     * {@link #drawIndexedPrimitives}.
     *
     * <p>Lays out one {@code SDL_GPUBufferBinding} struct and passes it
     * along with the element-size enum to
     * {@code SDL_BindGPUIndexBuffer}. The binding struct is
     * byte-identical to the one {@link #bindVertexBuffers} uses, so we
     * share the {@link #writeBinding} helper.
     *
     * <p>This state is tracked on the render pass: {@link #drawIndexedPrimitives}
     * throws {@link IllegalStateException} if no index buffer has been
     * bound first (avoids the Metal-side assertion that fires otherwise
     * in debug mode).
     *
     * @param buffer        the index {@link SdlGpuBuffer}
     * @param offsetBytes   starting offset within the index buffer
     * @param elementSize   {@link SdlNative#SDL_GPU_INDEXELEMENTSIZE_16BIT}
     *                      (only one wired up in v9)
     * @throws IllegalStateException if this pass has already been ended
     */
    public void bindIndexBuffer(SdlGpuBuffer buffer, int offsetBytes, int elementSize) throws Throwable {
        checkLive();
        writeBinding(binding, 0, buffer, offsetBytes);
        SDL_BindGPUIndexBuffer.invokeExact(handle, binding, elementSize);
        // Track state so drawIndexedPrimitives can validate the call.
        this.indexBufferHandle = buffer.handle();
        this.indexElementSize = elementSize;
    }

    /**
     * Binds one or more (texture, sampler) pairs to the fragment stage's
     * sampler slots, starting at {@code firstSlot}. Each binding occupies
     * one slot; the slot range is independent of the vertex stage's
     * sampler slot range, so a fragment sampler at slot 0 coexists with
     * a vertex sampler at slot 0.
     *
     * <p><b>Shader prerequisite:</b> the fragment shader must declare the
     * matching sampler count via
     * {@code SDL_GPUShaderCreateInfo.num_samplers} at creation time. The
     * v9 textured-cube smoke test bumps {@code num_samplers} to 1 in
     * step-4 and uses the single-binding overload to expose its
     * checkerboard pattern to the fragment shader.
     *
     * <p><b>Texture prerequisite:</b> every {@link SdlGpuTexture} passed
     * here must have been created with
     * {@link SdlNative#SDL_GPU_TEXTUREUSAGE_SAMPLER} in its usage flags.
     * SDL3 debug-mode validation aborts otherwise.
     *
     * <p>Lays out a contiguous array of {@code bindings.length}
     * {@code SDL_GPUTextureSamplerBinding} structs (16 bytes each: one
     * texture pointer + one sampler pointer, no padding) into a
     * short-lived confined arena and passes the array to
     * {@code SDL_BindGPUFragmentSamplers}. Struct layout per element:
     *
     * <pre>
     * offset  field    layout
     *      0  texture  ADDRESS (8) — the GPU texture handle
     *      8  sampler  ADDRESS (8) — the GPU sampler handle
     * </pre>
     *
     * <p>The convenience overload
     * {@link #bindFragmentSamplers(int, SdlGpuTexture, SdlGpuSampler)}
     * wraps a single pair; the v9 smoke test uses that one.
     *
     * @param firstSlot index of the first fragment sampler slot to bind
     *                  (typically {@code 0}); must be non-negative
     * @param bindings  the texture+sampler pairs to bind, in slot order;
     *                  each contributes one {@code SDL_GPUTextureSamplerBinding}
     *                  entry. Null entries throw {@link NullPointerException}.
     * @throws IllegalStateException if this pass has already been ended
     * @throws IllegalArgumentException if {@code bindings} is empty
     */
    public void bindFragmentSamplers(int firstSlot, TextureSamplerBinding... bindings) throws Throwable {
        checkLive();
        if (bindings.length == 0) {
            throw new IllegalArgumentException(
                    "bindFragmentSamplers requires at least one binding");
        }
        MemorySegment array = samplerArray(bindings.length);
        for (int i = 0; i < bindings.length; i++) {
            writeTextureSamplerBinding(array, i, bindings[i]);
        }
        SDL_BindGPUFragmentSamplers.invokeExact(handle, firstSlot, array, bindings.length);
    }

    /**
     * Convenience overload of
     * {@link #bindFragmentSamplers(int, TextureSamplerBinding...)} for
     * the common single-binding case. The v9 textured-cube smoke test
     * uses this to bind its checkerboard pattern to fragment sampler
     * slot 0.
     *
     * @param firstSlot fragment sampler slot (typically {@code 0})
     * @param texture   the texture to sample (must have been created
     *                  with {@link SdlNative#SDL_GPU_TEXTUREUSAGE_SAMPLER})
     * @param sampler   the sampler describing how to read {@code texture}
     * @throws IllegalStateException if this pass has already been ended
     */
    public void bindFragmentSamplers(int firstSlot,
                                     SdlGpuTexture texture,
                                     SdlGpuSampler sampler) throws Throwable {
        bindFragmentSamplers(firstSlot,
                new TextureSamplerBinding(texture, sampler));
    }

    /**
     * Binds texture+sampler pairs to the vertex stage's sampler slots.
     *
     * <p>Separate slot space from the fragment stage: vanilla's {@code block}
     * program samples its lightmap texture in the vertex shader ({@code Sampler2})
     * while the atlas is a fragment sampler, and both are slot 0 of their own
     * stage.
     *
     * @param firstSlot vertex sampler slot (typically {@code 0})
     * @param texture   the texture to sample
     * @param sampler   the sampler describing how to read {@code texture}
     * @throws IllegalStateException if this pass has already been ended
     */
    public void bindVertexSamplers(int firstSlot, SdlGpuTexture texture, SdlGpuSampler sampler)
            throws Throwable {
        bindVertexSamplers(firstSlot, new TextureSamplerBinding(texture, sampler));
    }

    /**
     * Binds a run of texture+sampler pairs to the vertex stage, in slot order —
     * the shape a program with two vertex samplers needs (vanilla's
     * {@code core/entity} samples the overlay and the lightmap from the vertex
     * stage, in that order).
     *
     * @param firstSlot vertex sampler slot of the first binding (typically {@code 0})
     * @param bindings  the pairs, each one slot, starting at {@code firstSlot}
     * @throws IllegalStateException if this pass has already been ended
     * @throws IllegalArgumentException if {@code bindings} is empty
     */
    public void bindVertexSamplers(int firstSlot, TextureSamplerBinding... bindings)
            throws Throwable {
        checkLive();
        if (bindings.length == 0) {
            throw new IllegalArgumentException(
                    "bindVertexSamplers requires at least one binding");
        }
        MemorySegment array = samplerArray(bindings.length);
        for (int i = 0; i < bindings.length; i++) {
            writeTextureSamplerBinding(array, i, bindings[i]);
        }
        SDL_BindGPUVertexSamplers.invokeExact(handle, firstSlot, array, bindings.length);
    }

    /**
     * Executes {@code drawCount} packed {@code SDL_GPUIndexedIndirectDrawCommand} structs from
     * {@code buffer}, starting at {@code offsetBytes}.
     *
     * <p>This is what draws a whole render layer of terrain in one call: every section shares this
     * pass's vertex buffer and index buffer, and the command structs carry each section's index
     * count and base vertex. The structs must be contiguous, 20 bytes each, in a buffer created
     * with {@link SdlNative#SDL_GPU_BUFFERUSAGE_INDIRECT}.
     */
    public void drawIndexedPrimitivesIndirect(SdlGpuBuffer buffer, int offsetBytes, int drawCount)
            throws Throwable {
        checkLive();
        if (drawCount <= 0) {
            return;
        }
        if (indexBufferHandle == null) {
            throw new IllegalStateException(
                    "drawIndexedPrimitivesIndirect requires a preceding bindIndexBuffer call");
        }
        SDL_DrawGPUIndexedPrimitivesIndirect.invokeExact(
                handle, buffer.handle(), offsetBytes, drawCount);
    }

    /**
     * Issues an indexed draw of {@code numIndices} primitives. Requires
     * a preceding {@link #bindIndexBuffer} call on this render pass.
     *
     * <p>{@code firstVertex} is the only {@code Int32} parameter on the
     * indexed-draw path — it's added to each fetched vertex's index, which
     * lets an indexed draw reference vertices starting at a non-zero
     * offset in a combined vertex buffer. The v9 smoke test passes 0.
     *
     * @param numIndices      number of indices to consume from the bound
     *                        index buffer (3 for one triangle, 36 for a
     *                        six-faced cube)
     * @param numInstances    instance count (1 for non-instanced draws)
     * @param firstIndex      starting offset within the index buffer
     *                        measured in elements (not bytes)
     * @param firstVertex     signed offset added to each fetched vertex
     *                        index; usually 0
     * @param firstInstance   index of the first instance
     * @throws IllegalStateException if this pass has already been ended
     *         or if no index buffer was bound first
     */
    public void drawIndexedPrimitives(int numIndices, int numInstances,
                                      int firstIndex, int firstVertex, int firstInstance) throws Throwable {
        checkLive();
        if (indexBufferHandle == null) {
            throw new IllegalStateException(
                    "drawIndexedPrimitives requires a preceding bindIndexBuffer call on this pass");
        }
        SDL_DrawGPUIndexedPrimitives.invokeExact(
                handle, numIndices, numInstances,
                firstIndex, firstVertex, firstInstance);
    }

    /**
     * Writes a single {@code SDL_GPUBufferBinding} (16 bytes) into the
     * pre-allocated {@code array} at element index {@code index}. The
     * trailing 4 padding bytes are left zero (SDL3's debug-mode
     * validation does not read them but a partial write could trip it).
     *
     * <p>Shared between {@link #bindVertexBuffers} (which writes many
     * bindings into one array) and {@link #bindIndexBuffer} (which
     * writes exactly one).
     */
    /**
     * The reusable struct array for {@code count} buffer bindings, grown if a call needs more
     * than the array that was kept.
     */
    private MemorySegment bindingArray(int count) {
        if (binding.byteSize() >= (long) count * SdlNative.SIZEOF_GPU_BUFFER_BINDING) {
            return binding;
        }
        bindings = Arena.ofAuto().allocate((long) count * SdlNative.SIZEOF_GPU_BUFFER_BINDING);
        return bindings;
    }

    private MemorySegment samplerArray(int count) {
        if (samplerBindings.byteSize() >= (long) count * SdlNative.SIZEOF_GPU_TEXTURE_SAMPLER_BINDING) {
            return samplerBindings;
        }
        samplers = Arena.ofAuto().allocate(
                (long) count * SdlNative.SIZEOF_GPU_TEXTURE_SAMPLER_BINDING);
        return samplers;
    }

    private static void writeBinding(MemorySegment array, int index,
                                     SdlGpuBuffer buffer, int offsetBytes) {
        long base = index * SdlNative.SIZEOF_GPU_BUFFER_BINDING;
        // 0..7: buffer pointer (ADDRESS)
        array.set(ValueLayout.ADDRESS, base, buffer.handle());
        // 8..11: offset (Uint32)
        array.set(ValueLayout.JAVA_INT, base + 8, offsetBytes);
        // 12..15: padding to 8-byte alignment (already zero from allocate)
    }

    /**
     * Writes a single {@code SDL_GPUTextureSamplerBinding} (16 bytes:
     * one texture pointer + one sampler pointer, no padding) into the
     * pre-allocated {@code array} at element index {@code index}. The
     * full 16 bytes are written so SDL3's debug-mode validation has
     * nothing to complain about.
     *
     * <p>Used by {@link #bindFragmentSamplers(int, TextureSamplerBinding...)}
     * (which writes one entry per element of the varargs) and indirectly
     * by the {@code (SdlGpuTexture, SdlGpuSampler)} overload (which
     * constructs a single {@link TextureSamplerBinding} first).
     */
    private static void writeTextureSamplerBinding(MemorySegment array, int index,
                                                   TextureSamplerBinding binding) {
        long base = index * SdlNative.SIZEOF_GPU_TEXTURE_SAMPLER_BINDING;
        // 0..7: texture pointer (ADDRESS)
        array.set(ValueLayout.ADDRESS, base, binding.texture().handle());
        // 8..15: sampler pointer (ADDRESS)
        array.set(ValueLayout.ADDRESS, base + 8, binding.sampler().handle());
    }

    /**
     * Closes the render pass. After this, the handle is invalid; the
     * parent command buffer can be submitted. Idempotent — second and
     * later calls throw {@link IllegalStateException} (consistent with
     * SDL3's "the handle is dead" semantics).
     */
    public void end() throws Throwable {
        checkLive();
        SDL_EndGPURenderPass.invokeExact(handle);
        ended = true;
    }

    /**
     * Whether {@link #end()} has been called. A caller that opens its own
     * passes inside a scene callback — a second pass over the same texture, for
     * instance — ends them itself, and needs this to know whether the pass it
     * was handed is still open.
     */
    public boolean ended() {
        return ended;
    }

    private void checkLive() {
        if (ended) {
            throw new IllegalStateException(
                    "render pass already ended; SDL3 invalidates the handle after end()");
        }
    }

    /**
     * Colour target descriptor for {@link SdlGpuCommandBuffer#beginRenderPass}.
     * Mirrors the SDL3 {@code SDL_GPUColorTargetInfo} struct field-for-field
     * and lays out into native memory via {@link #writeTo(Arena)}.
     *
     * <p>The convenience factory {@link #forClear(MemorySegment, float, float, float, float)}
     * builds a "clear to a solid colour, then store" target, which is what
     * most swapchain-present passes need.
     */
    public record ColorTargetInfo(
            MemorySegment texture,
            int mipLevel,
            int layerOrDepthPlane,
            SdlFColor clearColor,
            int loadOp,
            int storeOp,
            MemorySegment resolveTexture,
            int resolveMipLevel,
            int resolveLayer,
            boolean cycle,
            boolean cycleResolveTexture) {

        /**
         * Writes this descriptor into a native-memory struct of size
         * {@link SdlNative#SIZEOF_GPU_COLOR_TARGET_INFO} allocated from
         * {@code arena}. Returns the struct's {@link MemorySegment}.
         *
         * <p>The trailing 4 bytes of the 64-byte struct (offsets 60-63)
         * are zeroed — SDL3 doesn't read them but a partial write could
         * trip debug-mode validation on strict drivers.
         */
        public MemorySegment writeTo(Arena arena) {
            MemorySegment s = arena.allocate(SdlNative.SIZEOF_GPU_COLOR_TARGET_INFO);
            // 0..7: texture (pointer)
            s.set(ValueLayout.ADDRESS, 0, texture);
            // 8..11: mip_level
            s.set(ValueLayout.JAVA_INT, 8, mipLevel);
            // 12..15: layer_or_depth_plane
            s.set(ValueLayout.JAVA_INT, 12, layerOrDepthPlane);
            // 16..31: clear_color (4 floats)
            s.set(ValueLayout.JAVA_FLOAT, 16, clearColor.r());
            s.set(ValueLayout.JAVA_FLOAT, 20, clearColor.g());
            s.set(ValueLayout.JAVA_FLOAT, 24, clearColor.b());
            s.set(ValueLayout.JAVA_FLOAT, 28, clearColor.a());
            // 32..35: load_op
            s.set(ValueLayout.JAVA_INT, 32, loadOp);
            // 36..39: store_op
            s.set(ValueLayout.JAVA_INT, 36, storeOp);
            // 40..47: resolve_texture
            s.set(ValueLayout.ADDRESS, 40, resolveTexture);
            // 48..51: resolve_mip_level
            s.set(ValueLayout.JAVA_INT, 48, resolveMipLevel);
            // 52..55: resolve_layer
            s.set(ValueLayout.JAVA_INT, 52, resolveLayer);
            // 56..57: cycle + cycle_resolve_texture
            s.set(ValueLayout.JAVA_BOOLEAN, 56, cycle);
            s.set(ValueLayout.JAVA_BOOLEAN, 57, cycleResolveTexture);
            // 58..59: padding bytes (zero)
            s.set(ValueLayout.JAVA_BYTE, 58, (byte) 0);
            s.set(ValueLayout.JAVA_BYTE, 59, (byte) 0);
            // 60..63: trailing padding to 8-byte alignment (already zero from allocate)
            return s;
        }

        /**
         * Convenience factory for the common "clear to colour X, store the
         * result" target. Pass this with the swapchain texture returned by
         * {@link SdlGpuCommandBuffer#acquireSwapchainTexture(SdlGpuWindow)}.
         *
         * @param tex    the {@code SDL_GPUTexture*} to render into (typically
         *               the swapchain image)
         * @param r,g,b,a the clear colour (premultiplied alpha not required)
         */
        public static ColorTargetInfo forClear(MemorySegment tex,
                                               float r, float g, float b, float a) {
            return new ColorTargetInfo(
                    tex,
                    /* mipLevel=         */ 0,
                    /* layerOrDepthPlane= */ 0,
                    new SdlFColor(r, g, b, a),
                    /* loadOp=           */ SdlNative.SDL_GPU_LOADOP_CLEAR,
                    /* storeOp=          */ SdlNative.SDL_GPU_STOREOP_STORE,
                    /* resolveTexture=   */ MemorySegment.NULL,
                    /* resolveMipLevel=  */ 0,
                    /* resolveLayer=     */ 0,
                    /* cycle=            */ false,
                    /* cycleResolveTexture= */ false);
        }

        /**
         * Convenience factory for a target that keeps what an earlier pass in
         * the same command buffer drew: {@code LOAD} instead of {@code CLEAR}.
         *
         * @param tex the {@code SDL_GPUTexture*} to render into
         */
        public static ColorTargetInfo forLoad(MemorySegment tex) {
            return new ColorTargetInfo(
                    tex,
                    /* mipLevel=         */ 0,
                    /* layerOrDepthPlane= */ 0,
                    new SdlFColor(0f, 0f, 0f, 0f),
                    /* loadOp=           */ SdlNative.SDL_GPU_LOADOP_LOAD,
                    /* storeOp=          */ SdlNative.SDL_GPU_STOREOP_STORE,
                    /* resolveTexture=   */ MemorySegment.NULL,
                    /* resolveMipLevel=  */ 0,
                    /* resolveLayer=     */ 0,
                    /* cycle=            */ false,
                    /* cycleResolveTexture= */ false);
        }
    }

    /**
     * {@code SDL_FColor} — four floats in RGBA order. Mirrors the SDL3
     * struct so callers can build it with Java primitives.
     */
    public record SdlFColor(float r, float g, float b, float a) {
        /** Opaque black. */
        public static final SdlFColor BLACK = new SdlFColor(0f, 0f, 0f, 1f);
        /** Opaque white. */
        public static final SdlFColor WHITE = new SdlFColor(1f, 1f, 1f, 1f);
        /** Transparent black. */
        public static final SdlFColor TRANSPARENT = new SdlFColor(0f, 0f, 0f, 0f);
    }

    /**
     * One fragment-sampler binding pair, mirroring SDL3's
     * {@code SDL_GPUTextureSamplerBinding} struct (16 bytes: one
     * {@code SDL_GPUTexture*} pointer + one {@code SDL_GPUSampler*}
     * pointer, no padding). Passed as a varargs to
     * {@link #bindFragmentSamplers(int, TextureSamplerBinding...)}; the
     * {@link #bindFragmentSamplers(int, SdlGpuTexture, SdlGpuSampler)}
     * convenience overload constructs a single instance for you.
     *
     * <p>The {@code texture} must have been created with
     * {@link SdlNative#SDL_GPU_TEXTUREUSAGE_SAMPLER}. The {@code sampler}
     * was created via {@link SdlGpuDevice#createSampler(int, int, int, int, int, int, boolean, boolean)}.
     *
     * <p>Like {@link ColorTargetInfo} and {@link DepthStencilTargetInfo},
     * this is a public nested record so callers can build bindings with
     * Java's standard record syntax instead of C struct memory.
     */
    public record TextureSamplerBinding(SdlGpuTexture texture, SdlGpuSampler sampler) {
    }

    /**
     * Depth/stencil target descriptor for
     * {@link SdlGpuCommandBuffer#beginRenderPass(SdlGpuRenderPass.ColorTargetInfo[], SdlGpuRenderPass.DepthStencilTargetInfo)}.
     * Mirrors the SDL3 {@code SDL_GPUDepthStencilTargetInfo} struct
     * field-for-field and lays out into native memory via
     * {@link #writeTo(Arena)}.
     *
     * <p>The convenience factory {@link #forClearDepth} builds a
     * "clear to 1.0 (far), store" target — what the v9 step-3 smoke
     * test uses. {@link #forLoad} builds a "load previous depth, store"
     * target — what a future cube iteration will use so depth values
     * persist across frames.
     *
     * <p><b>Layout of {@code SDL_GPUDepthStencilTargetInfo}.</b> The C
     * struct (verified against SDL3.4.14 {@code SDL_gpu.h}) is 32 bytes.
     * The field order is the same as SDL3's C struct (byte fields
     * trailing after a 1-byte bool — packable into one 4-byte word):
     *
     * <pre>
     * offset  field                       layout
     *      0  texture                     ADDRESS (8)
     *      8  clear_depth                 JAVA_FLOAT (4)
     *     12  load_op                     JAVA_INT (4)
     *     16  store_op                    JAVA_INT (4)
     *     20  stencil_load_op             JAVA_INT (4)
     *     24  stencil_store_op            JAVA_INT (4)
     *     28  cycle                       JAVA_BOOLEAN (1)
     *     29  clear_stencil               JAVA_BYTE (1)
     *     30  mip_level                   JAVA_BYTE (1)
     *     31  layer                       JAVA_BYTE (1)
     * </pre>
     *
     * <p>Stencils are not used in v9 (no stencil buffer, {@code enable_stencil_test=false}
     * in the pipeline). The stencil fields are wired through anyway so
     * a future stencil-using renderer can plug them in without touching
     * {@code writeTo}.
     */
    public record DepthStencilTargetInfo(
            MemorySegment texture,
            float clearDepth,
            int loadOp,
            int storeOp,
            int stencilLoadOp,
            int stencilStoreOp,
            boolean cycle,
            byte clearStencil,
            byte mipLevel,
            byte layer) {

        /**
         * Writes this descriptor into a native-memory struct of size
         * {@link SdlNative#SIZEOF_GPU_DEPTH_STENCIL_TARGET_INFO} allocated
         * from {@code arena}. Returns the struct's {@link MemorySegment}.
         *
         * <p>All 32 bytes are explicitly written; SDL3's debug-mode
         * validation reads the trailing {@code mip_level}/{@code layer}
         * bytes and a partial write could trip it.
         */
        public MemorySegment writeTo(Arena arena) {
            MemorySegment s = arena.allocate(SdlNative.SIZEOF_GPU_DEPTH_STENCIL_TARGET_INFO);
            // 0..7: texture (pointer)
            s.set(ValueLayout.ADDRESS, 0, texture);
            // 8..11: clear_depth (float)
            s.set(ValueLayout.JAVA_FLOAT, 8, clearDepth);
            // 12..15: load_op
            s.set(ValueLayout.JAVA_INT, 12, loadOp);
            // 16..19: store_op
            s.set(ValueLayout.JAVA_INT, 16, storeOp);
            // 20..23: stencil_load_op
            s.set(ValueLayout.JAVA_INT, 20, stencilLoadOp);
            // 24..27: stencil_store_op
            s.set(ValueLayout.JAVA_INT, 24, stencilStoreOp);
            // 28: cycle (bool — 1 byte on all targets; SDL3's C bool is
            // also 1 byte)
            s.set(ValueLayout.JAVA_BOOLEAN, 28, cycle);
            // 29: clear_stencil
            s.set(ValueLayout.JAVA_BYTE, 29, clearStencil);
            // 30: mip_level
            s.set(ValueLayout.JAVA_BYTE, 30, mipLevel);
            // 31: layer
            s.set(ValueLayout.JAVA_BYTE, 31, layer);
            return s;
        }

        /**
         * Convenience factory for the common "clear depth to 1.0, store
         * results" target. Use this with a {@link SdlGpuTexture} created
         * via {@link SdlGpuDevice#createTexture2DDepth}.
         *
         * @param tex   the depth/stencil-target texture (typically the
         *              one returned by
         *              {@link SdlGpuDevice#createTexture2DDepth})
         * @param clearDepth the value to clear to (1.0 = far, 0.0 = near;
         *                   {@code 1.0f} is what most renderers use)
         */
        public static DepthStencilTargetInfo forClearDepth(MemorySegment tex, float clearDepth) {
            return new DepthStencilTargetInfo(
                    tex,
                    clearDepth,
                    /* loadOp=          */ SdlNative.SDL_GPU_LOADOP_CLEAR,
                    /* storeOp=         */ SdlNative.SDL_GPU_STOREOP_STORE,
                    /* stencilLoadOp=   */ SdlNative.SDL_GPU_LOADOP_DONT_CARE,
                    /* stencilStoreOp=  */ SdlNative.SDL_GPU_STOREOP_DONT_CARE,
                    /* cycle=           */ false,
                    /* clearStencil=    */ (byte) 0,
                    /* mipLevel=        */ (byte) 0,
                    /* layer=           */ (byte) 0);
        }

        /**
         * Convenience factory for the "load previous depth, store results"
         * target. Use this when the depth buffer should persist across
         * frames (e.g. a future cube iteration where back faces of one
         * frame occlude front faces of the next). Stencil is unused.
         */
        public static DepthStencilTargetInfo forLoad(MemorySegment tex) {
            return new DepthStencilTargetInfo(
                    tex,
                    /* clearDepth=       */ 0f,
                    /* loadOp=           */ SdlNative.SDL_GPU_LOADOP_LOAD,
                    /* storeOp=          */ SdlNative.SDL_GPU_STOREOP_STORE,
                    /* stencilLoadOp=    */ SdlNative.SDL_GPU_LOADOP_DONT_CARE,
                    /* stencilStoreOp=   */ SdlNative.SDL_GPU_STOREOP_DONT_CARE,
                    /* cycle=            */ false,
                    /* clearStencil=     */ (byte) 0,
                    /* mipLevel=         */ (byte) 0,
                    /* layer=            */ (byte) 0);
        }
    }
}
