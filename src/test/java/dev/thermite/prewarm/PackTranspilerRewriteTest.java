package dev.thermite.prewarm;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The compatibility-profile rewrites in {@link PackTranspiler.Standard}.
 *
 * <p>Each test states one rewrite and the failure it prevents. They assert on the
 * <em>rewritten source</em> rather than on a compile, because the rewrite is the
 * part under test; {@link PackTranspilerCompileTest} then checks that the result
 * actually compiles.
 */
class PackTranspilerRewriteTest {

    private static String rewrite(String src, boolean vertex) {
        return new PackTranspiler.Standard().transpile(src, vertex);
    }

    /**
     * {@code gl_TextureMatrix} is an array of {@code mat4} that OptiFine animates
     * to scroll texture coordinates. It is used 31 times in Complementary, always
     * as {@code gl_TextureMatrix[N] * gl_MultiTexCoordN}.
     *
     * <p>It cannot simply be declared — glslang rejects any identifier beginning
     * {@code gl_} with "identifiers starting with gl_ are reserved" — so it has to
     * be renamed to a real uniform, and that uniform has to be bound.
     */
    @Test
    @DisplayName("gl_TextureMatrix[i] becomes a declared u_textureMatrix uniform")
    void textureMatrixBecomesUniform() {
        String out = rewrite("""
                #version 130
                void main() {
                    vec2 uv = (gl_TextureMatrix[0] * gl_MultiTexCoord0).xy;
                }
                """, true);

        assertFalse(out.contains("gl_TextureMatrix"),
                "no gl_-prefixed identifier may survive; glslang reserves the prefix");
        assertTrue(out.contains("u_textureMatrix[0]"),
                "the array must be replaced by a uniform the runtime can bind, got:\n" + out);
        assertTrue(out.contains("uniform mat4 u_textureMatrix["),
                "the uniform needs a declaration, once, at file scope");
    }

    @Test
    @DisplayName("only the indices actually used are sized, and the declaration is emitted once")
    void textureMatrixDeclarationIsSingleAndSized() {
        String out = rewrite("""
                #version 130
                void main() {
                    vec2 a = (gl_TextureMatrix[0] * vec4(0.0)).xy;
                    vec2 b = (gl_TextureMatrix[1] * vec4(0.0)).xy;
                    vec2 c = (gl_TextureMatrix[1] * vec4(0.0)).xy;
                }
                """, true);

        assertEquals(1, countOf(out, "uniform mat4 u_textureMatrix["),
                "declaring it twice is a redefinition error, got:\n" + out);
        assertTrue(out.contains("uniform mat4 u_textureMatrix[2]"),
                "an index-1 use needs at least two slots, got:\n" + out);
    }

    /**
     * {@code gl_MultiTexCoordN} is a {@code vec4} vertex attribute. Unlike the
     * matrices these are per-vertex data, so they become {@code in} declarations —
     * and being vertex inputs, their location must be left to bgfx's vertex
     * layout rather than assigned by name hash.
     */
    @Test
    @DisplayName("gl_MultiTexCoordN becomes a vertex attribute input")
    void multiTexCoordBecomesAttribute() {
        String out = rewrite("""
                #version 130
                void main() {
                    vec4 a = gl_MultiTexCoord0;
                    vec4 b = gl_MultiTexCoord1;
                }
                """, true);

        assertFalse(out.contains("gl_MultiTexCoord"), "got:\n" + out);
        assertTrue(out.contains("in vec2 a_texcoord0"), "got:\n" + out);
        assertTrue(out.contains("in ivec2 a_texcoord2"), "got:\n" + out);
        // Widened at the use site, because GLSL will not promote mat4 * vec2 and
        // the pack multiplies by a texture matrix.
        assertTrue(out.contains("vec4(a_texcoord0, 0.0, 1.0)"), "got:\n" + out);
    }

    /**
     * The declared width has to equal the width of the stream bgfx binds to that
     * name. bgfx takes the Metal vertex format from the pipeline's VertexFormat,
     * not from the shader, and Metal refuses to read a float2 stream into a float4
     * input — "cannot be read using MTLAttributeFormatFloat2". Vanilla's terrain
     * layout supplies float2 at a_texcoord0 and int2 at a_texcoord2.
     *
     * <p>This is the difference between a program that builds and one that does
     * not, so it is asserted on the declaration rather than on a use site.
     */
    @Test
    @DisplayName("attribute widths match the stream vanilla actually supplies")
    void attributeWidthsMatchStream() {
        String out = rewrite("""
                #version 130
                void main() {
                    vec4 p = gl_Vertex;
                    vec4 c = gl_Color;
                    vec3 n = gl_Normal;
                    vec4 t0 = gl_MultiTexCoord0;
                    vec4 t1 = gl_MultiTexCoord1;
                }
                """, true);

        // Vanilla terrain: float3 a_position, float4 a_color0, float2 a_texcoord0,
        // int2 a_texcoord2. gl_Normal is not in that layout at all.
        assertTrue(out.contains("in vec3 a_position"), "got:\n" + out);
        assertTrue(out.contains("in vec4 a_color0"), "got:\n" + out);
        assertTrue(out.contains("in vec2 a_texcoord0"), "got:\n" + out);
        assertTrue(out.contains("in ivec2 a_texcoord2"), "got:\n" + out);
    }

    /**
     * An integer varying cannot be interpolated, so glslang rejects a bare
     * {@code in ivec2} in a fragment stage with "must be qualified as flat in".
     * A vertex-stage *input* cannot carry an interpolation qualifier at all, so
     * the qualifier is only legal on one side.
     */
    @Test
    @DisplayName("the lightmap attribute is flat in fragment, bare in vertex")
    void lightmapAttributeIsFlatOnlyInFragment() {
        String vs = rewrite("#version 130\nvoid main() { vec4 t = gl_MultiTexCoord1; }", true);
        assertTrue(vs.contains("in ivec2 a_texcoord2"), "got:\n" + vs);
        assertFalse(vs.contains("flat in ivec2"), "vertex inputs cannot be flat, got:\n" + vs);

        String fs = rewrite("#version 130\nvoid main() { vec4 t = gl_MultiTexCoord1; }", false);
        assertTrue(fs.contains("flat in ivec2 a_texcoord2"), "got:\n" + fs);
    }

    /**
     * A pack writes {@code #version 130}, which shaderc rejects for SPIR-V
     * ("require version 330 or higher"). {@code GlslPrep} writes the version line,
     * and {@code PackSource} drops every one it finds, so by contract the
     * transpiler never sees one.
     *
     * <p>It must still not emit one, and a survivor must not be passed through:
     * {@code GlslPrep} prepends {@code #version 450}, so a second one lands
     * mid-file, where glslang reports it as a bare syntax error hundreds of lines
     * from the cause.
     */
    @Test
    @DisplayName("no #version is emitted; the prep stage owns it")
    void noVersionDirectiveIsEmitted() {
        String out = rewrite("#version 130\nvoid main() { }\n", true);
        assertEquals(0, countOf(out, "#version"),
                "GlslPrep writes the single version line; a second is a syntax error, got:\n" + out);
    }

    /** The same, with real decls in play so the output is not trivially empty. */
    @Test
    @DisplayName("a stray #version is dropped even when other rewrites run")
    void strayVersionIsDroppedAlongsideOtherDeclarations() {
        String out = rewrite("""
                #version 130
                void main() { gl_Position = gl_ModelViewProjectionMatrix * gl_Vertex; }
                """, true);
        assertEquals(0, countOf(out, "#version"), "got:\n" + out);
        assertTrue(out.contains("uniform mat4 u_modelViewProjection;"),
                "the rewrite must still have happened, got:\n" + out);
    }

    /**
     * A pack opens with an ASCII-art banner inside a multi-line comment. Inserting
     * declarations after the first {@code /*} line puts them <em>inside</em> the
     * comment, where they are invisible to the compiler and every reference to them
     * is an undeclared identifier. That is a real bug this caught once already.
     */
    @Test
    @DisplayName("declarations are inserted outside a leading block comment")
    void declarationsAvoidLeadingComment() {
        String out = rewrite("""
                /*-------------
                  | art |
                  -----------*/
                void main() { vec2 uv = (gl_TextureMatrix[0] * vec4(0.0)).xy; }
                """, true);

        int declAt = out.indexOf("uniform mat4 u_textureMatrix");
        int commentEnd = out.indexOf("*/");
        assertTrue(declAt > commentEnd,
                "the declaration must come after the banner comment closes, got:\n" + out);
    }

    /**
     * {@code gl_Fog} is a struct of four members plus the {@code gl_FogFragCoord}
     * varying. Complementary only uses {@code .start} and {@code .scale}, but the
     * whole struct has to exist because a shader may use any member.
     */
    @Test
    @DisplayName("gl_Fog.X becomes a float uniform member")
    void fogStructBecomesUniforms() {
        String out = rewrite("""
                #version 130
                void main() {
                    float f = clamp((gl_FogFragCoord - gl_Fog.start) * gl_Fog.scale, 0.0, 1.0);
                    vec4 c = gl_Fog.color;
                }
                """, false);

        assertFalse(out.contains("gl_Fog."), "got:\n" + out);
        assertFalse(out.contains("gl_FogFragCoord"), "got:\n" + out);
        assertTrue(out.contains("u_fogStart"), "got:\n" + out);
        assertTrue(out.contains("u_fogScale"), "got:\n" + out);
        assertTrue(out.contains("u_fogColor"), "got:\n" + out);
        assertTrue(out.contains("u_fogFragCoord"), "got:\n" + out);
    }

    /**
     * {@code ftransform()} is {@code gl_ModelViewProjectionMatrix * gl_Vertex}.
     * Complementary wraps it in inverse shadow matrices, so it must remain an
     * expression of the same shape rather than being folded away.
     */
    @Test
    @DisplayName("ftransform() expands to a projection-times-vertex product")
    void ftransformExpands() {
        String out = rewrite("""
                #version 130
                void main() { gl_Position = ftransform(); }
                """, true);

        assertFalse(out.contains("ftransform"), "got:\n" + out);
        assertTrue(out.contains("u_modelViewProjection"),
                "ftransform is modelViewProjection * gl_Vertex, got:\n" + out);
    }

    /**
     * {@code attribute} is the pre-1.30 spelling of a vertex input and was removed
     * from the core profile. A pack declares its own attributes this way.
     */
    @Test
    @DisplayName("legacy `attribute` declarations become `in`")
    void attributeBecomesIn() {
        String out = rewrite("""
                #version 130
                attribute vec4 mc_Entity;
                void main() { vec4 e = mc_Entity; }
                """, true);

        assertFalse(out.contains("attribute "), "got:\n" + out);
        assertTrue(out.contains("in vec4 mc_Entity"), "got:\n" + out);
    }

    /** {@code varying} likewise, and its direction depends on the stage. */
    @Test
    @DisplayName("legacy `varying` becomes `out` in vertex, `in` in fragment")
    void varyingBecomesDirectional() {
        String vs = rewrite("#version 130\nvarying vec2 uv;\nvoid main(){ uv = vec2(0.0); }", true);
        assertTrue(vs.contains("out vec2 uv"), "vertex varyings are outputs, got:\n" + vs);

        String fs = rewrite("#version 130\nvarying vec2 uv;\nvoid main(){ vec2 x = uv; }", false);
        assertTrue(fs.contains("in vec2 uv"), "fragment varyings are inputs, got:\n" + fs);
    }

    /**
     * A shader that uses none of these must come through unchanged apart from the
     * texture renames. This is the guard against a rewrite that is too eager —
     * 23 of Complementary's stages already compile, and they must keep compiling.
     */
    @Test
    @DisplayName("a shader using no legacy construct is otherwise untouched")
    void noLegacyConstructsIsNoOp() {
        String src = """
                layout(location = 0) in vec3 a_position;
                layout(location = 1) in vec2 a_texcoord0;
                layout(location = 0) out vec2 v_uv;
                uniform sampler2D tex;
                void main() {
                    v_uv = a_texcoord0;
                    gl_Position = vec4(a_position, 1.0) * texture(tex, a_texcoord0);
                }
                """;
        String out = rewrite(src, true);
        assertEquals(src.strip(), out.strip(),
                "source with no legacy constructs must be byte-identical after rewrite");
    }

    private static int countOf(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) n++;
        return n;
    }
}
