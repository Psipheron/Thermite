package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static dev.thermite.sdl.SdlNative.*;

/**
 * End-to-end smoke test for the SDL_GPU swapchain path on macOS via JDK 25 FFM.
 *
 * <p>Exercises, in order:
 *
 * <ol>
 *   <li>{@code glfwInit} (owns {@code NSApp}).</li>
 *   <li>{@code glfwCreateWindow} with {@code GLFW_NO_API}.</li>
 *   <li>{@link SdlGpuDevice#create()} → Metal device.</li>
 *   <li>{@link SdlGpuDevice#claimWindow(MemorySegment)} adopts the GLFW
 *       {@code NSWindow} via {@code SDL_PROP_WINDOW_CREATE_COCOA_WINDOW_POINTER}.</li>
 *   <li>{@link SdlGpuDevice#createBuffer(int, int)} for a vertex buffer and
 *       an index buffer.</li>
 *   <li>{@link SdlGpuDevice#createTransferBuffer(int, int)} for the
 *       staging areas (one per upload).</li>
 *   <li>{@link SdlGpuCommandBuffer#beginCopyPass()} +
 *       {@link SdlGpuCopyPass#uploadToBuffer} — copies the mapped vertex
 *       array and the mapped index array from staging into GPU-side
 *       buffers.</li>
 *   <li>Real pipeline with vertex input state (one FLOAT3 attribute at
 *       location 0, one buffer slot at slot 0, pitch 12, VERTEX rate).
 *       Vertex shader declares {@code constant float4x4&amp; mvp [[buffer(0)]]}
 *       and multiplies the input position by it; fragment shader emits
 *       solid pink. SDL_GPUShaderCreateInfo declares num_uniform_buffers=1
 *       so the push call lands on slot 0.</li>
 *   <li>{@link SdlGpuCommandBuffer#beginRenderPass()} (with depth target) +
 *       {@link SdlGpuCommandBuffer#pushVertexUniformData(int, MemorySegment, int)}
 *       (per-frame perspective × view × rotation-Y MVP) +
 *       {@link SdlGpuRenderPass#bindVertexBuffers} +
 *       {@link SdlGpuRenderPass#bindIndexBuffer} +
 *       {@link SdlGpuRenderPass#bindGraphicsPipeline} +
 *       {@link SdlGpuRenderPass#drawIndexedPrimitives} + end. Render
 *       loop runs 600 frames (~10s at 60Hz) so the cube visibly rotates
 *       360° around Y before exit.</li>
 *   <li>{@link SdlGpuCommandBuffer#submit()}.</li>
 * </ol>
 *
 * <p>Run with {@code -XstartOnFirstThread} so the JVM main thread becomes
 * the macOS main thread — required by SDL3's Cocoa init.
 */
public final class SdlGpuSmokeTest {

    private SdlGpuSmokeTest() {}

    public static void smokeTest() throws Throwable {
        // (1) GLFW first, owning NSApp. macOS Cocoa GLFW glue requires the
        //     main thread; -XstartOnFirstThread on the JVM gives us that.
        if (!(boolean) GLFW_Init.invokeExact()) {
            throw new IllegalStateException("glfwInit failed");
        }
        try {
            // (2) Tell GLFW not to make a GL context. Without this, GLFW
            //     would call NSOpenGLContext on the view's layer, blocking
            //     SDL_GPU from swapping in CAMetalLayer via
            //     SDL_ClaimWindowForGPUDevice.
            GLFW_WindowHint.invokeExact(GLFW_CLIENT_API, GLFW_NO_API);
            runGlfwWindowPhase(800, 600, "Thermite v9 Smoke");
        } finally {
            GLFW_Terminate.invokeExact();
        }
    }

    private static void runGlfwWindowPhase(int winW, int winH, String title) throws Throwable {
        // (3) GLFW window creation.
        MemorySegment glfwWindow;
        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment titleStr = tmp.allocateFrom(title);
            glfwWindow = (MemorySegment) GLFW_CreateWindow.invokeExact(
                    winW, winH, titleStr, MemorySegment.NULL, MemorySegment.NULL);
        }
        if (glfwWindow.equals(MemorySegment.NULL)) {
            throw new IllegalStateException("glfwCreateWindow returned NULL");
        }
        System.out.println("[Smoke] GLFW window created at 0x"
                + Long.toHexString(glfwWindow.address()));

        try {
            // (4) Pull the NSWindow* out of the GLFW window.
            MemorySegment nswindow = (MemorySegment) GLFW_GetCocoaWindow.invokeExact(glfwWindow);
            if (nswindow.equals(MemorySegment.NULL)) {
                throw new IllegalStateException("glfwGetCocoaWindow returned NULL");
            }
            System.out.println("[Smoke] NSWindow* = 0x"
                    + Long.toHexString(nswindow.address()));

            // (5) SDL3 init as a guest in NSApp.
            if (!(boolean) SDL_Init.invokeExact(SDL_INIT_VIDEO)) {
                throw SdlNative.fail("SDL_Init", "VIDEO=0x" + Integer.toHexString(SDL_INIT_VIDEO));
            }
            int wasInit = (int) SDL_WasInit.invokeExact(0);
            if ((wasInit & SDL_INIT_VIDEO) == 0) {
                throw new IllegalStateException(
                        "SDL_Init returned true but VIDEO bit unset; WasInit=0x"
                                + Integer.toHexString(wasInit));
            }

            try (SdlGpuDevice device = SdlGpuDevice.create();
                 SdlGpuWindow window = device.claimWindow(nswindow)) {
                System.out.println("[Smoke] SDL_GPU device created at 0x"
                        + Long.toHexString(device.handle().address())
                        + ", driver=" + device.driver());
                System.out.println("[Smoke] SDL_Window adopted from NSWindow: 0x"
                        + Long.toHexString(window.handle().address()));

                runGpuPhases(device, window, glfwWindow);
            } finally {
                SDL_Quit.invokeExact();
            }
        } finally {
            GLFW_DestroyWindow.invokeExact(glfwWindow);
        }
    }

    private static void runGpuPhases(SdlGpuDevice device, SdlGpuWindow window,
                                     MemorySegment glfwWindow) throws Throwable {
        // ── Vertex data: a unit cube (8 corners × (float3 + float2)) ────
        // Vertex index encoding (bit 2 = x_sign, bit 1 = y_sign, bit 0 = z_sign,
        // with 0 = -1 and 1 = +1):
        //   0 = (-,-,-)   1 = (-,-,+)   2 = (-,+,+)   3 = (-,+,-)
        //   4 = (+,-,-)   5 = (+,-,+)   6 = (+,+,+)   7 = (+,+,-)
        // 12 triangles, 36 indices, CCW from outside, CULLMODE_BACK wired
        // in the pipeline so back-faces drop out.
        //
        // Each vertex carries a (u, v) UV pair in [0, 1]. UVs are face-
        // aligned projections of the cube's local axes so the checkerboard
        // pattern moves with the cube as it rotates:
        //
        //   +Z face: u = (x+1)/2, v = (y+1)/2   (verts 1, 2, 5, 6)
        //   -Z face: u = (x+1)/2, v = (y+1)/2   (verts 0, 3, 4, 7)
        //   +X face: u = (1-z)/2, v = (y+1)/2   (verts 4, 5, 6, 7)
        //   -X face: u = (z+1)/2, v = (y+1)/2   (verts 0, 1, 2, 3)
        //   +Y face: u = (x+1)/2, v = (1-z)/2   (verts 2, 3, 6, 7)
        //   -Y face: u = (x+1)/2, v = (z+1)/2   (verts 0, 1, 4, 5)
        //
        // Layout per vertex: 5 floats (20 bytes), in order pos.x, pos.y,
        // pos.z, u, v. Vertex input state has one FLOAT3 attribute at
        // location 0 (offset 0) and one FLOAT2 attribute at location 1
        // (offset 12), both reading from slot 0.
        final float[] cubeVerts = {
                // pos.x   pos.y   pos.z   u      v
                /* 0 (-x,-y,-z) */ -1f, -1f, -1f,  0.0f, 0.0f,
                /* 1 (-x,-y,+z) */ -1f, -1f, +1f,  0.0f, 1.0f,
                /* 2 (-x,+y,+z) */ -1f, +1f, +1f,  1.0f, 1.0f,
                /* 3 (-x,+y,-z) */ -1f, +1f, -1f,  1.0f, 0.0f,
                /* 4 (+x,-y,-z) */ +1f, -1f, -1f,  0.0f, 0.0f,
                /* 5 (+x,-y,+z) */ +1f, -1f, +1f,  0.0f, 1.0f,
                /* 6 (+x,+y,+z) */ +1f, +1f, +1f,  1.0f, 1.0f,
                /* 7 (+x,+y,-z) */ +1f, +1f, -1f,  1.0f, 0.0f,
        };
        final short[] indices = {
                // (v9 step-8) All faces wound CCW from outside.
                //
                // With CULLMODE_BACK + FRONTFACE_COUNTER_CLOCKWISE, only
                // CCW-from-outside triangles render. The earlier index
                // order had all faces wound CW from outside — confirmed
                // by the v9 step-7 diagnostic where CULLMODE_BACK + raw
                // NDC pass-through yielded "just blue" (all 12 triangles
                // culled as back-facing). The fix is to reverse the
                // vertex order of each face so the normal points OUT of
                // the cube (the cross product (b-a) × (c-a) gives the
                // outward normal for CCW-from-outside winding).
                //
                // +Z face (front) — verts 1, 2, 5, 6 all have z=+1
                // CCW from +Z: 1 → 6 → 2 (bottom-left → top-right → top-left)
                1, 6, 2,   1, 5, 6,
                // -Z face (back) — verts 0, 3, 4, 7 all have z=-1
                // CCW from -Z: 0 → 4 → 7 (bottom-right → top-right → top-left)
                0, 4, 7,   0, 7, 3,
                // +X face (right) — verts 4, 5, 6, 7 all have x=+1
                // CCW from +X: 4 → 6 → 5 (bottom-back → top-back → top-front)
                4, 6, 5,   4, 7, 6,
                // -X face (left) — verts 0, 1, 2, 3 all have x=-1
                // CCW from -X: 0 → 2 → 3 (bottom-front → top-front → top-back)
                0, 2, 3,   0, 3, 1,
                // +Y face (top) — verts 2, 3, 6, 7 all have y=+1
                // CCW from +Y: 2 → 6 → 3 (front-right → back-right → back-left)
                2, 6, 3,   2, 7, 6,
                // -Y face (bottom) — verts 0, 1, 4, 5 all have y=-1
                // CCW from -Y: 0 → 5 → 1 (back-left → back-right → front-right)
                0, 5, 1,   0, 4, 5,
        };
        final int vertexBytes = cubeVerts.length * Float.BYTES; // 160 (8 verts × 5 floats × 4 bytes)
        final int indexBytes = indices.length * Short.BYTES;    // 72

        // Create the GPU-side vertex + index buffers. Staging transfer
        // buffers are per-upload (allocated inside the upload helpers)
        // because their sizes differ.
        try (SdlGpuBuffer vertexBuffer = device.createBuffer(
                SDL_GPU_BUFFERUSAGE_VERTEX, vertexBytes);
             SdlGpuBuffer indexBuffer = device.createBuffer(
                SDL_GPU_BUFFERUSAGE_INDEX, indexBytes)) {

            // ── Inline MSL shaders ────────────────────────────────────────
            // Vertex shader reads position (attribute 0) + UV (attribute 1)
            // from the combined vertex buffer at slot 0, multiplies the
            // position by the MVP pushed to uniform-buffer slot 0, and
            // forwards the UV to the fragment stage via the VOut struct.
            //
            // Fragment shader samples the bound checkerboard texture with
            // `tex.sample(s, in.uv)` and returns the result as the output
            // colour. Declares one texture+sampler pair at slot 0, which
            // matches the SDL_GPUShaderCreateInfo.num_samplers=1 we pass
            // to createShader. The matching bindFragmentSamplers call
            // lives in the per-frame render-pass body below.
            //
            // Note: MSL puts float4x4 / float4 / texture2d / sampler in
            // the `metal::` namespace. The bare identifiers work in shader
            // source files compiled by xcrun metal, but SDL3 feeds the
            // source to MTLLibrary which expects the qualified names —
            // `unknown type name 'float4x4'` / `unknown type name
            // 'texture2d'` are the symptoms if you forget.
            // Vertex and fragment shaders share the VOut struct. SDL_GPU
            // (per the MSL conventions section of the SDL_CreateGPUShader
            // docs) requires the fragment shader's [[stage_in]] struct to
            // be the exact same type the vertex shader writes back via its
            // return value. Earlier smoke tests used a separate FragmentIn
            // struct, which Metal's linker rejects — the symptom was a
            // failed SDL_CreateGPUShader (NULL handle, empty SDL_GetError)
            // and a no-op pipeline that only ever drew the clear colour.
            //
            // The struct must also be defined OUTSIDE the [[stage_in]]
            // decoration's data members (no [[attribute(N)]] on fragment
            // inputs — that attribute only applies to vertex stages).
            String vertexMSL =
                    "struct VIn { float3 pos [[attribute(0)]];\n"
                  + "             float2 uv  [[attribute(1)]]; };\n"
                  + "struct VOut { float4 pos [[position]];\n"
                  + "              float2 uv; };\n"
                  + "vertex VOut vsMain(VIn in [[stage_in]],\n"
                  + "                   constant metal::float4x4& mvp [[buffer(0)]]) {\n"
                  + "  VOut out;\n"
                  + "  out.pos = mvp * float4(in.pos, 1);\n"
                  + "  out.uv = in.uv;\n"
                  + "  return out;\n"
                  + "}\n";
            String fragmentMSL =
                    "struct VOut { float4 pos [[position]];\n"
                  + "              float2 uv; };\n"
                  + "fragment float4 fsMain(VOut in [[stage_in]]) {\n"
                  + "  // (v9 step-6 debug) Return bright green to make\n"
                  + "  // the cube unambiguously distinguishable from the\n"
                  + "  // sky-blue clear. If the cube is rendering at all,\n"
                  + "  // it will now show up as a bright green object on\n"
                  + "  // a blue background. If it stays all-blue, the\n"
                  + "  // draw call is producing no fragments.\n"
                  + "  // (v9 step-6) Sampler declarations removed: SDL_GPU\n"
                  + "  // hard-asserts 'Missing fragment sampler binding!'\n"
                  + "  // when a shader declares [[sampler(N)]] without a\n"
                  + "  // matching bindFragmentSamplers call in the render\n"
                  + "  // pass. We're disabling the bind call for this\n"
                  + "  // diagnostic to test whether it was corrupting\n"
                  + "  // draw state — so we must also drop the sampler\n"
                  + "  // declarations from the shader or SDL_GPU aborts.\n"
                  + "  return metal::float4(0.0, 1.0, 0.0, 1.0);\n"
                  + "}\n";

            try (SdlGpuShader vertexShader = device.createShader(
                    SDL_GPU_SHADERFORMAT_MSL, SDL_GPU_SHADERSTAGE_VERTEX,
                    vertexMSL, "vsMain");
                 SdlGpuShader fragmentShader = device.createShader(
                    SDL_GPU_SHADERFORMAT_MSL, SDL_GPU_SHADERSTAGE_FRAGMENT,
                    fragmentMSL, "fsMain", /* numSamplers= */ 0)) {

                // Vertex input state: one buffer slot at slot 0, pitch 20
                // bytes (one float3 + one float2 = 5 × 4 = 20 bytes),
                // per-vertex. Two attributes: a FLOAT3 at location 0
                // reading from slot 0 at offset 0 (position) and a FLOAT2
                // at location 1 reading from slot 0 at offset 12 (UV).
                SdlGpuGraphicsPipeline.VertexInputDescription viDesc =
                        new SdlGpuGraphicsPipeline.VertexInputDescription(
                                new SdlGpuGraphicsPipeline.VertexBufferDescription[] {
                                        new SdlGpuGraphicsPipeline.VertexBufferDescription(
                                                0, 20, SDL_GPU_VERTEXINPUTRATE_VERTEX, 0),
                                },
                                new SdlGpuGraphicsPipeline.VertexAttribute[] {
                                        new SdlGpuGraphicsPipeline.VertexAttribute(
                                                0, 0, SDL_GPU_VERTEXELEMENTFORMAT_FLOAT3, 0),
                                        new SdlGpuGraphicsPipeline.VertexAttribute(
                                                1, 0, SDL_GPU_VERTEXELEMENTFORMAT_FLOAT2, 12),
                                });

                try (SdlGpuGraphicsPipeline pipeline = device.createGraphicsPipeline(
                        SDL_GPU_PRIMITIVETYPE_TRIANGLELIST,
                        SDL_GPU_TEXTUREFORMAT_B8G8R8A8_UNORM,
                        device.preferredDepthStencilFormat(),
                        viDesc,
                        vertexShader, fragmentShader)) {
                    System.out.println("[Smoke] cube shaders + pipeline + buffers created ("
                            + cubeVerts.length / 5 + " vertices (pos+uv), "
                            + indices.length / 3 + " triangles, pitch 20 bytes)");

                    // Upload vertex + index arrays via copy passes.
                    uploadFloats(device, vertexBuffer, cubeVerts, vertexBytes, "v9-step4-upload-vertices");
                    uploadShorts(device, indexBuffer, indices, indexBytes, "v9-step4-upload-indices");

                    // (v9 textured cube) Create the 8×8 RGBA8 checkerboard
                    // texture, upload the pixel data once, and create the
                    // NEAREST/CLAMP sampler. The texture + sampler are
                    // bound per-frame in the render pass via
                    // pass.bindFragmentSamplers(0, ...).
                    final int texW = 8, texH = 8;
                    byte[] checkerRgba = makeCheckerboard(texW, texH);
                    SdlGpuTexture checkerboard = device.createTexture(
                            SDL_GPU_TEXTURETYPE_2D,
                            SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM,
                            SDL_GPU_TEXTUREUSAGE_SAMPLER,
                            texW, texH,
                            /* layerCountOrDepth= */ 1,
                            /* numLevels=          */ 1,
                            SDL_GPU_SAMPLECOUNT_1);
                    try {
                        uploadBytes(device, checkerboard, checkerRgba,
                                texW, texH, /* mipLevel= */ 0,
                                "v9-step4-upload-checkerboard");
                        SdlGpuSampler sampler = device.createSampler(
                                SDL_GPU_FILTER_NEAREST, SDL_GPU_FILTER_NEAREST,
                                SDL_GPU_SAMPLERMIPMAPMODE_NEAREST,
                                SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                                SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                                SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                                /* enableAnisotropy= */ false,
                                /* enableCompare=    */ false);
                        try {
                            System.out.println("[Smoke] checkerboard 8x8 R8G8B8A8 texture + "
                                    + "NEAREST/CLAMP sampler created and uploaded");
                            runSwapchainAcquirePhase(device, window, glfwWindow,
                                    pipeline, vertexBuffer, indexBuffer,
                                    checkerboard, sampler);
                        } finally {
                            sampler.close();
                        }
                    } finally {
                        checkerboard.close();
                    }
                }
            }
        }
    }

    /**
     * Stages a {@code float[]} into {@code target} via a one-shot
     * transfer buffer + copy pass. Allocates the staging buffer, maps it,
     * writes the data, unmaps, encodes the copy, submits.
     */
    private static void uploadFloats(SdlGpuDevice device, SdlGpuBuffer target,
                                     float[] data, int byteCount, String debugLabel) throws Throwable {
        try (SdlGpuTransferBuffer staging = device.createTransferBuffer(
                SDL_GPU_TRANSFERBUFFERUSAGE_UPLOAD, byteCount)) {
            MemorySegment mapped = staging.map(false);
            try {
                for (int i = 0; i < data.length; i++) {
                    mapped.set(ValueLayout.JAVA_FLOAT, i * Float.BYTES, data[i]);
                }
            } finally {
                staging.unmap();
            }
            runCopyPass(device, staging, target, byteCount, debugLabel);
        }
    }

    /**
     * Stages a {@code short[]} (Uint16 indices) into {@code target}.
     * Identical protocol to {@link #uploadFloats} but writes 16-bit
     * elements.
     */
    private static void uploadShorts(SdlGpuDevice device, SdlGpuBuffer target,
                                     short[] data, int byteCount, String debugLabel) throws Throwable {
        try (SdlGpuTransferBuffer staging = device.createTransferBuffer(
                SDL_GPU_TRANSFERBUFFERUSAGE_UPLOAD, byteCount)) {
            MemorySegment mapped = staging.map(false);
            try {
                for (int i = 0; i < data.length; i++) {
                    mapped.set(ValueLayout.JAVA_SHORT, i * Short.BYTES, data[i]);
                }
            } finally {
                staging.unmap();
            }
            runCopyPass(device, staging, target, byteCount, debugLabel);
        }
    }

    /**
     * Stages raw RGBA8 pixel bytes into {@code target} via the texture
     * upload path. The byte layout is tightly-packed
     * {@code width × height × 4} bytes — left-to-right, top-to-bottom.
     * Maps a transfer buffer, copies the bytes in, unmaps, then encodes
     * {@code SDL_UploadToGPUTexture} via a one-shot copy pass.
     *
     * <p>Used by the v9 textured-cube smoke test to push the 8×8
     * checkerboard pattern into a SAMPLER-capable RGBA8 texture once,
     * before the render loop begins (the texture data is static, so
     * re-uploading per frame would be wasted work).
     */
    private static void uploadBytes(SdlGpuDevice device, SdlGpuTexture target,
                                    byte[] pixels, int width, int height,
                                    int mipLevel, String debugLabel) throws Throwable {
        int byteCount = pixels.length;
        try (SdlGpuTransferBuffer staging = device.createTransferBuffer(
                SDL_GPU_TRANSFERBUFFERUSAGE_UPLOAD, byteCount)) {
            MemorySegment mapped = staging.map(false);
            try {
                // Per-byte write loop. MemorySegment.copy has no byte-array
                // source overload (only MemorySegment ↔ MemorySegment), so
                // for a 256-byte 8×8 RGBA8 upload the per-byte loop is
                // fine — at this size it's faster than the bookkeeping of
                // a staging arena + Arena.allocateFrom(JAVA_BYTE, byte[]).
                for (int i = 0; i < byteCount; i++) {
                    mapped.set(ValueLayout.JAVA_BYTE, i, pixels[i]);
                }
            } finally {
                staging.unmap();
            }
            runTextureCopyPass(device, staging, target, width, height,
                    mipLevel, debugLabel);
        }
    }

    /**
     * Generates an {@code width × height × 4}-byte RGBA8 checkerboard
     * pattern. Even-indexed cells are opaque white; odd-indexed cells are
     * opaque red. The contrast is high enough to be unambiguously visible
     * even when the texture is sampled with NEAREST and the cube is
     * rotating. Returns a freshly-allocated byte array (caller-owned).
     */
    private static byte[] makeCheckerboard(int width, int height) {
        byte[] rgba = new byte[width * height * 4];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int i = (y * width + x) * 4;
                boolean white = ((x + y) & 1) == 0;
                rgba[i + 0] = white ? (byte) 0xFF : (byte) 0xE0; // R
                rgba[i + 1] = white ? (byte) 0xFF : (byte) 0x10; // G
                rgba[i + 2] = white ? (byte) 0xFF : (byte) 0x10; // B
                rgba[i + 3] = (byte) 0xFF;                        // A
            }
        }
        return rgba;
    }

    /**
     * Encodes one {@code SDL_UploadToGPUTexture} copy in a one-shot
     * command buffer. Used by {@link #uploadBytes} for the textured-cube
     * smoke test's 8×8 RGBA8 checkerboard. Counterpart of
     * {@link #runCopyPass} which encodes buffer-to-buffer copies.
     */
    private static void runTextureCopyPass(SdlGpuDevice device,
                                           SdlGpuTransferBuffer staging, SdlGpuTexture target,
                                           int width, int height, int mipLevel,
                                           String debugLabel) throws Throwable {
        SdlGpuCommandBuffer cmdbuf = device.acquireCommandBuffer();
        try {
            SdlGpuCopyPass copy = cmdbuf.beginCopyPass();
            try {
                copy.uploadToTexture(staging, 0, target, mipLevel, /* layer= */ 0,
                        width, height);
                copy.end();
            } catch (Throwable t) {
                try { copy.end(); } catch (Throwable endErr) {
                    System.err.println("[Smoke] copy.end on error path also failed: " + endErr);
                }
                throw t;
            }
            cmdbuf.insertDebugLabel(debugLabel);
            cmdbuf.submit();
        } catch (Throwable t) {
            try { cmdbuf.submit(); } catch (Throwable submitErr) {
                System.err.println("[Smoke] upload cmdbuf submit on error path also failed: " + submitErr);
            }
            throw t;
        }
    }

    /**
     * Encodes one {@code SDL_UploadToGPUBuffer} copy in a one-shot
     * command buffer. Shared by the float + short upload helpers.
     */
    private static void runCopyPass(SdlGpuDevice device,
                                    SdlGpuTransferBuffer staging, SdlGpuBuffer target,
                                    int byteCount, String debugLabel) throws Throwable {
        SdlGpuCommandBuffer cmdbuf = device.acquireCommandBuffer();
        try {
            SdlGpuCopyPass copy = cmdbuf.beginCopyPass();
            try {
                copy.uploadToBuffer(staging, 0, target, 0, byteCount);
                copy.end();
            } catch (Throwable t) {
                try { copy.end(); } catch (Throwable endErr) {
                    System.err.println("[Smoke] copy.end on error path also failed: " + endErr);
                }
                throw t;
            }
            cmdbuf.insertDebugLabel(debugLabel);
            cmdbuf.submit();
        } catch (Throwable t) {
            try { cmdbuf.submit(); } catch (Throwable submitErr) {
                System.err.println("[Smoke] upload cmdbuf submit on error path also failed: " + submitErr);
            }
            throw t;
        }
    }

    private static void runSwapchainAcquirePhase(SdlGpuDevice device, SdlGpuWindow window,
                                                 MemorySegment glfwWindow,
                                                 SdlGpuGraphicsPipeline pipeline,
                                                 SdlGpuBuffer vertexBuffer,
                                                 SdlGpuBuffer indexBuffer,
                                                 SdlGpuTexture checkerboard,
                                                 SdlGpuSampler sampler) throws Throwable {
        int swapW = 0, swapH = 0;
        boolean acquired = false;
        // Depth texture holder. Slot 0 holds the current depth texture;
        // we replace it (closing the old one) whenever the swapchain
        // dimensions change. Created lazily on first acquire. Lives for
        // the duration of this phase; closed in the finally block below.
        SdlGpuTexture[] depthHolder = new SdlGpuTexture[1];
        // v9 step-5: how many frames to render. 600 frames at 60Hz is
        // 10 seconds of real time — long enough that the user can sit
        // and watch the cube spin and confirm the swapchain is actually
        // being written (vs. just sitting at a solid clear colour).
        // The earlier 60-frame budget (~1 second) was too short for
        // a human to react and look at the window.
        final int maxFrames = 600;
        try {
            for (int frame = 0; frame < maxFrames; frame++) {
                GLFW_PollEvents.invokeExact();

                if ((boolean) GLFW_WindowShouldClose.invokeExact(glfwWindow)) {
                    System.out.println("[Smoke] GLFW window close requested at frame " + frame);
                    break;
                }

                SdlGpuCommandBuffer cmdbuf = device.acquireCommandBuffer();
                SdlGpuCommandBuffer.SwapchainTexture tex = null;
                try {
                    // v9 step-4: use the *waiting* acquire so the swapchain
                    // paces one frame per loop iteration. The non-waiting
                    // variant returns null after the first frame because the
                    // GPU hasn't consumed prior submissions yet — the loop
                    // "succeeds" but no frames are actually drawn. The
                    // waiting variant blocks until a swapchain image is free,
                    // so each iteration renders + submits one real frame.
                    tex = cmdbuf.waitAndAcquireSwapchainTexture(window);
                    if (tex != null) {
                        // (v9 step-3) Ensure a depth texture matching the
                        // current swapchain dimensions. Reuses the cached
                        // one if dimensions match; closes the old one and
                        // allocates a fresh D32_FLOAT 2D target otherwise.
                        SdlGpuTexture depth = ensureDepthTexture(device, depthHolder[0], tex.width(), tex.height());
                        depthHolder[0] = depth;

                        // v9 step-4: push a real MVP (perspective × view
                        // × rotation-Y at angle = frame * (2π / 60)) into
                        // vertex-stage uniform slot 0. Column-major
                        // float[16] built in a heap array and copied in
                        // one shot — see SdlNative's note on JAVA_FLOAT's
                        // 4-byte alignment requirement for the per-element
                        // write approach's byte-offset footgun.
                        try (Arena mvpArena = Arena.ofConfined()) {
                            MemorySegment mvp = mvpArena.allocate(16 * Float.BYTES);
                            float[] mvpArr = computeMvp(
                                    (float) frame,
                                    (float) tex.width() / (float) tex.height());
                            MemorySegment.copy(mvpArr, 0, mvp, ValueLayout.JAVA_FLOAT, 0, 16);
                            cmdbuf.pushVertexUniformData(0, mvp, 16 * Float.BYTES);
                        }

                        // (v9 step-3) Begin the render pass with both a
                        // colour target (the swapchain image) AND a depth
                        // target (our D32_FLOAT texture). The pipeline was
                        // configured with has_depth_stencil_target=true and
                        // LESS_OR_EQUAL compare; clearing depth to 1.0 means
                        // any fragment at depth <= 1.0 passes. The cube
                        // spans z ∈ [-1, 1] in model space, so the front
                        // faces land well inside the depth range and the
                        // back faces get culled by CULLMODE_BACK.
                        SdlGpuRenderPass pass = cmdbuf.beginRenderPass(
                                new SdlGpuRenderPass.ColorTargetInfo[]{
                                        // (v9 step-7) Sky-blue clear so the
                                        // bright-green fragment output is
                                        // unambiguously visible against it
                                        // (matching the diagnostic v9 step-6
                                        // shader that emits solid green).
                                        SdlGpuRenderPass.ColorTargetInfo.forClear(
                                                tex.texture(), 0.4f, 0.6f, 0.9f, 1.0f),
                                },
                                SdlGpuRenderPass.DepthStencilTargetInfo.forClearDepth(
                                        depth.handle(), 1.0f));
                        try {
                                            pass.bindVertexBuffers(0, vertexBuffer);
                            pass.bindIndexBuffer(indexBuffer, 0, SDL_GPU_INDEXELEMENTSIZE_16BIT);
                            pass.bindGraphicsPipeline(pipeline.handle());
                            // (v9 step-5) Install a full-window viewport.
                            pass.setViewport(0f, 0f,
                                    (float) tex.width(), (float) tex.height(),
                                    0f, 1f);
                            // (v9 step-6 debug) CULLMODE_NONE temporarily to
                            // bypass the winding issue — see SdlGpuGraphicsPipeline's
                            // cull_mode field set to NONE.
                            // (v9 textured cube) Bind the checkerboard texture
                            // + NEAREST/CLAMP sampler to fragment slot 0.
                            // (v9 textured cube) Bind the checkerboard texture
                            // + NEAREST/CLAMP sampler to fragment slot 0.
                            // (v9 step-6) Fragment shader still hard-codes
                            // green for this diagnostic, but the sampler
                            // binding is back on now that we've identified
                            // the real bug (color_write_mask=0 in the
                            // pipeline's blend state). The sampler binding
                            // is mandatory — SDL_GPU hard-asserts 'Missing
                            // fragment sampler binding!' otherwise.
                            pass.bindFragmentSamplers(0, checkerboard, sampler);
                            // 36 indices = 12 triangles, drawn from a
                            // single combined vertex buffer.
                            pass.drawIndexedPrimitives(36, 1, 0, 0, 0);
                            pass.end();
                        } catch (Throwable t) {
                            try { pass.end(); } catch (Throwable endErr) {
                                System.err.println("[Smoke] pass.end on error path also failed: " + endErr);
                            }
                            throw t;
                        }
                    }
                    cmdbuf.insertDebugLabel("v9-step4-frame-" + frame);
                    cmdbuf.submit();
                } catch (Throwable t) {
                    try { cmdbuf.submit(); } catch (Throwable submitErr) {
                        System.err.println("[Smoke] submit on error path also failed: " + submitErr);
                    }
                    throw t;
                }

                if (tex != null) {
                    swapW = tex.width();
                    swapH = tex.height();
                    acquired = true;
                    if (frame == 0) {
                        System.out.println("[Smoke] swapchain acquired on frame " + frame
                                + ": " + swapW + "x" + swapH
                                + ", depth texture=" + depthHolder[0].width() + "x" + depthHolder[0].height());
                        // (v9 step-5) Log the window's on-screen position
                        // once at startup. If the user can't see anything
                        // (and the stdout says frames are being drawn), the
                        // window may have spawned behind the dock or off-
                        // screen on a multi-monitor setup — the x/y here
                        // tells them where to look / drag it back from.
                        try (Arena posArena = Arena.ofConfined()) {
                            MemorySegment xSlot = posArena.allocate(ValueLayout.JAVA_INT);
                            MemorySegment ySlot = posArena.allocate(ValueLayout.JAVA_INT);
                            GLFW_GetWindowPos.invokeExact(glfwWindow, xSlot, ySlot);
                            int wx = xSlot.get(ValueLayout.JAVA_INT, 0);
                            int wy = ySlot.get(ValueLayout.JAVA_INT, 0);
                            System.out.println("[Smoke] GLFW window on-screen position: (" + wx + ", " + wy + ")");
                        }
                    } else if (frame % 60 == 0) {
                        // (v9 step-5) Progress log every 60 frames so the
                        // user can see in real time that frames are
                        // actually being rendered. Each line corresponds
                        // to one second of wall-clock at 60Hz.
                        System.out.println("[Smoke] frame " + frame + "/" + maxFrames
                                + " (" + (frame * 100 / maxFrames) + "%)");
                    } else if (frame == maxFrames - 1) {
                        System.out.println("[Smoke] final frame " + frame
                                + " rendered (" + swapW + "x" + swapH + ")");
                    }
                }
            }
        } finally {
            // Close the depth texture (if any was allocated). The texture
            // must be released before the SdlGpuDevice; the enclosing
            // try-with-resources handles the device.
            if (depthHolder[0] != null) {
                depthHolder[0].close();
            }
        }

        if (!acquired) {
            throw new IllegalStateException(
                    "SDL_AcquireGPUSwapchainTexture returned null on every frame in the pump");
        }

        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment wSlot = tmp.allocate(ValueLayout.JAVA_INT);
            MemorySegment hSlot = tmp.allocate(ValueLayout.JAVA_INT);
            GLFW_GetWindowSize.invokeExact(glfwWindow, wSlot, hSlot);
            int glfwW = wSlot.get(ValueLayout.JAVA_INT, 0);
            int glfwH = hSlot.get(ValueLayout.JAVA_INT, 0);
            System.out.println("[Smoke] GLFW window size=" + glfwW + "x" + glfwH
                    + ", swapchain size=" + swapW + "x" + swapH);
            if (glfwW != swapW || glfwH != swapH) {
                System.out.println("[Smoke] WARNING: swapchain size differs from GLFW window size");
            }
        }
    }

    /**
     * Returns a depth/stencil-target texture sized to match the swapchain.
     * Reuses {@code current} when its dimensions already match; closes it
     * and allocates a fresh one otherwise. The returned texture is owned
     * by the caller (typically closed at end-of-frame or end-of-phase).
     *
     * <p>The v9 step-3 smoke test calls this once per frame on the
     * render-loop's swapchain-acquire callback. On a window resize the
     * new texture is allocated on the resize frame; the old one is
     * released in the same call.
     *
     * <p>For a production renderer this lazy-recreate logic would live
     * in an {@code SdlGpuSwapchain} wrapper class; for v9 it stays
     * inline because the production renderer hasn't landed yet.
     */
    private static SdlGpuTexture ensureDepthTexture(SdlGpuDevice device,
                                                    SdlGpuTexture current,
                                                    int width, int height) throws Throwable {
        if (current != null
                && current.width() == width
                && current.height() == height) {
            return current;
        }
        if (current != null) {
            current.close();
        }
        return device.createTexture2DDepth(width, height);
    }

    // ── v9 step-4 matrix math ──────────────────────────────────────────────
    //
    // Column-major 4×4 matrices: m[col * 4 + row] == M[row][col].
    //
    // The renderer uses P × V × R as the MVP because Metal's shader-stage
    // matrix convention is "M is post-multiplied onto a column vector", so
    // out_clip = M × in_pos means the *right-most* matrix is the model
    // transform and the *left-most* is the projection. We compose them
    // here in the same order to keep the math and the shader in sync.
    //
    // No allocations beyond the caller's destination array: each
    // `matMul4` reuses a single scratch[16] stack frame, which is fine for
    // a 60-frame-per-second smoke test.

    /**
     * Computes the model-view-projection matrix for frame {@code frameIndex}
     * at the given swapchain aspect ratio. The cube spins 360° over 60
     * frames; the perspective and view stay constant across frames.
     *
     * <p>Returns a fresh 16-float column-major array (caller-owned).
     * Reallocated per frame — fine at this scale; for a production renderer
     * we'd cache a single instance field.
     */
    private static float[] computeMvp(float frameIndex, float aspect) {
        float[] p = perspective((float) Math.toRadians(60.0), aspect, 0.1f, 100.0f);
        // (v9 step-8 debug) Camera at z=4.0 instead of z=2.2 to test
        // whether the previous "progress bar" pattern was a cube that
        // was simply too big for the viewport (so we saw the front
        // face fill most of the screen and only saw the back-face
        // culling sweep the silhouette edge left-to-right as the cube
        // rotated). At z=4.0 a unit cube fills ~40% of viewport.
        float[] v = view(0f, 0f, 4.0f);
        // (v9 step-8 debug) NO ROTATION — fixes theta=0 to see the
        // cube at its initial pose (camera looking at +Z face). If
        // the cube is now fully visible, the issue was the rotation
        // animation somehow corrupting the matrix (e.g. NaN at
        // certain angles). After confirming this, we'll re-enable
        // the rotation.
        float theta = 0.0f;
        float[] r = rotationY(theta);
        float[] pv = new float[16];
        matMul4(p, v, pv);
        float[] mvp = new float[16];
        matMul4(pv, r, mvp);
        return mvp;
    }

    /**
     * Right-handed perspective projection that maps to Metal's NDC depth
     * range {@code [0, 1]}. Column-major.
     *
     * <pre>
     * P = [ f/aspect   0     0                    0                     ]
     *     [ 0          f     0                    0                     ]
     *     [ 0          0     far/(near-far)       near*far/(near-far)   ]
     *     [ 0          0    -1                    0                     ]
     *
     * where f = 1 / tan(fovy/2)
     * </pre>
     */
    private static float[] perspective(float fovy, float aspect, float near, float far) {
        float f = (float) (1.0 / Math.tan(fovy * 0.5));
        float[] m = new float[16];
        // Column 0
        m[0 * 4 + 0] = f / aspect;
        // Column 1
        m[1 * 4 + 1] = f;
        // Column 2
        m[2 * 4 + 2] = far / (near - far);
        m[2 * 4 + 3] = -1f;
        // Column 3
        m[3 * 4 + 2] = (near * far) / (near - far);
        return m;
    }

    /**
     * View matrix for a camera at {@code (eyeX, eyeY, eyeZ)} looking at the
     * origin with up=+Y. Maps the world so the camera sits at the origin
     * looking down -Z (Metal's convention). Column-major.
     *
     * <pre>
     * V = [ 1  0  0  -eyeX ]
     *     [ 0  1  0  -eyeY ]
     *     [ 0  0  1  -eyeZ ]
     *     [ 0  0  0   1    ]
     * </pre>
     */
    private static float[] view(float eyeX, float eyeY, float eyeZ) {
        float[] m = new float[16];
        m[0 * 4 + 0] = 1f;
        m[1 * 4 + 1] = 1f;
        m[2 * 4 + 2] = 1f;
        m[3 * 4 + 3] = 1f;
        m[0 * 4 + 3] = -eyeX;
        m[1 * 4 + 3] = -eyeY;
        m[2 * 4 + 3] = -eyeZ;
        return m;
    }

    /**
     * Rotation matrix around the +Y axis by {@code theta} radians.
     * Column-major.
     *
     * <pre>
     * R = [ cos θ   0   sin θ   0 ]
     *     [ 0       1   0       0 ]
     *     [ -sin θ  0   cos θ   0 ]
     *     [ 0       0   0       1 ]
     * </pre>
     */
    private static float[] rotationY(float theta) {
        float c = (float) Math.cos(theta);
        float s = (float) Math.sin(theta);
        float[] m = new float[16];
        m[0 * 4 + 0] = c;
        m[2 * 4 + 0] = -s;
        m[1 * 4 + 1] = 1f;
        m[0 * 4 + 2] = s;
        m[2 * 4 + 2] = c;
        m[3 * 4 + 3] = 1f;
        return m;
    }

    /**
     * Column-major 4×4 matrix multiply: {@code out = a × b}. {@code out} must
     * not alias either input. The standard layout is:
     *
     * <pre>
     * (out)[col][row] = sum over k of (a)[k][row] × (b)[col][k]
     * (out)[col*4 + row] = sum (a)[k*4 + row] * (b)[col*4 + k]
     * </pre>
     */
    private static void matMul4(float[] a, float[] b, float[] out) {
        for (int col = 0; col < 4; col++) {
            for (int row = 0; row < 4; row++) {
                float sum = 0f;
                for (int k = 0; k < 4; k++) {
                    sum += a[k * 4 + row] * b[col * 4 + k];
                }
                out[col * 4 + row] = sum;
            }
        }
    }

    /**
     * Runs the smoke test when invoked with
     * {@code java dev.thermite.sdl.SdlGpuSmokeTest}. Exits 0 on success,
     * 1 on failure with the message on stderr.
     */
    public static void main(String[] args) {
        try {
            smokeTest();
            System.exit(0);
        } catch (Throwable t) {
            System.err.println("[Smoke] FAILED: " + t.getMessage());
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }
}
