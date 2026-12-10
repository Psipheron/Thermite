package dev.thermite.client.bgfx;

import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.TextureFormat;
import dev.thermite.client.bgfx.ffm.BgfxNative;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * A bgfx-backed texture that allocates on first bind, with a bounded deferral budget.
 *
 * <h2>The constraint this exists for</h2>
 *
 * <p>bgfx allocates texture handles from a fixed bit array of
 * {@code BGFX_CONFIG_MAX_TEXTURES} (4096), and an index is only returned to that
 * array at a frame boundary: {@code bgfx_destroy_texture} queues it and
 * {@code bgfx_frame} frees it. Everything allocated during one frame therefore
 * occupies the arena for the whole frame, no matter how promptly it is
 * destroyed.
 *
 * <p>Vanilla cannot fit in that. Measured on a cold start, a single resource
 * load creates 4096 textures before the first {@code bgfx_frame}, while only
 * 1120 are live: the vast majority are created and immediately destroyed. The
 * churned labels are atlas <em>source</em> sprites ({@code trims/entity/...},
 * {@code entity/shield/...}), and their shapes repeat heavily — 581 of the first
 * ~1000 are 64x32. Pooling freed handles cannot help, because the frees are
 * Java-side only; bgfx holds every index until the next frame either way.
 *
 * <h2>The approach</h2>
 *
 * <p>Most of those textures are uploaded and thrown away without ever being
 * sampled — a sprite's pixels are stitched into an atlas and the source texture
 * is dropped. So allocation is deferred to the first bind:
 *
 * <ul>
 *   <li>{@link #upload} stores the packed pixels instead of calling bgfx.</li>
 *   <li>{@link #handle()} creates the texture and replays them.</li>
 *   <li>{@code close()} on a never-bound texture discards the pixels and never
 *       touches bgfx, so it consumed no handle at all.</li>
 * </ul>
 *
 * <p>Deferral is capped by {@link #DEFER_BUDGET_BYTES}. Past that, a texture
 * allocates immediately as before, which keeps the Java heap bounded while
 * still absorbing the bulk of the churn. Without the cap this approach runs the
 * client out of heap during atlas stitching.
 */
public final class BgfxTexture extends GpuTexture {

    private static final Logger LOG = LoggerFactory.getLogger("thermite/texture");

    /** bgfx's hard texture-handle limit. */
    static final int MAX_TEXTURES = 4096;

    /** How many deferred pixel bytes may sit on the Java heap before we give up and allocate. */
    private static final long DEFER_BUDGET_BYTES =
            Long.getLong("thermite.deferBudget", 48L * 1024 * 1024);

    /**
     * Sampler state packed into the texture's creation flags.
     *
     * <p>These are {@code BGFX_SAMPLER_*} bits, not {@code BGFX_TEXTURE_*}: bgfx
     * accepts both in the one {@code uint64_t _flags} argument, and sampling mode
     * is per-texture rather than a separate sampler object. Vanilla samples its
     * font atlas and GUI sprites with nearest filtering and clamped edges, so
     * getting this wrong is visible as blurry or wrapped text.
     */
    private static final long FLAGS_CLAMP_POINT =
            0x0000000000000002L  // BGFX_SAMPLER_U_CLAMP
            | 0x0000000000000008L // BGFX_SAMPLER_V_CLAMP
            | 0x0000000000000040L // BGFX_SAMPLER_MIN_POINT
            | 0x0000000000000100L; // BGFX_SAMPLER_MAG_POINT

    /**
     * {@code BGFX_TEXTURE_MIP_COUNT(n)} — the exact mip-level count.
     *
     * <p>Unlike {@code _hasMips}, which allocates the <em>full</em> chain for the
     * dimensions (12 levels for a 2048² atlas), this allocates exactly {@code n}.
     * That matters because vanilla fills only the levels it declared (5 for the
     * 2048² blocks atlas) — an atlas that advertised a longer chain would sample
     * uninitialised black levels at distance, which is the "distant terrain draws
     * black" symptom. Setting the count here makes the sampler clamp to the last
     * populated level instead.
     */
    private static final int MIP_COUNT_SHIFT = 49;
    private static final long MIP_COUNT_MASK = 0x003e000000000000L;

    private static long mipCountFlag(int levels) {
        return ((long) levels << MIP_COUNT_SHIFT) & MIP_COUNT_MASK;
    }

    /** One deferred {@code bgfx_update_texture_2d}. */
    private record Upload(int mip, int layer, int x, int y, int width, int height,
                          byte[] pixels, int pitch) {}

    /** Deferred bytes currently held across all textures. */
    private static final java.util.concurrent.atomic.AtomicLong DEFERRED_BYTES =
            new java.util.concurrent.atomic.AtomicLong();

    private static final java.util.concurrent.atomic.AtomicInteger CREATED =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger DEFERRED =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger FAILED =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger CLOSED =
            new java.util.concurrent.atomic.AtomicInteger();

    private boolean closed;

    /** bgfx handle. 0 until this texture is first bound, or rejected. */
    private int handle;

    /** Bytes of deferred pixels this texture owns; returned to the budget on bind/close. */
    private long deferredBytes;

    private final List<Upload> pending = new ArrayList<>(1);

    public BgfxTexture(String label, int usage, TextureFormat format,
                       int width, int height, int depthOrLayers, int mipLevels) {
        super(usage, label, format, width, height, depthOrLayers, mipLevels);
    }

    /**
     * Uploads one region, routing cube maps to {@code bgfx_update_texture_cube}.
     *
     * <p>For a cube map vanilla passes the face index as {@code depthOrLayer}
     * ({@code CubeMapTexture} uploads six times, once per face). bgfx's 2D update
     * has no face argument — its {@code layer} is an array slice — so a cube face
     * written through it never becomes reachable to a {@code samplerCube}. The cube
     * entry point takes the face separately, which is what makes the six uploads
     * land in the six faces the sampler actually reads.
     */
    private void uploadRegion(int layer, int mip, int x, int y, int width, int height,
                              byte[] pixels, int pitch) {
        if (isCubeMap()) {
            // One cube map, so the array layer is always 0 and the face varies.
            BgfxNative.updateTextureCube(handle, 0, layer, mip, x, y, width, height,
                    BgfxNative.memory(pixels), pitch);
        } else {
            BgfxNative.updateTexture2D(handle, layer, mip, x, y, width, height,
                    BgfxNative.memory(pixels), pitch);
        }
    }

    /**
     * Records an upload, applying it now if a handle already exists.
     *
     * @param pixels row-tight pixels, {@code pitch == width * bpp}
     */
    void upload(int mip, int layer, int x, int y, int width, int height,
                byte[] pixels, int pitch) {
        if (closed) return;

        // Every CPU-side write to the item atlas passes through here, including the
        // clears. ItemRenderer rasterises each icon into the atlas by RENDERING, so
        // the CPU path is only ever `CommandEncoder.clearColorAndDepthTextures`,
        // which arrives as a solid fill of one icon slot. It is logged because
        // whether that write covers one slot or the whole texture is precisely what
        // broke the icons: the encoder ignored the rect and uploaded 1024x1024 of
        // transparent black per slot, erasing every icon already rasterised and
        // leaving only the last. `{}x{}@({},{})` and `atlas={}x{}` make a full-surface
        // write obvious.
        //
        // `deferred=` distinguishes a write that lands now from one replayed later at
        // first bind, which matters because the latter executes at an unpredictable
        // point relative to the fills.
        if (Boolean.getBoolean("thermite.itemsTrace") && isItemAtlas()) {
            LOG.info("ITEM-ATLAS UPLOAD frame={} mip={} layer={} {}x{}@({},{}) {}B "
                            + "deferred={} handle=0x{} atlas={}x{}",
                    BgfxContext.framesPresented(), mip, layer, width, height, x, y,
                    pixels.length == 0 ? -1 : pixels.length / Math.max(1, height),
                    handle == 0, Integer.toHexString(handle),
                    getWidth(0), getHeight(0));
        }

        if (Boolean.getBoolean("thermite.textureTrace")) {
            System.out.printf("UPLOAD %s %dx%d%n", getLabel(), width, height);
        }
        if (handle != 0) {
            uploadRegion(layer, mip, x, y, width, height, pixels, pitch);
            return;
        }

        long over = DEFERRED_BYTES.addAndGet(pixels.length) - DEFER_BUDGET_BYTES;
        if (over > 0) {
            // Budget exhausted: fall back to allocating now rather than growing the
            // heap without limit. This is the old behaviour, and it is what keeps
            // startup from OOMing when the churn is larger than the budget.
            DEFERRED_BYTES.addAndGet(-pixels.length);
            if (allocate() != 0) {
                uploadRegion(layer, mip, x, y, width, height, pixels, pitch);
            }
            return;
        }

        pending.add(new Upload(mip, layer, x, y, width, height, pixels, pitch));
        deferredBytes += pixels.length;
        if (Boolean.getBoolean("thermite.textureTrace") && getLabel().contains("gui")) {
            System.out.printf("upload %s mip=%d %dx%d at (%d,%d) %d B (deferred, %d pending)%n",
                    getLabel(), mip, width, height, x, y, pixels.length, pending.size());
        }
    }

    /**
     * The bgfx handle, allocating on first call and replaying deferred uploads.
     *
     * @return the handle, or 0 when bgfx rejected the texture
     */
    int handle() {
        if (closed) return 0;
        if (handle != 0) return handle;
        int h = allocate();
        // Side-channel: surface the Main / Color backbuffer handle for diagnostics
        // like {@link BgfxCapture}. The label is fixed by vanilla; checking for it
        // here is the cheapest hook into the texture creation path.
        if (h != 0 && h != 0xffff) {
            String l = getLabel();
            if (l != null && l.startsWith("Main / Color")) {
                mainColorHandle = h;
            }
        }
        return h;
    }

    /** bgfx handle of vanilla's main backbuffer (Main / Color). 0xffff until set. */
    static volatile int mainColorHandle = 0xffff;

    /**
     * Read-back accessor used by {@link BgfxCapture} to obtain the Main / Color
     * handle for capture. Public so the capture subsystem can call it.
     */
    public static int mainColorHandle() { return mainColorHandle; }

    /**
     * True when this texture is a cube map rather than a 2D texture (array).
     *
     * <p>Vanilla signals it two ways at once: {@code USAGE_CUBEMAP_COMPATIBLE} in
     * the usage bits and {@code depthOrLayers == 6} (one layer per face). Both are
     * checked because a 2D texture array with six layers is also legal, and only
     * the usage flag distinguishes "sample with samplerCube" from "six unrelated
     * slices".
     *
     * <p>This mattered for the title and pause screens: the panorama shader
     * declares {@code uniform samplerCube Sampler0}, but every texture was created
     * through {@code bgfx_create_texture_2d}, so the six faces were uploaded as
     * six layers of a 2D array that a cube sampler never reads. The shader sampled
     * one face's worth of undefined data and the backdrop came out blank.
     */
    boolean isCubeMap() {
        return (usage() & USAGE_CUBEMAP_COMPATIBLE) != 0 && getDepthOrLayers() == 6;
    }

    /** True when vanilla will render <em>into</em> this texture, not just sample it. */
    boolean isRenderTarget() {
        return (usage() & GpuTexture.USAGE_RENDER_ATTACHMENT) != 0;
    }

    /**
     * True for the colour texture vanilla rasterises GUI item icons into.
     *
     * <p>The depth companion ("UI items atlas depth") matches the same label
     * prefix and must not be treated as the atlas: its contents are a depth
     * buffer, so a "clear" of it says nothing about the icons.
     */
    private boolean isItemAtlas() {
        String l;
        try {
            l = getLabel();
        } catch (RuntimeException e) {
            return false;
        }
        return l != null && l.contains("UI items atlas") && !l.contains("depth");
    }

    /**
     * The sampler flags this texture was created with.
     *
     * <p>bgfx has no per-texture sampler state object: filtering and wrap live in
     * the flags passed to {@code bgfx_set_texture}, and those flags REPLACE rather
     * than merge with the creation flags. So anything that needs "sample this
     * texture the way it was made" — in practice, a draw that binds a texture
     * without naming a sampler, which vanilla does for the item atlas — has to
     * restate these. Returning 0 there would mean linear filtering with repeat
     * wrap, which blurs atlas tiles and pulls a dark fringe in from the opposite
     * edge of the atlas.
     */
    int samplerFlags() {
        long flags = FLAGS_CLAMP_POINT;
        return (int) (flags & 0xffffffffL);
    }

    private int allocate() {
        int fmt = bgfxFormat(getFormat());
        // Render targets must be created with BGFX_TEXTURE_RT so bgfx can bind
        // them as frame-buffer attachments; a plain sampled texture is rejected
        // as an attachment. The two flag sets live in the same uint64_t — OR
        // them rather than picking one or the other. Vanilla's GUI atlas is the
        // case where it matters: it is created with USAGE_RENDER_ATTACHMENT
        // because vanilla draws cursor overlays and tooltip flashes into it, but
        // it is also sampled every frame as the GUI texture atlas. Picking RT
        // alone leaves the sampler flags unset and the Metal backend allocates a
        // pixel format not configured for sampling — every sample comes back as
        // a flat tint, which is exactly the "textures don't render" symptom.
        long samplerFlags = FLAGS_CLAMP_POINT;
        long flags = isRenderTarget() ? BgfxNative.TEXTURE_RT | samplerFlags : samplerFlags;
        // Allocate exactly the mip levels vanilla declared, including on render
        // targets. Vanilla fills a sprite atlas by rendering one pass per mip level,
        // each into a GpuTextureView whose baseMipLevel selects that level; the
        // texture must therefore actually have those levels or the per-mip
        // framebuffers cannot be built. An earlier revision forced a single level on
        // render targets; that was a workaround for the mip passes landing in level
        // 0, and it both discarded the real mip content and is no longer needed once
        // each pass targets its own level (see BgfxRenderPass and
        // BgfxNative.createFrameBuffer(color, depth, mip)).
        //
        // The count flag is used rather than `_hasMips` because `_hasMips` allocates
        // the FULL chain for the dimensions (12 levels for 2048²), while vanilla only
        // populates the levels it declared (5). Advertising a longer chain leaves the
        // tail uninitialised, and a sampler that reaches those black levels at
        // distance is exactly the "distant terrain draws black" symptom.
        int mipLevels = getMipLevels();
        boolean wantMips = mipLevels > 1;
        if (wantMips) {
            flags |= mipCountFlag(mipLevels);
        }
        // A cube map must be created with bgfx_create_texture_cube, not the 2D
        // form: bgfx records the dimensionality in the handle's texture info and
        // the Metal backend binds it as MTLTextureTypeCube. Creating six layers of
        // a 2D array instead leaves every samplerCube read undefined, which is why
        // the panorama behind the menus rendered as nothing.
        //
        // numLayers is 1 (one cube map), not 6: bgfx counts cube maps here, while
        // vanilla's depthOrLayers counts faces.
        int h = isCubeMap()
                ? BgfxNative.createTextureCube(getWidth(0), wantMips, 1, fmt, flags, 0L)
                : BgfxNative.createTexture2D(getWidth(0), getHeight(0),
                        wantMips, 1, fmt, flags, 0L);
        if (Boolean.getBoolean("thermite.textureTrace") && getLabel().contains("gui")) {
            System.out.printf("allocate %s %dx%d mips=%d rt=%s -> 0x%x%n",
                    getLabel(), getWidth(0), getHeight(0), getMipLevels(),
                    isRenderTarget(), h);
        }
        if (h == 0xffff) {
            int n = FAILED.incrementAndGet();
            if (n <= 5 || n % 512 == 0) {
                LOG.error("bgfx rejected texture '{}' {}x{} fmt={} mips={} "
                                + "({} rejected, {} live of {}, {} deferred)",
                        getLabel(), getWidth(0), getHeight(0), fmt, getMipLevels(),
                        n, CREATED.get() - CLOSED.get(), MAX_TEXTURES, DEFERRED.get());
            }
            return 0;
        }
        handle = h;
        int total = CREATED.incrementAndGet();

        if (Boolean.getBoolean("thermite.textureTrace")
                && getLabel().startsWith("minecraft:default/0")) {
            fontAtlasHandle = h;
            fontAtlasWidth = getWidth(0);
            fontAtlasHeight = getHeight(0);
            System.out.printf("font atlas: %dx%d handle=0x%x%n",
                    fontAtlasWidth, fontAtlasHeight, h);
        }

        if (!pending.isEmpty()) {
            // A deferred write replays HERE, at first bind, which is an arbitrary
            // point in the frame rather than the point the write was recorded. For
            // an ordinary source texture that is invisible; for the item atlas it
            // means a whole-surface clear recorded during resource load could land
            // after the icons were rasterised. Report it so the two cases are
            // distinguishable in the log.
            if (Boolean.getBoolean("thermite.itemsTrace") && isItemAtlas()) {
                LOG.info("ITEM-ATLAS UPLOAD-REPLAY frame={} count={} handle=0x{}",
                        BgfxContext.framesPresented(), pending.size(),
                        Integer.toHexString(handle));
            }
            for (Upload u : pending) {
                uploadRegion(u.layer(), u.mip(), u.x(), u.y(),
                        u.width(), u.height(), u.pixels(), u.pitch());
            }
            pending.clear();
            DEFERRED_BYTES.addAndGet(-deferredBytes);
            deferredBytes = 0;
        }

        captureDiagnosticHandle();

        if (total % 256 == 0) reportLive();
        return handle;
    }

    /**
     * Records this texture's handle under whichever diagnostic slot its label matches.
     *
     * <p>Runs at allocation so it covers plain sampled textures as well as render
     * targets: the lightmap may be either, depending on whether vanilla fills it by
     * CPU upload or by a draw into an attachment, and diagnostics must not silently
     * miss it because it happened not to be bound as a frame buffer.
     */
    private void captureDiagnosticHandle() {
        String label = getLabel();
        if (label == null) return;
        if (label.contains("atlas/blocks")) {
            blocksAtlasHandle = handle;
            blocksAtlasWidth = getWidth(0);
            blocksAtlasHeight = getHeight(0);
            blocksAtlasMips = getMipLevels();
            System.out.printf("blocks atlas: %dx%d mips=%d fmt=%d rt=%s handle=0x%x%n",
                    blocksAtlasWidth, blocksAtlasHeight, blocksAtlasMips,
                    bgfxFormat(getFormat()), isRenderTarget(), handle);
        }
        // Only the COLOUR texture is the atlas whose contents matter. Vanilla also
        // creates a companion "UI items atlas depth" texture, and both match the
        // label prefix, so without this guard the depth texture would overwrite the
        // tracked handle and the dump would read a depth buffer back as colour.
        if (label.contains("UI items atlas") && !label.contains("depth")) {
            itemsAtlasHandle = handle;
            itemsAtlasWidth = getWidth(0);
            itemsAtlasHeight = getHeight(0);
            itemsAtlasGeneration++;
            itemsAtlasCreatedFrame = BgfxContext.framesPresented();
            // LOG.info, not System.out.printf: printf goes to stdout, which the
            // runClient log configuration does not capture, so an earlier version of
            // this line was invisible in latest.log and the atlas create/resize
            // history could not be seen at all.
            LOG.info("ITEM-ATLAS CREATE frame={} gen={} {}x{} fmt={}->{} rt={} usage={} "
                            + "mips={} handle=0x{}",
                    itemsAtlasCreatedFrame, itemsAtlasGeneration,
                    itemsAtlasWidth, itemsAtlasHeight,
                    getFormat(), bgfxFormat(getFormat()), isRenderTarget(), usage(),
                    getMipLevels(), Integer.toHexString(handle));
        }
        if (label.contains("Light Texture") || label.contains("lightmap")) {
            lightmapHandle = handle;
            lightmapWidth = getWidth(0);
            lightmapHeight = getHeight(0);
            System.out.printf("lightmap: '%s' %dx%d fmt=%s->%d rt=%s usage=%d mips=%d handle=0x%x%n",
                    label, lightmapWidth, lightmapHeight, getFormat(),
                    bgfxFormat(getFormat()), isRenderTarget(), usage(),
                    getMipLevels(), handle);
        }
    }

    /** Handle without allocating; 0 when the texture has never been bound. */
    int handleOrZero() {
        return closed ? 0 : handle;
    }

    /**
     * Frame buffers built from this texture, keyed by the depth texture they use.
     *
     * <p>A colour target is not enough to identify a frame buffer any more: one
     * colour texture can be paired with a depth texture (the world pass) and also
     * be attached without one (a blit into the same target). Keying on the depth
     * handle keeps both alive instead of silently reusing whichever was built
     * first — which would leave the depth-tested pass running with no depth
     * attachment at all.
     *
     * <p>A value of -1 means "attempted and failed", so a bad pair is not retried
     * every frame.
     */
    private final java.util.Map<Integer, Integer> frameBuffers = new java.util.HashMap<>();

    /** Composite key for {@link #frameBuffers}: depth handle in the high word, mip in the low. */
    private static int fbKey(int depthTexture, int mip) {
        return (depthTexture << 8) | (mip & 0xff);
    }

    /**
     * Sentinel meaning "no atlas frame buffer yet", chosen so it cannot collide
     * with a real handle.
     *
     * <p>This was 0xffff, which is {@code BGFX_INVALID_HANDLE} and therefore also
     * exactly what {@link BgfxNative#backbufferHandle()} returns — the value every
     * pass targeting the backbuffer carries. Every main-target pass therefore
     * compared equal to "the item atlas's frame buffer" and the shared-frame-buffer
     * diagnostics fired on all of them, which is what made the wipe look like
     * frame-buffer aliasing when the real cause was a per-slot clear being applied
     * to the whole texture. -1 is not a bgfx handle, so the comparison can only
     * match a frame buffer the atlas was actually given.
     */
    static final int NO_FRAMEBUFFER = -1;

    /**
     * The bgfx frame buffer currently wrapping the item atlas colour texture.
     *
     * <p>Exposed so {@link BgfxRenderPass} can detect a DIFFERENT pass binding this
     * same frame buffer. bgfx frame-buffer indices are recycled on destroy, so a
     * stale record of one could in principle let two live textures believe they
     * own the same index, and a pass that clears a shared frame buffer would wipe
     * the other owner's contents.
     *
     * <p>This guard did NOT catch the icon bug. It reported constantly, but only
     * because the "no atlas yet" sentinel was 0xffff — the backbuffer's handle —
     * so every main-target pass matched. The collision counter stayed at zero for
     * the whole failing run, meaning no texture ever actually aliased another. The
     * wipe was a per-slot clear applied to the whole atlas. See
     * {@link #NO_FRAMEBUFFER}.
     */
    static int itemsAtlasFramebuffer = NO_FRAMEBUFFER;

    /**
     * Which texture label each live bgfx frame-buffer index was last created for.
     *
     * <p>A bgfx frame buffer is a small integer index into a fixed array, and bgfx
     * reuses a freed index for the next creation. If a texture's own frame buffer
     * is destroyed while another texture still believes it owns that index, the two
     * silently alias: one of them renders into the other's attachment. That is
     * exactly the failure mode where an offscreen target's contents vanish between
     * two readbacks while every draw reports success — and it is invisible unless
     * the reuse is recorded.
     *
     * <p>So every creation is checked against this table and a collision is
     * reported at the moment it happens, naming both owners. Reuse after a real
     * destroy is of course normal and silent; only reuse of an index whose previous
     * owner is still alive with a cached handle is suspicious, and that case is
     * reported.
     */
    private static final java.util.Map<Integer, String> FB_OWNER =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Frame-buffer indices whose collision has already been reported. */
    private static final java.util.Set<Integer> FB_COLLISION_REPORTED =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * This texture's identity for the frame-buffer ownership table.
     *
     * <p>Label plus handle, because the label alone repeats across generations: the
     * item atlas is "UI items atlas" both before and after the 512->1024 resize, and
     * those are different textures that may legitimately hold different indices.
     */
    private String describe() {
        String label;
        try {
            label = getLabel();
        } catch (RuntimeException e) {
            label = "?";
        }
        return (label == null ? "null" : label) + "#0x" + Integer.toHexString(handle);
    }

    /**
     * The frame buffer whose colour attachment is this texture, with no depth.
     *
     * <p>Only meaningful for a render target ({@link #isRenderTarget()}); bgfx will
     * not accept a plain sampled texture as an attachment. Returns 0xffff when the
     * backing texture could not be created.
     */
    int frameBuffer() {
        return frameBuffer(0xffff);
    }

    /**
     * The frame buffer for this colour texture paired with {@code depthTexture}.
     *
     * @param depthTexture depth attachment handle, or 0xffff for a colour-only
     *                     target
     * @return the frame buffer, or 0xffff when it could not be created
     */
    int frameBuffer(int depthTexture) {
        return frameBuffer(depthTexture, 0);
    }

    /**
     * The frame buffer for this colour texture, a depth attachment and a mip level.
     *
     * <p>The mip is part of the identity, not ignored. Vanilla fills a sprite atlas
     * by rendering one pass per mip level, each into a {@code GpuTextureView} with
     * that {@code baseMipLevel}; the pass must therefore rasterise into the
     * attachment's matching slice, or every level writes level 0 and the atlas ends
     * up holding only the coarsest pass (each sprite's average colour).
     *
     * @param depthTexture depth attachment handle, or 0xffff for a colour-only
     *                     target
     * @param mip          colour attachment mip level to render into
     * @return the frame buffer, or 0xffff when it could not be created
     */
    int frameBuffer(int depthTexture, int mip) {
        if (closed) return 0xffff;
        int key = fbKey(depthTexture, mip);
        Integer cached = frameBuffers.get(key);
        if (cached != null) return cached == -1 ? 0xffff : cached;
        if (handle() == 0) return 0xffff;
        int fb = BgfxNative.createFrameBuffer(handle, depthTexture, mip);
        if (fb == 0xffff) {
            LOG.error("could not build frame buffer for '{}' (depth 0x{}, mip {})",
                    getLabel(), Integer.toHexString(depthTexture), mip);
            frameBuffers.put(key, -1);
            return 0xffff;
        }
        frameBuffers.put(key, fb);
        // Two textures cannot legitimately own one frame buffer. bgfx recycles the
        // index of a destroyed frame buffer, so a second creation handed an index
        // that is still recorded as another texture's is an aliasing bug: the two
        // then render into each other's attachment, which is exactly how a target
        // can lose its contents while every draw into it reports success.
        String previous = FB_OWNER.put(fb, describe());
        if (previous != null && !previous.equals(describe())
                && FB_COLLISION_REPORTED.add(fb)) {
            LOG.error("FRAME-BUFFER COLLISION: fb=0x{} handed to '{}' while still "
                            + "recorded as '{}'. Both targets now alias, so a draw or a "
                            + "clear aimed at one lands in the other.",
                    Integer.toHexString(fb), describe(), previous);
        }
        if (isItemAtlas()) {
            itemsAtlasFramebuffer = fb;
            // Logged because the atlas's frame buffer is the one whose aliasing is
            // invisible: the fill passes keep reporting success while the contents
            // go elsewhere. The index ties this line to the routing lines emitted by
            // BgfxRenderPass for the same pass.
            LOG.info("ITEM-ATLAS FB frame={} fb=0x{} gen={} {}x{} (depth 0x{} mip {})",
                    BgfxContext.framesPresented(), Integer.toHexString(fb),
                    itemsAtlasGeneration, getWidth(0), getHeight(0),
                    Integer.toHexString(depthTexture), mip);
        }
        if (Boolean.getBoolean("thermite.textureTrace") && getLabel().startsWith("Main / Color")) {
            mainTargetHandle = handle;
            mainTargetWidth = getWidth(0);
            mainTargetHeight = getHeight(0);
            System.out.printf("main target: %dx%d handle=0x%x%n",
                    mainTargetWidth, mainTargetHeight, handle);
        }
        if (Boolean.getBoolean("thermite.textureTrace") && getLabel().contains("atlas/gui")) {
            guiAtlasHandle = handle;
            guiAtlasFrameBuffer = fb;
            guiAtlasWidth = getWidth(0);
            guiAtlasHeight = getHeight(0);
            System.out.printf("gui atlas: usage=%d rt=%s %dx%d mips=%d fb=0x%x handle=0x%x%n",
                    usage(), isRenderTarget(), getWidth(0), getHeight(0),
                    getMipLevels(), fb, handle);
        }
        // Also capture the font atlas so the dump path itself can be validated:
        // it is CPU-uploaded and known to contain data, so if it dumps blank the
        // readback is broken rather than the atlas.
        if (Boolean.getBoolean("thermite.textureTrace") && getLabel().startsWith("minecraft:default/0")) {
            fontAtlasHandle = handle;
            fontAtlasWidth = getWidth(0);
            fontAtlasHeight = getHeight(0);
            System.out.printf("font atlas: %dx%d handle=0x%x%n",
                    fontAtlasWidth, fontAtlasHeight, handle);
        }
        return fb;
    }

    static int fontAtlasHandle = 0;
    static int fontAtlasWidth;
    static int fontAtlasHeight;

    /** The main render target (the presented frame), captured for readback validation. */
    static int mainTargetHandle = 0;
    static int mainTargetWidth;
    static int mainTargetHeight;

    /**
     * The GUI atlas's texture handle, captured for diagnostics.
     *
     * <p>Only set when {@code -Dthermite.textureTrace} is on. Buttons, panels and
     * every widget background come from this one texture; when they draw black the
     * question is whether the atlas is empty or merely mis-sampled, and the only
     * way to tell is to read its contents back.
     */
    static int guiAtlasHandle = 0;
    static int guiAtlasFrameBuffer = 0xffff;
    static int guiAtlasWidth;
    static int guiAtlasHeight;

    /**
     * The blocks atlas's texture handle, captured whether or not tracing is on.
     *
     * <p>This is the texture every chunk face samples ({@code Sampler0} in the
     * terrain shader). When terrain draws but comes out black, the two candidate
     * causes are "the atlas is empty" and "the atlas is full but sampled wrong",
     * and they need opposite fixes — so the atlas has to be read back and looked at,
     * not inferred.
     */
    static int blocksAtlasHandle = 0;
    static int blocksAtlasWidth;
    static int blocksAtlasHeight;
    static int blocksAtlasMips;

    /**
     * The 16x16 lightmap texture, captured for diagnostics.
     *
     * <p>Terrain, entities and held items all multiply their sampled block texture
     * by {@code vertexColor = Color * lightmap(UV2)}. A black lightmap therefore
     * blackens every lit surface while GUI text (which never samples the lightmap)
     * stays correct — so this is the prime suspect when "everything in the world is
     * black but the HUD is fine".
     */
    static int lightmapHandle = 0;
    static int lightmapWidth;
    static int lightmapHeight;

    /**
     * The item atlas vanilla rasterises GUI item icons into.
     *
     * <p>Item icons are not drawn directly to the screen: {@code ItemRenderer}
     * renders each icon's model into this render target once, then the GUI draws a
     * quad sampling that region. So "items are missing but their slot backgrounds
     * are not" means either this target was never filled, or it was filled and then
     * cleared/failed to be sampled. Reading it back separates those.
     *
     * <p>Captured always (not just when tracing) because the item-atlas passes run
     * only while the inventory is being populated, which is not a frame a fixed
     * capture point can rely on.
     */
    static int itemsAtlasHandle = 0;
    static int itemsAtlasWidth;
    static int itemsAtlasHeight;

    /**
     * A 1x1 "nothing is shadowing this" depth texture, bound in place of the
     * pack's shadow map.
     *
     * <p>There is no shadow pass in this renderer: {@code shadowtex0} and
     * {@code shadowtex1} are never rendered into, so binding them leaves bgfx with
     * an invalid texture handle and every {@code sample_compare} reads 0. The pack
     * treats 0 as "entirely in shadow" — {@code GetShadow} returns
     * {@code (shadowcol * (1 - shadow0)) + shadow0}, i.e. 0 — and multiplies the
     * direct-sun term by it.
     *
     * <p>What makes that a precise, recognisable symptom rather than uniform
     * darkness is the distance guard around it. Complementary applies the shadow
     * term only while {@code shadowLength = shadowDistance * 0.9167 - lViewPos > 0},
     * with {@code shadowDistance = 192}, so beyond 176 blocks the term is skipped
     * entirely and the sun lights the terrain normally. The result is a dark disc
     * exactly 11 chunks in radius with a correct sunny world outside it — measured
     * against a real report of "about 12 chunks around me is dark, past that it is
     * sunny".
     *
     * <p>So the fallback is "fully lit": depth 1.0 everywhere. A comparison sample
     * against 1.0 passes whenever the fragment's own depth is ≤ 1.0, which yields
     * {@code shadow0 = 1} and leaves {@code shadowMult} untouched. That reproduces
     * the no-shadow configuration the pack already supports
     * ({@code SHADOW_QUALITY = -1}), where direct sunlight is unoccluded. It is not
     * a shadow implementation; it is the absence of one, made explicit.
     */
    static int shadowFallback = 0;

    /**
     * Creates {@link #shadowFallback} once, returning 0 if bgfx rejects it.
     *
     * <p>Created lazily on first bind rather than at startup so a build with no
     * pack never allocates it. Depth format {@code D32F} with a single texel, and
     * the value written is the float 1.0 so a comparison sample reads "not
     * shadowed". Sampling is clamped so the single texel is returned for every
     * coordinate rather than wrapping to nothing.
     */
    static int shadowFallbackHandle() {
        if (shadowFallback != 0) return shadowFallback;
        try (java.lang.foreign.Arena arena = java.lang.foreign.Arena.ofConfined()) {
            java.lang.foreign.MemorySegment px =
                    arena.allocate(java.lang.foreign.ValueLayout.JAVA_FLOAT, 1);
            px.set(java.lang.foreign.ValueLayout.JAVA_FLOAT, 0, 1.0f);
            int h = BgfxNative.createTexture2DWithPixels(1, 1,
                    BgfxNative.TEXTURE_FORMAT_D32F,
                    FLAGS_CLAMP_POINT | SAMPLER_COMPARE_LEQUAL,
                    px, 4);
            if (h == 0xffff) {
                LOG.error("bgfx rejected the shadow fallback texture");
                return 0;
            }
            shadowFallback = h;
            LOG.info("registered shadow fallback texture 0x{} (depth 1.0 = fully lit)",
                    Integer.toHexString(h));
            return h;
        }
    }

    /**
     * The sampler flags {@code bgfx_set_texture} must pass for
     * {@link #shadowFallbackHandle}.
     *
     * <p>The flags given to {@code bgfx_set_texture} <em>replace</em> the ones the
     * texture was created with ({@code Binding::setTexture} in bgfx_p.h copies
     * {@code _flags} straight into the bind), so a bind that passes only
     * clamp bits silently drops {@link #SAMPLER_COMPARE_LEQUAL}. bgfx then binds
     * an ordinary depth texture instead of a comparison sampler: the shader's
     * {@code sample_compare} still returns a number, but it is a raw depth read
     * rather than the "is this fragment nearer than the stored depth" answer, so
     * {@code GetShadow} gets a value that has nothing to do with occlusion and the
     * sun term is scaled by it.
     */
    static int shadowFallbackSamplerFlags() {
        return (int) ((FLAGS_CLAMP_POINT | SAMPLER_COMPARE_LEQUAL) & 0xffffffffL);
    }

    /**
     * {@code BGFX_SAMPLER_COMPARE_LEQUAL}.
     *
     * <p>0x00020000, from bgfx's {@code defines.h}. This is the bit that makes the
     * sampler a depth-comparison sampler, which is what the pack's
     * {@code sampler2DShadow} lookups require: without it the texture is an
     * ordinary depth texture and {@code sample_compare} has no compare function
     * configured.
     *
     * <p>Note 0x00000400 is {@code BGFX_SAMPLER_MIP_POINT}, not a compare mode — an
     * easy mix-up, and wrong here in a way that fails silently: the sample still
     * returns a number, it is just not the comparison the shader asked for.
     */
    private static final long SAMPLER_COMPARE_LEQUAL = 0x0000000000020000L;

    /**
     * Bumped every time the item atlas is created, and the frame it was created on.
     *
     * <p>The atlas is destroyed and recreated at a larger size when vanilla needs
     * more icon tiles (observed 512x512 -> 1024x1024). A readback of the old
     * generation says nothing about the new one, so a dump keyed on an absolute
     * frame can only ever capture one side of that event. These two fields let the
     * dump fire once per generation instead, which is what distinguishes "the
     * resize loses the icons" from "the icons are fine but sampled wrong".
     */
    static int itemsAtlasGeneration;
    static long itemsAtlasCreatedFrame = -1;

    /**
     * Maps Minecraft's four-format enum onto bgfx's much larger one.
     *
     * <p>Only these four exist in 1.21.11, which keeps the mapping small. Note
     * {@code RED8I} is an integer format and needs {@code R8U}, not {@code R8}:
     * vanilla uses it for the font/lightmap integer textures and sampling it as
     * normalized float silently returns a different value.
     */
    static int bgfxFormat(TextureFormat format) {
        return switch (format) {
            case RGBA8 -> BgfxNative.TEXTURE_FORMAT_RGBA8;
            case RED8 -> BgfxNative.TEXTURE_FORMAT_R8;
            case RED8I -> BgfxNative.TEXTURE_FORMAT_R8U;
            case DEPTH32 -> BgfxNative.TEXTURE_FORMAT_D32F;
        };
    }

    /** Bytes per pixel for the formats above. */
    static int bytesPerPixel(TextureFormat format) {
        return switch (format) {
            case RGBA8 -> 4;
            case RED8, RED8I -> 1;
            // Depth is not uploaded from the CPU; report the storage size anyway.
            case DEPTH32 -> 4;
        };
    }

    static void reportLive() {
        LOG.info("texture handles: {} live of {} max, {} created, {} closed, {} rejected, "
                        + "{} deferred, {} MiB deferred",
                CREATED.get() - CLOSED.get(), MAX_TEXTURES, CREATED.get(), CLOSED.get(),
                FAILED.get(), DEFERRED.get(), DEFERRED_BYTES.get() / (1024 * 1024));
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (!pending.isEmpty()) {
            pending.clear();
            DEFERRED_BYTES.addAndGet(-deferredBytes);
            deferredBytes = 0;
        }
        // Each frame buffer wraps the texture (destroyTexture=false), so they must
        // be destroyed first: destroying the texture out from under a live frame
        // buffer leaves bgfx holding a dangling attachment.
        int fbCount = frameBuffers.size();
        for (int fb : frameBuffers.values()) {
            if (fb == -1) continue;
            BgfxNative.destroyFrameBuffer(fb);
            // Release the index, so its reuse by a later target is normal rather
            // than reported as aliasing.
            FB_OWNER.remove(fb, describe());
        }
        frameBuffers.clear();
        // bgfx recycles the index, so the recorded identity must not outlive the
        // buffer it names. Left set, every later pass that happened to be handed the
        // same index would be reported as overwriting the atlas.
        if (isItemAtlas()) itemsAtlasFramebuffer = NO_FRAMEBUFFER;
        if (handle != 0) {
            if (getLabel() != null && getLabel().contains("UI items atlas")) {
                // Paired with ITEM-ATLAS CREATE so a resize shows up as a
                // destroy-then-create pair with frame numbers. The frame-buffer
                // count is read before the loop above clears it: a resize that
                // dropped the texture while its frame buffers survived would leave
                // bgfx holding attachments to a freed handle, which fails silently.
                LOG.info("ITEM-ATLAS DESTROY frame={} {}x{} handle=0x{} frameBuffers={}",
                        BgfxContext.framesPresented(), getWidth(0), getHeight(0),
                        Integer.toHexString(handle), fbCount);
            }
            BgfxNative.destroyTexture(handle);
            handle = 0;
            CLOSED.incrementAndGet();
        }
    }

    @Override
    public boolean isClosed() {
        return closed;
    }
}
