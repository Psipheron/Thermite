package dev.thermite.client.bgfx.present;

/**
 * Vertex-buffered UI shader: position + colour, no textures.
 *
 * <p>Textures are unusable for now — a fragment stage that declares
 * {@code [[sampler(n)]]} and has a matching sampler entry in the chunk's uniform
 * table makes bgfx fail to build the Metal function. Variants without the
 * sampler attribute, or without the uniform entry, compile fine, so the fault is
 * in bgfx's reflection of sampler bindings, not in the MSL or the chunk.
 *
 * <p>Everything below therefore uses flat vertex colours. That is enough for a
 * login screen: background, panel, buttons and rules are all rectangles.
 *
 * <p>Attribute names must be bgfx's, not arbitrary: the backend maps
 * {@code a_position} and {@code a_color0} to its attribute table by name.
 */
public final class UiShader {
    private UiShader() {}

    /**
     * Screen-space vertices, fed straight through.
     *
     * <p>Positions arrive already in normalized device coordinates, so the vertex
     * stage does no maths. That keeps the first working shader trivial to reason
     * about: if the image is wrong, it is the data.
     */
    public static final String VERTEX_MSL = """
            #include <metal_stdlib>
            using namespace metal;
            struct UiIn {
                float3 a_position [[attribute(0)]];
                float4 a_color0   [[attribute(1)]];
            };
            struct UiOut {
                float4 position [[position]];
                float4 color;
            };
            vertex UiOut xlatMtlMain(UiIn in [[stage_in]])
            {
                UiOut o;
                o.position = float4(in.a_position.xy, 0.0, 1.0);
                o.color = in.a_color0;
                return o;
            }
            """;

    public static final String FRAGMENT_MSL = """
            #include <metal_stdlib>
            using namespace metal;
            struct UiOut {
                float4 position [[position]];
                float4 color;
            };
            fragment float4 xlatMtlMain(UiOut in [[stage_in]])
            {
                return in.color;
            }
            """;
}
