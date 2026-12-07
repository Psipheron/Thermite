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
 * <h2>Handle sentinel</h2>
 *
 * <p>Invalid is {@link BgfxNative#INVALID_HANDLE} ({@code 0xFFFF}), never 0.
 * bgfx's {@code HandleAlloc} hands out {@code 0} first, so 0 is a valid handle.
 */
public final class BgfxBuffer extends GpuBuffer {

    private static final Logger LOG = LoggerFactory.getLogger("thermite/buffer");

    /** True for buffers whose geometry is chunk vertex data. */
    private final boolean arenaBacked;

    private boolean closed;

    /** Owned bgfx handle, {@link BgfxNative#INVALID_HANDLE} when arena-backed. */
    int handle = BgfxNative.INVALID_HANDLE;

    /** Arena range, null for handle-backed buffers. */
    private ChunkVertexArena.Range range;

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
     */
    private static ByteBuffer allocateStaging(ByteBuffer initial, long size) {
        return (initial != null
                ? initial.duplicate()
                : ByteBuffer.allocateDirect((int) Math.min(size, Integer.MAX_VALUE - 8)))
                .order(java.nio.ByteOrder.nativeOrder());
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

    /** The bytes in the staging copy, clamped to the declared size. */
    private byte[] stagedBytes() {
        if (staging == null) return new byte[0];
        byte[] bytes = new byte[(int) Math.min(size(), staging.capacity())];
        ByteBuffer src = staging.duplicate();
        src.clear();
        src.limit(bytes.length);
        src.get(bytes);
        return bytes;
    }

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
        byte[] bytes = stagedBytes();

        if (arenaBacked) {
            bytes = toBgfxPacking(bytes, layout);
            int verts = vertexCount(bytes.length, layout);
            if (verts <= 0) {
                LOG.error("arena vertex buffer of {} bytes has no whole vertices "
                        + "(stride {})", bytes.length, layout != null ? layout.stride() : 0);
                return;
            }
            if (range == null) {
                range = BgfxContext.chunkArena(layout).alloc(verts, layout);
                if (range == null) {
                    LOG.error("chunk arena refused {} vertices ({} live across {} slabs)",
                            verts, BgfxContext.chunkArena(layout).liveVertices(),
                            BgfxContext.chunkArena(layout).slabCount());
                    return;
                }
                uploaded = true;
            } else if (range.vertexCount() != verts) {
                // The mesh was rebuilt at a different size. Release and take a new
                // range; the old one is reused exactly only if the size recurs.
                BgfxContext.chunkArena(layout).free(range);
                range = BgfxContext.chunkArena(layout).alloc(verts, layout);
                if (range == null) {
                    uploaded = false;
                    return;
                }
            }
            BgfxContext.chunkArena(layout).upload(range, bytes);
            dirty = false;
            releaseStagingIfSafe();
            return;
        }

        ensureHandle(false, layout, false, toBgfxPacking(bytes, layout));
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
        ensureHandle(true, null, index32, stagedBytes());
        if (uploaded) releaseStagingIfSafe();
    }

    /** Creates or updates an owned (non-arena) bgfx buffer. */
    private void ensureHandle(boolean isIndex, VertexLayoutBuilder.VbLayout layout,
                              boolean index32, byte[] bytes) {
        boolean alreadyDrawnThisFrame = lastUsedFrame == BgfxContext.framesPresented();
        boolean needFresh = !hasHandle() || alreadyDrawnThisFrame;

        if (!needFresh) {
            if (isIndex) {
                BgfxNative.updateDynamicIndexBuffer(handle, 0, bytes);
            } else {
                BgfxNative.updateDynamicVertexBuffer(handle, 0, bytes);
            }
            dirty = false;
            return;
        }

        releaseHandle();
        this.isIndex = isIndex;
        this.index32 = index32;

        int created;
        if (isIndex) {
            created = BgfxNative.createDynamicIndexBuffer(bytes, index32, true);
        } else if (layout != null) {
            created = BgfxNative.createDynamicVertexBuffer(bytes,
                    layout.attribs(), layout.counts(), layout.types(),
                    layout.normalized(), layout.asInt(), true);
        } else {
            LOG.error("cannot create vertex buffer of {} bytes: no pipeline layout",
                    bytes.length);
            return;
        }

        if (created == BgfxNative.INVALID_HANDLE) {
            LOG.error("bgfx rejected {} buffer of {} bytes (pools: idx {} vtx {})",
                    isIndex ? "index" : "vertex", bytes.length,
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
        boolean ok = BgfxContext.chunkArena(layout).bind(0, range,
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
        releaseHandle();
        staging = null;
    }

    @Override
    public boolean isClosed() {
        return closed;
    }
}
