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
import java.nio.ByteBuffer;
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

    /**
     * {@code BGFX_STATE_WRITE_RGB | BGFX_STATE_WRITE_A}, from bgfx's defines.h.
     *
     * <p>0x7 is WRITE_RGB only — it drops the alpha write. 0xf is all four
     * channels. Not interchangeable: the value is part of the Metal pipeline-state
     * hash, so a wrong constant silently produces a different PSO.
     */
    public static final long STATE_OPAQUE = 0x000000000000000fL;

    // ------------------------------------------------------------------ struct sizes / offsets

    public static final int INIT_SIZE = 152;
    public static final int RESOLUTION_SIZE = 24;
    public static final int PLATFORM_DATA_SIZE = 56;

    /**
     * {@code sizeof(bgfx_caps_t)}, verified with {@code offsetof} against the
     * pinned header rather than hand-counted.
     *
     * <p>592, not 584: an earlier value was 8 bytes short, which truncated the
     * tail of {@code CapsLimits}. Reading a field past the truncation would have
     * returned adjacent heap, and a field beyond {@code limits} would have
     * overrun the reinterpretation outright.
     */
    public static final int CAPS_SIZE = 592;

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
    /**
     * {@code bgfx_resolution_t::maxFrameLatency}, a single byte.
     *
     * <p>Offset 21 follows {@code numBackBuffers} at 20 and precedes
     * {@code debugTextScale} at 22, matching {@code bgfx::Resolution}'s member
     * order (uint32 width, height, reset; uint8 numBackBuffers, maxFrameLatency,
     * debugTextScale; then padding to 24). Zero means "bgfx's default", which on
     * the Metal backend is {@code BGFX_CONFIG_MAX_FRAME_LATENCY}.
     */
    public static final int RES_OFF_MAX_FRAME_LATENCY = 21;

    public static final int PD_OFF_NDT = 0;
    public static final int PD_OFF_NWH = 8;
    public static final int PD_OFF_CONTEXT = 16;
    public static final int PD_OFF_BACKBUFFER = 32;
    public static final int PD_OFF_BACKBUFFER_DS = 40;

    // Texture formats (BGFX_TEXTURE_FORMAT_*)
    public static final int TEXTURE_FORMAT_R8 = 44;
    public static final int TEXTURE_FORMAT_R8U = 46;
    public static final int TEXTURE_FORMAT_RGBA8 = 74;
    /**
     * {@code BGFX_TEXTURE_FORMAT_RGBA16F}.
     *
     * <p>Derived, not copied, because the bundled libbgfx ships no headers. The
     * value is pinned by two anchors that the existing constants already use:
     * {@code R8 == 44} and {@code RGBA8 == 74}. bgfx's {@code TextureFormat} enum
     * lists, per channel configuration, the 8-bit unorm/snorm/uint/sint forms and
     * then the 16- and 32-bit ones, and those two anchors sit 30 apart in exact
     * agreement with that ordering — so the offset is a constant, and
     * {@code RGBA16F} lands at 81. {@code D32F} cross-checks on the same offset
     * (103 against the shipped 102, whose difference is a single entry this table
     * spells {@code D32} where bgfx has no separate one), which is why the value is
     * verified against the running backend at first use rather than trusted.
     *
     * <p>A shader pack needs it: colortex outputs carry values outside {@code [0,1]}
     * (the volumetric-light factor, the reflection buffers), and an 8-bit target
     * clips them to white before the composite stage ever reads them.
     */
    public static final int TEXTURE_FORMAT_RGBA16F = 81;

    /** {@code BGFX_TEXTURE_FORMAT_D32F}. */
    public static final int TEXTURE_FORMAT_D32F = 102;

    /**
     * {@code BGFX_TEXTURE_FORMAT_COUNT} — one past the last format.
     *
     * <p>Not a format: it is the sentinel {@code bgfx_reset} and the texture-creation
     * calls read as "keep whatever is already in force". Counted from the enum in
     * {@code bgfx/c99/bgfx.h}, where the last entry is {@code D0S8} (104), so the
     * count is 105. Confirmed at runtime against the two anchors that already exist
     * here: {@code R8 == 44} and {@code RGBA8 == 74} both land where that ordering
     * puts them.
     *
     * <p>Load-bearing for {@link #reset}: passing anything else there is read as a
     * colour format, and the small integers a "latency" would take are the block-
     * compressed formats BC2/BC3/BC4.
     */
    public static final int TEXTURE_FORMAT_COUNT = 105;

    public static final int CAPS_OFF_RENDERER_TYPE = 0;
    /** {@code homogeneousDepth}: NDC depth is [-1,1] when true, [0,1] when false. */
    public static final int CAPS_OFF_HOMOGENEOUS_DEPTH = 20;
    /** {@code originBottomLeft}: NDC origin at bottom-left (GL-style) when true. */
    public static final int CAPS_OFF_ORIGIN_BOTTOM_LEFT = 21;
    public static final int CAPS_OFF_LIMITS = 40;
    public static final int CAPS_LIMITS_OFF_MAX_TEXTURE_SIZE = 8;
    public static final int CAPS_LIMITS_OFF_MAX_FB_ATTACHMENTS = 24;
    public static final int CAPS_LIMITS_OFF_MAX_VERTEX_LAYOUTS = 44;
    public static final int CAPS_LIMITS_OFF_MAX_VERTEX_STREAMS = 48;

    /**
     * One {@code bgfx_attachment_t}: access(4) handle(2) mip(2) layer(2)
     * numLayers(2) resolve(1), padded to 16. Verified by {@code offsetof}.
     */
    public static final int ATTACHMENT_SIZE = 16;
    public static final int ATT_OFF_ACCESS = 0;
    public static final int ATT_OFF_HANDLE = 4;
    public static final int ATT_OFF_MIP = 6;
    public static final int ATT_OFF_LAYER = 8;
    public static final int ATT_OFF_NUM_LAYERS = 10;
    public static final int ATT_OFF_RESOLVE = 12;

    /** {@code bgfx_access_t}; only WRITE is used for render targets. */
    public static final int ACCESS_READ = 0;
    public static final int ACCESS_WRITE = 1;
    public static final int ACCESS_READ_WRITE = 2;

    /** {@code BGFX_RESOLVE_NONE}. */
    public static final int RESOLVE_NONE = 0;

    // bgfx::Stats. Verified by compiling `offsetof` against the pinned header;
    // the comments record what each field actually is, because the neighbouring
    // offsets are easy to mistake for one another.
    public static final int STATS_SIZE = 1024;
    /** {@code numDraw} — number of submitted draw calls, after sorting. */
    public static final int STATS_OFF_NUM_DRAW = 72;
    /**
     * {@code numPrims[0]} — the first entry of the per-topology primitives-rendered
     * array ({@code Statistics::numPrims[Topology::Count]}, order TriList,
     * TriStrip, LineList, LineStrip, PointList).
     *
     * <p>The array starts at 152, not 144: 144 is {@code transientVbUsed}, an
     * unrelated counter. Reading 144 yields a small integer that looks like a
     * plausible stat but is unrelated to primitives.
     *
     * <p>Sum the whole array when reporting a total; a draw submitted with a
     * strip topology only increments its own slot, so indexing [0] alone reports
     * zero for perfectly valid geometry.
     */
    public static final int STATS_OFF_NUM_PRIMS = 152;

    /** Number of entries in {@code Stats::numPrims}. */
    public static final int STATS_NUM_PRIMS_LEN = 5;

    /**
     * {@code numDrawCallsPeak} — the highest number of draw+compute calls
     * requested in a single frame so far, before any were dropped.
     *
     * <p>Offset 88: nine {@code int64_t} counters (72 bytes), then
     * {@code numDraw} (72), {@code numCompute} (76), {@code numBlit} (80),
     * {@code numBlitRepack} (84), this (88). Differs from {@code numDraw} in that
     * it records peak demand rather than the most recent frame, so it survives a
     * frame that happens to draw nothing and is the number to size
     * {@code Init::Limits::numDrawCalls} against.
     */
    public static final int STATS_OFF_NUM_DRAW_CALLS_PEAK = 88;

    /**
     * Live pool occupancy: {@code numDynamicIndexBuffers} (100),
     * {@code numDynamicVertexBuffers} (102), {@code numFrameBuffers} (104),
     * {@code numVertexLayouts} (106). All {@code uint16_t}, following the three
     * {@code uint32_t} counters above.
     *
     * <p>Worth logging because exhaustion does not announce itself. When a pool
     * runs out, {@code bgfx_create_*_buffer} returns
     * {@code BGFX_INVALID_HANDLE} and the symptom is garbage geometry from a
     * stale stream, not an error. Watching occupancy turns that into a number.
     */
    public static final int STATS_OFF_NUM_DYNAMIC_INDEX_BUFFERS = 100;
    public static final int STATS_OFF_NUM_DYNAMIC_VERTEX_BUFFERS = 102;
    public static final int STATS_OFF_NUM_FRAME_BUFFERS = 104;
    public static final int STATS_OFF_NUM_VERTEX_LAYOUTS = 106;

    /**
     * Frame timing, in {@code int64_t}s at the head of {@code Stats}.
     *
     * <p>These are the fields that separate "the CPU is spending the frame issuing
     * draws" from "the GPU is spending it filling pixels" — the two have completely
     * different fixes, and a frame rate that changes with view direction can be
     * either. Every offset below is verified by compiling {@code offsetof} against
     * the pinned header rather than by counting; the struct opens with eight
     * consecutive {@code int64_t}s and getting one wrong reads a plausible-looking
     * number from the neighbouring field.
     *
     * <p>Units differ per field and must be divided by the matching frequency:
     * {@code cpuTimerFreq} for the CPU pair, {@code gpuTimerFreq} for the GPU pair.
     * They are <em>not</em> nanoseconds: Metal's GPU timer runs at the timestamp
     * period the device reports, which is not the CPU clock.
     */
    public static final int STATS_OFF_CPU_TIME_FRAME = 0;
    /** Render thread's draw-submission window: begin..end. */
    public static final int STATS_OFF_CPU_TIME_BEGIN = 8;
    public static final int STATS_OFF_CPU_TIME_END = 16;
    public static final int STATS_OFF_CPU_TIMER_FREQ = 24;
    /** GPU frame: begin..end, at {@link #STATS_OFF_GPU_TIMER_FREQ}. */
    public static final int STATS_OFF_GPU_TIME_BEGIN = 32;
    public static final int STATS_OFF_GPU_TIME_END = 40;
    public static final int STATS_OFF_GPU_TIMER_FREQ = 48;
    /** Time the game thread spent blocked on the render backend / submit thread. */
    public static final int STATS_OFF_WAIT_RENDER = 56;
    public static final int STATS_OFF_WAIT_SUBMIT = 64;

    /**
     * {@code bgfx::kInvalidHandle} — {@code UINT16_MAX}.
     *
     * <p>Not 0. Handle 0 is the <em>first valid handle</em>: {@code HandleAlloc}
     * seeds its dense array with {@code 0..max-1} and hands them out in order, so
     * treating 0 as "no handle" silently rejects the very first buffer or texture
     * ever created.
     */
    public static final int INVALID_HANDLE = 0xffff;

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
            submit$, getCaps$, getStats$, setDebug$, setMarker$, update$, touch$,
            copy$, alloc$,
            createShader$, createProgram$, createTexture2D$, createTextureCube$,
            setViewFrameBuffer$,
            setViewMode$, getRenderTarget$, destroyProgram$, createVertexLayout$,
            setVertexCount$,
            setInstanceCount$,
            dbgTextClear$, dbgTextPrintf$, requestScreenshot$, readTexture$, blit$,
            beginLayout$, addLayout$, endLayout$,
            createDynamicVertexBufferCount$, createDynamicIndexBufferCount$,
            createDynamicVertexBufferMem$, createDynamicIndexBufferMem$,
            updateDynamicVertexBuffer$, updateDynamicIndexBuffer$,
            destroyDynamicVertexBuffer$, destroyDynamicIndexBuffer$,
            setDynamicVertexBuffer$, setDynamicIndexBuffer$,
            updateTexture2D$, updateTextureCube$, destroyTexture$, makeRef$,
            createFrameBufferFromHandles$, createFrameBufferFromAttachment$,
            destroyFrameBuffer$;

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
        getStats$ = handle("bgfx_get_stats", long.class);
        setDebug$ = handle("bgfx_set_debug", void.class, int.class);
        setMarker$ = handle("bgfx_set_marker", void.class, long.class);
        update$ = tryHandle("bgfx_update_buffer", int.class, int.class, long.class, int.class);
        touch$ = handle("bgfx_touch", void.class, int.class);
        copy$ = handle("bgfx_copy", long.class, long.class, int.class);
        // bgfx_alloc: hands back an uninitialised bgfx-owned Memory* the caller
        // fills in place. Preferred over bgfx_copy wherever the bytes already live
        // in a Java array: copy allocates and then memcpy's *from* a caller-owned
        // buffer, so every upload paid two copies (Java -> arena, arena -> bgfx).
        // Optional so an older native still binds; callers fall back to copy.
        alloc$ = tryHandle("bgfx_alloc", long.class, int.class);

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
        // bgfx_create_texture_cube(uint16 _size, bool _hasMips, uint16 _numLayers,
        //   texture_format _format, uint64 _flags, const Memory* _mem,
        //   uint64 _external)  -- from bgfx's c99 header.
        //
        // Note the differences from the 2D form: a single `_size` rather than
        // width/height (cube faces are square), and `_numLayers` counts CUBE MAPS,
        // not faces. One cube map is 6 faces, so vanilla's depthOrLayers == 6 maps
        // to numLayers == 1.
        createTextureCube$ = handle("bgfx_create_texture_cube",
                int.class,
                /*size*/ int.class, /*hasMips*/ boolean.class,
                /*numLayers*/ int.class, /*format*/ int.class,
                /*flags*/ long.class, /*mem*/ long.class, /*external*/ long.class);
        setViewFrameBuffer$ = handle("bgfx_set_view_frame_buffer", void.class, int.class, int.class);
        // bgfx_set_view_mode(ViewId, ViewMode::Enum). Bound optionally so a native
        // predating the symbol simply keeps bgfx's default (program-sorted) order.
        setViewMode$ = tryHandle("bgfx_set_view_mode", void.class, int.class, int.class);
        destroyProgram$ = handle("bgfx_destroy_program", void.class, int.class);
        createVertexLayout$ = handle("bgfx_create_vertex_layout", int.class, long.class);
        setVertexCount$ = handle("bgfx_set_vertex_count", void.class, int.class);
        setInstanceCount$ = handle("bgfx_set_instance_count", void.class, int.class);
        dbgTextClear$ = handle("bgfx_dbg_text_clear", void.class, boolean.class, boolean.class);
        dbgTextPrintf$ = handle("bgfx_dbg_text_printf",
                void.class, int.class, int.class, int.class, long.class);
        requestScreenshot$ = handle("bgfx_request_screen_shot",
                void.class, int.class, long.class);
        // bgfx_read_texture(const bgfx_texture_region_t* _src, void* _data)
        //   -> uint32_t: the frame number the data becomes readable on. NOT a
        //      0-while-pending flag — see readTexture's doc.
        readTexture$ = tryHandle("bgfx_read_texture", int.class, long.class, long.class);
        // bgfx_blit(view, const TextureRegion* dst, const TextureRegion* src) —
        // a GPU-side copy between texture regions, ordered within the view.
        blit$ = handle("bgfx_blit", void.class, int.class, long.class, long.class);
        beginLayout$ = handle("bgfx_vertex_layout_begin",
                long.class, long.class, int.class);
        addLayout$ = handle("bgfx_vertex_layout_add",
                long.class, long.class, int.class, int.class, int.class,
                boolean.class, boolean.class);
        endLayout$ = handle("bgfx_vertex_layout_end", void.class, long.class);
        // Dynamic buffers. These are the reason a chunk buffer can be written more
        // than once without allocating a second handle: an update writes in place
        // into the existing allocation instead of create+destroy.
        //
        // Signatures from bgfx's c99 header rather than the C++ overloads, because
        // the exported symbols are the C ones:
        //   bgfx_create_dynamic_vertex_buffer_mem(const bgfx_memory_t*,
        //                                         const bgfx_vertex_layout_t*,
        //                                         uint16_t flags)
        //   bgfx_update_dynamic_vertex_buffer(handle, uint32_t startVertex,
        //                                     const bgfx_memory_t*)
        //
        // The count-based form allocates without copying anything. Used for arena
        // slabs, whose contents are written by a later update: passing a full
        // zero-filled byte[] instead would copy up to 36 MiB across the FFI
        // boundary per slab, and bgfx's mem form also floors the vertex count from
        // the memory size, so a byte length that is not a multiple of the stride
        // asserts. The count form has neither problem.
        createDynamicVertexBufferCount$ = handle("bgfx_create_dynamic_vertex_buffer",
                int.class, int.class, long.class, int.class);
        createDynamicIndexBufferCount$ = handle("bgfx_create_dynamic_index_buffer",
                int.class, int.class, int.class);
        createDynamicVertexBufferMem$ = handle("bgfx_create_dynamic_vertex_buffer_mem",
                int.class, long.class, long.class, int.class);
        createDynamicIndexBufferMem$ = handle("bgfx_create_dynamic_index_buffer_mem",
                int.class, long.class, int.class);
        updateDynamicVertexBuffer$ = handle("bgfx_update_dynamic_vertex_buffer",
                void.class, int.class, int.class, long.class);
        updateDynamicIndexBuffer$ = handle("bgfx_update_dynamic_index_buffer",
                void.class, int.class, int.class, long.class);
        destroyDynamicVertexBuffer$ = handle("bgfx_destroy_dynamic_vertex_buffer",
                void.class, int.class);
        destroyDynamicIndexBuffer$ = handle("bgfx_destroy_dynamic_index_buffer",
                void.class, int.class);
        // bgfx_set_dynamic_vertex_buffer(uint8 stream, handle, uint32 startVertex,
        //                                uint32 numVertices)
        setDynamicVertexBuffer$ = handle("bgfx_set_dynamic_vertex_buffer",
                void.class, int.class, int.class, int.class, int.class);
        setDynamicIndexBuffer$ = handle("bgfx_set_dynamic_index_buffer",
                void.class, int.class, int.class, int.class);
        // bgfx_update_texture_2d(handle, layer, mip, x, y, width, height, mem, pitch)
        updateTexture2D$ = handle("bgfx_update_texture_2d", void.class,
                int.class, int.class, int.class, int.class, int.class,
                int.class, int.class, long.class, int.class);
        // bgfx_update_texture_cube(handle, uint16 _layer, uint8 _side, uint8 _mip,
        //   uint16 _x, uint16 _y, uint16 _width, uint16 _height,
        //   const Memory* _mem, uint16 _pitch)
        //
        // Two extra parameters over the 2D form: _side is the cube face (0..5) and
        // _layer the array layer the cube map lives in. Collapsing them (or using
        // update_texture_2d) writes to a layer a cube-map sampler never reads, so
        // the six panorama faces all land in one unreachable slot.
        updateTextureCube$ = handle("bgfx_update_texture_cube", void.class,
                int.class, int.class, int.class, int.class,
                int.class, int.class, int.class, int.class,
                long.class, int.class);
        destroyTexture$ = handle("bgfx_destroy_texture", void.class, int.class);
        // bgfx_make_ref: copies into a bgfx-owned Memory with no refcount dance;
        // unlike bgfx_copy it does not expect the caller to keep the source alive.
        makeRef$ = tryHandle("bgfx_make_ref", long.class, long.class, int.class);
        // bgfx_create_frame_buffer_from_handles(uint8 num, const TextureHandle*
        //   handles, bool destroyTexture). A TextureHandle is a uint16 in C; the
        //   array is a pointer to num of them.
        createFrameBufferFromHandles$ = handle("bgfx_create_frame_buffer_from_handles",
                int.class, int.class, long.class, boolean.class);
        // bgfx_create_frame_buffer_from_attachment(uint8 num,
        //   const Attachment* attachments, bool destroyTexture). _num is uint8;
        //   it is bound and passed as an int because the C ABI promotes
        //   sub-word integer parameters into a full register on every platform
        //   this runs on, and bgfx reads only the low byte. The important part
        //   is that the Java type handed to invokeExact matches the binding
        //   exactly — invokeExact does no widening, so a byte here would throw
        //   WrongMethodTypeException at the first call. The array is a pointer to
        //   _num 16-byte structs.
        createFrameBufferFromAttachment$ = handle("bgfx_create_frame_buffer_from_attachment",
                int.class, int.class, long.class, boolean.class);
        destroyFrameBuffer$ = handle("bgfx_destroy_frame_buffer", void.class, int.class);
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

    /**
     * Resizes the back-buffer / swapchain.
     *
     * <p><b>The fourth argument is a texture format, not a frame latency.</b> That
     * is the single easiest way to corrupt this call: the parameter is named
     * {@code maxFrameLatency} in this class only because the thing this method most
     * often wants to change alongside the flags <em>is</em> the latency, and
     * {@code Context::reset} does not touch it. The C signature is
     * {@code bgfx_reset(width, height, flags, format)}; passing a small latency
     * number here instead of {@link #TEXTURE_FORMAT_COUNT} makes bgfx treat it as
     * the back-buffer colour format (1 = BC2, 2 = BC3, 3 = BC4), which then fails
     * the "format can be used for back buffer" assertion or allocates a
     * compressed-colour swapchain. {@link #TEXTURE_FORMAT_COUNT} means "keep the
     * format already in force".
     *
     * <p>Frame latency is <b>not</b> settable through this call.
     * {@code Context::reset} writes only width, height, format and reset flags to
     * {@code m_init.resolution}; the backend reads {@code maxFrameLatency} from
     * that struct, so the value can only be changed by re-initialising bgfx. See
     * {@code BgfxContext#setFrameLatency}.
     */
    public static void reset(int w, int h, int flags) {
        inv(reset$, w, h, flags, TEXTURE_FORMAT_COUNT);
    }

    public static int frame(boolean capture) {
        try {
            // Record the frame number bgfx reports: bgfx_read_texture's result
            // becomes readable once a frame with at least that number has been
            // submitted. See beginTextureDump.
            lastFrameNum = (int) frame$.invokeExact(capture);
            return lastFrameNum;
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

    /** bgfx debug annotation ({@code BGFX_DEBUG_ANNOTATION}); a no-op when off. */
    public static void setMarker(String name) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment utf8 = arena.allocateUtf8String(name);
            invokeV(setMarker$, utf8.address());
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** BGFX_DEBUG_* flags. Zero disables everything. */
    public static void setDebug(int flags) { inv(setDebug$, flags); }

    /** {@code bgfx_get_stats} returns a pointer to bgfx's Stats struct (valid for this frame). */
    public static long stats() {
        try {
            return (long) getStats$.invokeExact();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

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
     * Creates a cube-map texture with no initial contents.
     *
     * <p>{@code numCubeMaps} counts cube maps, not faces: one cube map is 6
     * faces, and {@code size} is the edge length of a (square) face.
     *
     * <p>Vanilla asks for this through {@code GpuDevice.createTexture} with
     * {@code depthOrLayers == 6} and {@code USAGE_CUBEMAP_COMPATIBLE}. That flag
     * is not advisory: the panorama shader declares
     * {@code uniform samplerCube Sampler0}, so a texture created through
     * {@code bgfx_create_texture_2d} is sampled as a single 2D face regardless
     * of how its layers were filled, and the title/pause backdrop comes out
     * blank.
     */
    public static int createTextureCube(int size, boolean hasMips, int numCubeMaps,
                                        int format, long flags, long memory) {
        try {
            return (int) createTextureCube$.invokeExact(size, hasMips, numCubeMaps,
                    format, flags, memory, 0L);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Uploads pixels into one face of a cube map.
     *
     * <p>Distinct from {@link #updateTexture2D}: the {@code side} argument is the
     * cube face index (0..5) and is separate from the array {@code layer}. Passing
     * a face index as the 2D form's layer instead writes into a layer that a
     * cube-map sampler never reads.
     */
    public static void updateTextureCube(int handle, int layer, int side, int mip,
                                         int x, int y, int width, int height,
                                         long mem, int pitch) {
        try {
            updateTextureCube$.invokeExact(handle, layer, side, mip, x, y,
                    width, height, mem, pitch);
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
     * {@code bgfx_set_view_mode}: how bgfx orders the draws submitted into a view.
     *
     * <p>This is load-bearing for a backend that multiplexes vanilla's many
     * render passes into one view. bgfx's {@code Default} mode sorts every draw in
     * the view by {@code (blend, program, depth)} — not by submission order — so
     * passes that must run in vanilla's exact sequence (sky, then terrain, then
     * translucent water) end up reordered by program id: water (a lower program id)
     * draws <em>before</em> the opaque terrain it should blend over, and the sky's
     * celestial quads are no longer occluded by the depth the terrain wrote first.
     * {@code Sequential} restores submit order, which is exactly the semantics the
     * one-view design relies on.
     *
     * @param mode {@code bgfx::ViewMode::Enum}: 0 Default, 1 Sequential,
     *             2 DepthAscending, 3 DepthDescending
     */
    public static void setViewMode(int view, int mode) {
        if (setViewMode$ == null) return; // older native without the symbol
        inv(setViewMode$, view, mode);
    }

    /** {@code bgfx::ViewMode::Sequential}. */
    public static final int VIEW_MODE_SEQUENTIAL = 1;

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

    /** {@code BGFX_TEXTURE_RT} — marks a texture usable as a frame-buffer attachment. */
    public static final long TEXTURE_RT = 0x0000001000000000L;

    /**
     * Creates a frame buffer whose colour attachment is a single 2D texture.
     *
     * <p>Uses {@code bgfx_create_frame_buffer_from_handles} so the frame buffer
     * wraps an <em>existing</em> texture handle: the texture was created with
     * {@link #TEXTURE_RT} and is the one vanilla later samples. bgfx's simpler
     * {@code create_frame_buffer(w, h, fmt)} allocates its own texture, which would
     * leave vanilla's texture unrendered.
     *
     * <p>No depth attachment: the lightmap and other 2D render targets are
     * colour-only, and passing {@code BGFX_INVALID_HANDLE} for depth is not
     * possible through this entry point (it takes only colour handles). A caller
     * that needs depth must build an {@code Attachment} array instead.
     *
     * @param colorTexture handle of a texture created with {@link #TEXTURE_RT}
     * @return the frame buffer handle, or 0xffff on failure
     */
    public static int createFrameBuffer(int colorTexture) {
        return createFrameBuffer(colorTexture, 0xffff, 0);
    }

    /**
     * Creates a frame buffer from a colour texture and an optional depth texture.
     *
     * <p>Goes through {@code bgfx_create_frame_buffer_from_attachment} rather than
     * the handles-only entry point, because the handles form treats every handle
     * as colour with {@code Access::Write} and derives the resolve mode itself. That
     * matters for depth: bgfx has to classify the attachment by format to bind it
     * as the depth-stencil target, and a 3D world pass is the first thing in this
     * client that needs one. Without it, every depth-tested pipeline runs against
     * no depth buffer — which is why the world cannot render even once the
     * projection is right.
     *
     * <p>{@code depthTexture} may be {@code BGFX_INVALID_HANDLE} (0xffff) for a
     * colour-only target, which is what the lightmap and post targets use.
     *
     * @param colorTexture colour attachment, created with {@link #TEXTURE_RT}
     * @param depthTexture depth attachment, or 0xffff for none
     * @return the frame buffer handle, or 0xffff on failure
     */
    public static int createFrameBuffer(int colorTexture, int depthTexture) {
        return createFrameBuffer(colorTexture, depthTexture, 0);
    }

    /**
     * Creates a frame buffer whose colour attachment is a specific mip level.
     *
     * <p>The attachment's {@code mip} field is not cosmetic: bgfx's Metal backend
     * sets it as the render target's {@code level} ({@code setAttachment}), so a
     * pass that names mip <em>N</em> rasterises into that slice of the texture.
     * Vanilla's {@code SpriteLoader} fills an atlas by issuing one render pass per
     * mip level, each through a {@code GpuTextureView} whose {@code baseMipLevel}
     * is that level; dropping it and always writing mip 0 makes every level's pass
     * overwrite level 0, so the atlas ends up holding whichever pass ran last —
     * the coarsest, i.e. each sprite's average colour.
     *
     * @param colorTexture colour attachment, created with {@link #TEXTURE_RT}
     * @param depthTexture depth attachment, or 0xffff for none
     * @param colorMip     mip level of {@code colorTexture} to attach
     * @return the frame buffer handle, or 0xffff on failure
     */
    public static int createFrameBuffer(int colorTexture, int depthTexture, int colorMip) {
        int count = depthTexture == 0xffff ? 1 : 2;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment attachments = arena.allocate((long) ATTACHMENT_SIZE * count,
                    ATTACHMENT_SIZE);
            attachments.fill((byte) 0);
            writeAttachment(attachments, 0, colorTexture, colorMip);
            if (count == 2) writeAttachment(attachments, 1, depthTexture, 0);

            return (int) createFrameBufferFromAttachment$.invokeExact(
                    count, attachments.address(), false);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Fills one 16-byte {@code bgfx_attachment_t} in place. */
    private static void writeAttachment(MemorySegment base, int index, int texture, int mip) {
        long at = (long) index * ATTACHMENT_SIZE;
        base.set(ValueLayout.JAVA_INT, at + ATT_OFF_ACCESS, ACCESS_WRITE);
        base.set(ValueLayout.JAVA_SHORT, at + ATT_OFF_HANDLE, (short) texture);
        base.set(ValueLayout.JAVA_SHORT, at + ATT_OFF_MIP, (short) mip);
        base.set(ValueLayout.JAVA_SHORT, at + ATT_OFF_LAYER, (short) 0);
        base.set(ValueLayout.JAVA_SHORT, at + ATT_OFF_NUM_LAYERS, (short) 1);
        base.set(ValueLayout.JAVA_BYTE, at + ATT_OFF_RESOLVE, (byte) RESOLVE_NONE);
    }

    /**
     * Creates a multiple-render-target frame buffer.
     *
     * <p>This is what a deferred renderer is built on, and it is the one bgfx
     * capability the single-target helpers above cannot express: a shader pack's
     * gbuffer stage writes several outputs at once ({@code gl_FragData[0..n]}), and
     * every output needs its own colour attachment in the same frame buffer. bgfx
     * classifies attachments purely by format, so a {@code D32F} entry anywhere in
     * the array becomes the depth target — it does not have to be last, but passing
     * it last keeps the colour indices equal to the array indices, which is what
     * the shader's {@code [[color(n)]]` bindings assume.
     *
     * <p>Colour attachment <em>n</em> is written by {@code [[color(n)]]} /
     * {@code gl_FragData[n]}, so the order of {@code colors} is load-bearing and
     * cannot be sorted or de-duplicated.
     *
     * <p>Every texture must already have been created with {@link #TEXTURE_RT} and
     * must share the same dimensions; bgfx rejects a frame buffer whose attachments
     * disagree on size, and reports nothing useful when it does.
     *
     * @param colors  colour attachment handles, in shader output order
     * @param depth   depth attachment handle, or {@code 0xffff} for none
     * @param mips    per-attachment mip level; must be {@code colors.length} long,
     *                or null to attach mip 0 of each
     * @return the frame buffer handle, or 0xffff on failure
     */
    public static int createFrameBufferMrt(int[] colors, int depth, int[] mips) {
        int colorCount = colors == null ? 0 : colors.length;
        if (colorCount == 0) return 0xffff;
        int count = depth == 0xffff ? colorCount : colorCount + 1;
        if (count > maxFrameBufferAttachments()) return 0xffff;

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment attachments = arena.allocate((long) ATTACHMENT_SIZE * count,
                    ATTACHMENT_SIZE);
            attachments.fill((byte) 0);
            for (int i = 0; i < colorCount; i++) {
                writeAttachment(attachments, i, colors[i], mips == null ? 0 : mips[i]);
            }
            // Depth last, so colour index == shader output index.
            if (count != colorCount) writeAttachment(attachments, colorCount, depth, 0);

            return (int) createFrameBufferFromAttachment$.invokeExact(
                    count, attachments.address(), false);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * A frame buffer with a depth attachment and <b>no</b> colour attachment.
     *
     * <p>{@link #createFrameBufferMrt} refuses this case — a shadow map is written
     * by depth alone and the pack samples it as a comparison texture, so there is
     * no colour output to attach and no shader ever binds {@code [[color(0)]]}.
     * bgfx accepts a one-attachment frame buffer whose only entry is a depth
     * texture; it classifies attachments purely by format, so nothing about the
     * call needs the colour slot to exist.
     *
     * @param depth the depth texture handle; must have {@link #TEXTURE_RT}
     * @return the frame buffer handle, or 0xffff on failure
     */
    public static int createFrameBufferDepthOnly(int depth) {
        if (depth == 0xffff) return 0xffff;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment attachments = arena.allocate(ATTACHMENT_SIZE, ATTACHMENT_SIZE);
            attachments.fill((byte) 0);
            writeAttachment(attachments, 0, depth, 0);
            return (int) createFrameBufferFromAttachment$.invokeExact(
                    1, attachments.address(), false);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void destroyFrameBuffer(int frameBuffer) {
        inv(destroyFrameBuffer$, frameBuffer);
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

    /** bgfx::Attrib values, from bgfx's bgfx_attrib_t. */
    public static final int ATTRIB_POSITION = 0;
    public static final int ATTRIB_NORMAL = 1;
    public static final int ATTRIB_TANGENT = 2;
    public static final int ATTRIB_BITANGENT = 3;
    public static final int ATTRIB_COLOR0 = 4;
    public static final int ATTRIB_TEXCOORD0 = 10;

    /**
     * bgfx::AttribType values, from bgfx's bgfx_attrib_type_t.
     *
     * <p>Not the obvious ordering: {@code Float} is 6, not 2. Passing the wrong
     * element type does not fail — bgfx silently computes a different stride from
     * {@code s_attribTypeSize} and the vertex stage reads misaligned data.
     */
    public static final int ATTRIB_TYPE_INT8 = 0;
    public static final int ATTRIB_TYPE_UINT8 = 1;
    public static final int ATTRIB_TYPE_UINT10 = 2;
    public static final int ATTRIB_TYPE_INT16 = 3;
    public static final int ATTRIB_TYPE_UINT16 = 4;
    public static final int ATTRIB_TYPE_HALF = 5;
    public static final int ATTRIB_TYPE_FLOAT = 6;
    public static final int ATTRIB_TYPE_INT32 = 7;
    public static final int ATTRIB_TYPE_UINT32 = 8;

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
     * pointer and fill it in. Dynamic vertex buffers are created with a rebuilt
     * layout via {@code buildLayout}; bgfx wants a pointer to the struct, not a
     * handle.
     *
     * <p>{@code asInt} is the sixth argument of {@code bgfx_vertex_layout_add} and
     * is not optional: bgfx packs it into bit 8 of the attribute word, and the
     * Metal and GL backends both read it back to decide whether to declare an
     * integer attribute (see {@code VertexLayout::decode}). Dropping it makes
     * every integer attribute normalized, which Metal then refuses to bind to an
     * {@code int} shader input.
     */
    public static int createVertexLayout(int[] attribs, int[] counts, int[] types,
                                         boolean[] normalized, boolean[] asInt) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment layout = buildLayout(arena, attribs, counts, types, normalized, asInt);
            return (int) createVertexLayout$.invokeExact(layout.address());
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    private static MemorySegment buildLayout(Arena arena, int[] attribs, int[] counts,
                                             int[] types, boolean[] normalized,
                                             boolean[] asInt) {
        MemorySegment layout = arena.allocate(VERTEX_LAYOUT_SIZE, 8);
        layout.fill((byte) 0);
        try {
            invL(beginLayout$, layout.address(), 0 /* Noop: portable layout */);
            for (int i = 0; i < attribs.length; i++) {
                invL(addLayout$, layout.address(), attribs[i], counts[i], types[i],
                        normalized[i], asInt[i]);
            }
            invokeV(endLayout$, layout.address());
        } catch (Throwable t) {
            throw rethrow(t);
        }
        return layout;
    }

    /**
     * {@code BGFX_BUFFER_INDEX32} — declares a 32-bit index buffer.
     *
     * <p>0x1000, from bgfx's {@code defines.h}. An earlier value here was 0x0002,
     * which is not a buffer flag at all (0x2 is {@code BGFX_DEBUG_IFH}); bgfx
     * therefore read every buffer as 16-bit indices and a 32-bit index buffer
     * produced garbage geometry rather than an error.
     */
    public static final int BUFFER_INDEX32 = 0x1000;

    /**
     * {@code BGFX_BUFFER_ALLOW_RESIZE} — lets {@code update_dynamic_*} grow the
     * allocation when the new data is larger than the current size.
     */
    public static final int BUFFER_ALLOW_RESIZE = 0x0800;

    /**
     * Creates a dynamic vertex buffer initialised with {@code bytes}.
     *
     * <p>Dynamic buffers are the fix for handle exhaustion: the buffer is created
     * once and rewritten with {@link #updateDynamicVertexBuffer}, so a per-frame
     * re-upload costs no handle. The static {@code create_vertex_buffer} path
     * cannot do this — rewriting meant destroy+create, and bgfx only releases a
     * destroyed handle at the next frame boundary, so a frame that re-uploaded
     * more than {@code BGFX_CONFIG_MAX_VERTEX_BUFFERS} (4096) buffers exhausted
     * the pool and got {@code BGFX_INVALID_HANDLE} back.
     *
     * @param layout the pipeline's vertex layout, built by {@code buildLayout}
     */
    public static int createDynamicVertexBuffer(byte[] bytes, int[] attribs, int[] counts,
                                                int[] types, boolean[] normalized,
                                                boolean[] asInt, boolean allowResize) {
        return createDynamicVertexBuffer(bytes, bytes.length, attribs, counts, types,
                normalized, asInt, allowResize);
    }

    /** Sub-range form over a byte array. */
    public static int createDynamicVertexBuffer(byte[] bytes, int length,
                                                int[] attribs, int[] counts,
                                                int[] types, boolean[] normalized,
                                                boolean[] asInt, boolean allowResize) {
        long ref = allocMemory(length);
        if (ref != 0L) {
            MemorySegment.copy(bytes, 0, memoryData(ref, length),
                    ValueLayout.JAVA_BYTE, 0, length);
            return finishCreateDynamicVertexBuffer(ref, attribs, counts, types,
                    normalized, asInt, allowResize);
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment mem = arena.allocate(length, 8);
            MemorySegment.copy(bytes, 0, mem, ValueLayout.JAVA_BYTE, 0, length);
            long copied = (long) copy$.invokeExact(mem.address(), length);
            return finishCreateDynamicVertexBuffer(copied, attribs, counts, types,
                    normalized, asInt, allowResize);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Creates a dynamic vertex buffer from a direct buffer, with no Java-side copy.
     *
     * <p>Same rationale as {@link #updateDynamicVertexBuffer(int, int, ByteBuffer, int)}:
     * the staging buffer is already off-heap and natively ordered, so an
     * allocation per buffer is pure overhead.
     */
    public static int createDynamicVertexBuffer(ByteBuffer data, int length,
                                                int[] attribs, int[] counts,
                                                int[] types, boolean[] normalized,
                                                boolean[] asInt, boolean allowResize) {
        long ref = allocMemory(length);
        if (ref == 0L) {
            byte[] tmp = new byte[length];
            data.duplicate().get(0, tmp, 0, length);
            return createDynamicVertexBuffer(tmp, length, attribs, counts, types,
                    normalized, asInt, allowResize);
        }
        copyBytes(bytesFromStart(data), memoryData(ref, length), length);
        return finishCreateDynamicVertexBuffer(ref, attribs, counts, types,
                normalized, asInt, allowResize);
    }

    private static int finishCreateDynamicVertexBuffer(long mem, int[] attribs,
                                                       int[] counts, int[] types,
                                                       boolean[] normalized, boolean[] asInt,
                                                       boolean allowResize) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment layout = buildLayout(arena, attribs, counts, types, normalized, asInt);
            int flags = allowResize ? BUFFER_ALLOW_RESIZE : 0;
            return (int) createDynamicVertexBufferMem$.invokeExact(
                    mem, layout.address(), flags);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Creates an empty dynamic vertex buffer of {@code numVertices} vertices.
     *
     * <p>No data is copied and no memory blob is built, so this is the right way
     * to reserve a large slab that will be filled by later updates. It also cannot
     * trip the "Truncating dynamic vertex buffer update" assert, which the
     * memory-initialised form reaches whenever the byte length is not a multiple of
     * the stride.
     *
     * @param numVertices capacity in vertices
     * @param layout      the pipeline's vertex layout
     * @param allowResize whether bgfx may grow the allocation on a later update
     */
    public static int createEmptyDynamicVertexBuffer(int numVertices, int[] attribs,
                                                     int[] counts, int[] types,
                                                     boolean[] normalized, boolean[] asInt,
                                                     boolean allowResize) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment layout = buildLayout(arena, attribs, counts, types, normalized, asInt);
            int flags = allowResize ? BUFFER_ALLOW_RESIZE : 0;
            return (int) createDynamicVertexBufferCount$.invokeExact(
                    numVertices, layout.address(), flags);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Creates a dynamic index buffer initialised with {@code bytes}.
     *
     * @param index32 true for 32-bit indices; sets {@link #BUFFER_INDEX32}
     */
    public static int createDynamicIndexBuffer(byte[] bytes, boolean index32,
                                               boolean allowResize) {
        return createDynamicIndexBuffer(bytes, bytes.length, index32, allowResize);
    }

    /**
     * Creates a dynamic index buffer from a direct buffer, with no Java-side copy.
     *
     * <p>Same rationale as
     * {@link #createDynamicVertexBuffer(ByteBuffer, int, int[], int[], int[],
     * boolean[], boolean[], boolean)}: the staging buffer is already off-heap and
     * natively ordered, so an intermediate array is pure overhead.
     */
    public static int createDynamicIndexBuffer(ByteBuffer data, int length, boolean index32,
                                               boolean allowResize) {
        long ref = allocMemory(length);
        if (ref == 0L) {
            byte[] tmp = new byte[length];
            data.duplicate().get(0, tmp, 0, length);
            return createDynamicIndexBuffer(tmp, length, index32, allowResize);
        }
        copyBytes(bytesFromStart(data), memoryData(ref, length), length);
        return finishCreateDynamicIndexBuffer(ref, index32, allowResize);
    }

    /** Sub-range form over a byte array. */
    public static int createDynamicIndexBuffer(byte[] bytes, int length, boolean index32,
                                               boolean allowResize) {
        long ref = allocMemory(length);
        if (ref != 0L) {
            MemorySegment.copy(bytes, 0, memoryData(ref, length),
                    ValueLayout.JAVA_BYTE, 0, length);
            return finishCreateDynamicIndexBuffer(ref, index32, allowResize);
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment mem = arena.allocate(length, 8);
            MemorySegment.copy(bytes, 0, mem, ValueLayout.JAVA_BYTE, 0, length);
            long copied = (long) copy$.invokeExact(mem.address(), length);
            return finishCreateDynamicIndexBuffer(copied, index32, allowResize);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    private static int finishCreateDynamicIndexBuffer(long mem, boolean index32,
                                                      boolean allowResize) {
        try {
            int flags = (index32 ? BUFFER_INDEX32 : 0)
                    | (allowResize ? BUFFER_ALLOW_RESIZE : 0);
            return (int) createDynamicIndexBufferMem$.invokeExact(mem, flags);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Rewrites a dynamic vertex buffer in place.
     *
     * <p>Not orphaned: bgfx's Metal backend ({@code BufferMtl::update}) blits the
     * new bytes straight into the existing {@code MTL::Buffer} without allocating
     * a replacement. So if one buffer is written, drawn, written again and drawn
     * again within a single frame, both draws see the <em>final</em> contents —
     * the update is a command in the same buffer that executes before every draw
     * of the frame. Callers must not rely on write-then-draw ordering for a buffer
     * they rewrite in the same frame; give each such use its own buffer, or stage
     * the data into a transient buffer instead.
     *
     * @param startVertex first vertex to overwrite
     */
    public static void updateDynamicVertexBuffer(int handle, int startVertex, byte[] bytes) {
        updateDynamicVertexBuffer(handle, startVertex, bytes, 0, bytes.length);
    }

    /** Sub-range form; {@code offset}/{@code length} select inside {@code bytes}. */
    public static void updateDynamicVertexBuffer(int handle, int startVertex,
                                                 byte[] bytes, int offset, int length) {
        if (length <= 0) return;
        long ref = allocMemory(length);
        if (ref == 0L) {
            // No bgfx_alloc: fall back to the two-copy path.
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment mem = arena.allocate(length, 8);
                MemorySegment.copy(bytes, offset, mem, ValueLayout.JAVA_BYTE, 0, length);
                long copied = (long) copy$.invokeExact(mem.address(), length);
                updateDynamicVertexBuffer$.invokeExact(handle, startVertex, copied);
            } catch (Throwable t) {
                throw rethrow(t);
            }
            return;
        }
        MemorySegment.copy(bytes, offset, memoryData(ref, length),
                ValueLayout.JAVA_BYTE, 0, length);
        try {
            updateDynamicVertexBuffer$.invokeExact(handle, startVertex, ref);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Uploads straight out of a direct {@link ByteBuffer}, with no Java-side copy.
     *
     * <p>This is the path that matters: the caller's staging buffer is already
     * off-heap and natively ordered, so the only transfer needed is into bgfx's
     * blob. Copying it into a {@code byte[]} first — as the array form forces —
     * allocates and copies a full mesh per upload, which JFR measured at 16.8% of
     * all sampled allocation while the client simply stood still in a world.
     *
     * <p>{@code length} is explicit rather than {@code data.remaining()}: the
     * staging buffer is reused and its limit is not a reliable statement of how much
     * of it holds live geometry.
     */
    public static void updateDynamicVertexBuffer(int handle, int startVertex,
                                                 ByteBuffer data, int length) {
        if (length <= 0) return;
        long ref = allocMemory(length);
        if (ref == 0L) {
            byte[] tmp = new byte[length];
            data.duplicate().get(0, tmp, 0, length);
            updateDynamicVertexBuffer(handle, startVertex, tmp, 0, length);
            return;
        }
        // One copy: direct buffer -> bgfx blob, with no array involved. The helper
        // rewinds the position, because ofBuffer would otherwise start there.
        copyBytes(bytesFromStart(data), memoryData(ref, length), length);
        try {
            updateDynamicVertexBuffer$.invokeExact(handle, startVertex, ref);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Rewrites a dynamic index buffer in place; see {@link #updateDynamicVertexBuffer}. */
    public static void updateDynamicIndexBuffer(int handle, int startIndex, byte[] bytes) {
        updateDynamicIndexBuffer(handle, startIndex, bytes, 0, bytes.length);
    }

    /**
     * Uploads straight out of a direct {@link ByteBuffer}; see
     * {@link #updateDynamicVertexBuffer(int, int, ByteBuffer, int)}.
     */
    public static void updateDynamicIndexBuffer(int handle, int startIndex,
                                                ByteBuffer data, int length) {
        if (length <= 0) return;
        long ref = allocMemory(length);
        if (ref == 0L) {
            byte[] tmp = new byte[length];
            data.duplicate().get(0, tmp, 0, length);
            updateDynamicIndexBuffer(handle, startIndex, tmp, 0, length);
            return;
        }
        copyBytes(bytesFromStart(data), memoryData(ref, length), length);
        try {
            updateDynamicIndexBuffer$.invokeExact(handle, startIndex, ref);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Sub-range form; {@code offset}/{@code length} select inside {@code bytes}. */
    public static void updateDynamicIndexBuffer(int handle, int startIndex,
                                                byte[] bytes, int offset, int length) {
        if (length <= 0) return;
        long ref = allocMemory(length);
        if (ref == 0L) {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment mem = arena.allocate(length, 8);
                MemorySegment.copy(bytes, offset, mem, ValueLayout.JAVA_BYTE, 0, length);
                long copied = (long) copy$.invokeExact(mem.address(), length);
                updateDynamicIndexBuffer$.invokeExact(handle, startIndex, copied);
            } catch (Throwable t) {
                throw rethrow(t);
            }
            return;
        }
        MemorySegment.copy(bytes, offset, memoryData(ref, length),
                ValueLayout.JAVA_BYTE, 0, length);
        try {
            updateDynamicIndexBuffer$.invokeExact(handle, startIndex, ref);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void destroyDynamicVertexBuffer(int handle) {
        inv(destroyDynamicVertexBuffer$, handle);
    }

    public static void destroyDynamicIndexBuffer(int handle) {
        inv(destroyDynamicIndexBuffer$, handle);
    }

    /** Binds a dynamic vertex buffer for the next submit. */
    public static void setDynamicVertexBuffer(int stream, int handle, int startVertex,
                                              int numVertices) {
        inv(setDynamicVertexBuffer$, stream, handle, startVertex, numVertices);
    }

    /** Binds a dynamic index buffer for the next submit. */
    public static void setDynamicIndexBuffer(int handle, int firstIndex, int numIndices) {
        inv(setDynamicIndexBuffer$, handle, firstIndex, numIndices);
    }

    /**
     * Reads the live pool occupancy from {@code bgfx_get_stats}.
     *
     * <p>Returns {@code {dynamicIndex, dynamicVertex, frameBuffers, vertexLayouts}}.
     * Each has a hard cap (4096 for the buffer pools, 64 for vertex layouts); a
     * value at the cap means the next allocation returns
     * {@code BGFX_INVALID_HANDLE} and draws start reading stale streams.
     */
    public static int[] poolStats() {
        try {
            return poolStats((long) getStats$.invokeExact());
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@link #poolStats()} over an already-fetched {@link #stats()} pointer. */
    public static int[] poolStats(long stats) {
        if (stats == 0) return new int[]{0, 0, 0, 0};
        MemorySegment st = MemorySegment.ofAddress(stats).reinterpret(STATS_SIZE);
        return new int[]{
                st.get(ValueLayout.JAVA_SHORT, STATS_OFF_NUM_DYNAMIC_INDEX_BUFFERS) & 0xffff,
                st.get(ValueLayout.JAVA_SHORT, STATS_OFF_NUM_DYNAMIC_VERTEX_BUFFERS) & 0xffff,
                st.get(ValueLayout.JAVA_SHORT, STATS_OFF_NUM_FRAME_BUFFERS) & 0xffff,
                st.get(ValueLayout.JAVA_SHORT, STATS_OFF_NUM_VERTEX_LAYOUTS) & 0xffff,
        };
    }

    /**
     * Frame timings from {@code bgfx_get_stats}, in milliseconds.
     *
     * <p>Returns {@code {cpuFrame, cpuSubmit, gpuFrame, waitRender, waitSubmit}}.
     * These answer a question no frame-rate number can: whether a slow frame is the
     * CPU issuing work or the GPU executing it. Both are milliseconds — the two raw
     * pairs are in different ticks, so each is divided by its own frequency here
     * rather than by a shared constant.
     *
     * <ul>
     *   <li>{@code cpuFrame} — wall time between two {@code bgfx_frame} calls, i.e.
     *       the whole frame as bgfx sees it.</li>
     *   <li>{@code cpuSubmit} — the render thread's draw-submission window
     *       ({@code cpuTimeBegin..cpuTimeEnd}). <b>This is the number that falls
     *       when draw calls are batched.</b></li>
     *   <li>{@code gpuFrame} — GPU execution time. Unmoved by batching; this is the
     *       fill-rate / overdraw figure.</li>
     *   <li>{@code waitRender}, {@code waitSubmit} — the game thread blocked on the
     *       backend. High values mean the GPU is the limit and the CPU is idling
     *       waiting for it.</li>
     * </ul>
     *
     * <p>An all-zero result is normal on a frame where bgfx has no timing yet (the
     * GPU timer reports one frame behind). Frequencies of 0 are treated as
     * "unavailable" rather than divided by.
     */
    public static double[] frameTimingsMs() {
        try {
            return frameTimingsMs((long) getStats$.invokeExact());
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * {@link #frameTimingsMs()} over an already-fetched {@link #stats()} pointer.
     *
     * <p>{@code bgfx_get_stats} is a per-frame pointer, so a caller that needs both
     * the counters and the timings should fetch it once. Two calls would be two
     * downcalls per frame for the same struct, and — if the frame boundary fell
     * between them — two different frames' numbers in one log line.
     */
    public static double[] frameTimingsMs(long stats) {
        try {
            if (stats == 0) return new double[]{0, 0, 0, 0, 0};
            MemorySegment st = MemorySegment.ofAddress(stats).reinterpret(STATS_SIZE);

            long cpuFreq = st.get(ValueLayout.JAVA_LONG, STATS_OFF_CPU_TIMER_FREQ);
            long cpuBegin = st.get(ValueLayout.JAVA_LONG, STATS_OFF_CPU_TIME_BEGIN);
            long cpuEnd = st.get(ValueLayout.JAVA_LONG, STATS_OFF_CPU_TIME_END);
            long gpuFreq = st.get(ValueLayout.JAVA_LONG, STATS_OFF_GPU_TIMER_FREQ);
            long gpuBegin = st.get(ValueLayout.JAVA_LONG, STATS_OFF_GPU_TIME_BEGIN);
            long gpuEnd = st.get(ValueLayout.JAVA_LONG, STATS_OFF_GPU_TIME_END);

            double cpuFrame = cpuFreq > 0
                    ? 1000.0 * st.get(ValueLayout.JAVA_LONG, STATS_OFF_CPU_TIME_FRAME) / cpuFreq
                    : 0.0;
            double cpuSubmit = cpuFreq > 0 ? 1000.0 * (cpuEnd - cpuBegin) / cpuFreq : 0.0;
            double gpuFrame = gpuFreq > 0 ? 1000.0 * (gpuEnd - gpuBegin) / gpuFreq : 0.0;
            // These two are already in CPU ticks.
            double waitRender = cpuFreq > 0
                    ? 1000.0 * st.get(ValueLayout.JAVA_LONG, STATS_OFF_WAIT_RENDER) / cpuFreq
                    : 0.0;
            double waitSubmit = cpuFreq > 0
                    ? 1000.0 * st.get(ValueLayout.JAVA_LONG, STATS_OFF_WAIT_SUBMIT) / cpuFreq
                    : 0.0;
            return new double[]{cpuFrame, cpuSubmit, gpuFrame, waitRender, waitSubmit};
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void destroyTexture(int handle) { inv(destroyTexture$, handle); }

    /**
     * Uploads a sub-rectangle of pixels into an existing 2D texture.
     *
     * <p>{@code mem} must be a {@code bgfx::Memory*} from {@link #copy}, not a raw
     * pointer: bgfx reads a size header from it. {@code pitch} is bytes per row of
     * the source data.
     */
    public static void updateTexture2D(int handle, int layer, int mip,
                                       int x, int y, int width, int height,
                                       long mem, int pitch) {
        try {
            updateTexture2D$.invokeExact(handle, layer, mip, x, y, width, height, mem, pitch);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Copies a byte array into a bgfx-owned {@code Memory*} — one copy.
     *
     * <p>The earlier implementation allocated a confined {@code Arena}, copied the
     * array into it, then called {@code bgfx_copy}, which allocates again and
     * memcpys a second time. That is two full copies plus an arena lifecycle for
     * every texture upload and every buffer update.
     *
     * <p>{@code bgfx_alloc} returns the destination directly, so the bytes are
     * written once. The returned {@code Memory*} carries a size header at a
     * negative offset from {@code data}; {@code memoryData} exposes that data
     * pointer for the caller to fill.
     *
     * <p>Falls back to {@link #copy} when the native predates {@code bgfx_alloc},
     * which is the only way this can differ in behaviour.
     */
    public static long allocMemory(int size) {
        if (alloc$ == null) return 0L;
        try {
            return (long) alloc$.invokeExact(size);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }


    /**
     * Copies {@code length} bytes from a segment-backed source into a bgfx blob.
     *
     * <p>Not {@code MemorySegment.copy(src, 0, dst, JAVA_BYTE, 0, n)}: that overload
     * takes the fast "array copy" path and throws
     * {@code IllegalArgumentException: Not a supported array class} for a segment
     * backed by a direct {@link ByteBuffer}, which is exactly the staging buffer this
     * path exists to avoid copying. {@code copyFrom} has no such restriction.
     */
    private static void copyBytes(MemorySegment src, MemorySegment dst, int length) {
        if (length <= 0) return;
        dst.asSlice(0, length).copyFrom(src.asSlice(0, length));
    }

    /**
     * A segment over the first {@code length} bytes of {@code data}, from index 0.
     *
     * <p>{@code MemorySegment.ofBuffer} starts at the buffer's <b>position</b> and
     * ends at its limit (verified: a buffer with position 8 yields a segment whose
     * index 0 is byte 8). Every caller here means "the bytes from the start of the
     * staging buffer", so the position must be reset first — otherwise a buffer
     * someone left mid-way would silently upload a shifted copy of the mesh.
     */
    private static MemorySegment bytesFromStart(ByteBuffer data) {
        ByteBuffer view = data.duplicate();
        view.clear();
        return MemorySegment.ofBuffer(view);
    }

    /**
     * The {@code data} pointer of a {@code bgfx::Memory}.
     *
     * <p>The struct is {@code { uint8_t* data, uint32_t size; }} and bgfx allocates
     * it immediately before the payload, so {@code data} is the first pointer-sized
     * field of the block the handle points at.
     */
    public static MemorySegment memoryData(long memoryPtr, int size) {
        MemorySegment header = MemorySegment.ofAddress(memoryPtr).reinterpret(16);
        long data = header.get(ValueLayout.JAVA_LONG, 0);
        return MemorySegment.ofAddress(data).reinterpret(Math.max(1, size));
    }

    /** Wraps a byte array in a bgfx Memory*, single-copy when {@code bgfx_alloc} exists. */
    public static long memory(byte[] bytes) {
        long blob = allocMemory(bytes.length);
        if (blob != 0L) {
            MemorySegment.copy(bytes, 0, memoryData(blob, bytes.length),
                    ValueLayout.JAVA_BYTE, 0, bytes.length);
            return blob;
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment mem = arena.allocate(bytes.length, 8);
            MemorySegment.copy(bytes, 0, mem, ValueLayout.JAVA_BYTE, 0, bytes.length);
            return (long) copy$.invokeExact(mem.address(), bytes.length);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // BGFX_DEBUG_* flags, from bgfx's defines.h. The values are not sequential
    // in the order you would guess, and getting one wrong is not cosmetic:
    // BGFX_DEBUG_IFH (0x2) makes the Metal backend skip the whole render loop,
    // clears included, so using it here silently disables all output.
    public static final int DEBUG_NONE = 0x00000000;
    public static final int DEBUG_WIREFRAME = 0x00000001;
    public static final int DEBUG_IFH = 0x00000002;
    public static final int DEBUG_STATS = 0x00000004;
    /** Enables the built-in debug text overlay (font shader + atlas). */
    public static final int DEBUG_TEXT = 0x00000008;
    public static final int DEBUG_PROFILER = 0x00000010;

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

    /**
     * Copies a texture region back to CPU memory.
     *
     * <p>Requires the texture be created with {@code BGFX_TEXTURE_READ_BACK}, which
     * is why this is diagnostic-only: the regular textures are not created that
     * way, and adding the flag to every one would cost bandwidth on the sample
     * path.
     *
     * <p>The return value is <b>the frame number at which the data becomes
     * readable</b>, not a 0/nonzero pending flag. bgfx computes it as
     * {@code m_submit->m_frameNum + 2} (see {@code bgfx_p.h}), so it is never 0;
     * callers must compare it against the numbers {@code bgfx_frame} returns.
     * See {@link #beginTextureDump}.
     *
     * @param region a 24-byte {@code bgfx_texture_region_t}
     * @return the frame number the read becomes readable on
     */
    public static int readTexture(MemorySegment region, MemorySegment out) {
        if (readTexture$ == null) {
            throw new UnsupportedOperationException("bgfx_read_texture is not exported");
        }
        try {
            return (int) readTexture$.invokeExact(region.address(), out.address());
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** {@code sizeof(bgfx_texture_region_t)}: handle(2) mip(1) pad x/y(4) z/w/h/depth(8). */
    public static final int TEXTURE_REGION_SIZE = 24;
    public static final int TEXREG_OFF_HANDLE = 0;
    public static final int TEXREG_OFF_MIP = 2;
    public static final int TEXREG_OFF_X = 4;
    public static final int TEXREG_OFF_Y = 6;
    public static final int TEXREG_OFF_Z = 8;
    public static final int TEXREG_OFF_WIDTH = 10;
    public static final int TEXREG_OFF_HEIGHT = 12;
    public static final int TEXREG_OFF_DEPTH = 14;

    /** {@code BGFX_TEXTURE_READ_BACK} — required for {@link #readTexture} to work. */
    public static final long TEXTURE_READ_BACK = 0x0000800000000000L;

    /** {@code BGFX_TEXTURE_BLIT_DST} — required as a blit destination. */
    public static final long TEXTURE_BLIT_DST = 0x0000400000000000L;

    /**
     * GPU-side copy of a texture region into another texture region.
     *
     * <p>Submits inside {@code view}; bgfx orders blits before draws within a view.
     * Both regions are 24-byte {@code bgfx_texture_region_t} structs — use
     * {@link #writeTextureRegion} to fill them so the field offsets stay in one
     * place. This is what {@code CommandEncoder.copyTextureToTexture} maps onto;
     * without it a texture-to-texture copy is silently dropped.
     */
    public static void blit(int view, MemorySegment dst, MemorySegment src) {
        try {
            blit$.invokeExact(view, dst.address(), src.address());
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Fills one {@code bgfx_texture_region_t} at {@code base}.
     *
     * <p>Layout from the C header: handle(u16) mip(u8) pad x(u16) y(u16) z(u16)
     * width(u16) height(u16) depth(u16) — 24 bytes with alignment padding. The two
     * bytes after {@code mip} are padding, so the 16-bit fields after them sit at
     * even offsets; writing through the constants keeps that explicit rather than
     * relying on a hand-computed byte count.
     */
    public static void writeTextureRegion(MemorySegment base, long at, int texture,
                                          int mip, int x, int y, int z,
                                          int width, int height, int depth) {
        base.set(ValueLayout.JAVA_SHORT, at + TEXREG_OFF_HANDLE, (short) texture);
        base.set(ValueLayout.JAVA_BYTE, at + TEXREG_OFF_MIP, (byte) mip);
        base.set(ValueLayout.JAVA_SHORT, at + TEXREG_OFF_X, (short) x);
        base.set(ValueLayout.JAVA_SHORT, at + TEXREG_OFF_Y, (short) y);
        base.set(ValueLayout.JAVA_SHORT, at + TEXREG_OFF_Z, (short) z);
        base.set(ValueLayout.JAVA_SHORT, at + TEXREG_OFF_WIDTH, (short) width);
        base.set(ValueLayout.JAVA_SHORT, at + TEXREG_OFF_HEIGHT, (short) height);
        base.set(ValueLayout.JAVA_SHORT, at + TEXREG_OFF_DEPTH, (short) depth);
    }

    public static void setVertexCount(int count) {
        try {
            setVertexCount$.invokeExact(count);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** State for an in-flight atlas dump; see {@link #beginTextureDump}. */
    private static int dumpStaging = 0xffff;
    private static int dumpWidth, dumpHeight;
    private static java.nio.file.Path dumpPath;
    private static MemorySegment dumpRegion, dumpPixels;
    private static Arena dumpArena;
    private static final int DUMP_STAGING_SIZE = TEXTURE_REGION_SIZE;

    /**
     * Frame number at which the in-flight read's data becomes readable.
     *
     * <p>{@code bgfx_read_texture} returns the frame number <em>when the result
     * will be available</em> ({@code m_submit->m_frameNum + 2}), never 0 — so the
     * earlier "poll returns 0 while pending" contract was wrong and made the dump
     * declare success on its first poll, writing the still-zero staging buffer.
     * The completion test is instead "a {@code bgfx_frame} has since returned a
     * number &ge; this".
     */
    private static int dumpReadyFrame;

    /** Last frame number returned by {@code bgfx_frame}; see {@link #dumpReadyFrame}. */
    private static int lastFrameNum = -1;

    /**
     * Starts a texture dump: creates the CPU-readable staging texture, issues the
     * GPU blit that fills it, and queues the read-back.
     *
     * <p>Split from {@link #pollTextureDump} because bgfx's read-back is
     * asynchronous and only advances on {@code bgfx_frame}. The blit and the read
     * are both queued here; the read executes after the blit in the same command
     * buffer, and its data becomes readable at the frame number it returns.
     *
     * <p>That return value is critical and was previously mishandled. {@code
     * bgfx_read_texture} returns the frame number <em>when the data will be
     * available</em> ({@code m_submit->m_frameNum + 2} in {@code bgfx_p.h}), not
     * 0-while-pending. Treating nonzero as "done" made the dump write the staging
     * buffer on the very next poll, before the GPU had filled it, so every dump —
     * including the control font atlas that provably has content — read as all
     * zeros. The completion test now compares against the frame numbers that
     * {@code bgfx_frame} itself returns.
     *
     * @return true when the dump was started
     */
    public static boolean beginTextureDump(int source, int width, int height,
                                           int viewId, java.nio.file.Path out) {
        if (source == 0 || source == 0xffff || readTexture$ == null) return false;
        if (dumpStaging != 0xffff) return false;   // one at a time

        int staging = createTexture2D(width, height, false, 1, TEXTURE_FORMAT_RGBA8,
                TEXTURE_BLIT_DST | TEXTURE_READ_BACK, 0L);
        if (staging == 0xffff || staging == 0) {
            System.err.printf("atlas dump: staging texture rejected%n");
            return false;
        }

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment regions = arena.allocate((long) TEXTURE_REGION_SIZE * 2, 8);
            regions.fill((byte) 0);
            writeTextureRegion(regions, 0, staging, 0, 0, 0, 0, width, height, 1);
            writeTextureRegion(regions, TEXTURE_REGION_SIZE, source, 0, 0, 0, 0, width, height, 1);
            blit(viewId, regions.asSlice(0, TEXTURE_REGION_SIZE),
                    regions.asSlice(TEXTURE_REGION_SIZE, TEXTURE_REGION_SIZE));
        }

        dumpStaging = staging;
        dumpWidth = width;
        dumpHeight = height;
        dumpPath = out;
        dumpArena = Arena.ofShared();
        dumpRegion = dumpArena.allocate(DUMP_STAGING_SIZE, 8);
        dumpRegion.fill((byte) 0);
        writeTextureRegion(dumpRegion, 0, staging, 0, 0, 0, 0, width, height, 1);
        dumpPixels = dumpArena.allocate((long) width * height * 4, 8);
        dumpPixels.fill((byte) 0);

        // Queue the read now; it returns the frame number the data lands on.
        dumpReadyFrame = readTexture(dumpRegion, dumpPixels);
        return true;
    }

    /**
     * Polls an in-flight dump, writing the TGA and cleaning up when it completes.
     *
     * @return {@code 1} when the file was written, {@code 0} while still pending,
     *         {@code -1} on failure (the dump state is reset on both 1 and -1)
     */
    public static int pollTextureDump() {
        if (dumpStaging == 0xffff) return -1;

        // The read's data is only valid once bgfx_frame has advanced to the frame
        // number bgfx_read_texture reported. See beginTextureDump for why this is
        // a frame comparison rather than a "returned 0?" test.
        if (lastFrameNum < dumpReadyFrame) return 0;

        writeTga(dumpPath, dumpWidth, dumpHeight,
                dumpPixels.asSlice(0, (long) dumpWidth * dumpHeight * 4)
                        .toArray(ValueLayout.JAVA_BYTE));
        resetDump();
        return 1;
    }

    /** Releases the staging texture and per-dump scratch state. */
    public static void resetDump() {
        if (dumpStaging != 0xffff) {
            destroyTexture(dumpStaging);
            dumpStaging = 0xffff;
        }
        if (dumpArena != null) {
            dumpArena.close();
            dumpArena = null;
        }
        dumpRegion = null;
        dumpPixels = null;
    }

    /** Writes a 32-bit BGRA/RGBA little-endian pixel block as a TGA. */
    private static void writeTga(java.nio.file.Path out, int width, int height, byte[] rgba) {
        try {
            byte[] header = new byte[18];
            header[2] = 2;                       // uncompressed true-colour
            header[12] = (byte) (width & 0xff);
            header[13] = (byte) ((width >> 8) & 0xff);
            header[14] = (byte) (height & 0xff);
            header[15] = (byte) ((height >> 8) & 0xff);
            header[16] = 32;                     // bits per pixel
            header[17] = 0x28;                   // 8 alpha bits, origin top-left
            // TGA stores BGRA; bgfx RGBA8 readback is RGBA, so swap R and B.
            byte[] bgra = new byte[rgba.length];
            for (int i = 0; i + 3 < rgba.length; i += 4) {
                bgra[i] = rgba[i + 2];
                bgra[i + 1] = rgba[i + 1];
                bgra[i + 2] = rgba[i];
                bgra[i + 3] = rgba[i + 3];
            }
            try (var os = java.nio.file.Files.newOutputStream(
                    java.nio.file.Path.of(out + ".tga"))) {
                os.write(header);
                os.write(bgra);
            }
        } catch (java.io.IOException e) {
            System.err.printf("atlas dump: write failed: %s%n", e);
        }
    }

    /** bgfx handle count for a pool at or above which we warn; see {@link #poolStats}. */
    public static final int POOL_STAT_SIZE = 512;

    public static void setInstanceCount(int count) {
        try {
            setInstanceCount$.invokeExact(count);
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

    /**
     * Wraps a raw native address in a bgfx {@code Memory*}.
     *
     * <p>For data that is already off-heap and does not need a Java array copy,
     * such as a {@code NativeImage}'s pixel buffer. The source must stay alive
     * until the next {@code bgfx_frame}, which is exactly how {@code
     * writeToTexture} is used: vanilla uploads and then renders in the same frame.
     */
    public static long copy(long address, int size) {
        try {
            return (long) copy$.invokeExact(address, size);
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

    /**
     * True when NDC depth spans [-1,1] (GL convention) rather than [0,1] (D3D/Metal).
     *
     * <p>Vanilla always emits GL-convention projections, so a backend reporting
     * {@code false} needs the depth row rescaled. {@link BgfxRenderPass}
     * applies that; exposing the flag lets the check be an assertion rather than
     * a guess.
     */
    public static boolean homogeneousDepth() {
        try {
            long caps = (long) getCaps$.invokeExact();
            if (caps == 0) return true;
            return MemorySegment.ofAddress(caps).reinterpret(CAPS_SIZE)
                    .get(ValueLayout.JAVA_BOOLEAN, CAPS_OFF_HOMOGENEOUS_DEPTH);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** True when clip-space Y points up (GL) rather than down (D3D). */
    public static boolean originBottomLeft() {
        try {
            long caps = (long) getCaps$.invokeExact();
            if (caps == 0) return true;
            return MemorySegment.ofAddress(caps).reinterpret(CAPS_SIZE)
                    .get(ValueLayout.JAVA_BOOLEAN, CAPS_OFF_ORIGIN_BOTTOM_LEFT);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Maximum frame-buffer colour attachments; a 3D pass needs at least 1 + depth. */
    public static int maxFrameBufferAttachments() {
        try {
            long caps = (long) getCaps$.invokeExact();
            if (caps == 0) return 0;
            return MemorySegment.ofAddress(caps).reinterpret(CAPS_SIZE)
                    .get(ValueLayout.JAVA_INT,
                            CAPS_OFF_LIMITS + CAPS_LIMITS_OFF_MAX_FB_ATTACHMENTS);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Maximum vertex streams bgfx will bind for one draw. */
    public static int maxVertexStreams() {
        try {
            long caps = (long) getCaps$.invokeExact();
            if (caps == 0) return 0;
            return MemorySegment.ofAddress(caps).reinterpret(CAPS_SIZE)
                    .get(ValueLayout.JAVA_INT,
                            CAPS_OFF_LIMITS + CAPS_LIMITS_OFF_MAX_VERTEX_STREAMS);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Everything a 3D bring-up needs to know about the backend, as one line.
     *
     * <p>Depth convention and Y origin are the two capabilities that silently
     * produce a black or upside-down world, so they are printed rather than
     * inferred.
     */
    public static String describeCaps() {
        return "renderer=" + rendererName()
                + " homogeneousDepth=" + homogeneousDepth()
                + " originBottomLeft=" + originBottomLeft()
                + " maxTextureSize=" + maxTextureSize()
                + " maxFbAttachments=" + maxFrameBufferAttachments()
                + " maxVertexStreams=" + maxVertexStreams();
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

    private static long invL(MethodHandle h, long a, int b, int c, int d,
                             boolean e, boolean f) {
        try {
            return (long) h.invokeExact(a, b, c, d, e, f);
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
