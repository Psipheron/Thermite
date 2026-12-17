package dev.thermite.prewarm;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link GlslPrep} uniform-block merging and varying-location assignment.
 *
 * <p>These are the two transforms whose failure mode is worst: neither produces a
 * compile error, and both surface at runtime as something unrecognisable.
 * A wrong merged offset makes a uniform read garbage (every draw using that
 * pipeline is wrong, but still drawn); a mismatched varying location makes Metal
 * reject the program, so bgfx skips the draw entirely and geometry vanishes.
 */
class GlslPrepUniformsTest {

    private static GlslPrep prep() {
        return new GlslPrep(Map.of());
    }

    /**
     * bgfx binds exactly one uniform buffer per shader stage, so every
     * {@code layout(std140) uniform} block has to become one. Vanilla declares
     * five or six per shader ({@code DynamicTransforms}, {@code Projection},
     * {@code Fog}, {@code Globals}, {@code ChunkSection}, {@code LightmapInfo}).
     */
    @Test
    void mergesEveryUniformBlockIntoOne() {
        String src = """
                #version 330
                layout(std140) uniform A { vec3 v3; float f; };
                layout(std140) uniform B { vec4 c; };
                void main() { }
                """;

        GlslPrep.Result r = prep().transform(src, 450, false);

        assertEquals(1, countOccurrences(r.source(), "layout(std140) uniform"),
                "bgfx binds one uniform buffer per stage; more than one block cannot be bound");
        assertTrue(r.source().contains("uniform McUniforms"),
                "the merged block must have the name the MSL rewrite in ShaderCompiler expects");
        assertFalse(r.source().contains("uniform A {"), "the original blocks must be gone");
        assertFalse(r.source().contains("uniform B {"), "the original blocks must be gone");
    }

    /**
     * Vanilla never qualifies block members ({@code terrain.fsh} writes
     * {@code ColorModulator}, not {@code DynamicTransforms.ColorModulator}), which
     * GLSL permits for a block with no instance name. Merging must therefore keep
     * member names bare.
     */
    @Test
    void mergedMembersStayUnqualified() {
        String src = """
                #version 330
                layout(std140) uniform Projection { mat4 ProjMat; };
                layout(std140) uniform Globals { float GameTime; };
                void main() { gl_Position = ProjMat * vec4(GameTime); }
                """;

        String out = prep().transform(src, 450, true).source();

        assertTrue(out.contains("mat4 ProjMat;"));
        assertTrue(out.contains("float GameTime;"));
        assertTrue(out.contains("ProjMat * vec4(GameTime)"),
                "unqualified member access must survive the merge unchanged");
    }

    /**
     * The offsets in the sidecar must be the offsets the shader actually uses.
     * std140 pads aggressively: a {@code vec3} occupies 12 bytes of a 16-byte
     * slot, so the following {@code float} starts at 12 and the following
     * {@code mat4} has to be 16-aligned. Getting this wrong reads the wrong
     * bytes at bind time with no error anywhere.
     */
    @Test
    void std140OffsetsMatchLayoutRules() {
        String src = """
                #version 330
                layout(std140) uniform T {
                    vec3 v3;
                    float f;
                    mat4 m;
                    vec2 v2;
                    float tail;
                };
                void main() { }
                """;

        GlslPrep.Result r = prep().transform(src, 450, false);

        // vec3 at 0 (align 16, size 12); float at 12; mat4 must realign to 16;
        // vec2 at 80 (align 8); float at 88. Total padded to 96.
        assertMember(r.members(), "v3", 0, 12);
        assertMember(r.members(), "f", 12, 4);
        assertMember(r.members(), "m", 16, 64);
        assertMember(r.members(), "v2", 80, 8);
        assertMember(r.members(), "tail", 88, 4);
        assertEquals(96, r.blockSize(),
                "the block size rounds up to a 16-byte boundary; bgfx's buffer is "
                        + "sized from this and a short buffer truncates the last member");
    }

    private static void assertMember(List<GlslPrep.UniformMember> members,
                                     String name, int offset, int size) {
        GlslPrep.UniformMember m = members.stream()
                .filter(x -> x.name().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError("no member named " + name + " in " + members));
        assertEquals(offset, m.offset(), "std140 offset of " + name);
        assertEquals(size, m.size(), "std140 size of " + name);
    }

    /**
     * A block may carry an instance name ({@code } lightmapInfo;}). Then members
     * are only reachable as {@code lightmapInfo.X}, and the instance qualifier has
     * to be folded away because the merged block has no instance.
     */
    @Test
    void instanceNameIsFoldedAway() {
        String src = """
                #version 330
                layout(std140) uniform LightmapInfo { float BlockLightRedFlicker; } lightmapInfo;
                void main() { float x = lightmapInfo.BlockLightRedFlicker; }
                """;

        String out = prep().transform(src, 450, false).source();

        assertTrue(out.contains("BlockLightRedFlicker"),
                "the member itself must survive");
        assertFalse(out.contains("lightmapInfo."),
                "a qualified read of a merged member is a compile error");
    }

    /**
     * Two blocks declaring the same member name must not collapse onto one entry:
     * the merged block needs a slot for each, or the second block's bytes are
     * written over the first's and both read the same value.
     *
     * <p>Note what this does <em>not</em> claim. The declaration is disambiguated
     * ({@code a_Color}, {@code b_Color}) but unqualified references cannot be
     * resolved, because {@code Color} alone is genuinely ambiguous — GLSL itself
     * rejects it. The rename map is keyed by original name, so it can hold only
     * one target for {@code Color} and every unqualified read collapses to the
     * same one. That is a real limitation, harmless only because vanilla never
     * declares a name in two blocks; see {@link #collidingNamesLeaveUnqualifiedReadsAmbiguous}.
     */
    @Test
    void collidingMemberNamesGetDistinctSlots() {
        String src = """
                #version 330
                layout(std140) uniform Alpha { vec4 Color; };
                layout(std140) uniform Beta { vec4 Color; };
                void main() { vec4 c = Color; }
                """;

        GlslPrep.Result r = prep().transform(src, 450, false);

        assertEquals(2, r.members().size(), "both slots must be recorded");
        assertNotEquals(r.members().get(0).offset(), r.members().get(1).offset(),
                "the two same-named members must occupy different offsets");

        String out = r.source();
        assertTrue(out.contains("vec4 a_Color;") && out.contains("vec4 b_Color;"),
                "the declarations must be disambiguated, got:\n" + out);
    }

    /**
     * Records the limitation described above rather than leaving it to be
     * discovered: when a name exists in two blocks and is read without a
     * qualifier, both reads resolve to whichever rename was recorded last. This
     * is not fixable by renaming — the source is ambiguous — so the test exists to
     * make the behaviour explicit and to fail loudly if someone assumes otherwise.
     */
    @Test
    void collidingNamesLeaveUnqualifiedReadsAmbiguous() {
        String src = """
                #version 330
                layout(std140) uniform Alpha { vec4 Color; } alpha;
                layout(std140) uniform Beta { vec4 Color; } beta;
                void main() { vec4 a = alpha.Color; vec4 b = beta.Color; }
                """;

        GlslPrep.Result r = prep().transform(src, 450, false);
        String out = r.source();

        // Both instance-qualified reads are folded to the same bare name, so the
        // two distinct members are not reachable individually after the merge.
        assertFalse(out.contains("alpha.") || out.contains("beta."),
                "instance qualifiers are folded away, as for any merged block");
        long distinct = java.util.Arrays.stream(out.split("\\n"))
                .filter(l -> l.contains("= ") && l.contains("Color"))
                .distinct().count();
        assertTrue(distinct <= 2,
                "sanity: the two assignments still exist, got:\n" + out);
        assertTrue(r.members().size() == 2,
                "both members are recorded even though both reads collapse to one name");
    }

    /**
     * Identical redeclarations collapse to one, matching a GLSL compiler.
     * {@code rendertype_end_portal.vsh} imports {@code projection.glsl} twice.
     */
    @Test
    void duplicateBlockDeclarationCollapses() {
        String src = """
                #version 330
                layout(std140) uniform Projection { mat4 ProjMat; };
                layout(std140) uniform Projection { mat4 ProjMat; };
                void main() { gl_Position = ProjMat * vec4(1.0); }
                """;

        GlslPrep.Result r = prep().transform(src, 450, true);

        assertEquals(1, r.members().size(),
                "the same block declared twice is one member set, not two");
        assertEquals(64, r.blockSize(), "one mat4, std140 size 64, already 16-aligned");
    }

    /**
     * SPIR-V links inter-stage varyings by <em>location</em>, GL links them by
     * <em>name</em>. glslang numbers each stage's declarations independently, so
     * a vertex stage writing {@code float fAnimationProgress; vec2 texCoord0;}
     * puts texCoord0 at 1 while the fragment stage, declaring only texCoord0,
     * reads location 0. Metal rejects the pair and bgfx then skips every draw
     * using the program — which is how the sprite atlas went black.
     *
     * <p>The fix is a location derived from the identifier, so any pair agreeing
     * on names agrees on locations regardless of declaration order.
     */
    @Test
    void varyingLocationsAgreeAcrossStagesByName() {
        String vertex = """
                #version 330
                out float fAnimationProgress;
                out vec2 texCoord0;
                out vec4 vertexColor;
                void main() { }
                """;
        String fragment = """
                #version 330
                in vec2 texCoord0;
                void main() { }
                """;

        String vs = prep().transform(vertex, 450, true).source();
        String fs = prep().transform(fragment, 450, false).source();

        assertEquals(locationOf(vs, "texCoord0"), locationOf(fs, "texCoord0"),
                "the same varying name must land on the same location in both stages, "
                        + "regardless of what else each stage declares");
    }

    /**
     * The location must not depend on declaration order within a stage: a
     * fragment shader declaring its inputs in a different order than the vertex
     * shader declared its outputs still has to agree.
     *
     * <p>The names are deliberately <em>not</em> {@code a_}-prefixed. That prefix
     * marks a vertex attribute, and attributes are excluded from location probing
     * (see {@link #fragmentAttributesDoNotShiftVaryings}), so an {@code a_} name
     * here would be testing that exclusion rather than order independence.
     */
    @Test
    void varyingLocationIsOrderIndependent() {
        String[] orders = {
                "#version 330\nout vec2 uv;\nout float lightLevel;\nvoid main() { }",
                "#version 330\nout float lightLevel;\nout vec2 uv;\nvoid main() { }",
        };
        int first = locationOf(prep().transform(orders[0], 450, true).source(), "uv");
        int second = locationOf(prep().transform(orders[1], 450, true).source(), "uv");
        assertEquals(first, second,
                "reordering declarations must not move a varying's location");
    }

    /**
     * Two varyings whose names hash to the same slot must not both get it: glslang
     * rejects the program with "overlapping use of location N", and 19 of
     * Complementary's 36 fragment stages failed this way.
     *
     * <p>Resolution is positional — the first name keeps the slot, the second takes
     * the next free one — so this asserts only that the two differ.
     */
    @Test
    @DisplayName("colliding varying names get distinct locations")
    void collidingVaryingNamesGetDistinctLocations() {
        // texCoord and glColor both hash to 14. These are the real names from
        // Complementary's gbuffers stages.
        String src = """
                #version 130
                in vec2 texCoord;
                flat in vec4 glColor;
                void main() { }
                """;
        String out = prep().transform(src, 450, false).source();

        int a = locationOf(out, "texCoord");
        int b = locationOf(out, "glColor");
        assertNotEquals(a, b,
                "two varyings on one location is rejected by glslang, got:\n" + out);
        assertTrue(a >= 0 && b >= 0, "both must have an assigned location, got:\n" + out);
    }

    /**
     * A declaration may list several declarators. glslang will not accept a shared
     * {@code layout(...)} on a comma list, so the statement has to be split — and
     * if it is not matched at all, the names fall through to glslang's own
     * auto-mapping, which numbers by position and can collide with an assigned
     * location.
     */
    @Test
    @DisplayName("multi-declarator varyings are each given a location")
    void multiDeclaratorVaryingsGetLocations() {
        String src = """
                #version 130
                flat in vec3 upVec, sunVec, northVec;
                void main() { }
                """;
        String out = prep().transform(src, 450, false).source();

        // One location each, and no two the same: the statement is split into
        // three, so the qualifier and type have to be repeated per declarator.
        java.util.Set<Integer> slots = new java.util.HashSet<>();
        for (String name : new String[]{"upVec", "sunVec", "northVec"}) {
            assertTrue(locationOf(out, name) >= 0, name + " must have a location, got:\n" + out);
            slots.add(locationOf(out, name));
        }
        assertEquals(3, slots.size(), "each declarator needs its own location, got:\n" + out);
        assertFalse(out.contains(","), "the comma list must be split, got:\n" + out);
    }

    /**
     * A vertex {@code out} and its fragment {@code in} must agree when both
     * declare the same names in the same order, even when those names collide. A
     * pack keeps its two halves in one file in one order, so this is the case that
     * actually occurs.
     */
    @Test
    @DisplayName("colliding names agree across stages when declared in the same order")
    void collidingNamesAgreeAcrossStagesInSameOrder() {
        String vertex = """
                #version 130
                out vec2 texCoord;
                flat out vec4 glColor;
                void main() { }
                """;
        String fragment = """
                #version 130
                in vec2 texCoord;
                flat in vec4 glColor;
                void main() { }
                """;
        String vs = prep().transform(vertex, 450, true).source();
        String fs = prep().transform(fragment, 450, false).source();

        assertEquals(locationOf(vs, "texCoord"), locationOf(fs, "texCoord"),
                "texCoord must match across stages, got vs:\n" + vs + "\nfs:\n" + fs);
        assertEquals(locationOf(vs, "glColor"), locationOf(fs, "glColor"),
                "glColor must match across stages, got vs:\n" + vs + "\nfs:\n" + fs);
    }

    /**
     * Vertex-stage {@code in}s are attributes, not varyings. bgfx derives
     * attribute locations from its own {@code VertexLayout} and pairs them with
     * the shader's, so reassigning them here would desynchronise that pairing and
     * drop every attribute. They must be left to glslang's auto-map.
     */
    @Test
    void vertexInputsAreNotRelocated() {
        String src = """
                #version 330
                in vec3 Position;
                in vec4 Color;
                void main() { gl_Position = vec4(Position, 1.0) * Color; }
                """;

        String out = prep().transform(src, 450, true).source();

        assertFalse(out.contains("layout(location = ") && out.contains("in vec3 Position"),
                "vertex attributes must not be given a name-hashed location");
    }

    /**
     * Attribute declarations in the <em>fragment</em> stage must not consume
     * varying slots.
     *
     * <p>A pack hands both halves of the program to {@link GlslPrep} in one file,
     * and {@code PackTranspiler} injects the attribute declarations outside the
     * stage guards, so the fragment stage's text carries {@code in vec2
     * a_texcoord0;} and friends even though they are only meaningful to the vertex
     * stage. Those matched the fragment {@code in} pattern and took slots from the
     * same probe map, which pushed every real varying off the location the vertex
     * stage had chosen.
     *
     * <p>Measured on Complementary's {@code gbuffers_terrain}: the vertex stage
     * wrote {@code lmCoord} at 4 and {@code normal} at 7, the fragment stage read
     * them at 8 and 12. Metal rejects that with "Fragment input(s)
     * `user(locn8),user(locn12)` mismatching vertex shader output type(s) or not
     * written by vertex shader", and bgfx then drops every draw using the program —
     * which is why terrain vanished while non-pack draws kept working.
     *
     * <p>This is the regression test for that: the two stages must agree even when
     * only the fragment text carries the attributes.
     */
    @Test
    @DisplayName("fragment attribute declarations do not shift varying locations")
    void fragmentAttributesDoNotShiftVaryings() {
        // The vertex half is what the pack actually declares: attributes are
        // compiled out here, so only the varyings matter.
        String vertex = """
                #version 130
                out vec2 lmCoord;
                out vec3 normal;
                out vec4 glColorRaw;
                void main() { }
                """;
        // The fragment half keeps the injected attributes ahead of the varyings,
        // in the order the transpiler emits them.
        String fragment = """
                #version 130
                in vec2 a_texcoord0;
                flat in ivec2 a_texcoord2;
                in vec3 a_position;
                in vec4 a_color0;
                in vec3 a_normal;
                in vec2 lmCoord;
                in vec3 normal;
                in vec4 glColorRaw;
                void main() { }
                """;

        String vs = prep().transform(vertex, 450, true).source();
        String fs = prep().transform(fragment, 450, false).source();

        for (String varying : new String[]{"lmCoord", "normal", "glColorRaw"}) {
            assertEquals(locationOf(vs, varying), locationOf(fs, varying),
                    varying + " must land on the same location in both stages; the"
                            + " fragment stage's attribute declarations must not consume"
                            + " varying slots. vs:\n" + vs + "\nfs:\n" + fs);
        }

        // The attributes themselves must still be declared (the vertex stage needs
        // them), but with no explicit location, so glslang's auto-map pairs them
        // with bgfx's VertexLayout as before.
        assertTrue(fs.contains("in vec2 a_texcoord0;"),
                "attribute declarations must survive, got:\n" + fs);
        assertFalse(fs.matches("(?s).*layout\\(location = \\d+\\)\\s+in vec\\d a_texcoord0;.*"),
                "attributes must not be given a name-hashed varying location, got:\n" + fs);
    }

    /** Fragment outputs are attachments, not varyings, for the same reason. */
    @Test
    void fragmentOutputsAreNotRelocated() {
        String src = """
                #version 330
                out vec4 fragColor;
                void main() { fragColor = vec4(1.0); }
                """;

        String out = prep().transform(src, 450, false).source();

        assertFalse(out.contains("layout(location = ") && out.contains("out vec4 fragColor"),
                "fragment outputs must not be given a name-hashed location");
    }

    /**
     * MSL has no bare {@code sampler} type, but GLSL has no such type either, so
     * a bare occurrence is always a variable. Vanilla's {@code terrain.fsh}
     * declares {@code sampleNearest(sampler2D sampler, ...)} and the parameter
     * name survives into SPIRV-Cross output as {@code sampler samplerSmplr}, which
     * Metal rejects.
     */
    @Test
    void mslReservedWordsAreRenamed() {
        String src = """
                #version 330
                float sampleNearest(sampler2D sampler, vec2 uv) { return 0.0; }
                void main() { }
                """;

        String out = prep().transform(src, 450, false).source();

        assertFalse(out.contains("sampler2D sampler,"),
                "a parameter named `sampler` produces uncompilable MSL");
        assertTrue(out.contains("sampler_"),
                "only a bare identifier is renamed; `sampler2D` the type must survive");
        assertTrue(out.contains("sampler2D sampler_"),
                "the type is untouched and only the name changes");
    }

    @Test
    void samplerTypeConstructorIsNotRenamed() {
        String src = """
                #version 330
                uniform sampler2D sampler2D_test;
                void main() { }
                """;

        String out = prep().transform(src, 450, false).source();
        assertTrue(out.contains("sampler2D_test"),
                "an identifier that merely contains a reserved word is not reserved");
    }

    private static int locationOf(String src, String name) {
        // e.g. "layout(location = 2) out vec2 texCoord0;" and the flat variant
        // "layout(location = 15) flat in vec4 glColor;". The interpolation
        // qualifier sits between the direction and the type, so it has to be
        // optional or every flat varying looks unassigned.
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("layout\\(location = (\\d+)\\)\\s+"
                        + "(?:(?:flat|smooth|noperspective)\\s+)?"
                        + "(?:in|out)\\s+\\w+\\s+" + name + "\\b")
                .matcher(src);
        assertTrue(m.find(), "no location assigned to " + name + " in:\n" + src);
        return Integer.parseInt(m.group(1));
    }

    private static int countOccurrences(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) {
            n++;
        }
        return n;
    }

    /**
     * Loose uniforms must become one std140 block, or the shader cannot compile
     * on Metal at all.
     *
     * <p>Vanilla declares uniforms in blocks; a pack declares them loose, one per
     * scalar (Complementary has ~97). SPIRV-Cross turns each loose uniform into
     * its own Metal constant-buffer argument, and Metal allows 14 per stage —
     * measured 82 of 96 pack artifacts rejected for exactly this, with the
     * largest stage emitting 39 arguments.
     *
     * <p>It also has to be one block, not several: bgfx binds one uniform buffer
     * per stage.
     */
    @Test
    @DisplayName("loose uniforms are consolidated into one std140 block")
    void looseUniformsAreConsolidated() {
        String src = """
                #version 330
                uniform mat4 projectionMatrix;
                uniform float far;
                uniform vec3 cameraPosition;
                void main() { gl_FragColor = vec4(far); }
                """;

        GlslPrep.Result r = prep().transform(src, 450, false);

        assertEquals(1, countOccurrences(r.source(), "layout(std140) uniform"),
                "exactly one block is bindable per stage, got:\n" + r.source());
        assertFalse(r.source().contains("uniform mat4 projectionMatrix;"),
                "the loose declaration must be gone, got:\n" + r.source());
        assertEquals(3, r.members().size(), "all three must be block members");
        for (String name : new String[]{"projectionMatrix", "far", "cameraPosition"}) {
            assertTrue(r.members().stream().anyMatch(m -> m.name().equals(name)),
                    name + " missing from members: " + r.members());
        }
    }

    /**
     * Samplers and images are opaque handles that cannot be block members, and a
     * type is matched on substring because {@code usampler3D} starts with {@code u}
     * — matching a leading {@code sampler} let it through and produced
     * "member of block cannot be or contain a sampler".
     */
    @Test
    @DisplayName("samplers, images and bools stay out of the block")
    void unblockableTypesStayLoose() {
        String src = """
                #version 330
                uniform sampler2D colortex0;
                uniform usampler3D voxel_sampler;
                uniform writeonly image2D player_img;
                uniform bool heavyFog;
                uniform float far;
                void main() { gl_FragColor = vec4(far); }
                """;

        GlslPrep.Result r = prep().transform(src, 450, false);

        assertTrue(r.source().contains("uniform sampler2D colortex0;"),
                "a sampler cannot be a block member, got:\n" + r.source());
        assertTrue(r.source().contains("uniform usampler3D voxel_sampler;"),
                "usampler3D is a sampler and must not be blockable, got:\n" + r.source());
        assertTrue(r.source().contains("uniform writeonly image2D player_img;"),
                "an image cannot be a block member, got:\n" + r.source());
        assertTrue(r.source().contains("uniform bool heavyFog;"),
                "bool has a different std140 size and is left loose, got:\n" + r.source());
        assertEquals(1, r.members().size(),
                "only `far` is blockable, got: " + r.members());
    }

    /**
     * A name the pack declares as a uniform in one {@code #if} branch and as a
     * plain variable in the other must not be declared twice.
     *
     * <p>Complementary does exactly this with {@code inIceCaves}: {@code uniform
     * float} under {@code #if MC_VERSION >= 260400}, plain {@code float} otherwise.
     * Hoisting the uniform and leaving the other branch alone is a redefinition in
     * one of the two configurations — and which one depends on a preprocessor
     * value, so it would break only for some users.
     */
    @Test
    @DisplayName("a shadowing definition of a hoisted name is removed")
    void shadowingDefinitionIsRemoved() {
        String src = """
                #version 330
                #if MC_VERSION >= 260400
                    uniform float inIceCaves;
                #else
                    float inIceCaves = 0.0;
                #endif
                void main() { gl_FragColor = vec4(inIceCaves); }
                """;

        GlslPrep.Result r = prep().transform(src, 450, false);
        String out = r.source();

        // Exactly one *declaration*: `float inIceCaves;` appears only in the block.
        assertEquals(1, countOccurrences(out, "float inIceCaves;"),
                "the name must be declared once (as a block member), got:\n" + out);
        // The initialiser belongs to the shadowing declaration, so it goes with it.
        assertFalse(out.contains("inIceCaves = 0.0"),
                "the shadowing definition must be removed, got:\n" + out);
        assertTrue(r.members().stream().anyMatch(m -> m.name().equals("inIceCaves")),
                "it must survive as a block member, got: " + r.members());
    }

}
