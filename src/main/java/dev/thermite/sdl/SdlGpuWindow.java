package dev.thermite.sdl;

import java.lang.foreign.MemorySegment;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Java wrapper around an SDL3 {@code SDL_Window*} bound to an {@link SdlGpuDevice}.
 *
 * <p>Construction is private — instances are produced by
 * {@link SdlGpuDevice#claimWindow(MemorySegment)}, which sets the
 * {@code SDL_PROP_WINDOW_CREATE_COCOA_WINDOW_POINTER} property so SDL3's
 * cocoa backend adopts the caller's {@code NSWindow*} (typically from
 * GLFW's {@code glfwGetCocoaWindow}) and sets
 * {@code SDL_WINDOW_EXTERNAL}. That second flag is the critical
 * detail for {@link #close()}: SDL3 will <b>not</b> release the
 * underlying NSWindow when {@code SDL_DestroyWindow} is called, so we are
 * free to destroy the SDL_Window without double-freeing the GLFW window.
 *
 * <p>{@link #close()} destroys the SDL3 window handle and is idempotent.
 * The window owns no other SDL3 resources.
 *
 * <p>Threading: must be created and destroyed on the thread that owns the
 * NSApp (the macOS main thread, which is the JVM main thread under
 * {@code -XstartOnFirstThread}). Swapchain queries via
 * {@link SdlGpuCommandBuffer#acquireSwapchainTexture(SdlGpuWindow)} must
 * also run on that thread per SDL3's docs.
 */
public final class SdlGpuWindow implements AutoCloseable {

    private final SdlGpuDevice device;
    private final MemorySegment handle;
    private boolean closed;

    SdlGpuWindow(SdlGpuDevice device, MemorySegment handle) {
        this.device = device;
        this.handle = handle;
    }

    /**
     * The {@link SdlGpuDevice} this window is claimed against. Swapchain
     * operations and present scheduling route through the device.
     */
    public SdlGpuDevice device() {
        return device;
    }

    /**
     * The raw {@code SDL_Window*} handle. Treat as opaque; do not free
     * directly — use {@link #close()}.
     */
    public MemorySegment handle() {
        return handle;
    }

    /**
     * Destroys the SDL3 window handle. Does <b>not</b> release the
     * underlying NSWindow — SDL3 sets {@code SDL_WINDOW_EXTERNAL} when we
     * adopted the caller's NSWindow via the Cocoa window-pointer property,
     * so {@code SDL_DestroyWindow} knows to skip the NSWindow release.
     *
     * <p>Idempotent. After close, the handle remains accessible but must
     * not be passed back into SDL3.
     */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            SDL_DestroyWindow.invokeExact(handle);
        } catch (Throwable t) {
            System.err.println("[SdlGpuWindow] SDL_DestroyWindow threw: " + t);
        }
    }
}
