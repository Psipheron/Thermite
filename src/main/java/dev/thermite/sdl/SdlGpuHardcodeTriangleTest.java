package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import static dev.thermite.sdl.SdlGlfw.*;
import static dev.thermite.sdl.SdlNative.*;

/**
 * Minimal diagnostic: vertex shader draws a single full-screen triangle
 * using only {@code [[vertex_id]]} — no vertex buffer binding, no index
 * buffer. Fragment shader outputs bright magenta on a sky-blue clear.
 *
 * <p>If this is visible, the draw path works end-to-end and the v9 smoke
 * test's "invisible cube" is a geometry / MVP / culling bug, not a
 * pipeline-state bug. If it's still invisible, the bug is in the
 * pipeline struct layout or the swapchain presentation path itself.
 *
 * <p>This is intentionally simpler than {@link SdlGpuSmokeTest}: no
 * vertex buffer, no index buffer, no MVP, no depth test, no culling,
 * no texture binding, no uniform push. Just one draw call of three
 * vertices in a triangle list.
 */
public final class SdlGpuHardcodeTriangleTest {

    private SdlGpuHardcodeTriangleTest() {}

    public static void smokeTest() throws Throwable {
        if (!(boolean) GLFW_Init.invokeExact()) {
            throw new IllegalStateException("glfwInit failed");
        }
        try {
            GLFW_WindowHint.invokeExact(GLFW_CLIENT_API, GLFW_NO_API);
            runGlfwWindowPhase(800, 600, "Thermite v9 Hardcoded Triangle");
        } finally {
            GLFW_Terminate.invokeExact();
        }
    }

    private static void runGlfwWindowPhase(int winW, int winH, String title) throws Throwable {
        MemorySegment glfwWindow;
        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment titleStr = tmp.allocateFrom(title);
            glfwWindow = (MemorySegment) GLFW_CreateWindow.invokeExact(
                    winW, winH, titleStr, MemorySegment.NULL, MemorySegment.NULL);
        }
        if (glfwWindow.equals(MemorySegment.NULL)) {
            throw new IllegalStateException("glfwCreateWindow returned NULL");
        }
        try {
            MemorySegment nswindow = (MemorySegment) GLFW_GetCocoaWindow.invokeExact(glfwWindow);
            if (!(boolean) SDL_Init.invokeExact(SDL_INIT_VIDEO)) {
                throw SdlNative.fail("SDL_Init", "VIDEO");
            }
            try (SdlGpuDevice device = SdlGpuDevice.create();
                 SdlGpuWindow window = device.claimWindow(nswindow)) {

                System.out.println("[HardcodeTriangle] SDL window claimed, running draw loop");

                // Query the swapchain's actual format and use it for the
                // pipeline's color target. Hard-coding B8G8R8A8_UNORM when
                // the swapchain is actually B8G8R8A8_UNORM_SRGB (or vice
                // versa) would cause Metal to silently fail to bind the
                // pipeline to the texture.
                int swapFormat = (int) SDL_GetGPUSwapchainTextureFormat.invokeExact(
                        device.handle(), window.handle());
                System.out.println("[HardcodeTriangle] swapchain format=" + swapFormat
                        + " (B8G8R8A8_UNORM=" + SDL_GPU_TEXTUREFORMAT_B8G8R8A8_UNORM
                        + ", B8G8R8A8_UNORM_SRGB=" + SDL_GPU_TEXTUREFORMAT_B8G8R8A8_UNORM_SRGB + ")");

                // Vertex shader: synthesises a full-screen triangle from
                // vertex_id alone. The standard "big-triangle" trick:
                //   vid=0 → (-1,-1)
                //   vid=1 → ( 3,-1)
                //   vid=2 → (-1, 3)
                // The triangle's bounding box covers the full NDC range
                // [-1, 1] in both axes, and rasterization clips the
                // over-extended corners automatically. No vertex buffer,
                // no MVP needed.
                String vertexMSL =
                        "struct VOut { float4 pos [[position]]; };\n"
                      + "vertex VOut vsMain(uint vid [[vertex_id]]) {\n"
                      + "  VOut out;\n"
                      + "  float x = float((vid << 1) & 2) - 1.0;\n"
                      + "  float y = float(vid & 2) - 1.0;\n"
                      + "  out.pos = float4(x, y, 0.0, 1.0);\n"
                      + "  return out;\n"
                      + "}\n";
                String fragmentMSL =
                        "struct VOut { float4 pos [[position]]; };\n"
                      + "fragment float4 fsMain(VOut in [[stage_in]]) {\n"
                      + "  // (v9 step-7) Bright magenta — distinct from the\n"
                      + "  // sky-blue clear (R=0.4 G=0.6 B=0.9) AND from any\n"
                      + "  // plausible color_write_mask=0 result (which would\n"
                      + "  // show the sky-blue clear through). If the entire\n"
                      + "  // screen is magenta, the draw path works. If the\n"
                      + "  // triangle is invisible, the bug is in the\n"
                      + "  // pipeline struct layout.\n"
                      + "  return metal::float4(1.0, 0.0, 1.0, 1.0);\n"
                      + "}\n";

                try (SdlGpuShader vertexShader = device.createShader(
                        SDL_GPU_SHADERFORMAT_MSL, SDL_GPU_SHADERSTAGE_VERTEX,
                        vertexMSL, "vsMain");
                     SdlGpuShader fragmentShader = device.createShader(
                        SDL_GPU_SHADERFORMAT_MSL, SDL_GPU_SHADERSTAGE_FRAGMENT,
                        fragmentMSL, "fsMain", /* numSamplers= */ 0);
                     SdlGpuGraphicsPipeline pipeline = device.createGraphicsPipeline(
                        SDL_GPU_PRIMITIVETYPE_TRIANGLELIST,
                        swapFormat,
                        // (v9 step-7) No depth target — matches the "no
                        // depth, no culling, just pipeline + draw"
                        // minimal-diagnostic scope. depthStencilFormat=0
                        // is SDL_GPU_TEXTUREFORMAT_INVALID; together with
                        // has_depth_stencil_target=false this tells the
                        // pipeline the depth attachment is unused.
                        0,
                        SdlGpuGraphicsPipeline.VertexInputDescription.empty(),
                        vertexShader, fragmentShader)) {

                    for (int frame = 0; frame < 600; frame++) {
                        GLFW_PollEvents.invokeExact();
                        if ((boolean) GLFW_WindowShouldClose.invokeExact(glfwWindow)) {
                            System.out.println("[HardcodeTriangle] window close at frame " + frame);
                            break;
                        }
                        SdlGpuCommandBuffer cmdbuf = device.acquireCommandBuffer();
                        SdlGpuCommandBuffer.SwapchainTexture tex;
                        try {
                            tex = cmdbuf.waitAndAcquireSwapchainTexture(window);
                            SdlGpuRenderPass pass = cmdbuf.beginRenderPass(
                                    new SdlGpuRenderPass.ColorTargetInfo[]{
                                            // (v9 step-7) Sky-blue clear so the
                                            // bright-magenta fragment output is
                                            // unambiguously visible against it.
                                            SdlGpuRenderPass.ColorTargetInfo.forClear(
                                                    tex.texture(), 0.4f, 0.6f, 0.9f, 1.0f),
                                    });
                            try {
                                pass.bindGraphicsPipeline(pipeline.handle());
                                pass.setViewport(0f, 0f,
                                        (float) tex.width(), (float) tex.height(),
                                        0f, 1f);
                                pass.drawPrimitives(3, 1, 0, 0);    // 1 triangle
                                pass.end();
                            } catch (Throwable t) {
                                try { pass.end(); } catch (Throwable ignored) {}
                                throw t;
                            }
                        } finally {
                            cmdbuf.submit();
                        }
                    }
                    System.out.println("[HardcodeTriangle] rendered 600 frames");
                }
            } finally {
                SDL_Quit.invokeExact();
            }
        } finally {
            GLFW_DestroyWindow.invokeExact(glfwWindow);
        }
    }

    public static void main(String[] args) {
        try {
            smokeTest();
            System.exit(0);
        } catch (Throwable t) {
            System.err.println("[HardcodeTriangle] FAILED: " + t.getMessage());
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }
}
