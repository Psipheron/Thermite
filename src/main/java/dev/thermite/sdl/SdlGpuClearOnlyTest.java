package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static dev.thermite.sdl.SdlGlfw.*;
import static dev.thermite.sdl.SdlNative.*;

/**
 * Minimal diagnostic: just clear the swapchain to a bright color each
 * frame. NO pipeline, NO draw. If this fails to show the clear color
 * (window stays default), then the bug is in beginRenderPass /
 * submit / swapchain presentation, NOT in the draw path.
 */
public final class SdlGpuClearOnlyTest {

    private SdlGpuClearOnlyTest() {}

    public static void smokeTest() throws Throwable {
        if (!(boolean) GLFW_Init.invokeExact()) {
            throw new IllegalStateException("glfwInit failed");
        }
        try {
            GLFW_WindowHint.invokeExact(GLFW_CLIENT_API, GLFW_NO_API);
            runGlfwWindowPhase(800, 600, "Thermite v9 ClearOnly");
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

                System.out.println("[ClearOnly] SDL window claimed, running clear-only loop");

                for (int frame = 0; frame < 600; frame++) {
                    GLFW_PollEvents.invokeExact();
                    if ((boolean) GLFW_WindowShouldClose.invokeExact(glfwWindow)) {
                        break;
                    }
                    SdlGpuCommandBuffer cmdbuf = device.acquireCommandBuffer();
                    SdlGpuCommandBuffer.SwapchainTexture tex;
                    try {
                        tex = cmdbuf.waitAndAcquireSwapchainTexture(window);
                        // Cycle through RGB colors so we can tell frames are
                        // actually being presented. If we see a still color
                        // it's a stale frame; if we see flickering colors
                        // the swapchain is presenting live.
                        float r = (frame % 3 == 0) ? 1.0f : 0.0f;
                        float g = (frame % 3 == 1) ? 1.0f : 0.0f;
                        float b = (frame % 3 == 2) ? 1.0f : 0.0f;
                        SdlGpuRenderPass pass = cmdbuf.beginRenderPass(
                                new SdlGpuRenderPass.ColorTargetInfo[]{
                                        SdlGpuRenderPass.ColorTargetInfo.forClear(
                                                tex.texture(), r, g, b, 1.0f),
                                });
                        try {
                            pass.end();
                        } catch (Throwable t) {
                            try { pass.end(); } catch (Throwable ignored) {}
                            throw t;
                        }
                    } finally {
                        cmdbuf.submit();
                    }
                    if (frame % 60 == 0) {
                        System.out.println("[ClearOnly] frame " + frame + "/600");
                    }
                }
                System.out.println("[ClearOnly] rendered 600 frames");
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
            System.err.println("[ClearOnly] FAILED: " + t.getMessage());
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }
}
