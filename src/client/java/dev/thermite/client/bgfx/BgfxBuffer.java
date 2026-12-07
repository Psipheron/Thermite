package dev.thermite.client.bgfx;

import com.mojang.blaze3d.buffers.GpuBuffer;
import dev.thermite.client.bgfx.ffm.BgfxNative;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;

/**
 * A bgfx-backed buffer.
 *
 * <p>Vertex and index buffers are created empty here and filled by
 * {@code writeToBuffer}. bgfx has no {@code bgfx_update_buffer} in this build,
 * so a buffer that is written after creation is uploaded by recreating it —
 * see {@link #upload}.
 *
 * <p>The retained CPU copy is deliberate for now: it is the staging area for
 * that recreate-on-write path. Once {@code writeToBuffer} is not the only
 * mutation, this should move to dynamic buffers
 * ({@code bgfx_create_dynamic_vertex_buffer} + {@code bgfx_update_dynamic_*},
 * both exported).
 */
public final class BgfxBuffer extends GpuBuffer {

    private static final Logger LOG = LoggerFactory.getLogger("thermite/buffer");

    private boolean closed;

    /** bgfx handle for a vertex or index buffer; 0 when not applicable. */
    int handle;

    /** True when {@link #handle} is an index buffer, false for vertex. */
    boolean isIndex;

    /** 32-bit indices when {@link #isIndex}. bgfx needs this at creation time. */
    boolean index32;

    /** True once {@link #handle} has real contents uploaded. */
    boolean uploaded;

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

    /**
     * Uploads the staging contents under an explicit vertex layout.
     *
     * <p>The layout must be supplied by the caller because bgfx keeps no global
     * "current layout": {@code bgfx_create_vertex_buffer} takes a pointer to the
     * {@code VertexLayout} struct, and there is no way to read one back from a
     * handle. Passing the pipeline's own layout is the only correct option once
     * more than one pipeline exists.
     *
     * <p>Replaces any previous handle. bgfx's {@code create_*_buffer} takes
     * ownership of the memory and there is no update path in this build, so
     * rewriting means creating again.
     */
    void uploadVertex(VertexLayoutBuilder.VbLayout layout) {
        if (closed || uploaded) return;
        releaseHandle();
        isIndex = false;

        byte[] bytes = new byte[(int) Math.min(size(), staging.capacity())];
        ByteBuffer src = staging.duplicate();
        src.clear();
        src.limit(bytes.length);
        src.get(bytes);

        handle = BgfxNative.createVertexBuffer(bytes, layout.attribs(), layout.counts(),
                layout.types(), layout.normalized(), layout.asInt());
        uploaded = handle != 0 && handle != 0xffff;
        if (!uploaded) {
            LOG.error("bgfx rejected vertex buffer of {} bytes", bytes.length);
            handle = 0;
        }
    }

    /** As {@link #uploadVertex}, for 16/32-bit index data. */
    void uploadIndex(boolean index32) {
        if (closed || uploaded) return;
        releaseHandle();
        isIndex = true;
        this.index32 = index32;

        byte[] bytes = new byte[(int) Math.min(size(), staging.capacity())];
        ByteBuffer src = staging.duplicate();
        src.clear();
        src.limit(bytes.length);
        src.get(bytes);

        handle = BgfxNative.createIndexBuffer(bytes, index32);
        uploaded = handle != 0 && handle != 0xffff;
        if (!uploaded) {
            LOG.error("bgfx rejected index buffer of {} bytes (index32={})", bytes.length, index32);
            handle = 0;
        }
    }

    /** Destroys the current bgfx handle, if any, without touching {@link #uploaded}. */
    private void releaseHandle() {
        if (handle == 0) return;
        if (isIndex) {
            BgfxNative.destroyIndexBuffer(handle);
        } else {
            BgfxNative.destroyVertexBuffer(handle);
        }
        handle = 0;
    }

    /** Mark the contents dirty so the next bind re-uploads. */
    void invalidate() {
        uploaded = false;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (handle != 0) {
            if (isIndex) {
                BgfxNative.destroyIndexBuffer(handle);
            } else {
                BgfxNative.destroyVertexBuffer(handle);
            }
            handle = 0;
        }
    }

    @Override
    public boolean isClosed() {
        return closed;
    }
}
