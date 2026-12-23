package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static dev.thermite.sdl.SdlNative.*;

/**
 * The keyboard and the pointer as the window SDL owns sees them.
 *
 * <p>SDL3 keeps one array of held keys per pump, indexed by USB HID scancode, and hands
 * out the pointer's motion as a delta. Both are read here once per frame and nowhere
 * else, because both are snapshots: the array is overwritten by the next pump, and the
 * relative motion is cleared by the read.
 *
 * <p>This is the raw half of taking the game's input away from GLFW. GLFW's key state
 * is per-window and can only be written by GLFW's own event callback, so a game that
 * asks GLFW what is held will keep answering "nothing" no matter what arrives at an
 * SDL window; {@link #held(int)} is the state an answer has to come from instead.
 */
public final class SdlGpuInput implements AutoCloseable {

    /** {@code SDL_SCANCODE_COUNT}: the length of the array SDL returns. */
    public static final int SCANCODE_COUNT = 512;

    /** {@code SDL_BUTTON_LEFT}, {@code _MIDDLE}, {@code _RIGHT}. */
    public static final int BUTTON_LEFT = 1;
    public static final int BUTTON_MIDDLE = 2;
    public static final int BUTTON_RIGHT = 3;

    private final MemorySegment window;
    private final Arena arena;
    private final MemorySegment statePointer;
    private final MemorySegment count;
    private final MemorySegment mouseX;
    private final MemorySegment mouseY;
    private final MemorySegment positionX;
    private final MemorySegment positionY;

    private boolean[] held = new boolean[SCANCODE_COUNT];
    private int buttons;
    private float deltaX;
    private float deltaY;
    private float positionXValue;
    private float positionYValue;
    private int pumps;
    private boolean closed;

    private SdlGpuInput(MemorySegment window) {
        this.window = window;
        this.arena = Arena.ofConfined();
        this.statePointer = arena.allocate(ValueLayout.ADDRESS);
        this.count = arena.allocate(ValueLayout.JAVA_INT);
        this.mouseX = arena.allocate(ValueLayout.JAVA_FLOAT);
        this.mouseY = arena.allocate(ValueLayout.JAVA_FLOAT);
        this.positionX = arena.allocate(ValueLayout.JAVA_FLOAT);
        this.positionY = arena.allocate(ValueLayout.JAVA_FLOAT);
    }

    /**
     * Binds to a window's input. Does not pump: the first {@link #poll()} does, and
     * a caller that never polls costs nothing.
     */
    public static SdlGpuInput create(SdlGpuWindow window) {
        if (window == null) {
            throw new NullPointerException("window");
        }
        return new SdlGpuInput(window.handle());
    }

    /**
     * Drains the platform queue and takes this frame's snapshot: which scancodes are
     * held, which buttons are down, and how far the pointer moved since the last call.
     *
     * <p>The pump is the load-bearing part. {@code SDL_GetKeyboardState} reads a table
     * that {@code SDL_PumpEvents} fills, so without it the array is all zeroes forever
     * - and so is the motion, since the delta is measured from the last pump.
     */
    public void poll() throws Throwable {
        if (closed) {
            return;
        }
        SDL_PumpEvents.invokeExact();

        MemorySegment array = (MemorySegment) SDL_GetKeyboardState.invokeExact(statePointer);
        int keys = count.get(ValueLayout.JAVA_INT, 0);
        if (!array.equals(MemorySegment.NULL) && keys > 0) {
            if (held.length != keys) {
                held = new boolean[keys];
            }
            MemorySegment state = array.reinterpret(keys);
            for (int i = 0; i < keys; i++) {
                held[i] = state.get(ValueLayout.JAVA_BOOLEAN, i);
            }
        }

        int mask = (int) SDL_GetMouseState.invokeExact(positionX, positionY);
        positionXValue = positionX.get(ValueLayout.JAVA_FLOAT, 0);
        positionYValue = positionY.get(ValueLayout.JAVA_FLOAT, 0);
        // The same read again, as a delta: SDL clears the relative position when it is read, so
        // the two calls are not the same question asked twice.
        mask |= (int) SDL_GetRelativeMouseState.invokeExact(mouseX, mouseY);
        deltaX = mouseX.get(ValueLayout.JAVA_FLOAT, 0);
        deltaY = mouseY.get(ValueLayout.JAVA_FLOAT, 0);
        buttons = mask;
        pumps++;
    }

    /**
     * Whether this window has the keyboard as of the last {@link #poll()}.
     *
     * <p>SDL reports no keys for a window that does not have focus, so "nothing held" from a
     * window without focus says nothing about the input path; it says the window was not
     * clicked.
     */
    public boolean focused() {
        try {
            MemorySegment focused = (MemorySegment) SDL_GetKeyboardFocus.invokeExact();
            return !focused.equals(MemorySegment.NULL) && focused.address() == window.address();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Where this window is on the desktop, in points: x, y, width, height, or null when SDL
     * cannot say.
     *
     * <p>For the log, and for reasoning about which window a pointer position belongs to: SDL
     * reports positions relative to this window, so a cursor over another window arrives as a
     * coordinate outside these bounds.
     */
    public int[] geometry() {
        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment x = tmp.allocate(ValueLayout.JAVA_INT);
            MemorySegment y = tmp.allocate(ValueLayout.JAVA_INT);
            MemorySegment w = tmp.allocate(ValueLayout.JAVA_INT);
            MemorySegment h = tmp.allocate(ValueLayout.JAVA_INT);
            if (!(boolean) SDL_GetWindowPosition.invokeExact(window, x, y)
                    || !(boolean) SDL_GetWindowSize.invokeExact(window, w, h)) {
                return null;
            }
            return new int[] {x.get(ValueLayout.JAVA_INT, 0), y.get(ValueLayout.JAVA_INT, 0),
                    w.get(ValueLayout.JAVA_INT, 0), h.get(ValueLayout.JAVA_INT, 0)};
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Asks for this window to be raised and given the keyboard.
     *
     * <p>Only the window server can decide that, so the return value is the request rather than
     * the outcome: {@link #focused()} is the outcome, asked afterwards.
     */
    public boolean raise() {
        if (closed) {
            return false;
        }
        try {
            return (boolean) SDL_RaiseWindow.invokeExact(window);
        } catch (Throwable t) {
            return false;
        }
    }

    /** How many scancodes the last poll could report on. */
    public int heldCount() {
        return held.length;
    }

    /** Whether an SDL scancode is held as of the last {@link #poll()}. */
    public boolean held(int scancode) {
        return scancode >= 0 && scancode < held.length && held[scancode];
    }

    /** The pointer's button mask as of the last poll: bit 0 left, 1 middle, 2 right. */
    public int buttons() {
        return buttons;
    }

    /** Whether a {@code SDL_BUTTON_*} is down. */
    public boolean button(int button) {
        return (buttons & (1 << (button - 1))) != 0;
    }

    /**
     * The pointer's position in window points as of the last poll.
     *
     * <p>What a menu needs: a click is a button edge *at* a position, and vanilla turns a
     * click into {@code Screen.mouseClicked(x, y, button)} from the position it was last told
     * about. Without this the menu would receive clicks at the middle of the screen.
     */
    public float mouseX() {
        return positionXValue;
    }

    public float mouseY() {
        return positionYValue;
    }

    /** The pointer motion since the previous poll, in window points. */
    public float deltaX() {
        return deltaX;
    }

    public float deltaY() {
        return deltaY;
    }

    /**
     * Locks or frees the pointer for this window. Relative mode is what makes
     * {@link #deltaX()} the whole of the aim; without it the pointer leaves the window
     * and the deltas stop.
     */
    public void relativeMouse(boolean enabled) throws Throwable {
        if (closed) {
            return;
        }
        SDL_SetWindowRelativeMouseMode.invokeExact(window, enabled);
    }

    /** How many times the state has been pumped, for the progress line. */
    public int polls() {
        return pumps;
    }

    /** The keys held, by the names SDL gives them, for a log line. */
    public String describeHeld() {
        StringBuilder out = new StringBuilder();
        for (int scancode = 0; scancode < held.length; scancode++) {
            if (!held[scancode]) {
                continue;
            }
            if (out.length() > 0) {
                out.append(", ");
            }
            out.append(scancodeName(scancode));
        }
        return out.length() == 0 ? "nothing held" : out.toString();
    }

    /** SDL's own name for a scancode, or its number when SDL has none. */
    public static String scancodeName(int scancode) {
        try {
            MemorySegment name = (MemorySegment) SDL_GetScancodeName.invokeExact(scancode);
            String text = readCString(name, 64);
            return text.startsWith("(") ? "scancode " + scancode : text;
        } catch (Throwable t) {
            return "scancode " + scancode;
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        arena.close();
    }
}
