package dev.thermite;

import dev.thermite.sdl.SdlGpuInput;

/**
 * The game's keyboard, answered from the window SDL owns.
 *
 * <p>GLFW keeps one key array per window and its own event callback is the only thing that
 * writes it, so a game polling GLFW answers "nothing held" no matter what another window
 * receives. There is no injection API. The way out is to stop asking GLFW: vanilla's polls
 * all pass through {@code InputConstants.isKeyDown(Window, int)}, and a mixin there answers
 * from {@link SdlGpuInput} instead when the window asked about is the game's.
 *
 * <p>The mapping is by <em>physical</em> key, which is what both sides mean. SDL reports USB
 * HID usage codes and calls them scancodes; GLFW reports its own {@code GLFW_KEY_*} numbers.
 * Vanilla binds keys as GLFW numbers, so the table is GLFW to SDL, one row per key it is
 * worth answering for. A key missing from the table reads as not held, which is the safe
 * direction: a bind that does nothing, rather than a bind that fires on its own.
 */
public final class SdlInputBridge {

    /** The window's input, or null when the window is not up or the bridge is off. */
    private static volatile SdlGpuInput input;
    private static volatile boolean enabled;
    private static int answered;
    private static int hits;

    private SdlInputBridge() {}

    /** Starts answering the game's key polls from {@code source}. */
    public static void install(SdlGpuInput source) {
        input = source;
        enabled = source != null;
    }

    /** Stops answering; the game's polls go back to GLFW. */
    public static void uninstall() {
        enabled = false;
        input = null;
    }

    /** Whether the bridge is in charge of the game's key polls. */
    public static boolean active() {
        return enabled && input != null;
    }

    /**
     * Whether a GLFW key is held, as the SDL window last saw it.
     *
     * @param glfwKey a {@code GLFW_KEY_*} value
     */
    public static boolean held(int glfwKey) {
        SdlGpuInput source = input;
        if (source == null) {
            return false;
        }
        answered++;
        int scancode = scancodeOf(glfwKey);
        if (scancode < 0) {
            return false;
        }
        boolean down = source.held(scancode);
        if (down) {
            hits++;
        }
        return down;
    }

    /**
     * How many polls the bridge answered and how many of them were "held", for the progress
     * line. A run where the count of held answers stays at zero is a run where the keys are
     * not arriving, which is a different fault from a mapping that is wrong.
     */
    public static String describe() {
        return answered + " key polls answered, " + hits + " held";
    }

    /**
     * Whether the game's own poll really comes here, asked of the game rather than assumed.
     *
     * <p>Installs into a live window, then asks `InputConstants.isKeyDown` about a key nothing
     * is bound to and nothing is holding. If the mixin is in place the question arrives at
     * {@link #held} and the answered count rises by one; if it is not, GLFW answers instead and
     * the count does not move - which is the difference between "no key was pressed" and
     * "the window's keys never reach the game", two faults that look identical in a frame.
     *
     * @param window the game's window, the one the mixin recognises
     */
    public static String selfCheck(com.mojang.blaze3d.platform.Window window) {
        if (!active() || window == null) {
            return "not installed";
        }
        int before = answered;
        // GLFW_KEY_MENU: a real key code that no default bind uses.
        com.mojang.blaze3d.platform.InputConstants.isKeyDown(window, 348);
        return answered > before
                ? "PASSED - the game's poll of GLFW_KEY_MENU was answered by the SDL window"
                : "FAILED - the game's poll went to GLFW, so the mixin is not in the way";
    }

    /** GLFW key to SDL scancode, or -1 for a key this table does not carry. */
    public static int scancodeOf(int glfwKey) {
        // Letters and digits: GLFW uses the ASCII uppercase letter and the digit itself, SDL
        // numbers the physical keys 4..29 for A..Z and 30..39 for 1..9 then 0.
        if (glfwKey >= 'A' && glfwKey <= 'Z') {
            return 4 + (glfwKey - 'A');
        }
        if (glfwKey >= '1' && glfwKey <= '9') {
            return 30 + (glfwKey - '1');
        }
        if (glfwKey == '0') {
            return 39;
        }
        if (glfwKey >= GLFW_F1 && glfwKey <= GLFW_F12) {
            return 58 + (glfwKey - GLFW_F1);
        }
        if (glfwKey >= GLFW_KP_0 && glfwKey <= GLFW_KP_9) {
            // SDL numbers the keypad 1..9 first and 0 last.
            return glfwKey == GLFW_KP_0 ? 98 : 89 + (glfwKey - GLFW_KP_0 - 1);
        }
        for (int[] row : OTHERS) {
            if (row[0] == glfwKey) {
                return row[1];
            }
        }
        return -1;
    }

    // GLFW key constants, repeated here so the mapping can be read without a window.
    private static final int GLFW_F1 = 290;
    private static final int GLFW_F12 = 301;
    private static final int GLFW_KP_0 = 320;
    private static final int GLFW_KP_9 = 329;

    /** GLFW key, SDL scancode. */
    private static final int[][] OTHERS = {
            {32, 44},       // SPACE
            {39, 52},       // APOSTROPHE
            {44, 54},       // COMMA
            {45, 45},       // MINUS
            {46, 55},       // PERIOD
            {47, 56},       // SLASH
            {48, 39},       // 0 (also handled above)
            {59, 51},       // SEMICOLON
            {61, 46},       // EQUAL
            {91, 47},       // LEFT_BRACKET
            {92, 49},       // BACKSLASH
            {93, 48},       // RIGHT_BRACKET
            {96, 53},       // GRAVE_ACCENT
            {256, 41},      // ESCAPE
            {257, 40},      // ENTER
            {258, 43},      // TAB
            {259, 42},      // BACKSPACE
            {260, 73},      // INSERT
            {261, 76},      // DELETE
            {262, 79},      // RIGHT
            {263, 80},      // LEFT
            {264, 81},      // DOWN
            {265, 82},      // UP
            {266, 75},      // PAGE_UP
            {267, 78},      // PAGE_DOWN
            {268, 74},      // HOME
            {269, 77},      // END
            {280, 57},      // CAPS_LOCK
            {281, 71},      // SCROLL_LOCK
            {283, 70},      // PRINT_SCREEN
            {284, 72},      // PAUSE
            {330, 99},      // KP_DECIMAL
            {331, 84},      // KP_DIVIDE
            {332, 85},      // KP_MULTIPLY
            {333, 86},      // KP_SUBTRACT
            {334, 87},      // KP_ADD
            {335, 88},      // KP_ENTER
            {340, 225},     // LEFT_SHIFT
            {341, 224},     // LEFT_CONTROL
            {342, 226},     // LEFT_ALT
            {343, 227},     // LEFT_SUPER
            {344, 229},     // RIGHT_SHIFT
            {345, 228},     // RIGHT_CONTROL
            {346, 230},     // RIGHT_ALT
            {347, 231},     // RIGHT_SUPER
    };
}
