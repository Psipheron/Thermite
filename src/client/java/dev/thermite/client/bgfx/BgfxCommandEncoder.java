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
import dev.thermite.client.bgfx.ffm.BgfxNative;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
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

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger("thermite/encoder");

    private final BgfxDevice device;

    BgfxCommandEncoder(BgfxDevice device) {
        this.device = device;
    }

    // ---------------------------------------------------------------- render pass

    @Override
    public RenderPass createRenderPass(Supplier<String> label,
                                       GpuTextureView colorAttachment,
                                       OptionalInt clearColor) {
        traceAtlasPass(label, colorAttachment);
        return new BgfxRenderPass(device, label, colorAttachment, clearColor,
                null, OptionalDouble.empty());
    }

    /** Logs a pass whose label or target mentions an atlas, when tracing. */
    private static void traceAtlasPass(Supplier<String> label, GpuTextureView colorAttachment) {
        if (!Boolean.getBoolean("thermite.textureTrace")) return;
        String labelText;
        try { labelText = label == null ? "null" : String.valueOf(label.get()); }
        catch (RuntimeException ignored) { labelText = "?"; }
        String target = colorAttachment == null || colorAttachment.texture() == null
                ? "backbuffer" : String.valueOf(colorAttachment.texture().getLabel());
        if (target.contains("atlas") || labelText.contains("atlas")
                || labelText.contains("Animate") || labelText.contains("Sprite")) {
            System.out.printf("createRenderPass '%s' -> %s%n", labelText, target);
        }
    }

    @Override
    public RenderPass createRenderPass(Supplier<String> label,
                                       GpuTextureView colorAttachment,
                                       OptionalInt clearColor,
                                       GpuTextureView depthAttachment,
                                       OptionalDouble clearDepth) {
        if (Boolean.getBoolean("thermite.textureTrace")) {
            String labelText = null;
            try { labelText = label == null ? "null" : String.valueOf(label.get()); }
            catch (RuntimeException ignored) { labelText = "?"; }
            String target = colorAttachment == null || colorAttachment.texture() == null
                    ? "backbuffer" : String.valueOf(colorAttachment.texture().getLabel());
            if (target.contains("atlas") || (labelText != null && labelText.contains("atlas"))) {
                System.out.printf("createRenderPass '%s' -> %s depth=%s%n",
                        labelText, target,
                        depthAttachment == null ? "null" : depthAttachment.texture().getLabel());
            }
        }
        return new BgfxRenderPass(device, label, colorAttachment, clearColor,
                depthAttachment, clearDepth);
    }

    // ---------------------------------------------------------------- clears

    @Override
    public void clearColorTexture(GpuTexture color, int clearColor) {
        // Vanilla clears the main target through this family of calls, not through
        // a render pass's clear colour. Leaving them as no-ops means the backbuffer
        // is never cleared at all: the two swapchain buffers alternate between
        // whatever was last rendered into them, so the window appears to strobe
        // between two frames, and geometry draws over stale pixels.
        if (!isMainTarget(color)) {
            clearOffscreen(color, clearColor);
            return;
        }
        BgfxContext.clearTo(clearColor);
    }

    /**
     * Fills an offscreen render-target texture with a solid colour.
     *
     * <p>This is not an optimisation of a bgfx view clear — it replaces one.
     * Vanilla calls {@code clearColorTexture} on an intermediate target to give it
     * defined initial contents; the one that matters here is the lightmap:
     * {@code LightTexture}'s constructor clears its 16x16 texture to
     * {@code 0xFFFFFFFF} (white), and on any frame where the lightmap is not
     * rebuilt (there is no player to sample light from — the title screen, the
     * loading overlay) that white is what every lit fragment multiplies by.
     * Dropping the clear left the texture black, so every text/sprite drew as
     * black. bgfx evaluates a view's clear at frame time and a texture is not a
     * view, so the equivalent here is to write the pixels directly through the
     * texture's upload path, which is synchronous and therefore already ordered
     * before the pass that samples it.
     *
     * <p>Only RGBA8 is handled; the other formats (single-channel, depth) are not
     * used for intermediates that get cleared this way.
     */
    private static void clearOffscreen(GpuTexture color, int argb) {
        if (!(color instanceof BgfxTexture t) || !t.isRenderTarget()) return;
        int bpp = BgfxTexture.bytesPerPixel(t.getFormat());
        int width = t.getWidth(0);
        int height = t.getHeight(0);
        if (bpp != 4 || width <= 0 || height <= 0) return;

        int a = (argb >>> 24) & 0xff;
        int r = (argb >>> 16) & 0xff;
        int g = (argb >>> 8) & 0xff;
        int b = argb & 0xff;
        int rowBytes = width * bpp;
        byte[] pixels = new byte[rowBytes * height];
        for (int i = 0; i < pixels.length; i += 4) {
            pixels[i] = (byte) r;
            pixels[i + 1] = (byte) g;
            pixels[i + 2] = (byte) b;
            pixels[i + 3] = (byte) a;
        }
        t.upload(0, 0, 0, 0, width, height, pixels, rowBytes);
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
        // Depth matters as much as colour here. The GUI pipelines test depth but
        // the main target has no depth attachment of its own, so the depth buffer
        // bgfx allocates for the backbuffer persists across frames unless cleared.
        // Each frame then writes progressively closer values and every fragment
        // that fails the comparison vanishes, which looks like polygons randomly
        // disappearing and reappearing.
        if (!isMainTarget(color)) {
            clearOffscreen(color, clearColor);
            return;
        }
        BgfxContext.clearColorAndDepth(clearColor, (float) clearDepth);
    }

    @Override
    public void clearDepthTexture(GpuTexture depth, double clearDepth) {
        // Only the backbuffer's implicit depth target is supported; a clear on any
        // other texture needs a framebuffer object for it, which does not exist yet.
        BgfxContext.clearDepthOnly((float) clearDepth);
    }

    /** True for Minecraft's main render target, i.e. the visible backbuffer. */
    private static boolean isMainTarget(GpuTexture texture) {
        if (texture == null) return true;
        String label;
        try {
            label = texture.getLabel();
        } catch (RuntimeException ignored) {
            return false;
        }
        return label != null && label.startsWith("Main");
    }

    // ---------------------------------------------------------------- buffers

    @Override
    public void writeToBuffer(GpuBufferSlice slice, ByteBuffer data) {
        BgfxBuffer buffer = (BgfxBuffer) slice.buffer();
        long offset = slice.offset();
        long length = slice.length();

        // Staging may have been released after an earlier upload; re-acquire it.
        // Chunk geometry is written once and its CPU copy dropped to keep heap
        // from scaling with section count, but a section can be rebuilt, which
        // arrives here again.
        if (!buffer.prepareWrite()) {
            throw new IllegalStateException(
                    "buffer '" + buffer + "' cannot provide CPU storage for writeToBuffer");
        }
        if (data.remaining() > length) {
            throw new IllegalArgumentException(
                    "write of " + data.remaining() + " exceeds slice length " + length);
        }
        ByteBuffer dst = buffer.staging.duplicate();
        dst.position((int) offset);
        dst.put(data.duplicate());

        // The bgfx handle was built from a snapshot of `staging`, and this build
        // exports no bgfx_update_buffer, so the only way to get the new contents
        // onto the GPU is to rebuild the buffer at the next bind. Without this the
        // handle keeps the bytes it was first uploaded with — for a uniform
        // buffer that is its zero-filled allocation, so every uniform written
        // after the first upload reads as zero.
        buffer.invalidate();
    }

    @Override
    public GpuBuffer.MappedView mapBuffer(GpuBuffer buffer, boolean read, boolean write) {
        return mapBuffer(buffer.slice(), read, write);
    }

    @Override
    public GpuBuffer.MappedView mapBuffer(GpuBufferSlice slice, boolean read, boolean write) {
        BgfxBuffer buffer = (BgfxBuffer) slice.buffer();
        if (!buffer.prepareWrite()) {
            throw new IllegalStateException("cannot map a buffer allocated without CPU storage");
        }
        ByteBuffer view = buffer.staging.duplicate();
        view.position((int) slice.offset());
        view.limit((int) (slice.offset() + slice.length()));
        // ByteBuffer.duplicate() resets the byte order to BIG_ENDIAN regardless of
        // the parent's order (verified on this JDK: duplicate()/slice() do not
        // propagate order). Vanilla writes the returned view as floats/ints — a
        // FloatBuffer built from it inherits this order — and LWJGL's real
        // glMapBuffer hands back a nativeOrder buffer, so we must re-apply
        // nativeOrder here or every mapped uniform write lands byte-swapped
        // (1.0f -> 3f 80 00 00) and collapses geometry to a transparent point.
        view.order(java.nio.ByteOrder.nativeOrder());
        // A mapped write mutates the staging bytes directly, so the bgfx handle —
        // built from an earlier snapshot — is stale. Invalidate on open and close
        // so the next bind re-uploads. This is the path vanilla's ring buffers use
        // (MappableRingBuffer), where the mapped write is the only mutation and no
        // writeToBuffer ever follows; without invalidating here the handle keeps
        // its zero-initialised contents and every vertex reads as zero.
        if (write) buffer.invalidate();
        return new MappedViewImpl(view, slice.length(), write ? buffer : null);
    }

    /**
     * Copies bytes between two buffers' CPU copies.
     *
     * <p>Vanilla uses this to move data it built in one buffer into a ring of
     * GPU-visible buffers, and in particular to fill the per-frame uniform
     * buffer that {@code setUniform} later slices. Leaving it a no-op is not a
     * missing optimisation: the destination stays at its allocation value (zero),
     * so every uniform read from it uploads as zero — matrices collapse geometry
     * to a degenerate point and nothing is rasterised, with no error anywhere.
     *
     * <p>Both sides are {@code BgfxBuffer}s with retained staging contents, so the
     * copy is a plain {@code ByteBuffer} transfer at the slices' offsets. It is
     * bounded by the destination slice length rather than the source's, matching
     * the GL contract that the copy never writes outside the destination.
     */
    @Override
    public void copyToBuffer(GpuBufferSlice source, GpuBufferSlice destination) {
        if (!(source.buffer() instanceof BgfxBuffer src)
                || !(destination.buffer() instanceof BgfxBuffer dst)) {
            return;
        }
        if (src.staging == null || dst.staging == null) return;

        int length = (int) Math.min(source.length(), destination.length());
        if (length <= 0) return;

        // Clamp to what both buffers can actually hold, so a slice whose length
        // overstates its buffer cannot throw mid-frame.
        length = Math.min(length, src.staging.capacity() - (int) source.offset());
        length = Math.min(length, dst.staging.capacity() - (int) destination.offset());
        if (length <= 0) return;

        ByteBuffer from = src.staging.duplicate();
        from.position((int) source.offset());
        from.limit((int) source.offset() + length);

        ByteBuffer to = dst.staging.duplicate();
        to.position((int) destination.offset());
        to.put(from);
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
        if (!(texture instanceof BgfxTexture t)) return;
        if (Boolean.getBoolean("thermite.textureTrace")) {
            System.out.printf("WRITE %s %dx%d at (%d,%d)%n",
                    texture.getLabel(), width, height, x, y);
        }

        // Repack the region row-tight before handing it over: the deferred upload
        // may not run until the first draw, by which time the NativeImage has
        // been closed. bgfx wants a Memory* whose size matches the packed data,
        // and the pitch is then exactly width * bpp.
        // Repack the region row-tight: the source image's stride is wider than
        // the region, and bgfx reads `height` rows of the pitch we declare.
        // The copy is also what lets the upload be deferred — the deferred replay
        // happens after the NativeImage may have been closed.
        int bpp = image.format().components();
        int stride = image.getWidth() * bpp;
        int rowBytes = width * bpp;
        byte[] pixels = new byte[rowBytes * height];
        java.lang.foreign.MemorySegment src = java.lang.foreign.MemorySegment
                .ofAddress(image.getPointer())
                .reinterpret((long) image.getHeight() * stride);
        for (int row = 0; row < height; row++) {
            long from = (long) (sourceY + row) * stride + (long) sourceX * bpp;
            java.lang.foreign.MemorySegment.copy(src, from,
                    java.lang.foreign.MemorySegment.ofArray(pixels),
                    (long) row * rowBytes, rowBytes);
        }

        t.upload(mipLevel, depthOrLayer, x, y, width, height, pixels, rowBytes);
    }

    @Override
    public void writeToTexture(GpuTexture texture, ByteBuffer data, NativeImage.Format format,
                               int mipLevel, int depthOrLayer, int x, int y,
                               int width, int height) {
        if (!(texture instanceof BgfxTexture t)) return;
        if (Boolean.getBoolean("thermite.textureTrace")) {
            System.out.printf("WRITEBUF %s %dx%d at (%d,%d)%n",
                    texture.getLabel(), width, height, x, y);
        }

        int bpp = BgfxTexture.bytesPerPixel(texture.getFormat());
        int rowBytes = width * bpp;
        byte[] pixels = new byte[rowBytes * height];
        java.nio.ByteBuffer src = data.duplicate();
        src.rewind();
        src.get(pixels);

        t.upload(mipLevel, depthOrLayer, x, y, width, height, pixels, rowBytes);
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
        // bgfx_blit is the GPU-side region copy this maps onto. It has to run
        // inside a view, so the copy is issued on the scratch blit view — a view
        // of its own, below every render pass's view, so the copy executes before
        // anything that samples the destination.
        //
        // Two of the three GpuTexture implementations can be blitted: a real
        // BgfxTexture (it has a handle) and nothing else. A null or foreign
        // texture is silently skipped rather than throwing, matching the rest of
        // this encoder — vanilla issues copies for resources that may not have
        // been realised yet.
        if (!(source instanceof BgfxTexture src) || !(destination instanceof BgfxTexture dst)) {
            return;
        }
        int srcHandle = src.handle();
        int dstHandle = dst.handle();
        if (srcHandle == 0 || dstHandle == 0) return;

        if (Boolean.getBoolean("thermite.textureTrace")) {
            System.out.printf("copyTextureToTexture '%s' -> '%s' %dx%d at (%d,%d) -> (%d,%d)%n",
                    src.getLabel(), dst.getLabel(), width, height, x, y, destX, destY);
        }

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment regions = arena.allocate((long) BgfxNative.TEXTURE_REGION_SIZE * 2, 8);
            regions.fill((byte) 0);
            // Depth is 1 (one layer): these are 2D textures, and bgfx reads
            // depth==0 as "the rest", which for a 2D copy would be the whole
            // (single) layer anyway, but stating 1 is unambiguous.
            BgfxNative.writeTextureRegion(regions, 0,
                    dstHandle, mipLevel, destX, destY, 0, width, height, 1);
            BgfxNative.writeTextureRegion(regions, BgfxNative.TEXTURE_REGION_SIZE,
                    srcHandle, mipLevel, x, y, 0, width, height, 1);

            MemorySegment dstRegion = regions.asSlice(0, BgfxNative.TEXTURE_REGION_SIZE);
            MemorySegment srcRegion = regions.asSlice(BgfxNative.TEXTURE_REGION_SIZE,
                    BgfxNative.TEXTURE_REGION_SIZE);
            BgfxNative.blit(BgfxContext.BLIT_VIEW, dstRegion, srcRegion);
        }
    }

    @Override
    public void presentTexture(GpuTextureView textureView) {
        // Nothing to do. bgfx has no separate "backbuffer texture" to blit into:
        // every BgfxRenderPass points view 0 at BGFX_INVALID_HANDLE (the
        // backbuffer), so Minecraft's draws already landed there in submission
        // order. A fullscreen blit here would need a sampler in the fragment
        // stage, which this bgfx build fails to reflect (see BlitShader).
        //
        // The earlier body cleared the whole view to black at this point, which
        // erased the frame that had just been rendered.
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
    private record MappedViewImpl(ByteBuffer data, long size, BgfxBuffer dirtyOnClose)
            implements GpuBuffer.MappedView {
        @Override
        public ByteBuffer data() {
            return data;
        }

        @Override
        public void close() {
            // Re-invalidate on close: the caller may have written through
            // {@link #data()} after the map opened, so the bgfx handle is stale
            // again and the next bind must re-upload.
            if (dirtyOnClose != null) dirtyOnClose.invalidate();
        }
    }
}
