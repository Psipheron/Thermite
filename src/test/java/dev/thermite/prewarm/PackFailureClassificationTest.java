package dev.thermite.prewarm;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link PackDiagnostics#classify} — turning a failure message into an actionable
 * class.
 *
 * <p>This exists because the first version of the classifier listed the mod
 * symbols it had already seen by name. {@code dhMaterialId} was not on that list,
 * so it fell through to "rewrite gap" and made a mod-dependency look like a bug in
 * the transpiler. Matching on the naming convention instead is what the assertions
 * below pin.
 */
class PackFailureClassificationTest {

    private static String classify(String message) {
        return PackDiagnostics.classify(message);
    }

    @Test
    @DisplayName("Colorwheel symbols are not rewrite gaps")
    void colorwheel() {
        assertEquals("needs Colorwheel mod", classify(
                "clrwl_gbuffers.f: error: 'clrwl_computeFragment' : no matching "
                        + "overloaded function found"));
    }

    /**
     * The regression case. Every DH symbol is camelCase dh-prefixed or an
     * upper-snake material id, and an enumerated list missed the camelCase ones
     * that had not been observed yet.
     */
    @Test
    @DisplayName("every Distant Horizons symbol spelling is recognised")
    void distantHorizons() {
        assertEquals("needs Distant Horizons",
                classify("error: 'dhMaterialId' : undeclared identifier"));
        assertEquals("needs Distant Horizons",
                classify("error: 'dhProjection' : undeclared identifier"));
        assertEquals("needs Distant Horizons",
                classify("error: 'dhDepthTex' : undeclared identifier"));
        assertEquals("needs Distant Horizons",
                classify("error: 'DH_BLOCK_LEAVES' : undeclared identifier"));
    }

    @Test
    @DisplayName("a genuine rewrite gap is still reported as one")
    void rewriteGap() {
        assertEquals("rewrite gap", classify(
                "composite1.f: error: 'gl_TextureMatrix' : undeclared identifier"));
        assertEquals("rewrite gap", classify(
                "error: 'texture' : no matching overloaded function found"));
    }

    @Test
    @DisplayName("toolchain failures are not confused with shader failures")
    void toolchain() {
        assertEquals("shaderc stack", classify(
                "OutOfMemoryError: Out of stack space."));
        assertEquals("MSL rejected", classify(
                "gbuffers_terrain.v: MSL does not compile: error: ..."));
        assertEquals("concurrency bug", classify(
                "java.util.ConcurrentModificationException"));
    }

    @Test
    @DisplayName("a diagnostic with no identifier named is still a GLSL rejection")
    void genericRejection() {
        assertEquals("GLSL rejected", classify("error: syntax error"));
        assertEquals("other", classify("something unrecognised"));
        assertEquals("unknown", classify(null));
    }
}
