# thermite

A non-OpenGL rendering backend for Minecraft Java Edition.

This repository was restarted in December 2026 from a previous bgfx-based
implementation. The bgfx integration and its supporting GLSL/MSL pipeline were
moved to `reference/` for reading, not as active code. See `reference/README.md`
for what is in there and how to reuse it.

## Status

**v9 SDL_GPU scaffolding.** The renderer plan is the SDL_GPU build below. What
is wired is enough of the FFM surface to render an indexed, depth-tested,
textured, rotating cube on macOS via JDK 25's final `java.lang.foreign`, and to
prove that path works *inside* the running game.

What works today:

- `./gradlew runSmokeTest` — 800×600 GLFW window, rotating textured cube,
  600 frames. Standalone, no Minecraft.
- `./gradlew runClient` — read-only capability probe: SDL3 loads, video
  initialises, the game's `NSWindow*` is reachable, a Metal device is created.
- `./gradlew runClient -PthermiteDemoWindow` — opt-in: renders the cube into a
  window SDL owns and reads the pixels back to verify they are the expected
  scene colours.

What does not work yet: **drawing into Minecraft's own window.** Claiming it
would attach a `CAMetalLayer` to a view Minecraft draws into with an
`NSOpenGLContext`, which would likely break the game's rendering for the rest
of the session. Deciding how to cross that gap is the next task. The mod still
renders nothing in-game; the game keeps using OpenGL.

See `docs/sdlgpu-status.md` for what is proven and how, the two conclusions
that turned out to be wrong, and the options for the window conflict.

## Plan

Renderer: **SDL_GPU** (Metal / Vulkan / D3D12 via SDL3).

Shader pipeline (single artefact per shader, runtime picks the right format for
the platform):

```
Minecraft GLSL (vanilla)  /  Iris GLSL (when vendored)
  -> GlslPrep          #version 120 -> 450; loose uniforms into UBO; binding=
  -> shaderc           GLSL -> SPIR-V (lwjgl-shaderc)
  -> SPIRV-Cross       SPIR-V -> MSL | HLSL | GLSL (lwjgl-spvc)
  -> SPIRV-Cross       reflection -> uniform offsets + binding indices
  -> xcrun metal       MSL -> .metallib           [optional, macOS only]
  -> DXC               HLSL -> .dxil              [optional, Windows only]
  -> build/prewarm/    cache keyed on (asset, stage, defines, target backend)
```

Runtime: per-platform bytecode load — Metal: SPIR-V + .metallib cache, Vulkan:
SPIR-V, D3D12: SPIR-V + .dxil cache. Wire uniforms by SPIRV-Cross's reflection
output (byte offsets, binding indices) so we never hand-code `alphaTestRef` /
`modelViewMatrix` / `colortex0` mappings.

Iris support: when vanilla renders correctly, clone Iris into `vendor/iris/`
(gitignored), copy what we need into `src/iris/` with `SPVC_INTERFACE` /
SPIRV-Cross-rewrite glue, dual-license as MIT (ours) + LGPL-3 (Iris's, since
SPIRV-Cross and parts of Iris we modify are LGPL).

## Source layout

- `src/main/java/dev/thermite/sdl/` — the SDL_GPU backend via JDK 25 FFM. No
  Minecraft dependency, so it can be exercised from a plain JVM.
  - FFM surface: `SdlNative` (all downcalls + `SIZEOF_*` constants),
    `NativeLibraries` (loads `libSDL3`), `SdlGlfw` (GLFW, standalone tests only).
  - Resource wrappers: `SdlGpuDevice`, `SdlGpuWindow`, `SdlGpuBuffer`,
    `SdlGpuTexture`, `SdlGpuSampler`, `SdlGpuShader`, `SdlGpuGraphicsPipeline`,
    `SdlGpuTransferBuffer`.
  - Recording: `SdlGpuCommandBuffer`, `SdlGpuRenderPass`, `SdlGpuCopyPass`.
  - Building blocks: `SdlGpuMatrix`, `SdlGpuUpload`, `SdlGpuMesh`,
    `SdlGpuSwapchain`.
  - Scene: `SdlGpuCubeScene` (geometry + MSL, no SDL types),
    `SdlGpuCubeRenderer` (resources + draw).
  - Entry points: `SdlGpuSmokeTest` (`runSmokeTest`), plus two leftover v9
    bisecting tests (`runHardcodeTriangle`, `runClearOnly`).
- `src/client/java/dev/thermite/` — the mod, Minecraft-facing only.
  `ThermiteClient` (entrypoint), `SdlGpuDiagnostics` (read-only probe),
  `SdlGpuWindowDemo` (opt-in in-game render + pixel readback).
- `tools/` — the FFI layout audit (`check-ffi.sh`, `probe.c`, `ffiprobe.py`).
- `reference/` — the previous bgfx-era work. Read-only, not compiled.

`docs/sdlgpu-status.md` records what is proven and what is next.
`docs/frame-hitches.md` survives from the previous iteration because it is
renderer-agnostic; everything else under `docs/` was bgfx-era and now lives
under `reference/docs-bgfx-era/`.

## Build

```bash
./gradlew build                          # compile both source sets, produce the jar
./gradlew runSmokeTest                   # 800x600 GLFW window, rotating textured
                                         # cube via Metal; exit 0 on success
./gradlew runClient                      # probe only; safe and read-only
./gradlew runClient -PthermiteDemoWindow # opt-in: SDL-owned window + pixel readback
tools/check-ffi.sh                       # verify struct layouts vs SDL3 headers
```

JDK 25 is required (the SDL_GPU path uses `java.lang.foreign`, final since
JDK 22 / JEP 454, and `build.gradle` sets `release = 25`). Homebrew's `libSDL3`
and `libglfw` are loaded from `/opt/homebrew/lib` at runtime — see the
hardcoded-paths note in `NativeLibraries.java` until the production
native-bundling work lands.

## Licence

MIT — see `LICENSE`. `THIRD_PARTY_NOTICES.md` from the bgfx era is in
`reference/docs-bgfx-era/` and will be rewritten when we know what the new
build actually ships.
