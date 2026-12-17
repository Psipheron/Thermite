package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static dev.thermite.sdl.SdlGlfw.*;
import static dev.thermite.sdl.SdlNative.*;

/**
 * End-to-end smoke test for the SDL_GPU swapchain path on macOS via JDK 25 FFM.
 *
 * <p>Renders a rotating, texture-mapped unit cube on a sky-blue background for
 * 600 frames. The point of the test is to exercise the whole stack — window
 * adoption, device creation, buffer/texture upload, pipeline state, depth
 * testing, back-face culling, per-frame uniform pushes, and swapchain present
 * — against a result that is obvious to a human: either a checkered cube
 * spins on screen, or it doesn't.
 *
 * <p>Structure:
 *
 * <ul>
 *   <li>{@link #smokeTest()} — window creation and GLFW/SDL3 lifecycle.</li>
 *   <li>{@link #renderScene} — scene resources (mesh, texture, sampler,
 *       pipeline, shaders) plus the render loop.</li>
 *   <li>{@link CubeScene} — the cube's geometry and shader source. Pure data;
 *       no SDL types.</li>
 * </ul>
 *
 * <p>The rendering primitives themselves live in their own types:
 * {@link SdlGpuMatrix} for math, {@link SdlGpuUpload} for staging,
 * {@link SdlGpuMesh} for geometry, and {@link SdlGpuSwapchain} for the frame
 * lifecycle.
 *
 * <p>Run with {@code -XstartOnFirstThread} so the JVM main thread becomes the
 * macOS main thread — required by SDL3's Cocoa init. The Gradle
 * {@code runSmokeTest} task already passes that flag.
 */
public final class SdlGpuSmokeTest {

    /** Frames to render. 600 at 60 Hz ≈ 10 s, one full cube rotation. */
    private static final int MAX_FRAMES = 600;

    /** Sky-blue clear colour, chosen so the white/red checkerboard contrasts. */
    private static final float CLEAR_R = 0.4f;
    private static final float CLEAR_G = 0.6f;
    private static final float CLEAR_B = 0.9f;
    private static final float CLEAR_A = 1.0f;

    private SdlGpuSmokeTest() {}

    public static void smokeTest() throws Throwable {
        // GLFW first: it owns NSApp. macOS Cocoa glue requires the main
        // thread, which -XstartOnFirstThread provides.
        if (!(boolean) GLFW_Init.invokeExact()) {
            throw new IllegalStateException("glfwInit failed");
        }
        try {
            // GLFW_NO_API keeps GLFW from installing an NSOpenGLContext on the
            // view's layer, which would block SDL_ClaimWindowForGPUDevice from
            // swapping in a CAMetalLayer.
            GLFW_WindowHint.invokeExact(GLFW_CLIENT_API, GLFW_NO_API);
            runWithWindow(800, 600, "Thermite v9 Smoke");
        } finally {
            GLFW_Terminate.invokeExact();
        }
    }

    private static void runWithWindow(int width, int height, String title) throws Throwable {
        MemorySegment glfwWindow;
        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment titleStr = tmp.allocateFrom(title);
            glfwWindow = (MemorySegment) GLFW_CreateWindow.invokeExact(
                    width, height, titleStr, MemorySegment.NULL, MemorySegment.NULL);
        }
        if (glfwWindow.equals(MemorySegment.NULL)) {
            throw new IllegalStateException("glfwCreateWindow returned NULL");
        }
        System.out.println("[Smoke] GLFW window created at 0x"
                + Long.toHexString(glfwWindow.address()));

        try {
            // Pull the NSWindow* out of the GLFW window so SDL3 can adopt it.
            MemorySegment nswindow = (MemorySegment) GLFW_GetCocoaWindow.invokeExact(glfwWindow);
            if (nswindow.equals(MemorySegment.NULL)) {
                throw new IllegalStateException("glfwGetCocoaWindow returned NULL");
            }
            System.out.println("[Smoke] NSWindow* = 0x"
                    + Long.toHexString(nswindow.address()));

            if (!(boolean) SDL_Init.invokeExact(SDL_INIT_VIDEO)) {
                throw SdlNative.fail("SDL_Init",
                        "VIDEO=0x" + Integer.toHexString(SDL_INIT_VIDEO));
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

                renderScene(device, window, glfwWindow);
            } finally {
                SDL_Quit.invokeExact();
            }
        } finally {
            GLFW_DestroyWindow.invokeExact(glfwWindow);
        }
    }

    /**
     * Builds the scene's GPU resources and runs the render loop.
     *
     * <p>Resource lifetimes nest so that every GPU object outlives the frames
     * that reference it: shaders → pipeline → mesh/texture/sampler → swapchain
     * → loop. Closing runs in the reverse order.
     */
    private static void renderScene(SdlGpuDevice device, SdlGpuWindow window,
                                    MemorySegment glfwWindow) throws Throwable {
        // ── Shaders ───────────────────────────────────────────────────────
        // MSL requires the metal:: namespace on float4x4 / texture2d /
        // sampler, and SDL_GPU requires the fragment stage_in struct to be
        // the exact type the vertex shader returns.
        try (SdlGpuShader vertexShader = device.createShader(
                SDL_GPU_SHADERFORMAT_MSL, SDL_GPU_SHADERSTAGE_VERTEX,
                CubeScene.VERTEX_MSL, "vsMain",
                /* numSamplers= */ 0,
                /* numUniformBuffers= */ 1);   // MVP at [[buffer(0)]]
             SdlGpuShader fragmentShader = device.createShader(
                SDL_GPU_SHADERFORMAT_MSL, SDL_GPU_SHADERSTAGE_FRAGMENT,
                CubeScene.FRAGMENT_MSL, "fsMain",
                /* numSamplers= */ 1,
                /* numUniformBuffers= */ 0)) { // sampler only, no uniforms

            // ── Pipeline ──────────────────────────────────────────────────
            // CULLMODE_BACK + CCW front face: the cube's faces are all wound
            // CCW from outside, so the three faces facing the camera survive
            // and the three facing away are discarded. Depth test + write are
            // enabled because a depth target is supplied.
            try (SdlGpuGraphicsPipeline pipeline = device.createGraphicsPipeline(
                    SDL_GPU_PRIMITIVETYPE_TRIANGLELIST,
                    SDL_GPU_TEXTUREFORMAT_B8G8R8A8_UNORM,
                    device.preferredDepthStencilFormat(),
                    CubeScene.vertexInputDescription(),
                    vertexShader, fragmentShader)) {

                // ── Mesh, texture, sampler ────────────────────────────────
                try (SdlGpuMesh mesh = SdlGpuMesh.create(
                        device, CubeScene.VERTICES, CubeScene.INDICES, "v9-cube");
                     SdlGpuTexture checkerboard = createCheckerboard(device);
                     SdlGpuSampler sampler = createNearestClampSampler(device)) {

                    System.out.println("[Smoke] scene ready: " + mesh.triangleCount()
                            + " triangles, " + CubeScene.VERTICES.length / 5
                            + " vertices, pitch " + SdlGpuMesh.VERTEX_PITCH_BYTES + " bytes");

                    try (SdlGpuSwapchain swapchain = new SdlGpuSwapchain(device, window)) {
                        runRenderLoop(swapchain, glfwWindow, pipeline, mesh, checkerboard, sampler);
                    }
                }
            }
        }
    }

    /** Uploads and returns the 8×8 white/red checkerboard sampler texture. */
    private static SdlGpuTexture createCheckerboard(SdlGpuDevice device) throws Throwable {
        final int size = 8;
        byte[] pixels = checkerboardRgba(size);
        SdlGpuTexture tex = device.createTexture(
                SDL_GPU_TEXTURETYPE_2D,
                SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM,
                SDL_GPU_TEXTUREUSAGE_SAMPLER,
                size, size,
                /* layerCountOrDepth= */ 1,
                /* numLevels=          */ 1,
                SDL_GPU_SAMPLECOUNT_1);
        try {
            SdlGpuUpload.rgba8Texture(device, tex, pixels, size, size, "v9-checkerboard");
        } catch (Throwable t) {
            tex.close();
            throw t;
        }
        return tex;
    }

    /** NEAREST filtering, CLAMP_TO_EDGE addressing: crisp texels, no wrap. */
    private static SdlGpuSampler createNearestClampSampler(SdlGpuDevice device) throws Throwable {
        return device.createSampler(
                SDL_GPU_FILTER_NEAREST, SDL_GPU_FILTER_NEAREST,
                SDL_GPU_SAMPLERMIPMAPMODE_NEAREST,
                SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                /* enableAnisotropy= */ false,
                /* enableCompare=    */ false);
    }

    /**
     * Renders {@link #MAX_FRAMES} frames or until the window is closed.
     * One rotation over the full run: {@code theta = frame / MAX_FRAMES * 2π}.
     */
    private static void runRenderLoop(SdlGpuSwapchain swapchain,
                                      MemorySegment glfwWindow,
                                      SdlGpuGraphicsPipeline pipeline,
                                      SdlGpuMesh mesh,
                                      SdlGpuTexture checkerboard,
                                      SdlGpuSampler sampler) throws Throwable {
        int framesPresented = 0;

        for (int frame = 0; frame < MAX_FRAMES; frame++) {
            GLFW_PollEvents.invokeExact();
            if ((boolean) GLFW_WindowShouldClose.invokeExact(glfwWindow)) {
                System.out.println("[Smoke] window close requested at frame " + frame);
                break;
            }

            try (SdlGpuSwapchain.Frame f = swapchain.beginFrame()) {
                if (!f.presentable()) {
                    // GPU still busy or window minimised: the frame still
                    // submits (empty) on close, which returns the command
                    // buffer to the pool.
                    continue;
                }

                pushMvp(f, frame);
                drawCube(f, pipeline, mesh, checkerboard, sampler);

                if (frame == 0) {
                    logFirstFrame(f, glfwWindow);
                } else if (frame % 60 == 0) {
                    System.out.println("[Smoke] frame " + frame + "/" + MAX_FRAMES
                            + " (" + (frame * 100 / MAX_FRAMES) + "%)");
                }
                framesPresented++;
            }
        }

        if (framesPresented == 0) {
            throw new IllegalStateException(
                    "no frame was presentable in " + MAX_FRAMES + " attempts");
        }
        System.out.println("[Smoke] rendered " + framesPresented + " frames; "
                + "swapchain " + swapchain.width() + "x" + swapchain.height());
        if (swapchain.width() != 800 || swapchain.height() != 600) {
            System.out.println("[Smoke] WARNING: swapchain size differs from the "
                    + "800x600 GLFW window");
        }
    }

    /**
     * Computes this frame's MVP and pushes it to vertex-stage uniform slot 0.
     * The camera is fixed at z=4 looking at the origin; the cube spins about Y.
     */
    private static void pushMvp(SdlGpuSwapchain.Frame frame, int frameIndex) throws Throwable {
        float aspect = (float) frame.width() / (float) frame.height();
        float[] mvp = SdlGpuMatrix.multiply(
                SdlGpuMatrix.multiply(
                        SdlGpuMatrix.perspective((float) Math.toRadians(60.0), aspect, 0.1f, 100.0f),
                        SdlGpuMatrix.view(0f, 0f, 4f)),
                SdlGpuMatrix.rotationY((float) (frameIndex / (double) MAX_FRAMES * 2.0 * Math.PI)));

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment dst = arena.allocate(16L * Float.BYTES);
            MemorySegment.copy(mvp, 0, dst, ValueLayout.JAVA_FLOAT, 0, 16);
            frame.commandBuffer().pushVertexUniformData(0, dst, 16 * Float.BYTES);
        }
    }

    /** Records the cube's render pass: clear, pipeline, viewport, mesh, draw. */
    private static void drawCube(SdlGpuSwapchain.Frame frame,
                                 SdlGpuGraphicsPipeline pipeline,
                                 SdlGpuMesh mesh,
                                 SdlGpuTexture checkerboard,
                                 SdlGpuSampler sampler) throws Throwable {
        SdlGpuRenderPass pass = frame.beginRenderPass(CLEAR_R, CLEAR_G, CLEAR_B, CLEAR_A);
        try {
            pass.bindGraphicsPipeline(pipeline.handle());
            pass.setViewport(0f, 0f, (float) frame.width(), (float) frame.height(), 0f, 1f);
            pass.bindFragmentSamplers(0, checkerboard, sampler);
            mesh.bind(pass);
            mesh.draw(pass);
            pass.end();
        } catch (Throwable t) {
            try {
                pass.end();
            } catch (Throwable endErr) {
                System.err.println("[Smoke] pass.end on error path failed: " + endErr);
            }
            throw t;
        }
    }

    /**
     * Logs where the window is and what the projector produces for cube
     * corners. If nothing appears on screen these numbers are the fastest way
     * to tell an off-screen window from a broken projection.
     */
    private static void logFirstFrame(SdlGpuSwapchain.Frame frame, MemorySegment glfwWindow) {
        System.out.println("[Smoke] first presentable frame: " + frame.width() + "x"
                + frame.height() + ", depth " + frame.depthTexture().width() + "x"
                + frame.depthTexture().height());

        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment xSlot = tmp.allocate(ValueLayout.JAVA_INT);
            MemorySegment ySlot = tmp.allocate(ValueLayout.JAVA_INT);
            GLFW_GetWindowPos.invokeExact(glfwWindow, xSlot, ySlot);
            System.out.println("[Smoke] window on-screen at ("
                    + xSlot.get(ValueLayout.JAVA_INT, 0) + ", "
                    + ySlot.get(ValueLayout.JAVA_INT, 0) + ")");
        } catch (Throwable t) {
            System.err.println("[Smoke] window position logging failed: " + t);
        }

        float aspect = (float) frame.width() / (float) frame.height();
        float[] pv = SdlGpuMatrix.multiply(
                SdlGpuMatrix.perspective((float) Math.toRadians(60.0), aspect, 0.1f, 100.0f),
                SdlGpuMatrix.view(0f, 0f, 4f));
        System.out.println("[Smoke] frame-0 NDC of cube corners (expect x,y in "
                + "[-1,1], z in [0,1]):");
        for (float[] c : CubeScene.CORNERS) {
            float[] ndc = SdlGpuMatrix.transformPointToNdc(pv, c[0], c[1], c[2]);
            System.out.printf("    (%+.0f,%+.0f,%+.0f) -> (%+.3f, %+.3f, %+.3f)%n",
                    c[0], c[1], c[2], ndc[0], ndc[1], ndc[2]);
        }
    }

    // ── Scene data ─────────────────────────────────────────────────────────

    /**
     * The cube's geometry and shaders. Kept free of SDL types so the data can
     * be unit-tested or reused without a GPU.
     */
    static final class CubeScene {

        private CubeScene() {}

        /**
         * Twenty-four vertices: four per face, six faces. Each corner of a cube
         * belongs to three faces, and each face needs its own UV mapping, so
         * the corners cannot be shared. Layout per vertex is
         * {@code (x, y, z, u, v)}.
         *
         * <p>UVs are face-aligned projections of the cube's local axes:
         * <ul>
         *   <li>+Z: {@code u=(x+1)/2, v=(y+1)/2}</li>
         *   <li>-Z: {@code u=(1-x)/2, v=(y+1)/2} (x mirrored)</li>
         *   <li>+X: {@code u=(1-z)/2, v=(y+1)/2} (z mirrored)</li>
         *   <li>-X: {@code u=(z+1)/2, v=(y+1)/2}</li>
         *   <li>+Y: {@code u=(x+1)/2, v=(z+1)/2}</li>
         *   <li>-Y: {@code u=(x+1)/2, v=(1-z)/2} (z mirrored)</li>
         * </ul>
         */
        static final float[] VERTICES = {
                // +Z face (front) — BL, TL, TR, BR
                /*  0 */ -1f, -1f, +1f,  0f, 0f,
                /*  1 */ -1f, +1f, +1f,  0f, 1f,
                /*  2 */ +1f, +1f, +1f,  1f, 1f,
                /*  3 */ +1f, -1f, +1f,  1f, 0f,
                // -Z face (back) — BR, TR, TL, BL
                /*  4 */ +1f, -1f, -1f,  0f, 0f,
                /*  5 */ +1f, +1f, -1f,  0f, 1f,
                /*  6 */ -1f, +1f, -1f,  1f, 1f,
                /*  7 */ -1f, -1f, -1f,  1f, 0f,
                // +X face (right) — BL, TL, TR, BR
                /*  8 */ +1f, -1f, +1f,  0f, 0f,
                /*  9 */ +1f, +1f, +1f,  0f, 1f,
                /* 10 */ +1f, +1f, -1f,  1f, 1f,
                /* 11 */ +1f, -1f, -1f,  1f, 0f,
                // -X face (left) — BR, TR, TL, BL
                /* 12 */ -1f, -1f, -1f,  0f, 0f,
                /* 13 */ -1f, +1f, -1f,  0f, 1f,
                /* 14 */ -1f, +1f, +1f,  1f, 1f,
                /* 15 */ -1f, -1f, +1f,  1f, 0f,
                // +Y face (top) — BL, TL, TR, BR
                /* 16 */ -1f, +1f, +1f,  0f, 0f,
                /* 17 */ -1f, +1f, -1f,  0f, 1f,
                /* 18 */ +1f, +1f, -1f,  1f, 1f,
                /* 19 */ +1f, +1f, +1f,  1f, 0f,
                // -Y face (bottom) — BL, TL, TR, BR
                /* 20 */ -1f, -1f, -1f,  0f, 0f,
                /* 21 */ -1f, -1f, +1f,  0f, 1f,
                /* 22 */ +1f, -1f, +1f,  1f, 1f,
                /* 23 */ +1f, -1f, -1f,  1f, 0f,
        };

        /**
         * Twelve triangles, all wound CCW when viewed from outside the cube.
         * The CCW order on each face is BL → BR → TR → TL; winding them
         * BL → TL → TR instead (clockwise) points every normal into the cube,
         * and CULLMODE_BACK then discards every face — the cube appears
         * inside-out or vanishes entirely.
         */
        static final short[] INDICES = {
                // +Z: BL,TL,TR,BR = 0,1,2,3
                0, 3, 2,   0, 2, 1,
                // -Z: BR,TR,TL,BL = 4,5,6,7
                4, 7, 6,   4, 6, 5,
                // +X: BL,TL,TR,BR = 8,9,10,11
                8, 11, 10,   8, 10, 9,
                // -X: BR,TR,TL,BL = 12,13,14,15
                12, 15, 14,   12, 14, 13,
                // +Y: BL,TL,TR,BR = 16,17,18,19
                16, 17, 18,   16, 18, 19,
                // -Y: BL,TL,TR,BR = 20,21,22,23
                20, 23, 22,   20, 22, 21,
        };

        /** The cube's eight distinct corners, for projection sanity checks. */
        static final float[][] CORNERS = {
                {-1, -1, -1}, {-1, -1, +1}, {-1, +1, -1}, {-1, +1, +1},
                {+1, -1, -1}, {+1, -1, +1}, {+1, +1, -1}, {+1, +1, +1},
        };

        /**
         * Vertex shader: transform position by the pushed MVP, forward UV.
         *
         * <p>MSL puts {@code float4x4} in the {@code metal::} namespace, and
         * SDL_GPU feeds the source to MTLLibrary which requires the qualified
         * name. The same {@code VOut} struct must be declared identically in
         * both stages — SDL_GPU requires the fragment {@code [[stage_in]]}
         * type to match the vertex return type exactly.
         */
        static final String VERTEX_MSL =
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

        /** Fragment shader: sample the bound checkerboard at the forwarded UV. */
        static final String FRAGMENT_MSL =
                "struct VOut { float4 pos [[position]];\n"
              + "              float2 uv; };\n"
              + "fragment float4 fsMain(VOut in [[stage_in]],\n"
              + "                      metal::texture2d<float> tex [[texture(0)]],\n"
              + "                      metal::sampler s [[sampler(0)]]) {\n"
              + "  return tex.sample(s, in.uv);\n"
              + "}\n";

        static SdlGpuGraphicsPipeline.VertexInputDescription vertexInputDescription() {
            return SdlGpuMesh.vertexInputDescription();
        }
    }

    /**
     * Generates a white/red checkerboard as tightly-packed RGBA8. White cells
     * are fully opaque; red cells are a warm red so the pattern reads clearly
     * against the sky-blue clear.
     */
    private static byte[] checkerboardRgba(int size) {
        byte[] rgba = new byte[size * size * 4];
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                int i = (y * size + x) * 4;
                boolean white = ((x + y) & 1) == 0;
                rgba[i + 0] = white ? (byte) 0xFF : (byte) 0xE0; // R
                rgba[i + 1] = white ? (byte) 0xFF : (byte) 0x10; // G
                rgba[i + 2] = white ? (byte) 0xFF : (byte) 0x10; // B
                rgba[i + 3] = (byte) 0xFF;                       // A
            }
        }
        return rgba;
    }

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
