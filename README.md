# thermite

A non-OpenGL rendering backend for Minecraft Java Edition.

This repository was restarted in December 2026 from a previous bgfx-based
implementation. The bgfx integration and its supporting GLSL/MSL pipeline were
moved to `reference/` for reading, not as active code. See `reference/README.md`
for what is in there and how to reuse it.

## Status

**v9 SDL_GPU scaffolding in progress.** The renderer plan is the SDL_GPU build
below; what's wired so far is just enough of the FFM surface to render an
indexed, depth-tested, rotating cube inside a GLFW window on macOS via
JDK 25's final `java.lang.foreign`. The smoke test is
`dev.thermite.sdl.SdlGpuSmokeTest` — run it with `./gradlew runSmokeTest`
to see the cube. Nothing is wired into Minecraft yet; the mod still renders
nothing in-game.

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

- `src/main/java/dev/thermite/sdl/` — SDL_GPU scaffolding via JDK 25 FFM.
  Everything below the renderer: the smoke test plus the FFM bindings
  (`SdlNative`) and thin resource wrappers (`SdlGpuDevice`, `SdlGpuWindow`,
  `SdlGpuBuffer`, `SdlGpuTexture`, `SdlGpuShader`, `SdlGpuGraphicsPipeline`,
  `SdlGpuCommandBuffer`, `SdlGpuRenderPass`, `SdlGpuCopyPass`,
  `SdlGpuTransferBuffer`). No Minecraft integration yet.
- `reference/` — the previous bgfx-era work. Read-only, not compiled.

`docs/frame-hitches.md` survives from the previous iteration because it is
renderer-agnostic; everything else under `docs/` was bgfx-era and now lives
under `reference/docs-bgfx-era/`.

## Build

```bash
./gradlew build              # compile src/main/, produce the mod jar
./gradlew runSmokeTest       # run dev.thermite.sdl.SdlGpuSmokeTest — opens
                             # an 800x600 GLFW window and renders a rotating
                             # pink cube via Metal; exit 0 on success
```

JDK 25 is required (the SDL_GPU path uses `java.lang.foreign`, final since
JDK 22 / JEP 454). Homebrew's `libSDL3` and `libglfw` are loaded from
`/opt/homebrew/lib` at runtime — see the hardcoded-paths note in
`SdlNative.java` until the production native-bundling work lands.

## Licence

MIT — see `LICENSE`. `THIRD_PARTY_NOTICES.md` from the bgfx era is in
`reference/docs-bgfx-era/` and will be rewritten when we know what the new
build actually ships.
