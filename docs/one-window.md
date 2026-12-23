# One window, and no OpenGL behind it

The window SDL owns draws the world, the HUD, the hand, the clouds and the sky. The game's own
GLFW window still exists, still takes the keyboard and the mouse, and still rasterises every frame
into a surface nobody looks at. The goal is one window that the player sees, one input path, and no
GL work left in the process.

This is written before the work so the order is not re-derived, and each stage has its own
measurement.

## What the engine allows

1. **GLFW's key state cannot be written from outside.** GLFW keeps a per-window key array that its
   own event callback updates; there is no injection API. So forwarding SDL events to vanilla's
   callbacks is not enough - anything that polls (`InputConstants.isKeyDown`) would still see
   nothing held.
2. **`InputConstants.isKeyDown(Window, int)` is `public static`.** That is the single place every
   polled key goes through - `KeyboardInput` for movement, `KeyMapping.isDown` for binds. One
   `@Inject` at its head that answers from the SDL window when the window is the game's window
   replaces GLFW's key state wholesale.
3. **The event-shaped callbacks are private**: `KeyboardHandler.keyPress(long, int, KeyEvent)` and
   `MouseHandler.onButton(long, MouseButtonInfo, int)` / `onMove(long, double, double)` are private
   in 1.21.11, and their arguments are records (`net.minecraft.client.input.KeyEvent`,
   `MouseButtonInfo`). An accessor mixin (`@Invoker`) is the way in; a mixin on
   `MouseHandler.handleAccumulatedMovement` that adds our relative deltas to its `accumulatedDX`/
   `accumulatedDY` is the way to look around without synthesising cursor positions.
4. **Our SDL window has no event pump at all today.** `SDL_PumpEvents` and `SDL_GetKeyboardState`
   are enough for keys and buttons (`SDL_GetRelativeMouseState` for motion); the event struct is
   only needed for text input and the scroll wheel, which can wait.
5. **Suppressing GL is a separate axis from windowing.** Every draw the game issues goes through
   `CommandEncoder`/`RenderPass` (GL-backed). Our captures - section meshes, entity submits, GUI
   meshes, cloud cells, the frame's matrices - are all taken on the *Java* side before those calls,
   so the draws can be turned into no-ops without starving the renderer of data.

## Stages

**Stage 0 - read the window's input (this is the probe that exists now).** Bind `SDL_PumpEvents`,
`SDL_GetKeyboardState`, `SDL_GetMouseState`, `SDL_GetRelativeMouseState`,
`SDL_SetWindowRelativeMouseMode`; log the held keys and the pointer delta once per second.
Pass when pressing W in *our* window prints "W down" in the log, and releasing it prints "W up" -
the log line is the only evidence that the SDL side works, and it fails when `SDL_PumpEvents` is
missing, which is the likely first mistake.

**Stage 1 - move the game's polling to our window.** `@Inject` at the head of
`InputConstants.isKeyDown`; when the window is the game's, answer from stage 0's array.
Pass: with the game's window covered but not hidden, W moves the player and E opens the inventory.
Fails if the SDL scancode to GLFW key mapping is wrong - the wrong letter moves, which is visible.

**Stage 2 - the edges.** Accessor mixins for `KeyboardHandler.keyPress` and `MouseHandler.onButton`,
plus the `handleAccumulatedMovement` mixin for looking around, `charTyped` and `onScroll` last.
Pass: a menu can be opened, clicked and typed in entirely from our window.

**Stage 3 - hide the game's window.** Set the GLFW window's Cocoa alpha to 0 (or order it out) once
stage 2 passes; our window stays in the same place with the same size.
Pass: the player plays with one visible window and no mouse cursor escaping.

**Stage 4 - stop the GL draws.** No-op `CommandEncoder`'s draws and presents behind a flag; the
captures keep running. Pass: the game's frame time collapses while our window's picture does not
change, and the process' GPU time falls with it - measured, not assumed.

## Risks

- Hiding the GLFW window before input works leaves a process nobody can drive. Stage 3 is last for
  that reason, and it is a flag.
- `SDL_SetWindowRelativeMouseMode` only takes effect while our window is focused; a click on the
  hidden window in stage 3 would take it away, which is why stage 3 sets the GLFW window not to be
  focusable as well.
- No-oping the encoder's draws may break the game's *own* logic where it reads back from a render
  target (screenshots, the map item). Those are the calls to leave alone in stage 4.
