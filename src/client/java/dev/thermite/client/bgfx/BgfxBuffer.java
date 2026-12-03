package dev.thermite.client.bgfx;

import com.mojang.blaze3d.buffers.GpuBuffer;

import java.nio.ByteBuffer;

/**
 * A bgfx-backed buffer handle.
 *
 * <p>Skeleton status: holds size/usage and, for buffers created from a
 * ByteBuffer, a retained copy so {@link BgfxCommandEncoder#writeToBuffer} can be
 * exercised before real bgfx allocations exist. Note that keeping a CPU copy is
 * a placeholder, not a design: the real implementation should hold only a
 * {@code BufferHandle} and stream through {@code bgfx_update_buffer}, because
 * retaining vertex data on the heap defeats the entire point of the chunk path.
 */
public final class BgfxBuffer extends GpuBuffer {

    private boolean closed;

    /** Set once a bgfx handle exists. Zero means "not allocated". */
    int handle;

    /** Placeholder backing store; null for size-only allocations. */
    final ByteBuffer staging;

    public BgfxBuffer(int usage, long size, ByteBuffer initial) {
        super(usage, size);
        // Always keep CPU storage for now. Vanilla creates size-only buffers and
        // then populates them via writeToBuffer, so a null staging buffer here
        // crashes on the very first uniform upload. The real implementation drops
        // this entirely in favour of a bgfx BufferHandle.
        this.staging = initial != null
                ? initial.duplicate()
                : ByteBuffer.allocateDirect((int) Math.min(size, Integer.MAX_VALUE - 8));
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        // TODO: bgfx::destroy(BufferHandle) once allocations are real.
        handle = 0;
    }

    @Override
    public boolean isClosed() {
        return closed;
    }
}
