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
 *       loop runs 60 frames so the cube visibly rotates 360° around Y
 *       before exit.</li>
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
        // ── Vertex data: a unit cube (8 corners × float3) ────────────────
        // Vertex indices map to (x,y,z) = (bit 0, bit 1, bit 2) sign-coded:
        //   0 = (-,-,-)   1 = (+,-,-)   2 = (+,+,-)   3 = (-,+,-)
        //   4 = (-,-,+)   5 = (+,-,+)   6 = (+,+,+)   7 = (-,+,+)
        // 12 triangles, 36 indices, CCW from outside, CULLMODE_BACK wired
        // in the pipeline so back-faces drop out.
        final float[] positions = {
                -1f, -1f, -1f,  // 0
                +1f, -1f, -1f,  // 1
                +1f, +1f, -1f,  // 2
                -1f, +1f, -1f,  // 3
                -1f, -1f, +1f,  // 4
                +1f, -1f, +1f,  // 5
                +1f, +1f, +1f,  // 6
                -1f, +1f, +1f,  // 7
        };
        final short[] indices = {
                // +Z face (front)
                4, 5, 6,   4, 6, 7,
                // -Z face (back)
                0, 3, 2,   0, 2, 1,
                // +X face (right)
                1, 2, 6,   1, 6, 5,
                // -X face (left)
                4, 7, 3,   4, 3, 0,
                // +Y face (top)
                7, 6, 2,   7, 2, 3,
                // -Y face (bottom)
                4, 0, 1,   4, 1, 5,
        };
        final int vertexBytes = positions.length * Float.BYTES; // 96
        final int indexBytes = indices.length * Short.BYTES;    // 72

        // Create the GPU-side vertex + index buffers. Staging transfer
        // buffers are per-upload (allocated inside the upload helpers)
        // because their sizes differ.
        try (SdlGpuBuffer vertexBuffer = device.createBuffer(
                SDL_GPU_BUFFERUSAGE_VERTEX, vertexBytes);
             SdlGpuBuffer indexBuffer = device.createBuffer(
                SDL_GPU_BUFFERUSAGE_INDEX, indexBytes)) {

            // ── Inline MSL shaders ────────────────────────────────────────
            // Vertex shader reads from [[buffer(0)]] (bound at slot 0 via
            // vertex_input_state) using [[vertex_id]] to index the float3
            // array. v9 step-4 takes a 4×4 MVP via pushVertexUniformData
            // on slot 0 (perspective × view × rotation, computed per frame
            // in Java), so the cube actually spins instead of staying at
            // its identity-MVP pose.
            //
            // Note: MSL puts float4x4 / float4 in the `metal::` namespace.
            // The bare identifier works in shader source files compiled by
            // xcrun metal, but SDL3 feeds the source to MTLLibrary which
            // expects the qualified name — `unknown type name 'float4x4'`
            // is the symptom if you forget.
            String vertexMSL =
                    "struct VIn { float3 pos [[attribute(0)]]; };\n"
                  + "vertex float4 vsMain(VIn in [[stage_in]],\n"
                  + "                   constant metal::float4x4& mvp [[buffer(0)]]) {\n"
                  + "  return mvp * float4(in.pos, 1);\n"
                  + "}\n";
            String fragmentMSL = "fragment float4 fsMain() {\n"
                    + "  return float4(1.0, 0.4, 0.7, 1.0);\n"
                    + "}\n";

            try (SdlGpuShader vertexShader = device.createShader(
                    SDL_GPU_SHADERFORMAT_MSL, SDL_GPU_SHADERSTAGE_VERTEX,
                    vertexMSL, "vsMain");
                 SdlGpuShader fragmentShader = device.createShader(
                    SDL_GPU_SHADERFORMAT_MSL, SDL_GPU_SHADERSTAGE_FRAGMENT,
                    fragmentMSL, "fsMain")) {

                // Vertex input state: one buffer slot at slot 0, pitch 12
                // bytes (one float3 = 12 bytes), per-vertex; one FLOAT3
                // attribute at location 0 reading from slot 0 at offset 0.
                SdlGpuGraphicsPipeline.VertexInputDescription viDesc =
                        new SdlGpuGraphicsPipeline.VertexInputDescription(
                                new SdlGpuGraphicsPipeline.VertexBufferDescription[] {
                                        new SdlGpuGraphicsPipeline.VertexBufferDescription(
                                                0, 12, SDL_GPU_VERTEXINPUTRATE_VERTEX, 0),
                                },
                                new SdlGpuGraphicsPipeline.VertexAttribute[] {
                                        new SdlGpuGraphicsPipeline.VertexAttribute(
                                                0, 0, SDL_GPU_VERTEXELEMENTFORMAT_FLOAT3, 0),
                                });

                try (SdlGpuGraphicsPipeline pipeline = device.createGraphicsPipeline(
                        SDL_GPU_PRIMITIVETYPE_TRIANGLELIST,
                        SDL_GPU_TEXTUREFORMAT_B8G8R8A8_UNORM,
                        device.preferredDepthStencilFormat(),
                        viDesc,
                        vertexShader, fragmentShader)) {
                    System.out.println("[Smoke] cube shaders + pipeline + buffers created ("
                            + positions.length / 3 + " vertices, "
                            + indices.length / 3 + " triangles)");

                    // Upload vertex + index arrays via copy passes.
                    uploadFloats(device, vertexBuffer, positions, vertexBytes, "v9-step4-upload-vertices");
                    uploadShorts(device, indexBuffer, indices, indexBytes, "v9-step4-upload-indices");

                    runSwapchainAcquirePhase(device, window, glfwWindow,
                            pipeline, vertexBuffer, indexBuffer);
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
                                                 SdlGpuBuffer indexBuffer) throws Throwable {
        int swapW = 0, swapH = 0;
        boolean acquired = false;
        // Depth texture holder. Slot 0 holds the current depth texture;
        // we replace it (closing the old one) whenever the swapchain
        // dimensions change. Created lazily on first acquire. Lives for
        // the duration of this phase; closed in the finally block below.
        SdlGpuTexture[] depthHolder = new SdlGpuTexture[1];
        // v9 step-4: how many frames to render. 60 frames is roughly 1
        // second of real time on a 60Hz display, which is enough to
        // visibly see the cube spin before the smoke test exits.
        final int maxFrames = 60;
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
                                        SdlGpuRenderPass.ColorTargetInfo.forClear(
                                                tex.texture(), 0.1f, 0.1f, 0.1f, 1.0f),
                                },
                                SdlGpuRenderPass.DepthStencilTargetInfo.forClearDepth(
                                        depth.handle(), 1.0f));
                        try {
                            pass.bindVertexBuffers(0, vertexBuffer);
                            pass.bindIndexBuffer(indexBuffer, 0, SDL_GPU_INDEXELEMENTSIZE_16BIT);
                            pass.bindGraphicsPipeline(pipeline.handle());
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
        float[] v = view(0f, 0f, 3f);
        float theta = (frameIndex / 60f) * 2f * (float) Math.PI;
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
