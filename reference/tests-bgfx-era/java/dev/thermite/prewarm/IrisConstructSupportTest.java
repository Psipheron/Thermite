package dev.thermite.prewarm;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the pipeline does today with Iris / OptiFine shaderpack source.
 *
 * <p>Every test here documents a construct that {@link GlslPrep} does
 * <em>not</em> handle, and asserts that the failure is a loud
 * {@link IllegalStateException} carrying the compiler's diagnostic rather than a
 * silently-wrong artifact. That is the actual current guarantee: a shaderpack
 * does not work, but it does not fail mysteriously either.
 *
 * <p>Framed this way the file has a second use. When a construct starts being
 * supported, the corresponding test here flips from "throws" to "compiles", which
 * is a precise signal of progress rather than a vague one. The tests are named
 * after the construct, not after the current behaviour, so that flip reads
 * correctly either way.
 *
 * <p>Measured, not assumed: each case was run through the real shaderc/SPIRV-Cross
 * stack before being written down, and the assertion is on the diagnostic the
 * compiler actually emits.
 */
class IrisConstructSupportTest {

    /** Runs {@link GlslPrep} then the compiler, as {@code Prewarm} does. */
    private static String prepAndCompile(String source, boolean vertex) {
        String prepped = new GlslPrep(Map.of()).transform(source, 450, vertex).source();
        try (ShaderCompiler c = new ShaderCompiler()) {
            return c.compile("iris", prepped, vertex, List.of(),
                    ShaderCompiler.Backend.MSL, 20100).source();
        }
    }

    /** The diagnostic from a failed prep-and-compile, for assertion messages. */
    private static String failureOf(String source, boolean vertex) {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> prepAndCompile(source, vertex));
        return e.getMessage();
    }

    /**
     * The floor, and what {@link GlslPrep} does about it. shaderc refuses to
     * compile anything below {@code #version 330} when targeting SPIR-V for
     * OpenGL ("Desktop shaders for OpenGL SPIR-V require version 330 or
     * higher"), which {@link ShaderCompilerTest#versionsBelow330AreRejected}
     * pins. Every widely used shaderpack is written against 1.20-era GLSL — the
     * Iris example pack uses {@code #version 120} throughout.
     *
     * <p>{@code GlslPrep} sidesteps the floor by rewriting the version line to
     * the one the caller requests, so the <em>version</em> is not the problem.
     * What fails is the 1.20-era <em>syntax</em> that came with it, which the
     * tests below cover one construct at a time. This test exists to make that
     * distinction explicit: it would be easy to conclude "version 120 is
     * unsupported" and stop, when in fact only the syntax needs work.
     */
    @Test
    @DisplayName("version 120: rewritten by GlslPrep, so modern syntax compiles")
    void version120IsRewrittenNotRejected() {
        String prepped = new GlslPrep(Map.of())
                .transform("#version 120\nvoid main() { }", 450, true).source();

        assertTrue(prepped.startsWith("#version 450"),
                "GlslPrep replaces the version line; shaderc will not accept 120");

        String msl = prepAndCompile("#version 120\nvoid main() { }", true);
        assertTrue(msl.contains("xlatMtlMain"),
                "with the version rewritten, a shader using only modern syntax compiles");
    }

    /**
     * {@code attribute} is removed in core profiles from 420 and unsupported
     * below 330, so there is no version at which it both compiles and reaches
     * SPIR-V.
     */
    @Test
    @DisplayName("legacy `attribute` declaration: rejected")
    void legacyAttributeIsRejected() {
        String msg = failureOf("""
                #version 330
                attribute vec4 Position;
                void main() { gl_Position = Position; }
                """, true);
        assertTrue(msg.contains("attribute"),
                "the diagnostic should name the offending keyword; got: " + msg);
    }

    /**
     * Same for {@code varying}, which becomes {@code in}/{@code out} at 1.30.
     */
    @Test
    @DisplayName("legacy `varying` declaration: rejected")
    void legacyVaryingIsRejected() {
        String msg = failureOf("""
                #version 330
                varying vec4 color;
                void main() { color = vec4(1.0); }
                """, true);
        assertTrue(msg.contains("varying"),
                "the diagnostic should name the offending keyword; got: " + msg);
    }

    /**
     * The fixed-function built-ins are the bulk of what a shaderpack uses.
     * {@code gl_Vertex}, {@code gl_Color}, {@code gl_MultiTexCoord0},
     * {@code gl_ModelViewMatrix}, {@code gl_ProjectionMatrix},
     * {@code gl_Normal}, {@code gl_TextureMatrix} and {@code gl_Fog} are all
     * compatibility-profile only and are undeclared in core.
     *
     * <p>They cannot be restored by asking for the compatibility profile either:
     * shaderc rejects it outright for SPIR-V, which
     * {@link ShaderCompilerTest#compatibilityProfileIsRejected} pins. So each one
     * has to be rewritten into an explicit declaration and a uniform binding
     * before it will compile.
     */
    @Test
    @DisplayName("gl_Vertex: undeclared in core, needs rewriting")
    void glVertexIsUndeclared() {
        String msg = failureOf("""
                #version 330
                void main() { gl_Position = gl_Vertex; }
                """, true);
        assertTrue(msg.contains("gl_Vertex"),
                "the builtin should be named in the error; got: " + msg);
    }

    @Test
    @DisplayName("gl_Color: undeclared in core, needs rewriting")
    void glColorIsUndeclared() {
        String msg = failureOf("""
                #version 330
                out vec4 c;
                void main() { c = gl_Color; }
                """, true);
        assertTrue(msg.contains("gl_Color"), "got: " + msg);
    }

    @Test
    @DisplayName("gl_MultiTexCoord0: undeclared in core, needs rewriting")
    void glMultiTexCoordIsUndeclared() {
        String msg = failureOf("""
                #version 330
                out vec2 uv;
                void main() { uv = gl_MultiTexCoord0.xy; }
                """, true);
        assertTrue(msg.contains("gl_MultiTexCoord0"), "got: " + msg);
    }

    @Test
    @DisplayName("gl_ModelViewMatrix: undeclared in core, needs rewriting")
    void glModelViewMatrixIsUndeclared() {
        String msg = failureOf("""
                #version 330
                layout(location = 0) in vec4 pos;
                void main() { gl_Position = gl_ModelViewMatrix * pos; }
                """, true);
        assertTrue(msg.contains("gl_ModelViewMatrix"), "got: " + msg);
    }

    /**
     * {@code gl_TextureMatrix} is a array of mat4 used to animate texture
     * coordinates — the Iris example pack's cloud and sky shaders use
     * {@code gl_TextureMatrix[0..1]}. Nothing in the pipeline knows about it.
     */
    @Test
    @DisplayName("gl_TextureMatrix: undeclared in core, needs rewriting")
    void glTextureMatrixIsUndeclared() {
        String msg = failureOf("""
                #version 330
                out vec2 uv;
                void main() { uv = (gl_TextureMatrix[0] * vec4(0.0, 0.0, 0.0, 1.0)).xy; }
                """, true);
        assertTrue(msg.contains("gl_TextureMatrix"), "got: " + msg);
    }

    /**
     * {@code gl_Fog} is a struct of four members ({@code color}, {@code density},
     * {@code start}, {@code scale}) plus the {@code gl_FogFragCoord} varying.
     * There is no equivalent in vanilla's modern shaders — fog is computed from
     * importable GLSL functions instead — so this is pure OptiFine-era surface.
     */
    @Test
    @DisplayName("gl_Fog struct: undeclared in core, needs rewriting")
    void glFogStructIsUndeclared() {
        String msg = failureOf("""
                #version 330
                out vec4 c;
                void main() { c = gl_Fog.color * gl_Fog.density; }
                """, false);
        assertTrue(msg.contains("gl_Fog"), "got: " + msg);
    }

    @Test
    @DisplayName("gl_FogFragCoord: undeclared in core, needs rewriting")
    void glFogFragCoordIsUndeclared() {
        String msg = failureOf("""
                #version 330
                out vec4 c;
                void main() { c = vec4(gl_FogFragCoord); }
                """, false);
        assertTrue(msg.contains("gl_FogFragCoord"), "got: " + msg);
    }

    /**
     * {@code gl_FragData} is removed at 1.30 in favour of numbered outputs. A
     * shader writing {@code gl_FragData[0]} needs that rewritten to a declared
     * {@code out}, and {@code DRAWBUFFERS:0} (which is OptiFine metadata, never
     * compiled) needs to drive which outputs exist.
     */
    @Test
    @DisplayName("gl_FragData: removed at 1.30, needs rewriting to numbered outputs")
    void glFragDataIsUndeclared() {
        String msg = failureOf("""
                #version 330
                void main() { gl_FragData[0] = vec4(1.0); }
                """, false);
        assertTrue(msg.contains("gl_FragData"), "got: " + msg);
    }

    /**
     * {@code texture2D} was renamed to {@code texture} at 1.30. Unlike the
     * built-ins above this is a straightforward rename, but it still has to be
     * done — a shaderpack uses {@code texture2D} almost everywhere.
     */
    @Test
    @DisplayName("texture2D(): removed at 1.30, needs renaming to texture()")
    void texture2DIsRemoved() {
        String msg = failureOf("""
                #version 330
                uniform sampler2D lightmap;
                out vec4 c;
                void main() { c = texture2D(lightmap, vec2(0.5)); }
                """, false);
        assertTrue(msg.contains("texture2D"),
                "the removed function should be named; got: " + msg);
    }

    /**
     * OptiFine's {@code #include "/lib/x.glsl"} is not {@code #moj_import}. Only
     * the latter is resolved, so an include is passed through to the compiler
     * verbatim and produces a preprocessor error. The Iris example pack uses
     * exactly this form for its licence-required {@code /lib/iris_required.glsl}.
     */
    @Test
    @DisplayName("#include \"/lib/...\": not resolved (only #moj_import is)")
    void optifineIncludeIsNotResolved() {
        String msg = failureOf("""
                #version 330
                #include "/lib/missing.glsl"
                void main() { }
                """, true);
        assertTrue(msg.contains("#include") || msg.contains("include"),
                "an unresolved include must fail; silently passing it through would "
                        + "only move the error. got: " + msg);
    }

    /**
     * The inverse of the above: the constructs vanilla actually ships must keep
     * working. This is the guard rail for the work — an Iris rewrite that breaks
     * {@code #moj_import} would regress every one of the 495 artifacts in
     * {@code build/prewarm/msl} to fix a pack nobody loads yet.
     */
    @Test
    @DisplayName("vanilla #moj_import form still compiles")
    void vanillaImportFormStillCompiles() {
        String include = "#version 330\nfloat imported_helper(float x) { return x * 2.0; }\n";
        String source = """
                #version 330
                #moj_import <minecraft:helper.glsl>
                layout(location = 0) in vec3 a_position;
                void main() { gl_Position = vec4(a_position * imported_helper(1.0), 1.0); }
                """;

        // The map is keyed on the resolved path, which drops the namespace: the
        // IMPORT pattern captures `helper.glsl`, not `minecraft:helper.glsl`.
        String prepped = new GlslPrep(Map.of("helper.glsl", include))
                .transform(source, 450, true).source();
        try (ShaderCompiler c = new ShaderCompiler()) {
            String msl = c.compile("vanilla", prepped, true, List.of(),
                    ShaderCompiler.Backend.MSL, 20100).source();
            assertTrue(msl.contains("xlatMtlMain"),
                    "the vanilla path must keep producing a bgfx-shaped program");
        }
    }
}
