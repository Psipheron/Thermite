package dev.thermite.client.bgfx.pack;

import dev.thermite.client.bgfx.BgfxContext;
import dev.thermite.client.bgfx.ffm.BgfxNative;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The render targets a shader pack's gbuffer stage writes and its composite stage
 * reads.
 *
 * <h2>Why these have to exist at all</h2>
 *
 * <p>Vanilla has no deferred chain. Its world pass draws straight to the presented
 * target, and the only other texture involved is the 16x16 lightmap. A shader pack
 * assumes the opposite: its {@code gbuffers_*} stages write a <em>set</em> of
 * attachments (colour, normals/material, and whatever else the pack's
 * {@code DRAWBUFFERS} directive names), and its {@code composite} stages are
 * full-screen passes that read those back as {@code colortex0..N} alongside
 * {@code depthtex0}/{@code depthtex1}.
 *
 * <p>Without them, a pack sampler named {@code colortex0} or {@code depthtex1} has
 * nothing to bind and reads uninitialised memory. That is not a cosmetic fault: the
 * water surface samples {@code depthtex1} on every fragment to reconstruct scene
 * depth for its reflection term, so uninitialised depth appears as per-pixel noise
 * across the water — measured, as a blue-and-white dither over exactly the water
 * area.
 *
 * <h2>Why 16-bit float for the colour targets</h2>
 *
 * <p>Several pack outputs are deliberately outside {@code [0,1]} — the volumetric
 * light factor, the reflection buffer, anything the pack tone-maps later. An 8-bit
 * attachment clamps those to white at write time, before any composite stage reads
 * them, and the clipping is unrecoverable.
 *
 * <h2>Why only this subset</h2>
 *
 * <p>bgfx allows 8 attachments per frame buffer ({@code
 * BGFX_CONFIG_MAX_FRAME_BUFFER_ATTACHMENTS}) and this renderer's pack path binds a
 * handful of targets, not the full Iris set. The three colour attachments below
 * cover every output the pack's terrain stage actually writes (its
 * {@code DRAWBUFFERS:06} plus the conditional third), mapped onto the
 * {@code colortex} indices the pack's own composite stages read back. Anything the
 * pack samples that is <em>not</em> produced here is bound to a cleared dummy
 * instead, so it reads a defined zero rather than heap memory — see
 * {@link #samplerTarget}.
 */
public final class PackGbuffer {

    private static final Logger LOG = LoggerFactory.getLogger("thermite/pack");

    /** {@code BGFX_TEXTURE_RT}: the texture may be used as a framebuffer attachment. */
    private static final long TEXTURE_RT = BgfxNative.TEXTURE_RT;

    /**
     * Clamp plus linear filtering.
     *
     * <p>Sampling is clamped because these are screen-sized buffers sampled with
     * screen coordinates: a {@code texelFetch} is unaffected, but the many
     * {@code texture2D} calls with a UV near an edge would wrap to the opposite
     * side of the image at {@code repeat}.
     */
    private static final long FLAGS_CLAMP =
            0x0000000000000002L    // BGFX_SAMPLER_U_CLAMP
            | 0x0000000000000008L; // BGFX_SAMPLER_V_CLAMP
    private static final long FLAGS_CLAMP_LINEAR =
            FLAGS_CLAMP
            | 0x0000000000000020L  // BGFX_SAMPLER_MIN_LINEAR
            | 0x0000000000000080L; // BGFX_SAMPLER_MAG_LINEAR

    /** {@code BGFX_SAMPLER_MIP_POINT}: no mip chain, so a lod clamp is explicit. */
    private static final long FLAGS_NO_MIP =
            FLAGS_CLAMP_LINEAR | 0x0000000000000400L;

    private PackGbuffer() {}

    private static boolean created;
    private static boolean failed;

    private static int width;
    private static int height;

    /**
     * Colour targets, indexed by {@code colortex} number for the three the pack's
     * gbuffer stage writes. -1 means "not created".
     *
     * <p>Indices are the pack's, not array positions: {@code DRAWBUFFERS:06} names
     * {@code colortex0} and {@code colortex6}, and the shaders read them back by
     * number, so the mapping from attachment index to {@code colortex} number has to
     * be stated rather than assumed to be 0,1,2.
     */
    private static int[] colortex = new int[0];

    /** {@code colortex} numbers the created targets correspond to, in attachment order. */
    private static int[] colortexNumbers = new int[0];

    private static int depth = BgfxNative.INVALID_HANDLE;

    /** Frame buffer wrapping {@link #colortex}, plus {@link #depth}. */
    private static int frameBuffer = BgfxNative.INVALID_HANDLE;

    /**
     * A 1x1 transparent-black RGBA8 texture, bound to every pack sampler that names
     * a buffer this renderer does not produce.
     *
     * <p>Reading a defined zero is worth much more than reading uninitialised
     * memory: several pack terms multiply by a factor they read from an aux buffer,
     * and a zero there is a term that switches itself off, whereas garbage is noise.
     */
    private static int dummy = BgfxNative.INVALID_HANDLE;

    /**
     * The {@code colortex} numbers written by the pack's terrain gbuffer stage, in
     * attachment order.
     *
     * <p>From {@code program/gbuffers_terrain.glsl}'s {@code DRAWBUFFERS:06} and the
     * conditional {@code DRAWBUFFERS:064}: the base two are always written, the third
     * only when block reflections are enabled. All three are created so the shader's
     * {@code color(2)} output has somewhere to land when that define is on — an
     * output with no attachment is dropped, not redirected.
     */
    private static final int[] TERRAIN_COLOR = {0, 1, 6};

    /**
     * Creates the targets if needed, recreating them when the backbuffer size
     * changes.
     *
     * @return true when the set is usable
     */
    public static synchronized boolean ensure(int w, int h) {
        if (failed) return false;
        if (created && w == width && h == height) return true;
        if (w <= 0 || h <= 0) return false;

        destroy();

        colortexNumbers = TERRAIN_COLOR;
        colortex = new int[colortexNumbers.length];
        for (int i = 0; i < colortex.length; i++) {
            colortex[i] = BgfxNative.createTexture2D(w, h, false, 1,
                    BgfxNative.TEXTURE_FORMAT_RGBA16F,
                    TEXTURE_RT | FLAGS_NO_MIP, 0L);
            if (colortex[i] == BgfxNative.INVALID_HANDLE) {
                LOG.error("pack gbuffer: bgfx rejected colortex{} {}x{} (RGBA16F)",
                        colortexNumbers[i], w, h);
                destroy();
                failed = true;
                return false;
            }
        }

        depth = BgfxNative.createTexture2D(w, h, false, 1,
                BgfxNative.TEXTURE_FORMAT_D32F,
                TEXTURE_RT | FLAGS_CLAMP, 0L);
        if (depth == BgfxNative.INVALID_HANDLE) {
            LOG.error("pack gbuffer: bgfx rejected the depth target {}x{}", w, h);
            destroy();
            failed = true;
            return false;
        }

        frameBuffer = BgfxNative.createFrameBufferMrt(colortex, depth, null);
        if (frameBuffer == BgfxNative.INVALID_HANDLE) {
            LOG.error("pack gbuffer: could not build a {}x{} frame buffer with {} colour "
                            + "attachments and depth",
                    w, h, colortex.length);
            destroy();
            failed = true;
            return false;
        }

        dummy = createDummy();
        width = w;
        height = h;
        created = true;
        LOG.info("pack gbuffer ready: {}x{} colortex{} fb=0x{} depth=0x{} dummy=0x{}",
                w, h, java.util.Arrays.toString(colortexNumbers),
                Integer.toHexString(frameBuffer), Integer.toHexString(depth),
                Integer.toHexString(dummy));
        return true;
    }

    /**
     * A 1x1 cleared RGBA8 texture for pack samplers with no real source.
     *
     * <p>RGBA8 rather than 16F because nothing samples it for precision, and a
     * single texel with clamp wrap returns the same value for every coordinate —
     * which is what makes "absent" behave like a constant zero rather than like a
     * broken sample.
     */
    private static int createDummy() {
        try (java.lang.foreign.Arena arena = java.lang.foreign.Arena.ofConfined()) {
            java.lang.foreign.MemorySegment px = arena.allocate(4);
            px.fill((byte) 0);
            int h = BgfxNative.createTexture2DWithPixels(1, 1,
                    BgfxNative.TEXTURE_FORMAT_RGBA8, FLAGS_CLAMP, px, 4);
            if (h == BgfxNative.INVALID_HANDLE) {
                LOG.warn("pack gbuffer: could not create the placeholder texture; "
                        + "unsupported pack samplers will stay unbound");
                return BgfxNative.INVALID_HANDLE;
            }
            return h;
        }
    }

    public static boolean isReady() {
        return created && frameBuffer != BgfxNative.INVALID_HANDLE;
    }

    /** The frame buffer the pack's gbuffer stage should render into. */
    public static int frameBuffer() {
        return frameBuffer;
    }

    public static int depthTexture() {
        return depth;
    }

    public static int width() {
        return width;
    }

    public static int height() {
        return height;
    }

    /**
     * The texture a pack sampler name should bind to, or {@code INVALID_HANDLE} when
     * there is no honest answer.
     *
     * <p>{@code depthtex0} and {@code depthtex1} are both the scene depth: vanilla
     * has one depth buffer, not the two Iris exposes (which differ only when
     * translucents have been drawn into the second). Pointing both at the same
     * texture is therefore correct for the opaque case and no worse than an
     * unbound read for the translucent one.
     *
     * <p>Any {@code colortex<n>} that was created resolves to it. Any other
     * {@code colortex}, and everything in the pack's {@code gaux*} family, resolves
     * to {@link #dummy}: those are produced by gbuffer passes this renderer does
     * not run, and a cleared dummy keeps the terms that read them at a defined
     * value.
     *
     * @return a bgfx texture handle, or {@code INVALID_HANDLE}
     */
    public static int samplerTarget(String packSamplerName) {
        if (!created) return BgfxNative.INVALID_HANDLE;

        if ("depthtex0".equals(packSamplerName) || "depthtex1".equals(packSamplerName)) {
            return depth;
        }
        if (packSamplerName.startsWith("colortex")) {
            int n = parseIndex(packSamplerName, "colortex");
            for (int i = 0; i < colortexNumbers.length; i++) {
                if (colortexNumbers[i] == n) return colortex[i];
            }
            return dummy;
        }
        if (packSamplerName.startsWith("gaux")) {
            return dummy;
        }
        return BgfxNative.INVALID_HANDLE;
    }

    /** Parses the numeric suffix of a {@code colortex12}-style name, or -1. */
    private static int parseIndex(String name, String prefix) {
        try {
            return Integer.parseInt(name.substring(prefix.length()));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Releases every target. Safe to call repeatedly and from the render thread. */
    public static synchronized void destroy() {
        if (frameBuffer != BgfxNative.INVALID_HANDLE) {
            BgfxNative.destroyFrameBuffer(frameBuffer);
            frameBuffer = BgfxNative.INVALID_HANDLE;
        }
        for (int i = 0; i < colortex.length; i++) {
            if (colortex[i] != BgfxNative.INVALID_HANDLE && colortex[i] != 0) {
                BgfxNative.destroyTexture(colortex[i]);
            }
        }
        colortex = new int[0];
        colortexNumbers = new int[0];
        if (depth != BgfxNative.INVALID_HANDLE) {
            BgfxNative.destroyTexture(depth);
            depth = BgfxNative.INVALID_HANDLE;
        }
        if (dummy != BgfxNative.INVALID_HANDLE) {
            BgfxNative.destroyTexture(dummy);
            dummy = BgfxNative.INVALID_HANDLE;
        }
        created = false;
        width = 0;
        height = 0;
    }

    /** Clears the "creation failed" latch, so a resize can retry. */
    public static synchronized void resetFailure() {
        failed = false;
    }

    /** Diagnostics: the created attachment set, for the periodic log. */
    public static String describe() {
        if (!created) return "none";
        return width + "x" + height
                + " colortex" + java.util.Arrays.toString(colortexNumbers)
                + " fb=0x" + Integer.toHexString(frameBuffer)
                + " depth=0x" + Integer.toHexString(depth);
    }

    /** The current backbuffer size, for a caller that only wants to check. */
    public static int backbufferWidth() {
        return BgfxContext.backbufferWidth();
    }
}
