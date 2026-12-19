package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Java wrapper around an SDL3 {@code SDL_GPUGraphicsPipeline*}.
 *
 * <p>Construction is via
 * {@link SdlGpuDevice#createGraphicsPipeline(int, int, int, SdlGpuGraphicsPipeline.VertexInputDescription, SdlGpuShader, SdlGpuShader)},
 * which builds an {@code SDL_GPUGraphicsPipelineCreateInfo} struct, calls
 * {@code SDL_CreateGPUGraphicsPipeline}, and wraps the resulting handle.
 *
 * <p>{@link #close()} releases the pipeline via
 * {@code SDL_ReleaseGPUGraphicsPipeline}; idempotent. Pipelines must NOT
 * outlive the shaders they reference — SDL3 holds a raw pointer to the
 * underlying shader objects, so the smoke test creates shaders first,
 * then pipelines, and reverses the order on close via try-with-resources
 * nesting.
 *
 * <p><b>Default pipeline state.</b> Triangle list, fill mode,
 * back-face culling (CCW front face), 1× multisample, depth test +
 * depth write enabled with {@code LESS_OR_EQUAL} compare,
 * stencil disabled. One colour target using the format supplied at
 * construction and a "no blend" blend state (overwrite) so the
 * fragment shader's output is what ends up on screen. The depth
 * target format is supplied by the caller via
 * {@link SdlGpuDevice#preferredDepthStencilFormat()} (typically
 * {@code D32_FLOAT} on Apple Silicon, {@code D24_UNORM} on Intel
 * macOS); every {@code SdlGpuRenderPass} begun on this pipeline must
 * attach a depth texture whose format matches.
 *
 * <p>The vertex input state is parameterised: callers supply a
 * description (one vertex buffer slot, one attribute) which is laid into
 * the {@code SDL_GPUVertexInputState} sub-struct. The v7 smoke test
 * passes zero descriptions to drive the {@code [[vertex_id]]}-only
 * shader; the v9 smoke test passes one FLOAT2 attribute at location 0
 * fed from a {@code SdlGpuBuffer} bound at slot 0.
 *
 * <p><b>Layout of {@code SDL_GPUGraphicsPipelineCreateInfo}.</b> 168
 * bytes total — not 192 as previously assumed. The rasterizer,
 * multisample, depth-stencil, and target sub-structs are all smaller
 * than the old documentation suggested (because they have less
 * trailing padding), so each one's starting offset is 4–8 bytes
 * earlier than the v9 step-6 layout. Verified by a C probe against the
 * installed {@code libSDL3.dylib}; the full offset table lives in
 * {@link SdlNative#SIZEOF_GPU_GRAPHICS_PIPELINE_CREATE_INFO}'s javadoc.
 */
public final class SdlGpuGraphicsPipeline implements AutoCloseable {

    private final SdlGpuDevice device;
    private final MemorySegment handle;
    private boolean closed;

    SdlGpuGraphicsPipeline(SdlGpuDevice device, MemorySegment handle) {
        this.device = device;
        this.handle = handle;
    }

    public SdlGpuDevice device() {
        return device;
    }

    public MemorySegment handle() {
        return handle;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            SDL_ReleaseGPUGraphicsPipeline.invokeExact(device.handle(), handle);
        } catch (Throwable t) {
            System.err.println("[SdlGpuGraphicsPipeline] SDL_ReleaseGPUGraphicsPipeline threw: " + t);
        }
    }

    /**
     * Descriptor for a single vertex buffer slot. Mirrors SDL3's
     * {@code SDL_GPUVertexBufferDescription} (16 bytes, four Uint32).
     *
     * <p>For the v9 smoke test the renderer creates one buffer slot
     * ({@code slot=0}, {@code pitch=8} for {@code float2[3]},
     * {@code input_rate=VERTEX}, {@code instance_step_rate=0}).
     *
     * @param slot              which vertex buffer slot (0..15). Multiple
     *                          slots are supported via the
     *                          {@link VertexInputDescription} constructor
     *                          but the v9 smoke test only needs slot 0.
     * @param pitch             stride between consecutive vertices in bytes
     * @param inputRate         {@link SdlNative#SDL_GPU_VERTEXINPUTRATE_VERTEX}
     *                          for per-vertex, or
     *                          {@code SDL_GPU_VERTEXINPUTRATE_INSTANCE=1}
     *                          for instanced
     * @param instanceStepRate  divisor for instance-stepping (1 if every
     *                          instance, n if every nth instance); unused
     *                          when {@code inputRate=VERTEX}
     */
    public record VertexBufferDescription(
            int slot, int pitch, int inputRate, int instanceStepRate) {

        public static final VertexBufferDescription NONE = null; // sentinel for "no vertex buffers"
    }

    /**
     * Descriptor for a single vertex attribute. Mirrors SDL3's
     * {@code SDL_GPUVertexAttribute} (16 bytes, four Uint32).
     *
     * <p>For the v9 smoke test the renderer describes one attribute
     * ({@code location=0}, {@code buffer_slot=0},
     * {@code format=FLOAT2}, {@code offset=0}).
     *
     * @param location   shader-side attribute location (e.g. 0)
     * @param bufferSlot which vertex buffer slot the attribute reads from
     * @param format     one of the {@code SDL_GPU_VERTEXELEMENTFORMAT_*}
     *                   constants; the v9 smoke test uses
     *                   {@link SdlNative#SDL_GPU_VERTEXELEMENTFORMAT_FLOAT2}
     * @param offset     byte offset within the vertex (0 for FLOAT2 at start)
     */
    public record VertexAttribute(
            int location, int bufferSlot, int format, int offset) {
    }

    /**
     * Aggregate vertex-input state for the pipeline. Pass
     * {@code VertexInputDescription.empty()} for the v7-style
     * {@code [[vertex_id]]}-only shaders (no buffers, no attributes).
     */
    public record VertexInputDescription(
            VertexBufferDescription[] bufferDescriptions,
            VertexAttribute[] attributes) {

        /** No vertex buffers, no attributes — vertex shader must synthesise from {@code [[vertex_id]]}. */
        public static VertexInputDescription empty() {
            return new VertexInputDescription(new VertexBufferDescription[0], new VertexAttribute[0]);
        }
    }

    // ─── Factory (package-private; only SdlGpuDevice constructs pipelines) ──

    /**
     * Builds the {@code SDL_GPUGraphicsPipelineCreateInfo} struct on the
     * Java side and calls {@code SDL_CreateGPUGraphicsPipeline}.
     *
     * <p>Both {@code vertexShader} and {@code fragmentShader} must be
     * live for the duration of the {@code SDL_CreateGPUGraphicsPipeline}
     * call (SDL3 reads their {@code SDL_GPUShader*} values into its own
     * storage before returning, so the Java wrappers can be released
     * immediately afterwards).
     *
     * @param device             the parent GPU device
     * @param primitiveType      one of {@link SdlNative#SDL_GPU_PRIMITIVETYPE_TRIANGLELIST},
     *                           {@link SdlNative#SDL_GPU_PRIMITIVETYPE_TRIANGLESTRIP}, etc.
     * @param colorFormat        {@link SdlNative#SDL_GPU_TEXTUREFORMAT_B8G8R8A8_UNORM}
     *                           for swapchain rendering on the platforms we target.
     *                           Other formats require deeper integration with the
     *                           device's swapchain texture allocation; deferred.
     * @param depthStencilFormat depth/stencil texture format declared in the
     *                           pipeline's target info (matches the depth
     *                           texture the caller will attach to every
     *                           render pass begun on this pipeline). Pass
     *                           {@link SdlGpuDevice#preferredDepthStencilFormat()}
     *                           so the driver-level probe and the pipeline
     *                           agree — SDL3 debug validation rejects
     *                           mismatches at {@code beginRenderPass} time.
     * @param vertexInput        vertex buffer / attribute layout; use
     *                           {@link VertexInputDescription#empty()} for
     *                           vertex shaders that synthesise position from
     *                           {@code [[vertex_id]]}
     * @param vertexShader       vertex shader, must be a live {@link SdlGpuShader}
     * @param fragmentShader     fragment shader, must be a live {@link SdlGpuShader}
     */
    static SdlGpuGraphicsPipeline create(SdlGpuDevice device,
                                         int primitiveType,
                                         int colorFormat,
                                         int depthStencilFormat,
                                         VertexInputDescription vertexInput,
                                         SdlGpuShader vertexShader,
                                         SdlGpuShader fragmentShader) throws Throwable {
        return create(device, primitiveType, colorFormat, depthStencilFormat, vertexInput,
                vertexShader, fragmentShader, SdlNative.SDL_GPU_CULLMODE_BACK);
    }

    /**
     * As above, with the rasteriser's cull mode chosen by the caller.
     *
     * <p>Vanilla's render types each pick one (most cull back faces, the outline
     * and some GUI programs do not), and a mesh of unknown winding — a captured
     * chunk section, say — cannot be inspected without the option to turn culling
     * off. Front-face winding stays counter-clockwise.
     */
    static SdlGpuGraphicsPipeline create(SdlGpuDevice device,
                                         int primitiveType,
                                         int colorFormat,
                                         int depthStencilFormat,
                                         VertexInputDescription vertexInput,
                                         SdlGpuShader vertexShader,
                                         SdlGpuShader fragmentShader,
                                         int cullMode) throws Throwable {
        return create(device, primitiveType, colorFormat, depthStencilFormat, vertexInput,
                vertexShader, fragmentShader, cullMode, false, true);
    }

    /**
     * As above, with blending and depth writes chosen by the caller.
     *
     * <p>Alpha blending is what the {@code TRANSLUCENT} layer needs — vanilla draws
     * water, glass and ice after the opaque layers with {@code SRC_ALPHA /
     * ONE_MINUS_SRC_ALPHA} — and such a pass must not write depth, or the water
     * behind a piece of water would be rejected by the water in front of it instead
     * of being blended through.
     *
     * @param blend      enable {@code SRC_ALPHA, ONE_MINUS_SRC_ALPHA} colour blending
     * @param depthWrite write depth for the fragments this pipeline draws
     */
    static SdlGpuGraphicsPipeline create(SdlGpuDevice device,
                                         int primitiveType,
                                         int colorFormat,
                                         int depthStencilFormat,
                                         VertexInputDescription vertexInput,
                                         SdlGpuShader vertexShader,
                                         SdlGpuShader fragmentShader,
                                         int cullMode,
                                         boolean blend,
                                         boolean depthWrite) throws Throwable {
        return create(device, primitiveType, colorFormat, depthStencilFormat, vertexInput,
                vertexShader, fragmentShader, cullMode, blend, depthWrite, true);
    }

    /**
     * As above, with the depth test chosen as well. A pass that draws something on
     * top of the frame — a marker, an overlay — wants the test off: it is meant to
     * be visible whatever the depth buffer already holds.
     */
    static SdlGpuGraphicsPipeline create(SdlGpuDevice device,
                                         int primitiveType,
                                         int colorFormat,
                                         int depthStencilFormat,
                                         VertexInputDescription vertexInput,
                                         SdlGpuShader vertexShader,
                                         SdlGpuShader fragmentShader,
                                         int cullMode,
                                         boolean blend,
                                         boolean depthWrite,
                                         boolean depthTest) throws Throwable {
        return create(device, primitiveType, colorFormat, depthStencilFormat, vertexInput,
                vertexShader, fragmentShader, cullMode, blend ? BlendState.ALPHA : null,
                depthWrite, depthTest);
    }

    /**
     * One blend equation: separate source and destination factors for colour and for
     * alpha, each combined with an additive op.
     *
     * <p>This exists because "blend" is not one state. Vanilla's render pipelines carry
     * a {@code BlendFunction}, and the GUI alone uses four of them: premultiplied alpha
     * for item icons ({@code ONE / ONE_MINUS_SRC_ALPHA}), plain alpha for text and
     * blits, a darkening multiply for the vignette ({@code ZERO / ONE_MINUS_SRC_COLOR})
     * and an inversion for the crosshair ({@code ONE_MINUS_DST_COLOR /
     * ONE_MINUS_SRC_COLOR}). SDL_GPU names all of those factors, so each is a pipeline
     * object rather than new code.
     */
    public record BlendState(int srcColorFactor, int dstColorFactor, int colorOp,
                             int srcAlphaFactor, int dstAlphaFactor, int alphaOp) {

        /** The factors vanilla's {@code TRANSLUCENT} blend function uses. */
        public static final BlendState ALPHA = of(SdlNative.SDL_GPU_BLENDFACTOR_SRC_ALPHA,
                SdlNative.SDL_GPU_BLENDFACTOR_ONE_MINUS_SRC_ALPHA,
                SdlNative.SDL_GPU_BLENDFACTOR_ONE,
                SdlNative.SDL_GPU_BLENDFACTOR_ONE_MINUS_SRC_ALPHA);

        /** Colour and alpha factors with {@code ADD} for both ops. */
        public static BlendState of(int srcColorFactor, int dstColorFactor,
                                    int srcAlphaFactor, int dstAlphaFactor) {
            return new BlendState(srcColorFactor, dstColorFactor, SdlNative.SDL_GPU_BLENDOP_ADD,
                    srcAlphaFactor, dstAlphaFactor, SdlNative.SDL_GPU_BLENDOP_ADD);
        }
    }

    /**
     * As above, with an explicit blend equation — {@code null} to blend nothing.
     *
     * <p>The write mask stays {@code RGBA}; the factors are the only thing that varies.
     */
    static SdlGpuGraphicsPipeline create(SdlGpuDevice device,
                                         int primitiveType,
                                         int colorFormat,
                                         int depthStencilFormat,
                                         VertexInputDescription vertexInput,
                                         SdlGpuShader vertexShader,
                                         SdlGpuShader fragmentShader,
                                         int cullMode,
                                         BlendState blend,
                                         boolean depthWrite,
                                         boolean depthTest) throws Throwable {
        if (device == null) throw new NullPointerException("device");
        if (vertexShader == null) throw new NullPointerException("vertexShader");
        if (fragmentShader == null) throw new NullPointerException("fragmentShader");
        if (vertexInput == null) throw new NullPointerException("vertexInput");

        MemorySegment pipelineHandle;
        try (Arena tmp = Arena.ofConfined()) {
            // Allocate the SDL_GPUGraphicsPipelineCreateInfo (168 bytes
            // total, NOT 192) plus the inline ColorTargetDescription (36
            // bytes) and the two vertex-input arrays.
            //
            // The C layout (verified by offsetof probe against
            // libSDL3.dylib, see SdlNative's javadoc):
            //
            //   0   vertex_shader                ADDRESS (8)
            //   8   fragment_shader              ADDRESS (8)
            //  16   vertex_input_state           VertexInputState (32)
            //  48   primitive_type               JAVA_INT (4)
            //  52   rasterizer_state             RasterizerState (28)
            //  80   multisample_state            MultisampleState (12)
            //  92   depth_stencil_state          DepthStencilState (44)
            // 136   target_info                  PipelineTargetInfo (24)
            // 160   props                        JAVA_INT (4)
            // 164..167                           trailing padding
            MemorySegment info = tmp.allocate(SIZEOF_GPU_GRAPHICS_PIPELINE_CREATE_INFO);
            MemorySegment colorDesc = tmp.allocate(SIZEOF_GPU_COLOR_TARGET_DESCRIPTION);

            // ── SDL_GPUColorTargetDescription at colorDesc (36 bytes) ──
            // Layout (verified by C offsetof probe):
            //   offset 0  format             JAVA_INT (4) (SDL_GPUTextureFormat)
            //   offset 4  blend_state        SDL_GPUColorTargetBlendState (32 bytes):
            //     offset  0  src_color_blendfactor   JAVA_INT (4) (BlendFactor)
            //     offset  4  dst_color_blendfactor   JAVA_INT (4)
            //     offset  8  color_blend_op          JAVA_INT (4) (BlendOp)
            //     offset 12  src_alpha_blendfactor   JAVA_INT (4)
            //     offset 16  dst_alpha_blendfactor   JAVA_INT (4)
            //     offset 20  alpha_blend_op          JAVA_INT (4)
            //     offset 24  color_write_mask        JAVA_BYTE (1) (ColorComponentFlags; 0xF = RGBA)
            //     offset 25  enable_blend            JAVA_BOOLEAN (1)
            //     offset 26  enable_color_write_mask JAVA_BOOLEAN (1)
            //     offset 27..31 padding
            //
            // CRITICAL: color_write_mask is a Uint8 bitmask, NOT a
            // Uint32 at offset 28. Writing a 32-bit value at offset 28
            // overflows past the blend state into adjacent memory and
            // corrupts everything in the SDL_GPUColorTargetDescription
            // outer struct (the format field of the next description,
            // or — when this struct is embedded inline into the
            // PipelineTargetInfo's pointer array — the next description
            // entirely). Writing 0xF as a single byte at offset 24 is
            // what enables all four RGBA channel writes.
            colorDesc.set(ValueLayout.JAVA_INT, 0, colorFormat);
            // Blend state — overwrite (no blend). We still write a valid
            // ONE/ZERO/ADD combination so a future change flipping
            // enable_blend doesn't crash validation.
            // The equation is the caller's; with no blend requested the state is still
            // written as a valid ONE/ZERO/ADD so a later change flipping enable_blend
            // cannot pick up garbage.
            BlendState state = blend == null ? BlendState.of(SDL_GPU_BLENDFACTOR_ONE,
                    SDL_GPU_BLENDFACTOR_ZERO, SDL_GPU_BLENDFACTOR_ONE,
                    SDL_GPU_BLENDFACTOR_ONE_MINUS_SRC_ALPHA) : blend;
            colorDesc.set(ValueLayout.JAVA_INT, 4, state.srcColorFactor());    // src_color_blendfactor
            colorDesc.set(ValueLayout.JAVA_INT, 8, state.dstColorFactor());    // dst_color_blendfactor
            colorDesc.set(ValueLayout.JAVA_INT, 12, state.colorOp());          // color_blend_op
            colorDesc.set(ValueLayout.JAVA_INT, 16, state.srcAlphaFactor());   // src_alpha_blendfactor
            colorDesc.set(ValueLayout.JAVA_INT, 20, state.dstAlphaFactor());   // dst_alpha_blendfactor
            colorDesc.set(ValueLayout.JAVA_INT, 24, state.alphaOp());          // alpha_blend_op
            colorDesc.set(ValueLayout.JAVA_BYTE, 28, (byte) 0xF);               // color_write_mask: R|G|B|A
            colorDesc.set(ValueLayout.JAVA_BOOLEAN, 29, blend != null);        // enable_blend
            colorDesc.set(ValueLayout.JAVA_BOOLEAN, 30, false);                 // enable_color_write_mask

            // ── SDL_GPUVertexInputState at offset 16 (32 bytes) ────────
            // Two parallel arrays: buffer_descriptions + attributes.
            // Allocate from tmp arena; pointer fields go into the
            // VertexInputState sub-struct.
            MemorySegment vbDescArr;
            MemorySegment vaArr;
            int vbDescCount;
            int vaCount;
            if (vertexInput.bufferDescriptions().length > 0) {
                vbDescCount = vertexInput.bufferDescriptions().length;
                vbDescArr = tmp.allocate(SIZEOF_GPU_VERTEX_BUFFER_DESCRIPTION * vbDescCount);
                for (int i = 0; i < vbDescCount; i++) {
                    VertexBufferDescription d = vertexInput.bufferDescriptions()[i];
                    long base = i * SIZEOF_GPU_VERTEX_BUFFER_DESCRIPTION;
                    vbDescArr.set(ValueLayout.JAVA_INT, base + 0, d.slot());
                    vbDescArr.set(ValueLayout.JAVA_INT, base + 4, d.pitch());
                    vbDescArr.set(ValueLayout.JAVA_INT, base + 8, d.inputRate());
                    vbDescArr.set(ValueLayout.JAVA_INT, base + 12, d.instanceStepRate());
                }
            } else {
                vbDescCount = 0;
                vbDescArr = MemorySegment.NULL;
            }
            if (vertexInput.attributes().length > 0) {
                vaCount = vertexInput.attributes().length;
                vaArr = tmp.allocate(SIZEOF_GPU_VERTEX_ATTRIBUTE * vaCount);
                for (int i = 0; i < vaCount; i++) {
                    VertexAttribute a = vertexInput.attributes()[i];
                    long base = i * SIZEOF_GPU_VERTEX_ATTRIBUTE;
                    vaArr.set(ValueLayout.JAVA_INT, base + 0, a.location());
                    vaArr.set(ValueLayout.JAVA_INT, base + 4, a.bufferSlot());
                    vaArr.set(ValueLayout.JAVA_INT, base + 8, a.format());
                    vaArr.set(ValueLayout.JAVA_INT, base + 12, a.offset());
                }
            } else {
                vaCount = 0;
                vaArr = MemorySegment.NULL;
            }
            // VertexInputState: ADDRESS (descs) + Int (count) + ADDRESS (attrs) + Int (count)
            // Offsets are absolute within the parent GraphicsPipelineCreateInfo
            // (vertex_input_state starts at byte 16).
            info.set(ValueLayout.ADDRESS, 16, vbDescArr);
            info.set(ValueLayout.JAVA_INT, 24, vbDescCount);
            info.set(ValueLayout.ADDRESS, 32, vaArr);
            info.set(ValueLayout.JAVA_INT, 40, vaCount);
            // bytes 44..47: trailing padding inside VertexInputState

            // ── Top-level fields ──────────────────────────────────────────
            info.set(ValueLayout.ADDRESS, 0,   vertexShader.handle());    // vertex_shader
            info.set(ValueLayout.ADDRESS, 8,   fragmentShader.handle());  // fragment_shader
            info.set(ValueLayout.JAVA_INT, 48, primitiveType);            // primitive_type
            // bytes 49..51: padding (primitive_type ends at 52, where rasterizer begins)

            // ── SDL_GPURasterizerState at offset 52 (28 bytes) ─────────
            //   offset  0  fill_mode                  JAVA_INT (4)
            //   offset  4  cull_mode                  JAVA_INT (4)
            //   offset  8  front_face                 JAVA_INT (4)
            //   offset 12  depth_bias_constant_factor JAVA_FLOAT (4)
            //   offset 16  depth_bias_clamp           JAVA_FLOAT (4)
            //   offset 20  depth_bias_slope_factor    JAVA_FLOAT (4)
            //   offset 24  enable_depth_bias          JAVA_BOOLEAN (1)
            //   offset 25  enable_depth_clip          JAVA_BOOLEAN (1)
            //   offset 26..27 padding (ends at 80)
            info.set(ValueLayout.JAVA_INT, 52, SDL_GPU_FILLMODE_FILL);
            // (v9 step-8 debug) CULLMODE_BACK restored. We confirmed
            // (v9 step-7 with CULLMODE_NONE + raw NDC pass-through)
            // that vertices ARE being read — the cube silhouette
            // covered the whole screen because the cube's vertices
            // reach the viewport corners. With CULLMODE_BACK, only
            // front-facing triangles render; with correct CCW winding
            // from outside we should see 3 of 6 faces (the +Z, +X, +Y
            // visible-from-camera faces for the cube centered at origin
            // viewed from +Z). The smoke test's -Z face winding was
            // already swapped to 0,3,7 / 0,7,4 to be CCW from -Z.
            info.set(ValueLayout.JAVA_INT, 56, cullMode);
            info.set(ValueLayout.JAVA_INT, 60, SDL_GPU_FRONTFACE_COUNTER_CLOCKWISE);
            info.set(ValueLayout.JAVA_FLOAT, 64, 0.0f);  // depth_bias_constant_factor
            info.set(ValueLayout.JAVA_FLOAT, 68, 0.0f);  // depth_bias_clamp
            info.set(ValueLayout.JAVA_FLOAT, 72, 0.0f);  // depth_bias_slope_factor
            info.set(ValueLayout.JAVA_BOOLEAN, 76, false);  // enable_depth_bias
            info.set(ValueLayout.JAVA_BOOLEAN, 77, true);   // enable_depth_clip

            // ── SDL_GPUMultisampleState at offset 80 (12 bytes) ────────
            //   offset  0  sample_count             JAVA_INT (4)
            //   offset  4  sample_mask              JAVA_INT (4)
            //   offset  8  enable_mask              JAVA_BOOLEAN (1)
            //   offset  9  enable_alpha_to_coverage JAVA_BOOLEAN (1)
            //   offset 10..11 padding (ends at 92)
            info.set(ValueLayout.JAVA_INT, 80, SDL_GPU_SAMPLECOUNT_1);
            info.set(ValueLayout.JAVA_INT, 84, 0);                     // sample_mask
            info.set(ValueLayout.JAVA_BOOLEAN, 88, false);             // enable_mask
            info.set(ValueLayout.JAVA_BOOLEAN, 89, false);             // enable_alpha_to_coverage

            // ── SDL_GPUDepthStencilState at offset 92 (44 bytes) ──────
            //   offset  0  compare_op                JAVA_INT (4)
            //   offset  4  back_stencil_state        StencilOpState (16)
            //   offset 20  front_stencil_state       StencilOpState (16)
            //   offset 36  compare_mask              JAVA_BYTE (1)
            //   offset 37  write_mask                JAVA_BYTE (1)
            //   offset 38  enable_depth_test         JAVA_BOOLEAN (1)
            //   offset 39  enable_depth_write        JAVA_BOOLEAN (1)
            //   offset 40  enable_stencil_test       JAVA_BOOLEAN (1)
            //   offset 41..43 padding (ends at 136)
            info.set(ValueLayout.JAVA_INT, 92, SDL_GPU_COMPAREOP_LESS_OR_EQUAL);
            // Stencil op states (back: 96..111, front: 112..127) — left at
            // default zeros (all ops = INVALID = 0, never reaches because
            // enable_stencil_test = false).
            info.set(ValueLayout.JAVA_BYTE, 128, (byte) 0xFF);   // compare_mask: all bits
            info.set(ValueLayout.JAVA_BYTE, 129, (byte) 0xFF);   // write_mask: all bits
            // (v9 step-9) Re-enable depth test + write now that the MVP
            // view-translation bug is fixed (was at m[3]/m[7]/m[11] —
            // last ROW instead of last COLUMN, which made V * pos put
            // the eyeZ translation in the homogeneous W rather than the
            // Z component, breaking the perspective divide). With a
            // correct MVP, front-facing triangles land at smaller depth
            // than back-facing ones, and the depth test gives us a real
            // 3D render rather than a flat hexagon silhouette.
            //
            // hasDepthStencil is computed here (referenced at offsets
            // 130/131 and 152) so both call sites agree.
            boolean hasDepthStencil = depthStencilFormat != 0;
            info.set(ValueLayout.JAVA_BOOLEAN, 130, hasDepthStencil && depthTest);  // depth_test
            info.set(ValueLayout.JAVA_BOOLEAN, 131, hasDepthStencil && depthWrite);  // depth_write
            info.set(ValueLayout.JAVA_BOOLEAN, 132, false);            // enable_stencil_test

            // ── SDL_GPUGraphicsPipelineTargetInfo at offset 136 (24 bytes) ──
            //   offset  0  color_target_descriptions  ADDRESS (8)
            //   offset  8  num_color_targets          JAVA_INT (4)
            //   offset 12  depth_stencil_format       JAVA_INT (4)
            //   offset 16  has_depth_stencil_target   JAVA_BOOLEAN (1)
            //   offset 17..23 padding (ends at 160)
            //
            // When depthStencilFormat is SDL_GPU_TEXTUREFORMAT_INVALID
            // (=0), the caller wants no depth target — so we also clear
            // has_depth_stencil_target to false; otherwise SDL3 debug
            // validation complains at pipeline-creation time. When a
            // real depth format is supplied, has_depth_stencil_target=true
            // is what makes SDL3's debug validation happy at pipeline-
            // creation AND render-pass time (the matching depth texture
            // must be attached to beginRenderPass).
            info.set(ValueLayout.ADDRESS, 136, colorDesc);
            info.set(ValueLayout.JAVA_INT, 144, 1);                       // num_color_targets
            info.set(ValueLayout.JAVA_INT, 148, depthStencilFormat);      // depth_stencil_format
            info.set(ValueLayout.JAVA_BOOLEAN, 152, hasDepthStencil);     // has_depth_stencil_target

            // props at offset 160 — no properties needed, leave as 0.
            // info[160] = 0 (already zero from allocate)
            // bytes 164..167 trailing padding to 168-byte size — also zero.

            pipelineHandle = (MemorySegment) SDL_CreateGPUGraphicsPipeline.invokeExact(
                    device.handle(), info);
        }
        if (pipelineHandle.equals(MemorySegment.NULL)) {
            throw SdlNative.fail("SDL_CreateGPUGraphicsPipeline",
                    "primitive=" + primitiveType + " format=" + colorFormat);
        }
        return new SdlGpuGraphicsPipeline(device, pipelineHandle);
    }
}
