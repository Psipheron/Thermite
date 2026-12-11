package dev.thermite.client.bgfx.pack;

import dev.thermite.client.bgfx.ffm.BgfxNative;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The pack's shadow map: one depth target that the world's shadow draws fill and
 * the deferred stage samples.
 *
 * <h2>Why a depth target and not a colour one</h2>
 *
 * <p>The pack shadows with {@code sampler2DShadow} +
 * {@code texture(shadowtex0, vec3(uv, depth))}, which on Metal is a
 * {@code depth2d<float>} sampled with a comparison. That requires the attachment
 * to be a depth texture bound with {@code BGFX_SAMPLER_COMPARE_LEQUAL}; a colour
 * target holding {@code .r} looks the same in the shader source but is sampled
 * as a plain texel fetch, so every comparison returns a raw depth and
 * {@code GetShadow} scales the sun by something unrelated to occlusion. The
 * opaque-shadow pass therefore writes depth directly, as Iris's does, and the
 * shadow <em>colour</em> pass — {@code shadow}'s own fragment stage — writes the
 * small colour targets the pack also declares.
 *
 * <h2>Why it is nevertheless an MRT</h2>
 *
 * <p>Because {@code shadow}'s fragment stage does not only write depth. Measured
 * from the prewarmed artifact, it contains both {@code [[color(0)]]} and
 * {@code [[color(1)]]}: {@code shadowcolor0} is the tinted-glass/water shadow
 * colour that {@code SampleShadow} multiplies in, and {@code shadowcolor1} is the
 * light-shaft colour the volumetric stage reads. A depth-only frame buffer and
 * that program is a render-pipeline mismatch — Metal validates the colour-output
 * count against the attachment count when bgfx builds the pipeline, and the
 * resulting failure is a program that never draws, i.e. an empty map with no
 * error naming the cause.
 *
 * <p>So the target is two RGBA8 colour attachments followed by D32F. bgfx
 * classifies attachments by format, so the depth entry is the depth target
 * regardless of position; it is kept last so colour index equals shader output
 * index.
 *
 * <h2>Size</h2>
 *
 * <p>Fixed at 2048² rather than following the window. A shadow map is sampled in
 * sun space, so its resolution is a precision/quality trade independent of the
 * viewport; tying it to the backbuffer would make shadows blurry in a small
 * window and needlessly sharp in a large one, and would rebuild the target on
 * every resize. 2048² of D32F is 16 MiB, which is the same order as one gbuffer
 * attachment at 1080p.
 *
 * <h2>Two maps, not one</h2>
 *
 * <p>{@code shadowtex0} and {@code shadowtex1} differ in Iris: {@code shadowtex1}
 * is the same depth map with translucent geometry also written into it, so a
 * fragment behind water is lit through the water rather than fully shadowed.
 * Reproducing that needs two targets and two sets of draws. Until translucent
 * geometry is submitted to the shadow pass at all, both resolve to the same
 * texture — which is exact for the opaque case and is what the single-map
 * approximation already gives. Kept as one field so the second is a local change
 * once water is drawn into it.
 */
public final class PackShadowMap {

    private static final Logger LOG = LoggerFactory.getLogger("thermite/pack");

    private PackShadowMap() {}

    /** Edge length in texels; see the class note. */
    private static final int SIZE = 2048;

    /**
     * Colour attachment count, matching {@code shadow}'s {@code [[color(n)]]}
     * outputs. Two, not one: see the class note.
     */
    private static final int COLOUR_TARGETS = 2;

    private static boolean created;
    private static boolean failed;

    private static int depth = BgfxNative.INVALID_HANDLE;
    private static int frameBuffer = BgfxNative.INVALID_HANDLE;
    /** {@code shadowcolor0}, {@code shadowcolor1} — indexed by shader output. */
    private static final int[] colour = {
            BgfxNative.INVALID_HANDLE, BgfxNative.INVALID_HANDLE};

    /** True when the target exists and shadow draws can be routed into it. */
    public static boolean isReady() {
        return created && frameBuffer != BgfxNative.INVALID_HANDLE;
    }

    /** The depth texture the pack samples as {@code shadowtex0}/{@code shadowtex1}. */
    public static int depthTexture() {
        return depth;
    }

    /**
     * The texture the pack samples as {@code shadowcolor0} ({@code n == 0}) or
     * {@code shadowcolor1} ({@code n == 1}).
     *
     * @return the handle, or {@link BgfxNative#INVALID_HANDLE} when unavailable
     */
    public static int colourTexture(int n) {
        if (n < 0 || n >= COLOUR_TARGETS) return BgfxNative.INVALID_HANDLE;
        return colour[n];
    }

    public static int frameBuffer() {
        return frameBuffer;
    }

    public static int size() {
        return SIZE;
    }

    /**
     * Creates the map if needed.
     *
     * <p>No size argument: unlike the gbuffer this does not follow the backbuffer,
     * so there is nothing to recreate on a resize and no failure mode where a
     * stale size is used at the new one.
     *
     * @return true when the map is usable
     */
    public static synchronized boolean ensure() {
        if (created) return true;
        if (failed) return false;

        // D32F rather than D24S8: no stencil is used, and 32-bit float depth is the
        // format bgfx's Metal backend maps to Depth32Float, which is what the pack's
        // shadow bias values were tuned against. A 16-bit map would band.
        depth = BgfxNative.createTexture2D(SIZE, SIZE, false, 1,
                BgfxNative.TEXTURE_FORMAT_D32F, BgfxNative.TEXTURE_RT | FLAGS_CLAMP, 0L);
        if (depth == BgfxNative.INVALID_HANDLE) {
            LOG.error("pack shadow: bgfx rejected the {}x{} depth target", SIZE, SIZE);
            failed = true;
            return false;
        }

        // The shadow colours. RGBA8 rather than a float format: shadowcolour0 is a
        // tint in [0,1] the pack multiplies into the lit term, and shadowcolor1 is
        // written already scaled by 0.25 by the shader itself, so neither exceeds
        // one. 8 bits costs 8 MiB per target at this size and is what the values
        // were tuned against.
        for (int i = 0; i < COLOUR_TARGETS; i++) {
            colour[i] = BgfxNative.createTexture2D(SIZE, SIZE, false, 1,
                    BgfxNative.TEXTURE_FORMAT_RGBA8, BgfxNative.TEXTURE_RT | FLAGS_CLAMP, 0L);
            if (colour[i] == BgfxNative.INVALID_HANDLE) {
                LOG.error("pack shadow: bgfx rejected colour target {}", i);
                releaseAttachments();
                failed = true;
                return false;
            }
        }

        // Colour attachments in shader output order, depth last: bgfx classifies an
        // attachment by its format, so nothing depends on the order, but keeping
        // depth last makes colour index == `[[color(n)]]` index.
        frameBuffer = BgfxNative.createFrameBufferMrt(colour, depth, null);
        if (frameBuffer == BgfxNative.INVALID_HANDLE) {
            LOG.error("pack shadow: could not build the {}x{} {}-colour framebuffer",
                    SIZE, SIZE, COLOUR_TARGETS);
            releaseAttachments();
            failed = true;
            return false;
        }

        created = true;
        LOG.info("pack shadow map ready: {}x{} {} colour + D32F fb=0x{} depth=0x{} colour0=0x{}",
                SIZE, SIZE, COLOUR_TARGETS, Integer.toHexString(frameBuffer),
                Integer.toHexString(depth), Integer.toHexString(colour[0]));
        return true;
    }

    /** Destroys whatever was allocated, leaving the handles invalid. */
    private static void releaseAttachments() {
        for (int i = 0; i < COLOUR_TARGETS; i++) {
            if (colour[i] != BgfxNative.INVALID_HANDLE) {
                BgfxNative.destroyTexture(colour[i]);
                colour[i] = BgfxNative.INVALID_HANDLE;
            }
        }
        if (depth != BgfxNative.INVALID_HANDLE) {
            BgfxNative.destroyTexture(depth);
            depth = BgfxNative.INVALID_HANDLE;
        }
    }

    /** Clamp-only sampler flags; the map is sampled with explicit sun-space UVs. */
    private static final long FLAGS_CLAMP =
            0x0000000000000002L    // BGFX_SAMPLER_U_CLAMP
            | 0x0000000000000008L; // BGFX_SAMPLER_V_CLAMP

    /** Releases the map. Safe to call repeatedly and from the render thread. */
    public static synchronized void destroy() {
        if (frameBuffer != BgfxNative.INVALID_HANDLE) {
            BgfxNative.destroyFrameBuffer(frameBuffer);
            frameBuffer = BgfxNative.INVALID_HANDLE;
        }
        releaseAttachments();
        created = false;
    }

    /** Clears the "creation failed" latch, so a retry is possible. */
    public static synchronized void resetFailure() {
        failed = false;
    }

    /** Diagnostics, for the startup log. */
    public static String describe() {
        if (!created) return "none";
        return SIZE + "x" + SIZE + " " + COLOUR_TARGETS + " colour + D32F fb=0x"
                + Integer.toHexString(frameBuffer)
                + " depth=0x" + Integer.toHexString(depth)
                + " colour0=0x" + Integer.toHexString(colour[0]);
    }
}
