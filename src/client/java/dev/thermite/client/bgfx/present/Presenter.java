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

    /** BGFX_SAMPLER_U_CLAMP | V_CLAMP | POINT/linear, plus texture flags. */
    private static final int TEXTURE_FLAGS = 0;

    /** Draw path is disabled pending a valid vertex stream; see blit(). */
    private static final boolean DRAW_ENABLED = false;

    private static int program = -1;
    private static int layout = -1;
    private static int sampler;
    private static boolean failed;

    private Presenter() {}

    public static boolean isReady() {
        return program >= 0;
    }

    /**
     * Builds the program. Called once, lazily, on the render thread after bgfx is
     * up.
     */
    public static void ensureProgram() {
        if (program >= 0 || failed) return;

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
                    List.of(BgfxShaderBlob.Uniform.sampler(BlitShader.SAMPLER_NAME, 0)),
                    BlitShader.FRAGMENT_MSL.getBytes(StandardCharsets.UTF_8));

            int vs = BgfxNative.createShader(vsh);
            int fs = BgfxNative.createShader(fsh);
            if (vs == 0xffff || fs == 0xffff) {
                throw new IllegalStateException(
                        "bgfx rejected the blit shader (vsh=0x" + Integer.toHexString(vs)
                                + " fsh=0x" + Integer.toHexString(fs) + ")");
            }

            int p = BgfxNative.createProgram(vs, fs, true);
            if (p == 0xffff) {
                throw new IllegalStateException("bgfx_create_program failed");
            }

            program = p;
            // submit() needs a layout in scope even with no vertex stream bound.
            layout = BgfxNative.createEmptyVertexLayout();
            sampler = BgfxNative.createUniform(BlitShader.SAMPLER_NAME,
                    BgfxShaderBlob.UNIFORM_TYPE_SAMPLER, 1);
            LOG.info("present program ready (program={})", program);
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

        // Without a source texture still clear the view, otherwise the previous
        // frame stays on screen and the window looks frozen.
        BgfxNative.setViewRect(view, 0, 0, width, height);
        BgfxNative.setViewClear(view, BgfxNative.CLEAR_COLOR | BgfxNative.CLEAR_DEPTH,
                0xff000000, 1.0f, 0);
        BgfxNative.setViewFrameBuffer(view, BgfxNative.backbufferHandle());

        if (texture == 0) return;

        // Draw disabled: bgfx_submit crashes inside the Metal render thread with
        // an empty vertex layout (SIGSEGV in objc_msgSend from
        // Context::renderThread). The program links and the texture uploads, so
        // the container format and resource creation are correct; what is missing
        // is a valid vertex stream. A full-screen triangle needs either a real
        // 3-vertex buffer plus a layout declaring its attribute, or the layout
        // path for id-only draws, which bgfx's Metal backend does not accept as
        // an all-zero struct.
        if (DRAW_ENABLED) {
            BgfxNative.setVertexCount(3);
            BgfxNative.setTexture(0, sampler, texture, TEXTURE_FLAGS);
            BgfxNative.setState(STATE_OPAQUE, 0);
            BgfxNative.submit(view, program, 0, 0);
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
     * <p>Returns 0 if texture creation is unavailable, in which case the frame
     * stays a clear colour.
     */
    public static int selfTestTexture() {
        if (selfTestTried) return selfTest;
        selfTestTried = true;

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

            int t = BgfxNative.createTexture2DWithPixels(
                    size, size,
                    FORMAT_RGBA8,
                    0L,                     // no mip/rt flags
                    pixels,
                    rgba.length,
                    size * 4,               // pitch
                    0L);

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
