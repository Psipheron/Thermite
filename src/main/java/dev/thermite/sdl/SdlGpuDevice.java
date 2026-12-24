package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Java wrapper around an SDL3 {@code SDL_GPUDevice*}.
 *
 * <p>Construction goes through {@link #create()} which calls
 * {@code SDL_CreateGPUDeviceWithProperties} with the renderer-preferred
 * shader formats (MSL on macOS, SPIR-V + metallib also enabled for the
 * prewarm cache's cross-platform shader-pack work). The driver name is
 * read once via {@code SDL_GetGPUDeviceDriver} and cached — the underlying
 * {@code const char*} is owned by SDL3 and would otherwise need re-reading
 * per call.
 *
 * <p>Lifecycle: {@link #close()} destroys the SDL3 device and frees the
 * properties ID, in that order. Close is idempotent — second and later
 * calls are no-ops. {@code close()} does <b>not</b> destroy any
 * {@link SdlGpuWindow} claimed against this device; the caller is expected
 * to close those first. The device owns no other resources.
 *
 * <p>Factory methods:
 *
 * <ul>
 *   <li>{@link #create()} — new device with renderer-preferred settings.</li>
 *   <li>{@link #createForDriver(String)} — new device pinning a specific
 *       driver name (e.g. {@code "metal"}, {@code "vulkan"}). Used for
 *       diagnostics and forced-driver tests.</li>
 *   <li>{@link #claimWindow(MemorySegment)} — create an
 *       {@link SdlGpuWindow} that wraps a caller-supplied Cocoa
 *       {@code NSWindow*}. Calls {@code SDL_ClaimWindowForGPUDevice} on the
 *       SDL3 side, which sets up CAMetalLayer on the content view.</li>
 *   <li>{@link #acquireCommandBuffer()} — get a fresh
 *       {@link SdlGpuCommandBuffer}. The command buffer is required to be
 *       submitted exactly once before this device's next acquire.</li>
 *   <li>{@link #createSampler(int, int, int, int, int, int, boolean, boolean)}
 *       — new {@link SdlGpuSampler} for binding textures to a render
 *       pass; used by the v9 textured-cube smoke test to sample its
 *       checkerboard pattern.</li>
 * </ul>
 *
 * <p>Threading: SDL3's GPU device is documented as thread-safe for all
 * operations, but {@link #claimWindow(MemorySegment)} and
 * {@link SdlGpuCommandBuffer#acquireSwapchainTexture(SdlGpuWindow)} must
 * run on the thread that created the window (the macOS main thread, which
 * is the JVM main thread under {@code -XstartOnFirstThread}).
 */
public final class SdlGpuDevice implements AutoCloseable {

    private final MemorySegment handle;
    private final int properties;
    private final String driver;
    private final int preferredDepthStencilFormat;
    private boolean closed;

    private SdlGpuDevice(MemorySegment handle, int properties, String driver,
                         int preferredDepthStencilFormat) {
        this.handle = handle;
        this.properties = properties;
        this.driver = driver;
        this.preferredDepthStencilFormat = preferredDepthStencilFormat;
    }

    /**
     * Creates a new device with renderer-preferred settings: Metal target on
     * macOS (debug-mode enabled), MSL/SPIR-V/metallib shader formats all
     * accepted so the prewarm cache can ship cross-platform shader packs.
     *
     * @throws IllegalStateException if SDL3 fails to create the device. The
     *         exception message includes the SDL3 last-error string.
     */
    public static SdlGpuDevice create() throws Throwable {
        return createForDriver("metal");
    }

    /**
     * Creates a new device pinning a specific SDL3 driver by name (e.g.
     * {@code "metal"}, {@code "vulkan"}, {@code "direct3d12"}). Other
     * shader formats are still enabled for cross-platform shader-pack work.
     *
     * @param driverName SDL3 driver name; passed verbatim as the
     *                   {@code SDL.gpu.device.create.name} property.
     * @throws IllegalStateException if SDL3 fails to create the device.
     */
    public static SdlGpuDevice createForDriver(String driverName) throws Throwable {
        int props = (int) SDL_CreateProperties.invokeExact();
        if (props == 0) {
            throw SdlNative.fail("SDL_CreateProperties", "device");
        }
        setStringProp(props, SDL_PROP_GPU_DEVICE_CREATE_NAME, driverName);
        // Validation off unless asked for. SDL_GPU's debug mode turns on the backend's
        // validation layer, and a frame here records 600-800 draws: paying a validation check
        // per bind and per draw is exactly the single-core cost this renderer is trying to get
        // rid of. `-Dthermite.gpuDebug=true` puts it back for the runs that are chasing a bug
        // rather than a frame rate.
        setBoolProp(props, SDL_PROP_GPU_DEVICE_CREATE_DEBUGMODE,
                Boolean.getBoolean("thermite.gpuDebug"));
        setBoolProp(props, SDL_PROP_GPU_DEVICE_CREATE_SHADERS_SPIRV, true);
        setBoolProp(props, SDL_PROP_GPU_DEVICE_CREATE_SHADERS_MSL, true);
        setBoolProp(props, SDL_PROP_GPU_DEVICE_CREATE_SHADERS_METALLIB, true);

        MemorySegment dev = (MemorySegment) SDL_CreateGPUDeviceWithProperties.invokeExact(props);
        if (dev.equals(MemorySegment.NULL)) {
            // Properties ID is leaked here; SDL_DestroyProperties would
            // normally clean it up, but we've already lost the SDL3 error
            // context. The properties ID is small and the JVM will exit
            // shortly anyway (the smoke test exits 1 here). Acceptable.
            throw SdlNative.fail("SDL_CreateGPUDeviceWithProperties",
                    "driver=" + driverName);
        }
        MemorySegment driverPtr = (MemorySegment) SDL_GetGPUDeviceDriver.invokeExact(dev);
        String driver = readCString(driverPtr, 32);

        // Probe the device for which depth format is actually supported.
        // SDL3 docs note that for DEPTH_STENCIL_TARGET usage either
        // D24_UNORM or D32_FLOAT is supported, but not both on every
        // backend — Apple Silicon Metal prefers D32_FLOAT, Intel macOS
        // Metal prefers D24_UNORM. The Apple Silicon box this smoke test
        // runs on returned "format unsupported for the given usage" for
        // D32_FLOAT (verified in v9 step-3 first-run), so we query first.
        //
        // Note: at least one macOS Metal backend (verified on Apple
        // Silicon under SDL3 3.x at the time of writing) supports none of
        // D32/D24/D16 with DEPTH_STENCIL_TARGET usage — in that case the
        // probe returns false for all three, the constructor leaves
        // preferredDepthStencilFormat at 0, and the depth texture
        // creation will surface the same "unsupported for the given
        // usage" assertion. The smoke test's SDL3 build on this hardware
        // is in that state; the long-term fix is to fall back to a
        // TEXTUREUSAGE_SAMPLER-only path or to use a render target with
        // a hard-coded alternative.
        int preferredDepthStencilFormat = 0; // 0 = INVALID = no depth format supported
        if ((boolean) SDL_GPUTextureSupportsFormat.invokeExact(
                dev, SDL_GPU_TEXTUREFORMAT_D32_FLOAT,
                SDL_GPU_TEXTURETYPE_2D, SDL_GPU_TEXTUREUSAGE_DEPTH_STENCIL_TARGET)) {
            preferredDepthStencilFormat = SDL_GPU_TEXTUREFORMAT_D32_FLOAT;
        } else if ((boolean) SDL_GPUTextureSupportsFormat.invokeExact(
                dev, SDL_GPU_TEXTUREFORMAT_D24_UNORM,
                SDL_GPU_TEXTURETYPE_2D, SDL_GPU_TEXTUREUSAGE_DEPTH_STENCIL_TARGET)) {
            preferredDepthStencilFormat = SDL_GPU_TEXTUREFORMAT_D24_UNORM;
        } else if ((boolean) SDL_GPUTextureSupportsFormat.invokeExact(
                dev, SDL_GPU_TEXTUREFORMAT_D16_UNORM,
                SDL_GPU_TEXTURETYPE_2D, SDL_GPU_TEXTUREUSAGE_DEPTH_STENCIL_TARGET)) {
            preferredDepthStencilFormat = SDL_GPU_TEXTUREFORMAT_D16_UNORM;
        }
        if (preferredDepthStencilFormat == 0) {
            System.out.println("[SdlGpuDevice] driver=" + driver
                    + ", WARNING: no DEPTH_STENCIL_TARGET-supporting depth format"
                    + " (D32_FLOAT, D24_UNORM, D16_UNORM all rejected)"
                    + " — depth target creation will fail");
        } else {
            System.out.println("[SdlGpuDevice] driver=" + driver
                    + ", preferred depth-stencil format="
                    + depthFormatName(preferredDepthStencilFormat));
        }

        return new SdlGpuDevice(dev, props, driver, preferredDepthStencilFormat);
    }

    /**
     * The SDL3 driver name SDL3 picked for this device (e.g.
     * {@code "metal"}, {@code "vulkan"}). Read once at construction; SDL3's
     * driver table is stable for the lifetime of the device.
     */
    public String driver() {
        return driver;
    }

    /**
     * The depth/stencil texture format preferred by this device's driver
     * for {@code DEPTH_STENCIL_TARGET} usage. Probed at construction by
     * querying {@code SDL_GPUTextureSupportsFormat} — see
     * {@link #createForDriver(String)}. Typical values:
     *
     * <ul>
     *   <li>Apple Silicon Metal: {@link SdlNative#SDL_GPU_TEXTUREFORMAT_D32_FLOAT}</li>
     *   <li>Intel macOS Metal: {@link SdlNative#SDL_GPU_TEXTUREFORMAT_D24_UNORM}</li>
     *   <li>Vulkan / D3D12: one of the above</li>
     *   <li>If none of D32/D24/D16 is supported, returns
     *       {@link SdlNative#SDL_GPU_TEXTUREFORMAT_INVALID} (0). On such
     *       a device {@link #createTexture2DDepth(int, int)} will throw
     *       rather than silently creating an invalid texture.</li>
     * </ul>
     *
     * <p>Both {@link #createTexture2DDepth(int, int)} and
     * {@link #createGraphicsPipeline} (via the smoke test passing it
     * through) should use this format — passing a different one to
     * {@code SDL_CreateGPUTexture} is rejected with the "format
     * unsupported for the given usage" assertion.
     *
     * <p><b>v10+ shadow-pass note:</b> the combined depth+stencil
     * variants {@link SdlNative#SDL_GPU_TEXTUREFORMAT_D32_FLOAT_S8_UINT}
     * and {@link SdlNative#SDL_GPU_TEXTUREFORMAT_D24_UNORM_S8_UINT}
     * (added in v9 step-5) are NOT queried by the v9 probe — we don't
     * sample depth in v9, so the stencil bits would be wasted. When the
     * chunk renderer adds a shadow pass, extend the probe chain to
     * include the {@code _S8_UINT} variants in driver-preferred order.
     */
    public int preferredDepthStencilFormat() {
        return preferredDepthStencilFormat;
    }

    /**
     * Blocks until {@code fence} signals, i.e. until the GPU has finished the
     * work submitted alongside it — {@code SDL_WaitForGPUFences} with a single
     * fence.
     *
     * <p>Waiting is a device operation, not a command-buffer one, so it lives
     * here: a caller that has already submitted its command buffer (and so may
     * no longer touch it) still needs to wait, and a fence may be waited on
     * from a different thread than the one that submitted.
     *
     * <p>Blocking stalls the calling thread, which on the render thread means
     * stalling a frame. Prefer waiting for a <em>previous</em> frame's fence
     * during the current one — that is what {@link SdlGpuOffscreenTarget} is
     * built to allow.
     *
     * @param fence a fence from {@code SDL_SubmitGPUCommandBufferAndAcquireFence}
     * @throws IllegalArgumentException if {@code fence} is null
     * @throws IllegalStateException if the wait fails
     */
    public void waitForFence(MemorySegment fence) throws Throwable {
        if (fence == null || fence.equals(MemorySegment.NULL)) {
            throw new IllegalArgumentException("fence is null");
        }
        if (closed) {
            throw new IllegalStateException("device is closed");
        }
        try (Arena tmp = Arena.ofConfined()) {
            // SDL_WaitForGPUFences takes an array of fence pointers plus a
            // "wait for all" flag; we wait on exactly one.
            MemorySegment fenceArray = tmp.allocate(ValueLayout.ADDRESS);
            fenceArray.set(ValueLayout.ADDRESS, 0, fence);
            if (!(boolean) SDL_WaitForGPUFences.invokeExact(handle, true, fenceArray, 1)) {
                throw SdlNative.fail("SDL_WaitForGPUFences", "num_fences=1");
            }
        }
    }

    /**
     * Releases a fence acquired from
     * {@code SDL_SubmitGPUCommandBufferAndAcquireFence}. Fences are GPU
     * objects; leaking one leaks memory for the device's lifetime.
     *
     * @param fence the fence to release; null and NULL are ignored
     */
    public void releaseFence(MemorySegment fence) throws Throwable {
        if (fence == null || fence.equals(MemorySegment.NULL)) return;
        if (closed) return;
        SDL_ReleaseGPUFence.invokeExact(handle, fence);
    }

    /**
     * Asks the driver whether it supports a format for a texture type and
     * usage combination — {@code SDL_GPUTextureSupportsFormat}.
     *
     * <p>The answer is a property of the device, not of SDL3 in general: for
     * {@code DEPTH_STENCIL_TARGET} usage SDL3 guarantees "either, but not
     * necessarily both" of D24_UNORM and D32_FLOAT, and colour formats are
     * similarly driver-dependent. Callers that want a specific format (e.g.
     * RGBA8, so readback bytes need no swizzle) should ask first rather than
     * discover the mismatch when {@code SDL_CreateGPUTexture} fails.
     *
     * @param format one of the {@code SDL_GPU_TEXTUREFORMAT_*} constants
     * @param type   one of the {@code SDL_GPU_TEXTURETYPE_*} constants
     * @param usage  ORed combination of {@code SDL_GPU_TEXTUREUSAGE_*} flags
     * @throws IllegalStateException if the device has been closed
     */
    public boolean supportsTextureFormat(int format, int type, int usage) throws Throwable {
        if (closed) {
            throw new IllegalStateException("device is closed");
        }
        return (boolean) SDL_GPUTextureSupportsFormat.invokeExact(handle, format, type, usage);
    }

    /**
     * Returns a human-readable name for the depth-stencil format constants
     * this class probes. Used only for the constructor's diagnostic log;
     * if SDL3 adds new depth formats the lookup may return "unknown" but
     * the value is still valid for SDL3 calls.
     */
    private static String depthFormatName(int format) {
        if (format == SDL_GPU_TEXTUREFORMAT_D32_FLOAT) return "D32_FLOAT";
        if (format == SDL_GPU_TEXTUREFORMAT_D24_UNORM) return "D24_UNORM";
        if (format == SDL_GPU_TEXTUREFORMAT_D16_UNORM) return "D16_UNORM";
        return "unknown(" + format + ")";
    }

    /**
     * The raw {@code SDL_GPUDevice*} handle, for callers that need to make
     * downcalls not yet wrapped by this class. Treat as opaque; do not free.
     */
    public MemorySegment handle() {
        return handle;
    }

    /**
     * Claims a window for use with this device. The window is created from
     * the supplied Cocoa {@code NSWindow*} (typically GLFW's
     * {@code glfwGetCocoaWindow(GLFWwindow*)} result) by setting
     * {@link SdlNative#SDL_PROP_WINDOW_CREATE_COCOA_WINDOW_POINTER}.
     *
     * <p>SDL3's {@code Cocoa_CreateWindow} recognises the property and
     * skips its own NSWindow allocation, defaulting the NSView to
     * {@code [nswindow contentView]}. {@code SDL_ClaimWindowForGPUDevice}
     * then attaches CAMetalLayer to that content view's layer.
     *
     * @param nswindow the {@code NSWindow*} from GLFW (or any other source
     *                 that produces a valid Cocoa window). Borrowed; this
     *                 class does not free it.
     * @return the new {@link SdlGpuWindow} bound to this device.
     * @throws IllegalStateException if SDL3 fails to create the window or
     *         claim it for this device.
     */
    public SdlGpuWindow claimWindow(MemorySegment nswindow) throws Throwable {
        int winProps = (int) SDL_CreateProperties.invokeExact();
        if (winProps == 0) {
            throw SdlNative.fail("SDL_CreateProperties", "window");
        }
        try {
            setPointerProp(winProps, SDL_PROP_WINDOW_CREATE_COCOA_WINDOW_POINTER, nswindow);
            // An adopted window is 854x480 *points* on a retina display and 1708x960 pixels, and
            // without this SDL answers for the points: the swapchain comes out half the window's
            // real drawable, the compositor scales it, and every coordinate this renderer uses -
            // the GUI's, which are in the game's own pixels - lands at twice its size. The
            // SDL-owned path has always asked for this; the adopting path did not.
            setBoolProp(winProps, SDL_PROP_WINDOW_CREATE_HIGH_PIXEL_DENSITY_BOOLEAN, true);

            // The properties ID is freed by the finally block; the confined
            // arena holds only the property-name allocations, which are not
            // needed once SDL_CreateWindowWithProperties has returned.
            MemorySegment sdlWindow =
                    (MemorySegment) SDL_CreateWindowWithProperties.invokeExact(winProps);
            return bindAndClaim(sdlWindow, "nswindow");
        } finally {
            SDL_DestroyProperties.invokeExact(winProps);
        }
    }

    /**
     * Creates an SDL-owned window and claims it for this device.
     *
     * <p>Unlike {@link #claimWindow}, this path does not adopt anyone else's
     * {@code NSWindow*}: SDL allocates the window itself. That makes it safe to
     * run inside a host process that already draws with another API — the new
     * window is independent, and claiming attaches a {@code CAMetalLayer}
     * only to <em>its</em> content view. Used to prove the device/swapchain/
     * submit path in-process before touching anything the host owns.
     *
     * <p>Requires {@code SDL_Init(SDL_INIT_VIDEO)} to have succeeded on this
     * thread.
     *
     * @param title  window title; must be non-empty
     * @param width  client width in points
     * @param height client height in points
     * @return the new {@link SdlGpuWindow} bound to this device
     * @throws IllegalStateException if SDL3 fails to create or claim the window
     */
    public SdlGpuWindow createWindow(String title, int width, int height) throws Throwable {
        int winProps = (int) SDL_CreateProperties.invokeExact();
        if (winProps == 0) {
            throw SdlNative.fail("SDL_CreateProperties", "window");
        }
        try {
            setStringProp(winProps, SDL_PROP_WINDOW_CREATE_TITLE_STRING, title);
            setBoolProp(winProps, SDL_PROP_WINDOW_CREATE_HIGH_PIXEL_DENSITY_BOOLEAN, true);

            // Numeric properties are set through the same generic
            // SDL_SetNumberProperty the string/bool helpers wrap. SDL3 has no
            // dedicated Java-side helper here yet, so go through the raw
            // downcall with a confined arena for the property name.
            try (Arena tmp = Arena.ofConfined()) {
                MemorySegment wName = tmp.allocateFrom(SDL_PROP_WINDOW_CREATE_WIDTH_NUMBER);
                MemorySegment hName = tmp.allocateFrom(SDL_PROP_WINDOW_CREATE_HEIGHT_NUMBER);
                if (!(boolean) SDL_SetNumberProperty.invokeExact(winProps, wName, (long) width)) {
                    throw SdlNative.fail("SDL_SetNumberProperty", "width=" + width);
                }
                if (!(boolean) SDL_SetNumberProperty.invokeExact(winProps, hName, (long) height)) {
                    throw SdlNative.fail("SDL_SetNumberProperty", "height=" + height);
                }
            }

            MemorySegment sdlWindow = (MemorySegment) SDL_CreateWindowWithProperties.invokeExact(winProps);
            return bindAndClaim(sdlWindow, "title=" + title);
        } finally {
            SDL_DestroyProperties.invokeExact(winProps);
        }
    }

    /**
     * Shared tail of every window-creation path: a NULL window means SDL
     * refused the properties; otherwise claim it for this device, destroying
     * the window again if the claim fails so a failed claim leaks nothing.
     */
    private SdlGpuWindow bindAndClaim(MemorySegment sdlWindow, String describedBy) throws Throwable {
        if (sdlWindow.equals(MemorySegment.NULL)) {
            throw SdlNative.fail("SDL_CreateWindowWithProperties", describedBy);
        }
        if (!(boolean) SDL_ClaimWindowForGPUDevice.invokeExact(handle, sdlWindow)) {
            // Best-effort cleanup of the orphan window before throwing.
            SDL_DestroyWindow.invokeExact(sdlWindow);
            throw SdlNative.fail("SDL_ClaimWindowForGPUDevice", "window(" + describedBy + ")");
        }
        return new SdlGpuWindow(this, sdlWindow);
    }

    /**
     * Acquires a fresh command buffer from the device. The returned buffer
     * is required to be submitted exactly once via
     * {@link SdlGpuCommandBuffer#submit()}; after submission the buffer is
     * invalid and must not be reused. The device may block or return null
     * if a previous submission is still in flight; callers should typically
     * call {@code acquireCommandBuffer} in a render-loop frame and
     * {@link SdlGpuCommandBuffer#waitAndAcquireSwapchainTexture} when one
     * is needed (used by the v9 step-4 smoke test's 60-frame render loop).
     *
     * @return a fresh {@link SdlGpuCommandBuffer}.
     * @throws IllegalStateException if SDL3 cannot allocate a command
     *         buffer; the SDL3 error string is included.
     */
    public SdlGpuCommandBuffer acquireCommandBuffer() throws Throwable {
        if (closed) {
            throw new IllegalStateException("device is closed");
        }
        MemorySegment cmdbuf = (MemorySegment) SDL_AcquireGPUCommandBuffer.invokeExact(handle);
        if (cmdbuf.equals(MemorySegment.NULL)) {
            throw SdlNative.fail("SDL_AcquireGPUCommandBuffer", "device=" + driver);
        }
        return new SdlGpuCommandBuffer(this, cmdbuf);
    }

    /**
     * Creates an {@link SdlGpuShader} from source bytes. The source must
     * be valid for the chosen format:
     *
     * <ul>
     *   <li>{@link SdlNative#SDL_GPU_SHADERFORMAT_MSL} — raw MSL text
     *       (the entire {@code .metal} file contents as one string)</li>
     *   <li>{@link SdlNative#SDL_GPU_SHADERFORMAT_SPIRV} — SPIR-V binary
     *       words; pass as a Java string built from {@code ByteBuffer}
     *       using {@code StandardCharsets.ISO_8859_1} (one byte per char)</li>
     *   <li>{@link SdlNative#SDL_GPU_SHADERFORMAT_METALLIB} — compiled
     *       metallib binary; same ISO-8859-1 trick as SPIR-V</li>
     * </ul>
     *
     * @param format     one of the {@code SDL_GPU_SHADERFORMAT_*} constants
     * @param stage      {@link SdlNative#SDL_GPU_SHADERSTAGE_VERTEX} or
     *                   {@link SdlNative#SDL_GPU_SHADERSTAGE_FRAGMENT}
     * @param source     shader source as a Java string (UTF-8 for MSL,
     *                   ISO-8859-1 binary packing for SPIR-V/metallib)
     * @param entryPoint entry-point function name as it appears in the
     *                   source (e.g. {@code "vsMain"})
     * @return a fresh {@link SdlGpuShader}; must be released with
     *         {@link SdlGpuShader#close()} when no longer needed
     */
    public SdlGpuShader createShader(int format, int stage,
                                     String source, String entryPoint) throws Throwable {
        return createShader(format, stage, source, entryPoint, 0);
    }

    /**
     * Overload of {@link #createShader(int, int, String, String)} that
     * declares a non-zero sampler count. The shader source must contain
     * matching {@code [[texture(N)]]} / {@code [[sampler(N)]]}
     * decorations (with {@code N < numSamplers}); SDL3 debug-mode
     * validation asserts the count matches the source's actual sampler
     * bindings at pipeline-creation time.
     *
     * <p>Used by the v9 textured-cube smoke test's fragment shader,
     * which declares one texture+sampler pair bound at slot 0.
     *
     * @param format      one of the {@code SDL_GPU_SHADERFORMAT_*} constants
     * @param stage       {@link SdlNative#SDL_GPU_SHADERSTAGE_VERTEX} or
     *                    {@link SdlNative#SDL_GPU_SHADERSTAGE_FRAGMENT}
     * @param source      shader source as a Java string (UTF-8 for MSL,
     *                    ISO-8859-1 binary packing for SPIR-V/metallib)
     * @param entryPoint  entry-point function name as it appears in the
     *                    source (e.g. {@code "fsMain"})
     * @param numSamplers the number of samplers this shader declares;
     *                    pass {@code 0} if it doesn't sample textures
     * @return a fresh {@link SdlGpuShader}; must be released with
     *         {@link SdlGpuShader#close()} when no longer needed
     */
    public SdlGpuShader createShader(int format, int stage,
                                     String source, String entryPoint,
                                     int numSamplers) throws Throwable {
        return createShader(format, stage, source, entryPoint,
                numSamplers, /* numUniformBuffers= */ 1);
    }

    /**
     * Full overload: sampler count <em>and</em> uniform-buffer slot count.
     *
     * <p>{@code numUniformBuffers} is the number of {@code [[buffer(N)]]}
     * slots the shader's signature declares — i.e. the highest slot index
     * plus one. SDL3 sizes the argument buffer from this, so a shader that
     * reads {@code [[buffer(1)]]} but declares {@code 1} here gets zeros at
     * push time instead of its data. Declare {@code 0} for shaders that
     * read no uniform buffers.
     *
     * <p>The cube's vertex shader needs {@code 1} (its MVP at
     * {@code [[buffer(0)]]}); its fragment shader legitimately needs
     * {@code 0}.
     *
     * @param format            one of the {@code SDL_GPU_SHADERFORMAT_*} constants
     * @param stage             {@link SdlNative#SDL_GPU_SHADERSTAGE_VERTEX} or
     *                          {@link SdlNative#SDL_GPU_SHADERSTAGE_FRAGMENT}
     * @param source            shader source as a Java string
     * @param entryPoint        entry-point function name
     * @param numSamplers       number of {@code [[sampler(N)]]} slots;
     *                          pass {@code 0} if the shader samples nothing
     * @param numUniformBuffers number of {@code [[buffer(N)]]} slots;
     *                          pass {@code 0} if the shader reads no uniforms
     * @return a fresh {@link SdlGpuShader}; must be released with
     *         {@link SdlGpuShader#close()} when no longer needed
     */
    public SdlGpuShader createShader(int format, int stage,
                                     String source, String entryPoint,
                                     int numSamplers, int numUniformBuffers) throws Throwable {
        if (closed) {
            throw new IllegalStateException("device is closed");
        }
        return SdlGpuShader.create(this, format, stage, source, entryPoint,
                numSamplers, numUniformBuffers);
    }

    /**
     * Creates an {@link SdlGpuGraphicsPipeline} bound to a vertex +
     * fragment shader pair. Both shaders must be live for the duration of
     * the {@code SDL_CreateGPUGraphicsPipeline} call (their handles are
     * copied into SDL3's storage); they must also outlive the pipeline,
     * so wrap the shaders in a wider scope than the pipeline in
     * try-with-resources.
     *
     * <p>The pipeline declares one colour target at {@code colorFormat}
     * and one depth/stencil target at {@code depthStencilFormat}. Pass
     * {@link #preferredDepthStencilFormat()} for the depth format so it
     * matches what {@link #createTexture2DDepth(int, int)} allocates —
     * SDL3 debug validation asserts format equality at
     * {@code beginRenderPass} time.
     *
     * @param primitiveType      typically {@link SdlNative#SDL_GPU_PRIMITIVETYPE_TRIANGLELIST}
     *                           for triangle rendering
     * @param colorFormat        {@link SdlNative#SDL_GPU_TEXTUREFORMAT_B8G8R8A8_UNORM}
     *                           for swapchain rendering; other formats deferred
     * @param depthStencilFormat one of {@link SdlNative#SDL_GPU_TEXTUREFORMAT_D16_UNORM},
     *                           {@link SdlNative#SDL_GPU_TEXTUREFORMAT_D24_UNORM},
     *                           {@link SdlNative#SDL_GPU_TEXTUREFORMAT_D32_FLOAT}, or one
     *                           of the {@code _S8_UINT} variants for shadow-pass render
     *                           targets; pass {@link #preferredDepthStencilFormat()} for
     *                           the driver-preferred value
     * @param vertexShader       live {@link SdlGpuShader}
     * @param fragmentShader     live {@link SdlGpuShader}
     * @return a fresh {@link SdlGpuGraphicsPipeline}; must be released
     *         with {@link SdlGpuGraphicsPipeline#close()} when no longer
     *         needed (before the shaders)
     */
    public SdlGpuGraphicsPipeline createGraphicsPipeline(int primitiveType,
                                                         int colorFormat,
                                                         int depthStencilFormat,
                                                         SdlGpuGraphicsPipeline.VertexInputDescription vertexInput,
                                                         SdlGpuShader vertexShader,
                                                         SdlGpuShader fragmentShader) throws Throwable {
        if (closed) {
            throw new IllegalStateException("device is closed");
        }
        return SdlGpuGraphicsPipeline.create(this, primitiveType, colorFormat, depthStencilFormat,
                vertexInput, vertexShader, fragmentShader);
    }

    /**
     * Chooses how the swapchain waits for the display: {@code true} for vsync, {@code false} to
     * present immediately.
     *
     * <p>Immediate presentation is what an "unlimited frame rate" setting is asking for, and it
     * cannot be had from the game's own vsync option: that reaches GLFW's swap interval, and this
     * device presents through SDL, not GLFW. The composition is named SDR because the swapchain
     * format this device asked for is an 8-bit SDR one; naming a different composition would
     * change the format under the pipelines.
     *
     * @return whether SDL accepted the parameters
     */
    public boolean setPresentMode(SdlGpuWindow window, boolean vsync) throws Throwable {
        if (closed) {
            throw new IllegalStateException("device is closed");
        }
        if (window == null) {
            throw new NullPointerException("window");
        }
        return (boolean) SDL_SetGPUSwapchainParameters.invokeExact(handle,
                window.handle(), SDL_GPU_SWAPCHAINCOMPOSITION_SDR,
                vsync ? SDL_GPU_PRESENTMODE_VSYNC : SDL_GPU_PRESENTMODE_IMMEDIATE);
    }

    /**
     * As above, with an explicit rasteriser cull mode
     * ({@link SdlNative#SDL_GPU_CULLMODE_NONE}, {@code _FRONT} or {@code _BACK}).
     */
    public SdlGpuGraphicsPipeline createGraphicsPipeline(int primitiveType,
                                                         int colorFormat,
                                                         int depthStencilFormat,
                                                         SdlGpuGraphicsPipeline.VertexInputDescription vertexInput,
                                                         SdlGpuShader vertexShader,
                                                         SdlGpuShader fragmentShader,
                                                         int cullMode) throws Throwable {
        if (closed) {
            throw new IllegalStateException("device is closed");
        }
        return SdlGpuGraphicsPipeline.create(this, primitiveType, colorFormat, depthStencilFormat,
                vertexInput, vertexShader, fragmentShader, cullMode);
    }

    /**
     * As above, with blending and depth writes chosen by the caller. The
     * {@code TRANSLUCENT} terrain layer needs both: alpha blending to show water
     * behind water, and no depth writes so the water in front does not reject it.
     */
    public SdlGpuGraphicsPipeline createGraphicsPipeline(int primitiveType,
                                                         int colorFormat,
                                                         int depthStencilFormat,
                                                         SdlGpuGraphicsPipeline.VertexInputDescription vertexInput,
                                                         SdlGpuShader vertexShader,
                                                         SdlGpuShader fragmentShader,
                                                         int cullMode,
                                                         boolean blend,
                                                         boolean depthWrite) throws Throwable {
        if (closed) {
            throw new IllegalStateException("device is closed");
        }
        return SdlGpuGraphicsPipeline.create(this, primitiveType, colorFormat, depthStencilFormat,
                vertexInput, vertexShader, fragmentShader, cullMode, blend, depthWrite);
    }

    /** As above, with the depth test chosen as well. */
    public SdlGpuGraphicsPipeline createGraphicsPipeline(int primitiveType,
                                                         int colorFormat,
                                                         int depthStencilFormat,
                                                         SdlGpuGraphicsPipeline.VertexInputDescription vertexInput,
                                                         SdlGpuShader vertexShader,
                                                         SdlGpuShader fragmentShader,
                                                         int cullMode,
                                                         boolean blend,
                                                         boolean depthWrite,
                                                         boolean depthTest) throws Throwable {
        if (closed) {
            throw new IllegalStateException("device is closed");
        }
        return SdlGpuGraphicsPipeline.create(this, primitiveType, colorFormat, depthStencilFormat,
                vertexInput, vertexShader, fragmentShader, cullMode, blend, depthWrite, depthTest);
    }

    /**
     * As above, with an explicit blend equation — {@code null} to blend nothing. The
     * GUI needs four different equations from one shader pair, so the caller passes the
     * one vanilla's pipeline declares rather than a boolean.
     */
    public SdlGpuGraphicsPipeline createGraphicsPipeline(int primitiveType,
                                                         int colorFormat,
                                                         int depthStencilFormat,
                                                         SdlGpuGraphicsPipeline.VertexInputDescription vertexInput,
                                                         SdlGpuShader vertexShader,
                                                         SdlGpuShader fragmentShader,
                                                         int cullMode,
                                                         SdlGpuGraphicsPipeline.BlendState blend,
                                                         boolean depthWrite,
                                                         boolean depthTest) throws Throwable {
        if (closed) {
            throw new IllegalStateException("device is closed");
        }
        return SdlGpuGraphicsPipeline.create(this, primitiveType, colorFormat, depthStencilFormat,
                vertexInput, vertexShader, fragmentShader, cullMode, blend, depthWrite, depthTest);
    }

    /**
     * Creates a GPU buffer of the given usage flag combination and size in
     * bytes. The usage flags are a bitmask of {@link SdlNative#SDL_GPU_BUFFERUSAGE_*}
     * values ({@code VERTEX} for vertex attribute data,
     * {@code INDEX} for index buffers, {@code INDIRECT} for indirect draws,
     * etc.). For the v9 vertex-attribute smoke test only {@code VERTEX}
     * is used.
     *
     * <p>The returned buffer must be released with
     * {@link SdlGpuBuffer#close()} when no longer needed. The buffer is
     * not directly CPU-writable; uploads go through a
     * {@link SdlGpuTransferBuffer} + {@link SdlGpuCopyPass}.
     *
     * @param usageFlags ORed combination of {@code SDL_GPU_BUFFERUSAGE_*} flags
     * @param sizeBytes  size in bytes (must be a positive multiple of 4;
     *                   SDL3 silently rounds but the upload path expects
     *                   the exact size back)
     * @return the fresh {@link SdlGpuBuffer}
     * @throws IllegalStateException if SDL3 fails to allocate the buffer
     */
    public SdlGpuBuffer createBuffer(int usageFlags, int sizeBytes) throws Throwable {
        if (closed) {
            throw new IllegalStateException("device is closed");
        }
        return SdlGpuBuffer.create(this, usageFlags, sizeBytes);
    }

    /**
     * Creates a GPU transfer buffer of the given usage and size. Upload
     * transfer buffers ({@link SdlNative#SDL_GPU_TRANSFERBUFFERUSAGE_UPLOAD})
     * are the staging area for CPU → GPU data; the v9 smoke test creates
     * one, maps it, copies vertex data into it, then issues a copy-pass
     * upload to the real vertex buffer.
     *
     * <p>The returned transfer buffer must be released with
     * {@link SdlGpuTransferBuffer#close()} when no longer needed. Mapping
     * via {@link SdlGpuTransferBuffer#map(boolean)} is required before
     * writing.
     *
     * @param usage {@link SdlNative#SDL_GPU_TRANSFERBUFFERUSAGE_UPLOAD}
     *              (or {@code DOWNLOAD} for readback, not used in v9)
     * @param sizeBytes size in bytes; must match the size of the data
     *                  that will be uploaded
     * @return the fresh {@link SdlGpuTransferBuffer}
     * @throws IllegalStateException if SDL3 fails to allocate the buffer
     */
    public SdlGpuTransferBuffer createTransferBuffer(int usage, int sizeBytes) throws Throwable {
        if (closed) {
            throw new IllegalStateException("device is closed");
        }
        return SdlGpuTransferBuffer.create(this, usage, sizeBytes);
    }

    /**
     * Creates a GPU texture with full control over type, format, usage,
     * dimensions, layers/depth, mip levels, and sample count. For the
     * common depth-target case use {@link #createTexture2DDepth} which
     * fills in sensible defaults.
     *
     * <p>The returned texture must be released with
     * {@link SdlGpuTexture#close()} when no longer needed. The texture
     * is not directly CPU-writable; uploads go through a
     * {@link SdlGpuTransferBuffer} + {@link SdlGpuCopyPass#uploadToTexture}
     * which the textured-cube smoke test uses for its RGBA8 face texture.
     *
     * @param type        one of the {@code SDL_GPU_TEXTURETYPE_*} constants
     *                    ({@code _2D}, {@code _2D_ARRAY}, {@code _3D},
     *                    {@code _CUBE}, {@code _CUBE_ARRAY})
     * @param format      one of the {@code SDL_GPU_TEXTUREFORMAT_*}
     *                    constants ({@code B8G8R8A8_UNORM},
     *                    {@code D32_FLOAT}, …)
     * @param usageFlags  ORed combination of {@code SDL_GPU_TEXTUREUSAGE_*}
     *                    flags ({@code SAMPLER}, {@code COLOR_TARGET},
     *                    {@code DEPTH_STENCIL_TARGET}, …)
     * @param width       texture width in pixels (must be positive)
     * @param height      texture height in pixels (must be positive)
     * @param layerCountOrDepth  for 2D_ARRAY, the array layer count;
     *                           for 3D, the depth; 1 otherwise
     * @param numLevels   mip level count (1 disables mips)
     * @param sampleCount {@code SDL_GPUSampleCount} (1 for no MSAA;
     *                    2/4/8 require {@code COLOR_TARGET} usage)
     * @return the fresh {@link SdlGpuTexture}
     * @throws IllegalStateException if SDL3 fails to allocate the texture
     */
    public SdlGpuTexture createTexture(int type, int format, int usageFlags,
                                       int width, int height,
                                       int layerCountOrDepth, int numLevels, int sampleCount)
            throws Throwable {
        if (closed) {
            throw new IllegalStateException("device is closed");
        }
        return SdlGpuTexture.create(this, type, format, usageFlags,
                width, height, layerCountOrDepth, numLevels, sampleCount);
    }

    /**
     * Creates a 2D depth/stencil-target texture using this device's
     * {@linkplain #preferredDepthStencilFormat() preferred depth format},
     * single level, single sample, and {@code DEPTH_STENCIL_TARGET} usage.
     * Convenience entry point for the most common depth case (the v9
     * step-3 smoke test, the cube iteration, and any future 3D scene
     * with a per-frame depth buffer).
     *
     * <p>The depth texture is intended to be cleared and re-used every
     * frame. The smoke test pairs {@code LOADOP_CLEAR} (clear to 1.0)
     * with {@code STOREOP_STORE} so the depth buffer persists across
     * frames — which is what a future cube iteration will need for
     * proper occlusion between faces.
     *
     * <p>Note: this always uses {@link #preferredDepthStencilFormat()}.
     * If you need to force a specific format (e.g. for testing the
     * fallback chain) call {@link #createTexture} directly.
     *
     * @param width  texture width in pixels (must match the swapchain)
     * @param height texture height in pixels (must match the swapchain)
     * @return the fresh {@link SdlGpuTexture} usable as a depth target
     * @throws IllegalStateException if SDL3 fails to allocate the texture
     */
    public SdlGpuTexture createTexture2DDepth(int width, int height) throws Throwable {
        if (preferredDepthStencilFormat == 0) {
            throw new IllegalStateException(
                    "no DEPTH_STENCIL_TARGET-supporting depth format on this device's "
                    + driver + " driver (probed D32_FLOAT, D24_UNORM, D16_UNORM, "
                    + "all rejected); cannot create depth target");
        }
        return createTexture(
                SDL_GPU_TEXTURETYPE_2D,
                preferredDepthStencilFormat,
                SDL_GPU_TEXTUREUSAGE_DEPTH_STENCIL_TARGET,
                width, height,
                /* layerCountOrDepth= */ 1,
                /* numLevels=          */ 1,
                /* sampleCount=        */ SDL_GPU_SAMPLECOUNT_1);
    }

    /**
     * Creates a GPU sampler describing how shaders read textures
     * (filtering, address mode, LOD clamping). The v9 textured-cube
     * smoke test pairs a {@link SdlGpuTexture} with an
     * {@link SdlGpuSampler} via
     * {@link SdlGpuRenderPass#bindFragmentSamplers(int, TextureSamplerBinding...)}
     * to sample its 8×8 checkerboard pattern.
     *
     * <p>The returned sampler must be released with
     * {@link SdlGpuSampler#close()} when no longer needed; release before
     * the {@link SdlGpuDevice} that created it.
     *
     * @param minFilter        {@link SdlNative#SDL_GPU_FILTER_NEAREST} or
     *                         {@link SdlNative#SDL_GPU_FILTER_LINEAR}
     * @param magFilter        {@link SdlNative#SDL_GPU_FILTER_NEAREST} or
     *                         {@link SdlNative#SDL_GPU_FILTER_LINEAR}
     * @param mipmapMode       {@link SdlNative#SDL_GPU_SAMPLERMIPMAPMODE_NEAREST}
     *                         or {@link SdlNative#SDL_GPU_SAMPLERMIPMAPMODE_LINEAR}
     * @param addressModeU     {@link SdlNative#SDL_GPU_SAMPLERADDRESSMODE_*}
     * @param addressModeV     {@link SdlNative#SDL_GPU_SAMPLERADDRESSMODE_*}
     * @param addressModeW     {@link SdlNative#SDL_GPU_SAMPLERADDRESSMODE_*}
     * @param enableAnisotropy true to enable anisotropic filtering (requires
     *                         {@code maxAnisotropy ≥ 1.0}); false otherwise
     * @param enableCompare    true to enable sampler-compare mode (the
     *                         {@code compareOp} parameter from the smoke
     *                         test path is unused for non-compare samplers)
     * @return the fresh {@link SdlGpuSampler}
     * @throws IllegalStateException if SDL3 fails to allocate the sampler
     */
    public SdlGpuSampler createSampler(int minFilter, int magFilter, int mipmapMode,
                                      int addressModeU, int addressModeV, int addressModeW,
                                      boolean enableAnisotropy, boolean enableCompare)
            throws Throwable {
        if (closed) {
            throw new IllegalStateException("device is closed");
        }
        // The smoke test's textured-cube path uses NEAREST filtering and
        // CLAMP_TO_EDGE wrapping, which means max_anisotropy and
        // mip_lod_bias are effectively ignored — we still pass sane
        // defaults (1.0 max anisotropy, 0.0 LOD bias, 0.0 min LOD,
        // FLT_MAX max LOD) so the struct is fully populated and SDL3's
        // debug-mode validation has nothing to complain about.
        return SdlGpuSampler.create(this,
                minFilter, magFilter, mipmapMode,
                addressModeU, addressModeV, addressModeW,
                /* mipLodBias=      */ 0.0f,
                // 16x when the caller asks for it, which is what vanilla's atlas asks for;
                // 1.0 is the "no thanks" value the smoke test's cube wants.
                /* maxAnisotropy=   */ enableAnisotropy ? 16.0f : 1.0f,
                /* compareOp=       */ SDL_GPU_COMPAREOP_NEVER,
                /* minLod=          */ 0.0f,
                /* maxLod=          */ Float.MAX_VALUE,
                enableAnisotropy, enableCompare);
    }

    /**
     * Destroys the SDL3 device and frees the properties ID. Idempotent.
     */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            SDL_DestroyGPUDevice.invokeExact(handle);
        } catch (Throwable t) {
            // Best-effort; log and continue to also free the properties ID.
            System.err.println("[SdlGpuDevice] SDL_DestroyGPUDevice threw: " + t);
        }
        try {
            SDL_DestroyProperties.invokeExact(properties);
        } catch (Throwable t) {
            System.err.println("[SdlGpuDevice] SDL_DestroyProperties threw: " + t);
        }
    }
}
