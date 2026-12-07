package dev.thermite.client.sodium;

import net.caffeinemc.mods.sodium.client.gl.array.GlVertexArray;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlBuffer;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlBufferMapping;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlBufferMapFlags;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlBufferStorageFlags;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlBufferTarget;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlBufferUsage;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlImmutableBuffer;
import net.caffeinemc.mods.sodium.client.gl.buffer.GlMutableBuffer;
import net.caffeinemc.mods.sodium.client.gl.device.CommandList;
import net.caffeinemc.mods.sodium.client.gl.device.DrawCommandList;
import net.caffeinemc.mods.sodium.client.gl.sync.GlFence;
import net.caffeinemc.mods.sodium.client.gl.tessellation.GlPrimitiveType;
import net.caffeinemc.mods.sodium.client.gl.tessellation.GlTessellation;
import net.caffeinemc.mods.sodium.client.gl.tessellation.TessellationBinding;
import net.caffeinemc.mods.sodium.client.gl.util.EnumBitField;

import java.nio.ByteBuffer;

/**
 * A {@code CommandList} that records nothing.
 *
 * <h2>Status: stub</h2>
 *
 * <p>Sodium issues GL through this interface ({@code glBufferData},
 * {@code glMapBufferRange}, {@code glMultiDrawElementsBaseVertex}, VAO creation,
 * fences). All of it is dropped here. The point is not that this renders — it
 * does not — but that the interface is expressed against bgfx instead of GL one
 * method at a time, with the shape fixed first.
 *
 * <p>The object-returning methods ({@link #createMutableBuffer()} and friends)
 * return Sodium's own Java-side handles, not GL names. That is safe because those
 * classes are plain carriers — {@code GlMutableBuffer} is a {@code long size}
 * and an int handle — and it lets Sodium's bookkeeping run to the point where a
 * real implementation would take over. The two that cannot be defaulted out are
 * {@link #mapBuffer} and {@link #createFence}: both are the seam a bgfx
 * implementation has to replace, since bgfx's equivalent is its dynamic
 * {@code writeBuffer} / {@code bgfx_frame} synchronisation rather than a mapped
 * pointer and a GL sync object.
 */
final class SodiumCommandList implements CommandList {

    private final SodiumRenderDevice device;

    SodiumCommandList(SodiumRenderDevice device) {
        this.device = device;
    }

    // ------------------------------------------------------------- buffer objects

    @Override
    public GlMutableBuffer createMutableBuffer() {
        return new GlMutableBuffer();
    }

    @Override
    public GlImmutableBuffer createImmutableBuffer(
            long size, EnumBitField<GlBufferStorageFlags> flags) {
        // The constructor takes the flags; size is applied by allocateStorage.
        return new GlImmutableBuffer(flags);
    }

    @Override
    public GlTessellation createTessellation(
            GlPrimitiveType primitiveType, TessellationBinding[] bindings) {
        // Sodium's VAO-backed tessellation; the bindings are recorded, not
        // uploaded. A bgfx implementation replaces this with a vertex layout plus
        // a submission record, so the return is a null-object rather than a GL VAO.
        return new StubTessellation(primitiveType);
    }

    @Override
    public void bindVertexArray(GlVertexArray array) {
        // No VAO state to bind: bgfx vertex layout lives in the program.
    }

    @Override
    public void unbindVertexArray() {
    }

    @Override
    public void deleteVertexArray(GlVertexArray array) {
    }

    // ------------------------------------------------------------- uploads

    @Override
    public void allocateStorage(GlMutableBuffer buffer, long size,
                                GlBufferUsage usage) {
        buffer.setSize(size);
    }

    @Override
    public void uploadData(GlMutableBuffer buffer, ByteBuffer data,
                           GlBufferUsage usage) {
        // A bgfx implementation copies into its own staging buffer here and calls
        // bgfx_update_buffer; nothing is copied yet.
    }

    @Override
    public void uploadDataToOffset(GlMutableBuffer buffer, int handle, long offset,
                                   int length) {
    }

    @Override
    public void copyBufferSubData(GlBuffer src, GlBuffer dst, long readOffset,
                                  long writeOffset, long length) {
    }

    @Override
    public void bindBuffer(GlBufferTarget target, GlBuffer buffer) {
    }

    @Override
    public void deleteBuffer(GlBuffer buffer) {
        buffer.invalidateHandle();
    }

    // ------------------------------------------------------------- mapping

    /**
     * Returns a mapping over a heap buffer rather than a driver-mapped pointer.
     *
     * <p>Sodium's {@code MappedStagingBuffer} writes through the mapping and never
     * reads it back, so a heap buffer is sufficient to keep it running — but it
     * means the bytes never reach the GPU. That is the correct stub: it isolates
     * "does Sodium's scheduling work without GL" from "can we upload", which are
     * two separate problems.
     */
    @Override
    public GlBufferMapping mapBuffer(GlBuffer buffer, long offset, long length,
                                     EnumBitField<GlBufferMapFlags> flags) {
        return new GlBufferMapping(buffer, ByteBuffer.allocate((int) length));
    }

    @Override
    public void unmap(GlBufferMapping mapping) {
        mapping.dispose();
    }

    @Override
    public void flushMappedRange(GlBufferMapping mapping, int offset, int length) {
    }

    // ------------------------------------------------------------- synchronisation

    /**
     * A fence that reports as already signalled.
     *
     * <p>bgfx has no GL sync object; its equivalent is the frame boundary, which
     * is why {@link SodiumDrawCommandList} can treat every submission as complete.
     * Returning a real {@code GlFence} would call {@code glFenceSync} and fail, so
     * this is a zero-handle instance whose {@code isCompleted()} is true.
     */
    @Override
    public GlFence createFence() {
        return new GlFence(0L);
    }

    // ------------------------------------------------------------- draws

    @Override
    public DrawCommandList beginTessellating(GlTessellation tessellation) {
        return new SodiumDrawCommandList();
    }

    @Override
    public void deleteTessellation(GlTessellation tessellation) {
        tessellation.unbind(this);
    }

    @Override
    public void flush() {
    }

    @Override
    public void close() {
    }

    /** The device this list belongs to, for a later implementation to consult. */
    SodiumRenderDevice device() {
        return device;
    }

    /** A {@link GlTessellation} that binds nothing. */
    private record StubTessellation(GlPrimitiveType primitiveType) implements GlTessellation {
        @Override
        public void delete(CommandList commands) {
        }

        @Override
        public void bind(CommandList commands) {
        }

        @Override
        public void unbind(CommandList commands) {
        }

        @Override
        public GlPrimitiveType getPrimitiveType() {
            return primitiveType;
        }
    }
}
