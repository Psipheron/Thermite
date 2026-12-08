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
     * Records an upload, applying it now if a handle already exists.
     *
     * @param pixels row-tight pixels, {@code pitch == width * bpp}
     */
    void upload(int mip, int layer, int x, int y, int width, int height,
                byte[] pixels, int pitch) {
        if (closed) return;
        if (Boolean.getBoolean("thermite.textureTrace")) {
            System.out.printf("UPLOAD %s %dx%d%n", getLabel(), width, height);
        }
        if (handle != 0) {
            BgfxNative.updateTexture2D(handle, layer, mip, x, y, width, height,
                    BgfxNative.memory(pixels), pitch);
            return;
        }

        long over = DEFERRED_BYTES.addAndGet(pixels.length) - DEFER_BUDGET_BYTES;
        if (over > 0) {
            // Budget exhausted: fall back to allocating now rather than growing the
            // heap without limit. This is the old behaviour, and it is what keeps
            // startup from OOMing when the churn is larger than the budget.
            DEFERRED_BYTES.addAndGet(-pixels.length);
            if (allocate() != 0) {
                BgfxNative.updateTexture2D(handle, layer, mip, x, y, width, height,
                        BgfxNative.memory(pixels), pitch);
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
        return allocate();
    }

    /** True when vanilla will render <em>into</em> this texture, not just sample it. */
    boolean isRenderTarget() {
        return (usage() & GpuTexture.USAGE_RENDER_ATTACHMENT) != 0;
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
        long flags = isRenderTarget()
                ? BgfxNative.TEXTURE_RT | samplerFlags
                : samplerFlags;
        // Never allocate mip levels for a render target. We only ever write mip 0
        // into one: the sprite blit that fills the blocks/GUI atlases renders into
        // the attachment's base level, and nothing in this backend runs a mip
        // generation pass. Vanilla's GL path calls glGenerateMipmap after
        // stitching; there is no equivalent here. If the texture advertises N mips
        // but only level 0 is populated, a shader that samples with an explicit or
        // derivative-derived LOD > 0 reads the uninitialised black levels — which
        // is precisely why terrain draws with the right geometry but no texture,
        // and why flat/grazing faces (high screen-space derivative -> high LOD)
        // vanish while face-on surfaces (LOD 0) are the only ones that survive.
        // Advertising a single level makes every sample clamp to mip 0: slightly
        // aliased at distance, but actually textured, which is the correct
        // trade until a real mipgen pass exists.
        boolean wantMips = getMipLevels() > 1 && !isRenderTarget();
        int h = BgfxNative.createTexture2D(getWidth(0), getHeight(0),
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
            for (Upload u : pending) {
                BgfxNative.updateTexture2D(handle, u.layer(), u.mip(), u.x(), u.y(),
                        u.width(), u.height(), BgfxNative.memory(u.pixels()), u.pitch());
            }
            pending.clear();
            DEFERRED_BYTES.addAndGet(-deferredBytes);
            deferredBytes = 0;
        }

        if (total % 256 == 0) reportLive();
        return handle;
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
        if (closed) return 0xffff;
        Integer cached = frameBuffers.get(depthTexture);
        if (cached != null) return cached == -1 ? 0xffff : cached;
        if (handle() == 0) return 0xffff;
        int fb = BgfxNative.createFrameBuffer(handle, depthTexture);
        if (fb == 0xffff) {
            LOG.error("could not build frame buffer for '{}' (depth 0x{})",
                    getLabel(), Integer.toHexString(depthTexture));
            frameBuffers.put(depthTexture, -1);
            return 0xffff;
        }
        frameBuffers.put(depthTexture, fb);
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
        if (getLabel() != null && getLabel().contains("atlas/blocks")) {
            blocksAtlasHandle = handle;
            blocksAtlasWidth = getWidth(0);
            blocksAtlasHeight = getHeight(0);
            blocksAtlasMips = getMipLevels();
            System.out.printf("blocks atlas: %dx%d mips=%d fmt=%d handle=0x%x%n",
                    blocksAtlasWidth, blocksAtlasHeight, blocksAtlasMips,
                    bgfxFormat(getFormat()), handle);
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
        for (int fb : frameBuffers.values()) {
            if (fb != -1) BgfxNative.destroyFrameBuffer(fb);
        }
        frameBuffers.clear();
        if (handle != 0) {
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
