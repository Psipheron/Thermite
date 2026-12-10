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
 * case while sections unload. Allocation is best fit: the smallest free range that
 * fits is used, and any excess is split off and returned to the list. Requiring an
 * exact size match, as an earlier revision did, strands every freed range whose
 * size no later request happens to equal — a section's vertex count varies with its
 * geometry, so the free list fills with unusable holes while the bump pointer keeps
 * growing. Measured on the terrain layout that grew the arena to 21 slabs /
 * ~600 MiB without ever plateauing, which is the memory sawtooth it caused.
 *
 * <h2>Reclaimed space is not reusable until the GPU has drained</h2>
 *
 * <p>bgfx does not interleave resource updates with draws. {@code Context::frame}
 * runs {@code rendererExecCommands(m_cmdPre)} — which applies every
 * {@code bgfx_update_dynamic_vertex_buffer} — and only then calls
 * {@code m_renderCtx->submit} to render the views. An upload therefore becomes
 * visible to <em>all</em> draws of the frame, including ones recorded before the
 * upload was issued.
 *
 * <p>That alone makes same-frame reuse unsafe: a draw recorded earlier still names
 * {@code (slab handle, startVertex)}, and the new section's upload to that offset
 * would be what it reads. But same-frame is not the whole story. bgfx keeps
 * {@code BGFX_CONFIG_MAX_FRAME_LATENCY} (= 3) command buffers in flight, so the
 * GPU may still be executing a frame from up to two frames ago. Reuse is therefore
 * deferred by {@link #FRAMES_IN_FLIGHT} frames, enforced by the {@code freedFrame}
 * stamp every freed range carries.
 *
 * <p>Violating this produces a chunk drawn with another chunk's vertices — a
 * transparent rift with the overwritten section's sky, caves or water visible
 * through it — which clears the moment either section is rebuilt. That is also
 * why the symptom looks intermittent: it depends on how far the GPU has drained,
 * and the {@code lastUsedFrame} rule {@link BgfxBuffer} applies to owned buffers
 * (one frame) is too short by the same argument.
 */
final class ChunkVertexArena {

    private static final Logger LOG = LoggerFactory.getLogger("thermite/arena");

    /**
     * Largest slab, in vertices. 1M vertices at a 32-byte stride is 32 MiB, which
     * is a reasonable unit: big enough that slab count stays in the low tens at
     * RD 32, small enough that a partially-used slab is not much waste.
     */
    private static final int SLAB_VERTICES = 1 << 20;

    /**
     * Smallest first slab, in vertices.
     *
     * <p>Slabs start small and double up to {@link #SLAB_VERTICES}. This matters
     * now that an arena exists per <em>layout</em> rather than per stride: vanilla
     * declares 11 distinct layouts, and only the two chunk layouts ever grow past
     * a few thousand vertices. Giving each its own full 1M-vertex slab eagerly
     * would reserve 252 MiB of GPU vertex buffers for geometry that peaks at a
     * few MiB. Doubling keeps the small layouts at 256 KiB while letting terrain
     * still reach full size — the overshoot is bounded at 2x live geometry.
     */
    private static final int FIRST_SLAB_VERTICES = 1 << 16;

    /** Cap on slabs per layout, to bound a runaway allocation from thrashing. */
    private static final int MAX_SLABS = 64;

    /** A suballocated range: which slab, and where inside it, in vertices. */
    record Range(ChunkVertexArena arena, Slab slab, int startVertex, int vertexCount,
                 long freedFrame) {
        /** Stride of the slab this range belongs to, for diagnostics. */
        int stride() { return slab.stride; }

        /** A range handed out for use, not yet released. */
        static Range live(ChunkVertexArena arena, Slab slab, int startVertex, int vertexCount) {
            return new Range(arena, slab, startVertex, vertexCount, -1);
        }
    }

    /** One fixed-capacity bgfx dynamic vertex buffer. Never resized. */
    static final class Slab {
        final int handle;
        final int capacityVertices;
        /** Stride of the layout the buffer was created with, for diagnostics. */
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

    /**
     * Frames a reclaimed range must stay untouched before it can be reused.
     *
     * <p>This is {@code BGFX_CONFIG_MAX_FRAME_LATENCY}, which defaults to 3
     * ({@code config.h}). bgfx keeps that many command buffers alive: the Metal
     * backend rotates its release list with
     * {@code m_releaseWriteIndex = (m_releaseWriteIndex + 1) % BGFX_CONFIG_MAX_FRAME_LATENCY}
     * and only recycles a slot once the GPU has signalled completion. So a buffer
     * uploaded in frame N can still be read by the GPU during frames N+1 and N+2.
     *
     * <p>A one-frame delay is therefore <em>not</em> enough, which is what makes
     * this bug intermittent rather than constant: reusing a range two frames later
     * usually works and occasionally tears, depending on how far the GPU has
     * drained.
     */
    private static final int FRAMES_IN_FLIGHT = 3;

    /**
     * Frames a reclaimed range stays unreadable, for callers outside this class.
     *
     * <p>{@link BgfxBuffer} needs the same window for a different question: whether
     * rewording a live range's bytes would be visible to a draw still in flight.
     */
    static int framesInFlight() { return FRAMES_IN_FLIGHT; }

    /** Ordinal for disambiguating arena names; several may share a stride. */
    private static int ARENA_SEQ;

    /**
     * Enables the live-range bookkeeping below: {@code -Dthermite.arenaCheck=true}.
     *
     * <p>Off by default because it retains a reference per live range and runs an
     * O(n^2) overlap scan, which is the wrong cost for a shipping frame.
     */
    private static final boolean ARENA_CHECK = Boolean.getBoolean("thermite.arenaCheck");

    /** Ranges currently handed out, identity-keyed so a recycled record is detected. */
    private final java.util.Set<Range> liveRanges =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

    private final String name;
    private final int stride;
    private final List<Slab> slabs = new ArrayList<>();
    private int nextSlabIndex;

    /**
     * Capacity the next created slab will ask for; doubles per slab up to
     * {@link #SLAB_VERTICES}.
     *
     * <p>Doubling rather than jumping straight to the maximum: the arena cannot
     * know whether it serves terrain (millions of vertices) or a few thousand GUI
     * quads, and allocating the former for the latter wastes tens of MiB per
     * layout. Total reserved memory stays within 2x of live geometry once a layout
     * has stopped growing, which is the same bound a doubling array gives.
     */
    private int nextSlabCapacity = FIRST_SLAB_VERTICES;

    /** Diagnostic counters: where each successful allocation came from. */
    private long fromFreeList;
    private long fromBump;
    private long fromNewSlab;
    /** Allocations that found free space but every range was still frame-gated. */
    private long gateBlocked;
    /**
     * Of {@link #gateBlocked}: how many failed because every free range was too
     * small versus every range being big enough but still inside the reuse window.
     *
     * <p>These distinguish the two ways the free list can be useless, and they point
     * at completely different fixes. "Too small" means the free list has fragmented
     * below the request size, so coalescing is not keeping up. "Gated" means the
     * space is there but was released fewer than {@link #FRAMES_IN_FLIGHT} frames
     * ago, so the arena is churning faster than the gate can drain.
     */
    private long blockedSmall;
    private long blockedGated;

    ChunkVertexArena(String name, int stride) {
        // Suffix the ordinal so two arenas that serve the same stride are still
        // distinguishable in the periodic log line.
        this.name = name + "#" + ARENA_SEQ++;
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

    /** Vertices parked on free lists: the fragmentation measure. */
    int parkedVertices() {
        int n = 0;
        for (Slab s : slabs) n += s.freeVertices();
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
                return register(r);
            }
        }

        Slab created = newSlab(vertexCount, layout);
        if (created == null) return null;
        Range r = tryAlloc(created, vertexCount);
        if (r != null) fromNewSlab++;
        return register(r);
    }

    /**
     * Records a range as live and verifies it does not overlap another.
     *
     * <p>An overlap means two chunk sections were given the same vertices, so one
     * section's upload overwrites the other's geometry. That presents as terrain
     * drawn at the wrong position with a transparent rift where the overwritten
     * section used to be — and it clears up as soon as either section is rebuilt.
     * Cheap to assert, expensive to diagnose from a screenshot, hence the check.
     */
    private Range register(Range r) {
        if (r == null || !ARENA_CHECK) return r;
        for (Range other : liveRanges) {
            if (other.slab() != r.slab()) continue;
            int aEnd = r.startVertex() + r.vertexCount();
            int bEnd = other.startVertex() + other.vertexCount();
            if (r.startVertex() < bEnd && other.startVertex() < aEnd) {
                LOG.error("ARENA OVERLAP in '{}': new {}..{} overlaps live {}..{}",
                        name, r.startVertex(), aEnd,
                        other.startVertex(), bEnd);
            }
        }
        if (r.startVertex() < 0
                || r.startVertex() + r.vertexCount() > r.slab().capacityVertices) {
            LOG.error("ARENA OUT OF BOUNDS in '{}': {}..{} of {}",
                    name, r.startVertex(), r.startVertex() + r.vertexCount(),
                    r.slab().capacityVertices);
        }
        liveRanges.add(r);
        return r;
    }

    /** Allocates inside one slab, or returns null when it cannot fit. */
    private Range tryAlloc(Slab slab, int vertexCount) {
        // Reuse a freed range when one fits, instead of demanding an exact size
        // match.
        //
        // A range may only be handed out once the GPU can no longer be reading it.
        // Two separate hazards, both real:
        //
        // 1. Within one frame, bgfx applies every resource update before it
        //    renders any view (Context::frame runs rendererExecCommands(m_cmdPre)
        //    and only then m_renderCtx->submit). A draw recorded earlier in the
        //    frame already names (handle, startVertex), so an upload into a
        //    reused offset is what that draw reads.
        // 2. Across frames, bgfx keeps BGFX_CONFIG_MAX_FRAME_LATENCY (3) command
        //    buffers alive. The Metal backend rotates its release list modulo
        //    that number and only frees a slot when the GPU signals completion,
        //    so a frame from up to two frames ago may still be executing.
        //
        // Violating 1 or 2 produces a chunk drawn with another chunk's vertices — a
        // transparent rift with the overwritten section's sky/caves showing
        // through — which resolves as soon as either section is rebuilt. That is
        // exactly the "teleports back when the section gets an update" report.
        //
        // The space hazard is separate: requiring an exact size match strands every
        // freed range whose size no later request happens to equal. A section's
        // vertex count varies with its geometry, so the free list fills with
        // unusable holes while the bump pointer keeps growing. Measured on the
        // terrain layout that grew the arena to 21 slabs / ~600 MiB without ever
        // plateauing — the monotonic-memory-sawtooth symptom. Best fit plus a split
        // lets a large hole serve a small request.
        long safeBefore = BgfxContext.framesPresented() - FRAMES_IN_FLIGHT;
        Range best = null;
        boolean anyBigEnough = false;
        for (Range r : slab.free) {
            if (r.vertexCount() < vertexCount) continue;
            anyBigEnough = true;
            if (r.freedFrame() > safeBefore) continue;
            if (best == null || r.vertexCount() < best.vertexCount()) best = r;
        }

        if (best != null) {
            fromFreeList++;
            slab.free.remove(best);
            if (best.vertexCount() != vertexCount) {
                // Hand back the front, return the tail to the free list. The
                // remainder inherits the parent's freedFrame rather than getting a
                // fresh one: the parent frame is when the GPU stopped reading this
                // space, so it is already safe. Stamping the current frame instead
                // would needlessly delay reuse by FRAMES_IN_FLIGHT.
                slab.free.add(new Range(this, slab, best.startVertex() + vertexCount,
                        best.vertexCount() - vertexCount, best.freedFrame()));
                coalesce(slab);
            }
            return Range.live(this, slab, best.startVertex(), vertexCount);
        }

        // Only when no reusable range fits, extend into never-allocated space.
        //
        // This used to run FIRST, which is what made the arena grow without bound.
        // A buffer rebuilt every frame frees its range every frame, but the freed
        // space sits below highWater and was never consulted while highWater still
        // had room — so each allocation consumed fresh vertices and the free list
        // only filled with holes. Measured on the entity arena at RD 32: 46 slabs /
        // 45 MB holding 3,696 live vertices, growing monotonically. Trying the free
        // list first makes the steady state reuse rather than extend, and leaves
        // highWater to cover only genuine growth.
        //
        // Ordering the other way is safe with respect to the frame gate: a range on
        // the free list is only returned if its freedFrame has aged out, and the
        // bump path only ever touches space that was never handed out, so the two
        // remain disjoint.
        if (slab.highWater + vertexCount <= slab.capacityVertices) {
            Range r = Range.live(this, slab, slab.highWater, vertexCount);
            slab.highWater += vertexCount;
            fromBump++;
            return r;
        }
        // Free space existed but every candidate was too small or still gated.
        gateBlocked++;
        if (anyBigEnough) blockedGated++;
        else blockedSmall++;
        return null;
    }

    /**
     * Merges adjacent free ranges in one slab.
     *
     * <p>Splitting a best-fit range leaves a remainder immediately after the piece
     * just handed out, so the free list accumulates fragments that are individually
     * too small for a section even though their union is not. Without this the
     * allocator reacquires the fragmentation it was meant to remove, only in
     * smaller pieces. Called both after a split (which creates a remainder directly
     * behind the piece handed out) and after a free (which can land next to an
     * existing hole) — the only two operations that can create an adjacency.
     *
     * <h2>Only merge ranges that are individually reusable</h2>
     *
     * <p>A merged range has to carry the <em>later</em> of its halves' freedFrames
     * to stay safe: the union is not readable until its youngest part is. But taking
     * that maximum is catastrophic when one half is a fresh fragment and the other
     * is a large long-idle hole, because the fresh stamp spreads over the whole
     * union. Freeing one small piece into a 1M-vertex hole made the hole unusable
     * for another {@link #FRAMES_IN_FLIGHT} frames — and because a fragment is freed
     * into it again most frames, the hole was re-stamped forever and never reused.
     *
     * <p>Measured on the entity arena at RD 16 with that behaviour: 41 slabs /
     * 39.8M vertices reserved, 16K live, 39.7M parked on free lists, and every
     * single allocation failure reported as gated rather than fragmented
     * ({@code blocked=38150(small=0 gated=38150)}). The arena grew ~36 MiB per
     * slab while holding almost nothing, which is the monotonic growth reported as
     * a leak. {@code live} stayed flat at 16K the whole time, which is what
     * distinguished it from genuine geometry growth.
     *
     * <p>So a merge happens only when <em>both</em> halves are already past the gate.
     * That keeps the invariant the maximum exists to protect while never letting a
     * young fragment poison an old hole. Fragments left unmerged are still
     * serviceable by best fit plus split, and they merge on a later pass once they
     * have aged out.
     */
    private static void coalesce(Slab slab) {
        if (slab.free.size() < 2) return;
        long safeBefore = BgfxContext.framesPresented() - FRAMES_IN_FLIGHT;
        java.util.List<Range> sorted = new java.util.ArrayList<>(slab.free);
        sorted.sort(java.util.Comparator.comparingInt(Range::startVertex));
        slab.free.clear();
        Range cur = sorted.get(0);
        for (int i = 1; i < sorted.size(); i++) {
            Range next = sorted.get(i);
            boolean adjacent =
                    cur.startVertex() + cur.vertexCount() == next.startVertex();
            // Both halves must already be reusable individually. Merging a gated
            // range would force the union's freedFrame up to the younger one and
            // make space that was idle for hundreds of frames wait again.
            boolean bothReusable =
                    cur.freedFrame() <= safeBefore && next.freedFrame() <= safeBefore;
            if (adjacent && bothReusable) {
                cur = new Range(cur.arena(), slab, cur.startVertex(),
                        cur.vertexCount() + next.vertexCount(),
                        Math.max(cur.freedFrame(), next.freedFrame()));
            } else {
                slab.free.add(cur);
                cur = next;
            }
        }
        slab.free.add(cur);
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
        // Grow geometrically so a layout that only ever holds a few thousand
        // vertices does not reserve a full-size slab, but a chunk layout still
        // reaches the cap in a handful of steps. Never smaller than the request.
        int capacity = Math.min(SLAB_VERTICES, Math.max(atLeastVertices, nextSlabCapacity));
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
        nextSlabCapacity = Math.min(SLAB_VERTICES, capacity * 2);
        LOG.info("chunk arena '{}' slab #{} created: {} vertices ({} MiB), stride {}",
                name, slabs.size() - 1, capacity, (long) capacity * stride >> 20, stride);
        return s;
    }

    /** Returns a range to its slab. */
    void free(Range range) {
        if (range == null) return;
        Slab s = range.slab();
        // A range may only be released once. A double free is what puts the same
        // vertices on the free list twice, so two sections are later handed the
        // same slab region — the overlap that shows up as a transparent rift.
        if (ARENA_CHECK && !liveRanges.remove(range)) {
            LOG.error("ARENA DOUBLE FREE in '{}': {}..{} was not live",
                    name, range.startVertex(), range.startVertex() + range.vertexCount());
        }
        // Every freed range goes on the free list, stamped with the frame it was
        // released. That single mechanism is what stops an early reuse, so nothing
        // else needs to: tryAlloc's best-fit scan refuses a range until
        // FRAMES_IN_FLIGHT frames have passed.
        //
        // Do NOT also reclaim the tail by lowering highWater.
        //
        // A released range already goes on the free list carrying its stamp, so the
        // space is reachable again through the ordinary reuse path once the window
        // passes. Lowering highWater as well would put the same vertices under two
        // mechanisms and, worse, hand them back through the bump path without
        // consulting the stamp — the same-frame reuse this is meant to prevent.
        // Leaving highWater monotonic keeps the two paths disjoint: the bump pointer
        // only ever covers never-allocated space, and the free list covers
        // everything released.
        Range released = new Range(range.arena(), s, range.startVertex(),
                range.vertexCount(), BgfxContext.framesPresented());
        s.free.add(released);
        // A freed range can land adjacent to an existing hole — most often when two
        // neighbouring sections unload, or when one rebuild hands back a range next
        // to a split remainder. Merging keeps the free list able to serve a section
        // whose vertex count needs the union even though neither piece is big enough.
        coalesce(s);
    }

    /** Uploads {@code bytes} into a range. */
    void upload(Range range, byte[] bytes) {
        if (range == null || bytes == null) return;
        BgfxNative.updateDynamicVertexBuffer(range.slab().handle, range.startVertex(), bytes);
    }

    /**
     * Uploads a range straight from a direct buffer.
     *
     * <p>{@code packed} is only non-null when the vertex format needed repacking;
     * otherwise the bytes come from the caller's staging buffer with no Java-side
     * copy at all. See {@code BgfxBuffer.uploadVertex} for why that matters.
     */
    void upload(Range range, byte[] packed, int length) {
        if (range == null || length <= 0) return;
        if (packed != null) {
            BgfxNative.updateDynamicVertexBuffer(range.slab().handle, range.startVertex(),
                    packed, 0, length);
        }
    }

    /** Uploads a range straight from a direct buffer, with no Java-side copy. */
    void uploadDirect(Range range, java.nio.ByteBuffer data, int length) {
        if (range == null || length <= 0) return;
        BgfxNative.updateDynamicVertexBuffer(range.slab().handle, range.startVertex(),
                data, length);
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
                + " cap=" + capacityVertices() + " live=" + liveVertices()
                + " parked=" + parkedVertices()
                + " free=" + fromFreeList + " bump=" + fromBump
                + " new=" + fromNewSlab + " blocked=" + gateBlocked
                + "(small=" + blockedSmall + " gated=" + blockedGated + ")]";
    }
}
