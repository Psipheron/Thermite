package dev.thermite.sdl;

import java.lang.foreign.SymbolLookup;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Locates and loads SDL3.
 *
 * <p>SDL3 is always loaded by us. Unlike GLFW there is nothing to borrow from
 * the host: Minecraft ships no SDL3, and the standalone smoke tests run in a
 * plain JVM. So one lookup serves both environments.
 *
 * <p>Loading is lazy and best-effort at class-initialisation time: a missing
 * library leaves {@link #SDL_LOOKUP} null rather than throwing, so callers can
 * report "SDL3 not installed" as a normal diagnostic instead of a startup
 * crash. {@link #sdl()} is the throwing accessor for code that genuinely
 * cannot proceed without it.
 *
 * <p>The {@link java.lang.foreign.Arena} backing the lookup is a process-lifetime
 * shared arena: {@link SymbolLookup#libraryLookup} requires it to stay open, or
 * the resolved symbols become invalid.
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

    /** Keeps the SDL3 {@code dlopen} alive for the process lifetime. */
    private static final java.lang.foreign.Arena SDL_ARENA =
            java.lang.foreign.Arena.ofShared();

    /** SDL3 symbol lookup; null when SDL3 could not be located. */
    private static final SymbolLookup SDL_LOOKUP = loadSdl3();

    private NativeLibraries() {}

    private static SymbolLookup loadSdl3() {
        for (Path candidate : SDL3_CANDIDATES) {
            if (!Files.isReadable(candidate)) {
                continue;
            }
            try {
                return SymbolLookup.libraryLookup(candidate, SDL_ARENA);
            } catch (Throwable t) {
                // Readable but rejected by dlopen (wrong arch, missing dep).
                // Report and keep trying the remaining candidates.
                System.err.println("[Thermite] SDL3 at " + candidate
                        + " exists but could not be loaded: " + t);
            }
        }
        return null;
    }

    /** SDL3 lookup, or throws with an actionable message. */
    static SymbolLookup sdl() {
        if (SDL_LOOKUP == null) {
            throw new IllegalStateException(
                    "SDL3 not found. Thermite needs libSDL3.dylib; install it with "
                    + "`brew install sdl3`. Searched: " + describe());
        }
        return SDL_LOOKUP;
    }

    /** True when SDL3 was located and loaded. */
    public static boolean sdlAvailable() {
        return SDL_LOOKUP != null;
    }

    private static String describe() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < SDL3_CANDIDATES.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(SDL3_CANDIDATES[i]);
        }
        return sb.toString();
    }
}
