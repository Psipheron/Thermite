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

## What stage 1 found: two event loops, one queue

The probe answers were unambiguous, and they are not the answers the plan expected. With the
window focused, the game polling (`polls 393`), a world on screen and no menu open:

```
input state — window focused, keys held 0, pointer 0, grabbed true, screen none, relative false, polls 393
input state — window NOT focused, keys held 0, pointer 0, grabbed true, screen none, relative false, polls 446
```

`SDL_GetKeyboardState` reports nothing held however hard a key is pressed, and SDL never reports
the pointer either, while SDL's *window* calls - show, raise, geometry, focus - all work and its
clicks were being seen. The likeliest cause is that there are two consumers of one queue: on macOS
a window's events are drained from the application's `NSEvent` queue, Minecraft's loop calls
`glfwPollEvents` every frame, and GLFW's pump takes the events before SDL's does. SDL sees the
window because it created it, and loses the events because it does not own the pump.

If that is right, no amount of forwarding fixes it: the game's own window is the only one whose
keyboard reaches the game, because GLFW is the only thing reading that queue.

**So the next attempt should go the other way round**: take the game's own `NSWindow` and draw into
it (`SdlGpuDevice.claimWindow(nswindow)`, which exists and is unused), keeping GLFW's input exactly
as it is - one window, native input, native cursor, native resize - and then stop the GL draws
(stage 4) so the GL context has nothing left to present. That is both "one window" and "no OpenGL
behind it", and it does not need a scancode table, an event bridge or an accessor mixin. The risks
are on the rendering side and are worth writing down before starting:

1. `SDL_ClaimWindowForGPUDevice` attaches a `CAMetalLayer` to the adopted window's content view. If
   that replaces the view's layer rather than adding a sublayer, the GL context cannot present. That
   may be fine (stage 4 stops GL presenting anyway) or it may abort the game's frame - one run says
   which.
2. The window's drawable size is the game's, including its retina scale and its resize behaviour;
   the swapchain has to follow it rather than the fixed 854x480 this window uses.
3. Until stage 4, both renderers draw into the same window and whichever presents last wins. That
   is a flicker to expect, not a fault, while the GL draws are still there.

The stage 1 code (poll, `InputConstants` mixin, key edges, pointer forwarding, relative mode) stays
in the tree behind `-PthermiteInput` as the record of what was tried and what it measured.

## Done: the game's own window, with the GL draws dropped

`-PthermiteClaimWindow` builds the SDL window handle around GLFW's `NSWindow`
(`SdlGpuDevice.claimWindow(nswindow)`) and presents into it. One run:

```
drawing into the game's own window (NSWindow 7b537c8500) rather than one SDL created
GL draws dropped, 2759 presents dropped
2760 frames (2760 presented, 0 skipped)
55 fps, 18 ms per frame
```

The reference frame from that run is the whole world - terrain, entities, particles, the HUD,
the sun's glow - presented into the window the game owns, while every one of the game's own 2759
draws and presents was dropped before reaching GL. The frame's size follows the game's window
rather than the 854x480 this renderer used to ask for, because the swapchain is queried from the
window each frame.

What that settles: neither the window nor the GL rasterisation was load-bearing for the picture.
What it does not settle, and the next measurements: the game still clears, writes buffers and
uploads textures to feed captures it no longer draws; the window still has the game's title and its
cursor behaviour; and the SDL input bridge is dead weight on this path, because input never left
GLFW.

## The claimed window reported the wrong drawable size (fixed)

`claimWindow` asked for an SDL window around the game's `NSWindow` without the high-pixel-density
property the SDL-owned path has always set, so SDL answered for the window's *points*: an 854x480
swapchain for a 1708x960 drawable. With the property set, the same run reports

```
window=854x480 points at 533,300, drawable=1708x960 px
swapchain — present 1708x960 format B8G8R8A8_UNORM (built for 854x480, B8G8R8A8_UNORM),
            frame window 1708x960, gui scale 4, gui units 427x240
```

and the picture is the window's own size. The GUI needed no change: its projection is in GUI
units (427x240), which fill the target whatever size it is.

What is left after it: 31 fps, 33 ms a frame at 1708x960 against 18 ms at 854x480 - four times the
pixels, so part of that is simply fill - and a live heap of 1.17 GiB held after a collection with
the resident set steady at 1.3-1.5 GiB over a 90-second run rather than climbing. Those are the two
numbers the next session starts from: what the 1.17 GiB is, and where the 33 ms goes.

## The claimed window reports the wrong drawable size

First thing measured after claiming, and it is the resolution change that was seen:

```
window=854x480 points at 533,300, drawable=854x480 px
swapchain 854x480        (every progress line of the run)
```

The game's framebuffer is 1708x960 - its window is 854x480 *points* at 2x - but
`SDL_GetWindowSizeInPixels` answers **854x480** for the adopted window, not 1708x960. So the
swapchain, and every pipeline built for its size, is half the window. The presented image is scaled
by the compositor, and anything this renderer draws in the game's own pixel coordinates - the GUI
meshes, which arrive in the game's framebuffer space - lands at twice its size, off the bottom and
right of a half-size target. That is "a visible resolution change and then everything breaks", and
it is a number, not a guess.

What to do about it: query the drawable size from the layer rather than from SDL
(`SDL_GetWindowSizeInPixels` on an adopted window answers for the points SDL created it with), or
scale the GUI and viewport by the ratio between the frame's window size and the swapchain's. The
second is a mapping this renderer can compute from what it already has - `frame.windowWidth()` is
1708 and `swapchain.width()` is 854 - and it fixes the picture whether or not the first is fixed.

## Risks

- Hiding the GLFW window before input works leaves a process nobody can drive. Stage 3 is last for
  that reason, and it is a flag.
- `SDL_SetWindowRelativeMouseMode` only takes effect while our window is focused; a click on the
  hidden window in stage 3 would take it away, which is why stage 3 sets the GLFW window not to be
  focusable as well.
- No-oping the encoder's draws may break the game's *own* logic where it reads back from a render
  target (screenshots, the map item). Those are the calls to leave alone in stage 4.
