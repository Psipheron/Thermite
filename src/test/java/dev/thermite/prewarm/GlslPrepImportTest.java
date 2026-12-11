package dev.thermite.prewarm;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Baseline coverage for {@link GlslPrep}, the preprocessing half of the prewarm
 * pipeline.
 *
 * <p>These tests pin the <em>current</em> behaviour that the shipped corpus
 * depends on: vanilla's 85 shader files are {@code #version 330} with
 * {@code #moj_import} and {@code layout(std140) uniform} blocks. A regression
 * here does not produce a build error — it produces a silently wrong artifact
 * that surfaces at runtime as a black atlas or a world drawn at the origin —
 * which is why the coverage is worth more than the assertions look.
 *
 * <p>Nothing here touches Minecraft. {@code GlslPrep} takes its includes as a map
 * and its source as a string, so the whole transform is exercisable headlessly.
 */
class GlslPrepImportTest {

    private static GlslPrep prep() {
        return new GlslPrep(Map.of());
    }

    private static GlslPrep prep(Map<String, String> includes) {
        return new GlslPrep(includes);
    }

    @Test
    void resolvesMojImportAndStripsItsVersionLine() {
        String include = """
                #version 330

                float helper() { return 1.0; }
                """;
        String source = """
                #version 330

                #moj_import <test:helper.glsl>

                void main() { float x = helper(); }
                """;

        GlslPrep.Result result = prep(Map.of("test:helper.glsl", include))
                .transform(source, 450, true);

        assertTrue(result.source().contains("float helper()"),
                "the imported body must be inlined");
        assertFalse(result.source().contains("#moj_import"),
                "the import directive must be gone");
        // Exactly one #version survives, and it is the one GlslPrep writes.
        assertEquals(1, countOccurrences(result.source(), "#version"),
                "every include's #version must be dropped, not just the first");
        assertTrue(result.source().startsWith("#version 450"),
                "the emitted version must be the one requested by the caller");
    }

    /**
     * Vanilla re-imports the same file twice ({@code rendertype_end_portal.vsh}
     * pulls {@code projection.glsl} both directly and via another include). MC's
     * loader is idempotent, so ours must be; a second copy of a uniform block
     * declaration would be a redefinition error.
     */
    @Test
    void repeatedImportIsIdempotent() {
        String include = """
                #version 330
                float twice() { return 2.0; }
                """;
        String source = """
                #version 330
                #moj_import <test:dup.glsl>
                #moj_import <test:dup.glsl>
                void main() { float x = twice(); }
                """;

        String out = prep(Map.of("test:dup.glsl", include))
                .transform(source, 450, true).source();

        assertEquals(1, countOccurrences(out, "float twice()"),
                "an include imported twice must be inlined once");
    }

    /**
     * The guard is per-{@code GlslPrep} instance and {@code inline} recurses, so
     * this also covers the transitive case: a -> b -> a must terminate.
     */
    @Test
    void transitiveImportTerminatesOnCycle() {
        Map<String, String> includes = Map.of(
                "a.glsl", "#version 330\n#moj_import <b.glsl>\nfloat a() { return 1.0; }\n",
                "b.glsl", "#version 330\n#moj_import <a.glsl>\nfloat b() { return 2.0; }\n");

        String out = prep(includes).transform(
                "#version 330\n#moj_import <a.glsl>\nvoid main() { }\n", 450, true).source();

        assertEquals(1, countOccurrences(out, "float a()"));
        assertEquals(1, countOccurrences(out, "float b()"));
    }

    @Test
    void missingImportFailsLoudly() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> prep().transform("#version 330\n#moj_import <nope.glsl>\n", 450, true));
        assertTrue(e.getMessage().contains("nope.glsl"),
                "the failing path must be named; a silent skip produces an artifact "
                        + "that fails much later with no breadcrumb");
    }

    @Test
    void minecraftNamespacePrefixIsOptional() {
        String include = "#version 330\nfloat ns() { return 3.0; }\n";
        String out = prep(Map.of("inc.glsl", include))
                .transform("#version 330\n#moj_import <minecraft:inc.glsl>\n", 450, true).source();
        assertTrue(out.contains("float ns()"),
                "#moj_import <minecraft:x> and <x> must resolve identically");
    }

    /**
     * A pack's program file holds two `void main()` bodies, one under
     * `#ifdef FRAGMENT_SHADER` and one under `#ifdef VERTEX_SHADER`. The wrapper
     * runs before the preprocessor, so both are physically present. Renaming only
     * the first left a real `main` behind and the appended wrapper became a second
     * one — "function already has a body", reported against a line that looks fine.
     *
     * <p>Every entry point must be renamed, so whichever branch survives gets the
     * wrapper and the other is discarded with its branch.
     */
    @Test
    @DisplayName("flipClipY renames every main, not just the first")
    void flipRenamesAllEntryPoints() {
        String src = """
                #ifdef FRAGMENT_SHADER
                void main() { float a = 1.0; }
                #endif
                #ifdef VERTEX_SHADER
                void main() { float b = 2.0; }
                #endif
                """;
        String out = GlslPrep.flipClipY(src);

        assertEquals(2, countOccurrences(out, "void thermite_main()"),
                "both branch bodies must be renamed, got:\n" + out);
        // Exactly one `main` may remain, and it is the wrapper.
        assertEquals(1, countOccurrences(out, "void main()"),
                "the appended wrapper must be the only main, got:\n" + out);
        assertTrue(out.contains("gl_Position.y = -gl_Position.y;"),
                "the wrapper must still negate clip-space y, got:\n" + out);
    }

    /** The single-main case must keep working, which is the vanilla shape. */
    @Test
    @DisplayName("flipClipY still wraps a single main")
    void flipWrapsSingleEntryPoint() {
        String out = GlslPrep.flipClipY("void main() { float a = 1.0; }");
        assertEquals(1, countOccurrences(out, "void thermite_main()"), "got:\n" + out);
        assertEquals(1, countOccurrences(out, "void main()"), "got:\n" + out);
    }

    /**
     * The shadow writer needs both corrections at once: it renders into a sampled
     * depth target, so its mirrored variant needs the clip-Y negation as well as
     * the viewport depth transform. Applying two wrappers in sequence would rename
     * the first wrapper along with the original main and emit two
     * {@code thermite_main} definitions, so the pair has to come out as one wrapper
     * with two statements.
     */
    @Test
    @DisplayName("wrapClipPosition composes the Y flip and the depth transform")
    void wrapComposesBothTransforms() {
        String out = GlslPrep.wrapClipPosition(
                "void main() { gl_Position = vec4(0.0); }", true, true);

        assertEquals(1, countOccurrences(out, "void thermite_main()"),
                "exactly one renamed body, got:\n" + out);
        assertEquals(1, countOccurrences(out, "void main()"),
                "exactly one wrapper, got:\n" + out);
        assertTrue(out.contains("gl_Position.z = 0.5 * gl_Position.z + 0.5 * gl_Position.w;"),
                "the depth transform must be present, got:\n" + out);
        assertTrue(out.contains("gl_Position.y = -gl_Position.y;"),
                "the Y negation must be present, got:\n" + out);
    }

    /** Each flag alone must produce only its own statement. */
    @Test
    @DisplayName("wrapClipPosition applies only the flags it is given")
    void wrapAppliesOnlyRequestedTransforms() {
        String depthOnly = GlslPrep.wrapClipPosition("void main() {}", false, true);
        assertTrue(depthOnly.contains("gl_Position.z = 0.5"), "got:\n" + depthOnly);
        assertFalse(depthOnly.contains("gl_Position.y = -"), "got:\n" + depthOnly);

        String yOnly = GlslPrep.wrapClipPosition("void main() {}", true, false);
        assertTrue(yOnly.contains("gl_Position.y = -"), "got:\n" + yOnly);
        assertFalse(yOnly.contains("gl_Position.z = 0.5"), "got:\n" + yOnly);

        String neither = GlslPrep.wrapClipPosition("void main() {}", false, false);
        assertEquals("void main() {}", neither,
                "no flags must leave the source untouched, got:\n" + neither);
    }

    /**
     * Wrapping twice must not emit a second {@code thermite_main}. The prewarm
     * only wraps once per artifact today, but a silent double-wrap is an
     * uncompilable shader whose error names the wrapper rather than the caller.
     */
    @Test
    @DisplayName("wrapClipPosition is idempotent")
    void wrapIsIdempotent() {
        String once = GlslPrep.wrapClipPosition("void main() {}", false, true);
        String twice = GlslPrep.wrapClipPosition(once, false, true);
        assertEquals(once, twice, "a second wrap must be a no-op, got:\n" + twice);
    }

    private static int countOccurrences(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) {
            n++;
        }
        return n;
    }
}
