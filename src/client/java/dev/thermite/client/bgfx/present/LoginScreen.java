package dev.thermite.client.bgfx.present;

import dev.thermite.client.bgfx.ffm.BgfxNative;
import dev.thermite.client.bgfx.shader.BgfxShaderBlob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Draws a login screen with flat-shaded rectangles.
 *
 * <p>Colour-only geometry, because texture sampling is currently broken in
 * bgfx's Metal reflection (see {@link UiShader}). Every element here — backdrop,
 * panel, fields, button, rules — is a quad, which is what a login screen mostly
 * is. Text is absent for the same reason: glyphs need an atlas.
 *
 * <p>Geometry is rebuilt only when the viewport size changes, since everything is
 * in normalized device coordinates.
 */
public final class LoginScreen {
    private static final Logger LOG = LoggerFactory.getLogger("thermite/login");

    /** Vertex layout: float3 position + float4 colour = 28 bytes. */
    private static final int STRIDE = 28;

    private static int program = -1;
    private static int layout = -1;
    private static int vertexBuffer = -1;
    private static int vertexCount;
    private static int builtForWidth = -1;
    private static int builtForHeight = -1;
    private static boolean failed;

    private LoginScreen() {}

    /**
     * Colours are ABGR packed, matching {@code bgfx::setState} convention.
     * Alpha is ignored while blending is off.
     */
    private static final int BG        = 0xff_1b_1b_1f;
    private static final int PANEL     = 0xff_2a_2a_32;
    private static final int PANEL_TOP = 0xff_33_33_3d;
    private static final int FIELD     = 0xff_16_16_1a;
    private static final int BUTTON    = 0xff_3d_7a_3d;
    private static final int ACCENT    = 0xff_4a_6a_8a;

    public static boolean isReady() {
        return program >= 0;
    }

    public static void draw(int view, int width, int height) {
        if (failed) return;
        try {
            ensureProgram();
            if (program < 0) return;
            if (width != builtForWidth || height != builtForHeight) {
                rebuild(width, height);
            }
            if (vertexCount == 0) return;

            BgfxNative.setViewRect(view, 0, 0, width, height);
            BgfxNative.setViewClear(view,
                    BgfxNative.CLEAR_COLOR | BgfxNative.CLEAR_DEPTH, BG, 1.0f, 0);
            BgfxNative.setViewFrameBuffer(view, BgfxNative.backbufferHandle());
            BgfxNative.setVertexBuffer(0, vertexBuffer, 0, vertexCount);
            BgfxNative.setState(0x0000000000000007L, 0);
            BgfxNative.submit(view, program, 0, 0);
        } catch (RuntimeException e) {
            failed = true;
            LOG.error("login screen draw failed", e);
        }
    }

    private static void ensureProgram() {
        if (program >= 0 || failed) return;
        try {
            byte[] vsh = BgfxShaderBlob.build(true, 0, BgfxShaderBlob.hash("color"),
                    List.of(), UiShader.VERTEX_MSL.getBytes(StandardCharsets.UTF_8));
            byte[] fsh = BgfxShaderBlob.build(false, BgfxShaderBlob.hash("color"), 0,
                    List.of(), UiShader.FRAGMENT_MSL.getBytes(StandardCharsets.UTF_8));

            int vs = BgfxNative.createShader(vsh);
            int fs = BgfxNative.createShader(fsh);
            if (vs == 0xffff || fs == 0xffff) {
                throw new IllegalStateException("bgfx rejected the UI shader");
            }
            int p = BgfxNative.createProgram(vs, fs, true);
            if (p == 0xffff) {
                throw new IllegalStateException("bgfx_create_program failed");
            }
            program = p;
            // Position (float32 x3) then colour (float32 x4).
            layout = BgfxNative.createVertexLayout(
                    new int[]{BgfxNative.ATTRIB_POSITION, BgfxNative.ATTRIB_COLOR0},
                    new int[]{3, 4},
                    new int[]{BgfxNative.ATTRIB_TYPE_FLOAT, BgfxNative.ATTRIB_TYPE_FLOAT},
                    new boolean[]{false, false});
            LOG.info("login program ready (program={}, layout={})", program, layout);
        } catch (RuntimeException e) {
            failed = true;
            LOG.error("could not build the login program", e);
        }
    }

    // ------------------------------------------------------------------ geometry

    private static void rebuild(int width, int height) {
        builtForWidth = width;
        builtForHeight = height;

        Geom g = new Geom(width, height);
        float cx = 0f;

        // Backdrop is the clear colour, so only the panel and its contents are drawn.
        float pw = 0.42f;              // panel half-width in NDC
        float ph = 0.30f;              // panel half-height
        g.quad(cx - pw, 0.34f, cx + pw, 0.40f, PANEL_TOP);   // panel header band
        g.quad(cx - pw, -ph, cx + pw, 0.34f, PANEL);          // panel body
        g.quad(cx - pw, 0.335f, cx + pw, 0.34f, ACCENT);      // header rule

        // Two input fields.
        float fw = 0.34f;
        float fh = 0.035f;
        g.quad(cx - fw, 0.16f, cx + fw, 0.16f + fh, FIELD);
        g.quad(cx - fw, 0.02f, cx + fw, 0.02f + fh, FIELD);
        g.quad(cx - fw, 0.16f, cx + fw, 0.163f, ACCENT);      // caret-ish top edge
        g.quad(cx - fw, 0.02f, cx + fw, 0.023f, ACCENT);

        // Primary button.
        g.quad(cx - 0.12f, -0.12f, cx + 0.12f, -0.055f, BUTTON);

        // Footer rules, to make the panel edges legible.
        g.quad(cx - pw, -ph, cx - pw + 0.004f, 0.34f, ACCENT);
        g.quad(cx + pw - 0.004f, -ph, cx + pw, 0.34f, ACCENT);
        g.quad(cx - pw, -ph, cx + pw, -ph + 0.004f, ACCENT);

        vertexCount = g.vertices.position() / STRIDE;
        if (vertexBuffer >= 0) {
            // Reuse requires update_buffer, which this native does not export; a
            // resize is rare, so leak the old buffer rather than crash.
        }
        byte[] bytes = new byte[g.vertices.position()];
        g.vertices.duplicate().flip();
        g.vertices.duplicate().get(bytes);
        // duplicate().flip() does not affect the original, so rewind explicitly.
        java.nio.ByteBuffer src = g.vertices.duplicate();
        src.clear();
        src.get(bytes);
        vertexBuffer = BgfxNative.createVertexBuffer(bytes);
    }

    /** Accumulates triangles in NDC. */
    private static final class Geom {
        final ByteBuffer vertices = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN);

        Geom(int width, int height) {}

        /** Adds an axis-aligned rectangle as two triangles. */
        void quad(float x0, float y0, float x1, float y1, int abgr) {
            float r = ((abgr >> 16) & 0xff) / 255f;
            float gc = ((abgr >> 8) & 0xff) / 255f;
            float b = (abgr & 0xff) / 255f;
            float a = ((abgr >> 24) & 0xff) / 255f;

            vert(x0, y0, r, gc, b, a);
            vert(x1, y0, r, gc, b, a);
            vert(x1, y1, r, gc, b, a);

            vert(x0, y0, r, gc, b, a);
            vert(x1, y1, r, gc, b, a);
            vert(x0, y1, r, gc, b, a);
        }

        private void vert(float x, float y, float r, float g, float b, float a) {
            vertices.putFloat(x).putFloat(y).putFloat(0f);
            vertices.putFloat(r).putFloat(g).putFloat(b).putFloat(a);
        }
    }
}
