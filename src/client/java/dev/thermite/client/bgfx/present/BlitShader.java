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
            #include <metal_stdlib>
            using namespace metal;
            struct BlitOut { float4 position [[position]]; float2 uv; };
            vertex BlitOut xlatMtlMain(uint v [[vertex_id]])
            {
                BlitOut o;
                float2 p = float2(float((v << 1) & 2), float(v & 2));
                // V is flipped. Metal's texture row 0 is the TOP of an image, and a
                // render target written without the clip-Y negation (which is how
                // the pack's gbuffer pass writes colortex0 — see
                // BgfxRenderPass.flippedTarget) stores the screen's top row there.
                // Vertex 0 lands at clip (-1,-1), the bottom of the viewport, so an
                // unflipped uv of (0,0) would sample the image's top row at the
                // screen's bottom: upside down. Sampling 1-v puts row 0 back at the
                // top of the window.
                o.uv = float2(p.x, 1.0 - p.y);
                o.position = float4(p * 2.0 - 1.0, 0.0, 1.0);
                return o;
            }
            """;

    /**
     * Procedural test pattern — no texture, no uniforms.
     *
     * <p>Texture sampling is currently unusable: a fragment shader that declares
     * and samples a texture, with a matching sampler entry in the chunk's uniform
     * table, makes bgfx fail to build the Metal function ("Failed to create
     * Fragment shader"). The same MSL compiles under {@code xcrun} and loads
     * under {@code newLibraryWithSource}, so this is bgfx's reflection path, not
     * Metal. Dropping the sampler from the uniform table makes it compile again,
     * which points at how bgfx maps texture stages.
     *
     * <p>Until that is resolved, the pattern is computed here. Ramp plus a
     * quadrant tint makes UV orientation checkable by eye.
     */
    /** Variant selector for bisecting bgfx's shader parse. */
    static final String VARIANT = System.getProperty("thermite.fragVariant", "full");

    public static final String FRAGMENT_MSL = switch (VARIANT) {
        // No stage_in, texture + sampler only.
        case "texonly" -> """
            #include <metal_stdlib>
            using namespace metal;
            fragment float4 xlatMtlMain(texture2d<float> s_texColor [[texture(0)]],
                                        sampler _mtlsmp_s_texColor [[sampler(0)]])
            { return s_texColor.sample(_mtlsmp_s_texColor, float2(0.5)); }
            """;
        // stage_in + texture, sampler constructed inline (no sampler attribute).
        case "nosamplerattr" -> """
            #include <metal_stdlib>
            using namespace metal;
            struct BlitIn { float4 position [[position]]; float2 uv; };
            fragment float4 xlatMtlMain(BlitIn in [[stage_in]],
                                        texture2d<float> s_texColor [[texture(0)]])
            { return s_texColor.sample(sampler(), in.uv); }
            """;
        // stage_in only, no texture at all.
        case "notex" -> """
            #include <metal_stdlib>
            using namespace metal;
            struct BlitIn { float4 position [[position]]; float2 uv; };
            fragment float4 xlatMtlMain(BlitIn in [[stage_in]])
            { return float4(in.uv, 0.5, 1.0); }
            """;
        default -> """
            #include <metal_stdlib>
            using namespace metal;
            struct BlitIn { float4 position [[position]]; float2 uv; };
            fragment float4 xlatMtlMain(BlitIn in [[stage_in]],
                                        texture2d<float> s_texColor [[texture(0)]],
                                        sampler _mtlsmp_s_texColor [[sampler(0)]])
            {
                float4 c = s_texColor.sample(_mtlsmp_s_texColor, in.uv);
                // Alpha forced opaque. The source is the pack's colortex0, and a
                // pack is free to write any alpha there (Complementary uses it as
                // a mask in some stages). The swapchain is an RGBA CAMetalLayer
                // that macOS composites, so an alpha of 0 in the world image
                // presents as a black window regardless of the colour channels.
                return float4(c.rgb, 1.0);
            }
            """;
    };
}
