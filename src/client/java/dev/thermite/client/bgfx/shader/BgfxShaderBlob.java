package dev.thermite.client.bgfx.shader;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Serialises a shader into bgfx's binary chunk format.
 *
 * <p>From {@code bgfx_p.h} and {@code renderer_mtl.cpp}:
 *
 * <pre>
 *   uint32 magic        type char in the high byte, version in the low byte
 *   uint32 hashIn       hash of the vertex output this stage consumes
 *   uint32 hashOut      hash of this stage's output
 *   uint32 rawSrvMask   raw SSBO bindings, unused by Metal
 *   uint32 rawUavMask   raw UAV bindings, unused by Metal
 *   uint16 count        number of uniform entries
 *   repeat count:
 *     u8   nameSize
 *     u8[] name          not NUL terminated
 *     u8   type          BGFX_UNIFORM_TYPE_*
 *     u16  num           array count
 *     u16  regIndex
 *     u16  regCount
 *     u16  texInfo       (version >= 8) component | dimension << 8
 *     u16  texFormat     (version >= 10)
 *   [compute only] u32 numThreads[3]
 *   u32  shaderSize
 *   u8[] code           shaderSize + 1 bytes, NUL terminated
 * </pre>
 *
 * <p>For Metal the payload is MSL source or an {@code MTLB} blob; the backend
 * distinguishes them by the first four bytes. bgfx requires version 12 or newer.
 */
public final class BgfxShaderBlob {

    /**
     * Encode version. 12 matches the chunks bgfx embeds in the shipped native, so
     * it is the version this backend was built against.
     *
     * <p>Version changes the wire format: {@code num} is a uint8 below 14 and a
     * uint16 from 14 on ({@code readUniformNum}). Declaring a version the backend
     * was not built for is not rejected up front — {@code bgfx_create_shader} is
     * deferred — it misparses the chunk on the render thread and surfaces as an
     * asynchronous "Failed to create shader" abort.
     */
    public static final int VERSION = 12;

    /** Uniform types, from {@code bgfx::UniformType}. */
    public static final int UNIFORM_TYPE_SAMPLER = 0;
    public static final int UNIFORM_TYPE_VEC4 = 2;
    public static final int UNIFORM_TYPE_MAT3 = 3;
    public static final int UNIFORM_TYPE_MAT4 = 4;

    /**
     * Texture dimensions, from {@code bgfx::TextureDimension}.
     *
     * <p>{@code 0=None, 1=1D, 2=2D, 3=3D, 4=Cube, 5=Count}. The offset is real:
     * 2 is 2D, not 1. Verified by parsing the sampler chunks bgfx embeds in the
     * shipped native — every 2D sampler there carries {@code texInfo = 0x0200},
     * i.e. dimension 2.
     */
    public static final int DIMENSION_1D = 1;
    public static final int DIMENSION_2D = 2;
    public static final int DIMENSION_3D = 3;
    public static final int DIMENSION_CUBE = 4;

    /** One uniform as it appears in the shader binary. */
    public record Uniform(String name, int type, int num,
                          int regIndex, int regCount,
                          int texComponent, int texDimension) {
        public static Uniform sampler(String name, int regIndex) {
            return new Uniform(name, UNIFORM_TYPE_SAMPLER, 1, regIndex, 1, 0, DIMENSION_2D);
        }

        public static Uniform vec4(String name, int regIndex) {
            return new Uniform(name, UNIFORM_TYPE_VEC4, 1, regIndex, 1, 0, 0);
        }
    }

    private BgfxShaderBlob() {}

    /**
     * @param vertex  true for a vertex shader, false for fragment
     * @param payload MSL source or a compiled {@code MTLB} blob
     */
    public static byte[] build(boolean vertex, int hashIn, int hashOut,
                               List<Uniform> uniforms, byte[] payload) {
        int size = 4 + 4 + 4 + 4 + 4 + 2;
        for (Uniform u : uniforms) {
            size += 1 + u.name().length() + 1 + (VERSION < 14 ? 1 : 2) + 2 + 2 + 2 + 2;
        }
        size += 4;                  // shaderSize
        size += payload.length + 1; // payload + NUL

        byte[] out = new byte[size];
        int p = 0;

        p = u32(out, p, magic(vertex));
        p = u32(out, p, hashIn);
        p = u32(out, p, hashOut);
        p = u32(out, p, 0);   // rawSrvMask
        p = u32(out, p, 0);   // rawUavMask
        p = u16(out, p, uniforms.size());   // v14+ uses u16

        for (Uniform u : uniforms) {
            byte[] name = u.name().getBytes(StandardCharsets.UTF_8);
            out[p++] = (byte) name.length;
            System.arraycopy(name, 0, out, p, name.length);
            p += name.length;
            out[p++] = (byte) u.type();
            // `num` is uint8 before version 14, uint16 from 14 (readUniformNum).
            if (VERSION < 14) {
                out[p++] = (byte) u.num();
            } else {
                p = u16(out, p, u.num());
            }
            p = u16(out, p, u.regIndex());
            p = u16(out, p, u.regCount());
            p = u16(out, p, (u.texComponent() & 0xff) | ((u.texDimension() & 0xff) << 8));
            p = u16(out, p, 0); // texFormat
        }

        p = u32(out, p, payload.length);
        System.arraycopy(payload, 0, out, p, payload.length);
        p += payload.length;
        out[p] = 0; // NUL terminator

        return out;
    }

    /**
     * {@code BX_MAKEFOURCC(type, 'S', 'H', version)}, i.e. the first character
     * lands in the *low* byte and the version in the high byte — the opposite of
     * the visually obvious ordering, and validated by bgfx's own check
     * {@code isShaderBin}, which tests {@code magic & 0x00ffff00 == 'SH'} and
     * {@code magic & 0x000000ff == type}.
     */
    static int magic(boolean vertex) {
        return ((vertex ? 'V' : 'F')) | ('S' << 8) | ('H' << 16) | (VERSION << 24);
    }

    private static int u32(byte[] b, int p, int v) {
        b[p]     = (byte) (v & 0xff);
        b[p + 1] = (byte) ((v >>> 8) & 0xff);
        b[p + 2] = (byte) ((v >>> 16) & 0xff);
        b[p + 3] = (byte) ((v >>> 24) & 0xff);
        return p + 4;
    }

    private static int u16(byte[] b, int p, int v) {
        b[p]     = (byte) (v & 0xff);
        b[p + 1] = (byte) ((v >>> 8) & 0xff);
        return p + 2;
    }

    /**
     * FNV-1a over the given names. bgfx compares these hashes between stages to
     * confirm varyings line up; the algorithm only has to be self-consistent,
     * because nothing else reads them for a program built this way.
     */
    public static int hash(String... parts) {
        int h = 0x811c9dc5;
        for (String s : parts) {
            for (int i = 0; i < s.length(); i++) {
                h ^= s.charAt(i);
                h *= 0x01000193;
            }
            h ^= '|';
            h *= 0x01000193;
        }
        return h;
    }
}
