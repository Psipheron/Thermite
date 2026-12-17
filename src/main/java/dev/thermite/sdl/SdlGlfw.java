package dev.thermite.sdl;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * GLFW bindings, used only by the standalone smoke tests.
 *
 * <p><b>Why this is a separate class.</b> Inside Minecraft we must never load
 * a GLFW ourselves. The game already has LWJGL's copy loaded, it owns the
 * window, and it reads our calls through LWJGL's Java bindings
 * ({@code GLFWNativeCocoa.glfwGetCocoaWindow}) — so the renderer needs no GLFW
 * {@code MethodHandle}s at all in that environment.
 *
 * <p>It matters because loading a second {@code libglfw} is not merely
 * wasteful, it is actively dangerous: macOS registers Objective-C classes
 * globally by name, so a second copy produces
 * {@code Class GLFWWindow is implemented in both ...} warnings and the
 * documented risk of "spurious casting failures and mysterious crashes".
 *
 * <p>A first attempt put the GLFW handles in {@link SdlNative} and tried to
 * detect Minecraft by asking whether {@code glfwInit} was visible via
 * {@link SymbolLookup#loaderLookup()}. That fails: LWJGL loads its native with
 * {@code RTLD_LOCAL}, so its symbols are deliberately <em>not</em> visible to
 * the loader lookup, and detection fell through to the Homebrew branch and
 * loaded the duplicate. Splitting the handles into their own class removes the
 * hazard structurally instead of hoping a runtime probe guesses right:
 * initialising this class is what loads GLFW, and only
 * {@link SdlGpuSmokeTest} and friends ever reference it.
 */
public final class SdlGlfw {

    /** Homebrew GLFW candidates, in order. Apple Silicon first, then Intel. */
    private static final Path[] CANDIDATES = {
            Path.of("/opt/homebrew/lib/libglfw.3.dylib"),
            Path.of("/usr/local/lib/libglfw.3.dylib"),
            Path.of("/opt/local/lib/libglfw.3.dylib"),
    };

    /** Keeps the {@code dlopen} alive for the process lifetime. */
    private static final java.lang.foreign.Arena ARENA = java.lang.foreign.Arena.ofShared();

    /** Symbols resolved out of the loaded library. */
    private static final SymbolLookup LOOKUP = load();

    private static SymbolLookup load() {
        for (Path candidate : CANDIDATES) {
            if (!Files.isReadable(candidate)) {
                continue;
            }
            try {
                return SymbolLookup.libraryLookup(candidate, ARENA);
            } catch (Throwable t) {
                System.err.println("[Thermite] GLFW at " + candidate
                        + " exists but could not be loaded: " + t);
            }
        }
        throw new IllegalStateException(
                "GLFW not found. The standalone smoke tests need libglfw.3.dylib "
                + "(`brew install glfw`). Searched: " + describe());
    }

    private static String describe() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < CANDIDATES.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(CANDIDATES[i]);
        }
        return sb.toString();
    }

    private SdlGlfw() {}

    private static MethodHandle downcall(String name, FunctionDescriptor desc) {
        return SdlNative.LINKER.downcallHandle(
                LOOKUP.find(name).orElseThrow(
                        () -> new IllegalStateException("GLFW symbol not found: " + name)),
                desc);
    }

    // ── Hints and window management ─────────────────────────────────────────

    /** {@code GLFW_NO_API=0}. Tells GLFW not to create a GL context. */
    public static final int GLFW_NO_API = 0;

    /** {@code GLFW_CLIENT_API=0x00022001}. Hint id selecting the client API. */
    public static final int GLFW_CLIENT_API = 0x00022001;

    /** {@code int glfwInit(void)}. Returns GLFW_TRUE on success. */
    public static final MethodHandle GLFW_Init = downcall("glfwInit",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN));

    /** {@code void glfwTerminate(void)}. */
    public static final MethodHandle GLFW_Terminate = downcall("glfwTerminate",
            FunctionDescriptor.ofVoid());

    /** {@code void glfwWindowHint(int hint, int value)}. */
    public static final MethodHandle GLFW_WindowHint = downcall("glfwWindowHint",
            FunctionDescriptor.ofVoid(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));

    /**
     * {@code GLFWwindow* glfwCreateWindow(int w, int h, const char* title,
     * GLFWmonitor* monitor, GLFWwindow* share)}. Returns NULL on failure.
     */
    public static final MethodHandle GLFW_CreateWindow = downcall("glfwCreateWindow",
            FunctionDescriptor.of(ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS));

    /** {@code void glfwDestroyWindow(GLFWwindow*)}. */
    public static final MethodHandle GLFW_DestroyWindow = downcall("glfwDestroyWindow",
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));

    /** {@code void glfwPollEvents(void)}. */
    public static final MethodHandle GLFW_PollEvents = downcall("glfwPollEvents",
            FunctionDescriptor.ofVoid());

    /** {@code int glfwWindowShouldClose(GLFWwindow*)}. */
    public static final MethodHandle GLFW_WindowShouldClose = downcall("glfwWindowShouldClose",
            FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS));

    /**
     * {@code id glfwGetCocoaWindow(GLFWwindow*)}. Returns the {@code NSWindow}
     * cast to {@code void*}. Borrowed — GLFW owns the lifetime.
     */
    public static final MethodHandle GLFW_GetCocoaWindow = downcall("glfwGetCocoaWindow",
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS));

    /** {@code void glfwGetWindowSize(GLFWwindow*, int* w, int* h)}. */
    public static final MethodHandle GLFW_GetWindowSize = downcall("glfwGetWindowSize",
            FunctionDescriptor.ofVoid(
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));

    /** {@code void glfwGetWindowPos(GLFWwindow*, int* x, int* y)}. */
    public static final MethodHandle GLFW_GetWindowPos = downcall("glfwGetWindowPos",
            FunctionDescriptor.ofVoid(
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));

    /** Unused-but-typed placeholder so callers can hold a NULL window. */
    public static final MemorySegment NULL_WINDOW = MemorySegment.NULL;
}
