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

                // Vertex shader with no inputs — draws a single full-screen triangle
                // based on vertex_id alone. Bypasses vertex buffer, index buffer, MVP,
                // depth, culling — everything except pipeline + viewport + fragment.
                String vertexMSL =
                        "struct VOut { float4 pos [[position]]; };\n"
                      + "vertex VOut vsMain(uint vid [[vertex_id]]) {\n"
                      + "  VOut out;\n"
                      + "  float2 p;\n"
                      + "  if (vid == 0) p = float2(-1.0, -1.0);\n"
                      + "  else if (vid == 1) p = float2( 3.0, -1.0);\n"
                      + "  else                  p = float2(-1.0,  3.0);\n"
                      + "  out.pos = float4(p, 0.0, 1.0);\n"
                      + "  return out;\n"
                      + "}\n";
                String fragmentMSL =
                        "fragment float4 fsMain() {\n"
                      + "  return metal::float4(1.0, 0.0, 0.0, 1.0);\n"
                      + "}\n";

                try (SdlGpuShader vertexShader = device.createShader(
                        SDL_GPU_SHADERFORMAT_MSL, SDL_GPU_SHADERSTAGE_VERTEX,
                        vertexMSL, "vsMain");
                     SdlGpuShader fragmentShader = device.createShader(
                        SDL_GPU_SHADERFORMAT_MSL, SDL_GPU_SHADERSTAGE_FRAGMENT,
                        fragmentMSL, "fsMain", /* numSamplers= */ 0);
                     SdlGpuGraphicsPipeline pipeline = device.createGraphicsPipeline(
                        SDL_GPU_PRIMITIVETYPE_TRIANGLELIST,
                        SDL_GPU_TEXTUREFORMAT_B8G8R8A8_UNORM,
                        device.preferredDepthStencilFormat(),
                        SdlGpuGraphicsPipeline.VertexInputDescription.empty(),
                        vertexShader, fragmentShader);
                     SdlGpuTexture depth = device.createTexture2DDepth(800, 600)) {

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
                                            SdlGpuRenderPass.ColorTargetInfo.forClear(
                                                    tex.texture(), 0.2f, 0.4f, 0.6f, 1.0f),
                                    },
                                    SdlGpuRenderPass.DepthStencilTargetInfo.forClearDepth(
                                            depth.handle(), 1.0f));
                            try {
                                pass.bindGraphicsPipeline(pipeline.handle());
                                pass.setViewport(0f, 0f,
                                        (float) tex.width(), (float) tex.height(),
                                        0f, 1f);
                                pass.drawPrimitives(3, 1, 0, 0);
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
