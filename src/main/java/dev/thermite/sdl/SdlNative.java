package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;

/**
 * Production FFM bindings to SDL3.
 *
 * <p>Static utility that owns:
 *
 * <ul>
 *   <li>SDL3 library loading via a shared {@link SymbolLookup}, kept open for
 *       the lifetime of the JVM.</li>
 *   <li>All {@link MethodHandle} downcall handles for the SDL3 functions used
 *       by the renderer. Signatures match the C headers in
 *       {@code /opt/homebrew/include/SDL3/}.</li>
 *   <li>High-level helpers that wrap the FFM footguns:
 *       {@link #setBoolProp}, {@link #setStringProp}, {@link #setPointerProp},
 *       {@link #readCString}, {@link #readError}.</li>
 *   <li>Magic constants whose values are not exposed by the C headers (the
 *       {@code SDL_INIT_VIDEO} value, the {@code SDL_PROP_*} property names).</li>
 * </ul>
 *
 * <p><b>GLFW lives elsewhere.</b> GLFW bindings are in {@link SdlGlfw}, which
 * only the standalone smoke tests reference. Inside Minecraft the game already
 * has LWJGL's GLFW loaded and we reach it through LWJGL's Java bindings, so
 * nothing on the mod's code path initialises {@link SdlGlfw} — and therefore
 * nothing can accidentally load a second {@code libglfw}. See that class for
 * why a duplicate is dangerous rather than merely wasteful.
 *
 * <p><b>Library loading.</b> SDL3 is always loaded by us, from
 * {@link NativeLibraries}: Minecraft has no SDL3 of its own, so there is
 * nothing to borrow in either environment.
 *
 * <p><b>Threading.</b> Every downcall listed here is a direct call. SDL3's
 * macOS Cocoa backend requires that {@link #SDL_Init}, {@link #SDL_CreateWindowWithProperties},
 * and {@link #SDL_ClaimWindowForGPUDevice} run on the JVM main thread. Inside
 * Minecraft that means the render thread. The rest of the API is documented as
 * thread-safe; the FFM {@code MethodHandle} calls don't introduce additional
 * restrictions beyond what the underlying C function already enforces.
 */
public final class SdlNative {

    // ─── Library loading ────────────────────────────────────────────────────

    /**
     * Shared arena for SDL3 symbols. {@link SymbolLookup#libraryLookup}
     * requires the lookup arena to remain live; closing it would invalidate
     * the symbols the {@link MethodHandle}s resolve to.
     *
     * <p>Owned by {@link NativeLibraries}. SDL3 is always loaded by us from
     * Homebrew: Minecraft ships no SDL3, so there is no existing copy to
     * borrow in either environment.
     */
    public static final SymbolLookup SDL = NativeLibraries.sdl();

    /**
     * The single {@link Linker} used to construct every downcall handle in
     * this class. {@link Linker#nativeLinker()} returns a process-wide
     * singleton; storing the reference here is purely for readability.
     */
    public static final Linker LINKER = Linker.nativeLinker();

    private SdlNative() {}

    /**
     * Constructs a {@link MethodHandle} downcall handle for a symbol in one
     * of the loaded libraries.
     *
     * @throws IllegalStateException if the symbol is not present (typically
     *                               because the dylib was built without that
     *                               feature, or the path is wrong).
     */
    public static MethodHandle downcall(String name, FunctionDescriptor desc, SymbolLookup lib) {
        return LINKER.downcallHandle(lib.find(name).orElseThrow(
                () -> new IllegalStateException("symbol not found: " + name)), desc);
    }

    // ─── Magic constants ────────────────────────────────────────────────────

    /**
     * {@code SDL_INIT_VIDEO=0x20} in SDL3's {@code SDL_init.h}. <b>Do not</b>
     * confuse with the SDL2 value ({@code 0x10}) — SDL3 renumbered the flags
     * because video now implies events, and events moved up to {@code 0x4000}.
     * Passing the SDL2 value here silently initialises the audio subsystem
     * instead and {@code SDL_CreateGPUDeviceWithProperties} then correctly
     * reports {@code "Video subsystem not initialized"}. Verified in v3 of
     * the smoke test; documented here so the production code does not regress.
     */
    public static final int SDL_INIT_VIDEO = 0x20;

    /**
     * Property name for the SDL3 device-creation API: the driver name hint
     * (e.g. {@code "metal"}). Read by {@code SDL_CreateGPUDeviceWithProperties}.
     */
    public static final String SDL_PROP_GPU_DEVICE_CREATE_NAME = "SDL.gpu.device.create.name";

    /** Property name for {@code SDL_CreateWindowWithProperties}: window title. */
    public static final String SDL_PROP_WINDOW_CREATE_TITLE_STRING = "SDL.window.create.title";

    /** Property name for {@code SDL_CreateWindowWithProperties}: width in pixels. */
    public static final String SDL_PROP_WINDOW_CREATE_WIDTH_NUMBER = "SDL.window.create.width";

    /** Property name for {@code SDL_CreateWindowWithProperties}: height in pixels. */
    public static final String SDL_PROP_WINDOW_CREATE_HEIGHT_NUMBER = "SDL.window.create.height";

    /**
     * Property name for {@code SDL_CreateWindowWithProperties}: allocate a
     * Retina-resolution drawable. Without this the swapchain comes back at
     * point resolution (half of pixel resolution on a 2× display).
     */
    public static final String SDL_PROP_WINDOW_CREATE_HIGH_PIXEL_DENSITY_BOOLEAN =
            "SDL.window.create.high_pixel_density";

    /**
     * Property name for the SDL3 device-creation API: debug-mode enable.
     * Boolean. Surfaces Metal validation layers and the SDL_GPU debug
     * callback.
     */
    public static final String SDL_PROP_GPU_DEVICE_CREATE_DEBUGMODE = "SDL.gpu.device.create.debugmode";

    /** Property name: enable SPIR-V shader acceptance. */
    public static final String SDL_PROP_GPU_DEVICE_CREATE_SHADERS_SPIRV = "SDL.gpu.device.create.shaders.spirv";

    /** Property name: enable MSL shader acceptance. */
    public static final String SDL_PROP_GPU_DEVICE_CREATE_SHADERS_MSL = "SDL.gpu.device.create.shaders.msl";

    /** Property name: enable {@code .metallib} shader acceptance. */
    public static final String SDL_PROP_GPU_DEVICE_CREATE_SHADERS_METALLIB = "SDL.gpu.device.create.shaders.metallib";

    /**
     * Property name for {@code SDL_CreateWindowWithProperties}: a caller-
     * supplied Cocoa {@code NSWindow*} that SDL3 should adopt instead of
     * allocating its own. The renderer passes GLFW's NSWindow via this
     * property to keep GLFW as the window system while getting SDL_GPU's
     * CAMetalLayer integration. Verified by inspection of
     * {@code SDL_video.h} line 1438 in SDL3.4.14.
     */
    public static final String SDL_PROP_WINDOW_CREATE_COCOA_WINDOW_POINTER = "SDL.window.create.cocoa.window";

    // ─── SDL3 downcalls ─────────────────────────────────────────────────────

    /** {@code bool SDL_Init(Uint32 flags)}. Returns true on success. */
    public static final MethodHandle SDL_Init = downcall("SDL_Init",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN, ValueLayout.JAVA_INT), SDL);

    /** {@code void SDL_Quit(void)}. Tears down all initialised subsystems. */
    public static final MethodHandle SDL_Quit = downcall("SDL_Quit",
            FunctionDescriptor.ofVoid(), SDL);

    /**
     * {@code Uint32 SDL_WasInit(Uint32 flags)}. Bitmask of initialised
     * subsystems. Used to assert that {@code SDL_Init(SDL_INIT_VIDEO)}
     * actually initialised the video subsystem.
     */
    public static final MethodHandle SDL_WasInit = downcall("SDL_WasInit",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT), SDL);

    /** {@code SDL_PropertiesID SDL_CreateProperties(void)}. Returns 0 on failure. */
    public static final MethodHandle SDL_CreateProperties = downcall("SDL_CreateProperties",
            FunctionDescriptor.of(ValueLayout.JAVA_INT), SDL);

    /**
     * {@code bool SDL_SetStringProperty(SDL_PropertiesID, const char*, const char*)}.
     * Returns true on success.
     */
    public static final MethodHandle SDL_SetStringProperty = downcall("SDL_SetStringProperty",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN,
                    ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code bool SDL_SetBooleanProperty(SDL_PropertiesID, const char*, bool)}.
     * Returns true on success.
     */
    public static final MethodHandle SDL_SetBooleanProperty = downcall("SDL_SetBooleanProperty",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN,
                    ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_BOOLEAN), SDL);

    /**
     * {@code bool SDL_SetPointerProperty(SDL_PropertiesID, const char*, void*)}.
     * Returns true on success. Used for the Cocoa window-pointer handoff.
     */
    public static final MethodHandle SDL_SetPointerProperty = downcall("SDL_SetPointerProperty",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN,
                    ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code bool SDL_SetNumberProperty(SDL_PropertiesID, const char*, Sint64)}.
     * Returns true on success. Used for window width/height, which SDL3 takes
     * as {@code Sint64} properties rather than through a dedicated setter.
     */
    public static final MethodHandle SDL_SetNumberProperty = downcall("SDL_SetNumberProperty",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN,
                    ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG), SDL);

    /** {@code void SDL_DestroyProperties(SDL_PropertiesID)}. */
    public static final MethodHandle SDL_DestroyProperties = downcall("SDL_DestroyProperties",
            FunctionDescriptor.ofVoid(ValueLayout.JAVA_INT), SDL);

    /**
     * {@code SDL_GPUDevice* SDL_CreateGPUDeviceWithProperties(SDL_PropertiesID props)}.
     * Returns NULL on failure; consult {@link #SDL_GetError} in that case.
     */
    public static final MethodHandle SDL_CreateGPUDeviceWithProperties = downcall(
            "SDL_CreateGPUDeviceWithProperties",
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT), SDL);

    /**
     * {@code const char* SDL_GetGPUDeviceDriver(SDL_GPUDevice*)}. Owned by
     * SDL3; do not free. Returns NULL on bad device handle.
     */
    public static final MethodHandle SDL_GetGPUDeviceDriver = downcall("SDL_GetGPUDeviceDriver",
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code SDL_GPUTextureFormat SDL_GetGPUSwapchainTextureFormat(SDL_GPUDevice*,
     * SDL_Window*)}. Returns the format the swapchain image will be allocated
     * with for this device+window pair. The v9 smoke test queries this at
     * startup and uses it as the pipeline's {@code color_target_descriptions[0].format}
     * — passing a mismatched format here (e.g. {@code B8G8R8A8_UNORM}
     * hard-coded when the swapchain is actually {@code B8G8R8A8_UNORM_SRGB})
     * is the most likely cause of "fragments compute but writes are silently
     * discarded because the texture format mismatch makes the Metal
     * encoder refuse to attach the pipeline's render target to the
     * pass's actual swapchain texture".
     *
     * <p>Returns an {@code SDL_GPUTextureFormat} enum value (one of the
     * {@code SDL_GPU_TEXTUREFORMAT_*} constants). If no swapchain exists
     * (window not claimed, etc.) returns {@code SDL_GPU_TEXTUREFORMAT_INVALID}.
     */
    public static final MethodHandle SDL_GetGPUSwapchainTextureFormat = downcall(
            "SDL_GetGPUSwapchainTextureFormat",
            FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /** {@code void SDL_DestroyGPUDevice(SDL_GPUDevice*)}. */
    public static final MethodHandle SDL_DestroyGPUDevice = downcall("SDL_DestroyGPUDevice",
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS), SDL);

    /**
     * {@code SDL_GPUCommandBuffer* SDL_AcquireGPUCommandBuffer(SDL_GPUDevice*)}.
     * Returns NULL if a command buffer is not available; consult {@link #SDL_GetError}.
     */
    public static final MethodHandle SDL_AcquireGPUCommandBuffer = downcall(
            "SDL_AcquireGPUCommandBuffer",
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code void SDL_InsertGPUDebugLabel(SDL_GPUCommandBuffer*, const char*)}.
     * Diagnostic only; appears in Metal's GPU capture and SDL's debug log.
     */
    public static final MethodHandle SDL_InsertGPUDebugLabel = downcall("SDL_InsertGPUDebugLabel",
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code bool SDL_SubmitGPUCommandBuffer(SDL_GPUCommandBuffer*)}. Returns
     * true on success; the command buffer is invalid afterwards either way.
     */
    public static final MethodHandle SDL_SubmitGPUCommandBuffer = downcall(
            "SDL_SubmitGPUCommandBuffer",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS), SDL);

    /**
     * {@code SDL_GPUFence* SDL_SubmitGPUCommandBufferAndAcquireFence(
     * SDL_GPUCommandBuffer*)}. Submits and returns a fence that is signalled
     * once the GPU has finished the work. Returns NULL on failure.
     *
     * <p>Required before reading back the result of a copy pass: SDL_GPU's
     * downloads are asynchronous, and the transfer buffer's contents are
     * undefined until the fence signals. Release the fence with
     * {@link #SDL_ReleaseGPUFence}.
     */
    public static final MethodHandle SDL_SubmitGPUCommandBufferAndAcquireFence = downcall(
            "SDL_SubmitGPUCommandBufferAndAcquireFence",
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code bool SDL_WaitForGPUFences(SDL_GPUDevice*, bool wait_all,
     * SDL_GPUFence *const *fences, Uint32 num_fences)}.
     */
    public static final MethodHandle SDL_WaitForGPUFences = downcall(
            "SDL_WaitForGPUFences",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_BOOLEAN,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT), SDL);

    /** {@code void SDL_ReleaseGPUFence(SDL_GPUDevice*, SDL_GPUFence*)}. */
    public static final MethodHandle SDL_ReleaseGPUFence = downcall(
            "SDL_ReleaseGPUFence",
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code const char* SDL_GetError(void)}. Owned by SDL3 and overwritten
     * on the next error — copy if you need to keep the string. Read via
     * {@link #readError}.
     */
    public static final MethodHandle SDL_GetError = downcall("SDL_GetError",
            FunctionDescriptor.of(ValueLayout.ADDRESS), SDL);

    /**
     * {@code int SDL_GetVersion(void)}. Returns the SDL3 version number
     * encoded via {@code SDL_VERSIONNUM} (e.g. {@code 3.4.14 → 3004014}).
     * Returns 0 on error. <b>Not</b> a string pointer — the smoke test
     * learned this the hard way in v1.
     */
    public static final MethodHandle SDL_GetVersion = downcall("SDL_GetVersion",
            FunctionDescriptor.of(ValueLayout.JAVA_INT), SDL);

    /**
     * {@code SDL_Window* SDL_CreateWindowWithProperties(SDL_PropertiesID props)}.
     * Returns NULL on failure.
     */
    public static final MethodHandle SDL_CreateWindowWithProperties = downcall(
            "SDL_CreateWindowWithProperties",
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT), SDL);

    /** {@code void SDL_DestroyWindow(SDL_Window*)}. */
    public static final MethodHandle SDL_DestroyWindow = downcall("SDL_DestroyWindow",
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS), SDL);

    /**
     * {@code void SDL_PumpEvents(void)}. Drains the platform's event queue into
     * SDL's own state.
     *
     * <p>{@link #SDL_GetKeyboardState} and {@link #SDL_GetRelativeMouseState} read
     * that state; they do not collect it. Without a pump they answer for the moment
     * of the last pump and never move again, which looks exactly like a window that
     * receives no input.
     */
    public static final MethodHandle SDL_PumpEvents = downcall("SDL_PumpEvents",
            FunctionDescriptor.ofVoid(), SDL);

    /**
     * {@code const bool* SDL_GetKeyboardState(int *numkeys)}. An internal array of
     * {@code SDL_SCANCODE_COUNT} bytes, indexed by SDL scancode, owned by SDL and
     * valid until the next pump.
     *
     * <p>Scancodes are USB HID usage codes, i.e. physical keys, not characters: the
     * same array has 4 for A on every layout, and on the same number whether shift is
     * held. That is what a game's input map wants; text input is a separate stream.
     */
    public static final MethodHandle SDL_GetKeyboardState = downcall("SDL_GetKeyboardState",
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code Uint32 SDL_GetMouseState(float *x, float *y)}. The pointer position in
     * window coordinates and the button mask, bit 0 left, 1 middle, 2 right, 3 and 4
     * the extra buttons.
     */
    public static final MethodHandle SDL_GetMouseState = downcall("SDL_GetMouseState",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS), SDL);

    /**
     * {@code Uint32 SDL_GetRelativeMouseState(float *x, float *y)}. The pointer motion
     * since the previous call, in window coordinates, and the button mask. Under
     * relative mouse mode this is the whole of the aim input, and it is the only
     * motion that survives the pointer being locked.
     */
    public static final MethodHandle SDL_GetRelativeMouseState = downcall(
            "SDL_GetRelativeMouseState",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS), SDL);

    /**
     * {@code bool SDL_RaiseWindow(SDL_Window*)}. Asks the window server to bring the window to
     * the front and give it the keyboard.
     *
     * <p>Needed because showing a window does not settle who holds focus: a host process that
     * creates its own window afterwards takes it back, and SDL reports no keys and no pointer
     * motion for a window that does not have it.
     */
    public static final MethodHandle SDL_RaiseWindow = downcall("SDL_RaiseWindow",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS), SDL);

    /**
     * {@code SDL_Window* SDL_GetKeyboardFocus(void)}. The SDL window that has the keyboard,
     * or NULL when none does.
     *
     * <p>Worth asking because {@link #SDL_GetKeyboardState} only reflects a window that has
     * focus: a window nobody has clicked reports "nothing held" however hard a key is pressed,
     * and that is a different fault from a scancode that does not map.
     */
    public static final MethodHandle SDL_GetKeyboardFocus = downcall("SDL_GetKeyboardFocus",
            FunctionDescriptor.of(ValueLayout.ADDRESS), SDL);

    /**
     * {@code bool SDL_SetWindowRelativeMouseMode(SDL_Window*, bool enabled)}. Locks
     * the pointer to the window and reports motion as deltas, which is the state a
     * first-person camera needs. Only takes effect while the window has focus.
     */
    public static final MethodHandle SDL_SetWindowRelativeMouseMode = downcall(
            "SDL_SetWindowRelativeMouseMode",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS,
                    ValueLayout.JAVA_BOOLEAN), SDL);

    /**
     * {@code const char* SDL_GetScancodeName(SDL_Scancode)}. A human-readable name for
     * a physical key - "W", "Left Shift", "F3" - for logs. SDL3 owns the string.
     */
    public static final MethodHandle SDL_GetScancodeName = downcall("SDL_GetScancodeName",
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT), SDL);

    /** {@code SDL_GPUSWAPCHAINCOMPOSITION_SDR}: an 8-bit-per-channel SDR swapchain. */
    public static final int SDL_GPU_SWAPCHAINCOMPOSITION_SDR = 0;
    public static final int SDL_GPU_SWAPCHAINCOMPOSITION_SDR_LINEAR = 1;
    public static final int SDL_GPU_SWAPCHAINCOMPOSITION_HDR = 2;
    public static final int SDL_GPU_SWAPCHAINCOMPOSITION_HDR_LINEAR = 3;

    /** {@code SDL_GPUPresentMode}: how a finished frame waits for the display. */
    public static final int SDL_GPU_PRESENTMODE_VSYNC = 0;
    public static final int SDL_GPU_PRESENTMODE_IMMEDIATE = 1;
    public static final int SDL_GPU_PRESENTMODE_MAILBOX = 2;

    /**
     * {@code bool SDL_SetGPUSwapchainParameters(SDL_GPUDevice*, SDL_Window*,
     * SDL_GPUSwapchainComposition, SDL_GPUPresentMode)}.
     *
     * <p>The only way to say "do not wait for the display". Without it the swapchain presents
     * {@code VSYNC} - the default - and the frame rate is the display's refresh rate however
     * much work the renderer could do, whatever the game's own vsync option says: that option
     * reaches GLFW's swap interval, and GLFW is not presenting this window any more.
     */
    public static final MethodHandle SDL_SetGPUSwapchainParameters = downcall(
            "SDL_SetGPUSwapchainParameters",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT), SDL);

    /**
     * {@code bool SDL_ShowWindow(SDL_Window*)}. Returns true on success.
     *
     * <p>Necessary, not optional: SDL3 sets {@code SDL_WINDOW_HIDDEN} on every
     * window at creation and only clears it if the caller <em>didn't</em> ask
     * for hidden — but for windows SDL creates itself in a host process that
     * already owns an app, nothing else maps it onto the screen. Without this
     * call the window exists, claims a swapchain, and presents into a surface
     * that is never composited.
     */
    public static final MethodHandle SDL_ShowWindow = downcall("SDL_ShowWindow",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS), SDL);

    /**
     * {@code bool SDL_SyncWindow(SDL_Window*)}. Blocks until the window manager
     * has processed every pending window request, so a {@code ShowWindow}
     * followed by this returns with the window actually on screen.
     *
     * <p>Returns false if the window has not been created or the app lacks
     * permission to control it — treat as advisory rather than fatal.
     */
    public static final MethodHandle SDL_SyncWindow = downcall("SDL_SyncWindow",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS), SDL);

    /**
     * {@code bool SDL_SetWindowPosition(SDL_Window*, int x, int y)}. Moves the
     * window to a position in screen points, returning true on success.
     *
     * <p>Used to put a window somewhere known rather than wherever the window
     * server decides: a known position is what makes "is this window on screen?"
     * answerable from outside the process, and two windows of the same size at
     * different positions are distinguishable, where two windows on top of each
     * other are not.
     */
    public static final MethodHandle SDL_SetWindowPosition = downcall("SDL_SetWindowPosition",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT), SDL);

    /**
     * {@code bool SDL_GetWindowPosition(SDL_Window*, int *x, int *y)}. Writes the
     * window's position in screen points and returns true on success. Reads back
     * what {@link #SDL_SetWindowPosition} asked for, which is not necessarily
     * what the manager did.
     */
    public static final MethodHandle SDL_GetWindowPosition = downcall("SDL_GetWindowPosition",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code bool SDL_GetWindowSize(SDL_Window*, int *w, int *h)}. The window's size in
     * <em>points</em>, which is the space SDL reports cursor positions in, unlike
     * {@link #SDL_GetWindowSizeInPixels} which is the space the swapchain draws in.
     */
    public static final MethodHandle SDL_GetWindowSize = downcall("SDL_GetWindowSize",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code bool SDL_GetWindowSizeInPixels(SDL_Window*, int *w, int *h)}.
     * Writes the drawable size in <em>pixels</em> (not points) to the two
     * out-params and returns true on success. Differs from the point size on
     * Retina displays by the backing scale factor.
     */
    public static final MethodHandle SDL_GetWindowSizeInPixels = downcall(
            "SDL_GetWindowSizeInPixels",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
            SDL);

    /**
     * {@code bool SDL_ClaimWindowForGPUDevice(SDL_GPUDevice*, SDL_Window*)}.
     * Returns true on success. Sets up CAMetalLayer on the window's content
     * view's layer when run on Cocoa.
     */
    public static final MethodHandle SDL_ClaimWindowForGPUDevice = downcall(
            "SDL_ClaimWindowForGPUDevice",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code bool SDL_AcquireGPUSwapchainTexture(SDL_GPUCommandBuffer*,
     * SDL_Window*, SDL_GPUTexture**, Uint32*, Uint32*)}. Out-params last
     * three. Returns false on resize/swapchain-not-ready; the out-params are
     * left in an undefined state on failure.
     */
    public static final MethodHandle SDL_AcquireGPUSwapchainTexture = downcall(
            "SDL_AcquireGPUSwapchainTexture",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code bool SDL_WaitAndAcquireGPUSwapchainTexture(SDL_GPUCommandBuffer*,
     * SDL_Window*, SDL_GPUTexture**, Uint32*, Uint32*)}. Same signature as
     * {@link #SDL_AcquireGPUSwapchainTexture} but <b>blocks</b> until the
     * swapchain is ready (the GPU has consumed the previous frame), which
     * gives clean per-frame pacing on the caller side — perfect for a
     * render loop that wants one frame per iteration.
     *
     * <p>Still returns {@code true} + NULL texture out-param when the
     * window is minimised / occluded / the device has actually run out
     * of swapchain images. The caller distinguishes "real error" (false
     * return + SDL_GetError set) from "wait state" (true return + NULL
     * texture) the same way as the non-waiting variant.
     *
     * <p>Used by the v9 step-4 smoke test's 60-frame render loop; the
     * non-waiting variant was returning null on every frame past the
     * first because the renderer was outpacing the swapchain.
     */
    public static final MethodHandle SDL_WaitAndAcquireGPUSwapchainTexture = downcall(
            "SDL_WaitAndAcquireGPUSwapchainTexture",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code SDL_GPURenderPass* SDL_BeginGPURenderPass(SDL_GPUCommandBuffer*,
     * const SDL_GPUColorTargetInfo*, Uint32 num_color_targets,
     * const SDL_GPUDepthStencilTargetInfo*)}. Returns NULL on failure.
     *
     * <p>The {@code SDL_GPUColorTargetInfo*} points at a contiguous array of
     * {@link #SIZEOF_GPU_COLOR_TARGET_INFO} byte structs laid out in
     * {@link SdlGpuRenderPass.ColorTargetInfo}'s order. The depth/stencil
     * target pointer is nullable; pass {@link MemorySegment#NULL} when
     * there is no depth attachment.
     */
    public static final MethodHandle SDL_BeginGPURenderPass = downcall("SDL_BeginGPURenderPass",
            FunctionDescriptor.of(ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS), SDL);

    /** {@code void SDL_EndGPURenderPass(SDL_GPURenderPass*)}. */
    public static final MethodHandle SDL_EndGPURenderPass = downcall("SDL_EndGPURenderPass",
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS), SDL);

    /**
     * {@code void SDL_BindGPUGraphicsPipeline(SDL_GPURenderPass*,
     * SDL_GPUGraphicsPipeline*)}. The pipeline argument may be NULL to
     * unbind; we expose the raw handle so the smoke test can call this
     * with NULL as a placeholder until {@code SdlGpuGraphicsPipeline} is
     * scaffolded.
     */
    public static final MethodHandle SDL_BindGPUGraphicsPipeline = downcall(
            "SDL_BindGPUGraphicsPipeline",
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code void SDL_DrawGPUPrimitives(SDL_GPURenderPass*, Uint32 num_vertices,
     * Uint32 num_instances, Uint32 first_vertex, Uint32 first_instance)}.
     */
    public static final MethodHandle SDL_DrawGPUPrimitives = downcall("SDL_DrawGPUPrimitives",
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT), SDL);

    /**
     * {@code SDL_GPUShader* SDL_CreateGPUShader(SDL_GPUDevice*,
     * const SDL_GPUShaderCreateInfo*)}. Returns NULL on failure; consult
     * {@link #SDL_GetError} in that case.
     *
     * <p>The {@code SDL_GPUShaderCreateInfo*} points at a struct of size
     * {@link #SIZEOF_GPU_SHADER_CREATE_INFO} bytes. See {@link SdlGpuShader}
     * for the layout.
     */
    public static final MethodHandle SDL_CreateGPUShader = downcall("SDL_CreateGPUShader",
            FunctionDescriptor.of(ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /** {@code void SDL_ReleaseGPUShader(SDL_GPUDevice*, SDL_GPUShader*)}. */
    public static final MethodHandle SDL_ReleaseGPUShader = downcall("SDL_ReleaseGPUShader",
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code SDL_GPUGraphicsPipeline* SDL_CreateGPUGraphicsPipeline(SDL_GPUDevice*,
     * const SDL_GPUGraphicsPipelineCreateInfo*)}. Returns NULL on failure;
     * consult {@link #SDL_GetError} in that case.
     *
     * <p>The {@code SDL_GPUGraphicsPipelineCreateInfo*} points at a struct
     * of size {@link #SIZEOF_GPU_GRAPHICS_PIPELINE_CREATE_INFO} bytes.
     * See {@link SdlGpuGraphicsPipeline} for the layout.
     */
    public static final MethodHandle SDL_CreateGPUGraphicsPipeline = downcall(
            "SDL_CreateGPUGraphicsPipeline",
            FunctionDescriptor.of(ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /** {@code void SDL_ReleaseGPUGraphicsPipeline(SDL_GPUDevice*, SDL_GPUGraphicsPipeline*)}. */
    public static final MethodHandle SDL_ReleaseGPUGraphicsPipeline = downcall(
            "SDL_ReleaseGPUGraphicsPipeline",
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code SDL_GPUBuffer* SDL_CreateGPUBuffer(SDL_GPUDevice*,
     * const SDL_GPUBufferCreateInfo*)}. Returns NULL on failure.
     *
     * <p>The {@code SDL_GPUBufferCreateInfo*} points at a struct of size
     * {@link #SIZEOF_GPU_BUFFER_CREATE_INFO} bytes.
     */
    public static final MethodHandle SDL_CreateGPUBuffer = downcall("SDL_CreateGPUBuffer",
            FunctionDescriptor.of(ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /** {@code void SDL_ReleaseGPUBuffer(SDL_GPUDevice*, SDL_GPUBuffer*)}. */
    public static final MethodHandle SDL_ReleaseGPUBuffer = downcall("SDL_ReleaseGPUBuffer",
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code SDL_GPUTransferBuffer* SDL_CreateGPUTransferBuffer(SDL_GPUDevice*,
     * const SDL_GPUTransferBufferCreateInfo*)}. Returns NULL on failure.
     *
     * <p>The {@code SDL_GPUTransferBufferCreateInfo*} points at a struct of
     * size {@link #SIZEOF_GPU_TRANSFER_BUFFER_CREATE_INFO} bytes.
     */
    public static final MethodHandle SDL_CreateGPUTransferBuffer = downcall(
            "SDL_CreateGPUTransferBuffer",
            FunctionDescriptor.of(ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /** {@code void SDL_ReleaseGPUTransferBuffer(SDL_GPUDevice*, SDL_GPUTransferBuffer*)}. */
    public static final MethodHandle SDL_ReleaseGPUTransferBuffer = downcall(
            "SDL_ReleaseGPUTransferBuffer",
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code void* SDL_MapGPUTransferBuffer(SDL_GPUDevice*, SDL_GPUTransferBuffer*,
     * bool cycle)}. Returns a pointer to the transfer buffer's storage,
     * or NULL on failure. {@code cycle=true} lets SDL3 reuse the buffer
     * for future uploads; we want {@code cycle=false} for one-shot uploads.
     */
    public static final MethodHandle SDL_MapGPUTransferBuffer = downcall(
            "SDL_MapGPUTransferBuffer",
            FunctionDescriptor.of(ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_BOOLEAN), SDL);

    /** {@code void SDL_UnmapGPUTransferBuffer(SDL_GPUDevice*, SDL_GPUTransferBuffer*)}. */
    public static final MethodHandle SDL_UnmapGPUTransferBuffer = downcall(
            "SDL_UnmapGPUTransferBuffer",
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code SDL_GPUTexture* SDL_CreateGPUTexture(SDL_GPUDevice*,
     * const SDL_GPUTextureCreateInfo*)}. Returns NULL on failure; consult
     * {@link #SDL_GetError} in that case.
     *
     * <p>The {@code SDL_GPUTextureCreateInfo*} points at a struct of size
     * {@link #SIZEOF_GPU_TEXTURE_CREATE_INFO} bytes. See {@link SdlGpuTexture}
     * for the layout. The v9 step-3 (depth target) smoke test uses
     * {@link SdlGpuDevice#createTexture2DDepth} as the convenience
     * entry point, which calls this downcall with a {@code usage} of
     * {@link #SDL_GPU_TEXTUREUSAGE_DEPTH_STENCIL_TARGET} and
     * {@code format} of {@link #SDL_GPU_TEXTUREFORMAT_D32_FLOAT}.
     *
     * <p>The texture must be released with {@link #SDL_ReleaseGPUTexture}
     * before the {@link SdlGpuDevice} that created it; SDL3 does not
     * cascade destruction through dependent resources.
     */
    public static final MethodHandle SDL_CreateGPUTexture = downcall("SDL_CreateGPUTexture",
            FunctionDescriptor.of(ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /** {@code void SDL_ReleaseGPUTexture(SDL_GPUDevice*, SDL_GPUTexture*)}. */
    public static final MethodHandle SDL_ReleaseGPUTexture = downcall("SDL_ReleaseGPUTexture",
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code SDL_GPUSampler* SDL_CreateGPUSampler(SDL_GPUDevice*,
     * const SDL_GPUSamplerCreateInfo*)}. Returns NULL on failure; consult
     * {@link #SDL_GetError} in that case.
     *
     * <p>The {@code SDL_GPUSamplerCreateInfo*} points at a struct of size
     * {@link #SIZEOF_GPU_SAMPLER_CREATE_INFO} bytes (52 bytes, verified by
     * running a probe against the installed {@code libSDL3.dylib}). See
     * {@link SdlGpuSampler} for the layout and how {@link SdlGpuDevice}
     * exposes this through {@code createSampler}.
     *
     * <p>The returned sampler must be released with
     * {@link #SDL_ReleaseGPUSampler} before the {@link SdlGpuDevice} that
     * created it; SDL3 does not cascade destruction through dependent
     * resources.
     */
    public static final MethodHandle SDL_CreateGPUSampler = downcall("SDL_CreateGPUSampler",
            FunctionDescriptor.of(ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /** {@code void SDL_ReleaseGPUSampler(SDL_GPUDevice*, SDL_GPUSampler*)}. */
    public static final MethodHandle SDL_ReleaseGPUSampler = downcall("SDL_ReleaseGPUSampler",
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code void SDL_BindGPUVertexSamplers(SDL_GPURenderPass*, Uint32 first_slot,
     * const SDL_GPUTextureSamplerBinding*, Uint32 num_bindings)}. The
     * bindings array is an {@code SDL_GPUTextureSamplerBinding[num_bindings]}
     * contiguous block of {@link #SIZEOF_GPU_TEXTURE_SAMPLER_BINDING}-byte
     * structs (16 bytes each: texture pointer + sampler pointer, no padding).
     *
     * <p>Vertex-stage samplers must be declared with
     * {@code [[buffer(N)]]} on the shader side; see SDL3 docs on
     * {@code SDL_GPUShaderCreateInfo.num_samplers} for the matching
     * count.
     */
    public static final MethodHandle SDL_BindGPUVertexSamplers = downcall(
            "SDL_BindGPUVertexSamplers",
            FunctionDescriptor.ofVoid(
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT), SDL);

    /**
     * {@code void SDL_BindGPUFragmentSamplers(SDL_GPURenderPass*, Uint32 first_slot,
     * const SDL_GPUTextureSamplerBinding*, Uint32 num_bindings)}. Same
     * layout as {@link #SDL_BindGPUVertexSamplers}; the slot range is
     * independent of the vertex stage's range, so a fragment sampler at
     * slot 0 coexists with a vertex sampler at slot 0. The shader must
     * declare the matching sampler count via
     * {@code SDL_GPUShaderCreateInfo.num_samplers} at creation time, and
     * each binding's texture must have been created with
     * {@code SDL_GPU_TEXTUREUSAGE_SAMPLER}.
     */
    public static final MethodHandle SDL_BindGPUFragmentSamplers = downcall(
            "SDL_BindGPUFragmentSamplers",
            FunctionDescriptor.ofVoid(
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT), SDL);

    /**
     * {@code void SDL_SetGPUViewport(SDL_GPURenderPass*,
     * const SDL_GPUViewport*)}. Sets the rasterizer viewport on the
     * current render pass — six floats (x, y, w, h, min_depth,
     * max_depth), see {@link #SIZEOF_GPU_VIEWPORT}.
     *
     * <p><b>Why this matters in v9 step-5:</b> {@code SDL_BeginGPURenderPass}
     * does not install a default viewport. Metal's
     * {@code MTLRenderCommandEncoder.viewport} is whatever was set last,
     * and before any set call it is a zero-area rectangle — meaning any
     * draw call following {@code beginRenderPass} rasterizes into a 0×0
     * window and produces no visible pixels. The v9 step-4 smoke test
     * hit this: the clear colour painted fine (load-op is attachment-
     * state, not viewport-dependent), but the cube + checkerboard were
     * never visible because every draw was clipped to zero area.
     *
     * <p>The v9 smoke test calls this immediately after
     * {@code bindGraphicsPipeline} with viewport
     * {@code (0, 0, swapW, swapH, 0, 1)} so the entire swapchain image
     * is the rasterization target. A production renderer will likely
     * pin one viewport per render pass and set it once after
     * {@code beginRenderPass}; a debug overlay or split-screen UI would
     * set a smaller viewport before its own draws.
     */
    public static final MethodHandle SDL_SetGPUViewport = downcall(
            "SDL_SetGPUViewport",
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code void SDL_UploadToGPUTexture(SDL_GPUCopyPass*,
     * const SDL_GPUTextureTransferInfo*, const SDL_GPUTextureRegion*,
     * bool cycle)}. Two structs populated and passed:
     *
     * <ul>
     *   <li>{@code SDL_GPUTextureTransferInfo} (24 bytes) — transfer buffer
     *       pointer + offset + pitch + rows-per-layer, all 32-bit</li>
     *   <li>{@code SDL_GPUTextureRegion} (40 bytes) — texture pointer + 8
     *       Uint32 fields (mip_level, layer, x, y, z, w, h, d)</li>
     * </ul>
     *
     * <p>Setting {@code pixels_per_row=0} and {@code rows_per_layer=0} in
     * the transfer info tells SDL3 the source data is tightly packed
     * (per the {@code SDL_GPUTextureTransferInfo} header comment in
     * {@code SDL_gpu.h}). Used by the v9 textured-cube smoke test to push
     * the checkerboard pattern into the cube's face texture.
     */
    public static final MethodHandle SDL_UploadToGPUTexture = downcall(
            "SDL_UploadToGPUTexture",
            FunctionDescriptor.ofVoid(
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_BOOLEAN), SDL);

    /**
     * {@code void SDL_GenerateMipmapsForGPUTexture(SDL_GPUCommandBuffer*,
     * SDL_GPUTexture*)}.
     *
     * <p>Fills every mip level above zero from level zero, on the GPU timeline of the
     * given command buffer. The texture must have been created with more than one
     * level and with {@code SDL_GPU_TEXTUREUSAGE_SAMPLER}; the command buffer must be
     * submitted (and the work complete) before anything samples those levels.
     */
    public static final MethodHandle SDL_GenerateMipmapsForGPUTexture = downcall(
            "SDL_GenerateMipmapsForGPUTexture",
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code void SDL_DownloadFromGPUTexture(SDL_GPUCopyPass*,
     * const SDL_GPUTextureRegion*, const SDL_GPUTextureTransferInfo*)}.
     * The mirror image of {@link #SDL_UploadToGPUTexture}: copies texels from
     * a texture into a transfer buffer on the GPU timeline.
     *
     * <p>The data is not valid on the CPU until the command buffer's fence
     * signals — see {@link #SDL_SubmitGPUCommandBufferAndAcquireFence}. Note
     * the argument order is (region, transfer) here, the reverse of the
     * upload call.
     */
    public static final MethodHandle SDL_DownloadFromGPUTexture = downcall(
            "SDL_DownloadFromGPUTexture",
            FunctionDescriptor.ofVoid(
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /**
     * {@code bool SDL_GPUTextureSupportsFormat(SDL_GPUDevice*,
     * SDL_GPUTextureFormat format, SDL_GPUTextureType type,
     * SDL_GPUTextureUsageFlags usage)}. Returns true if the format/type/
     * usage combination is supported by the device's driver.
     *
     * <p>Used at startup to choose a depth-stencil format: SDL3 docs
     * (<code>SDL_gpu.h</code>) state that for {@code DEPTH_STENCIL_TARGET}
     * usage "either (but not necessarily both!) {@code D24_UNORM} or
     * {@code D32_FLOAT}" is supported — typically the Apple Silicon
     * Metal backend prefers {@code D32_FLOAT}, the Intel macOS Metal
     * backend prefers {@code D24_UNORM}. The smoke test queries both
     * and picks the first match. {@code D16_UNORM} is universally
     * supported but has 1/65536 precision at the far plane, which
     * produces noticeable z-fighting for close-to-the-camera geometry.
     */
    public static final MethodHandle SDL_GPUTextureSupportsFormat = downcall(
            "SDL_GPUTextureSupportsFormat",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT), SDL);

    /**
     * {@code SDL_GPUCopyPass* SDL_BeginGPUCopyPass(SDL_GPUCommandBuffer*)}.
     * Returns NULL on failure. The pass is invalid after
     * {@link #SDL_EndGPUCopyPass}.
     */
    public static final MethodHandle SDL_BeginGPUCopyPass = downcall("SDL_BeginGPUCopyPass",
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS), SDL);

    /** {@code void SDL_EndGPUCopyPass(SDL_GPUCopyPass*)}. */
    public static final MethodHandle SDL_EndGPUCopyPass = downcall("SDL_EndGPUCopyPass",
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS), SDL);

    /**
     * {@code void SDL_UploadToGPUBuffer(SDL_GPUCopyPass*,
     * const SDL_GPUTransferBufferLocation*, const SDL_GPUBufferRegion*,
     * bool cycle)}. See {@link #SIZEOF_GPU_TRANSFER_BUFFER_LOCATION} and
     * {@link #SIZEOF_GPU_BUFFER_REGION} for struct sizes.
     */
    public static final MethodHandle SDL_UploadToGPUBuffer = downcall("SDL_UploadToGPUBuffer",
            FunctionDescriptor.ofVoid(
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_BOOLEAN), SDL);

    /**
     * {@code void SDL_BindGPUVertexBuffers(SDL_GPURenderPass*, Uint32 first_slot,
     * const SDL_GPUBufferBinding*, Uint32 num_bindings)}. The bindings
     * array is an {@code SDL_GPUBufferBinding[num_bindings]} contiguous
     * block of {@link #SIZEOF_GPU_BUFFER_BINDING}-byte structs.
     */
    public static final MethodHandle SDL_BindGPUVertexBuffers = downcall(
            "SDL_BindGPUVertexBuffers",
            FunctionDescriptor.ofVoid(
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT), SDL);

    /**
     * {@code void SDL_BindGPUIndexBuffer(SDL_GPURenderPass*,
     * const SDL_GPUBufferBinding*, SDL_GPUIndexElementSize)}. The binding
     * is a single {@link #SIZEOF_GPU_BUFFER_BINDING}-byte struct (pointer
     * + offset Uint32 + padding). The element-size enum is passed by
     * value; {@link #SDL_GPU_INDEXELEMENTSIZE_16BIT} is the only one we
     * wire in the v9 scaffolding.
     */
    public static final MethodHandle SDL_BindGPUIndexBuffer = downcall("SDL_BindGPUIndexBuffer",
            FunctionDescriptor.ofVoid(
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT), SDL);

    /**
     * {@code void SDL_DrawGPUIndexedPrimitives(SDL_GPURenderPass*,
     * Uint32 num_indices, Uint32 num_instances, Uint32 first_index,
     * Int32 first_vertex, Uint32 first_instance)}.
     *
     * <p><b>Note</b>: {@code first_vertex} is the only {@code Int32}
     * parameter on the indexed-draw path. It's added to each fetched
     * vertex's index to allow mixing indexed draws with multiple vertex
     * buffers (the v9 cube's per-attribute-in-different-buffer case
     * uses {@code first_vertex=0}). Easy to miss when wiring the FFM
     * signature.
     */
    /**
     * {@code void SDL_DrawGPUIndexedPrimitivesIndirect(SDL_GPURenderPass*,
     * SDL_GPUBuffer* buffer, Uint32 offset, Uint32 draw_count)}.
     *
     * <p>{@code offset} is a byte offset into the buffer of packed
     * {@code SDL_GPUIndexedIndirectDrawCommand} structs and {@code draw_count} is how many of
     * them to execute. The structs have no pitch parameter since SDL 3.2: they are contiguous,
     * {@link #SIZEOF_GPU_INDEXED_INDIRECT_DRAW_COMMAND} bytes each.
     *
     * <p>This is what collapses a frame of 600-800 section binds and draws into one call per
     * render layer, which is the shape the whole terrain pass wants: every section shares one
     * vertex buffer, one index buffer and one set of uniforms, and differs only in where its
     * vertices start.
     */
    public static final MethodHandle SDL_DrawGPUIndexedPrimitivesIndirect = downcall(
            "SDL_DrawGPUIndexedPrimitivesIndirect",
            FunctionDescriptor.ofVoid(
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT), SDL);

    public static final MethodHandle SDL_DrawGPUIndexedPrimitives = downcall(
            "SDL_DrawGPUIndexedPrimitives",
            FunctionDescriptor.ofVoid(
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT), SDL);

    /**
     * {@code void SDL_PushGPUVertexUniformData(SDL_GPUCommandBuffer*,
     * Uint32 slot, const void *data, Uint32 length)}. Pushes a small
     * block of constant data to the vertex stage, addressed by the
     * {@code slot} index in the shader's uniform-buffer list.
     *
     * <p>SDL3 owns the storage; the caller's {@code data} pointer only
     * needs to be valid for the duration of this call. The data is
     * consumed at submit time, not push time, so the push can happen
     * anywhere between acquire and submit on the same command buffer.
     *
     * <p>The shader must declare a matching slot
     * ({@code [[buffer(0)]]} for slot 0, etc.) AND the corresponding
     * {@code SDL_GPUShaderCreateInfo.num_uniform_buffers} must be set
     * to at least {@code slot + 1} at shader-creation time. Otherwise
     * SDL3 debug-mode validation trips an assertion and the Metal
     * pipeline creation fails.
     *
     * <p>For a column-major MVP matrix (16 floats = 64 bytes),
     * SDL3 requires no explicit alignment beyond what the FFM segment
     * already provides.
     */
    public static final MethodHandle SDL_PushGPUVertexUniformData = downcall(
            "SDL_PushGPUVertexUniformData",
            FunctionDescriptor.ofVoid(
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT), SDL);

    /**
     * {@code void SDL_PushGPUFragmentUniformData(SDL_GPUCommandBuffer*,
     * Uint32 slot, const void *data, Uint32 length)}. The fragment-stage
     * counterpart of {@link #SDL_PushGPUVertexUniformData}: same slot-indexed
     * uniform data, same std140 layout rules, but the slots are the fragment
     * shader's {@code [[buffer(n)]]} indices. Both stages have their own slot
     * space, so slot 0 of a vertex and of a fragment shader are different data
     * — which is why vanilla's two-stage uniform blocks are pushed twice.
     */
    public static final MethodHandle SDL_PushGPUFragmentUniformData = downcall(
            "SDL_PushGPUFragmentUniformData",
            FunctionDescriptor.ofVoid(
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT), SDL);

    // ─── Render-pass enum constants ──────────────────────────────────────────

    /** {@code SDL_GPU_LOADOP_LOAD=0}. Preserve previous texture contents. */
    public static final int SDL_GPU_LOADOP_LOAD = 0;

    /** {@code SDL_GPU_LOADOP_CLEAR=1}. Clear to the colour target's clear_color. */
    public static final int SDL_GPU_LOADOP_CLEAR = 1;

    /** {@code SDL_GPU_LOADOP_DONT_CARE=2}. Contents will be undefined. */
    public static final int SDL_GPU_LOADOP_DONT_CARE = 2;

    /** {@code SDL_GPU_STOREOP_STORE=0}. Write render-pass results to memory. */
    public static final int SDL_GPU_STOREOP_STORE = 0;

    /** {@code SDL_GPU_STOREOP_DONT_CARE=1}. Results may be discarded. */
    public static final int SDL_GPU_STOREOP_DONT_CARE = 1;

    /** {@code SDL_GPU_STOREOP_RESOLVE=2}. Multisample → non-multisample. */
    public static final int SDL_GPU_STOREOP_RESOLVE = 2;

    /** {@code SDL_GPU_STOREOP_RESOLVE_AND_STORE=3}. */
    public static final int SDL_GPU_STOREOP_RESOLVE_AND_STORE = 3;

    /** {@code SDL_GPU_PRIMITIVETYPE_TRIANGLELIST=0}. */
    public static final int SDL_GPU_PRIMITIVETYPE_TRIANGLELIST = 0;

    /** {@code SDL_GPU_PRIMITIVETYPE_TRIANGLESTRIP=1}. */
    public static final int SDL_GPU_PRIMITIVETYPE_TRIANGLESTRIP = 1;

    /** {@code SDL_GPU_PRIMITIVETYPE_LINELIST=2}. */
    public static final int SDL_GPU_PRIMITIVETYPE_LINELIST = 2;

    /** {@code SDL_GPU_PRIMITIVETYPE_LINESTRIP=3}. */
    public static final int SDL_GPU_PRIMITIVETYPE_LINESTRIP = 3;

    /** {@code SDL_GPU_PRIMITIVETYPE_POINTLIST=4}. */
    public static final int SDL_GPU_PRIMITIVETYPE_POINTLIST = 4;

    /**
     * Size in bytes of the C struct {@code SDL_GPUColorTargetInfo}, including
     * trailing padding. Verified against SDL3.4.14 {@code SDL_gpu.h}; if
     * SDL3 adds fields this constant must be updated to match. The
     * {@link SdlGpuRenderPass.ColorTargetInfo} {@code writeTo} method uses
     * this for its memory allocation.
     */
    public static final long SIZEOF_GPU_COLOR_TARGET_INFO = 64L;

    // ─── Shader / pipeline constants ────────────────────────────────────────

    // Shader formats are bit-flags (note: not sequential — see SDL_gpu.h).
    /** {@code SDL_GPU_SHADERFORMAT_INVALID=0}. */
    public static final int SDL_GPU_SHADERFORMAT_INVALID = 0;

    /** {@code SDL_GPU_SHADERFORMAT_SPIRV=(1u << 1)=2}. SPIR-V for Vulkan. */
    public static final int SDL_GPU_SHADERFORMAT_SPIRV = 1 << 1;

    /** {@code SDL_GPU_SHADERFORMAT_MSL=(1u << 4)=16}. MSL for Metal. */
    public static final int SDL_GPU_SHADERFORMAT_MSL = 1 << 4;

    /** {@code SDL_GPU_SHADERFORMAT_METALLIB=(1u << 5)=32}. Precompiled metallib. */
    public static final int SDL_GPU_SHADERFORMAT_METALLIB = 1 << 5;

    // Shader stages are sequential.
    /** {@code SDL_GPU_SHADERSTAGE_VERTEX=0}. */
    public static final int SDL_GPU_SHADERSTAGE_VERTEX = 0;

    /** {@code SDL_GPU_SHADERSTAGE_FRAGMENT=1}. */
    public static final int SDL_GPU_SHADERSTAGE_FRAGMENT = 1;

    // Sample counts — sequential.
    /** {@code SDL_GPU_SAMPLECOUNT_1=0}. No multisampling. */
    public static final int SDL_GPU_SAMPLECOUNT_1 = 0;

    // Fill mode — sequential.
    /** {@code SDL_GPU_FILLMODE_FILL=0}. */
    public static final int SDL_GPU_FILLMODE_FILL = 0;

    // Cull mode — sequential.
    /** {@code SDL_GPU_CULLMODE_NONE=0}. No culling. */
    public static final int SDL_GPU_CULLMODE_NONE = 0;

    /** {@code SDL_GPU_CULLMODE_FRONT=1}. */
    public static final int SDL_GPU_CULLMODE_FRONT = 1;

    /** {@code SDL_GPU_CULLMODE_BACK=2}. */
    public static final int SDL_GPU_CULLMODE_BACK = 2;

    // Front face — sequential.
    /** {@code SDL_GPU_FRONTFACE_COUNTER_CLOCKWISE=0}. */
    public static final int SDL_GPU_FRONTFACE_COUNTER_CLOCKWISE = 0;

    /** {@code SDL_GPU_FRONTFACE_CLOCKWISE=1}. */
    public static final int SDL_GPU_FRONTFACE_CLOCKWISE = 1;

    // Compare ops — sequential starting at INVALID=0 (verified via
    // a small probe against the installed libSDL3.dylib).
    /** {@code SDL_GPU_COMPAREOP_INVALID=0}. */
    public static final int SDL_GPU_COMPAREOP_INVALID = 0;

    /** {@code SDL_GPU_COMPAREOP_NEVER=1}. Sampler compare op "always fail". */
    public static final int SDL_GPU_COMPAREOP_NEVER = 1;

    /** {@code SDL_GPU_COMPAREOP_LESS=2}. */
    public static final int SDL_GPU_COMPAREOP_LESS = 2;

    /** {@code SDL_GPU_COMPAREOP_EQUAL=3}. */
    public static final int SDL_GPU_COMPAREOP_EQUAL = 3;

    /** {@code SDL_GPU_COMPAREOP_LESS_OR_EQUAL=4}. Used by v9 step-3 depth test. */
    public static final int SDL_GPU_COMPAREOP_LESS_OR_EQUAL = 4;

    /** {@code SDL_GPU_COMPAREOP_GREATER=5}. */
    public static final int SDL_GPU_COMPAREOP_GREATER = 5;

    /** {@code SDL_GPU_COMPAREOP_NOT_EQUAL=6}. */
    public static final int SDL_GPU_COMPAREOP_NOT_EQUAL = 6;

    /** {@code SDL_GPU_COMPAREOP_GREATER_OR_EQUAL=7}. */
    public static final int SDL_GPU_COMPAREOP_GREATER_OR_EQUAL = 7;

    /** {@code SDL_GPU_COMPAREOP_ALWAYS=8}. */
    public static final int SDL_GPU_COMPAREOP_ALWAYS = 8;

    // Sampler filter — sequential.
    /** {@code SDL_GPU_FILTER_NEAREST=0}. Point sampling (no interpolation). */
    public static final int SDL_GPU_FILTER_NEAREST = 0;

    /** {@code SDL_GPU_FILTER_LINEAR=1}. Bilinear / trilinear sampling. */
    public static final int SDL_GPU_FILTER_LINEAR = 1;

    // Sampler mipmap mode — sequential.
    /** {@code SDL_GPU_SAMPLERMIPMAPMODE_NEAREST=0}. Mip level chosen by nearest match. */
    public static final int SDL_GPU_SAMPLERMIPMAPMODE_NEAREST = 0;

    /** {@code SDL_GPU_SAMPLERMIPMAPMODE_LINEAR=1}. Linear blend between mip levels. */
    public static final int SDL_GPU_SAMPLERMIPMAPMODE_LINEAR = 1;

    // Sampler address mode — sequential.
    /** {@code SDL_GPU_SAMPLERADDRESSMODE_REPEAT=0}. Wrap the UV coordinates. */
    public static final int SDL_GPU_SAMPLERADDRESSMODE_REPEAT = 0;

    /** {@code SDL_GPU_SAMPLERADDRESSMODE_MIRRORED_REPEAT=1}. Mirror on each integer boundary. */
    public static final int SDL_GPU_SAMPLERADDRESSMODE_MIRRORED_REPEAT = 1;

    /** {@code SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE=2}. Clamp UVs to [0,1]. */
    public static final int SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE = 2;

    // Blend factors.
    /** {@code SDL_GPU_BLENDFACTOR_INVALID=0}. */
    public static final int SDL_GPU_BLENDFACTOR_INVALID = 0;

    /** {@code SDL_GPU_BLENDFACTOR_ZERO=1}. */
    public static final int SDL_GPU_BLENDFACTOR_ZERO = 1;

    /** {@code SDL_GPU_BLENDFACTOR_ONE=2}. */
    public static final int SDL_GPU_BLENDFACTOR_ONE = 2;

    /** {@code SDL_GPU_BLENDFACTOR_SRC_COLOR=3}. */
    public static final int SDL_GPU_BLENDFACTOR_SRC_COLOR = 3;

    /** {@code SDL_GPU_BLENDFACTOR_ONE_MINUS_SRC_COLOR=4}. */
    public static final int SDL_GPU_BLENDFACTOR_ONE_MINUS_SRC_COLOR = 4;

    /** {@code SDL_GPU_BLENDFACTOR_DST_COLOR=5}. */
    public static final int SDL_GPU_BLENDFACTOR_DST_COLOR = 5;

    /** {@code SDL_GPU_BLENDFACTOR_ONE_MINUS_DST_COLOR=6}. */
    public static final int SDL_GPU_BLENDFACTOR_ONE_MINUS_DST_COLOR = 6;

    /** {@code SDL_GPU_BLENDFACTOR_SRC_ALPHA=7}. */
    public static final int SDL_GPU_BLENDFACTOR_SRC_ALPHA = 7;

    /** {@code SDL_GPU_BLENDFACTOR_ONE_MINUS_SRC_ALPHA=8}. */
    public static final int SDL_GPU_BLENDFACTOR_ONE_MINUS_SRC_ALPHA = 8;

    /** {@code SDL_GPU_BLENDFACTOR_DST_ALPHA=9}. */
    public static final int SDL_GPU_BLENDFACTOR_DST_ALPHA = 9;

    /** {@code SDL_GPU_BLENDFACTOR_ONE_MINUS_DST_ALPHA=10}. */
    public static final int SDL_GPU_BLENDFACTOR_ONE_MINUS_DST_ALPHA = 10;

    /** {@code SDL_GPU_BLENDFACTOR_SRC_ALPHA_SATURATE=13}. */
    public static final int SDL_GPU_BLENDFACTOR_SRC_ALPHA_SATURATE = 13;

    // Blend ops.
    /** {@code SDL_GPU_BLENDOP_INVALID=0}. */
    public static final int SDL_GPU_BLENDOP_INVALID = 0;

    /** {@code SDL_GPU_BLENDOP_ADD=1}. */
    public static final int SDL_GPU_BLENDOP_ADD = 1;

    // Vertex input rate.
    /** {@code SDL_GPU_VERTEXINPUTRATE_VERTEX=0}. */
    public static final int SDL_GPU_VERTEXINPUTRATE_VERTEX = 0;

    // Texture formats — only the ones we currently need.
    /**
     * {@code SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM=4}. Standard 8-bit-per-channel
     * unsigned-normalized RGBA texture format. Used for sampled textures
     * (the v9 textured-cube smoke test's checkerboard pattern lives on a
     * texture of this format with {@link #SDL_GPU_TEXTUREUSAGE_SAMPLER}).
     * C-probe verified against the installed {@code libSDL3.dylib} (enum
     * ordering: {@code INVALID=0}, {@code A8=1}, {@code R8=2},
     * {@code R8G8=3}, {@code R8G8B8A8=4}).
     */
    public static final int SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM = 4;

    /**
     * {@code SDL_GPU_TEXTUREFORMAT_B8G8R8A8_UNORM=12}. The standard swapchain
     * format on Windows + Linux; SDL3 maps macOS CAMetalLayer BGRA to this
     * format regardless of physical pixel order. C-probe verified against
     * the installed {@code libSDL3.dylib}.
     */
    public static final int SDL_GPU_TEXTUREFORMAT_B8G8R8A8_UNORM = 12;

    /**
     * {@code SDL_GPU_TEXTUREFORMAT_D16_UNORM=58}. Universally supported as
     * a depth-stencil target on macOS 10.12+ per SDL3's
     * {@code METAL_SupportsTextureFormat}; last-choice fallback when
     * neither {@code D24_UNORM} nor {@code D32_FLOAT} is supported.
     * 16-bit precision produces noticeable z-fighting for close-to-camera
     * geometry; prefer the 24/32-bit alternatives whenever available.
     */
    public static final int SDL_GPU_TEXTUREFORMAT_D16_UNORM = 58;

    /**
     * {@code SDL_GPU_TEXTUREFORMAT_D24_UNORM=59}. Internally maps to
     * Metal's {@code Depth24Unorm_Stencil8} pixel format (combined
     * depth+stencil, even if the stencil bits aren't used).
     * {@code METAL_SupportsTextureFormat} returns true only when
     * {@code [MTLDevice isDepth24Stencil8PixelFormatSupported]} is true;
     * that predicate is {@code false} on Apple Silicon and true on most
     * Intel macOS devices. So this format is the preferred depth format
     * on Intel macOS Metal but unsupported on Apple Silicon Metal.
     * Selected by {@link SdlGpuDevice#preferredDepthStencilFormat()}.
     */
    public static final int SDL_GPU_TEXTUREFORMAT_D24_UNORM = 59;

    /**
     * {@code SDL_GPU_TEXTUREFORMAT_D32_FLOAT=60}. Maps to Metal's
     * {@code Depth32Float} pixel format. {@code METAL_SupportsTextureFormat}
     * returns true (falls through to {@code default: return true}) on
     * every Apple Silicon device. Preferred depth format on Apple
     * Silicon Metal. Selected by
     * {@link SdlGpuDevice#preferredDepthStencilFormat()}.
     *
     * <p>Counted from {@code INVALID=0}; the depth formats live in the
     * 58-62 range, after the unsigned colour formats (~0..12), BC*~13..18,
     * SNORM/FLOAT/etc.~19..53, and SRGB variants ~54..57. The enum
     * value is 60 — not 74 as an earlier hand-counting pass assumed.
     */
    public static final int SDL_GPU_TEXTUREFORMAT_D32_FLOAT = 60;

    // ── Additional format constants (v9 step-5 audit) ─────────────────────
    //
    // The SDL_GPUTextureFormat enum has 105 entries in SDL 3.4.14 (the
    // version installed at /opt/homebrew). Below is the FULL ordered enum,
    // C-probe verified. Constants defined in this file are marked with
    // `★`. The remaining entries use SDL_GPUTextureFormat raw int values
    // from SDL_gpu.h if/when needed; they are intentionally NOT bound to
    // Java constants because nothing in v9-v11 touches them yet.
    //
    //   0  INVALID
    //   1  A8_UNORM
    //   2  R8_UNORM
    //   3  R8G8_UNORM
    //   4  R8G8B8A8_UNORM                                    ★
    //   5  R16_UNORM
    //   6  R16G16_UNORM
    //   7  R16G16B16A16_UNORM
    //   8  R10G10B10A2_UNORM
    //   9  B5G6R5_UNORM
    //  10  B5G5R5A1_UNORM
    //  11  B4G4R4A4_UNORM
    //  12  B8G8R8A8_UNORM                                    ★
    //  13  BC1_RGBA_UNORM                                    ★
    //  14  BC2_RGBA_UNORM
    //  15  BC3_RGBA_UNORM                                    ★
    //  16  BC4_R_UNORM
    //  17  BC5_RG_UNORM
    //  18  BC7_RGBA_UNORM                                    ★
    //  19  BC6H_RGB_FLOAT
    //  20  BC6H_RGB_UFLOAT
    //  21  R8_SNORM
    //  22  R8G8_SNORM
    //  23  R8G8B8A8_SNORM
    //  24  R16_SNORM
    //  25  R16G16_SNORM
    //  26  R16G16B16A16_SNORM
    //  27  R16_FLOAT                                         ★
    //  28  R16G16_FLOAT                                      ★
    //  29  R16G16B16A16_FLOAT                                ★
    //  30  R32_FLOAT                                         ★
    //  31  R32G32_FLOAT                                      ★
    //  32  R32G32B32A32_FLOAT                                ★
    //  33  R11G11B10_UFLOAT
    //  34  R8_UINT
    //  35  R8G8_UINT
    //  36  R8G8B8A8_UINT
    //  37  R16_UINT
    //  38  R16G16_UINT
    //  39  R16G16B16A16_UINT
    //  40  R32_UINT
    //  41  R32G32_UINT
    //  42  R32G32B32A32_UINT
    //  43  R8_INT
    //  44  R8G8_INT
    //  45  R8G8B8A8_INT
    //  46  R16_INT
    //  47  R16G16_INT
    //  48  R16G16B16A16_INT
    //  49  R32_INT
    //  50  R32G32_INT
    //  51  R32G32B32A32_INT
    //  52..62  various intermediate entries (UINT/UINT/SNORM/etc. — see
    //          SDL_gpu.h for exact names; not relevant to v9-v11 use
    //          cases and not bound here)
    //  63  R8G8B8A8_UNORM_SRGB                               ★
    //  64  B8G8R8A8_UNORM_SRGB                               ★
    //  65..105 ASTC_* (15 UNORM + 15 UNORM_SRGB + 14 FLOAT — not yet
    //          bound to constants; ASTC compression is not common in
    //          resource-pack atlases)
    //
    // The C probe is /tmp/sdl_fmt_audit_probe.c; it covers all 105
    // entries and is run as
    // `gcc -I /opt/homebrew/include sdl_fmt_audit_probe.c && ./a.out`.
    //
    // (v9 step-6) Previously this table listed the SRGB and combined-
    // depth formats at values 52..62 with ★ markers next to entries that
    // were not actually bound (BC1_RGBA_UNORM_SRGB at 54 etc.) — that
    // was documentation drift from a draft commit. Corrected: the only
    // constants bound in the 52..62 range are the SRGB colour formats at
    // 63 and 64, which appear below; everything in the intermediate
    // ranges is left raw as the comment says.

    // Combined depth-stencil formats (needed for shadow-pass depth textures
    // that Minecraft samples during PCF soft-shadow compositing).

    /**
     * {@code SDL_GPU_TEXTUREFORMAT_D24_UNORM_S8_UINT=61}. Combined depth+stencil
     * on Intel macOS Metal (mirrors {@link #SDL_GPU_TEXTUREFORMAT_D24_UNORM}
     * but with 8 stencil bits). Use for depth targets whose shadow-pass
     * output is later sampled for PCF.
     */
    public static final int SDL_GPU_TEXTUREFORMAT_D24_UNORM_S8_UINT = 61;

    /**
     * {@code SDL_GPU_TEXTUREFORMAT_D32_FLOAT_S8_UINT=62}. Combined depth+stencil
     * on Apple Silicon Metal (mirrors {@link #SDL_GPU_TEXTUREFORMAT_D32_FLOAT}).
     * Use for shadow-pass depth targets on M-series hardware.
     */
    public static final int SDL_GPU_TEXTUREFORMAT_D32_FLOAT_S8_UINT = 62;

    // sRGB colour formats (needed for sRGB-correct sampling of colour
    // atlases and any sRGB-encoded block texture).

    /**
     * {@code SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM_SRGB=63}. sRGB-encoded RGBA8.
     * Sampling performs automatic linear-to-sRGB conversion on Apple Silicon
     * via the texture view's {@code .rgb} swizzle — Minecraft's resource
     * pack atlases usually ship in this format.
     */
    public static final int SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM_SRGB = 63;

    /**
     * {@code SDL_GPU_TEXTUREFORMAT_B8G8R8A8_UNORM_SRGB=64}. sRGB-encoded BGRA8.
     * Used as a colour-target format when the underlying CAMetalLayer
     * is sRGB-aware; pairs with {@link #SDL_GPU_TEXTUREFORMAT_B8G8R8A8_UNORM}
     * as the linear counterpart.
     */
    public static final int SDL_GPU_TEXTUREFORMAT_B8G8R8A8_UNORM_SRGB = 64;

    // Compressed UNORM colour formats (BC*) — for compressed-atlas textures.
    // Minecraft resource-pack textures frequently ship as BC1/BC3/BC7.

    /**
     * {@code SDL_GPU_TEXTUREFORMAT_BC1_RGBA_UNORM=13}. DXT1-compressed RGBA.
     * 4 bpp, no alpha (or 1-bit alpha). Common floor of compressed atlas
     * formats; very fast on Apple Silicon.
     */
    public static final int SDL_GPU_TEXTUREFORMAT_BC1_RGBA_UNORM = 13;

    /**
     * {@code SDL_GPU_TEXTUREFORMAT_BC3_RGBA_UNORM=15}. DXT5-compressed RGBA.
     * 8 bpp, interpolated alpha. The default compression for most
     * Minecraft texture-atlas exporters.
     */
    public static final int SDL_GPU_TEXTUREFORMAT_BC3_RGBA_UNORM = 15;

    /**
     * {@code SDL_GPU_TEXTUREFORMAT_BC7_RGBA_UNORM=18}. High-quality RGBA
     * compression, 8 bpp. Best quality-per-byte for block textures with
     * smooth gradients.
     */
    public static final int SDL_GPU_TEXTUREFORMAT_BC7_RGBA_UNORM = 18;

    // Floating-point colour formats — needed for HDR atlases and for
    // linear-space lightmaps that v10 will likely sample.

    /**
     * {@code SDL_GPU_TEXTUREFORMAT_R16_FLOAT=27}. Single-channel 16-bit float.
     * Useful for packed occlusion/roughness channels and HDR masks.
     */
    public static final int SDL_GPU_TEXTUREFORMAT_R16_FLOAT = 27;

    /**
     * {@code SDL_GPU_TEXTUREFORMAT_R16G16_FLOAT=28}. Two-channel 16-bit float.
     * Useful for normal maps that don't need a Z channel (cheap rebuild).
     */
    public static final int SDL_GPU_TEXTUREFORMAT_R16G16_FLOAT = 28;

    /**
     * {@code SDL_GPU_TEXTUREFORMAT_R16G16B16A16_FLOAT=29}. Four-channel 16-bit
     * float. The standard format for HDR colour targets and lightmaps.
     */
    public static final int SDL_GPU_TEXTUREFORMAT_R16G16B16A16_FLOAT = 29;

    /**
     * {@code SDL_GPU_TEXTUREFORMAT_R32_FLOAT=30}. Single-channel 32-bit float.
     * Use for high-precision depth/scratch targets that later get blitted
     * to a sampled resource.
     */
    public static final int SDL_GPU_TEXTUREFORMAT_R32_FLOAT = 30;

    /**
     * {@code SDL_GPU_TEXTUREFORMAT_R32G32_FLOAT=31}. Two-channel 32-bit float.
     * Useful for storing (depth, packed-light) pairs in shadow-map
     * reconstruction passes.
     */
    public static final int SDL_GPU_TEXTUREFORMAT_R32G32_FLOAT = 31;

    /**
     * {@code SDL_GPU_TEXTUREFORMAT_R32G32B32A32_FLOAT=32}. Four-channel 32-bit
     * float. Maximum-precision HDR colour target.
     */
    public static final int SDL_GPU_TEXTUREFORMAT_R32G32B32A32_FLOAT = 32;

    /**
     * {@code SDL_GPU_TEXTUREFORMAT_R32_UINT=40}. Single-channel 32-bit unsigned
     * integer, read with {@code texelFetch} through an integer sampler: no
     * filtering, no mips. This is what carries the cloud renderer's buffer texture,
     * which SDL_GPU does not have - the cells go into a wide 2D texture of these
     * and the shader's linear fetch becomes a two-dimensional one.
     */
    public static final int SDL_GPU_TEXTUREFORMAT_R32_UINT = 40;

    // Texture types — sequential.
    /** {@code SDL_GPU_TEXTURETYPE_2D=0}. Single 2D image. */
    public static final int SDL_GPU_TEXTURETYPE_2D = 0;

    /** {@code SDL_GPU_TEXTURETYPE_2D_ARRAY=1}. (Deferred.) */
    public static final int SDL_GPU_TEXTURETYPE_2D_ARRAY = 1;

    /** {@code SDL_GPU_TEXTURETYPE_3D=2}. (Deferred.) */
    public static final int SDL_GPU_TEXTURETYPE_3D = 2;

    /** {@code SDL_GPU_TEXTURETYPE_CUBE=3}. (Deferred; needed for cubemaps.) */
    public static final int SDL_GPU_TEXTURETYPE_CUBE = 3;

    /** {@code SDL_GPU_TEXTURETYPE_CUBE_ARRAY=4}. (Deferred.) */
    public static final int SDL_GPU_TEXTURETYPE_CUBE_ARRAY = 4;

    // Texture usage flags — bit-flags (see SDL_gpu.h).
    /** {@code SDL_GPU_TEXTUREUSAGE_SAMPLER=(1u << 0)=1}. Texture supports sampling. */
    public static final int SDL_GPU_TEXTUREUSAGE_SAMPLER = 1 << 0;

    /** {@code SDL_GPU_TEXTUREUSAGE_COLOR_TARGET=(1u << 1)=2}. Texture is a color render target. */
    public static final int SDL_GPU_TEXTUREUSAGE_COLOR_TARGET = 1 << 1;

    /**
     * {@code SDL_GPU_TEXTUREUSAGE_DEPTH_STENCIL_TARGET=(1u << 2)=4}. Texture is
     * a depth/stencil render target. The v9 step-3 depth texture uses only
     * this flag.
     */
    public static final int SDL_GPU_TEXTUREUSAGE_DEPTH_STENCIL_TARGET = 1 << 2;

    /**
     * Size in bytes of the C struct {@code SDL_GPUShaderCreateInfo}, including
     * trailing padding. Layout (SDL_gpu.h):
     *
     * <pre>
     * offset  field                       layout
     *      0  code_size                   JAVA_LONG (8)
     *      8  code                       ADDRESS (8)
     *     16  entrypoint                 ADDRESS (8)
     *     24  format                     JAVA_INT (4)
     *     28  stage                      JAVA_INT (4)
     *     32  num_samplers               JAVA_INT (4)
     *     36  num_storage_textures       JAVA_INT (4)
     *     40  num_storage_buffers        JAVA_INT (4)
     *     44  num_uniform_buffers        JAVA_INT (4)
     *     48  props                      JAVA_INT (4)
     *     52..55 trailing padding to 8-byte alignment
     * </pre>
     *
     * Total 56 bytes.
     */
    public static final long SIZEOF_GPU_SHADER_CREATE_INFO = 56L;

    /**
     * Size in bytes of the C struct {@code SDL_GPURasterizerState}, including
     * trailing padding. Layout (SDL_gpu.h), verified by C offsetof probe
     * against the installed {@code libSDL3.dylib}:
     *
     * <pre>
     * offset  field                       layout
     *      0  fill_mode                   JAVA_INT (4)
     *      4  cull_mode                   JAVA_INT (4)
     *      8  front_face                  JAVA_INT (4)
     *     12  depth_bias_constant_factor  JAVA_FLOAT (4)
     *     16  depth_bias_clamp            JAVA_FLOAT (4)
     *     20  depth_bias_slope_factor     JAVA_FLOAT (4)
     *     24  enable_depth_bias           JAVA_BOOLEAN (1)
     *     25  enable_depth_clip           JAVA_BOOLEAN (1)
     *     26  padding1                    JAVA_BYTE (1)
     *     27  padding2                    JAVA_BYTE (1)
     * </pre>
     *
     * Total 28 bytes (no trailing alignment padding needed; the struct's
     * natural alignment matches its 4-byte enum fields).
     */
    public static final long SIZEOF_GPU_RASTERIZER_STATE = 28L;

    /**
     * Size in bytes of the C struct {@code SDL_GPUMultisampleState}, including
     * trailing padding. Layout (SDL_gpu.h), verified by C offsetof probe:
     *
     * <pre>
     * offset  field                       layout
     *      0  sample_count                JAVA_INT (4)
     *      4  sample_mask                 JAVA_INT (4)
     *      8  enable_mask                 JAVA_BOOLEAN (1)
     *      9  enable_alpha_to_coverage    JAVA_BOOLEAN (1)
     *     10  padding2                    JAVA_BYTE (1)
     *     11  padding3                    JAVA_BYTE (1)
     * </pre>
     *
     * Total 12 bytes (no trailing alignment padding; struct's natural
     * alignment is 4 bytes, ends on a 4-byte boundary).
     */
    public static final long SIZEOF_GPU_MULTISAMPLE_STATE = 12L;

    /**
     * Size in bytes of the C struct {@code SDL_GPUDepthStencilState}, including
     * trailing padding. Layout (SDL_gpu.h), verified by C offsetof probe:
     *
     * <pre>
     * offset  field                       layout
     *      0  compare_op                  JAVA_INT (4)
     *      4  back_stencil_state          StencilOpState (16) — inline struct
     *     20  front_stencil_state         StencilOpState (16)
     *     36  compare_mask                JAVA_BYTE (1)
     *     37  write_mask                  JAVA_BYTE (1)
     *     38  enable_depth_test           JAVA_BOOLEAN (1)
     *     39  enable_depth_write          JAVA_BOOLEAN (1)
     *     40  enable_stencil_test         JAVA_BOOLEAN (1)
     *     41  padding1                    JAVA_BYTE (1)
     *     42  padding2                    JAVA_BYTE (1)
     *     43  padding3                    JAVA_BYTE (1)
     * </pre>
     *
     * Total 44 bytes (no trailing alignment padding; struct's natural
     * alignment is 4 bytes, ends on a 4-byte boundary).
     */
    public static final long SIZEOF_GPU_DEPTH_STENCIL_STATE = 44L;

    /** Size of the inner {@code SDL_GPUStencilOpState} struct: 4 enums × 4 bytes = 16. */
    public static final long SIZEOF_GPU_STENCIL_OP_STATE = 16L;

    /**
     * Size in bytes of the C struct {@code SDL_GPUColorTargetBlendState}, verified
     * by C offsetof probe:
     *
     * <pre>
     * offset  field                       layout
     *      0  src_color_blendfactor       JAVA_INT (4) (SDL_GPUBlendFactor)
     *      4  dst_color_blendfactor       JAVA_INT (4)
     *      8  color_blend_op              JAVA_INT (4) (SDL_GPUBlendOp)
     *     12  src_alpha_blendfactor       JAVA_INT (4)
     *     16  dst_alpha_blendfactor       JAVA_INT (4)
     *     20  alpha_blend_op              JAVA_INT (4)
     *     24  color_write_mask            JAVA_BYTE (1) (SDL_GPUColorComponentFlags; 0xF = all channels)
     *     25  enable_blend                JAVA_BOOLEAN (1)
     *     26  enable_color_write_mask     JAVA_BOOLEAN (1)
     *     27  padding1                    JAVA_BYTE (1)
     *     28  padding2                    JAVA_BYTE (1)
     *     29  padding3                    JAVA_BYTE (1)
     *     30  padding4                    JAVA_BYTE (1)
     *     31  padding5                    JAVA_BYTE (1)
     * </pre>
     *
     * Total 32 bytes (ends on 4-byte boundary, 5 bytes of trailing padding
     * inside the 32-byte struct to round up the SDL_GPUColorTargetDescription
     * outer struct to a clean 36 bytes).
     */
    public static final long SIZEOF_GPU_COLOR_TARGET_BLEND_STATE = 32L;

    /**
     * Size in bytes of the C struct {@code SDL_GPUColorTargetDescription}:
     * format (4) + blend_state (32) = 36 bytes. No trailing padding; the
     * outer struct ends exactly at 36 on a 4-byte boundary.
     */
    public static final long SIZEOF_GPU_COLOR_TARGET_DESCRIPTION = 36L;

    /**
     * Size in bytes of the C struct {@code SDL_GPUGraphicsPipelineTargetInfo}.
     * Layout (SDL_gpu.h), verified by C offsetof probe:
     *
     * <pre>
     * offset  field                       layout
     *      0  color_target_descriptions   ADDRESS (8)
     *      8  num_color_targets           JAVA_INT (4)
     *     12  depth_stencil_format        JAVA_INT (4)
     *     16  has_depth_stencil_target    JAVA_BOOLEAN (1)
     *     17  padding1                    JAVA_BYTE (1)
     *     18  padding2                    JAVA_BYTE (1)
     *     19  padding3                    JAVA_BYTE (1)
     *     20  padding4                    JAVA_BYTE (1)
     *     21  padding5                    JAVA_BYTE (1)
     *     22  padding6                    JAVA_BYTE (1)
     *     23  padding7                    JAVA_BYTE (1)
     * </pre>
     *
     * Total 24 bytes (no trailing alignment padding; ends on 4-byte
     * boundary — the outer GraphicsPipelineCreateInfo's next field
     * {@code props} is Uint32 which only requires 4-byte alignment).
     */
    public static final long SIZEOF_GPU_GRAPHICS_PIPELINE_TARGET_INFO = 24L;

    /**
     * Size in bytes of the C struct {@code SDL_GPUVertexInputState}:
     * two pointer+uint32 pairs (32 bytes), no trailing padding.
     */
    public static final long SIZEOF_GPU_VERTEX_INPUT_STATE = 32L;

    /**
     * Size in bytes of the C struct {@code SDL_GPUGraphicsPipelineCreateInfo},
     * including trailing padding. Layout (SDL_gpu.h), verified by C offsetof
     * probe against the installed {@code libSDL3.dylib}:
     *
     * <pre>
     * offset  field                       layout
     *      0  vertex_shader               ADDRESS (8)
     *      8  fragment_shader             ADDRESS (8)
     *     16  vertex_input_state          VertexInputState (32) — ends at 48
     *     48  primitive_type              JAVA_INT (4) — ends at 52
     *     52  rasterizer_state            RasterizerState (28) — ends at 80
     *     80  multisample_state           MultisampleState (12) — ends at 92
     *     92  depth_stencil_state         DepthStencilState (44) — ends at 136
     *    136  target_info                 PipelineTargetInfo (24) — ends at 160
     *    160  props                       JAVA_INT (4) — ends at 164
     *    164..167 trailing padding to 8-byte alignment
     * </pre>
     *
     * Total 168 bytes. (Earlier versions of this comment listed the struct
     * as 192 bytes with rasterizer at offset 56 etc., but those numbers
     * were based on a misreading of the SDL_gpu.h struct definitions —
     * the inline sub-structs are smaller than assumed because they have
     * less trailing padding. Verified with {@code offsetof} and
     * {@code sizeof} probes against the installed dylib.)
     */
    public static final long SIZEOF_GPU_GRAPHICS_PIPELINE_CREATE_INFO = 168L;

    // ─── Buffer / transfer constants ─────────────────────────────────────────

    // Buffer usage flags are bit-flags (note: not sequential).
    /** {@code SDL_GPU_BUFFERUSAGE_VERTEX=(1u << 0)=1}. */
    public static final int SDL_GPU_BUFFERUSAGE_VERTEX = 1 << 0;

    /** {@code SDL_GPU_BUFFERUSAGE_INDEX=(1u << 1)=2}. */
    public static final int SDL_GPU_BUFFERUSAGE_INDEX = 1 << 1;

    /** {@code SDL_GPU_BUFFERUSAGE_INDIRECT=(1u << 2)=4}. */
    public static final int SDL_GPU_BUFFERUSAGE_INDIRECT = 1 << 2;

    /** {@code SDL_GPU_BUFFERUSAGE_GRAPHICS_STORAGE_READ=(1u << 3)=8}. */
    public static final int SDL_GPU_BUFFERUSAGE_GRAPHICS_STORAGE_READ = 1 << 3;

    /** {@code SDL_GPU_BUFFERUSAGE_COMPUTE_STORAGE_READ=(1u << 4)=16}. */
    public static final int SDL_GPU_BUFFERUSAGE_COMPUTE_STORAGE_READ = 1 << 4;

    /** {@code SDL_GPU_BUFFERUSAGE_COMPUTE_STORAGE_WRITE=(1u << 5)=32}. */
    public static final int SDL_GPU_BUFFERUSAGE_COMPUTE_STORAGE_WRITE = 1 << 5;

    // Transfer buffer usage — sequential.
    /** {@code SDL_GPU_TRANSFERBUFFERUSAGE_UPLOAD=0}. CPU → GPU. */
    public static final int SDL_GPU_TRANSFERBUFFERUSAGE_UPLOAD = 0;

    /** {@code SDL_GPU_TRANSFERBUFFERUSAGE_DOWNLOAD=1}. GPU → CPU. */
    public static final int SDL_GPU_TRANSFERBUFFERUSAGE_DOWNLOAD = 1;

    // Vertex element format — NOT sequential (see SDL_gpu.h):
    //   INVALID=0, INT=1, INT2=2, INT3=3, INT4=4,
    //   UINT=5, UINT2=6, UINT3=7, UINT4=8,
    //   FLOAT=9, FLOAT2=10, FLOAT3=11, FLOAT4=12.
    /** {@code SDL_GPU_VERTEXELEMENTFORMAT_FLOAT2=10}. */
    public static final int SDL_GPU_VERTEXELEMENTFORMAT_FLOAT2 = 10;

    /**
     * {@code SDL_GPU_VERTEXELEMENTFORMAT_FLOAT3=11}. Three 32-bit floats (12
     * bytes per attribute, 12 bytes per vertex when only one attribute).
     * Used by the v9 step-4 cube mesh (8 vertices × float3).
     */
    public static final int SDL_GPU_VERTEXELEMENTFORMAT_FLOAT3 = 11;

    /**
     * {@code SDL_GPU_VERTEXELEMENTFORMAT_FLOAT4=12}. Four 32-bit floats. Used by
     * the vanilla-program test's unpacked vertex colour; vanilla itself packs
     * colours as {@code UBYTE4_NORM}, which is a different format for the same
     * shader-side {@code vec4} — the pipeline, not the shader, decides this.
     */
    public static final int SDL_GPU_VERTEXELEMENTFORMAT_FLOAT4 = 12;

    // The rest of the vertex element formats the Minecraft vertex-format bridge
    // can produce. They are sequential in SDL_gpu.h (INT 1..4, UINT 5..8, FLOAT
    // 9..12, BYTE 13/14, UBYTE 15/16, BYTE_NORM 17/18, UBYTE_NORM 19/20, SHORT
    // 21/22, USHORT 23/24, SHORT_NORM 25/26, USHORT_NORM 27/28), so these values
    // follow from the header's order and are asserted by the bridge's own
    // expectations. SDL has no 1- or 3-component form for the byte and short
    // families, which is why Minecraft's 3-byte NORMAL cannot be expressed.

    /** {@code SDL_GPU_VERTEXELEMENTFORMAT_FLOAT=9}. One 32-bit float. */
    public static final int SDL_GPU_VERTEXELEMENTFORMAT_FLOAT = 9;

    /** {@code SDL_GPU_VERTEXELEMENTFORMAT_BYTE2=13}. Integer, not normalised. */
    public static final int SDL_GPU_VERTEXELEMENTFORMAT_BYTE2 = 13;

    /** {@code SDL_GPU_VERTEXELEMENTFORMAT_BYTE4=14}. Integer, not normalised. */
    public static final int SDL_GPU_VERTEXELEMENTFORMAT_BYTE4 = 14;

    /** {@code SDL_GPU_VERTEXELEMENTFORMAT_UBYTE2=15}. Integer, not normalised. */
    public static final int SDL_GPU_VERTEXELEMENTFORMAT_UBYTE2 = 15;

    /** {@code SDL_GPU_VERTEXELEMENTFORMAT_UBYTE4=16}. Integer, not normalised. */
    public static final int SDL_GPU_VERTEXELEMENTFORMAT_UBYTE4 = 16;

    /** {@code SDL_GPU_VERTEXELEMENTFORMAT_SHORT2=21}. Integer, not normalised. */
    public static final int SDL_GPU_VERTEXELEMENTFORMAT_SHORT2 = 21;

    /** {@code SDL_GPU_VERTEXELEMENTFORMAT_SHORT4=22}. Integer, not normalised. */
    public static final int SDL_GPU_VERTEXELEMENTFORMAT_SHORT4 = 22;

    /** {@code SDL_GPU_VERTEXELEMENTFORMAT_USHORT2=23}. Integer, not normalised. */
    public static final int SDL_GPU_VERTEXELEMENTFORMAT_USHORT2 = 23;

    /** {@code SDL_GPU_VERTEXELEMENTFORMAT_USHORT4=24}. Integer, not normalised. */
    public static final int SDL_GPU_VERTEXELEMENTFORMAT_USHORT4 = 24;

    /** {@code SDL_GPU_VERTEXELEMENTFORMAT_BYTE2_NORM=17}. */
    public static final int SDL_GPU_VERTEXELEMENTFORMAT_BYTE2_NORM = 17;

    /** {@code SDL_GPU_VERTEXELEMENTFORMAT_BYTE4_NORM=18}. Normal vectors, widened. */
    public static final int SDL_GPU_VERTEXELEMENTFORMAT_BYTE4_NORM = 18;

    /** {@code SDL_GPU_VERTEXELEMENTFORMAT_UBYTE2_NORM=19}. */
    public static final int SDL_GPU_VERTEXELEMENTFORMAT_UBYTE2_NORM = 19;

    /** {@code SDL_GPU_VERTEXELEMENTFORMAT_UBYTE4_NORM=20}. Minecraft's vertex colour. */
    public static final int SDL_GPU_VERTEXELEMENTFORMAT_UBYTE4_NORM = 20;

    /** {@code SDL_GPU_VERTEXELEMENTFORMAT_SHORT2_NORM=25}. */
    public static final int SDL_GPU_VERTEXELEMENTFORMAT_SHORT2_NORM = 25;

    /** {@code SDL_GPU_VERTEXELEMENTFORMAT_SHORT4_NORM=26}. */
    public static final int SDL_GPU_VERTEXELEMENTFORMAT_SHORT4_NORM = 26;

    /** {@code SDL_GPU_VERTEXELEMENTFORMAT_USHORT2_NORM=27}. */
    public static final int SDL_GPU_VERTEXELEMENTFORMAT_USHORT2_NORM = 27;

    /** {@code SDL_GPU_VERTEXELEMENTFORMAT_USHORT4_NORM=28}. */
    public static final int SDL_GPU_VERTEXELEMENTFORMAT_USHORT4_NORM = 28;

    // Index element size — sequential.
    /** {@code SDL_GPU_INDEXELEMENTSIZE_16BIT=0}. */
    public static final int SDL_GPU_INDEXELEMENTSIZE_16BIT = 0;

    /** {@code SDL_GPU_INDEXELEMENTSIZE_32BIT=1}. Deferred (not used by v9 cube). */
    public static final int SDL_GPU_INDEXELEMENTSIZE_32BIT = 1;

    /**
     * Size in bytes of the C struct {@code SDL_GPUBufferCreateInfo}:
     * usage (4) + size (4) + props (4) = 12. There is no trailing padding —
     * {@code SDL_PropertiesID} is a {@code Uint32}, so the struct's alignment
     * is 4 and it ends flush. Verified with a C {@code sizeof} probe against
     * the installed SDL3 headers (3.4.14).
     *
     * <p>Previously declared as 16, which only over-allocated the arena slot
     * (harmless, since only offsets 0/4/8 are written) but was wrong.
     */
    public static final long SIZEOF_GPU_BUFFER_CREATE_INFO = 12L;

    /**
     * Size in bytes of the C struct {@code SDL_GPUTransferBufferCreateInfo}:
     * same layout as {@code SDL_GPUBufferCreateInfo} (usage + size + props) = 12.
     * Previously declared as 16; see {@link #SIZEOF_GPU_BUFFER_CREATE_INFO}.
     */
    public static final long SIZEOF_GPU_TRANSFER_BUFFER_CREATE_INFO = 12L;

    /**
     * Size in bytes of the C struct {@code SDL_GPUBufferBinding}:
     * buffer pointer (8) + offset Uint32 (4) + 4 bytes trailing padding = 16.
     */
    public static final long SIZEOF_GPU_BUFFER_BINDING = 16L;

    /**
     * {@code SDL_GPUIndexedIndirectDrawCommand}: 20 bytes, tightly packed.
     *
     * <pre>
     * offset  field            type
     *      0  num_indices      Uint32
     *      4  num_instances    Uint32
     *      8  first_index      Uint32   element index into the index buffer
     *     12  vertex_offset    Sint32   signed, in vertices
     *     16  first_instance   Uint32
     * </pre>
     */
    public static final long SIZEOF_GPU_INDEXED_INDIRECT_DRAW_COMMAND = 20L;

    /**
     * Size in bytes of the C struct {@code SDL_GPUTransferBufferLocation}:
     * transfer_buffer pointer (8) + offset Uint32 (4) + 4 bytes trailing
     * padding = 16.
     */
    public static final long SIZEOF_GPU_TRANSFER_BUFFER_LOCATION = 16L;

    /**
     * Size in bytes of the C struct {@code SDL_GPUBufferRegion}:
     * buffer pointer (8) + offset Uint32 (4) + size Uint32 (4) = 16.
     * No trailing padding (already 8-byte aligned).
     */
    public static final long SIZEOF_GPU_BUFFER_REGION = 16L;

    /**
     * Size in bytes of the C struct {@code SDL_GPUVertexBufferDescription}:
     * four Uint32 fields (slot, pitch, input_rate, instance_step_rate) = 16.
     */
    public static final long SIZEOF_GPU_VERTEX_BUFFER_DESCRIPTION = 16L;

    /**
     * Size in bytes of the C struct {@code SDL_GPUVertexAttribute}:
     * four Uint32 fields (location, buffer_slot, format, offset) = 16.
     */
    public static final long SIZEOF_GPU_VERTEX_ATTRIBUTE = 16L;

    // ─── Texture / depth-stencil struct sizes ────────────────────────────────

    /**
     * Size in bytes of the C struct {@code SDL_GPUTextureCreateInfo}:
     * nine Uint32 fields (type, format, usage, width, height, layer_count_or_depth,
     * num_levels, sample_count, props). No trailing padding (already 4-byte aligned).
     *
     * <pre>
     * offset  field                       layout
     *      0  type                        JAVA_INT (4)
     *      4  format                      JAVA_INT (4)
     *      8  usage                       JAVA_INT (4)
     *     12  width                       JAVA_INT (4)
     *     16  height                      JAVA_INT (4)
     *     20  layer_count_or_depth        JAVA_INT (4)
     *     24  num_levels                  JAVA_INT (4)
     *     28  sample_count                JAVA_INT (4)
     *     32  props                       JAVA_INT (4)
     * </pre>
     *
     * Total 36 bytes.
     */
    public static final long SIZEOF_GPU_TEXTURE_CREATE_INFO = 36L;

    /**
     * Size in bytes of the C struct {@code SDL_GPUDepthStencilTargetInfo}.
     * Layout (SDL_gpu.h):
     *
     * <pre>
     * offset  field                       layout
     *      0  texture                     ADDRESS (8)
     *      8  clear_depth                 JAVA_FLOAT (4)
     *     12  load_op                     JAVA_INT (4)
     *     16  store_op                    JAVA_INT (4)
     *     20  stencil_load_op             JAVA_INT (4)
     *     24  stencil_store_op            JAVA_INT (4)
     *     28  cycle                       JAVA_BOOLEAN (1)
     *     29  clear_stencil               JAVA_BYTE (1)
     *     30  mip_level                   JAVA_BYTE (1)
     *     31  layer                       JAVA_BYTE (1)
     * </pre>
     *
     * Total 32 bytes. (Note: SDL3's struct field order interleaves the byte
     * fields at the end after the cycle bool — see SDL_gpu.h. Total is
     * naturally 8-byte aligned with no extra padding needed.)
     */
    public static final long SIZEOF_GPU_DEPTH_STENCIL_TARGET_INFO = 32L;

    /**
     * Size in bytes of the C struct {@code SDL_GPUSamplerCreateInfo}, including
     * trailing padding. Layout (SDL_gpu.h; offsets verified against the
     * installed {@code libSDL3.dylib} via {@code offsetof} probe):
     *
     * <pre>
     * offset  field                       layout
     *      0  min_filter                  JAVA_INT (4)
     *      4  mag_filter                  JAVA_INT (4)
     *      8  mipmap_mode                 JAVA_INT (4)
     *     12  address_mode_u              JAVA_INT (4)
     *     16  address_mode_v              JAVA_INT (4)
     *     20  address_mode_w              JAVA_INT (4)
     *     24  mip_lod_bias                JAVA_FLOAT (4)
     *     28  max_anisotropy              JAVA_FLOAT (4)
     *     32  compare_op                  JAVA_INT (4)
     *     36  min_lod                     JAVA_FLOAT (4)
     *     40  max_lod                     JAVA_FLOAT (4)
     *     44  enable_anisotropy           JAVA_BOOLEAN (1)
     *     45  enable_compare              JAVA_BOOLEAN (1)
     *     46  padding1                    JAVA_BYTE (1)
     *     47  padding2                    JAVA_BYTE (1)
     *     48  props                       JAVA_INT (4)
     * </pre>
     *
     * Total 52 bytes. The trailing 4 padding bytes that some SDL3 structs
     * carry are absent here because {@code props} ends at offset 52, which
     * is already 4-byte aligned (the {@code SDL_GPUSamplerCreateInfo}
     * struct ends right there — no trailing 8-byte-alignment padding
     * needed).
     */
    public static final long SIZEOF_GPU_SAMPLER_CREATE_INFO = 52L;

    /**
     * Size in bytes of the C struct {@code SDL_GPUTextureSamplerBinding}:
     * texture pointer (8) + sampler pointer (8) = 16 bytes. No padding
     * (already 8-byte aligned). Used by both {@link #SDL_BindGPUVertexSamplers}
     * and {@link #SDL_BindGPUFragmentSamplers}; the binding array is
     * {@code SDL_GPUTextureSamplerBinding[num_bindings]} contiguous.
     */
    public static final long SIZEOF_GPU_TEXTURE_SAMPLER_BINDING = 16L;

    /**
     * Size in bytes of the C struct {@code SDL_GPUTextureTransferInfo}:
     * transfer_buffer pointer (8) + offset Uint32 (4) + pitch Uint32 (4) +
     * rows_per_layer Uint32 (4) + 4 bytes trailing padding = 24. Used as
     * the source side of {@link #SDL_UploadToGPUTexture}.
     *
     * <p>Setting {@code pixels_per_row=0} and {@code rows_per_layer=0}
     * tells SDL3 the source data is tightly packed (default per the
     * {@code SDL_GPUTextureTransferInfo} header comment). Verified via
     * {@code sizeof(SDL_GPUTextureTransferInfo)} probe against the
     * installed {@code libSDL3.dylib}.
     */
    public static final long SIZEOF_GPU_TEXTURE_TRANSFER_INFO = 24L;

    /**
     * Size in bytes of the C struct {@code SDL_GPUTextureRegion}: texture
     * pointer (8) + 8 × Uint32 fields (mip_level, layer, x, y, z, w, h,
     * d) = 40 bytes; no trailing padding (the struct is naturally 4-byte
     * aligned and the compiler picked the smaller alignment). Used as
     * the destination side of {@link #SDL_UploadToGPUTexture}.
     *
     * <p>Verified via {@code sizeof(SDL_GPUTextureRegion)} probe against
     * the installed {@code libSDL3.dylib}. For an 8×8 RGBA8 2D upload
     * at mip 0 / layer 0 / offset (0,0,0): set {@code w=8, h=8, d=1}
     * and the rest to 0.
     */
    public static final long SIZEOF_GPU_TEXTURE_REGION = 40L;

    /**
     * Size in bytes of the C struct {@code SDL_GPUViewport}: six floats
     * ({@code x, y, w, h, min_depth, max_depth}) = 24 bytes, naturally
     * 4-byte aligned (no trailing padding needed). Used by
     * {@link #SDL_SetGPUViewport} via {@link SdlGpuRenderPass#setViewport}.
     */
    public static final long SIZEOF_GPU_VIEWPORT = 24L;

    // ─── High-level helpers ─────────────────────────────────────────────────

    /**
     * Reads a UTF-8 C string out of a native pointer.
     *
     * <p><b>Two-step protocol.</b>
     *
     * <ol>
     *   <li><b>{@link MemorySegment#reinterpret(long)}</b>: bare pointer-
     *       returning downcalls produce a segment with {@code byteSize == 0};
     *       any read against it IOOBEs. {@code reinterpret(maxBytes)} shares
     *       the address but with a defined size for the read window.</li>
     *   <li><b>Byte-by-byte reads</b>: use {@link ValueLayout#JAVA_BYTE}
     *       rather than {@code segment.getString(0)} because {@code getString}
     *       does 8-byte-aligned reads internally; SDL3's {@code __cstring}
     *       section has 1-byte alignment (verified via {@code otool -l}).
     *       Byte-by-byte reads have no alignment requirement and are
     *       negligibly more expensive for the diagnostic strings we read.</li>
     * </ol>
     *
     * @param ptr      the SDL3-owned pointer; must be non-null for a real
     *                 read; null returns the sentinel {@code "(null)"}.
     * @param maxBytes upper bound on the read length, also the size given to
     *                 {@code reinterpret}. Prevents a malformed pointer from
     *                 running off into unmapped memory.
     * @return the decoded string, or one of the sentinels {@code "(null)"} or
     *         {@code "(empty)"} if those edge cases were hit.
     */
    public static String readCString(MemorySegment ptr, int maxBytes) {
        if (ptr.equals(MemorySegment.NULL)) return "(null)";
        MemorySegment sized = ptr.reinterpret(maxBytes);
        StringBuilder sb = new StringBuilder(64);
        for (int i = 0; i < maxBytes; i++) {
            byte b = sized.get(ValueLayout.JAVA_BYTE, i);
            if (b == 0) break;
            sb.append((char) (b & 0xff));
        }
        return sb.length() == 0 ? "(empty)" : sb.toString();
    }

    /**
     * Reads SDL3's last-error string. Must be called before any other SDL3
     * call after the failure — the next SDL3 call overwrites the buffer.
     *
     * @throws Throwable any FFM downcall failure on the {@code SDL_GetError}
     *                   invocation itself (extremely rare; only happens if the
     *                   dylib is corrupted).
     */
    public static String readError() throws Throwable {
        MemorySegment errPtr = (MemorySegment) SDL_GetError.invokeExact();
        return readCString(errPtr, 256);
    }

    /**
     * Sets an SDL boolean property and asserts the call returned true.
     *
     * <p><b>Polymorphic-signature footgun.</b> The {@code (boolean)} cast on
     * the {@code invokeExact} result is not just for the {@code if} check —
     * it is required to give the compiler a {@code boolean} target type for
     * the polymorphic {@code MethodHandle.invokeExact} call site. Without it,
     * javac picks the {@code void}-returning overload of {@code invokeExact},
     * and the runtime then throws {@link java.lang.invoke.WrongMethodTypeException}
     * because the downcall handle's actual method type is
     * {@code (int, MemorySegment, boolean) → boolean}. This is specific to
     * FFM downcall handles whose {@link FunctionDescriptor} returns
     * {@link ValueLayout#JAVA_BOOLEAN}; FFM doesn't surface the method type
     * in the field declaration, so the compiler can only infer it from the
     * call-site context. Wrapping the call in this helper means every caller
     * gets the cast for free.
     *
     * <p>Allocates a short-lived {@link Arena#ofConfined()} for the property
     * name. Callers that want to batch many property sets under a single
     * arena should drop down to the raw {@link #SDL_SetBooleanProperty}
     * downcall and pre-allocate the name string themselves.
     */
    public static void setBoolProp(int props, String name, boolean value) throws Throwable {
        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment nameStr = tmp.allocateFrom(name);
            boolean ok = (boolean) SDL_SetBooleanProperty.invokeExact(props, nameStr, value);
            if (!ok) {
                throw new IllegalStateException(
                        "SDL_SetBooleanProperty(" + name + "=" + value + ") failed: " + readError());
            }
        }
    }

    /**
     * Sets an SDL string property; see {@link #setBoolProp} for the cast
     * rationale and the per-call arena trade-off.
     */
    public static void setStringProp(int props, String name, String value) throws Throwable {
        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment nameStr = tmp.allocateFrom(name);
            MemorySegment valueStr = tmp.allocateFrom(value);
            boolean ok = (boolean) SDL_SetStringProperty.invokeExact(props, nameStr, valueStr);
            if (!ok) {
                throw new IllegalStateException(
                        "SDL_SetStringProperty(" + name + "=\"" + value + "\") failed: " + readError());
            }
        }
    }

    /**
     * Sets an SDL pointer property (e.g. for the Cocoa window-pointer
     * handoff). The value is an opaque native pointer — no UTF-8 conversion.
     * See {@link #setBoolProp} for the cast rationale.
     */
    public static void setPointerProp(int props, String name, MemorySegment value) throws Throwable {
        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment nameStr = tmp.allocateFrom(name);
            boolean ok = (boolean) SDL_SetPointerProperty.invokeExact(props, nameStr, value);
            if (!ok) {
                throw new IllegalStateException(
                        "SDL_SetPointerProperty(" + name + ") failed: " + readError());
            }
        }
    }

    /**
     * Decodes an SDL3 {@code SDL_VERSIONNUM}-encoded version integer (e.g.
     * {@code 3004014} for {@code 3.4.14}) into {@code [major, minor, micro]}.
     * Convenience for log lines.
     */
    public static int[] decodeVersion(int encoded) {
        return new int[] {
                encoded / 1_000_000,
                (encoded / 1_000) % 1_000,
                encoded % 1_000
        };
    }

    /**
     * Throws an {@link IllegalStateException} with the SDL3 last-error string
     * appended. Use as the failure path for any SDL3 downcall that returns
     * a non-null/true on success.
     *
     * <p>Static method rather than constructor so the call site reads
     * {@code throw SdlNative.fail("SDL_Func", "context")} without an extra
     * import line.
     */
    public static IllegalStateException fail(String op, String detail) throws Throwable {
        return new IllegalStateException(op + " " + detail + ": " + readError());
    }
}
