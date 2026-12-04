package dev.thermite.client.bgfx.present;

/**
 * The fullscreen blit that presents Minecraft's final render target.
 *
 * <h2>Why this is hand-written MSL</h2>
 *
 * <p>Everything else is meant to come from the prewarm (GLSL -> SPIR-V -> MSL).
 * This pair is deliberately not: it exists to prove the <em>plumbing</em> —
 * shader container -> bgfx program -> texture bind -> draw — with a program whose
 * correct output is obvious. If the screen shows the game, the pipeline works and
 * any later breakage is in the general path.
 *
 * <h2>Binding layout</h2>
 *
 * <p>bgfx's Metal backend has a fixed argument layout, read from
 * {@code renderer_mtl.cpp}:
 *
 * <ul>
 *   <li>{@code buffer(0)} — the uniform block. It is <b>required</b> and must be
 *       named {@code _mtl_u}: the backend compares the reflected argument name
 *       against {@code SHADER_UNIFORM_NAME} ("_mtl_u") and then asserts the type
 *       is a struct. A shader without it fails reflection.</li>
 *   <li>{@code buffer(1)} — instance data.</li>
 *   <li>{@code buffer(numStreams + 1)} — vertex streams, so {@code buffer(2)} with
 *       one stream.</li>
 * </ul>
 *
 * <p>There is no collision between uniforms and vertex streams; the earlier
 * assumption that there was is what produced a shader the backend could not
 * reflect. This shader declares a one-float {@code _mtl_u} to satisfy the
 * contract, even though it uses no uniforms: an unused-but-declared block is
 * legal and costs 16 bytes.
 *
 * <p>The vertex shader still emits a full-screen triangle from {@code vertex_id},
 * so no vertex buffer is needed.
 */
public final class BlitShader {
    private BlitShader() {}

    public static final String SAMPLER_NAME = "s_texColor";

    /**
     * Full-screen triangle. Vertex ids 0,1,2 map to (0,0), (2,0), (0,2) in the
     * doubled space, i.e. (-1,-1), (3,-1), (-1,3) after the transform, which
     * covers the viewport with no vertex buffer.
     */
    /** Padding so the required {@code _mtl_u} block is a non-empty struct. */
    public static final String UNIFORM_BLOCK_NAME = "_mtl_u";

    /**
     * Verbatim from bgfx's own screenshot blit ({@code renderer_mtl.cpp}). Used as
     * a control: it is the one shader pair bgfx is known to compile and reflect
     * against its own Metal pipeline, so if the draw crashes with this too, the
     * fault is in the draw path rather than in our MSL or our chunk header.
     *
     * <p>Note it declares no uniform block and writes {@code half4}.
     */
    /**
     * Full-screen triangle from {@code vertex_id}. Emits UVs so the fragment stage
     * can compute a pattern without sampling anything.
     */
    public static final String VERTEX_MSL = """
            using namespace metal;
            struct BlitOut { float4 position [[position]]; float2 uv; };
            vertex BlitOut xlatMtlMain(uint v [[vertex_id]])
            {
                BlitOut o;
                float2 p = float2(float((v << 1) & 2), float(v & 2));
                o.uv = p;
                o.position = float4(p * 2.0 - 1.0, 0.0, 1.0);
                return o;
            }
            """;

    /**
     * Procedural test pattern — no texture, no uniforms.
     *
     * <p>Deliberate: uploading texture data currently segfaults inside bgfx's
     * Metal layer (see {@code Presenter}), while an empty texture is fine, so
     * sampling a real texture is not yet usable. Computing the image in the
     * fragment stage exercises everything that matters for a first visible frame
     * — program, pipeline state, draw, present — without touching that path.
     *
     * <p>The pattern is a coordinate ramp with quadrant tints, so orientation and
     * UV range are both verifiable by eye: if the image is upside down or the UVs
     * are wrong, the quadrants land in the wrong corners or the ramp runs the
     * wrong way.
     */
    public static final String FRAGMENT_MSL = """
            using namespace metal;
            struct BlitIn { float4 position [[position]]; float2 uv; };
            fragment float4 xlatMtlMain(BlitIn in [[stage_in]])
            {
                float2 uv = in.uv;
                float3 ramp = float3(uv.x, uv.y, 0.5);
                // Bright/dark checker over the ramp makes quadrant errors obvious.
                int2 q = int2(step(0.5, uv));
                float tint = ((q.x ^ q.y) != 0) ? 0.35 : 0.0;
                float3 c = clamp(ramp + tint, 0.0, 1.0);
                return float4(c, 1.0);
            }
            """;
}
