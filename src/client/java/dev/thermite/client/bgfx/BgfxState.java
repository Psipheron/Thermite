package dev.thermite.client.bgfx;

import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.DestFactor;
import com.mojang.blaze3d.platform.DepthTestFunction;
import com.mojang.blaze3d.platform.SourceFactor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Packs a vanilla {@link RenderPipeline}'s fixed-function state into bgfx's
 * 64-bit {@code BGFX_STATE_*} mask.
 *
 * <p>All bit values are from bgfx's {@code defines.h} and are reproduced here
 * rather than pulled from a binding, because bgfx exposes them only as C macros.
 * Getting one wrong does not fail loudly: it changes the Metal pipeline-state
 * hash, so the symptom is wrong blending or a missing depth test rather than an
 * error.
 */
final class BgfxState {

    private static final Logger LOG = LoggerFactory.getLogger("thermite/state");

    /**
     * bgfx's ALPHA_REF state bit: a 16-bit reference value at bits 8..23 of the
     * 64-bit state mask.
     *
     * <p>bgfx's own helper is {@code BGFX_STATE_ALPHA_REF(_ref)} =
     * {@code ((uint64_t)_ref << 8)}, which casts the uint16 up to a uint64 before
     * shifting. The value the pack ships is a normalised float in [0, 1]; the
     * runtime multiplies by 255 first to fit it in the uint16 field.
     *
     * <p>Field is only set when the pack's {@code alphaTest.<entry>=GREATER <value>}
     * line lists the entry. A pack-substituted pipeline without that line gets no
     * ALPHA_REF bit, which is identical to vanilla's behaviour.
     */
    static final long ALPHA_REF_BITS = 0x000000000000ff00L;

    /**
     * The state bits for an alpha-test reference value, or 0 for null.
     *
     * <p>bgfx applies a discard when a fragment's alpha is below the reference. The
     * reference is uint16, so a value in [0, 1] scales by 255 and saturates. The
     * returned mask is the OR of the {@code BGFX_STATE_ALPHA_REF} bit field and the
     * value shifted to its slot, or 0 for null so the caller can OR unconditionally.
     *
     * <p>Returns 0 for null. Returns 0 for a value that would round to zero (a
     * pack-supplied 0.0 reference never matches anything). Caps the value at the
     * uint16 ceiling so a malformed sidecar with a value {@code >= 1} cannot
     * overflow the bit field.
     */
    static long alphaRefBits(Float ref) {
        if (ref == null) return 0L;
        int v = Math.min(255, Math.max(0, (int) Math.round(ref * 255.0f)));
        return ALPHA_REF_BITS | ((long) v << 8);
    }

    /** Pipelines whose state has been traced, so the topology log prints once each. */
    private static final java.util.Set<String> loggedModes = new java.util.HashSet<>();

    // ---- write masks -------------------------------------------------------
    static final long WRITE_R = 0x0000000000000001L;
    static final long WRITE_G = 0x0000000000000002L;
    static final long WRITE_B = 0x0000000000000004L;
    static final long WRITE_A = 0x0000000000000008L;
    static final long WRITE_Z = 0x0000004000000000L;
    static final long WRITE_RGB = WRITE_R | WRITE_G | WRITE_B;

    // ---- depth test (bits 4..7) --------------------------------------------
    static final long DEPTH_TEST_LESS     = 0x0000000000000010L;
    static final long DEPTH_TEST_LEQUAL   = 0x0000000000000020L;
    static final long DEPTH_TEST_EQUAL    = 0x0000000000000030L;
    static final long DEPTH_TEST_GEQUAL   = 0x0000000000000040L;
    static final long DEPTH_TEST_GREATER  = 0x0000000000000050L;
    static final long DEPTH_TEST_NOTEQUAL = 0x0000000000000060L;
    static final long DEPTH_TEST_NEVER    = 0x0000000000000070L;
    static final long DEPTH_TEST_ALWAYS   = 0x0000000000000080L;

    // ---- blend factors (bits 12..27) ---------------------------------------
    static final long BLEND_ZERO                = 0x0000000000001000L;
    static final long BLEND_ONE                 = 0x0000000000002000L;
    static final long BLEND_SRC_COLOR           = 0x0000000000003000L;
    static final long BLEND_INV_SRC_COLOR       = 0x0000000000004000L;
    static final long BLEND_SRC_ALPHA           = 0x0000000000005000L;
    static final long BLEND_INV_SRC_ALPHA       = 0x0000000000006000L;
    static final long BLEND_DST_ALPHA           = 0x0000000000007000L;
    static final long BLEND_INV_DST_ALPHA       = 0x0000000000008000L;
    static final long BLEND_DST_COLOR           = 0x0000000000009000L;
    static final long BLEND_INV_DST_COLOR       = 0x000000000000a000L;
    static final long BLEND_SRC_ALPHA_SAT       = 0x000000000000b000L;
    static final long BLEND_FACTOR              = 0x000000000000c000L;
    static final long BLEND_INV_FACTOR          = 0x000000000000d000L;

    /** Bits 12..15 are src, 16..19 dst, 20..23 src-alpha, 24..27 dst-alpha. */
    static final int BLEND_SHIFT = 12;

    // ---- culling (bits 36..37) ---------------------------------------------
    static final long CULL_CW  = 0x0000001000000000L;
    static final long CULL_CCW = 0x0000002000000000L;

    // ---- primitive topology (bits 48..50) ----------------------------------
    //
    // Absent means "triangle list", which is bgfx's default and the only mode
    // this client emitted before 3D work started. The others are set explicitly.
    static final long PT_TRISTRIP  = 0x0001000000000000L;
    static final long PT_LINES     = 0x0002000000000000L;
    static final long PT_LINESTRIP = 0x0003000000000000L;
    static final long PT_POINTS    = 0x0004000000000000L;
    static final long PT_MASK      = 0x0007000000000000L;

    private BgfxState() {}

    /**
     * Builds the state mask for a pipeline.
     *
     * <p>Assumes a single colour attachment with no MSAA resolve, which is what
     * the backbuffer is. {@code BGFX_STATE_MSAA} is deliberately not set: the
     * swapchain is created without MSAA, and setting the flag without a
     * multisampled target makes Metal reject the pipeline.
     */
    static long of(RenderPipeline pipeline) {
        long state = WRITE_RGB;

        if (pipeline.isWriteAlpha()) state |= WRITE_A;
        if (pipeline.isWriteDepth()) state |= WRITE_Z;

        // Culling. Vanilla's `isCull()` is a single boolean meaning "cull back
        // faces", with counter-clockwise front faces (OpenGL convention), so the
        // bgfx equivalent is CULL_CW. Getting the direction backwards is not
        // subtle — geometry vanishes — but it is also not detectable from the
        // API, so this is worth stating explicitly.
        if (pipeline.isCull()) state |= CULL_CW;

        state |= depthTest(pipeline.getDepthTestFunction());
        state |= blend(pipeline.getBlendFunction().orElse(null));
        state |= topology(pipeline);

        return state;
    }

    /**
     * Maps the pipeline's vertex-format mode onto bgfx's primitive-topology bits.
     *
     * <p>This is not cosmetic: bgfx derives both the Metal primitive type and the
     * divisor it uses to turn a vertex count into a triangle count from these
     * bits. Leaving them unset means <em>every</em> pipeline is submitted as a
     * triangle list. GUI and font geometry is already triangles so nothing broke
     * visibly, but 3D geometry is not: world chunks and entities are submitted as
     * triangle strips and quads, and treating a strip as a list reads each
     * consecutive (a,b,c) triple from a window that overlaps — producing a
     * triangle soup rather than a surface.
     *
     * <p>The mode enum's <em>constant names</em> survive obfuscation even though
     * the type and its fields do not, so this switches on {@code name()} rather
     * than referencing the constants. That keeps the file compilable against a
     * mapping where the enum type itself is remapped.
     */
    private static long topology(RenderPipeline pipeline) {
        Object mode = pipeline.getVertexFormatMode();
        if (mode == null) return 0L;
        String name = mode instanceof Enum<?> e ? e.name() : String.valueOf(mode);
        if (Boolean.getBoolean("thermite.drawDebug")
                && loggedModes.add(pipeline.getLocation() + "=" + name)) {
            LOG.info("state topology {} for {}", name, pipeline.getLocation());
        }
        return switch (name) {
            // QUADS and TRIANGLE_FAN have no bgfx topology: bgfx expresses triangles
            // as a list or a strip only. They cannot be submitted as a list either —
            // a list reads independent (a,b,c) triples, so a quad keeps one of its
            // two triangles (a wedge-shaped hole) and a fan keeps only its first
            // triangle (a wedge-shaped wedge). See expandTopology(), which converts
            // both into a real index buffer of list triangles before submission.
            case "TRIANGLES", "QUADS", "TRIANGLE_FAN" -> 0L;
            case "TRIANGLE_STRIP" -> PT_TRISTRIP;
            case "LINES", "DEBUG_LINES" -> PT_LINES;
            case "DEBUG_LINE_STRIP" -> PT_LINESTRIP;
            case "POINTS" -> PT_POINTS;
            default -> {
                LOG.warn("no bgfx topology for vertex-format mode {}; submitting as "
                        + "a triangle list, which will render incorrectly", name);
                yield 0L;
            }
        };
    }

    /**
     * True when a mode's vertices must be expanded into list triangles by us.
     *
     * <p>Only for <b>non-indexed</b> draws. An indexed draw is already expanded:
     * vanilla builds the index buffer for a quad or fan mode with
     * {@code RenderSystem.getSequentialBuffer(mode)}, which emits the real list
     * triangles, so the index buffer alone determines the geometry and the mode is
     * irrelevant. That is why chunk terrain has always drawn correctly — the chunk
     * mesh is indexed — while the sky, which submits a bare fan, did not.
     */
    static boolean needsExpansion(String mode) {
        return "QUADS".equals(mode) || "TRIANGLE_FAN".equals(mode);
    }

    /**
     * Expands quad or fan vertices into triangle-list indices.
     *
     * <p>The counts and the arithmetic are vanilla's own, from
     * {@code VertexFormat.Mode}: a quad is two triangles {@code (0,1,2) (0,2,3)}, and
     * a fan of {@code n} vertices is {@code n-2} triangles {@code (0,i,i+1)}, with the
     * first vertex shared. Vertex winding is preserved, so culling behaves exactly as
     * it did in GL.
     *
     * @param mode  the vertex-format mode, already known to need expansion
     * @param count number of vertices in the draw
     * @return the index list, or null when the vertex count cannot form any triangle
     */
    static int[] expandTopology(String mode, int count) {
        // Indices are 0-relative: the caller binds the vertex stream at the draw's
        // first vertex, and bgfx adds that stream start to every index. Folding
        // the first vertex in here would double it.
        if ("QUADS".equals(mode)) {
            int quads = count / 4;
            if (quads <= 0) return null;
            int[] idx = new int[quads * 6];
            for (int q = 0, o = 0; q < quads; q++) {
                int v = q * 4;
                idx[o++] = v;
                idx[o++] = v + 1;
                idx[o++] = v + 2;
                idx[o++] = v;
                idx[o++] = v + 2;
                idx[o++] = v + 3;
            }
            return idx;
        }
        int tris = count - 2;
        if (tris <= 0) return null;
        int[] idx = new int[tris * 3];
        for (int i = 0; i < tris; i++) {
            idx[i * 3] = 0;
            idx[i * 3 + 1] = i + 1;
            idx[i * 3 + 2] = i + 2;
        }
        return idx;
    }

    private static long depthTest(DepthTestFunction fn) {
        return switch (fn) {
            case NO_DEPTH_TEST -> 0L;          // no test bits = test disabled
            case EQUAL_DEPTH_TEST -> DEPTH_TEST_EQUAL;
            case LEQUAL_DEPTH_TEST -> DEPTH_TEST_LEQUAL;
            case LESS_DEPTH_TEST -> DEPTH_TEST_LESS;
            case GREATER_DEPTH_TEST -> DEPTH_TEST_GREATER;
        };
    }

    /**
     * Packs a vanilla blend function into bgfx's four-factor layout.
     *
     * <p>bgfx derives the alpha factors from the colour ones when they are not
     * given separately, so a pipeline with a simple {@code (src, dst)} blend maps
     * directly. Vanilla's extended four-factor form is emitted as-is.
     */
    private static long blend(BlendFunction fn) {
        if (fn == null) return 0L; // blending disabled: no factor bits set

        // The four factors occupy one 16-bit group starting at bit 12
        // (BGFX_STATE_BLEND_SHIFT). bgfx's own helper packs the nibbles the same
        // way, because its BGFX_STATE_BLEND_* constants already sit at bit 12.
        //
        // Assembling the nibbles at bits 0/4/8/12 and OR-ing them in unshifted —
        // which this method used to do — writes the source factor into the
        // depth-test field (bits 4..7) and the alpha factors above it, so every
        // blended pipeline silently got a garbage depth test and usually failed
        // the compare, dropping all of its fragments.
        long s = factor(fn.sourceColor());
        long d = factor(fn.destColor());

        // Alpha factors default to the colour factors unless overridden, which is
        // what every vanilla BlendFunction except the premultiplied ones does.
        long sa = fn.sourceAlpha() != null ? factor(fn.sourceAlpha()) : s;
        long da = fn.destAlpha() != null ? factor(fn.destAlpha()) : d;

        long nibbles = s | (d << 4) | (sa << 8) | (da << 12);
        return nibbles << BLEND_SHIFT;
    }

    /**
     * A single blend factor, expressed as the low nibble of a bgfx factor group.
     *
     * <p>{@code BLEND_*} constants are one of 16 values spaced 0x1000 apart, i.e.
     * a 4-bit field at bit 12. The <b>value</b> of that nibble is bgfx's
     * {@code BlendFactor} index, and index 0 is a reserved "ignored" entry: the
     * Metal backend's {@code s_blendFactor} table is
     * {@code [ignored, ZERO, ONE, SRC_COLOR, INV_SRC_COLOR, SRC_ALPHA,
     * INV_SRC_ALPHA, DST_ALPHA, INV_DST_ALPHA, DST_COLOR, INV_DST_COLOR, ...]}.
     * So {@code ZERO} is nibble 1, {@code ONE} is 2, {@code SRC_ALPHA} is 5, and
     * {@code INV_SRC_ALPHA} is 6 — <em>not</em> 0, 1, 4, 5.
     *
     * <p>Encoding these one lower (as this method used to) shifts every factor
     * down one slot: a pipeline asking for {@code SRC_ALPHA / INV_SRC_ALPHA} got
     * {@code INV_SRC_COLOR / SRC_ALPHA} instead, which for opaque white GUI
     * geometry evaluates to {@code 1 - 1 = 0} on the source term and halves the
     * result — the whole GUI rendered at half brightness.
     */
    private static long factor(SourceFactor f) {
        return rawFactor(switch (f) {
            case ZERO -> 1;                         // BlendFactorZero
            case ONE -> 2;                          // BlendFactorOne
            case SRC_COLOR -> 3;                    // BlendFactorSourceColor
            case ONE_MINUS_SRC_COLOR -> 4;          // BlendFactorOneMinusSourceColor
            case SRC_ALPHA -> 5;                    // BlendFactorSourceAlpha
            case ONE_MINUS_SRC_ALPHA -> 6;          // BlendFactorOneMinusSourceAlpha
            case DST_ALPHA -> 7;                    // BlendFactorDestinationAlpha
            case ONE_MINUS_DST_ALPHA -> 8;          // BlendFactorOneMinusDestinationAlpha
            case DST_COLOR -> 9;                    // BlendFactorDestinationColor
            case ONE_MINUS_DST_COLOR -> 10;         // BlendFactorOneMinusDestinationColor
            case SRC_ALPHA_SATURATE -> 11;          // BlendFactorSourceAlphaSaturated
            case CONSTANT_COLOR -> 12;              // BlendFactorBlendColor
            case ONE_MINUS_CONSTANT_COLOR -> 13;    // BlendFactorOneMinusBlendColor
            case CONSTANT_ALPHA -> 12;              // bgfx has no separate constant-alpha factor
            case ONE_MINUS_CONSTANT_ALPHA -> 13;
        });
    }

    private static long factor(DestFactor f) {
        return rawFactor(switch (f) {
            case ZERO -> 1;
            case ONE -> 2;
            case SRC_COLOR -> 3;
            case ONE_MINUS_SRC_COLOR -> 4;
            case SRC_ALPHA -> 5;
            case ONE_MINUS_SRC_ALPHA -> 6;
            case DST_ALPHA -> 7;
            case ONE_MINUS_DST_ALPHA -> 8;
            case DST_COLOR -> 9;
            case ONE_MINUS_DST_COLOR -> 10;
            case CONSTANT_COLOR -> 12;
            case ONE_MINUS_CONSTANT_COLOR -> 13;
            case CONSTANT_ALPHA -> 12;
            case ONE_MINUS_CONSTANT_ALPHA -> 13;
        });
    }

    private static long rawFactor(int nibble) {
        return (long) (nibble & 0xf);
    }
}
