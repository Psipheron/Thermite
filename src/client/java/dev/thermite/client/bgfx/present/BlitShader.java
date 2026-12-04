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
 * <p>SPIRV-Cross emits {@code [[buffer(0)..n]]} for uniform blocks, which collides
 * with bgfx's vertex-buffer slots at {@code [[buffer(numStreams+1)]]}. This shader
 * therefore takes no uniform block at all, sidestepping the collision for the one
 * program that has to work first.
 *
 * <p>The vertex shader emits a full-screen triangle from {@code vertex_id}, so no
 * vertex buffer is needed either.
 */
public final class BlitShader {
    private BlitShader() {}

    public static final String SAMPLER_NAME = "s_texColor";

    /**
     * Full-screen triangle. Vertex ids 0,1,2 map to (0,0), (2,0), (0,2) in the
     * doubled space, i.e. (-1,-1), (3,-1), (-1,3) after the transform, which
     * covers the viewport with no vertex buffer.
     */
    public static final String VERTEX_MSL = """
            #include <metal_stdlib>
            using namespace metal;

            struct BlitOut {
                float4 position [[position]];
                float2 uv;
            };

            vertex BlitOut xlatMtlMain(uint vid [[vertex_id]]) {
                BlitOut out;
                float2 p = float2(float((vid << 1) & 2), float(vid & 2));
                out.uv = p;
                out.position = float4(p * 2.0 - 1.0, 0.0, 1.0);
                // Flip V: Minecraft's target is bottom-up, the swapchain top-down.
                out.uv.y = 1.0 - out.uv.y;
                return out;
            }
            """;

    /**
     * Samples the colour target straight out. Returns magenta if the texture never
     * arrives, which distinguishes "blit ran" from "blit did nothing".
     */
    public static final String FRAGMENT_MSL = """
            #include <metal_stdlib>
            using namespace metal;

            struct BlitIn {
                float4 position [[position]];
                float2 uv;
            };

            fragment float4 xlatMtlMain(BlitIn in [[stage_in]],
                                        texture2d<float> s_texColor [[texture(0)]],
                                        sampler s_texColorSmplr [[sampler(0)]]) {
                return s_texColor.sample(s_texColorSmplr, in.uv);
            }
            """;
}
