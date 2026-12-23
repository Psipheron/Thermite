# thermite

A non-OpenGL rendering backend for Minecraft Java Edition.

This repository was restarted in December 2026 from a previous bgfx-based
implementation. The bgfx integration and its supporting GLSL/MSL pipeline were
moved to `reference/` for reading, not as active code. See `reference/README.md`
for what is in there and how to reuse it.

## Status

**v9 SDL_GPU — a whole Minecraft frame through Metal, in a window SDL owns.**
The renderer plan is the SDL_GPU build below. What is wired is enough of the FFM
surface to render an indexed, depth-tested, textured, rotating cube on macOS via
JDK 25's final `java.lang.foreign`, to prove that path works *inside* the running
game, and now to draw a complete frame — terrain, sky, sun and moon, weather,
entities, particles, clouds, HUD — from the game's own data, without GL.

What works today:

- `./gradlew runSmokeTest` — 800×600 GLFW window, rotating textured cube,
  600 frames. Standalone, no Minecraft.
- `./gradlew runOffscreenReadback` — renders the cube into an offscreen Metal
  texture with no window at all and asserts the downloaded pixels are the
  scene's colours. The composite's data path, tested without Minecraft.
- `./gradlew runOffscreenBenchmark` — times that path at 320×240, 720p and
  1080p, split into submit / wait / copy, plus the pipelined variant. The
  composite costs ~0.3 ms of render-thread time per frame at 1080p.
- `./gradlew runGlslPipeline` — the shader pipeline: compiles the cube's GLSL
  with shaderc to SPIR-V, reflects it, cross-compiles it with SDL_shadercross
  to MSL, renders with it, and checks the result matches the hand-written MSL
  shader. Needs `tools/build-shadercross.sh` run once.
- `./gradlew runVanillaShaderCensus` — takes every shader pair out of Minecraft's
  client jar, prepares it (`#moj_import` inlining, locations, descriptor sets,
  defines, `gl_VertexID` → `gl_VertexIndex`), and compiles both stages through
  shaderc → SDL_shadercross → `SDL_CreateGPUShader`. Currently 34 of 34 pairs
  (38 programs, counting define variants).
- `./gradlew runVanillaProgram` — takes `core/position_color` out of the client
  jar, builds a pipeline from its reflection, pushes vanilla's own
  `DynamicTransforms`/`Projection` uniform blocks, draws a triangle and checks the
  pixels: vertex colours, `ColorModulator` at its std140 offset, and each uniform
  block reaching its own slot.
- `./gradlew runVanillaTexturedProgram` — draws with `core/position_tex_color`:
  a sampler, a 2×2 texture and Minecraft's packed 24-byte vertex layout
  (position, UV0, normalised `UBYTE4` colour), with the pixels checked for the
  packed colour, the UV orientation and the sampler's filter.
- `./gradlew runVanillaBlockMesh` — draws indexed quads with `core/block` in
  Minecraft's real 32-byte block vertex (normal dropped as unused, `UV2` as an
  integer attribute, lightmap bound to the vertex stage), checking pixels.
- `./gradlew runMultiDraw` — draws several quads in one pass, each moved by its
  own pushed uniform, and counts how many pushes take effect: four, because
  SDL_GPU holds four per slot. That limit is why the whole-view pass bakes the
  per-section offset into the vertices instead.
- `./gradlew runClient -PthermiteWholeView` — opt-in, needs `prepareTestWorld`:
  draws every visible section with SDL_GPU at 854×480, reads the frame back,
  uploads it to a GL texture and blits it over the game's frame, verifying that a
  magenta border painted into the Metal image appears in the game's own
  framebuffer (22% of sampled pixels against 19% expected).
- `./gradlew runClient -PthermiteSectionDraw` — opt-in, needs `prepareTestWorld`
  first: uploads the game's block atlas to SDL_GPU and draws the captured
  chunk-section mesh with `core/terrain`, checking the atlas colours, the sampled
  pixels, the coverage mask, that `ChunkSection.ChunkPosition` moves the geometry
  by the expected number of pixels, and that the game's own view matrix,
  projection and camera put a section where a CPU projection of the same vertices
  says it goes.
- `./gradlew runClient` — read-only capability probe: SDL3 loads, video
  initialises, the game's `NSWindow*` is reachable, a Metal device is created.
- `./gradlew runClient -PthermiteDemoWindow` — opt-in: renders the cube into a
  window SDL owns and reads the pixels back to verify they are the expected
  scene colours.
- `./gradlew runClient -PthermiteComposite` — opt-in: renders the cube
  offscreen with Metal, downloads the pixels, and composites them into
  Minecraft's own GL frame as a GUI overlay, then verifies the result by
  grabbing the game's framebuffer and checking the overlay's rectangle.
- `./gradlew runClient -PthermiteWholeViewWindow` — opt-in, needs the world named
  by `-PthermiteTestWorld`: draws a whole frame — every visible section in all
  three vanilla layers, the sky fill and graded disc, the sun and moon, the
  weather, entities and block entities, particles, the clouds, and the game's HUD
  and screens — into a window SDL creates and claims, and presents it through that
  window's swapchain. Verified by rendering the identical scene offscreen and
  measuring a magenta corner marker, and by writing the game's own frame beside it
  (`run/thermite-sdl-window-frame.png` and `run/thermite-gl-frame.png`) so the two
  can be compared.
  - `-PthermiteClouds` — the clouds, decoded from the cells and `CloudInfo` block
    the game's own `CloudRenderer` builds (`CloudLayer`, `CloudCapture`), drawn
    after the terrain and before the weather, with vanilla's `TRANSLUCENT` blend.
    `-PthermiteCloudsMagenta` draws them magenta at full alpha, which is how "the
    pass draws at all" was told apart from "a white cloud on a blue sky is hard to
    see in a downscaled frame".
  - `-PthermiteSkyLayer` — the sun and moon, drawn after the clouds with the depth
    test on so a cloud does not paint them out and a hill still hides them.
  - `-PthermiteDebugLayers`, `-PthermiteLookUp`, `-PthermiteOpenInventory`,
    `-PthermiteReferenceFrame=N`, `-PthermiteEntityBudget=N`,
    `-PthermiteParticleSolid`, `-PthermiteParticleNoDepth` — the diagnostic
    switches the frame checks use.

The game still runs its own GL path in its own window: two windows, one world
drawn twice.

What does not work yet: **replacing the game's rendering.** The renderer draws a
frame of its own, but the game keeps drawing with OpenGL, in its own window, and
nothing routes its draws into the SDL pass yet. One thing stands between the window
and being *the* renderer:

- *The hand's placement.* The arm and the held item both reach the frame now — the
  arm as 48 vertices of `entity_translucent`, the item as 536 of
  `item_entity_translucent_cull`, drawn last with the depth test off as vanilla draws
  them — but they come out oversized and off the corner. The transform vanilla applies
  to a first-person item is not in the `ModelViewMat` the capture reads; it is in the
  `SubmitNodeStorage.ItemSubmit`'s own pose, which `ItemFeatureRenderer` consumes. The
  fix is a hook there, keyed on the submit's `ItemDisplayContext`; see
  `docs/next-hitboxes-and-clouds.md`.

What does work, and did not until recently: the frame a run writes is the frame the
window presented — the same `recordFrame` records both, in the swapchain's own format —
so a layer that is missing from the picture is missing from the window. The gizmo lines
that carry F3+B hitboxes reach the frame too.

Claiming Minecraft's window directly is deliberately still not done: it would
attach a `CAMetalLayer` to the view Minecraft draws into with an
`NSOpenGLContext`, which would likely break the game's rendering for the rest of
the session.

The measurement that matters for what comes next: on unified memory the GPU →
CPU → GPU round trip costs about a third of a millisecond per frame at 1080p,
because the frames are pipelined. SDL 3.4.14 has no API to hand a Metal texture
to another API, so there is no cheaper handoff available — and none is needed to
keep going. The transport is not the bottleneck; the missing renderer is.

See `docs/sdlgpu-status.md` for what is proven and how, the sixty-one conclusions
that turned out to be wrong (they are worth reading — most were "this must be how
vanilla does it" guesses that the game's own numbers contradicted), and what is
next.

## Plan

Renderer: **SDL_GPU** (Metal / Vulkan / D3D12 via SDL3).

Shader pipeline (single artefact per shader, runtime picks the right format for
the platform):

```
Minecraft GLSL (vanilla)  /  Iris GLSL (when vendored)
  -> GlslPrep          #version -> 450; locations; descriptor sets (1=uniforms,
                       2=textures); defines; gl_VertexID -> gl_VertexIndex
  -> shaderc           GLSL -> SPIR-V
  -> SPIRV-Cross       SPIR-V -> MSL | HLSL | GLSL (lwjgl-spvc)
  -> SPIRV-Cross       reflection -> uniform offsets + binding indices
  -> xcrun metal       MSL -> .metallib           [optional, macOS only]
  -> DXC               HLSL -> .dxil              [optional, Windows only]
  -> build/prewarm/    cache keyed on (asset, stage, defines, target backend)
```

Implemented today: `GlslPrep` → shaderc (FFM, no LWJGL) → SDL_shadercross →
`SDL_CreateGPUShader`, all at runtime; `runVanillaShaderCensus` runs every vanilla
pair through it. The caching and batch steps above are not built yet.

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
  - Offscreen: `SdlGpuOffscreenTarget` (colour + depth + download, synchronous
    or pipelined) and `SdlGpuPixels` (colour histograms).
  - Shaders: `SdlShaderc` (GLSL → SPIR-V), `SdlShaderCross` (SPIR-V → MSL +
    reflection → `SDL_GPUShader`), `SdlGpuShaderCompiler` (runs both).
  - GLSL preparation: `dev.thermite.glsl.GlslPrep` (Minecraft GLSL → what the
    pipeline accepts) and `MinecraftShaderCorpus` (reads the shader assets out of
    the client jar).
  - Vertices: `SdlGpuVertexFormat` (packed layout → SDL vertex input state),
    `SpirvBindings` (renumbers descriptor bindings so a dropped block cannot leave
    a Metal buffer slot unbound) and `SdlGpuQuadIndex` (QUADS → triangle indices).
  - Scene: `SdlGpuCubeScene` (geometry + MSL + GLSL, no SDL types),
    `SdlGpuCubeRenderer` (resources + draw).
  - Entry points: `SdlGpuSmokeTest` (`runSmokeTest`),
    `SdlGpuOffscreenReadbackTest` (`runOffscreenReadback`),
    `SdlGpuOffscreenBenchmark` (`runOffscreenBenchmark`),
    `SdlGpuGlslPipelineTest` (`runGlslPipeline`),
    `SdlGpuVanillaShaderCensus` (`runVanillaShaderCensus`),
    `SdlGpuVanillaProgramTest` (`runVanillaProgram`),
    `SdlGpuVanillaTexturedProgramTest` (`runVanillaTexturedProgram`),
    `SdlGpuBlockMeshTest` (`runVanillaBlockMesh`), plus two leftover v9 bisecting
    tests (`runHardcodeTriangle`, `runClearOnly`).
- `src/client/java/dev/thermite/` — the mod, Minecraft-facing only.
  `ThermiteClient` (entrypoint), `SdlGpuDiagnostics` (read-only probe),
  `SdlGpuWindowDemo` (opt-in in-game render + pixel readback),
  `SdlGpuCompositeDemo` (opt-in Metal → GL composite with a framebuffer
  check), `MinecraftVertexFormats` (the game's vertex formats → backend
  layouts, self-checked at startup).
  - The whole-view path: `WholeViewWindow` (the frame: lightmap, sky, terrain,
    clouds, sun and moon, weather, entities, hand, GUI, present),
    `WholeViewRenderer`/`WholeViewScene` (the offscreen version the pixel checks
    use), `SectionMeshCapture` + `SectionBuffers` + `TerrainPipelines` (real
    section meshes, their origins and their three layers), `BlockAtlas` (the
    game's block atlas as RGBA bytes), `FrameState` (the camera, view matrix and
    projection of the last world frame).
  - One capture per part of the frame, each a record of the game's own numbers
    plus the mixin that reads them: `SkyCapture`/`SkyDisc` and
    `SkyRendererMixin` (the sky colour and its graded disc), `LightmapCapture`
    and `LightTextureMixin` (the lightmap texture), `FogCapture` and
    `FogRendererMixin`, `WeatherCapture`/`WeatherLayer`, `EntityCapture`/
    `EntityLayer` (batches, their render type and pose), `ParticleCapture`/
    `ParticleQuads`/`ParticleStorage` and the two particle mixins,
    `CloudCapture`/`CloudLayer` and `CloudRendererMixin` (the cloud cells, the
    `CloudInfo` block, and the geometry rebuilt from them), `GuiCapture`/
    `GuiLayer`/`GuiCensus` and `GuiRendererMixin`, `HandCapture`/
    `ItemInHandRendererMixin` and `RenderTypeCensus`/`RenderTypeMixin` (what a
    render type is made of, so a batch can be expanded).
  - `SectionDrawTest` — opt-in: draws one section with the game's atlas and
    camera, refusing any save other than `-Dthermite.testWorld`.
- `tools/` — the FFI layout audit (`check-ffi.sh`, `probe.c`, `ffiprobe.py`,
  which also covers SDL_shadercross's structs when it is built) and
  `build-shadercross.sh`, which builds that library into `vendor/`.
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
./gradlew runOffscreenReadback           # cube offscreen, no window; pixel check
./gradlew runOffscreenBenchmark          # per-frame cost of render + readback
./gradlew runGlslPipeline                # GLSL -> SPIR-V -> MSL, rendered
./gradlew runVanillaShaderCensus         # every vanilla shader pair compiles
./gradlew runVanillaProgram              # draw with one; pixels checked
./gradlew runVanillaTexturedProgram      # textured, packed vertices; pixels checked
./gradlew runVanillaBlockMesh            # block format, indexed quads, lightmap
./gradlew prepareTestWorld                # copy the save instrumented runs may open
./gradlew runClient -PthermiteSectionDraw --args='--quickPlaySingleplayer "Thermite Test"'
                                         # opt-in: draw a real section with the game
                                         # atlas and the game's own camera
tools/build-shadercross.sh               # build SDL_shadercross (once, vendored)
./gradlew runClient                      # probe only; safe and read-only
./gradlew runClient -PthermiteDemoWindow # opt-in: SDL-owned window + pixel readback
./gradlew runClient -PthermiteComposite  # opt-in: composite Metal output into the
                                         # game's GL frame (load a world)
./gradlew runClient -PthermiteWholeViewWindow -PthermiteSkyLayer -PthermiteClouds \
    -PthermiteTestWorld="New World (1)" \
    --args='--quickPlaySingleplayer "New World (1)"'
                                         # opt-in: the whole frame in a window SDL
                                         # owns — terrain, sky, sun and moon,
                                         # weather, entities, particles, clouds,
                                         # HUD; writes run/thermite-sdl-window-frame.png
                                         # and the game's own run/thermite-gl-frame.png
/usr/bin/python3 tools/window-list.py    # what the window server has on screen
tools/check-ffi.sh                       # verify struct layouts vs SDL3 headers
```

JDK 25 is required (the SDL_GPU path uses `java.lang.foreign`, final since
JDK 22 / JEP 454, and `build.gradle` sets `release = 25`). Homebrew's `libSDL3`,
`libglfw` and `libshaderc_shared` are loaded from `/opt/homebrew/lib` at
runtime, and SDL_shadercross from `vendor/sdl_shadercross/prefix/lib` — see the
hardcoded-paths note in `NativeLibraries.java` until the production
native-bundling work lands.

## Licence

MIT — see `LICENSE`. `THIRD_PARTY_NOTICES.md` from the bgfx era is in
`reference/docs-bgfx-era/` and will be rewritten when we know what the new
build actually ships.
