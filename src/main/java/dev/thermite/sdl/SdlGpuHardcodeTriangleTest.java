package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Minimal diagnostic: vertex shader draws a single triangle using only
 * [[vertex_id]] — no vertex buffer binding, no index buffer. Fragment
 * shader outputs red. If this is invisible, the bug is in the pipeline
 * state or swapchain presentation, NOT in vertex input parsing, MVP
 * math, depth test, or culling.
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

                // (v9 step-6 fix attempt) Query the swapchain's actual format
                // and use it for the pipeline's color target. Hard-coding
                // B8G8R8A8_UNORM when the swapchain is actually
                // B8G8R8A8_UNORM_SRGB (or vice versa) would cause Metal
                // to silently fail to bind the pipeline to the texture.
                int swapFormat = (int) SDL_GetGPUSwapchainTextureFormat.invokeExact(
                        device.handle(), window.handle());
                System.out.println("[HardcodeTriangle] swapchain format=" + swapFormat
                        + " (B8G8R8A8_UNORM=" + SDL_GPU_TEXTUREFORMAT_B8G8R8A8_UNORM
                        + ", B8G8R8A8_UNORM_SRGB=" + SDL_GPU_TEXTUREFORMAT_B8G8R8A8_UNORM_SRGB + ")");

                // Vertex shader with no inputs — draws a single full-screen triangle
                // based on vertex_id alone. Bypasses vertex buffer, index buffer, MVP,
                // depth, culling — everything except pipeline + viewport + fragment.
                String vertexMSL =
                        "struct VOut { float4 pos [[position]];\n"
                      + "              float point_size [[point_size]]; };\n"
                      + "vertex VOut vsMain(uint vid [[vertex_id]]) {\n"
                      + "  VOut out;\n"
                      + "  out.pos = float4(0.0, 0.0, 0.0, 1.0);  // dead-center NDC\n"
                      + "  out.point_size = 100.0;                 // big enough to see\n"
                      + "  return out;\n"
                      + "}\n";
                String fragmentMSL =
                        "struct VOut { float4 pos [[position]]; };\n"
                      + "fragment float4 fsMain(VOut in [[stage_in]]) {\n"
                      + "  // (v9 step-6) Bright magenta — distinct from the\n"
                      + "  // sky-blue clear (which is R=0.2 G=0.4 B=0.6) AND\n"
                      + "  // from any plausible color_write_mask=0 result\n"
                      + "  // (which would be black/transparent). If we see\n"
                      + "  // magenta, the fragment is reaching the framebuffer.\n"
                      + "  return metal::float4(1.0, 0.0, 1.0, 1.0);\n"
                      + "}\n";

                try (SdlGpuShader vertexShader = device.createShader(
                        SDL_GPU_SHADERFORMAT_MSL, SDL_GPU_SHADERSTAGE_VERTEX,
                        vertexMSL, "vsMain");
                     SdlGpuShader fragmentShader = device.createShader(
                        SDL_GPU_SHADERFORMAT_MSL, SDL_GPU_SHADERSTAGE_FRAGMENT,
                        fragmentMSL, "fsMain", /* numSamplers= */ 0);
                     SdlGpuGraphicsPipeline pipeline = device.createGraphicsPipeline(
                        SDL_GPU_PRIMITIVETYPE_POINTLIST,    // (v9 step-6 debug) POINTS instead of triangles
                        swapFormat,    // (v9 step-6 fix) use actual swapchain format
                        device.preferredDepthStencilFormat(),  // (v9 step-6) re-enabled depth
                        SdlGpuGraphicsPipeline.VertexInputDescription.empty(),
                        vertexShader, fragmentShader);
                     SdlGpuTexture depth = device.createTexture2DDepth(800, 600)) {

                    // Vertex shader updated to draw a single point in the center.
                    // If this point shows up, the draw path works and the
                    // triangle issue is geometry-related. If still nothing,
                    // the draw path is broken entirely.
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
                            // (v9 step-6) Re-enabled depth-stencil target.
                            // Clear to BRIGHT RED to verify framebuffer writes
                            // reach the window at all. If we see red, the
                            // swapchain presentation works and the bug is in
                            // the draw call path. If we still see blue, the
                            // swapchain never actually presents what we
                            // render to it.
                            SdlGpuRenderPass pass = cmdbuf.beginRenderPass(
                                    new SdlGpuRenderPass.ColorTargetInfo[]{
                                            SdlGpuRenderPass.ColorTargetInfo.forClear(
                                                    tex.texture(), 1.0f, 0.0f, 0.0f, 1.0f),
                                    },
                                    SdlGpuRenderPass.DepthStencilTargetInfo.forClearDepth(
                                            depth.handle(), 1.0f));
                            try {
                                pass.bindGraphicsPipeline(pipeline.handle());
                                pass.setViewport(0f, 0f,
                                        (float) tex.width(), (float) tex.height(),
                                        0f, 1f);
                                pass.drawPrimitives(1, 1, 0, 0);    // 1 point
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
