package dev.thermite.client.bgfx;

import com.mojang.blaze3d.buffers.GpuBuffer;
import dev.thermite.client.bgfx.ffm.BgfxNative;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;

/**
 * A bgfx-backed buffer, vertex or index, rewritten in place through bgfx's
 * dynamic buffer API.
 *
 * <h2>Why dynamic, and not create-per-write</h2>
 *
 * <p>The previous implementation had no update path, so rewriting a buffer meant
 * destroying it and creating a replacement at the next bind. That is fatal under
 * load, for a reason that is easy to miss: {@code bgfx::destroyVertexBuffer} only
 * <em>queues</em> the handle ({@code FreeHandle::queue}), and the queue is drained
 * once per frame in {@code Context::renderThread}. A handle is therefore not
 * reusable for the rest of the frame it was destroyed in. With
 * {@code BGFX_CONFIG_MAX_VERTEX_BUFFERS} at 4096, any frame that re-bound more
 * than 4096 buffers exhausted the pool, {@code createVertexBuffer} returned
 * {@code BGFX_INVALID_HANDLE}, and the draw that followed read whichever stream
 * was last bound — which is exactly what spastic polygons and entity-shaped black
 * holes look like.
 *
 * <p>Measured: 117,814 rejected vertex buffers in one session, starting the
 * moment terrain streamed in.
 *
 * <h2>The mid-frame overwrite hazard, and how this class avoids it</h2>
 *
 * <p>{@code bgfx_update_dynamic_vertex_buffer} is <b>not</b> double-buffered. On
 * Metal, {@code BufferMtl::update} blits the new bytes straight into the existing
 * {@code MTL::Buffer} ({@code m_ptr}) — there is no orphaning. An update is a
 * command that runs before every draw of the frame, so a buffer used as
 * write → draw → write → draw within one frame would have <em>both</em> draws read
 * the final contents.
 *
 * <p>So an in-place update is only correct if the buffer has not already been
 * drawn this frame. {@link #lastUsedFrame} records the frame a handle was bound
 * for a draw. Once a buffer has been drawn in the current frame, a further write
 * <em>retires the handle and creates a fresh one</em> instead of updating it,
 * which restores ordering. The retired handle is destroyed and freed by bgfx at
 * the next frame boundary, so this costs at most one extra handle per buffer per
 * frame — bounded by the resource set, not by the number of binds.
 *
 * <h2>Handle sentinel</h2>
 *
 * <p>Invalid is {@link BgfxNative#INVALID_HANDLE} ({@code 0xFFFF}), never 0.
 * bgfx's {@code HandleAlloc} hands out {@code 0} first, so 0 is a valid handle and
 * using it as the sentinel rejects the very first buffer created.
 */
public final class BgfxBuffer extends GpuBuffer {

    private static final Logger LOG = LoggerFactory.getLogger("thermite/buffer");

    private boolean closed;

    /** bgfx handle; {@link BgfxNative#INVALID_HANDLE} when not yet created. */
    int handle = BgfxNative.INVALID_HANDLE;

    /** True when {@link #handle} is an index buffer, false for vertex. */
    boolean isIndex;

    /** 32-bit indices when {@link #isIndex}; fixed at creation. */
    boolean index32;

    /** True once {@link #handle} refers to a live bgfx buffer. */
    boolean uploaded;

    /**
     * {@code BgfxContext.framesPresented()} at the moment this buffer was last
     * bound for a draw; -1 when never used.
     *
     * <p>Compared against the current frame in {@link #ensureHandle} to detect
     * "already drawn this frame", which is what forces a fresh handle rather than
     * an in-place update. See the class comment.
     */
    private long lastUsedFrame = -1;

    /**
     * True when {@link #staging} holds bytes the GPU has not seen.
     *
     * <p>Distinct from {@link #uploaded}: a buffer can have a live handle and no
     * pending changes, which is the steady state for geometry that is drawn every
     * frame without being rewritten. {@link #uploadVertex} is called on <em>every</em>
     * draw, so without this flag every draw would re-upload the whole buffer.
     */
    private boolean dirty;

    /** Staging copy of the contents; null for size-only allocations. */
    final ByteBuffer staging;

    public BgfxBuffer(int usage, long size, ByteBuffer initial) {
        super(usage, size);
        // Native byte order is load-bearing, not a micro-optimisation. Vanilla
        // fills its uniform buffers by writing floats/ints straight into the
        // ByteBuffer returned by mapBuffer, and relies on that buffer being
        // nativeOrder — which is what LWJGL hands back from glMapBuffer. A
        // ByteBuffer.allocateDirect() defaults to BIG_ENDIAN instead, so a
        // size-only buffer (the dynamic-uniform ring, DynamicTransforms in
        // particular) would receive every float byte-swapped: 1.0f lands as
        // 3f 80 00 00, a denormal ~4.6e-41. A ModelViewMat of denormals
        // collapses every vertex to the origin and ColorModulator of denormals
        // writes alpha 0, so the draw is submitted (numPrims rises) but
        // rasterises nothing.
        //
        // ByteBuffer.duplicate()/slice() reset the byte order to BIG_ENDIAN
        // regardless of the parent's order, so the order must be re-applied after
        // every duplicate — here, and again in BgfxCommandEncoder.mapBuffer where
        // vanilla receives the view it actually writes floats through.
        this.staging = (initial != null
                ? initial.duplicate()
                : ByteBuffer.allocateDirect((int) Math.min(size, Integer.MAX_VALUE - 8)))
                .order(java.nio.ByteOrder.nativeOrder());
    }

    /** True when this buffer has never had a bgfx handle allocated. */
    boolean hasHandle() {
        return handle != BgfxNative.INVALID_HANDLE;
    }

    /**
     * Records that the buffer was bound for a draw in the current frame.
     *
     * <p>Called from the bind path. A later {@link #invalidate()} then knows an
     * in-place update would be observed by the already-recorded draw, and has to
     * allocate instead.
     */
    void markUsed() {
        lastUsedFrame = BgfxContext.framesPresented();
    }

    /** The bytes currently in the staging copy, clamped to the declared size. */
    private byte[] stagedBytes() {
        byte[] bytes = new byte[(int) Math.min(size(), staging.capacity())];
        ByteBuffer src = staging.duplicate();
        src.clear();
        src.limit(bytes.length);
        src.get(bytes);
        return bytes;
    }

    /**
     * Creates the handle, or updates the existing one, and returns true on
     * success.
     *
     * <p>The three cases, in order:
     *
     * <ol>
     *   <li><b>No handle yet</b> — create. Initial allocation, once per buffer.</li>
     *   <li><b>Handle exists and has not been drawn this frame</b> — update in
     *       place. This is the common path and costs no handle.</li>
     *   <li><b>Handle exists but was already drawn this frame</b> — retire it and
     *       create a replacement, because an in-place update would be visible to
     *       the draw that was already recorded. See the class comment.</li>
     * </ol>
     *
     * <p>Vertex buffers need the pipeline layout because bgfx's
     * {@code create_dynamic_vertex_buffer_mem} takes a {@code VertexLayout}; index
     * buffers do not.
     *
     * @param isIndex  which pool to allocate from. Separate from {@code index32}
     *                 on purpose: a 16-bit index buffer is an index buffer with
     *                 {@code index32 == false}, and conflating the two routed
     *                 every 16-bit index buffer down the vertex path, where it
     *                 failed for want of a layout. Vanilla's chunk meshes are
     *                 almost all 16-bit, so that alone stopped terrain drawing.
     * @param layout   the pipeline's layout, required for vertex buffers
     * @param index32  whether index data is 32-bit; ignored for vertex buffers
     * @return true when {@link #handle} is usable
     */
    private boolean ensureHandle(boolean isIndex, VertexLayoutBuilder.VbLayout layout,
                                 boolean index32) {
        if (closed) return false;

        // Steady state: a live handle with nothing changed since the last upload.
        // This is the overwhelmingly common path (geometry drawn every frame and
        // written once), so it must not touch bgfx at all.
        if (hasHandle() && !dirty) return true;

        boolean alreadyDrawnThisFrame = lastUsedFrame == BgfxContext.framesPresented();
        boolean needFresh = !hasHandle() || alreadyDrawnThisFrame;

        byte[] bytes = stagedBytes();

        if (!needFresh) {
            // Case 2: in-place update, no handle cost.
            if (isIndex) {
                BgfxNative.updateDynamicIndexBuffer(handle, 0, bytes);
            } else {
                BgfxNative.updateDynamicVertexBuffer(handle, 0, bytes);
            }
            dirty = false;
            return true;
        }

        // Case 1 or 3. Retire the old handle first; bgfx frees it at the next
        // frame boundary. The replacement is created immediately so this frame's
        // remaining draws see the new contents.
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
            // A vertex buffer with no layout cannot be created: bgfx derives the
            // stride from it. Reported rather than silently mis-bound.
            LOG.error("cannot create vertex buffer of {} bytes: no pipeline layout", bytes.length);
            return false;
        }

        if (created == BgfxNative.INVALID_HANDLE) {
            LOG.error("bgfx rejected {} buffer of {} bytes "
                            + "(dynamic pools: {} idx, {} vtx, {} layouts live)",
                    isIndex ? "index" : "vertex", bytes.length,
                    BgfxNative.poolStats()[0], BgfxNative.poolStats()[1],
                    BgfxNative.poolStats()[3]);
            handle = BgfxNative.INVALID_HANDLE;
            uploaded = false;
            return false;
        }

        handle = created;
        uploaded = true;
        dirty = false;
        // A fresh handle has not been drawn yet; clearing this lets the next
        // write in the same frame take the cheap in-place path if no draw
        // intervenes.
        lastUsedFrame = -1;
        return true;
    }

    /**
     * Ensures a vertex handle exists and matches {@code layout}.
     *
     * @return true when {@link #handle} is usable
     */
    void uploadVertex(VertexLayoutBuilder.VbLayout layout) {
        if (closed) return;
        ensureHandle(false, layout, false);
    }

    /**
     * Ensures an index handle exists.
     *
     * @param index32 whether the staged data is 32-bit indices
     */
    void uploadIndex(boolean index32) {
        if (closed) return;
        ensureHandle(true, null, index32);
    }

    /** Destroys the current bgfx handle, if any. bgfx frees it next frame. */
    private void releaseHandle() {
        if (handle == BgfxNative.INVALID_HANDLE) return;
        if (isIndex) {
            BgfxNative.destroyDynamicIndexBuffer(handle);
        } else {
            BgfxNative.destroyDynamicVertexBuffer(handle);
        }
        handle = BgfxNative.INVALID_HANDLE;
        uploaded = false;
    }

    /**
     * Marks the contents dirty, so the next bind pushes them to the GPU.
     *
     * <p>Deliberately does not touch the handle: the next
     * {@link #ensureHandle} decides between an in-place update and a fresh
     * handle, depending on whether a draw has already consumed this buffer this
     * frame.
     */
    void invalidate() {
        dirty = true;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        releaseHandle();
    }

    @Override
    public boolean isClosed() {
        return closed;
    }
}
