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
 * <p>Draws and resource creation do not happen here: a render pass owns those, and
 * {@link BgfxRenderPass} forwards each of them straight to bgfx. This class
 * covers what vanilla asks the encoder for outside a pass — clears, buffer and
 * texture uploads, mapped buffers, copies and fences.
 */
public final class BgfxCommandEncoder implements CommandEncoder {

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger("thermite/encoder");

    /**
     * Enables the per-clear tracing in {@link #clearOffscreen}.
     *
     * <p>Hoisted to a static final because the label lookup it guards is itself an
     * allocation: {@code getLabel()} builds a new String on every call, and this
     * path runs once per item-atlas slot fill.
     */
    private static final boolean DEBUG_CLEAR_TRACE =
            Boolean.getBoolean("thermite.clearTrace");

    /**
     * Reusable fill buffer for {@link #clearOffscreen}.
     *
     * <p>A clear allocates {@code width * height * 4} bytes and fills it with one
     * colour. For the 512x512 item atlas that is 1 MiB — over G1's humongous
     * threshold, so each clear became a humongous allocation that has to be
     * collected by a full or concurrent cycle rather than promoted cheaply.
     * Measured with JFR: {@code clearOffscreen} was 11.7% of sampled allocation
     * (9.8 GB of 83.4 GB) and the run logged 328 humongous allocations plus 8
     * evacuation failures, which is the humongous path failing to keep up.
     *
     * <p>Reused only for clears of textures that already have a handle, because those
     * bytes are consumed synchronously by {@link BgfxTexture#upload} before it
     * returns. A clear of a texture with no handle yet may be retained in that
     * texture's pending list, so it keeps its own array — a shared buffer would be
     * overwritten by the next clear before the replay ran. The buffer is refilled
     * only when the requested colour differs from the one already in it, so a run of
     * identical clears costs no writes at all.
     */
    private byte[] clearScratch;
    private int clearScratchArgb = -1;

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
            // clearColorTexture has no rect: it means the whole surface.
            clearOffscreen(color, clearColor, 0, 0,
                    color.getWidth(0), color.getHeight(0));
            return;
        }
        BgfxContext.clearTo(clearColor);
    }

    /**
     * Fills a <b>rectangle</b> of an offscreen render-target texture with a solid
     * colour.
     *
     * <p>This is not an optimisation of a bgfx view clear — it replaces one. bgfx
     * evaluates a view's clear at frame time and a texture is not a view, so the
     * equivalent is to write the pixels through the texture's upload path, which is
     * synchronous and therefore already ordered before the pass that samples it.
     * The case that first needed it is the lightmap: {@code LightTexture}'s
     * constructor clears its 16x16 texture to white, and on any frame where the
     * lightmap is not rebuilt that white is what every lit fragment multiplies by.
     * Dropping the clear left it black, so every lit surface drew black.
     *
     * <p>The RECTANGLE is not an optimisation either, and ignoring it is what made
     * the inventory icons disappear. {@code ItemRenderer} fills its atlas one icon
     * slot at a time and, for each slot, clears exactly that slot before rendering
     * the icon into it, through the 8-argument
     * {@code clearColorAndDepthTextures(color, color, depth, depth, x, y, w, h)}.
     * Treating that as "clear the whole texture" erases every icon already
     * rasterised into the other slots, so only the LAST icon of the batch survives.
     * Measured: the atlas held 138,513 non-black pixels at frame 858 and 2,432 —
     * one 64x64 icon — from frame 881 onward, with no frame-buffer collision and no
     * per-view clear involved. The log names the caller directly: consecutive
     * {@code CLEAR-OFFSCREEN 'UI items atlas' ... 1024x1024} lines, one per slot.
     *
     * <p>Only RGBA8 is handled; the other formats (single-channel, depth) are not
     * used for intermediates that get cleared this way.
     */
    private void clearOffscreen(GpuTexture color, int argb,
                                int x, int y, int width, int height) {
        clearOffscreen(color, null, argb, 0.0, x, y, width, height);
    }

    private void clearOffscreen(GpuTexture color, GpuTexture depth, int argb,
                                double depthValue, int x, int y, int width, int height) {
        if (!(color instanceof BgfxTexture t) || !t.isRenderTarget()) return;
        int bpp = BgfxTexture.bytesPerPixel(t.getFormat());
        int texWidth = t.getWidth(0);
        int texHeight = t.getHeight(0);
        if (bpp != 4 || texWidth <= 0 || texHeight <= 0) return;

        // Clamp the requested rect to the texture rather than trusting the caller:
        // a region that runs off the edge would otherwise upload past the end of a
        // row, which shears the image instead of failing loudly.
        //
        // The rect arrives from ItemRenderer already converted to the convention
        // this upload uses, so no Y mirror belongs here. Its bytecode passes
        // y = atlasHeight - allocY - size (verified by disassembling the caller),
        // which is the same pre-conversion the scissor gets, and BgfxRenderPass
        // forwards a scissored rect unchanged on a flipped target. Since the item
        // atlas is a flipped target, the icon for a slot is rasterised into storage
        // rows [y, y+size) — measured — so the clear for that slot must cover the
        // same storage rows. Mirroring y here would clear a band 512 rows away from
        // the icon and leave the previous attempt's pixels in place.
        int x0 = Math.max(0, x);
        int y0 = Math.max(0, y);
        int x1 = Math.min(texWidth, x + width);
        int y1 = Math.min(texHeight, y + height);
        int w = x1 - x0;
        int h = y1 - y0;
        if (w <= 0 || h <= 0) return;

        if (DEBUG_CLEAR_TRACE) {
            String clrLabel = null;
            try { clrLabel = t.getLabel(); } catch (RuntimeException ignored) { }
            if (clrLabel != null && clrLabel.contains("items atlas")) {
                // Region, not just colour: a full-texture clear and a per-slot clear
                // are indistinguishable from the colour alone, and that difference is
                // the whole bug. LOG.info rather than System.out.printf because
                // stdout is not captured by the runClient log config.
                LOG.info("CLEAR-OFFSCREEN '{}' frame={} argb=0x{} region=({},{}) {}x{} of {}x{}",
                        clrLabel, BgfxContext.framesPresented(), Integer.toHexString(argb),
                        x0, y0, w, h, texWidth, texHeight);
            }
        }

        // Full-surface clears become GPU view clears; only a sub-rect still needs
        // the CPU path.
        //
        // This is the single largest CPU cost in the frame. A whole-target clear
        // used to allocate/fill a byte[] and push it through
        // bgfx_update_texture_2d; bgfx's Metal backend services that with
        // -[AGXTexture replaceRegion:...withBytes:], which converts linear rows
        // into the GPU's swizzled layout on the CPU (agxsTwiddleAddressCommon).
        // Measured with /usr/bin/sample on a 1708x960 target at ~100 fps: 66% of
        // the bgfx render-thread samples sat in that twiddle, and the target is
        // 6.5 MB, i.e. ~650 MB/s of CPU swizzling. Vanilla clears offscreen
        // targets every frame through RenderTargetDescriptor.prepare, so this is
        // steady-state cost, not a one-off.
        //
        // bgfx already has a GPU clear: a view with BGFX_CLEAR_COLOR and nothing
        // submitted into it. The Metal backend then clears through the render
        // pass descriptor's LoadAction (and skips clearQuad entirely when the view
        // rect covers the whole attachment), so the work moves to the GPU where it
        // belongs. The view id is allocated from the same monotonic per-frame
        // counter the render passes use, so a clear recorded during prepare runs
        // before any pass recorded after it — exactly the ordering the CPU upload
        // gave us by being synchronous.
        if (x0 == 0 && y0 == 0 && w == texWidth && h == texHeight
                && clearViaView(t, depth, argb, depthValue, texWidth, texHeight)) {
            return;
        }

        int rowBytes = w * bpp;
        int needed = rowBytes * h;
        // A texture that already has a handle uploads immediately, so the bytes are
        // consumed synchronously and one buffer can serve every clear. See
        // clearScratch: a fresh 1 MiB array per slot fill made this path 11.7% of
        // all allocation and the largest source of humongous objects.
        //
        // A texture with no handle yet may instead *retain* the array in its
        // pending list (BgfxTexture.upload defers when the handle is absent and the
        // deferral budget allows), and a shared buffer would then be overwritten by
        // the next clear before the replay ran. Those calls keep their own array.
        boolean mayRetain = t.handleOrZero() == 0;
        byte[] pixels;
        if (mayRetain) {
            pixels = new byte[needed];
            int a = (argb >>> 24) & 0xff;
            int r = (argb >>> 16) & 0xff;
            int g = (argb >>> 8) & 0xff;
            int b = argb & 0xff;
            for (int i = 0; i < pixels.length; i += 4) {
                pixels[i] = (byte) r;
                pixels[i + 1] = (byte) g;
                pixels[i + 2] = (byte) b;
                pixels[i + 3] = (byte) a;
            }
        } else {
            pixels = clearScratch;
            if (pixels == null || pixels.length != needed) {
                pixels = new byte[needed];
                clearScratch = pixels;
                clearScratchArgb = -1; // contents unknown, force the refill below
            }
            if (clearScratchArgb != argb) {
                int a = (argb >>> 24) & 0xff;
                int r = (argb >>> 16) & 0xff;
                int g = (argb >>> 8) & 0xff;
                int b = argb & 0xff;
                for (int i = 0; i < pixels.length; i += 4) {
                    pixels[i] = (byte) r;
                    pixels[i + 1] = (byte) g;
                    pixels[i + 2] = (byte) b;
                    pixels[i + 3] = (byte) a;
                }
                clearScratchArgb = argb;
            }
        }
        t.upload(0, 0, x0, y0, w, h, pixels, rowBytes);
    }

    /**
     * Clears a whole offscreen target on the GPU through a throwaway bgfx view.
     *
     * <p>Returns false when the clear cannot be expressed as a view clear, in
     * which case the caller falls back to the CPU upload path. That happens when
     * the texture has no frame buffer (not a render target), or when a depth
     * attachment was named but could not be turned into a frame buffer.
     *
     * <p>Why a view and not {@code bgfx_clear}: bgfx has no texture-level clear.
     * A view's clear is evaluated when the view executes at {@code bgfx_frame},
     * which is exactly what we want — the Metal backend turns a full-attachment
     * view rect into the render pass descriptor's {@code LoadActionClear}, so the
     * clear is a GPU operation with no CPU traffic at all. Only a partial rect
     * falls back to {@code clearQuad}, so this path is chosen only for a full
     * surface.
     */
    private static boolean clearViaView(BgfxTexture color, GpuTexture depth,
                                        int argb, double depthValue,
                                        int width, int height) {
        if (color.handleOrZero() == 0 && color.handle() == 0) return false;

        int depthHandle = BgfxNative.INVALID_HANDLE;
        if (depth instanceof BgfxTexture d) {
            depthHandle = d.handle();
            if (depthHandle == 0) return false;
        }
        int fb = color.frameBuffer(depthHandle);
        if (fb == BgfxNative.INVALID_HANDLE || fb == BgfxTexture.NO_FRAMEBUFFER) return false;

        int view = BgfxContext.allocView();
        BgfxNative.setViewFrameBuffer(view, fb);
        BgfxNative.setViewRect(view, 0, 0, width, height);
        int flags = BgfxNative.CLEAR_COLOR
                | (depthHandle == BgfxNative.INVALID_HANDLE ? 0 : BgfxNative.CLEAR_DEPTH);
        // bgfx packs the clear colour as 0xRRGGBBAA while vanilla passes ARGB, so
        // the channels have to be rotated either way — but NOT with
        // toBgfxRgba, which also forces alpha to 255 for the swapchain's benefit.
        // An offscreen target is never presented, and vanilla clears plenty of
        // intermediates to transparent black and blends into them; the CPU fill
        // this replaces wrote the alpha verbatim, so preserving it keeps the
        // semantics identical.
        BgfxNative.setViewClear(view, flags, BgfxContext.toBgfxRgbaKeepAlpha(argb),
                (float) depthValue, 0);
        // A view with nothing submitted is skipped at bgfx_frame, so its clear
        // would never run. touch() marks it used for this frame.
        BgfxNative.touch(view);
        return true;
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
            // The rect is load-bearing: ItemRenderer clears ONE icon slot of the
            // item atlas through this overload before rasterising that slot's icon.
            // Ignoring x/y/w/h and clearing the whole texture destroys every icon
            // already drawn into the other slots, which is the "icons flash and
            // then vanish" symptom.
            //
            // A sub-rect clear (an item-atlas slot) goes through the CPU path, which
            // cannot write depth, so the depth value is meaningful only on the
            // whole-surface path. Passing it through anyway keeps both paths
            // consistent with the GL contract, where this call clears both.
            clearOffscreen(color, depth, clearColor, clearDepth, x, y, width, height);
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

        // Per-section upload timing: vanilla calls this once for every chunk
        // section whose mesh has just compiled on a worker thread, so the
        // wall-time here is a direct reading of the per-section cost the hitch
        // probe was designed to surface. Cheap: two nanoTime + an increment,
        // all guarded by the same -Ptiming flag as the wider region timer.
        //
        // try/finally so a throw from prepareWrite() or the put() is still
        // attributed: otherwise a failed upload would silently drop the
        // measurement, which is exactly the kind of stall that would not get
        // logged.
        boolean t0Active = BgfxContext.timingUploadNanos() != 0L;
        long t0 = t0Active ? System.nanoTime() : 0L;
        try {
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
        } finally {
            if (t0Active) BgfxContext.recordSectionUpload(System.nanoTime() - t0, length);
        }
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
        // been closed. bgfx wants a Memory* whose size matches the packed data.
        int srcBpp = image.format().components();
        int stride = image.getWidth() * srcBpp;
        int srcRow = width * srcBpp;
        byte[] pixels = new byte[srcRow * height];
        java.lang.foreign.MemorySegment src = java.lang.foreign.MemorySegment
                .ofAddress(image.getPointer())
                .reinterpret((long) image.getHeight() * stride);
        for (int row = 0; row < height; row++) {
            long from = (long) (sourceY + row) * stride + (long) sourceX * srcBpp;
            java.lang.foreign.MemorySegment.copy(src, from,
                    java.lang.foreign.MemorySegment.ofArray(pixels),
                    (long) row * srcRow, srcRow);
        }

        uploadConverted(t, pixels, image.format(), mipLevel, depthOrLayer, x, y,
                width, height, height);
    }

    @Override
    public void writeToTexture(GpuTexture texture, ByteBuffer data, NativeImage.Format format,
                               int mipLevel, int depthOrLayer, int x, int y,
                               int width, int height) {
        if (!(texture instanceof BgfxTexture t)) return;
        if (Boolean.getBoolean("thermite.textureTrace")) {
            System.out.printf("WRITEBUF %s %dx%d at (%d,%d) fmt=%s dest=%s%n",
                    texture.getLabel(), width, height, x, y, format, texture.getFormat());
        }

        // `data` holds tightly packed rows of `width` pixels in `format` — the
        // SOURCE format's stride, not the destination texture's. Vanilla's GL
        // backend proves it: it sets GL_UNPACK_ROW_LENGTH to the region width in
        // pixels and GL derives the byte stride from the `format` handed to
        // glTexSubImage2D, which is this parameter. Its precondition check agrees:
        // it rejects when `width * height * format.components() > data.remaining()`.
        //
        // Using the destination's bytesPerPixel instead is only equivalent when the
        // two agree (RGBA data into RGBA8). Vanilla also uploads RGB and
        // LUMINANCE/LUMINANCE_ALPHA images through this overload while the
        // destination stays RGBA8/RED8; reading 4 bytes per source pixel out of a
        // 3-byte-per-pixel buffer shifts every row one byte further than the last,
        // so the image shears diagonally and the tail wraps — the reported
        // "diagonal and tiled" corruption.
        int srcBpp = format.components();
        int srcRow = width * srcBpp;
        int rows = srcBpp <= 0 ? 0 : Math.min(height, data.remaining() / srcRow);
        byte[] pixels = new byte[srcRow * rows];
        // Read from the buffer's current position, exactly as glTexSubImage2D does.
        // `duplicate()` preserves position and limit, so a caller that has already
        // consumed a header keeps it consumed; rewinding would re-read those bytes
        // as pixels.
        data.duplicate().get(pixels);

        uploadConverted(t, pixels, format, mipLevel, depthOrLayer, x, y, width,
                rows, height);
    }

    /**
     * Converts tightly packed {@code srcFormat} pixels into the texture's format
     * and uploads them, reproducing GL's pixel-transfer conversion.
     *
     * <p>bgfx performs no format conversion on {@code bgfx_update_texture_2d}: it
     * reads {@code bytesPerPixel(texture)} per texel out of the memory block. GL,
     * by contrast, converts the client {@code format} to the texture's internal
     * format during the transfer — {@code RGB} expands to {@code RGBA} with alpha
     * set to 1, and {@code LUMINANCE} replicates its single channel across RGB.
     * Without that step, an {@code RGB} image uploaded into an {@code RGBA8}
     * texture is read 4 bytes at a time out of 3-byte texels, so each row starts
     * one byte further into the source than it should: the image shears diagonally
     * and the tail wraps around.
     *
     * <p>{@code rowsWritten} is the number of rows actually present in {@code src};
     * a short buffer leaves the rest of the region untouched rather than throwing,
     * because vanilla can issue a partial write while a resource is still loading.
     */
    private static void uploadConverted(BgfxTexture t, byte[] src, NativeImage.Format format,
                                        int mip, int layer, int x, int y,
                                        int width, int rowsWritten, int height) {
        int srcBpp = format.components();
        int dstBpp = BgfxTexture.bytesPerPixel(t.getFormat());
        int srcRow = width * srcBpp;
        int dstRow = width * dstBpp;

        // Fast path: source and destination agree, so the packed rows are already
        // in bgfx's expected layout. This is the common case (RGBA8 atlases) and
        // avoids a per-texel loop over multi-megabyte images.
        if (srcBpp == dstBpp) {
            t.upload(mip, layer, x, y, width, height, src, srcRow);
            return;
        }

        if (Boolean.getBoolean("thermite.textureTrace")) {
            System.out.printf("CONVERT %s %s(%d)->%s(%d) %dx%d%n",
                    t.getLabel(), format, srcBpp, t.getFormat(), dstBpp, width, rowsWritten);
        }

        byte[] pixels = new byte[dstRow * height];
        for (int row = 0; row < rowsWritten; row++) {
            int srcBase = row * srcRow;
            int dstBase = row * dstRow;
            for (int col = 0; col < width; col++) {
                int s = srcBase + col * srcBpp;
                int d = dstBase + col * dstBpp;
                if (dstBpp == 4) {
                    pixels[d]     = channel(src, s, format.redOffset(), format.hasRed(),
                            format.luminanceOffset(), format.hasLuminance(), (byte) 0);
                    pixels[d + 1] = channel(src, s, format.greenOffset(), format.hasGreen(),
                            format.luminanceOffset(), format.hasLuminance(), (byte) 0);
                    pixels[d + 2] = channel(src, s, format.blueOffset(), format.hasBlue(),
                            format.luminanceOffset(), format.hasLuminance(), (byte) 0);
                    pixels[d + 3] = channel(src, s, format.alphaOffset(), format.hasAlpha(),
                            -1, false, (byte) 0xff);
                } else {
                    // Single-channel destination (RED8 / RED8I): luminance if the
                    // source has it, otherwise red. GL's RED path takes the same.
                    pixels[d] = format.hasLuminance()
                            ? src[s + format.luminanceOffset()]
                            : channel(src, s, format.redOffset(), format.hasRed(),
                                    -1, false, (byte) 0);
                }
            }
        }
        t.upload(mip, layer, x, y, width, height, pixels, dstRow);
    }

    /**
     * Reads one channel out of a source pixel, with GL's pixel-transfer fallback.
     *
     * <p>@param off offset of the channel within the source pixel
     * @param present whether the source format has that channel
     * @param lumOff luminance channel offset, or -1 when there is none
     * @param hasLum whether the source format is a luminance format
     * @param fallback value used when neither the channel nor luminance is present
     */
    private static byte channel(byte[] src, int base, int off, boolean present,
                                int lumOff, boolean hasLum, byte fallback) {
        if (present) return src[base + off];
        if (hasLum) return src[base + lumOff];
        return fallback;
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
