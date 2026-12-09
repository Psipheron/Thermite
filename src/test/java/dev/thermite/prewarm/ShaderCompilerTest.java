package dev.thermite.prewarm;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end {@link ShaderCompiler} behaviour: real GLSL through shaderc into
 * SPIR-V and out through SPIRV-Cross, with the same natives the prewarm tool
 * uses. No mocks — the point of these tests is that the actual toolchain agrees
 * with what the comments in {@link ShaderCompiler} claim about it.
 *
 * <p>They are also a regression net for the rewrite passes in
 * {@code adaptToBgfx}, each of which fixes a failure that was silent at build
 * time and only visible as a missing draw at runtime.
 */
class ShaderCompilerTest {

    private static ShaderCompiler.Output compile(String glsl, boolean vertex,
                                                 ShaderCompiler.Backend backend) {
        try (ShaderCompiler c = new ShaderCompiler()) {
            return c.compile("test", glsl, vertex, List.of(), backend, 20100);
        }
    }

    /**
     * The three things bgfx's Metal backend requires and that SPIRV-Cross does
     * not produce: the entry point name, the uniform block name, and the vertex
     * attribute names. Each failure is silent — bgfx compiles shaders on its own
     * render thread, so a bad one aborts asynchronously or is simply never bound.
     */
    @Test
    void mslOutputIsShapedForBgfx() {
        String vs = """
                #version 450
                layout(location = 0) in vec3 Position;
                layout(std140) uniform McUniforms { mat4 ProjMat; };
                void main() { gl_Position = ProjMat * vec4(Position, 1.0); }
                """;

        String msl = compile(vs, true, ShaderCompiler.Backend.MSL).source();

        assertTrue(msl.contains(ShaderCompiler.MSL_ENTRY_POINT),
                "bgfx looks up `xlatMtlMain` unconditionally; SPIRV-Cross emits `main0`");
        assertTrue(msl.contains("struct " + ShaderCompiler.UNIFORM_BLOCK_NAME),
                "bgfx asserts the buffer(0) argument is a struct named `_mtl_u`");
        assertTrue(msl.contains("constant " + ShaderCompiler.UNIFORM_BLOCK_NAME + "&"),
                "the *parameter* must be renamed too, not just the type: bgfx reflects "
                        + "the argument name, and renaming only the type leaves it called "
                        + "`_20` so no constant buffer is ever bound");
        assertTrue(msl.contains("a_position"),
                "bgfx builds its vertex descriptor from its own attribute names; "
                        + "`Position` is silently dropped and the stream is never bound");
        assertFalse(msl.contains("McUniforms"),
                "the merged block name must be fully replaced");
    }

    /**
     * The attribute rewrite has to cover the body as well as the declaration.
     * Renaming only the declaration produces MSL that does not compile, and the
     * error arrives from bgfx's render thread rather than from this call.
     */
    @Test
    void mslAttributeRenameCoversBodyAndDeclaration() {
        String vs = """
                #version 450
                layout(location = 0) in vec3 Position;
                layout(location = 1) in vec4 Color;
                layout(location = 2) in vec2 UV0;
                void main() {
                    gl_Position = vec4(Position, 1.0) + vec4(UV0, 0.0, 0.0) + Color;
                }
                """;

        String msl = compile(vs, true, ShaderCompiler.Backend.MSL).source();

        assertTrue(msl.contains("a_position [[attribute(0)]]"), "declaration renamed");
        assertTrue(msl.contains("in.a_position"), "body reference renamed");
        assertTrue(msl.contains("a_color0"), "Color must map to a_color0");
        assertTrue(msl.contains("a_texcoord0"), "UV0 must map to a_texcoord0");
        assertFalse(msl.contains("in.Position"),
                "a body reference left unrenamed is a compile error in MSL");
    }

    /**
     * bgfx assigns texture slots per index shared across both stages, but
     * SPIRV-Cross numbers them per stage from 0. Vanilla names its samplers
     * {@code SamplerN} after the unit it binds, so the suffix restores the
     * intended slot. Without it, {@code gui_text} binds the lightmap and the font
     * atlas to slot 0 and text renders as solid blocks.
     */
    @Test
    void samplerBindingFollowsNameSuffix() {
        String fs = """
                #version 450
                layout(binding = 0) uniform sampler2D Sampler2;
                layout(location = 0) out vec4 fragColor;
                void main() { fragColor = texture(Sampler2, vec2(0.5)); }
                """;

        String msl = compile(fs, false, ShaderCompiler.Backend.MSL).source();

        assertTrue(msl.contains("[[texture(2)]]"),
                "Sampler2 must bind to unit 2, not the per-stage index 0, got:\n" + msl);
        assertTrue(msl.contains("[[sampler(2)]]"),
                "the sampler state index must match the texture index");
    }

    /**
     * SPIR-V compilation requires {@code #version 330} or higher. This is not
     * obvious from the shaderc API and it is the constraint that makes every
     * legacy shaderpack source fail before any Iris construct is even reached:
     * {@code #version 120} and {@code #version 150} are rejected outright.
     */
    @Test
    void versionsBelow330AreRejected() {
        String body = "void main() { gl_Position = vec4(1.0); }";

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> compile("#version 120\n" + body, true, ShaderCompiler.Backend.MSL));
        assertTrue(e.getMessage().contains("330"),
                "the diagnostic should name the requirement; got: " + e.getMessage());

        IllegalStateException e150 = assertThrows(IllegalStateException.class,
                () -> compile("#version 150\n" + body, true, ShaderCompiler.Backend.MSL));
        assertTrue(e150.getMessage().contains("330"), "150 is also below the floor");
    }

    /**
     * The compatibility profile is rejected for SPIR-V, so there is no way to
     * keep using {@code gl_Vertex} and friends by switching profile. Legacy
     * built-ins must be rewritten into explicit declarations; the language cannot
     * carry them.
     */
    @Test
    void compatibilityProfileIsRejected() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> compile("#version 450 compatibility\n"
                        + "void main() { gl_Position = gl_Vertex; }", true,
                        ShaderCompiler.Backend.MSL));
        assertTrue(e.getMessage().contains("compatibility"),
                "the rejection must be attributable; got: " + e.getMessage());
    }

    @Test
    void version330IsTheMinimumAccepted() {
        String vs = """
                #version 330
                layout(location = 0) in vec3 a_position;
                void main() { gl_Position = vec4(a_position, 1.0); }
                """;
        // Must not throw.
        assertFalse(compile(vs, true, ShaderCompiler.Backend.MSL).source().isEmpty());
    }

    /**
     * A compile error must surface as an exception carrying the compiler's own
     * message. bgfx reports shader failures asynchronously on its render thread,
     * so a silently-swallowed compile error here becomes an unexplained missing
     * draw later.
     */
    @Test
    void compileErrorsCarryTheCompilerDiagnostic() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> compile("#version 450\nvoid main() { undefined_symbol(); }",
                        true, ShaderCompiler.Backend.MSL));
        assertTrue(e.getMessage().contains("undefined_symbol"),
                "the offending identifier must appear in the message; got: " + e.getMessage());
        assertTrue(e.getMessage().startsWith("test"),
                "the label must prefix the diagnostic so a batch failure is attributable");
    }

    /**
     * The other backends are reachable and produce their own source. They are
     * <em>not</em> shipped — {@code Prewarm} calls only {@code Backend.MSL} — but
     * the compiler supports them, which is the piece a cross-platform target
     * would need. Pinning it here keeps the HLSL and GLSL paths from rotting
     * unnoticed.
     */
    @Test
    void hlslOutputUsesHlslEntryPointAndCbuffer() {
        String vs = """
                #version 450
                layout(location = 0) in vec3 a_position;
                layout(std140) uniform McUniforms { mat4 ProjMat; };
                void main() { gl_Position = ProjMat * vec4(a_position, 1.0); }
                """;

        String hlsl = compile(vs, true, ShaderCompiler.Backend.HLSL).source();

        assertTrue(hlsl.contains("cbuffer"), "HLSL constants live in a cbuffer");
        assertTrue(hlsl.contains("SPIRV_Cross_Output main("),
                "HLSL entry point is `main`, unlike the MSL rename");
        assertFalse(hlsl.contains("xlatMtlMain"),
                "the MSL-only entry point rename must not be applied to HLSL");
        assertFalse(hlsl.contains("_mtl_u"),
                "the `_mtl_u` rewrite is Metal-specific and must not leak into HLSL");
    }

    @Test
    void glslOutputKeepsUniformBlockSyntax() {
        String vs = """
                #version 450
                layout(location = 0) in vec3 a_position;
                layout(std140) uniform McUniforms { mat4 ProjMat; };
                void main() { gl_Position = ProjMat * vec4(a_position, 1.0); }
                """;

        String glsl = compile(vs, true, ShaderCompiler.Backend.GLSL).source();

        assertTrue(glsl.contains("layout(binding = 0, std140) uniform"),
                "the GLSL backend emits a uniform block, not a cbuffer");
        assertFalse(glsl.contains("_mtl_u"), "Metal-specific rewrite must not apply");
    }

    /**
     * SPIR-V is emitted for every backend and is the artifact the MSL path
     * actually needs; {@code Prewarm} caches it alongside the source.
     */
    @Test
    void spirvIsProducedForEveryBackend() {
        String vs = """
                #version 450
                layout(location = 0) in vec3 a_position;
                void main() { gl_Position = vec4(a_position, 1.0); }
                """;

        for (ShaderCompiler.Backend b : ShaderCompiler.Backend.values()) {
            ShaderCompiler.Output out = compile(vs, true, b);
            assertTrue(out.spirv().length > 0, "no SPIR-V for " + b);
            // SPIR-V magic, little-endian: 0x07230203.
            assertTrue(out.spirv().length >= 4, "SPIR-V too short for " + b);
            int magic = (out.spirv()[0] & 0xff) | ((out.spirv()[1] & 0xff) << 8)
                    | ((out.spirv()[2] & 0xff) << 16) | ((out.spirv()[3] & 0xff) << 24);
            assertTrue(magic == 0x07230203,
                    "bad SPIR-V magic for " + b + ": 0x" + Integer.toHexString(magic));
        }
    }

    /**
     * Vertex attribute declarations are the one place where the location must
     * line up with the {@code VertexLayout} offsets bgfx builds. glslang's
     * auto-map assigns them in declaration order, which is why the layout builder
     * has to declare attributes in the same order.
     */
    @Test
    void vertexAttributesGetSequentialLocations() {
        String vs = """
                #version 450
                layout(location = 0) in vec3 a_position;
                layout(location = 1) in vec4 a_color0;
                layout(location = 2) in vec2 a_texcoord0;
                void main() { gl_Position = vec4(a_position, 1.0) * a_color0 * vec4(a_texcoord0, 0.0, 0.0); }
                """;

        String msl = compile(vs, true, ShaderCompiler.Backend.MSL).source();

        assertTrue(msl.contains("[[attribute(0)]]"));
        assertTrue(msl.contains("[[attribute(1)]]"));
        assertTrue(msl.contains("[[attribute(2)]]"));
    }

    /**
     * The Metal validator must actually reject bad MSL.
     *
     * <p>It did not, on any host where the Metal toolchain ships as a downloadable
     * cryptex: {@code xcrun -sdk macosx metal} fails with "cannot execute tool
     * 'metal' due to missing Metal Toolchain" even though {@code xcrun --find
     * metal} returns a working path, and that string was interpreted as "cannot
     * validate" and turned into a pass. Every shader validated; none compiled. All
     * 96 real pack artifacts were broken and the build reported success.
     *
     * <p>This asserts the pair: a valid shader is accepted and an invalid one is
     * not. Only asserting the invalid case would pass on a host with no toolchain
     * at all, where {@code validateSource} legitimately returns null.
     */
    @Test
    @DisplayName("MetalToolchain.validateSource rejects invalid MSL")
    void metalValidationActuallyRejects() {
        Assumptions.assumeTrue(MetalToolchain.isAvailable(),
                "no Metal compiler on this host");

        String valid = "kernel void good(device float* a [[buffer(0)]]) { a[0] = 1.0; }";
        assertNull(MetalToolchain.validateSource(valid),
                "a compilable shader must be accepted");

        String invalid = "kernel void bad() { this is not metal }";
        String err = MetalToolchain.validateSource(invalid);
        assertNotNull(err,
                "invalid MSL was accepted: the validator is not running the compiler. "
                        + "On macOS this usually means the toolchain is only reachable by "
                        + "path and xcrun refuses to launch it.");
        assertTrue(err.contains("error"), "expected a compiler diagnostic, got: " + err);
    }
}
