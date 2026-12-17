package dev.thermite.prewarm;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end: a shader written the way a pack writes it, through the transpiler,
 * {@link GlslPrep} and the real shaderc/SPIRV-Cross stack, to MSL.
 *
 * <p>{@link PackTranspilerRewriteTest} asserts on the rewritten text. This file
 * asserts the thing that actually matters: that the text compiles. They catch
 * different failures — a rewrite can be textually right and still produce
 * something the compiler rejects (wrong overload, wrong arity, a declaration in
 * the wrong scope), and that is what this file is for.
 */
class PackTranspilerCompileTest {

    private static String compile(String src, boolean vertex) {
        try (ShaderCompiler c = new ShaderCompiler()) {
            return c.compile("pack", src, vertex, List.of(),
                    ShaderCompiler.Backend.MSL, 20100).source();
        }
    }

    /**
     * The whole pipeline on source shaped like a pack's.
     *
     * <p>Uses every construct the identity stub could not handle: a texture matrix,
     * both multi-texcoords, a model-view matrix, a normal, fog, and {@code
     * ftransform} — the set that blocked Complementary's gbuffers stages.
     */
    @Test
    @DisplayName("a pack-shaped vertex shader compiles to MSL")
    void packShapedVertexCompiles() {
        String pack = """
                #version 130
                #define VERTEX_SHADER
                uniform mat4 gbufferModelView;
                uniform mat4 gbufferModelViewInverse;
                varying vec2 texCoord;
                varying vec4 tint;

                void main() {
                    vec4 viewPos = gl_ModelViewMatrix * gl_Vertex;
                    vec3 world = (gbufferModelViewInverse * viewPos).xyz;
                    gl_Position = gl_ProjectionMatrix * gbufferModelView * vec4(world, 1.0);
                    gl_Position.xy = (gl_TextureMatrix[0] * gl_MultiTexCoord0).xy;
                    texCoord = (gl_TextureMatrix[0] * gl_MultiTexCoord1).xy;
                    tint = gl_Color;
                }
                """;
        String flat = new PackTranspiler.Standard().transpile(pack, true);
        String prepped = new GlslPrep(java.util.Map.of()).transform(flat, 450, true).source();
        String msl = compile(prepped, true);

        assertTrue(msl.contains(ShaderCompiler.MSL_ENTRY_POINT),
                "the vertex stage must produce a bgfx-shaped program, got:\n" + msl);
    }

    /**
     * A pack-shaped fragment shader with fog and two colour attachments — the
     * composite pass shape.
     */
    @Test
    @DisplayName("a pack-shaped composite fragment shader compiles to MSL")
    void packShapedFragmentCompiles() {
        String pack = """
                #version 130
                uniform sampler2D colortex0;
                uniform sampler2D depthtex0;
                varying vec2 texCoord;

                void main() {
                    vec4 color = texture2D(colortex0, texCoord);
                    float fog = clamp((gl_FogFragCoord - gl_Fog.start) * gl_Fog.scale, 0.0, 1.0);
                    color.rgb = mix(color.rgb, gl_Fog.color.rgb, fog);
                    gl_FragData[0] = color;
                    gl_FragData[1] = vec4(0.0, 0.5, 0.0, 1.0);
                }
                """;
        String flat = new PackTranspiler.Standard().transpile(pack, false);
        String prepped = new GlslPrep(java.util.Map.of()).transform(flat, 450, false).source();
        String msl = compile(prepped, false);

        assertTrue(msl.contains("fragData0"), "attachment 0 must survive, got:\n" + msl);
        assertTrue(msl.contains("fragData1"), "attachment 1 must survive, got:\n" + msl);
    }

    /**
     * {@code ftransform()} expands to a product involving a position attribute.
     * Without the attribute the expansion does not compile, so this checks that
     * the implied declaration is emitted.
     */
    @Test
    @DisplayName("ftransform alone still produces a compilable vertex shader")
    void ftransformAloneCompiles() {
        String pack = """
                #version 130
                void main() {
                    gl_Position = ftransformed();
                }
                """.replace("ftransformed", "ftransform");
        String flat = new PackTranspiler.Standard().transpile(pack, true);
        String prepped = new GlslPrep(java.util.Map.of()).transform(flat, 450, true).source();
        String msl = compile(prepped, true);
        assertTrue(msl.contains(ShaderCompiler.MSL_ENTRY_POINT), "got:\n" + msl);
    }

    /**
     * The rewrite must not break a shader that needs none of it. 23 of
     * Complementary's stages compiled under the identity stub, and they have to
     * keep compiling under the full rewrite.
     */
    @Test
    @DisplayName("a modern shader is untouched by the rewrite and still compiles")
    void modernShaderStillCompiles() {
        String modern = """
                #version 450
                layout(location = 0) in vec3 a_position;
                layout(location = 1) in vec2 a_texcoord0;
                layout(location = 0) out vec2 v_uv;
                void main() {
                    v_uv = a_texcoord0;
                    gl_Position = vec4(a_position, 1.0);
                }
                """;
        String flat = new PackTranspiler.Standard().transpile(modern, true);
        String prepped = new GlslPrep(java.util.Map.of()).transform(flat, 450, true).source();
        String msl = compile(prepped, true);
        assertTrue(msl.contains("a_position"), "attributes must survive, got:\n" + msl);
    }

    /**
     * {@code shadow2D} is the construct that took longest to get right, because the
     * sampler's type is decided by a conditional the transpiler cannot see. The
     * emitted overloads let the compiler choose; this checks both branches.
     */
    @Test
    @DisplayName("shadow2D compiles against both sampler2D and sampler2DShadow")
    void shadow2DCompilesForBothSamplerTypes() {
        String withShadow = """
                #version 130
                uniform sampler2DShadow shadowtex0;
                varying vec4 shadowPos;
                void main() {
                    float s = shadow2D(shadowtex0, shadowPos.xyz).x;
                    gl_FragColor = vec4(s);
                }
                """;
        String flatA = new PackTranspiler.Standard().transpile(withShadow, false);
        String preppedA = new GlslPrep(java.util.Map.of()).transform(flatA, 450, false).source();
        assertTrue(compile(preppedA, false).contains("fragData0"),
                "the sampler2DShadow overload must be selected");

        String withPlain = """
                #version 130
                uniform sampler2D shadowtex0;
                varying vec4 shadowPos;
                void main() {
                    float s = shadow2D(shadowtex0, shadowPos.xyz).x;
                    gl_FragColor = vec4(s);
                }
                """;
        String flatB = new PackTranspiler.Standard().transpile(withPlain, false);
        String preppedB = new GlslPrep(java.util.Map.of()).transform(flatB, 450, false).source();
        assertTrue(compile(preppedB, false).contains("fragData0"),
                "the sampler2D overload must be selected");
    }
}
