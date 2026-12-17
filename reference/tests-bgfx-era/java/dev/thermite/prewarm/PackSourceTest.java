package dev.thermite.prewarm;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PackSource}: include resolution and flattening.
 *
 * <p>Every test here pins a bug that actually occurred against Complementary
 * Unbound. They are written as the smallest source that reproduces the failure,
 * because the real pack is 400 KB of includes and a failure inside it is
 * indistinguishable from any other.
 */
class PackSourceTest {

    /** A pack directory with a single entry point and whatever includes are given. */
    private static Path pack(Path root, String entryName, String entrySource,
                             String... includes) throws IOException {
        Path shaders = root.resolve("shaders");
        Path world0 = shaders.resolve("world0");
        Files.createDirectories(world0);
        Files.writeString(world0.resolve(entryName), entrySource);
        for (int i = 0; i < includes.length; i += 2) {
            Path f = shaders.resolve(includes[i].replaceFirst("^/", ""));
            Files.createDirectories(f.getParent());
            Files.writeString(f, includes[i + 1]);
        }
        return root;
    }

    @Test
    @DisplayName("root-relative includes resolve against the shaders directory")
    void rootRelativeIncludeResolves() throws IOException {
        Path root = pack(Path.of("/tmp").resolve("pk1"), "a.fsh", """
                #version 130
                #include "/lib/x.glsl"
                void main() { helper(); }
                """, "/lib/x.glsl", "void helper() { }\n");

        String out = PackSource.of(root).load("a", false);
        assertTrue(out.contains("void helper()"), "include must be inlined, got:\n" + out);
        assertFalse(out.contains("#include"), "no directive may survive");
    }

    @Test
    @DisplayName("file-relative includes resolve against the including file")
    void fileRelativeIncludeResolves() throws IOException {
        Path root = pack(Path.of("/tmp").resolve("pk2"), "a.fsh", """
                #include "/lib/x.glsl"
                void main() { }
                """, "/lib/x.glsl", "#include \"y.glsl\"\nvoid a() { }\n",
                "/lib/y.glsl", "void b() { }\n");

        String out = PackSource.of(root).load("a", false);
        assertTrue(out.contains("void a()") && out.contains("void b()"),
                "both the parent and its sibling must be inlined, got:\n" + out);
    }

    @Test
    @DisplayName("a missing include fails loudly and names both files")
    void missingIncludeFails() throws IOException {
        Path root = pack(Path.of("/tmp").resolve("pk3"), "a.fsh", """
                #include "/lib/nope.glsl"
                void main() { }
                """);

        IOException e = assertThrows(IOException.class, () -> PackSource.of(root).load("a", false));
        assertTrue(e.getMessage().contains("nope.glsl"), "must name the missing include");
        assertTrue(e.getMessage().contains("a.fsh"), "must name the including file");
    }

    /**
     * The bug that blocked 8 of Complementary's vertex stages.
     *
     * <p>A pack's program file is two shaders in one: the same utility is included
     * under {@code #ifdef FRAGMENT_SHADER} and again under {@code #ifdef
     * VERTEX_SHADER}. Both sit at the same nesting depth. Deduplicating on path
     * alone therefore deletes the vertex copy when the fragment copy came first —
     * and because the branches are mutually exclusive, the survivor is the one the
     * preprocessor discards. The vertex stage then calls a function that is never
     * defined.
     *
     * <p>The guard is keyed on the enclosing conditional chain, so these count as
     * different scopes and both are kept.
     */
    @Test
    @DisplayName("the same include under different #if branches is kept in both")
    void includeIsKeptPerConditionalBranch() throws IOException {
        Path root = pack(Path.of("/tmp").resolve("pk4"), "a.fsh", """
                #ifdef FRAGMENT_SHADER
                    #include "/lib/util.glsl"
                    void frag() { util(); }
                #endif
                #ifdef VERTEX_SHADER
                    #include "/lib/util.glsl"
                    void vert() { util(); }
                #endif
                """, "/lib/util.glsl", "void util() { }\n");

        String out = PackSource.of(root).load("a", false);
        assertEquals(2, countOf(out, "void util()"),
                "each branch needs its own copy or one stage loses the definition, got:\n" + out);
    }

    /**
     * The converse: a genuine diamond include must still collapse. Two routes to
     * the same file in the same scope would otherwise duplicate a declaration and
     * be a redefinition error.
     */
    @Test
    @DisplayName("a diamond include in the same scope still collapses")
    void diamondIncludeCollapses() throws IOException {
        Path root = pack(Path.of("/tmp").resolve("pk5"), "a.fsh", """
                #include "/lib/left.glsl"
                #include "/lib/right.glsl"
                void main() { }
                """,
                "/lib/left.glsl", "#include \"/lib/shared.glsl\"\n",
                "/lib/right.glsl", "#include \"/lib/shared.glsl\"\n",
                "/lib/shared.glsl", "void shared() { }\n");

        String out = PackSource.of(root).load("a", false);
        assertEquals(1, countOf(out, "void shared()"),
                "a diamond at one scope must not duplicate the declaration, got:\n" + out);
    }

    /**
     * glslang splices line continuations <em>before</em> it strips comments, so a
     * trailing backslash inside a decorative block comment moves the comment's end
     * and can swallow a preprocessor directive. Complementary's banner art has
     * exactly one such line, which produced "missing #endif" hundreds of lines
     * away from the cause.
     */
    @Test
    @DisplayName("a trailing backslash is removed so it cannot splice the next line")
    void trailingBackslashIsStripped() throws IOException {
        Path root = pack(Path.of("/tmp").resolve("pk6"), "a.fsh", """
                /* banner
                 /|\\__ \\   ← art with a trailing backslash\\
                 \\______/
                */
                #ifdef X
                void main() { }
                #endif
                """);

        String out = PackSource.of(root).load("a", false);
        for (String line : out.split("\n")) {
            assertFalse(line.endsWith("\\"), "no line may end with a backslash, got: " + line);
        }
    }

    /**
     * A pack's includes carry their own {@code #version}. More than one in the
     * output is a preprocessor error, and one in the middle is worse — it resets
     * the language mid-file.
     */
    @Test
    @DisplayName("every #version is dropped; GlslPrep writes the only one")
    void versionDirectivesAreDropped() throws IOException {
        Path root = pack(Path.of("/tmp").resolve("pk7"), "a.fsh", """
                #version 130
                #include "/lib/x.glsl"
                void main() { }
                """, "/lib/x.glsl", "#version 130\nvoid helper() { }\n");

        String out = PackSource.of(root).load("a", false);
        assertEquals(0, countOf(out, "#version"), "got:\n" + out);
    }

    /**
     * `Prewarm` flattens on a thread pool, so `load` is called concurrently on one
     * instance. The conditional chain used to be an instance field, which two
     * stages flattened at once would corrupt — observed as
     * `ConcurrentModificationException` from `ArrayDeque` and, when it did not
     * throw, as an include silently deduped in the wrong scope.
     *
     * <p>This asserts the chain is per-call: every concurrent load must produce
     * exactly the same text as a sequential one.
     */
    @Test
    @DisplayName("concurrent loads on one instance agree with sequential loads")
    void concurrentLoadsAreIndependent() throws Exception {
        Path root = pack(Path.of("/tmp").resolve("pk10"), "a.fsh", """
                #ifdef FRAGMENT_SHADER
                    #include "/lib/util.glsl"
                    void frag() { util(); }
                #endif
                #ifdef VERTEX_SHADER
                    #include "/lib/util.glsl"
                    void vert() { util(); }
                #endif
                """, "/lib/util.glsl", "void util() { }\n");

        PackSource src = PackSource.of(root);
        String sequential = src.load("a", false);

        int threads = 8;
        java.util.List<String> results = java.util.Collections.synchronizedList(
                new java.util.ArrayList<>());
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            java.util.List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < 200; i++) {
                futures.add(pool.submit(() -> results.add(src.load("a", false))));
            }
            for (java.util.concurrent.Future<?> f : futures) f.get();
        } finally {
            pool.shutdownNow();
        }

        assertEquals(200, results.size(), "every load must complete");
        for (String r : results) {
            assertEquals(sequential, r,
                    "a concurrent load must produce exactly the sequential text; a "
                            + "difference means flatten state leaked between calls");
        }
    }

    @Test
    @DisplayName("entry points are listed without a stage suffix")
    void entriesAreListed() throws IOException {
        Path root = pack(Path.of("/tmp").resolve("pk8"), "one.fsh", "void main(){}\n");
        Path world0 = root.resolve("shaders/world0");
        Files.writeString(world0.resolve("one.vsh"), "void main(){}\n");
        Files.writeString(world0.resolve("two.fsh"), "void main(){}\n");

        assertEquals(java.util.List.of("one", "two"), PackSource.of(root).entries());
    }

    @Test
    @DisplayName("a pack directory that is itself the shaders directory is accepted")
    void shadersDirectoryItselfIsAccepted() throws IOException {
        Path shaders = Path.of("/tmp").resolve("pk9/shaders");
        Files.createDirectories(shaders);
        Files.writeString(shaders.resolve("only.fsh"), "void main(){}\n");

        // Entries at the top level, as the Iris example pack keeps them.
        assertEquals(java.util.List.of("only"), PackSource.of(shaders).entries());
    }

    @Test
    @DisplayName("a directory with no shaders fails with a clear message")
    void noShadersFails() {
        IOException e = assertThrows(IOException.class,
                () -> PackSource.of(Path.of("/tmp/definitely-not-a-pack")));
        assertTrue(e.getMessage().contains("shaders"), "got: " + e.getMessage());
    }

    private static int countOf(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) n++;
        return n;
    }
}
