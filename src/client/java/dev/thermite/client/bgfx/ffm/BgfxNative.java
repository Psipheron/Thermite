package dev.thermite.client.bgfx.ffm;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;

/**
 * Direct bindings to bgfx via {@code java.lang.foreign}.
 *
 * <h2>Why not lwjgl-bgfx</h2>
 *
 * <p>The LWJGL bgfx binding is unusable here in both directions:
 *
 * <ul>
 *   <li>3.3.x bindings pair with natives that <b>deadlock</b> in
 *       {@code bgfx_init} on macOS 27 — they park forever in
 *       {@code _dispatch_semaphore_wait_slow} inside libbgfx, for Metal and Vulkan
 *       alike. Only the Aug 2026 build initialises.</li>
 *   <li>3.4.x bindings pair with a working native but call JNI helpers added in
 *       LWJGL 3.4 ({@code JNI.invokeCSSCCV}). Minecraft pins LWJGL 3.3.3, giving a
 *       {@code NoSuchMethodError} at the first {@code bgfx_set_view_rect}. Mixing
 *       3.4 Java with 3.3 natives trips LWJGL's version guard, and every 3.3.x
 *       binding lacks {@code bgfx_weld_vertices}, so the reverse pairing fails
 *       too.</li>
 * </ul>
 *
 * <p>Both problems belong to the <em>binding</em>, not to bgfx. Calling the library
 * directly removes the dependency entirely: Minecraft's LWJGL is untouched, no
 * version guard fires, and the only shipped native is {@code libbgfx} itself.
 *
 * <h2>ABI pinning</h2>
 *
 * <p>Struct offsets below were read from the LWJGL 3.4.3 binding, which is
 * generated from the same bgfx headers as the native, so they are pinned to that
 * release. {@code bgfx_init_ctor} fills every default, so only the fields actually
 * set are written here.
 */
public final class BgfxNative {
    private BgfxNative() {}

    // ------------------------------------------------------------------ renderers

    public static final int RENDERER_TYPE_NOOP = 0;
    public static final int RENDERER_TYPE_DIRECT3D11 = 2;
    public static final int RENDERER_TYPE_DIRECT3D12 = 3;
    public static final int RENDERER_TYPE_METAL = 5;
    public static final int RENDERER_TYPE_VULKAN = 9;
    public static final int RENDERER_TYPE_OPENGL = 8;

    // ------------------------------------------------------------------ flags

    public static final int RESET_VSYNC = 0x00000080;
    /** Required for bgfx_request_screen_shot to have a target to read from. */
    public static final int RESET_CAPTURE = 0x00000200;
    public static final int CLEAR_COLOR = 0x00000001;
    public static final int CLEAR_DEPTH = 0x00000002;

    // ------------------------------------------------------------------ struct sizes / offsets

    public static final int INIT_SIZE = 152;
    public static final int RESOLUTION_SIZE = 24;
    public static final int PLATFORM_DATA_SIZE = 56;
    public static final int CAPS_SIZE = 584;

    public static final int INIT_OFF_TYPE = 0;
    public static final int INIT_OFF_DEBUG = 16;
    public static final int INIT_OFF_PROFILE = 17;
    public static final int INIT_OFF_PLATFORM_DATA = 24;
    public static final int INIT_OFF_RESOLUTION = 80;
    public static final int INIT_OFF_LIMITS = 104;

    public static final int RES_OFF_WIDTH = 8;
    public static final int RES_OFF_HEIGHT = 12;
    public static final int RES_OFF_RESET = 16;
    public static final int RES_OFF_NUM_BACK_BUFFERS = 20;

    public static final int PD_OFF_NDT = 0;
    public static final int PD_OFF_NWH = 8;
    public static final int PD_OFF_CONTEXT = 16;
    public static final int PD_OFF_BACKBUFFER = 32;
    public static final int PD_OFF_BACKBUFFER_DS = 40;

    // Texture formats (BGFX_TEXTURE_FORMAT_*)
    public static final int TEXTURE_FORMAT_R8 = 44;
    public static final int TEXTURE_FORMAT_R8U = 46;
    public static final int TEXTURE_FORMAT_RGBA8 = 74;
    public static final int TEXTURE_FORMAT_D32F = 102;

    public static final int CAPS_OFF_RENDERER_TYPE = 0;
    public static final int CAPS_OFF_LIMITS = 40;
    public static final int CAPS_LIMITS_OFF_MAX_TEXTURE_SIZE = 8;

    // ------------------------------------------------------------------ loading

    private static final Linker LINKER = Linker.nativeLinker();
    private static SymbolLookup lookup;
    private static String loadedFrom = "<none>";

    /**
     * Loads {@code libbgfx} from a filesystem path.
     *
     * <p>{@code System.load} rather than {@code SymbolLookup.libraryLookup} so the
     * library stays resident and its AppKit/Metal initialisers run through the
     * normal dyld path.
     */
    public static synchronized void load(Path library) {
        if (lookup != null) return;
        if (!Files.isReadable(library)) {
            throw new IllegalStateException("bgfx native not readable: " + library);
        }
        System.load(library.toAbsolutePath().toString());
        lookup = SymbolLookup.loaderLookup();
        loadedFrom = library.toAbsolutePath().toString();
    }

    public static boolean isLoaded() { return lookup != null; }

    public static String loadedFrom() { return loadedFrom; }

    /** File name of the native for the current platform. */
    public static String nativeFileName() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        if (os.contains("mac")) return "libbgfx.dylib";
        if (os.contains("win")) return "bgfx.dll";
        return arch.contains("aarch64") ? "libbgfx-arm64.so" : "libbgfx.so";
    }

    // ------------------------------------------------------------------ binding

    private static MethodHandle initCtor$, init$, shutdown$, reset$, frame$,
            setViewRect$, setViewClear$, setViewTransform$, setState$, setScissor$,
            setVertexBuffer$, setIndexBuffer$, setTexture$, setUniform$, createUniform$,
            submit$, getCaps$, setDebug$, setMarker$, update$, touch$, copy$,
            createShader$, createProgram$, createTexture2D$, setViewFrameBuffer$,
            getRenderTarget$, destroyProgram$, createVertexLayout$, setVertexCount$,
            dbgTextClear$, dbgTextPrintf$, requestScreenshot$,
            beginLayout$, addLayout$, endLayout$, createVertexBuffer$;

    /** Resolves every symbol once. Fails loudly listing the first missing one. */
    public static synchronized void bind() {
        if (lookup == null) throw new IllegalStateException("bgfx not loaded");

        initCtor$ = handle("bgfx_init_ctor", void.class, long.class);
        init$ = handle("bgfx_init", boolean.class, long.class);
        shutdown$ = handle("bgfx_shutdown", void.class);
        reset$ = handle("bgfx_reset", void.class, int.class, int.class, int.class, int.class);
        frame$ = handle("bgfx_frame", int.class, boolean.class);
        setViewRect$ = handle("bgfx_set_view_rect", void.class,
                int.class, int.class, int.class, int.class, int.class);
        setViewClear$ = handle("bgfx_set_view_clear", void.class,
                int.class, int.class, int.class, float.class, int.class);
        setViewTransform$ = handle("bgfx_set_view_transform", void.class,
                int.class, long.class, long.class);
        setState$ = handle("bgfx_set_state", void.class, long.class, int.class);
        setScissor$ = handle("bgfx_set_scissor", int.class,
                int.class, int.class, int.class, int.class);
        setVertexBuffer$ = handle("bgfx_set_vertex_buffer", void.class,
                int.class, int.class, int.class, int.class);
        setIndexBuffer$ = handle("bgfx_set_index_buffer", void.class,
                int.class, int.class, int.class);
        setTexture$ = handle("bgfx_set_texture", void.class,
                int.class, int.class, int.class, int.class);
        setUniform$ = handle("bgfx_set_uniform", void.class, int.class, long.class, int.class);
        createUniform$ = handle("bgfx_create_uniform", int.class, long.class, int.class, int.class);
        submit$ = handle("bgfx_submit", void.class, int.class, int.class, int.class, int.class);
        getCaps$ = handle("bgfx_get_caps", long.class);
        setDebug$ = handle("bgfx_set_debug", void.class, int.class);
        setMarker$ = handle("bgfx_set_marker", void.class, long.class);
        update$ = tryHandle("bgfx_update_buffer", int.class, int.class, long.class, int.class);
        touch$ = handle("bgfx_touch", void.class, int.class);
        copy$ = handle("bgfx_copy", long.class, long.class, int.class);

        createShader$ = handle("bgfx_create_shader", int.class, long.class);
        createProgram$ = handle("bgfx_create_program", int.class, int.class, int.class, boolean.class);
        // bgfx_texture_handle_t _handle is a uint16 in C, promoted to int here;
        // format is an enum (int). flags/pitch/samplerFlags are the 64/32/64-bit
        // values, so the middle argument must stay int.
        //
        // bgfx_create_texture_2d(width, height, hasMips, numLayers, format, flags,
        //                        mem, external)  -- 8 parameters, from bgfx.h.
        //
        // There is NO pitch argument. An earlier version of this binding passed
        // the row pitch in the last slot, but that slot is `_external`, a pointer
        // for externally-managed textures: bgfx dereferenced the pitch as an
        // address, which faulted on the render thread. Hand-count these: a
        // varargs call accepts any arity, so a miscount compiles fine and only
        // surfaces at the first call.
        createTexture2D$ = handle("bgfx_create_texture_2d",
                int.class,
                /*width*/ int.class, /*height*/ int.class, /*hasMips*/ boolean.class,
                /*numLayers*/ int.class, /*format*/ int.class,
                /*flags*/ long.class, /*mem*/ long.class, /*external*/ long.class);
        setViewFrameBuffer$ = handle("bgfx_set_view_frame_buffer", void.class, int.class, int.class);
        destroyProgram$ = handle("bgfx_destroy_program", void.class, int.class);
        createVertexLayout$ = handle("bgfx_create_vertex_layout", int.class, long.class);
        setVertexCount$ = handle("bgfx_set_vertex_count", void.class, int.class);
        dbgTextClear$ = handle("bgfx_dbg_text_clear", void.class, boolean.class, boolean.class);
        dbgTextPrintf$ = handle("bgfx_dbg_text_printf",
                void.class, int.class, int.class, int.class, long.class);
        requestScreenshot$ = handle("bgfx_request_screen_shot",
                void.class, int.class, long.class);
        beginLayout$ = handle("bgfx_vertex_layout_begin",
                long.class, long.class, int.class);
        addLayout$ = handle("bgfx_vertex_layout_add",
                long.class, long.class, int.class, int.class, int.class, boolean.class);
        endLayout$ = handle("bgfx_vertex_layout_end", void.class, long.class);
        createVertexBuffer$ = handle("bgfx_create_vertex_buffer",
                int.class, long.class, long.class, int.class);
    }

    /**
     * Like {@link #handle} but returns null when the symbol is absent.
     *
     * <p>{@code bgfx_update_buffer} takes a {@code const Memory*}, which bgfx's
     * shared-library build does not export on every platform — the supported path
     * is {@code bgfx_copy}/{@code bgfx_make_ref}. Treating it as optional keeps
     * binding from failing wholesale on a symbol we do not need at startup.
     */
    private static MethodHandle tryHandle(String name, Class<?> ret, Class<?>... params) {
        Optional<MemorySegment> sym = lookup.find(name);
        if (sym.isEmpty()) return null;
        return LINKER.downcallHandle(sym.get(), descriptor(ret, params));
    }

    private static MethodHandle handle(String name, Class<?> ret, Class<?>... params) {
        Optional<MemorySegment> sym = lookup.find(name);
        if (sym.isEmpty()) {
            throw new IllegalStateException("bgfx symbol missing: " + name
                    + " (loaded from " + loadedFrom + ")");
        }
        return LINKER.downcallHandle(sym.get(), descriptor(ret, params));
    }

    /** void returns use ofVoid; everything else uses of(). */
    private static FunctionDescriptor descriptor(Class<?> ret, Class<?>... params) {
        if (ret == void.class) return FunctionDescriptor.ofVoid(layouts(params));
        return FunctionDescriptor.of(layout(ret), layouts(params));
    }

    private static MemoryLayout[] layouts(Class<?>[] types) {
        MemoryLayout[] out = new MemoryLayout[types.length];
        for (int i = 0; i < types.length; i++) out[i] = layout(types[i]);
        return out;
    }

    private static MemoryLayout layout(Class<?> c) {
        if (c == int.class) return ValueLayout.JAVA_INT;
        if (c == long.class) return ValueLayout.JAVA_LONG;
        if (c == boolean.class) return ValueLayout.JAVA_BOOLEAN;
        if (c == float.class) return ValueLayout.JAVA_FLOAT;
        if (c == void.class) throw new IllegalArgumentException("void is not a value layout");
        throw new IllegalArgumentException("unsupported type: " + c);
    }

    // ------------------------------------------------------------------ call surface

    public static void initCtor(MemorySegment init) {
        invokeL(initCtor$, init.address());
    }

    public static boolean init(MemorySegment init) {
        try {
            return (boolean) init$.invokeExact(init.address());
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void shutdown() { inv(initShutdown()); }

    private static MethodHandle initShutdown() { return shutdown$; }

    public static void reset(int w, int h, int flags, int maxFrameLatency) {
        inv(reset$, w, h, flags, maxFrameLatency);
    }

    public static int frame(boolean capture) {
        try {
            return (int) frame$.invokeExact(capture);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void setViewRect(int view, int x, int y, int w, int h) {
        inv(setViewRect$, view, x, y, w, h);
    }

    public static void setViewClear(int view, int flags, int rgba, float depth, int stencil) {
        inv(setViewClear$, view, flags, rgba, depth, stencil);
    }

    public static void setViewTransform(int view, long viewMatrix, long projMatrix) {
        inv(setViewTransform$, view, viewMatrix, projMatrix);
    }

    public static void setState(long state, int rgba) {
        inv(setState$, state, rgba);
    }

    public static int setScissor(int x, int y, int w, int h) {
        try {
            return (int) setScissor$.invokeExact(x, y, w, h);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void setVertexBuffer(int stream, int handle, int start, int count) {
        inv(setVertexBuffer$, stream, handle, start, count);
    }

    public static void setIndexBuffer(int handle, int firstIndex, int count) {
        inv(setIndexBuffer$, handle, firstIndex, count);
    }

    public static void setTexture(int stage, int sampler, int handle, int flags) {
        inv(setTexture$, stage, sampler, handle, flags);
    }

    public static void setUniform(int handle, long data, int count) {
        inv(setUniform$, handle, data, count);
    }

    public static int createUniform(String name, int type, int count) {
        try (var arena = java.lang.foreign.Arena.ofConfined()) {
            MemorySegment utf8 = arena.allocateUtf8String(name);
            return (int) createUniform$.invokeExact(utf8.address(), type, count);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void submit(int view, int program, int depth, int flags) {
        inv(submit$, view, program, depth, flags);
    }

    public static void updateBuffer(int handle, int offset, MemorySegment data, int size) {
        if (update$ == null) {
            throw new UnsupportedOperationException(
                    "bgfx_update_buffer is not exported by this native; use bgfx_copy + create");
        }
        inv(update$, handle, offset, data.address(), size);
    }

    public static void touch(int view) { inv(touch$, view); }

    /** BGFX_DEBUG_* flags. Zero disables everything. */
    public static void setDebug(int flags) { inv(setDebug$, flags); }

    // ------------------------------------------------------------------ resources

    /**
     * @param blob a complete bgfx shader chunk, see {@code BgfxShaderBlob}
     * @return the shader handle, 0xffff when bgfx rejected the chunk
     */
    /** Writes the last chunk handed to bgfx, for offline inspection. */
    private static byte[] lastBlob;

    public static byte[] lastChunk() { return lastBlob; }

    public static int createShader(byte[] blob) {
        lastBlob = blob;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment mem = arena.allocate(blob.length, 8);
            MemorySegment.copy(blob, 0, mem, ValueLayout.JAVA_BYTE, 0, blob.length);
            // bgfx_copy takes ownership; the Memory* it returns must outlive us,
            // and createShader releases it internally.
            long ref = (long) copy$.invokeExact(mem.address(), blob.length);
            try {
                return (int) createShader$.invokeExact(ref);
            } finally {
                // createShader consumed the copy on both success and failure.
            }
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static int createProgram(int vertexShader, int fragmentShader, boolean destroyShaders) {
        try {
            return (int) createProgram$.invokeExact(vertexShader, fragmentShader, destroyShaders);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * @param flags         BGFX_TEXTURE_* creation flags
     * @param memory        pointer from {@link #copy}, or 0 for an empty texture
     * @param pitch         bytes per row
     * @param samplerFlags  BGFX_SAMPLER_* packed into the high bits
     */
    public static int createTexture2D(int width, int height, boolean hasMips, int numLayers,
                                      int format, long flags, long memory) {
        try {
            return (int) createTexture2D$.invokeExact(width, height, hasMips, numLayers,
                    format, flags, memory, 0L);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Uploads pixels into a new 2D texture.
     *
     * <p>The {@code mem} argument of {@code bgfx_create_texture_2d} is a
     * {@code bgfx::Memory*} — a refcounted block with a header — not a raw pixel
     * pointer. Passing pixels directly makes bgfx read the first bytes of the
     * image as a size field and memmove that many bytes, which segfaults. Route
     * everything through {@link #copy} so the header is real.
     *
     * <p>bgfx takes ownership of the copy.
     */
    public static int createTexture2DWithPixels(int width, int height, int format,
                                                long flags, MemorySegment pixels, int size) {
        long mem = copy(pixels, size);
        try {
            return (int) createTexture2D$.invokeExact(width, height, false, 1,
                    format, flags, mem, 0L);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void setViewFrameBuffer(int view, int frameBuffer) {
        try {
            setViewFrameBuffer$.invokeExact(view, frameBuffer);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Backbuffer frame handle.
     *
     * <p>{@code bgfx_get_render_target} is not exported by this native, but the
     * value is known: bgfx always returns {@code BGFX_INVALID_HANDLE} (0xffff)
     * from {@code bgfx_frame} for view 0, so {@code setViewFrameBuffer(0, 0xffff)}
     * is how you select the backbuffer.
     */
    public static int backbufferHandle() {
        return 0xffff;
    }

    public static void destroyProgram(int program) {
        inv(destroyProgram$, program);
    }

    /**
     * Creates an empty vertex layout.
     *
     * <p>{@code bgfx_submit} requires a layout to be in scope, even for a program
     * that reads geometry from {@code vertex_id} and binds no vertex buffer.
     *
     * <p>{@code BGFXVertexLayout} is 112 bytes: uint32 hash @0, uint16 stride @4,
     * uint16 offset[18] @6, uint16 attributes[18] @58. (Offsets from the LWJGL
     * 3.4.3 binding; the struct is larger than a hand count suggests because
     * {@code BGFX_CONFIG_MAX_VERTEX_ATTRIBUTES} is 18.) Zero attributes and zero
     * stride is the "no vertex stream" case. Allocate the true size — bgfx reads
     * the whole struct, so an undersized allocation corrupts the heap.
     */
    private static final int VERTEX_LAYOUT_SIZE = 112;

    /** bgfx::Attrib values. */
    public static final int ATTRIB_POSITION = 0;
    public static final int ATTRIB_COLOR0 = 4;
    /** bgfx::AttribType::Float */
    public static final int ATTRIB_TYPE_FLOAT = 2;

    public static int createEmptyVertexLayout() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment layout = arena.allocate(VERTEX_LAYOUT_SIZE, 8);
            layout.fill((byte) 0);
            return (int) createVertexLayout$.invokeExact(layout.address());
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Builds a vertex layout.
     *
     * <p>{@code BGFXVertexLayout} is 112 bytes. Rather than reimplement bgfx's
     * attribute packing — type, normalisation and count share a uint16 bitfield —
     * this calls {@code bgfx_vertex_layout_begin/add/end}, which take the struct by
     * pointer and fill it in. The attributes are then kept so
     * {@link #createVertexBuffer} can rebuild an identical layout; bgfx wants a
     * pointer to the struct, not a handle.
     */
    public static int createVertexLayout(int[] attribs, int[] counts, int[] types,
                                         boolean[] normalized) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment layout = buildLayout(arena, attribs, counts, types, normalized);
            lastAttribs = attribs;
            lastCounts = counts;
            lastTypes = types;
            lastNormalized = normalized;
            return (int) createVertexLayout$.invokeExact(layout.address());
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    private static MemorySegment buildLayout(Arena arena, int[] attribs, int[] counts,
                                             int[] types, boolean[] normalized) {
        MemorySegment layout = arena.allocate(VERTEX_LAYOUT_SIZE, 8);
        layout.fill((byte) 0);
        try {
            invL(beginLayout$, layout.address(), 0 /* Noop: portable layout */);
            for (int i = 0; i < attribs.length; i++) {
                invL(addLayout$, layout.address(), attribs[i], counts[i], types[i],
                        normalized[i]);
            }
            invokeV(endLayout$, layout.address());
        } catch (Throwable t) {
            throw rethrow(t);
        }
        return layout;
    }

    private static int[] lastAttribs = {};
    private static int[] lastCounts = {};
    private static int[] lastTypes = {};
    private static boolean[] lastNormalized = {};

    /**
     * Uploads vertices into a new static vertex buffer, reusing the layout last
     * passed to {@link #createVertexLayout}.
     */
    public static int createVertexBuffer(byte[] bytes) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment mem = arena.allocate(bytes.length, 8);
            MemorySegment.copy(bytes, 0, mem, ValueLayout.JAVA_BYTE, 0, bytes.length);
            long ref = (long) copy$.invokeExact(mem.address(), bytes.length);
            MemorySegment layout = buildLayout(arena, lastAttribs, lastCounts,
                    lastTypes, lastNormalized);
            return (int) createVertexBuffer$.invokeExact(ref, layout.address(), 0);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** BGFX_DEBUG_TEXT: enables the built-in debug text overlay. */
    public static final int DEBUG_TEXT = 0x00000002;

    public static void dbgTextClear(boolean attrib, boolean small) {
        try {
            dbgTextClear$.invokeExact(attrib, small);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Prints through bgfx's built-in text renderer, which uses an embedded font
     * shader and atlas. Bypasses our shader path entirely.
     */
    public static void dbgTextPrintf(int x, int y, int attr, String text) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment utf8 = arena.allocateUtf8String(text);
            dbgTextPrintf$.invokeExact(x, y, attr, utf8.address());
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Asks bgfx to write the current backbuffer to a file.
     *
     * <p>Used to verify the present pass without a screen capture tool; the
     * developer environment blocks {@code screencapture} and {@code osascript}.
     */
    public static void requestScreenshot(int frameBuffer, java.nio.file.Path path) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment utf8 = arena.allocateUtf8String(path.toAbsolutePath().toString());
            // frameBuffer 0xffff selects the backbuffer.
            requestScreenshot$.invokeExact(frameBuffer, utf8.address());
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void setVertexCount(int count) {
        try {
            setVertexCount$.invokeExact(count);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long copy(MemorySegment src, int size) {
        try {
            return (long) copy$.invokeExact(src.address(), size);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static int rendererType() {
        try {
            long caps = (long) getCaps$.invokeExact();
            if (caps == 0) return RENDERER_TYPE_NOOP;
            return MemorySegment.ofAddress(caps).reinterpret(CAPS_SIZE)
                    .get(ValueLayout.JAVA_INT, CAPS_OFF_RENDERER_TYPE);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static int maxTextureSize() {
        try {
            long caps = (long) getCaps$.invokeExact();
            if (caps == 0) return 4096;
            return MemorySegment.ofAddress(caps).reinterpret(CAPS_SIZE)
                    .get(ValueLayout.JAVA_INT, CAPS_OFF_LIMITS + CAPS_LIMITS_OFF_MAX_TEXTURE_SIZE);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static String rendererName() {
        return switch (rendererType()) {
            case RENDERER_TYPE_NOOP -> "Noop";
            case RENDERER_TYPE_DIRECT3D11 -> "Direct3D 11";
            case RENDERER_TYPE_DIRECT3D12 -> "Direct3D 12";
            case RENDERER_TYPE_METAL -> "Metal";
            case RENDERER_TYPE_VULKAN -> "Vulkan";
            case RENDERER_TYPE_OPENGL -> "OpenGL";
            default -> "type " + rendererType();
        };
    }

    // ------------------------------------------------------------------ plumbing

    // invokeExact is signature-exact, so each arity needs its own helper. A
    // single Object... helper would bind to (Object[])void and fail.
    private static void inv(MethodHandle h) {
        try {
            h.invokeExact();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    private static void inv(MethodHandle h, int a) {
        try {
            h.invokeExact(a);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    private static void inv(MethodHandle h, int a, int b) {
        try {
            h.invokeExact(a, b);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    private static void inv(MethodHandle h, int a, int b, int c) {
        try {
            h.invokeExact(a, b, c);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    private static void inv(MethodHandle h, int a, int b, int c, int d) {
        try {
            h.invokeExact(a, b, c, d);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    private static void inv(MethodHandle h, int a, int b, int c, int d, int e) {
        try {
            h.invokeExact(a, b, c, d, e);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    private static void inv(MethodHandle h, int a, int b, int c, float d, int e) {
        try {
            h.invokeExact(a, b, c, d, e);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    private static void inv(MethodHandle h, int a, long b, long c) {
        try {
            h.invokeExact(a, b, c);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    private static void inv(MethodHandle h, long a, int b) {
        try {
            h.invokeExact(a, b);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    private static void inv(MethodHandle h, int a, long b, int c) {
        try {
            h.invokeExact(a, b, c);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    private static void inv(MethodHandle h, int a, int b, long c, int d) {
        try {
            h.invokeExact(a, b, c, d);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    private static void inv(MethodHandle h, int a, int b, float c, int d, int e) {
        try {
            h.invokeExact(a, b, c, d, e);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    private static long invL(MethodHandle h, long a, int b) {
        try {
            return (long) h.invokeExact(a, b);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    private static long invL(MethodHandle h, long a, int b, int c, int d, boolean e) {
        try {
            return (long) h.invokeExact(a, b, c, d, e);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    private static void invokeV(MethodHandle h, long a) {
        try {
            h.invokeExact(a);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    private static void invokeL(MethodHandle h, long arg) {
        try {
            h.invokeExact(arg);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    private static RuntimeException rethrow(Throwable t) {
        if (t instanceof RuntimeException re) return re;
        if (t instanceof Error e) throw e;
        return new RuntimeException(t);
    }
}
