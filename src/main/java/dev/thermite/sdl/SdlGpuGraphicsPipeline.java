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
 * <p><b>Layout of {@code SDL_GPUGraphicsPipelineCreateInfo}.</b> 192
 * bytes, with the rasterizer/multisample/depth-stencil/target sub-
 * structs inlined (not pointers). The full offset table lives in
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
        if (device == null) throw new NullPointerException("device");
        if (vertexShader == null) throw new NullPointerException("vertexShader");
        if (fragmentShader == null) throw new NullPointerException("fragmentShader");
        if (vertexInput == null) throw new NullPointerException("vertexInput");

        MemorySegment pipelineHandle;
        try (Arena tmp = Arena.ofConfined()) {
            // Allocate the SDL_GPUGraphicsPipelineCreateInfo and all its
            // inline sub-structs (VertexInputState, RasterizerState,
            // MultisampleState, DepthStencilState, GraphicsPipelineTargetInfo)
            // plus the color desc array and the two vertex-input arrays.
            MemorySegment info = tmp.allocate(SIZEOF_GPU_GRAPHICS_PIPELINE_CREATE_INFO);
            MemorySegment colorDesc = tmp.allocate(SIZEOF_GPU_COLOR_TARGET_DESCRIPTION);

            // ── SDL_GPUColorTargetDescription at colorDesc (40 bytes) ──
            // Layout:
            //   offset 0  format                  JAVA_INT (4)
            //   offset 4  blend_state             SDL_GPUColorTargetBlendState (32 bytes):
            //     offset  0  src_color_blendfactor   JAVA_INT (4)
            //     offset  4  dst_color_blendfactor   JAVA_INT (4)
            //     offset  8  color_blend_op          JAVA_INT (4)
            //     offset 12  src_alpha_blendfactor   JAVA_INT (4)
            //     offset 16  dst_alpha_blendfactor   JAVA_INT (4)
            //     offset 20  alpha_blend_op          JAVA_INT (4)
            //     offset 24  color_write_mask        JAVA_INT (4)  ← Uint32 bitmask; 0 = write NOTHING!
            //     offset 28  enable_blend            JAVA_BYTE (1)
            //     offset 29  enable_color_write_mask JAVA_BYTE (1)
            //     offset 30..31 padding
            //   offset 36..39 trailing padding to 8-byte alignment
            //
            // (v9 step-6 fix) The earlier write at offsets 28 + 36
            // (label "enable_color_write_mask" + "enable_blend") was
            // actually writing to color_write_mask (offset 28 = Uint32
            // bitmask) and to trailing padding past the struct (offset
            // 36). color_write_mask=0 means "no channels are written",
            // so the fragment shader's output was silently discarded by
            // the blend state — leaving the swapchain showing only the
            // sky-blue clear. The fix is to write the Uint32 bitmask
            // properly (0xF = RGBA) at offset 28, then the two boolean
            // flags at offsets 32 + 33 inside the blend state.
            colorDesc.set(ValueLayout.JAVA_INT, 0, colorFormat);
            // Blend state — overwrite (no blend). We still write a valid
            // ONE/ZERO/ADD combination so a future change flipping
            // enable_blend doesn't crash validation.
            colorDesc.set(ValueLayout.JAVA_INT, 4, SDL_GPU_BLENDFACTOR_ONE);    // src_color_blendfactor
            colorDesc.set(ValueLayout.JAVA_INT, 8, SDL_GPU_BLENDFACTOR_ZERO);   // dst_color_blendfactor
            colorDesc.set(ValueLayout.JAVA_INT, 12, SDL_GPU_BLENDOP_ADD);       // color_blend_op
            colorDesc.set(ValueLayout.JAVA_INT, 16, SDL_GPU_BLENDFACTOR_ONE);   // src_alpha_blendfactor
            colorDesc.set(ValueLayout.JAVA_INT, 20, SDL_GPU_BLENDFACTOR_ZERO);  // dst_alpha_blendfactor
            colorDesc.set(ValueLayout.JAVA_INT, 24, SDL_GPU_BLENDOP_ADD);       // alpha_blend_op
            colorDesc.set(ValueLayout.JAVA_INT, 28, 0xF);                       // color_write_mask: R|G|B|A
            colorDesc.set(ValueLayout.JAVA_BOOLEAN, 32, false);                 // enable_blend
            colorDesc.set(ValueLayout.JAVA_BOOLEAN, 33, false);                 // enable_color_write_mask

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
            info.set(ValueLayout.ADDRESS, 16, vbDescArr);
            info.set(ValueLayout.JAVA_INT, 24, vbDescCount);
            info.set(ValueLayout.ADDRESS, 32, vaArr);
            info.set(ValueLayout.JAVA_INT, 40, vaCount);
            // bytes 48..55: primitive_type (4) + 4 padding

            // ── Top-level fields ──────────────────────────────────────────
            info.set(ValueLayout.ADDRESS, 0,   vertexShader.handle());    // vertex_shader
            info.set(ValueLayout.ADDRESS, 8,   fragmentShader.handle());  // fragment_shader
            info.set(ValueLayout.JAVA_INT, 48, primitiveType);            // primitive_type

            // ── SDL_GPURasterizerState at offset 56 (32 bytes) ─────────
            info.set(ValueLayout.JAVA_INT, 56, SDL_GPU_FILLMODE_FILL);
            // (v9 step-6 debug) Temporarily CULLMODE_NONE to bypass
            // the suspected per-face winding mistake and confirm the
            // cube is actually drawing. Once we see the textured cube
            // we can flip the per-face indices to canonical CCW-from-
            // outside order and revert to CULLMODE_BACK.
            info.set(ValueLayout.JAVA_INT, 60, SDL_GPU_CULLMODE_NONE);
            info.set(ValueLayout.JAVA_INT, 64, SDL_GPU_FRONTFACE_COUNTER_CLOCKWISE);
            info.set(ValueLayout.JAVA_FLOAT, 68, 0.0f);
            info.set(ValueLayout.JAVA_FLOAT, 72, 0.0f);
            info.set(ValueLayout.JAVA_FLOAT, 76, 0.0f);
            info.set(ValueLayout.JAVA_BOOLEAN, 80, false);  // enable_depth_bias
            info.set(ValueLayout.JAVA_BOOLEAN, 81, false);  // enable_depth_clip

            // ── SDL_GPUMultisampleState at offset 88 (16 bytes) ────────
            info.set(ValueLayout.JAVA_INT, 88, SDL_GPU_SAMPLECOUNT_1);
            info.set(ValueLayout.JAVA_INT, 92, 0);
            info.set(ValueLayout.JAVA_BOOLEAN, 96, false);  // enable_mask
            info.set(ValueLayout.JAVA_BOOLEAN, 97, false);  // enable_alpha_to_coverage

            // ── SDL_GPUDepthStencilState at offset 104 (48 bytes) ─────
            // v9 step-6: depth test + depth write DISABLED again. After
            // the color_write_mask=0 fix above (which lets the fragment
            // shader output reach the framebuffer), we still see "only
            // blue". This is the next hypothesis to test: maybe the
            // depth attachment is somehow blocking all fragments. With
            // both flags false, every fragment passes regardless of z,
            // so the depth attachment is effectively disabled. If THIS
            // is what makes the triangle/cube appear, the depth-state
            // bytes 104..151 contain a bug we haven't located yet.
            info.set(ValueLayout.JAVA_INT, 104, SDL_GPU_COMPAREOP_LESS_OR_EQUAL);
            info.set(ValueLayout.JAVA_BYTE, 140, (byte) 0xFF);
            info.set(ValueLayout.JAVA_BYTE, 141, (byte) 0xFF);
            info.set(ValueLayout.JAVA_BOOLEAN, 142, false); // enable_depth_test
            info.set(ValueLayout.JAVA_BOOLEAN, 143, false); // enable_depth_write
            info.set(ValueLayout.JAVA_BOOLEAN, 144, false); // enable_stencil_test

            // ── SDL_GPUGraphicsPipelineTargetInfo at offset 152 (32 bytes) ──
            // v9 step-3: declare a depth-stencil target. Without
            // has_depth_stencil_target=true here, SDL3 debug-mode
            // validation trips an assertion at beginRenderPass time when
            // the depth ptr is non-null. The format comes from the
            // caller (typically device.preferredDepthStencilFormat() so
            // pipeline and depth texture agree) — mismatches here are
            // caught at beginRenderPass by SDL3's debug validation.
            info.set(ValueLayout.ADDRESS, 152, colorDesc);
            info.set(ValueLayout.JAVA_INT, 160, 1);                       // num_color_targets
            info.set(ValueLayout.JAVA_INT, 164, depthStencilFormat);      // depth_stencil_format
            info.set(ValueLayout.JAVA_BOOLEAN, 168, true);                 // has_depth_stencil_target

            // props at offset 184 — no properties needed, leave as 0.
            // info[184] = 0 (already zero from allocate)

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
