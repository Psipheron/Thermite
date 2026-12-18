package dev.thermite.sdl;

import java.lang.foreign.SymbolLookup;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Locates and loads the native libraries Thermite needs.
 *
 * <p>SDL3 is always loaded by us. Unlike GLFW there is nothing to borrow from
 * the host: Minecraft ships no SDL3, and the standalone smoke tests run in a
 * plain JVM. So one lookup serves both environments.
 *
 * <p>Two optional libraries sit on top of it, for the shader pipeline:
 *
 * <ul>
 *   <li><b>shaderc</b> — GLSL to SPIR-V. Homebrew's {@code libshaderc_shared}
 *       is the C API {@code shaderc_compile_into_spv}.</li>
 *   <li><b>SDL_shadercross</b> — SPIR-V to the backend's shader language (MSL
 *       on Metal), reflection of the SPIR-V's resources and vertex inputs, and
 *       an {@code SDL_GPUShader*} to show for it. Not in Homebrew; the build
 *       script {@code tools/build-shadercross.sh} puts it under
 *       {@code vendor/sdl_shadercross/prefix}.</li>
 * </ul>
 *
 * <p>Both are loaded lazily and best-effort at class-initialisation time: a
 * missing library leaves its lookup null rather than throwing, so "shaderc is
 * not installed" is a diagnostic rather than a crash. The throwing accessors
 * ({@link #sdl()}, {@link #shaderc()}, {@link #shaderCross()}) are for code
 * that genuinely cannot proceed without the library.
 *
 * <p>The {@link java.lang.foreign.Arena}s backing the lookups are
 * process-lifetime shared arenas: {@link SymbolLookup#libraryLookup} requires
 * them to stay open, or the resolved symbols become invalid.
 *
 * <p>GLFW is deliberately absent here; see {@link SdlGlfw} for why the two
 * libraries have to be handled differently.
 */
public final class NativeLibraries {

    /** Homebrew prefix candidates for SDL3, in order. Apple Silicon, then Intel. */
    private static final Path[] SDL3_CANDIDATES = {
            Path.of("/opt/homebrew/lib/libSDL3.dylib"),
            Path.of("/usr/local/lib/libSDL3.dylib"),
            Path.of("/opt/local/lib/libSDL3.dylib"),
    };

    /** Candidates for shaderc's C API. Homebrew ships it as a shared dylib. */
    private static final Path[] SHADERC_CANDIDATES = {
            Path.of("/opt/homebrew/lib/libshaderc_shared.dylib"),
            Path.of("/usr/local/lib/libshaderc_shared.dylib"),
            Path.of("/opt/local/lib/libshaderc_shared.dylib"),
    };

    /**
     * Candidates for SDL_shadercross. The first entry is the in-repo build
     * ({@code tools/build-shadercross.sh}); it is relative to the working
     * directory because that is what {@code ./gradlew runX} sets, and it keeps
     * the dev loop from depending on an install step.
     */
    private static final Path[] SHADERCROSS_CANDIDATES = {
            Path.of("vendor/sdl_shadercross/prefix/lib/libSDL3_shadercross.dylib"),
            // In-game runs (`./gradlew runClient`) have their working directory set
            // to `run/`, so the in-repo build is one level up. Without this the
            // shader pipeline works in every standalone task and fails only inside
            // the game, which is the least convenient place to discover it.
            Path.of("../vendor/sdl_shadercross/prefix/lib/libSDL3_shadercross.dylib"),
            Path.of("/opt/homebrew/lib/libSDL3_shadercross.dylib"),
            Path.of("/usr/local/lib/libSDL3_shadercross.dylib"),
            Path.of("/opt/local/lib/libSDL3_shadercross.dylib"),
    };

    /** Keeps the {@code dlopen}s alive for the process lifetime. */
    private static final java.lang.foreign.Arena LIBRARY_ARENA =
            java.lang.foreign.Arena.ofShared();

    /** SDL3 symbol lookup; null when SDL3 could not be located. */
    private static final SymbolLookup SDL_LOOKUP = load("SDL3", SDL3_CANDIDATES);

    /** shaderc symbol lookup; null when shaderc could not be located. */
    private static final SymbolLookup SHADERC_LOOKUP = load("shaderc", SHADERC_CANDIDATES);

    /** SDL_shadercross symbol lookup; null when it could not be located. */
    private static final SymbolLookup SHADERCROSS_LOOKUP =
            load("SDL_shadercross", shadercrossCandidates());

    private NativeLibraries() {}

    /**
     * Tries each candidate in order and returns the first lookup that loads.
     * A candidate that exists but fails to {@code dlopen} (wrong
     * architecture, missing dependency) is reported and skipped, so one bad
     * install does not hide a working one.
     */
    private static SymbolLookup load(String name, Path[] candidates) {
        for (Path candidate : candidates) {
            if (!Files.isReadable(candidate)) {
                continue;
            }
            try {
                return SymbolLookup.libraryLookup(candidate, LIBRARY_ARENA);
            } catch (Throwable t) {
                System.err.println("[Thermite] " + name + " at " + candidate
                        + " exists but could not be loaded: " + t);
            }
        }
        return null;
    }

    /**
     * The shadercross candidates, with an explicit override first:
     * {@code -Dthermite.shadercross=/path/to/libSDL3_shadercross.dylib}.
     */
    private static Path[] shadercrossCandidates() {
        String override = System.getProperty("thermite.shadercross");
        if (override == null || override.isBlank()) {
            return SHADERCROSS_CANDIDATES;
        }
        List<Path> candidates = new ArrayList<>();
        candidates.add(Path.of(override));
        candidates.addAll(List.of(SHADERCROSS_CANDIDATES));
        return candidates.toArray(new Path[0]);
    }

    /** SDL3 lookup, or throws with an actionable message. */
    static SymbolLookup sdl() {
        if (SDL_LOOKUP == null) {
            throw new IllegalStateException(
                    "SDL3 not found. Thermite needs libSDL3.dylib; install it with "
                    + "`brew install sdl3`. Searched: " + describe(SDL3_CANDIDATES));
        }
        return SDL_LOOKUP;
    }

    /** True when SDL3 was located and loaded. */
    public static boolean sdlAvailable() {
        return SDL_LOOKUP != null;
    }

    /** shaderc lookup, or throws with an actionable message. */
    static SymbolLookup shaderc() {
        if (SHADERC_LOOKUP == null) {
            throw new IllegalStateException(
                    "shaderc not found. Thermite needs libshaderc_shared.dylib; "
                    + "install it with `brew install shaderc`. Searched: "
                    + describe(SHADERC_CANDIDATES));
        }
        return SHADERC_LOOKUP;
    }

    /** True when shaderc was located and loaded. */
    public static boolean shadercAvailable() {
        return SHADERC_LOOKUP != null;
    }

    /** SDL_shadercross lookup, or throws with an actionable message. */
    static SymbolLookup shaderCross() {
        if (SHADERCROSS_LOOKUP == null) {
            throw new IllegalStateException(
                    "SDL_shadercross not found. Run tools/build-shadercross.sh, or "
                    + "pass -Dthermite.shadercross=/path/to/libSDL3_shadercross.dylib. "
                    + "Searched: " + describe(SHADERCROSS_CANDIDATES));
        }
        return SHADERCROSS_LOOKUP;
    }

    /** True when SDL_shadercross was located and loaded. */
    public static boolean shaderCrossAvailable() {
        return SHADERCROSS_LOOKUP != null;
    }

    /** Human-readable reason the shader pipeline cannot run, or null if it can. */
    static String shaderPipelineProblem() {
        if (!shadercAvailable()) {
            return "shaderc not found (" + describe(SHADERC_CANDIDATES) + ")";
        }
        if (!shaderCrossAvailable()) {
            return "SDL_shadercross not found (" + describe(SHADERCROSS_CANDIDATES)
                    + "); run tools/build-shadercross.sh";
        }
        return null;
    }

    private static String describe(Path[] candidates) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < candidates.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(candidates[i]);
        }
        return sb.toString();
    }
}
