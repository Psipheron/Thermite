package dev.thermite;

/**
 * What to call this renderer in the places the game names its own.
 *
 * <p>The debug screen asks the GL device for a backend name and a version, and would say
 * "OpenGL 4.1" while the picture on screen is a Metal frame drawn by this backend. One name, one
 * version, in one place, so the two callers cannot drift.
 *
 * <p>Claiming the renderer is tied to the window that is actually presenting this frame: with the
 * SDL-owned window the game's own frame is still on screen beside ours and GLFW's name is still
 * true for that half; with the claimed window it is not.
 */
public final class ThermiteIdentity {

    /** The name the debug screen shows for the backend. */
    public static final String NAME = "Thermite (SDL_GPU)";

    /** The version, and the graphics API SDL_GPU is driving on this platform. */
    public static final String VERSION_AND_BACKEND = "0.0.1-beta Metal";

    private static volatile boolean claimsRenderer;

    private ThermiteIdentity() {}

    /** Whether this renderer is the one whose frames the player sees. */
    public static boolean claimsRenderer() {
        return claimsRenderer;
    }

    public static void claimsRenderer(boolean on) {
        claimsRenderer = on;
    }
}
