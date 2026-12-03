package dev.thermite.client.bgfx;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.buffers.GpuFence;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuQuery;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.function.Supplier;

/**
 * Command recording.
 *
 * <p>In bgfx, "commands" are not recorded into a list and then submitted — calls
 * such as {@code bgfx_set_state} and {@code bgfx_draw_*} are themselves the
 * submission and are ordered into the current view. This encoder therefore holds
 * no command list; it translates each call straight through.
 *
 * <p>Skeleton status: the buffer/texture upload paths are implemented far enough
 * to be exercised, and the draw paths are stubs that record intent. Nothing here
 * allocates a bgfx resource yet, because a shader container is required before a
 * draw can be expressed.
 */
public final class BgfxCommandEncoder implements CommandEncoder {

    private final BgfxDevice device;

    BgfxCommandEncoder(BgfxDevice device) {
        this.device = device;
    }

    // ---------------------------------------------------------------- render pass

    @Override
    public RenderPass createRenderPass(Supplier<String> label,
                                       GpuTextureView colorAttachment,
                                       OptionalInt clearColor) {
        return new BgfxRenderPass(device, label, colorAttachment, clearColor,
                null, OptionalDouble.empty());
    }

    @Override
    public RenderPass createRenderPass(Supplier<String> label,
                                       GpuTextureView colorAttachment,
                                       OptionalInt clearColor,
                                       GpuTextureView depthAttachment,
                                       OptionalDouble clearDepth) {
        return new BgfxRenderPass(device, label, colorAttachment, clearColor,
                depthAttachment, clearDepth);
    }

    // ---------------------------------------------------------------- clears

    @Override
    public void clearColorTexture(GpuTexture color, int clearColor) {
        // A clear with no render pass bound maps onto bgfx_set_view_clear for the
        // currently open view; until render passes own views this is a no-op.
    }

    @Override
    public void clearColorAndDepthTextures(GpuTexture color, int clearColor,
                                           GpuTexture depth, double clearDepth) {
        clearColorAndDepthTextures(color, clearColor, depth, clearDepth, 0, 0,
                color.getWidth(0), color.getHeight(0));
    }

    @Override
    public void clearColorAndDepthTextures(GpuTexture color, int clearColor,
                                           GpuTexture depth, double clearDepth,
                                           int x, int y, int width, int height) {
        // TODO: bind a framebuffer for `color`/`depth` and issue a scissored clear.
    }

    @Override
    public void clearDepthTexture(GpuTexture depth, double clearDepth) {
        // TODO as above, depth-only.
    }

    // ---------------------------------------------------------------- buffers

    @Override
    public void writeToBuffer(GpuBufferSlice slice, ByteBuffer data) {
        BgfxBuffer buffer = (BgfxBuffer) slice.buffer();
        long offset = slice.offset();
        long length = slice.length();

        if (buffer.staging == null) {
            throw new IllegalStateException(
                    "buffer '" + buffer + "' was allocated without a CPU copy; "
                            + "writeToBuffer needs a mapped or staging path");
        }
        if (data.remaining() > length) {
            throw new IllegalArgumentException(
                    "write of " + data.remaining() + " exceeds slice length " + length);
        }
        // TODO: replace with bgfx_update_buffer(handle, offset, memory, length).
        // The memCopy below is deliberately against the retained staging copy so
        // the call is exercised and bounds-checked end-to-end.
        ByteBuffer dst = buffer.staging.duplicate();
        dst.position((int) offset);
        dst.put(data.duplicate().limit(data.duplicate().limit()));
    }

    @Override
    public GpuBuffer.MappedView mapBuffer(GpuBuffer buffer, boolean read, boolean write) {
        return mapBuffer(buffer.slice(), read, write);
    }

    @Override
    public GpuBuffer.MappedView mapBuffer(GpuBufferSlice slice, boolean read, boolean write) {
        BgfxBuffer buffer = (BgfxBuffer) slice.buffer();
        if (buffer.staging == null) {
            throw new IllegalStateException("cannot map a buffer allocated without CPU storage");
        }
        ByteBuffer view = buffer.staging.duplicate();
        view.position((int) slice.offset());
        view.limit((int) (slice.offset() + slice.length()));
        return new MappedViewImpl(view.slice(), slice.length());
    }

    @Override
    public void copyToBuffer(GpuBufferSlice source, GpuBufferSlice destination) {
        // TODO: bgfx_copy on the backend, or a blit for cross-buffer copies.
    }

    // ---------------------------------------------------------------- textures

    @Override
    public void writeToTexture(GpuTexture texture, NativeImage image) {
        writeToTexture(texture, image, 0, 0, 0, 0,
                image.getWidth(), image.getHeight(), 0, 0);
    }

    @Override
    public void writeToTexture(GpuTexture texture, NativeImage image,
                               int mipLevel, int depthOrLayer, int x, int y,
                               int width, int height, int sourceX, int sourceY) {
        // TODO: bgfx_update_texture_2d with the image's pixel pointer, honouring
        // the source rectangle. NativeImage exposes asByteBuffer() but the
        // sub-rect copy needs its row stride.
    }

    @Override
    public void writeToTexture(GpuTexture texture, ByteBuffer data, NativeImage.Format format,
                               int mipLevel, int depthOrLayer, int x, int y,
                               int width, int height) {
        // TODO: bgfx_update_texture_2d; the format argument selects the memory
        // layout, which must agree with the texture's TextureFormat.
    }

    @Override
    public void copyTextureToBuffer(GpuTexture source, GpuBuffer destination,
                                    long offset, Runnable callback, int mipLevel) {
        copyTextureToBuffer(source, destination, offset, callback, mipLevel,
                0, 0, source.getWidth(mipLevel), source.getHeight(mipLevel));
    }

    @Override
    public void copyTextureToBuffer(GpuTexture source, GpuBuffer destination,
                                    long offset, Runnable callback, int mipLevel,
                                    int x, int y, int width, int height) {
        // TODO: bgfx_read_texture is asynchronous (callback-based), which maps
        // onto the Runnable well: invoke it from the read-back callback.
        if (callback != null) {
            callback.run();
        }
    }

    @Override
    public void copyTextureToTexture(GpuTexture source, GpuTexture destination,
                                     int mipLevel, int x, int y, int width, int height,
                                     int destX, int destY) {
        // TODO: bgfx_blit.
    }

    @Override
    public void presentTexture(GpuTextureView textureView) {
        // The present pass: a fullscreen triangle sampling Minecraft's final
        // target into VIEW_MAIN. This is the single most important missing piece
        // for a first frame, and the one that requires a real shader program.
        BgfxContext.clearTo(0x000000ff);
    }

    // ---------------------------------------------------------------- fences / queries

    @Override
    public GpuFence createFence() {
        return new BgfxFence();
    }

    @Override
    public GpuQuery timerQueryBegin() {
        return BgfxDevice.NO_QUERY;
    }

    @Override
    public void timerQueryEnd(GpuQuery query) {
        // No GPU timer wired yet; bgfx exposes one through its profiler only.
    }

    /** Mapped view over a retained CPU copy. */
    private record MappedViewImpl(ByteBuffer data, long size) implements GpuBuffer.MappedView {
        @Override
        public ByteBuffer data() {
            return data;
        }

        @Override
        public void close() {
            // Nothing to unmap while the buffer lives on the heap.
        }
    }
}
