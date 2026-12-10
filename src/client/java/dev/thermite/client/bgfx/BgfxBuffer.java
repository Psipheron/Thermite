package dev.thermite.client.bgfx;

import com.mojang.blaze3d.buffers.GpuBuffer;
import dev.thermite.client.bgfx.ffm.BgfxNative;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;

/**
 * A bgfx-backed buffer.
 *
 * <h2>Two allocation strategies, chosen by usage</h2>
 *
 * <p><b>Chunk vertex buffers</b> ({@code USAGE_VERTEX}) are suballocated from a
 * shared {@link ChunkVertexArena} rather than owning a bgfx handle. This is not an
 * optimisation: vanilla creates one vertex buffer per section per layer, and
 * section count scales with render distance squared, so RD 16 needs ~26,000
 * buffers against a fixed pool of 4096. Measured 178,286 rejected allocations, and
 * the terrain that failed to allocate is exactly what stopped drawing. See
 * {@link ChunkVertexArena} for why slabs rather than one growable buffer.
 *
 * <p><b>Everything else</b> — uniform rings, the shared quad index buffer,
 * per-section translucent index buffers — owns a dynamic bgfx buffer and updates
 * it in place. Those are few in number (single digits to low tens) and are
 * rewritten every frame, which is exactly what a dynamic buffer is for.
 *
 * <h2>Staging is released after upload</h2>
 *
 * <p>A buffer that is never mapped and never read back does not need to retain its
 * CPU copy: chunk geometry is written once and then only referenced. Dropping the
 * staging array after upload is what keeps Java heap from scaling with section
 * count. It is reallocated lazily if a later write needs it again, so the
 * behaviour stays correct either way — only the footprint changes.
 *
 * <h2>Not orphaned: why ordering matters</h2>
 *
 * <p>{@code bgfx_update_dynamic_vertex_buffer} does not double-buffer. On Metal,
 * {@code BufferMtl::update} blits into the existing {@code MTL::Buffer}, and the
 * update is a command that runs before every draw of the frame. A buffer written,
 * drawn, rewritten and drawn again in one frame would have <em>both</em> draws read
 * the final contents. {@link #lastUsedFrame} detects that case and allocates a
 * fresh buffer instead of updating, which restores ordering.
 *
 * <p>The window for arena-backed vertices is {@code FRAMES_IN_FLIGHT} (3), matching
 * {@link ChunkVertexArena}: a range whose buffer is rebuilt while a recorded draw
 * can still reference it is released and re-taken rather than overwritten in place.
 * Getting this wrong is invisible from the API — the draw is submitted and simply
 * rasterises another mesh's vertices, which is why geometry appeared displaced,
 * skewed or rotated, and why anything rebuilt every frame (entities, F3+B hitbox
 * lines) never drew correctly.
 *
 * <p>Owned buffers (index buffers, uniform rings) still use a one-frame window.
 * They are rewritten repeatedly — translucent sections re-sort their index buffer as
 * the camera moves — so deferring by three frames would allocate a fresh Metal
 * buffer per section per frame, a cost that has not been measured.
 *
 * <h2>Handle sentinel</h2>
 *
 * <p>Invalid is {@link BgfxNative#INVALID_HANDLE} ({@code 0xFFFF}), never 0.
 * bgfx's {@code HandleAlloc} hands out {@code 0} first, so 0 is a valid handle.
 */
public final class BgfxBuffer extends GpuBuffer {

    private static final Logger LOG = LoggerFactory.getLogger("thermite/buffer");

    /**
     * Live/created/closed counts, so a leak is visible without a profiler.
     *
     * <p>The question these answer is whether vanilla ever closes the buffers it
     * creates. A buffer that is created and never closed holds its arena range
     * forever, because {@code close()} is the only path that calls
     * {@code freeArenaRange}. If {@code created} climbs while {@code closed} stays
     * flat, the arena is being filled with abandoned geometry and will eventually
     * refuse every allocation — which presents as a whole class of draws vanishing
     * at once rather than one mesh misrendering.
     */
    static final java.util.concurrent.atomic.AtomicLong CREATED =
            new java.util.concurrent.atomic.AtomicLong();
    static final java.util.concurrent.atomic.AtomicLong CLOSED =
            new java.util.concurrent.atomic.AtomicLong();

    /** True for buffers whose geometry is chunk vertex data. */
    private final boolean arenaBacked;

    private boolean closed;

    /** Owned bgfx handle, {@link BgfxNative#INVALID_HANDLE} when arena-backed. */
    int handle = BgfxNative.INVALID_HANDLE;

    /** Arena range, null for handle-backed buffers. */
    private ChunkVertexArena.Range range;

    /**
     * The {@code range} this buffer used {@code 1..n} frames ago.
     *
     * <p>Only used by buffers that are rebuilt every frame — inventory and hand
     * item models, entity meshes. See {@link #uploadVertex} for why a rotating
     * ring of {@link ChunkVertexArena#framesInFlight()} ranges is what keeps those
     * from consuming fresh arena space on every frame.
     *
     * <p>Each slot is (range, frame it was superseded). A slot may only be reused
     * once that frame has aged past the in-flight window.
     */
    private ChunkVertexArena.Range[] retired;
    private long[] retiredFrame;
    private int retiredNext;

    /** True when {@link #handle} is an index buffer; false for vertex / arena. */
    boolean isIndex;

    /** 32-bit indices when {@link #isIndex}; fixed at creation. */
    boolean index32;

    /** True once the buffer has somewhere to live (handle or arena range). */
    boolean uploaded;

    /**
     * {@code BgfxContext.framesPresented()} when this buffer was last bound for a
     * draw; -1 when never.
     *
     * <p>Used to detect "already drawn this frame", which forces a fresh
     * allocation rather than an in-place update. See the class comment.
     */
    private long lastUsedFrame = -1;

    /** True when the CPU copy holds bytes the GPU has not seen. */
    private boolean dirty;

    /** Staging copy; null once released after upload, or never allocated. */
    ByteBuffer staging;

    public BgfxBuffer(int usage, long size, ByteBuffer initial) {
        super(usage, size);
        // Chunk geometry: one buffer per section per layer, thousands live at
        // once. These must come from the arena or the bgfx pool overflows.
        this.arenaBacked = (usage & USAGE_VERTEX) != 0;
        this.staging = allocateStaging(initial, size);
        CREATED.incrementAndGet();
    }

    /**
     * Allocates the CPU copy in native byte order.
     *
     * <p>Native order is load-bearing, not a micro-optimisation. Vanilla fills
     * uniform buffers by writing floats straight into the buffer returned by
     * {@code mapBuffer} and relies on that being nativeOrder, which is what LWJGL
     * hands back from {@code glMapBuffer}. {@code ByteBuffer.allocateDirect}
     * defaults to BIG_ENDIAN, so a uniform buffer would receive every float
     * byte-swapped — 1.0f lands as a denormal, a ModelViewMat of denormals
     * collapses every vertex to the origin, and the draw is submitted but
     * rasterises nothing.
     *
     * <p>{@code duplicate()}/{@code slice()} reset the order to BIG_ENDIAN
     * regardless of the parent, so it is re-applied after every duplicate — here
     * and again in {@code BgfxCommandEncoder.mapBuffer}.
     *
     * <h2>The initial data is copied, never aliased</h2>
     *
     * <p>{@code duplicate()} is not enough when {@code initial} is vanilla's own
     * buffer. Vanilla keeps ownership of the {@link ByteBuffer} it hands to
     * {@code createBuffer} and frees it once the buffer is closed; a duplicate is
     * only a second view of the same native memory, so it becomes a dangling
     * pointer the moment vanilla releases it. Reading it afterwards faults inside
     * {@code Unsafe.copyMemory}:
     *
     * <pre>
     *   java.lang.InternalError: a fault occurred in an unsafe memory access operation
     *     at java.nio.ByteBuffer.getArray
     *     at BgfxBuffer.stagedBytes
     *     at BgfxBuffer.uploadVertex
     * </pre>
     *
     * <p>That is an intermittent crash rather than a deterministic one, because it
     * needs vanilla to close the source buffer before this one is uploaded — which
     * is why it survived several long runs. Copying severs the lifetime tie.
     */
    private static ByteBuffer allocateStaging(ByteBuffer initial, long size) {
        int capacity = (int) Math.min(size, Integer.MAX_VALUE - 8);
        ByteBuffer staging = ByteBuffer.allocateDirect(Math.max(1, capacity))
                .order(java.nio.ByteOrder.nativeOrder());
        if (initial != null) {
            // Copy from the start of the caller's buffer, matching the previous
            // behaviour: stagedBytes() always reads from index 0 regardless of
            // where the source's position happened to be.
            ByteBuffer src = initial.duplicate();
            src.clear();
            src.limit(Math.min(capacity, src.capacity()));
            staging.put(src);
            staging.clear();
        }
        return staging;
    }

    /** True when geometry for this buffer lives in the shared chunk arena. */
    boolean arenaBacked() { return arenaBacked; }

    /** True when this buffer has somewhere to live. */
    boolean hasHandle() {
        return arenaBacked ? range != null : handle != BgfxNative.INVALID_HANDLE;
    }

    /** Records that the buffer was bound for a draw in the current frame. */
    void markUsed() {
        lastUsedFrame = BgfxContext.framesPresented();
    }

    /**
     * Bytes copied out of the staging buffer, as an exact-sized array.
     *
     * <p>Exact-sized rather than a reused scratch buffer: this is the only
     * remaining way a caller gets the bytes as an array (the repack path, see
     * {@code uploadVertex}), and {@code VertexLayoutBuilder.repack} derives its
     * vertex count from {@code bytes.length}. A longer array would therefore
     * produce phantom vertices and an over-large arena allocation.
     *
     * <p>It used to be the path every upload took, and JFR measured it at 16.8% of
     * all sampled allocation while the client stood still in a world. Uploads now
     * go straight from the staging {@link ByteBuffer} into a bgfx-owned blob (see
     * {@code BgfxNative.updateDynamicVertexBuffer(int, int, ByteBuffer, int)}), so
     * this only runs when vanilla's vertex packing differs from bgfx's.
     */
    private byte[] stagedBytes() {
        if (staging == null) return EMPTY_BYTES;
        int length = stagedLength();
        if (length <= 0) return EMPTY_BYTES;
        byte[] bytes = new byte[length];
        ByteBuffer src = staging.duplicate();
        src.clear();
        src.limit(length);
        src.get(bytes);
        return bytes;
    }

    /** How many bytes of {@link #staging} hold live data. */
    private int stagedLength() {
        if (staging == null) return 0;
        return Math.min((int) Math.min(size(), Integer.MAX_VALUE), staging.capacity());
    }

    private static final byte[] EMPTY_BYTES = new byte[0];

    /** Vertex count, derived from the byte size and the layout stride. */
    private static int vertexCount(int byteLength, VertexLayoutBuilder.VbLayout layout) {
        int stride = layout != null ? layout.stride() : 0;
        return stride > 0 ? byteLength / stride : 0;
    }

    /**
     * Converts staging bytes from vanilla's vertex packing to bgfx's.
     *
     * <p>Staging always holds what vanilla wrote, packed at
     * {@code VertexFormat#getVertexSize}. bgfx reads at its own stride, which
     * differs whenever an element is padded ({@code Int8x3} is 3 bytes in vanilla,
     * 4 in bgfx) or skipped ({@code GENERIC} has no bgfx semantic). In those cases
     * the bytes have to be rewritten per vertex, or bgfx reads every attribute from
     * the wrong offset and the buffer size no longer divides by its stride — which
     * asserts inside {@code bgfx_update_dynamic_vertex_buffer} rather than drawing
     * badly.
     *
     * @return the bytes in bgfx's packing
     */
    private byte[] toBgfxPacking(byte[] bytes, VertexLayoutBuilder.VbLayout layout) {
        if (layout.srcStride() <= 0) return bytes;
        return layout.repack(bytes);
    }

    /**
     * Ensures a vertex buffer exists and holds the current bytes.
     *
     * <p>Arena-backed buffers take a range on first use and upload into it. The
     * range is never moved while live, so no draw can observe a stale handle.
     */
    void uploadVertex(VertexLayoutBuilder.VbLayout layout) {
        if (closed) return;
        if (!dirty && hasHandle()) return;

        // Repacking is only needed when vanilla's vertex packing differs from
        // bgfx's (padded Int8x3, skipped GENERIC). Terrain, GUI and most pipelines
        // agree, and those take the no-copy path below.
        boolean repack = layout != null && layout.srcStride() > 0
                && layout.srcStride() != layout.stride();
        int length = stagedLength();
        byte[] packed = repack ? layout.repack(stagedBytes()) : null;
        if (repack) length = packed.length;
        if (length <= 0) return;

        if (arenaBacked) {
            int verts = vertexCount(length, layout);
            if (verts <= 0) {
                LOG.error("arena vertex buffer of {} bytes has no whole vertices "
                        + "(stride {})", length, layout != null ? layout.stride() : 0);
                return;
            }
            ChunkVertexArena arena = BgfxContext.chunkArena(layout);
            // A range still referenced by an in-flight frame cannot be uploaded
            // into: bgfx applies every resource update before it renders any view,
            // so a draw that already names this (slab, startVertex) would read the
            // new bytes.
            //
            // The naive handling — free the range and take a new one — is correct
            // but unbounded, and that is what broke inventory item rendering. A
            // buffer rebuilt every frame (every item model in the creative menu, and
            // whatever the search field redraws) is *always* in flight, so it freed
            // and reallocated on every single frame. Its old range then sat gated
            // for FRAMES_IN_FLIGHT frames before it could be reused, so the arena
            // took fresh space instead. Measured on the entity layout:
            // 36 slabs / ~1.2 GB to hold 3,432 live vertices, `bump` 9,922 against
            // `free` 600. Once `slabs` reached MAX_SLABS every item allocation
            // returned null and the item draws were dropped — inventory and hand
            // items vanished, while terrain (written once, never rebuilt) was
            // untouched. That asymmetry is the signature of this bug.
            //
            // The fix is a small ring per buffer rather than a fresh range per
            // write: a buffer that is rewritten every frame rotates through
            // FRAMES_IN_FLIGHT ranges, which is exactly the depth the GPU needs, and
            // then reuses them forever. Steady-state arena usage becomes
            // FRAMES_IN_FLIGHT * sizeof(mesh) instead of growing without bound.
            long frame = BgfxContext.framesPresented();
            boolean inFlight = range != null
                    && lastUsedFrame > frame - ChunkVertexArena.framesInFlight();
            boolean wrongShape = range != null
                    && (range.vertexCount() != verts || range.arena() != arena);
            if (range == null || inFlight || wrongShape) {
                ChunkVertexArena.Range reuse = null;
                if (wrongShape) {
                    // The mesh changed size, so neither the current range nor any
                    // ring slot can serve it: they all carry the old vertex count.
                    // Return the whole set and start over. This is the rare path —
                    // a section or item whose geometry actually changed shape — so
                    // paying a fresh allocation here is correct rather than costly.
                    releaseRetired();
                    BgfxContext.freeArenaRange(range);
                    range = null;
                    uploaded = false;
                } else if (inFlight) {
                    reuse = takeRetired(verts, arena);
                }
                // Whatever range is still held here is superseded, so it has to be
                // parked *before* a replacement is adopted — including when a ring
                // slot already supplied one. Skipping that when `reuse != null` left
                // the old range referenced by nothing at all: not retired (so no
                // ring slot could hand it back) and not freed (so it never reached
                // a free list). It simply leaked, one range per rewritten mesh per
                // frame, which is the same linear `live` growth the retire() fix
                // above addressed — just reached by the other branch.
                if (range != null) {
                    retire(range, frame);
                    range = null;
                    uploaded = false;
                }
                if (reuse == null) {
                    reuse = arena.alloc(verts, layout);
                    if (reuse == null) {
                        LOG.error("chunk arena refused {} vertices ({} live across {} slabs)",
                                verts, arena.liveVertices(), arena.slabCount());
                        return;
                    }
                }
                range = reuse;
                uploaded = true;
            }
            if (packed != null) {
                arena.upload(range, packed, length);
            } else {
                arena.uploadDirect(range, staging, length);
            }
            dirty = false;
            releaseStagingIfSafe();
            return;
        }

        ensureHandle(false, layout, false, packed, length);
        if (uploaded) releaseStagingIfSafe();
    }

    /**
     * Ensures an index buffer exists and holds the current bytes.
     *
     * <p>Updates in place rather than destroy+recreate: translucent sections
     * re-sort their quads and rewrite the index buffer every time the camera
     * moves, so recreating per sort would churn the index pool the same way the
     * old vertex path churned the vertex pool.
     */
    void uploadIndex(boolean index32) {
        if (closed) return;
        if (!dirty && hasHandle()) return;
        ensureHandle(true, null, index32, null, stagedLength());
        if (uploaded) releaseStagingIfSafe();
    }

    /**
     * Creates or updates an owned (non-arena) bgfx buffer.
     *
     * @param packed repacked bytes, or null to upload straight from {@code staging}
     *               (the no-copy path — the bytes are already in bgfx's packing)
     * @param length how many bytes of {@code packed}, or of {@code staging},
     *               actually belong to this buffer
     */
    private void ensureHandle(boolean isIndex, VertexLayoutBuilder.VbLayout layout,
                              boolean index32, byte[] packed, int length) {
        // A buffer already drawn this frame cannot be updated in place: bgfx applies
        // all uploads before it renders any view, so both draws would read the final
        // contents. Allocating a replacement restores the ordering.
        //
        // Note this is a one-frame window, not the FRAMES_IN_FLIGHT window the arena
        // uses, and that is deliberate rather than an oversight. These buffers are
        // rewritten repeatedly (translucent sections re-sort their index buffer as
        // the camera moves), so deferring by three frames would allocate a fresh
        // Metal buffer per section per frame — a real cost that has not been
        // measured. Terrain geometry, which is where the tearing was observed, lives
        // in ChunkVertexArena and is fixed there. Widening this window is a
        // follow-up that needs a benchmark first.
        boolean alreadyDrawnThisFrame = lastUsedFrame == BgfxContext.framesPresented();
        boolean needFresh = !hasHandle() || alreadyDrawnThisFrame;

        if (!needFresh) {
            if (isIndex) {
                if (packed != null) {
                    BgfxNative.updateDynamicIndexBuffer(handle, 0, packed, 0, length);
                } else {
                    BgfxNative.updateDynamicIndexBuffer(handle, 0, staging, length);
                }
            } else if (packed != null) {
                BgfxNative.updateDynamicVertexBuffer(handle, 0, packed, 0, length);
            } else {
                BgfxNative.updateDynamicVertexBuffer(handle, 0, staging, length);
            }
            dirty = false;
            return;
        }

        releaseHandle();
        this.isIndex = isIndex;
        this.index32 = index32;

        int created;
        if (isIndex) {
            if (packed != null) {
                created = BgfxNative.createDynamicIndexBuffer(packed, length, index32, true);
            } else {
                created = BgfxNative.createDynamicIndexBuffer(staging, length, index32, true);
            }
        } else if (layout != null) {
            if (packed != null) {
                created = BgfxNative.createDynamicVertexBuffer(packed, length,
                        layout.attribs(), layout.counts(), layout.types(),
                        layout.normalized(), layout.asInt(), true);
            } else {
                created = BgfxNative.createDynamicVertexBuffer(staging, length,
                        layout.attribs(), layout.counts(), layout.types(),
                        layout.normalized(), layout.asInt(), true);
            }
        } else {
            LOG.error("cannot create vertex buffer of {} bytes: no pipeline layout", length);
            return;
        }

        if (created == BgfxNative.INVALID_HANDLE) {
            LOG.error("bgfx rejected {} buffer of {} bytes (pools: idx {} vtx {})",
                    isIndex ? "index" : "vertex", length,
                    BgfxNative.poolStats()[0], BgfxNative.poolStats()[1]);
            handle = BgfxNative.INVALID_HANDLE;
            uploaded = false;
            return;
        }

        handle = created;
        uploaded = true;
        dirty = false;
        lastUsedFrame = -1;
    }

    /**
     * Drops the CPU copy once the data is on the GPU.
     *
     * <p>Only for buffers nothing will read back. A buffer that is read or mapped
     * keeps its staging, and one that is written again re-allocates it lazily.
     */
    private void releaseStagingIfSafe() {
        if (staging == null) return;
        if ((usage() & USAGE_MAP_READ) != 0) return;
        if ((usage() & USAGE_UNIFORM) != 0) return; // uniform rings are rewritten
        staging = null;
    }

    /** Re-allocates staging after a release, when a write arrives. */
    private void ensureStaging() {
        if (staging == null) {
            staging = allocateStaging(null, size());
        }
    }

    /** True when a write can be staged; reallocates if it was released. */
    boolean prepareWrite() {
        if (closed) return false;
        ensureStaging();
        return true;
    }

    /**
     * Parks a range until the frame it was superseded has drained.
     *
     * <p>A retired slot is not freed back to the arena: the whole point is that
     * this buffer will want the same size again next frame, and returning it would
     * put it behind the arena's own gating anyway. Holding it here keeps reuse
     * local and bounds the ring at {@link ChunkVertexArena#framesInFlight()}.
     */
    private void retire(ChunkVertexArena.Range r, long frame) {
        int slots = ChunkVertexArena.framesInFlight();
        if (retired == null) {
            retired = new ChunkVertexArena.Range[slots];
            retiredFrame = new long[slots];
            java.util.Arrays.fill(retiredFrame, Long.MIN_VALUE);
        }
        // Only park the range if a slot is free or has drained. Overwriting a
        // still-gated slot would hand its memory to a later allocation while the
        // GPU may still be reading it — the exact corruption this ring exists to
        // prevent. If nothing is available the range goes back to the arena, which
        // applies its own gating and keeps the ring's invariant intact.
        long safeBefore = frame - ChunkVertexArena.framesInFlight();
        int target = -1;
        for (int i = 0; i < slots; i++) {
            int idx = (retiredNext + i) % slots;
            if (retired[idx] == null || retiredFrame[idx] <= safeBefore) {
                target = idx;
                break;
            }
        }
        if (target < 0) {
            BgfxContext.freeArenaRange(r);
            return;
        }
        // Hand back whatever this slot was holding before taking it over.
        //
        // The slot is only reused once its range has drained, so that range is
        // free to go back to the arena — but it has to actually be released.
        // Dropping it on the floor (the previous behaviour) is an outright leak:
        // the vertices stay counted in the arena's `live` and never appear on any
        // free list, so no allocation can ever reach them again. A buffer whose
        // mesh size jitters by even one vertex never matches its own ring slot in
        // takeRetired, so it retires and reallocates every frame and leaks one
        // range per frame. Measured on the entity arena: `live` grew perfectly
        // linearly by one chunk section (~3166 vertices) per frame while `parked`
        // stayed flat — the signature of ranges leaving the free lists entirely
        // rather than fragmenting them.
        ChunkVertexArena.Range evicted = retired[target];
        retired[target] = r;
        retiredFrame[target] = frame;
        retiredNext = (target + 1) % slots;
        if (evicted != null) BgfxContext.freeArenaRange(evicted);
    }

    /** Takes a drained retired range of exactly {@code verts}, or null. */
    private ChunkVertexArena.Range takeRetired(int verts, ChunkVertexArena arena) {
        if (retired == null) return null;
        long safeBefore = BgfxContext.framesPresented() - ChunkVertexArena.framesInFlight();
        for (int i = 0; i < retired.length; i++) {
            ChunkVertexArena.Range r = retired[i];
            if (r == null) continue;
            if (retiredFrame[i] > safeBefore) continue;
            if (r.vertexCount() != verts || r.arena() != arena) continue;
            retired[i] = null;
            return r;
        }
        return null;
    }

    /** Returns every retired range to its arena. */
    private void releaseRetired() {
        if (retired == null) return;
        for (int i = 0; i < retired.length; i++) {
            if (retired[i] != null) {
                BgfxContext.freeArenaRange(retired[i]);
                retired[i] = null;
            }
        }
        retiredNext = 0;
    }

    /** Destroys the owned handle or returns the arena range. */
    private void releaseHandle() {
        if (arenaBacked) {
            if (range != null) {
                BgfxContext.freeArenaRange(range);
                range = null;
                uploaded = false;
            }
            return;
        }
        if (handle == BgfxNative.INVALID_HANDLE) return;
        if (isIndex) {
            BgfxNative.destroyDynamicIndexBuffer(handle);
        } else {
            BgfxNative.destroyDynamicVertexBuffer(handle);
        }
        handle = BgfxNative.INVALID_HANDLE;
        uploaded = false;
    }

    /** Binds this buffer as an index buffer. */
    boolean bindIndex(int firstIndex, int indexCount) {
        if (!hasHandle() || handle == BgfxNative.INVALID_HANDLE) return false;
        BgfxNative.setDynamicIndexBuffer(handle, firstIndex, indexCount);
        markUsed();
        return true;
    }

    /**
     * Binds this buffer as an arena-backed vertex stream.
     *
     * <p>{@code baseVertex} is the draw's own base (vanilla's
     * {@code drawIndexed}'s base vertex, or {@code draw}'s first vertex) and is
     * <b>relative to this buffer's data</b>. bgfx's start argument is relative to
     * the dynamic buffer, so the range's start has to be added to it here — passing
     * {@code range.startVertex()} alone makes every draw in a packed batch read the
     * batch's leading vertices, which is exactly the duplicated-GUI symptom.
     */
    boolean bindArenaVertex(int baseVertex, int vertexCount, VertexLayoutBuilder.VbLayout layout) {
        if (range == null) return false;
        // Bind through the range's own arena rather than looking one up by layout:
        // the range names the exact slab (and therefore the exact bgfx buffer) the
        // bytes were uploaded into.
        boolean ok = range.arena().bind(0, range,
                range.startVertex() + Math.max(0, baseVertex), vertexCount);
        if (ok) markUsed();
        return ok;
    }

    /** Binds this buffer as an owned vertex stream. */
    boolean bindOwnedVertex(int baseVertex, int vertexCount) {
        if (handle == BgfxNative.INVALID_HANDLE) return false;
        BgfxNative.setDynamicVertexBuffer(0, handle, Math.max(0, baseVertex), vertexCount);
        markUsed();
        return true;
    }

    /** Marks the contents dirty, so the next upload pushes them to the GPU. */
    void invalidate() {
        dirty = true;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        CLOSED.incrementAndGet();
        // Retired slots are live arena memory that no other path will return:
        // releaseHandle only covers the current range.
        if (retired != null) {
            for (ChunkVertexArena.Range r : retired) {
                if (r != null) BgfxContext.freeArenaRange(r);
            }
            retired = null;
            retiredFrame = null;
        }
        releaseHandle();
        staging = null;
    }

    @Override
    public boolean isClosed() {
        return closed;
    }
}
