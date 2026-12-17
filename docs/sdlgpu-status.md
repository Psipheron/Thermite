# SDL_GPU status: what works, what is proven, and what is next

Records where the SDL_GPU backend actually stands, what each claim rests on, and
the one decision that blocks the next step. Written so the next session starts
from evidence rather than re-deriving it — including two conclusions that were
wrong and are recorded precisely so they are not repeated.

## What is built

Two source sets, split by Loom's `splitEnvironmentSourceSets()`:

- `src/main/java/dev/thermite/sdl/` — the backend. No Minecraft dependency, so
  the smoke test can run in a plain JVM.
- `src/client/java/dev/thermite/` — the mod. Minecraft-facing only.

The backend, bottom up:

- `SdlNative` (1800 lines) — every FFM downcall, `SIZEOF_*` struct constants,
  and helpers for the FFM footguns (`setBoolProp`, `readCString`, `readError`).
- `NativeLibraries` — finds and loads `libSDL3.dylib`. Lazy and non-throwing at
  class-init, so "SDL3 not installed" is a diagnostic rather than a crash.
- Resource wrappers: `SdlGpuDevice`, `SdlGpuWindow`, `SdlGpuBuffer`,
  `SdlGpuTexture`, `SdlGpuSampler`, `SdlGpuShader`, `SdlGpuGraphicsPipeline`,
  `SdlGpuTransferBuffer`.
- Recording wrappers: `SdlGpuCommandBuffer`, `SdlGpuRenderPass`, `SdlGpuCopyPass`.
- Abstractions extracted from the smoke test: `SdlGpuMatrix`, `SdlGpuUpload`,
  `SdlGpuMesh`, `SdlGpuSwapchain`.
- Scene: `SdlGpuCubeScene` (geometry + MSL source, no SDL types) and
  `SdlGpuCubeRenderer` (owns GPU resources, draws one frame into a swapchain
  frame or a caller-supplied pass).

`SdlGlfw` holds the GLFW bindings and is referenced **only** by the standalone
tests. See "Two things we got wrong" below for why that separation is
load-bearing rather than tidy.

## What is proven, and how

Each claim below has a command that reproduces it. Where the evidence is weak
that is stated, not glossed.

**1. The rendering path itself works.** `./gradlew runSmokeTest` opens an
800×600 GLFW window and renders a rotating, textured, depth-tested cube for 600
frames via Metal. Confirmed visually as well as by exit code.

**2. FFI struct layouts match SDL 3.4.14.** `tools/check-ffi.sh` compiles
`tools/probe.c` against the installed headers, dumps `sizeof` + `offsetof` for
25 structs and 152 fields, and diffs that against the constants in
`SdlNative.java`. Current result:

```
PASS: 25 sizeof + 106 offset checks match (0 warning(s))
```

Under-allocation is an error; over-allocation is a warning. The checker was
sabotage-tested (lowering a `SIZEOF_*` produced `UNDER-ALLOCATION`; permuting
`SDL_GPUDepthStencilState` offsets produced three `WRONG SLOT` errors) — a
checker that has never failed is not evidence that it works. **Re-run it after
touching any struct constant.**

**3. SDL_GPU works inside the Minecraft JVM.** `./gradlew runClient` logs:

```
Thermite: SDL3 3.4.14 (loaded)
Thermite: window id=0x… NSWindow*=0x… size=1708x960
Thermite: SDL video init ok, SDL_GPU device ok (metal, depth D32_FLOAT)
Thermite: probe PASSED — SDL_GPU can see the game window and create a Metal device.
```

This proves library load, `SDL_Init(VIDEO)`, window-handle conversion, and
device creation. It deliberately does **not** claim the window (see "blocked
on" below).

**4. The full swapchain path runs in-process, and pixels are correct.**
`./gradlew runClient -PthermiteDemoWindow` renders into a window SDL allocates
itself, then reads the result back:

```
Thermite: window demo — device=metal swapchainFormat=12 drawable=1280x960
Thermite: window demo — presented 60 of 60 frames
Thermite: window demo PASSED — 60 frames presented, swapchain 1280x960,
          12 triangles, readback 3 distinct colours (#E59966, #FFFFFF, #1010E0)
```

Those three colours decode (as BGRA bytes) to exactly the three scene inputs:
`#E59966` → RGB(102,153,230) = the sky-blue clear `(0.4, 0.6, 0.9)`;
`#FFFFFF` = the white checkerboard texel; `#1010E0` → RGB(224,16,16) = the red
checkerboard texel. So the cube genuinely rasterized — background plus both
sampled texture colours.

The readback renders into an offscreen `COLOR_TARGET` texture rather than the
swapchain, because the swapchain image you would get is whichever one is handed
out next, not necessarily the frame just drawn.

**5. The mod never loads a second GLFW.** `vmmap` on the live client shows one
`libglfw` (LWJGL's, under `lwjgl_henry/3.3.3-snapshot/arm64/`) and one
`libSDL3`. The log contains zero `objc[` duplicate-class warnings, and after the
demo Minecraft keeps rendering the world with no GL errors.

**What none of this proves.** That the SDL-owned demo window is *visible*. The
readback proves correct pixels were produced; `SDL_ShowWindow` gives the window
a chance to appear, but no one has confirmed the cube on a screen for the
in-game demo (unlike the smoke test, which was eyeballed). Treat visibility of
the in-game window as unverified.

## Two things we got wrong

Both are recorded because each was a plausible-looking result that was not
evidence.

**GLFW symbol detection via `loaderLookup` does not work.** The first design put
GLFW handles alongside SDL's and tried to detect Minecraft by asking whether
`glfwInit` resolved through `SymbolLookup.loaderLookup()`. It does not: LWJGL
loads its natives `RTLD_LOCAL`, so their symbols are deliberately invisible to
the loader lookup. Detection fell through to the Homebrew branch, dlopen'd a
second `libglfw`, and produced duplicate Objective-C class warnings for
`GLFWHelper`, `GLFWApplicationDelegate`, `GLFWWindowDelegate`, `GLFWContentView`
and `GLFWWindow`. The fix was structural — move the handles into `SdlGlfw`,
which only the standalone tests reference — rather than a better runtime probe.

**"presented N of N frames" is not evidence of anything visible.** An earlier
version of the in-game demo logged `PASSED — presented 120 of 120 frames` and
was reported as success. It counted successful
`SDL_AcquireGPUSwapchainTexture` calls, and a hidden, occluded, or
already-destroyed window still hands back swapchain textures. Worse, that
version never called `SDL_ShowWindow`: SDL3 sets `SDL_WINDOW_HIDDEN` on every
window it creates, so the window was likely never mapped at all, and the whole
run lasted about a second before `try`-with-resources destroyed it. The lesson
is now encoded as a rule: **a pass criterion must be something that can
plausibly fail for the reason under test.** Hence the pixel readback above.

## Blocked on: Minecraft's own window

Everything up to "draw into a window we own" works. Drawing into *Minecraft's*
window is the next step and cannot be done the obvious way.

`SDL_ClaimWindowForGPUDevice` → `METAL_INTERNAL_CreateSwapchain` →
`SDL_Metal_CreateView`, which allocates an `SDL3_cocoametalview` with
`wantsLayer = YES` and adds it as a **subview** of the window's content view.
Two consequences:

- Good: `hitTest:` is overridden to return nil, so mouse and keyboard input
  still reach the game.
- Bad: in AppKit, setting `wantsLayer` on a subview makes the whole ancestor
  chain layer-backed — including the content view that Minecraft's
  `NSOpenGLContext` draws into. A raw `NSOpenGLContext` on a layer-backed view
  typically stops compositing, so the likely outcome is the game's own
  rendering going black for the rest of the session. There is no known reliable
  way to undo it (`wantsLayer = NO` afterwards is untested).

Checked and *not* a problem: `SDL_Init(SDL_INIT_VIDEO)` inside the game does not
hijack GLFW's event handling. `Cocoa_RegisterApp` only calls `setDelegate:` if
`NSApp` has none, and `s_bShouldHandleEventsInSDLApplication` stays false when
`NSApp` is already non-nil.

The open question is a strategy, not a flag. The realistic shapes:

1. **Render offscreen, composite into Minecraft's GL frame.** Draw the scene
   into a Metal texture, read it back or share it, and blit it with
   Minecraft's existing GL path. Avoids touching the content view's layer
   entirely. Costs a full-frame copy per frame, but is reversible and does not
   risk the game's rendering.
2. **Present to a child window / overlay** owned by SDL, positioned over
   Minecraft's content view. Side-steps the layer conflict because the Metal
   layer lives on a separate `NSWindow`.
3. **Replace GL wholesale** for the whole frame. Correct long-term, far larger
   than a probe, and requires owning the display loop.

Option 1 is the smallest reversible experiment and is the recommended next
move. Whichever is chosen, the acceptance criterion should be a pixel readback
plus an "Minecraft still renders" check, not a frame count.

## Other known gaps

- **`fabric.mod.json` declares `"java": ">=21"` but the build targets release
  25** (`build.gradle`), so the classes are version 69 and will not load on 21.
  The metadata is wrong, not the build. Fix when packaging.
- **Native libraries are loaded from hardcoded Homebrew paths**
  (`/opt/homebrew/lib/libSDL3.dylib`, and GLFW the same). Fine for a dev
  machine; the mod needs bundled natives before it can ship.
- **The demo is gated off by default** (`-PthermiteDemoWindow`) because it
  occupies the client thread for a couple of seconds including a blocking GPU
  fence wait for the readback. Not acceptable for normal play.
- **The demo's `SDL_ShowWindow` path is unverified visually.** See above.
- **`SdlGpuCommandBuffer.waitForFence` blocks the render thread.** Fine for a
  diagnostic readback; not for a steady-state path.
- `SdlGpuHardcodeTriangleTest` and `SdlGpuClearOnlyTest` are leftover v9
  debugging entry points (`runHardcodeTriangle`, `runClearOnly`). They still
  compile and are occasionally useful for bisecting, but nothing depends on
  them.

## Commands

```bash
./gradlew compileJava compileClientJava      # both source sets
./gradlew runSmokeTest                       # 600-frame cube, GLFW window, exit 0
./gradlew runClient                          # probe only; safe, read-only
./gradlew runClient -PthermiteDemoWindow     # SDL-owned window + pixel readback
tools/check-ffi.sh                           # struct layout audit vs SDL3 headers
```
