package dev.thermite.client.bgfx;

import dev.thermite.client.bgfx.ffm.BgfxNative;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.List;

/**
 * Slab allocator for chunk vertex buffers, backed by a small number of bgfx
 * dynamic vertex buffers.
 *
 * <h2>Why slabs, and not one growable buffer</h2>
 *
 * <p>bgfx allocates handles from fixed pools
 * ({@code BGFX_CONFIG_MAX_DYNAMIC_VERTEX_BUFFERS} = 4096). Vanilla creates one
 * vertex buffer per chunk section per layer, and section count scales with render
 * distance squared:
 *
 * <pre>
 *   RD  2 ->   600 sections      RD 16 ->  26,136 sections
 *   RD  8 -> 6,936 sections      RD 32 -> 101,400 sections
 * </pre>
 *
 * <p>So even RD 8 is 4x over the pool and RD 16 is 6x. Measured at RD 16:
 * 178,286 rejected vertex buffers, and the terrain that failed to allocate is
 * exactly what stopped drawing. No amount of lazy allocation or prompt release
 * fixes this — the live set does not fit.
 *
 * <p>The alternative to slabs is one growable buffer with
 * {@code BGFX_BUFFER_ALLOW_RESIZE}. That is wrong here, and the reason is in
 * bgfx's source: a resize calls {@code destroy(dvb)}, allocates a replacement and
 * writes a new {@code m_handle}. {@code setVertexBuffer} caches
 * {@code stream.m_handle} into the draw record at submit time, so a resize after
 * any chunk draw has been recorded leaves those draws pointing at a destroyed
 * handle. Growth would therefore have to be deferred to a frame boundary.
 *
 * <p>Slabs sidestep that completely: when the current slab is full a <em>new</em>
 * one is created, and existing slabs keep their handles and their offsets. Adding
 * a slab is additive to the draw records already made, so allocation is safe at
 * any point in the frame. Handle count is bounded by total geometry rather than by
 * section count — roughly 10-30 slabs at RD 32.
 *
 * <h2>Sub-ranges are in vertices, not bytes</h2>
 *
 * <p>Both {@code bgfx_update_dynamic_vertex_buffer}'s {@code _startVertex} and
 * {@code bgfx_set_dynamic_vertex_buffer}'s {@code _startVertex} are vertex
 * indices; bgfx multiplies by the stride internally
 * ({@code (m_startVertex + _startVertex) * stride} in {@code Context::update}).
 * Every offset here is therefore a vertex offset, and byte offsets are never
 * stored.
 *
 * <h2>Reclaim</h2>
 *
 * <p>Freeing appends to the slab's free list, with tail coalescing — the common
 * case while sections unload. Only exact-size reuse is attempted; anything else
 * waits, and a new slab is created when no slab can satisfy a request. That is
 * deliberately simple: chunk geometry churns steadily and a best-fit allocator
 * would be more code for a marginal win at these sizes.
 */
final class ChunkVertexArena {

    private static final Logger LOG = LoggerFactory.getLogger("thermite/arena");

    /**
     * Vertices per slab. 1M vertices at a 32-byte stride is 32 MiB, which is a
     * reasonable unit: big enough that slab count stays in the low tens at RD 32,
     * small enough that a partially-used slab is not much waste.
     */
    private static final int SLAB_VERTICES = 1 << 20;

    /** Cap on slabs per layout, to bound a runaway allocation from thrashing. */
    private static final int MAX_SLABS = 64;

    /** A suballocated range: which slab, and where inside it, in vertices. */
    record Range(Slab slab, int startVertex, int vertexCount) {
        /** Stride of the slab this range belongs to; used to find its arena. */
        int stride() { return slab.stride; }
    }

    /** One fixed-capacity bgfx dynamic vertex buffer. Never resized. */
    static final class Slab {
        final int handle;
        final int capacityVertices;
        /** Copied so a freed range can find its arena without a back-reference. */
        final int stride;
        int highWater;
        private final ArrayDeque<Range> free = new ArrayDeque<>();

        Slab(int handle, int capacityVertices, int stride) {
            this.handle = handle;
            this.capacityVertices = capacityVertices;
            this.stride = stride;
        }

        int freeVertices() {
            int n = 0;
            for (Range r : free) n += r.vertexCount();
            return n;
        }
    }

    private final String name;
    private final int stride;
    private final List<Slab> slabs = new ArrayList<>();
    private int nextSlabIndex;

    ChunkVertexArena(String name, int stride) {
        this.name = name;
        this.stride = stride;
    }

    /** Total vertices reserved across all slabs. */
    int capacityVertices() {
        int n = 0;
        for (Slab s : slabs) n += s.capacityVertices;
        return n;
    }

    /** Slabs created so far; this is the bgfx handle count for the arena. */
    int slabCount() { return slabs.size(); }

    /** Vertices handed out and not yet freed. */
    int liveVertices() {
        int n = 0;
        for (Slab s : slabs) n += s.highWater - s.freeVertices();
        return n;
    }

    /**
     * Reserves {@code vertexCount} vertices, creating a slab if needed.
     *
     * <p>Safe to call at any point in the frame: a new slab is additive and does
     * not disturb draw records that reference existing slabs.
     *
     * @return the range, or null when the slab budget is exhausted
     */
    Range alloc(int vertexCount, VertexLayoutBuilder.VbLayout layout) {
        if (vertexCount <= 0) return null;

        // Round-robin from a rotating start so slabs fill evenly rather than
        // packing the first one and leaving the rest empty.
        for (int i = 0; i < slabs.size(); i++) {
            Slab s = slabs.get((nextSlabIndex + i) % slabs.size());
            Range r = tryAlloc(s, vertexCount);
            if (r != null) {
                nextSlabIndex = (nextSlabIndex + i) % slabs.size();
                return r;
            }
        }

        Slab created = newSlab(vertexCount, layout);
        if (created == null) return null;
        return tryAlloc(created, vertexCount);
    }

    /** Allocates inside one slab, or returns null when it cannot fit. */
    private Range tryAlloc(Slab slab, int vertexCount) {
        if (slab.highWater + vertexCount <= slab.capacityVertices) {
            Range r = new Range(slab, slab.highWater, vertexCount);
            slab.highWater += vertexCount;
            return r;
        }
        for (java.util.Iterator<Range> it = slab.free.iterator(); it.hasNext(); ) {
            Range r = it.next();
            if (r.vertexCount() == vertexCount) {
                it.remove();
                return r;
            }
        }
        return null;
    }

    /** Creates a slab large enough for at least {@code atLeastVertices}. */
    private Slab newSlab(int atLeastVertices, VertexLayoutBuilder.VbLayout layout) {
        if (layout == null) {
            LOG.error("chunk arena '{}' cannot create a slab without a vertex layout", name);
            return null;
        }
        if (slabs.size() >= MAX_SLABS) {
            LOG.error("chunk arena '{}' hit its slab cap ({}) with {} vertices live",
                    name, MAX_SLABS, liveVertices());
            return null;
        }
        int capacity = Math.max(SLAB_VERTICES, atLeastVertices);
        // The count-based create allocates without copying: no zero-filled array is
        // marshalled across the FFI boundary. Passing one instead would build (and
        // memcpy) up to 36 MiB per slab, and the memory form also floors its
        // vertex count from the blob size, so a length that is not a multiple of
        // the stride asserts.
        int h = BgfxNative.createEmptyDynamicVertexBuffer(capacity,
                layout.attribs(), layout.counts(), layout.types(),
                layout.normalized(), layout.asInt(), true);
        if (h == BgfxNative.INVALID_HANDLE) {
            LOG.error("bgfx rejected a slab for arena '{}' ({} vertices, stride {})",
                    name, capacity, stride);
            return null;
        }
        Slab s = new Slab(h, capacity, stride);
        slabs.add(s);
        LOG.info("chunk arena '{}' slab #{} created: {} vertices ({} MiB), stride {}",
                name, slabs.size() - 1, capacity, (long) capacity * stride >> 20, stride);
        return s;
    }

    /** Returns a range to its slab. */
    void free(Range range) {
        if (range == null) return;
        Slab s = range.slab();
        if (range.startVertex() + range.vertexCount() == s.highWater) {
            s.highWater = range.startVertex();
            boolean merged = true;
            while (merged) {
                merged = false;
                for (java.util.Iterator<Range> it = s.free.iterator(); it.hasNext(); ) {
                    Range r = it.next();
                    if (r.startVertex() + r.vertexCount() == s.highWater) {
                        s.highWater = r.startVertex();
                        it.remove();
                        merged = true;
                    }
                }
            }
            return;
        }
        s.free.add(range);
    }

    /** Uploads {@code bytes} into a range. */
    void upload(Range range, byte[] bytes) {
        if (range == null) return;
        BgfxNative.updateDynamicVertexBuffer(range.slab().handle, range.startVertex(), bytes);
    }

    /**
     * Binds a range as a vertex stream.
     *
     * <p>{@code startVertex} and {@code numVertices} are bgfx's
     * {@code bgfx_set_dynamic_vertex_buffer} arguments and both are <b>relative to
     * the dynamic buffer</b>, not to the range. bgfx computes
     * {@code stream.m_startVertex = dvb.m_startVertex + startVertex} and clamps the
     * count with {@code min(dvb.m_numVertices - startVertex, numVertices)}, so a
     * caller that passes the range's own base and a whole-buffer count makes every
     * draw in a packed batch read the batch's leading vertices — which presents as
     * duplicated geometry rather than as an error.
     *
     * @param startVertex   vertex offset inside the slab (range start + the draw's
     *                      own base vertex)
     * @param numVertices   vertices the draw uses, or
     *                      {@code 0xffffffff} for "the rest of the slab"
     */
    boolean bind(int stream, Range range, int startVertex, int numVertices) {
        if (range == null) return false;
        BgfxNative.setDynamicVertexBuffer(stream, range.slab().handle,
                startVertex, numVertices);
        return true;
    }

    /** Destroys every slab. */
    void close() {
        for (Slab s : slabs) {
            BgfxNative.destroyDynamicVertexBuffer(s.handle);
        }
        slabs.clear();
    }

    @Override
    public String toString() {
        return "arena[" + name + " slabs=" + slabs.size()
                + " cap=" + capacityVertices() + " live=" + liveVertices() + "]";
    }
}
