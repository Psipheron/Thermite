package dev.thermite.client.bgfx.present;

import dev.thermite.client.bgfx.ffm.BgfxNative;
import dev.thermite.client.bgfx.shader.BgfxShaderBlob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Presents Minecraft's final colour target to the swapchain.
 *
 * <p>Builds one bgfx program from {@link BlitShader} at first use and reuses it.
 * The vertex shader generates a full-screen triangle from {@code vertex_id}, so
 * there is no vertex buffer and no vertex layout to declare — which also means
 * bgfx's vertex-stream buffer slots stay untouched.
 *
 * <p>State: {@code BGFX_STATE_WRITE_RGB | WRITE_A} with no depth test. Alpha
 * blending off, because the source is already composited.
 */
public final class Presenter {
    private static final Logger LOG = LoggerFactory.getLogger("thermite/present");

    /** BGFX_STATE_WRITE_RGB | BGFX_STATE_WRITE_A */
    private static final long STATE_OPAQUE = 0x0000000000000007L;

    /** BGFX_TEXTURE_FORMAT_RGBA8 */
    private static final int FORMAT_RGBA8 = BgfxNative.TEXTURE_FORMAT_RGBA8;

    /** Draw path is disabled pending a valid vertex stream; see blit(). */
    private static final boolean DRAW_ENABLED = true;

    private static int program = -1;
    private static int layout = -1;
    private static boolean failed;

    /**
     * Sampler uniform handle for {@code s_texColor}, or 0xffff.
     *
     * <p>bgfx does not bind textures by stage number: {@code bgfx_set_texture}
     * takes the handle of a {@code Sampler}-typed uniform whose <em>name</em>
     * matches the shader's texture argument, created with
     * {@code bgfx_create_uniform}. Without it the stage stays unbound and the
     * fragment shader samples nothing — which is exactly the "texture sampling
     * fails inside bgfx" this class recorded for two revisions, while the truth
     * was that no sampler uniform was ever created here.
     */
    private static int sampler = 0xffff;

    /** Filtering/wrap for the present blit: clamp, no mips, linear on both axes. */
    private static final int SAMPLER_FLAGS =
            0x00000002   // BGFX_SAMPLER_U_CLAMP
            | 0x00000008 // BGFX_SAMPLER_V_CLAMP
            | 0x00000020 // BGFX_SAMPLER_MIN_LINEAR
            | 0x00000080; // BGFX_SAMPLER_MAG_LINEAR

    private Presenter() {}

    public static boolean isReady() {
        return program >= 0;
    }

    /**
     * Builds the program. Called once, lazily, on the render thread after bgfx is
     * up.
     */
    /** TEMP bisect switches. */
    static final boolean M_SKIP_SHADER = Boolean.getBoolean("thermite.skipShader");
    static final boolean M_SKIP_PROGRAM = Boolean.getBoolean("thermite.skipProgram");
    static final boolean M_SKIP_TEXTURE = Boolean.getBoolean("thermite.skipTexture");

    public static void ensureProgram() {
        if (program >= 0 || failed) return;
        if (M_SKIP_SHADER) return;

        try {
            byte[] vsh = BgfxShaderBlob.build(
                    true,
                    0,
                    BgfxShaderBlob.hash("uv"),
                    List.of(),
                    BlitShader.VERTEX_MSL.getBytes(StandardCharsets.UTF_8));

            byte[] fsh = BgfxShaderBlob.build(
                    false,
                    BgfxShaderBlob.hash("uv"),
                    0,
                    BlitShader.VARIANT.equals("full") || BlitShader.VARIANT.equals("texonly")
                            ? List.of(BgfxShaderBlob.Uniform.sampler("s_texColor", 0))
                            : List.of(),
                    BlitShader.FRAGMENT_MSL.getBytes(StandardCharsets.UTF_8));

            int vs = BgfxNative.createShader(vsh);
            int fs = BgfxNative.createShader(fsh);
            if (vs == 0xffff || fs == 0xffff) {
                throw new IllegalStateException(
                        "bgfx rejected the blit shader (vsh=0x" + Integer.toHexString(vs)
                                + " fsh=0x" + Integer.toHexString(fs) + ")");
            }

            if (M_SKIP_PROGRAM) { LOG.info("bisect: shaders created, program skipped"); return; }
            int p = BgfxNative.createProgram(vs, fs, true);
            if (p == 0xffff) {
                throw new IllegalStateException("bgfx_create_program failed");
            }

            program = p;
            // submit() needs a layout in scope even with no vertex stream bound.
            layout = BgfxNative.createEmptyVertexLayout();

            // The sampler uniform is what makes the bind possible at all; see the
            // field comment. Created after the program purely so a failure here is
            // reported alongside a known-good program handle.
            sampler = BgfxNative.createUniform("s_texColor",
                    BgfxShaderBlob.UNIFORM_TYPE_SAMPLER, 1);
            if (sampler == 0xffff) {
                LOG.error("bgfx_create_uniform(Sampler) rejected 's_texColor'; "
                        + "the present blit will clear only");
                program = -1;
                return;
            }
            LOG.info("present program ready (program={} sampler=0x{})",
                    program, Integer.toHexString(sampler));
        } catch (RuntimeException e) {
            failed = true;
            LOG.error("could not build the present program; frames will clear only", e);
        }
    }

    /**
     * Draws {@code texture} over the whole view.
     *
     * @param texture a bgfx texture handle, or 0 to draw nothing
     */
    public static void blit(int view, int texture, int width, int height) {
        ensureProgram();
        if (program < 0) return;

        // Opaque black, i.e. 0xRRGGBBAA. The alpha matters: the swapchain is an
        // RGBA CAMetalLayer and macOS composites it, so a clear with alpha 0 shows
        // as white or black depending on the desktop behind it.
        BgfxNative.setViewRect(view, 0, 0, width, height);
        BgfxNative.setViewClear(view, BgfxNative.CLEAR_COLOR | BgfxNative.CLEAR_DEPTH,
                0x000000ff, 1.0f, 0);
        BgfxNative.setViewFrameBuffer(view, BgfxNative.backbufferHandle());

        if (texture == 0) {
            // A clear-only frame still has to execute the clear, and bgfx skips a
            // view that was never marked used. This is the path a menu takes when
            // no world drew: without the touch the backbuffer would keep whatever
            // the swapchain last held.
            BgfxNative.touch(view);
            return;
        }

        if (DRAW_ENABLED) {
            // Must precede the submit: bgfx snapshots the bindings into the draw
            // record, and a texture set afterwards applies to the next draw.
            BgfxNative.setTexture(0, sampler, texture, SAMPLER_FLAGS);
            BgfxNative.setVertexCount(3);
            BgfxNative.setState(STATE_OPAQUE, 0);
            // DISCARD_ALL (0xff) after the submit, for the same reason
            // BgfxRenderPass does it: without DISCARD_STATE the sampler uniform
            // installed by setTexture stays set, and next frame's setTexture for
            // the same sampler trips bgfx's "uniform already set for this draw"
            // assert.
            BgfxNative.submit(view, program, 0, 0xff);
        }
    }

    public static int formatRgba8() {
        return FORMAT_RGBA8;
    }

    private static int selfTest = -1;
    private static boolean selfTestTried;

    /**
     * A procedurally generated 256x256 pattern, uploaded once.
     *
     * <p>Exists because nothing renders into Minecraft's target yet, so a blit of
     * it would prove nothing — a successful upload and blit of a known gradient
     * exercises the entire chain instead: shader container -> bgfx_create_shader
     * -> create_program -> create_texture_2d -> set_texture -> submit -> frame.
     *
     * <p>Currently unreferenced by the draw path: sampling fails inside bgfx, so
     * the present pass computes its image instead. Kept because it exercises
     * {@code bgfx_create_texture_2d} and will be needed the moment sampling works.
     */
    public static int selfTestTexture() {
        if (selfTestTried) return selfTest;
        selfTestTried = true;
        if (M_SKIP_TEXTURE) return 0;

        final int size = 256;
        byte[] rgba = new byte[size * size * 4];
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                int i = (y * size + x) * 4;
                rgba[i]     = (byte) x;
                rgba[i + 1] = (byte) y;
                // Quadrant markers make the orientation checkable at a glance:
                // if V is flipped, the bright corner lands bottom-left, not top-left.
                int cx = x < size / 2 ? 0 : 1;
                int cy = y < size / 2 ? 0 : 1;
                rgba[i + 2] = (byte) ((cx ^ cy) != 0 ? 0xE0 : 0x20);
                rgba[i + 3] = (byte) 0xFF;
            }
        }

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment pixels = arena.allocate(rgba.length, 8);
            MemorySegment.copy(rgba, 0, pixels, ValueLayout.JAVA_BYTE, 0, rgba.length);

            boolean empty = Boolean.getBoolean("thermite.emptyTexture");
            int t = empty
                    ? BgfxNative.createTexture2D(size, size, false, 1, FORMAT_RGBA8, 0L, 0L)
                    : BgfxNative.createTexture2DWithPixels(size, size, FORMAT_RGBA8, 0L,
                            pixels, rgba.length);

            if (t == 0xffff) {
                LOG.error("bgfx rejected the self-test texture");
                selfTest = 0;
            } else {
                selfTest = t;
                LOG.info("self-test texture uploaded (handle={})", t);
            }
        }
        return selfTest;
    }
}
