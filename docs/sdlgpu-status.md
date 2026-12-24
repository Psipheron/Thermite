# SDL_GPU status: what works, what is proven, and what is next

Records where the SDL_GPU backend actually stands, what each claim rests on, and
what the next step is. Written so the next session starts from evidence rather
than re-deriving it — including seventy-four conclusions that were wrong and are
recorded precisely so they are not repeated.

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
- Offscreen path: `SdlGpuOffscreenTarget` (colour target + depth + download
  buffer, renders a scene and returns tightly packed RGBA8 to caller memory,
  picking `R8G8B8A8_UNORM` over the swapchain's BGRA when the driver supports
  it) and `SdlGpuPixels` (colour histograms, whole-image or rectangle).
- Shader pipeline: `SdlShaderc` (FFM bindings to shaderc's C API, GLSL →
  SPIR-V), `SdlShaderCross` (FFM bindings to SDL_shadercross, SPIR-V → MSL and
  reflection → `SDL_GPUShader`), and `SdlGpuShaderCompiler` (runs both, in
  order, and wraps the result as an `SdlGpuShader`).
- `dev.thermite.glsl.MinecraftShaderCorpus` — reads the shader assets out of the
  client jar, for the census and the drawing tests.
- `SpirvBindings` — renumbers a module's descriptor bindings so the ones that
  survive compilation are contiguous from zero, and reports which blocks and
  samplers survived, in slot order. See claim 14 for why this is required.
- `SdlGpuVertexFormat` — a packed vertex layout (element types, offsets, pitch)
  and its translation into SDL_GPU's vertex input state, resolving each element
  to a shader attribute location *by name*. The Minecraft-facing half is
  `MinecraftVertexFormats` in the client source set, which walks
  `VertexFormat`/`VertexFormatElement`.
- `dev.thermite.glsl.GlslPrep` — the preparation pass that turns Minecraft's
  own GLSL into what the pipeline accepts: inlines `#moj_import`, raises
  `#version` to 450, assigns `layout(location)` to attributes and varyings,
  gives every loose uniform block and sampler a descriptor set and binding, and
  renames the identifiers that mean something else under Vulkan/MSL semantics.
  It reports back the attributes and the varyings, since the pipeline needs an
  `SDL_GPUVertexInputState` that matches the shader.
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
PASS: 29 sizeof + 124 offset checks match (0 warning(s))
```

The four extra structs are SDL_shadercross's: the tool adds them only when the
vendored library's headers are present, and reports them as skipped otherwise,
so the check stays honest about what it did not look at.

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
device creation. It deliberately does **not** claim the window (see "Why we are
not claiming Minecraft's window" below).

**4. The full swapchain path runs in-process, and pixels are correct.**
`./gradlew runClient -PthermiteDemoWindow` renders into a window SDL allocates
itself, then reads the result back:

```
Thermite: window demo — device=metal swapchainFormat=12 drawable=1280x960
Thermite: window demo — presented 60 of 60 frames
Thermite: window demo PASSED — 60 frames presented, swapchain 1280x960,
          12 triangles, readback 3 distinct colours (#6699E5, #FFFFFF, #E01010)
```

Those are exactly the three scene inputs, in RGBA order: `#6699E5` =
RGB(102,153,229) = the sky-blue clear `(0.4, 0.6, 0.9)`; `#FFFFFF` = the white
checkerboard texel; `#E01010` = RGB(224,16,16) = the red checkerboard texel. So
the cube genuinely rasterized — background plus both sampled texture colours.

(The earlier run of this demo printed the same pixels as `#E59966, #1010E0`,
because the readback used the swapchain's BGRA format and the bytes were read as
RGBA. `SdlGpuOffscreenTarget` now asks for `R8G8B8A8_UNORM` and hands back RGBA
whatever the driver supports, so the numbers line up with the inputs.)

The readback renders into an offscreen `COLOR_TARGET` texture rather than the
swapchain, because the swapchain image you would get is whichever one is handed
out next, not necessarily the frame just drawn.

**5. The mod never loads a second GLFW.** `vmmap` on the live client shows one
`libglfw` (LWJGL's, under `lwjgl_henry/3.3.3-snapshot/arm64/`) and one
`libSDL3`. The log contains zero `objc[` duplicate-class warnings, and after the
demo Minecraft keeps rendering the world with no GL errors.

**What none of this proves on its own.** That the SDL-owned demo window is
*visible*. The readback proves correct pixels were produced; `SDL_ShowWindow`
gives the window a chance to appear, but no one has confirmed the cube on a
screen for the in-game demo (unlike the smoke test, which was eyeballed). Treat
visibility of the in-game window as unverified. The composite path below does
not have this gap, because visibility there is read back out of the game's own
framebuffer.

**6. SDL_GPU output reaches the screen inside Minecraft's frame.**
`./gradlew runClient -PthermiteComposite --args="--quickPlaySingleplayer <world>"`
renders the cube into an offscreen Metal texture, downloads it, uploads it to a
GL texture and blits it into the GUI layer. This is option 1 from "Why we are
not claiming Minecraft's window" below, and it is now the supported path. The
log:

```
Thermite: composite demo — device=metal offscreen=R8G8B8A8_UNORM 320x240 x2 targets,
          texture=thermite:sdl_composite
Thermite: composite demo — grabbed frame 1708x960 (gui scale 4),
          overlay rect 1280x960 at 212,32, 3 colours (#6699E5, #FFFFFF, #E01010),
          sky=true red=true
Thermite: composite demo — grabbed frame written to .../run/thermite-composite.png
Thermite: composite demo PASSED — 60 rendered + composited frames, 120 held
          without SDL work, SDL readback 3 colours (#6699E5, #E01010, #FFFFFF),
          grabbed frame confirmed the overlay at 212,32,1280x960 (3 colours),
          GL error 0, 60 HUD frames rendered after the device was destroyed
Thermite: composite demo — CPU cost on the render thread: submit 0.319 ms,
          drain 0.098 ms per frame (60 frames drained, 307200 bytes each)
```

Three separate checks make that a pass, and each can fail for the reason under
test:

- **The SDL readback** holds the scene's three colours, so a blank or flat
  Metal frame cannot pass.
- **The game's framebuffer** is grabbed mid-run, and the rectangle the overlay
  was drawn into is checked for the sky-blue clear and the red checkerboard
  texel. A composite that never reached the screen would leave the world (or
  nothing) in that rectangle and fail. The grab is written to
  `run/thermite-composite.png`; the frame that was checked, and the check
  passed on, is a night-time world with the sky-blue cube overlay composited
  into it.
- **Liveness**: `glGetError` is drained before, during and after the run and
  reports 0, and the HUD keeps rendering for 60 frames after the SDL device is
  destroyed. If drawing our texture broke the game's GL state, either number
  would say so.

Three implementation details carry the checks. The grab is taken from a client
tick, not from the HUD callback, because a tick runs *before* the frame's
render — so the main render target still holds the previous frame, complete
with its GUI pass, which is the only moment a mod can read back a frame
containing its own HUD drawing. `SdlGpuOffscreenTarget` renders into
`R8G8B8A8_UNORM` where the driver supports it, so the download needs no swizzle
before it is handed to `NativeImage`. And the frames are pipelined: each frame
submits its Metal work and returns, then drains the *previous* frame's download
at the start of the next, so the fence wait is off the critical path. That needs
two targets, because a target's download buffer is in flight until its fence
signals. The in-game numbers above (0.42 ms of render-thread work per frame at
320×240) are the payoff; the next section measures the same thing at full
resolution.

**7. The CPU round trip costs far less than expected.** `./gradlew
runOffscreenBenchmark` renders and reads back 60 frames at three resolutions,
split into the three costs that matter, then repeats the run with one frame in
flight:

```
[Benchmark] driver=metal
size           submit  wait+map      copy  sync total    pipelined
320x240         0.163     0.244     0.009       0.416        0.215
1280x720        0.121     0.301     0.089       0.511        0.243
1920x1080       0.183     0.423     0.223       0.829        0.298
```

All times in milliseconds per frame. The last column is the composite's actual
per-frame cost, because that is how it runs: submit, then drain the previous
frame. **0.3 ms at 1080p, against a 16.7 ms frame budget.** A second run
reproduced this table within a few percent (0.209 / 0.228 / 0.313 pipelined).

This was worth measuring because the assumption going in was the opposite — that
a GPU → CPU → GPU copy per frame would rule the composite path out and force a
shared-texture solution first. On unified memory it costs a third of a
millisecond. The transport is not the problem; the missing renderer is.

Two caveats, both visible in the table. The scene is a 12-triangle cube, so the
`wait+map` column is mostly the readback blit rather than real rendering — a
heavier scene raises GPU time, which pipelining hides as long as it stays under
one host frame. And `copy` scales with resolution (0.22 ms at 1080p) because it
is a memcpy into the `NativeImage` that `DynamicTexture.upload()` reads; that
copy could be dropped by uploading straight from the mapped readback buffer with
`CommandEncoder.writeToTexture(GpuTexture, ByteBuffer, …)`, which is worth doing
only if the composite ever runs at full resolution.

**8. SDL 3.4.14 cannot share a texture with GL, so there is nothing to fix
there yet.** Sharing the Metal texture directly — the "stop the CPU round trip"
step this document used to recommend first — is not possible with the installed
SDL: `SDL_gpu.h` exposes no way to import or export a native texture handle.
The only creation properties are D3D12 clear values and a debug name
(`SDL_PROP_GPU_TEXTURE_CREATE_D3D12_CLEAR_*`, `…_NAME_STRING`), and there is no
occurrence of "external" anywhere in the header. A GPU-side handoff needs either
upstream SDL support for external/imported textures, or bypassing SDL for
presentation. Given claim 7, neither is urgent.

**9. The offscreen path works with no window at all.**
`./gradlew runOffscreenReadback` renders one frame into a colour target this
process owns and asserts the readback is not a flat fill and contains the sky
clear colour:

```
[Offscreen] device=metal targetFormat=R8G8B8A8_UNORM size=320x240
[Offscreen] 3 distinct colours: #6699E5, #E01010, #FFFFFF
[Offscreen] PASSED — 12 triangles rendered offscreen at 320x240,
            pixels read back as RGBA8
```

This is the composite's data path tested without Minecraft in the way, so a
failure cannot be blamed on the game. It needs `SDL_INIT_VIDEO` (the Metal
driver is reached through the video subsystem) and `-XstartOnFirstThread`, but
it never creates a window.

**10. The shader pipeline compiles GLSL at runtime and draws with it.**
`./gradlew runGlslPipeline` takes the cube's GLSL, compiles it with shaderc to
SPIR-V, reflects the SPIR-V, cross-compiles it with SDL_shadercross to MSL, and
renders:

```
[Glsl] driver=metal targetFormat=R8G8B8A8_UNORM
[Glsl] vertex: 1352 bytes SPIR-V, 1 uniform buffer(s), 0 sampler(s),
               inputs [a_position@0 = 3 component(s) type 10,
                       a_uv@1 = 2 component(s) type 10]
[Glsl] fragment: 632 bytes SPIR-V, 0 uniform buffer(s), 1 sampler(s)
[Glsl] generated MSL written to build/shadercross/cube.vert.metal and cube.frag.metal
[Glsl] GLSL -> SPIR-V -> MSL render: 3 colours (#6699E5, #E01010, #FFFFFF)
[Glsl] hand-written MSL render:     3 colours (#6699E5, #E01010, #FFFFFF)
[Glsl] PASSED — GLSL -> SPIR-V -> MSL renders the same 3 colours as the checked-in MSL
```

Two assertions, both able to fail for the reason under test:

- **The pixels match the hand-written MSL path.** A shader that compiles but
  binds the wrong attributes, or drops the uniform, produces a blank or mangled
  frame and no error at all. Rendering the same cube through both shaders and
  requiring the same colour set is what catches that.
- **The reflection matches the mesh.** The vertex shader must declare exactly one
  uniform buffer (the pushed MVP) and the two inputs `SdlGpuMesh` supplies: a
  `float3` at location 0 and a `float2` at location 1. The fragment shader must
  declare one sampler and no uniform buffers.

The generated MSL is dropped in `build/shadercross/` because no error message
replaces reading it. It is structurally what the hand-written MSL says: entry
point `main0`, `constant Mvp& [[buffer(0)]]`, `texture2d<float> [[texture(0)]]`,
`sampler [[sampler(0)]]`.

**The thing that had to be discovered: descriptor sets.** The first attempt
compiled GLSL with OpenGL semantics — the settings the bgfx-era prewarm
pipeline used — and SDL_shadercross rejected the result:

```
Descriptor set index for graphics uniform buffer must be 1 or 3!
```

SDL_shadercross requires every resource in the SPIR-V to carry a descriptor set
decoration, and SDL_GPU reserves the numbers: uniform buffers in set 1 (or 3),
textures and samplers in set 2 (or 0). OpenGL semantics emit no descriptor sets,
so everything lands in set 0 and the cross-compile fails. The fix is Vulkan 1.0
semantics plus GLSL that spells its bindings out:

```glsl
layout(set = 1, binding = 0) uniform Mvp { mat4 mvp; };    // MSL buffer(0)
layout(set = 2, binding = 0) uniform sampler2D u_texture;  // MSL texture(0)/sampler(0)
```

This matters beyond the cube: vanilla Minecraft GLSL has no descriptor sets
either, so the preparation pass has to assign these sets — see claim 11. That is
a requirement discovered by the pipeline, not a style choice.

**11. Every vanilla shader pair compiles through the pipeline.**
`./gradlew runVanillaShaderCensus` reads Minecraft's own shaders out of the
client jar (Loom's cache; override with `-Dthermite.mcJar=…`), prepares each
vertex/fragment pair with `GlslPrep`, and compiles both stages all the way to
`SDL_CreateGPUShader`. The last step is the one worth having: it runs the
generated MSL through Metal's own compiler.

```
[Census] 34 shader pairs and 8 includes from ~/.gradle/caches/fabric-loom/1.21.11/minecraft-client-only.jar
[Census] ok   core/terrain                   (no defines)         v=4944B f=12588B blocks v4/f3 samplers v1/f1 varyings 4
[Census] ok   core/terrain                   ALPHA_CUTOUT=1       v=4944B f=12692B blocks v4/f3 samplers v1/f1 varyings 4
[Census] ok   core/rendertype_end_portal     PORTAL_LAYERS=15     v=3984B f=9484B blocks v3/f2 samplers v0/f2 varyings 3
[Census] ok   core/rendertype_end_portal     PORTAL_LAYERS=16     v=3984B f=9484B blocks v3/f2 samplers v0/f2 varyings 3
[Census] 34 of 34 pairs (38 programs, counting define variants) compiled
         through GLSL -> SPIR-V -> MSL -> SDL_GPUShader
[Census] PASSED — every prepared pair compiled in every known define variant
```

The first run reported **31 of 34**, and the three failures were the point of
writing the census:

```
FAILED core/rendertype_end_portal: core/rendertype_end_portal.fsh:118:
       error: 'PORTAL_LAYERS' : undeclared identifier
FAILED core/rendertype_lines: core/rendertype_lines.vsh:111:
       error: 'gl_VertexID' : undeclared identifier (Did you mean gl_VertexIndex?)
FAILED core/rendertype_clouds: core/rendertype_clouds.vsh:133:
       error: 'gl_VertexID' : undeclared identifier (Did you mean gl_VertexIndex?)
```

Both are gaps in the preparation pass, not shader bugs, and glslang names the
fix:

- **Vertex and instance IDs are spelled differently under Vulkan semantics.**
  `gl_VertexID` and `gl_InstanceID` are `gl_VertexIndex` and `gl_InstanceIndex`;
  the GL spellings are rejected outright. `GlslPrep` renames them, which is a
  rename and not an emulation — same value, same code.
- **Vanilla compiles the same source with different defines, and the pipeline
  had no way to pass any.** `RenderPipelines` passes `PORTAL_LAYERS` as 15 for
  the end portal and 16 for the end gateway; `rendertype_end_portal.fsh` indexes
  its colour array with it outside any `#ifdef`, so the bare shader cannot
  compile at all. `SdlGpuShaderCompiler.compileGlsl(…, defines)` now clones the
  shared shaderc options for that one compile and adds macros to the clone,
  which is why the portal and the gateway are two programs in the census.

The census compiles define variants, not just one program per source. Four
vanilla sources use `#ifdef` (`terrain` and `block` with `ALPHA_CUTOUT`,
`entity` with `APPLY_TEXTURE_MATRIX`/`EMISSIVE`/`NO_CARDINAL_LIGHTING`/
`PER_FACE_LIGHTING`); compiling only the bare variant would have left the branch
the game actually ships untested. The variant lines above differ in size
(`12692` vs `12588` bytes of fragment SPIR-V), which is how you can tell the
define reached the compiler and changed the code.

The one place size is *not* evidence is the portal: 15 and 16 produce the same
9484 bytes, because the loop bound is a single `OpConstant` either way. The
values do reach shaderc — the two modules have different content (`0x55710e7d`
vs `0x83c5675c`) — but the first probe here compared byte counts and looked like
it had proved the define was ignored. See "Things we got wrong".

What this claim does not cover:

- **That a shader can be bound.** Compiling is not drawing, and SDL_GPU's
  resource model is narrower than OpenGL's. `rendertype_clouds` is the concrete
  case: vanilla reads `isamplerBuffer CloudFaces` with `texelFetch`, SDL_GPU has
  no buffer textures, and SDL_shadercross emulates them — it emits
  `texture2d<int> CloudFaces [[texture(0)]]` plus
  `spvTexelBufferCoord(tc) { return uint2(tc % 4096, tc / 4096); }`. So the shader
  compiles and is usable, but only if that data is uploaded as a 4096-wide 2D
  texture. Nothing has done that yet.
- **That the pipeline state matches.** Blend mode, depth and cull settings,
  primitive topology and the vertex input layout are the caller's problem;
  `GlslPrep` reports the attributes, but nothing yet turns reflection into an
  `SDL_GPUVertexInputState`.
- **That every program vanilla builds compiles.** The census compiles two
  variants of `entity` where `RenderPipelines` builds up to sixteen, and it knows
  the define sets only for the shaders listed in `PIPELINE_VARIANTS`; the rest are
  compiled bare, which for their sources is the same program.

**12. A vanilla shader draws, with its own uniform blocks.** `./gradlew
runVanillaProgram` takes `core/position_color` out of the client jar, prepares
it, compiles it, builds a pipeline whose vertex input state comes from the
shader's reflection, pushes vanilla's `DynamicTransforms` and `Projection` blocks
at their std140 offsets, draws a triangle, and checks the pixels:

```
[Vanilla] prepared core/position_color: attributes [Position, Color], varyings {vertexColor=0},
           vertex blocks [DynamicTransforms, Projection], fragment blocks [DynamicTransforms]
[Vanilla] vertex: 1788 bytes SPIR-V, 2 uniform buffer(s), inputs [Position@0 = 3 float(s), Color@1 = 4 float(s)]
[Vanilla] plain:                (34,214)=#FC0102~#FF0000 (286,214)=#00FD02~#00FF00
                                (160,26)=#0102FC~#0000FF (5,5)=#000000~#000000
[Vanilla] modulator 0.5:        (34,214)=#7E0101~#7F0000 (286,214)=#007E01~#007F00
                                (160,26)=#01017E~#00007F
[Vanilla] shrunken and shifted: (34,214)=#000000 ... (192,120)=#5F227E~#602080
```

Three frames, each a check that fails for a different reason:

- **Colours arrive through the interpolator.** Red, green and blue vertices;
  pixels next to each vertex must be that colour and pixels outside the triangle
  must be the clear colour. Sabotaging the attribute locations (swapping 0 and 1)
  turns the frame black — no SDL call reports that as an error.
- **`ColorModulator` is read from its std140 offset.** It sits at byte 64 of
  `DynamicTransforms`, after `ModelViewMat`; drawing the same frame with 0.5 must
  halve every channel. Writing it at offset 80 instead (`ModelOffset`) turns the
  frame black, because the shader then multiplies by zero and discards — which is
  how a wrong uniform layout presents itself.
- **Each uniform block reaches its own slot.** The last frame makes the block
  contents non-interchangeable: `Projection` halves the triangle and
  `DynamicTransforms` shifts it right by 0.6, and the two orders give visibly
  different images (`0.5·(x+0.6)` puts the left edge at x = 0.1 NDC, `0.5·x + 0.6`
  at 0.4). The sample at x = 0.2 is inside the triangle only if each matrix
  arrived at its own block. Swapping the two blocks' data turns that pixel black.

The vertex input state is built from reflection for locations and widths, and
from the vertex data for formats and offsets: `Position` is `vec3` and `Color` is
`vec4` in the shader, but the *buffer* could hold either as packed bytes. This
test uses unpacked floats because Minecraft's packed `UBYTE4_NORM` colour is a
separate problem — the format belongs to the pipeline, not the shader.

What it does not cover: sampling (no sampler is bound yet), Minecraft's real
vertex formats, per-draw uniform updates at scale, or the pipeline state vanilla
chooses (this uses the demo's defaults: triangle list, depth test, no blend).

**13. A vanilla shader samples a texture, with Minecraft's packed vertices.**
`./gradlew runVanillaTexturedProgram` draws with `core/position_tex_color` — the
game's textured-colour program — using a vertex buffer laid out the way the game
lays it out and a real sampler:

```
[Textured] prepared core/position_tex_color: attributes [Position, UV0, Color], samplers v0/f1
[Textured] layout: pitch 24: Position@0=float3, UV0@12=float2, Color@20=ubyte4
[Textured] nearest: (20,220)=#800000 (300,220)=#008000 (20,20)=#000080 (300,20)=#808080 (80,180)=#800000
[Textured] linear:  (20,220)=#6F080B (300,220)=#11780B (20,20)=#120875 (300,20)=#6E7875 (80,180)=#50201F
```

`POSITION_TEX_COLOR` is 24 bytes: position `FLOAT`×3 at 0, `UV0` `FLOAT`×2 at 12,
colour `UBYTE`×4 at 20 — the element types and order that
`VertexFormatElement` declares, read out of the client jar. The layout goes
through `SdlGpuVertexFormat`, and the pipeline's attribute locations come from
the shader's own attribute names, so the buffer order and the location order are
separate facts rather than an assumption.

Three checks:

- **The packed colour is normalised.** Vertices carry byte 128, which as a
  normalised attribute is 0.502 and halves the texture. Binding the same bytes as
  `UBYTE4` (not normalised) gives 1.0 after clamping and a full-intensity frame;
  that sabotage fails the check by 127 per channel.
- **The UVs reach the intended texels.** The quad maps 0.25..0.75, so its four
  screen corners sit on the four texel centres of a 2×2 red/green/blue/white
  texture. A flipped V or transposed UV swaps corner colours. This is where the
  orientation facts came from: the readback's row 0 is the top of the image,
  NDC y = −1 is its **bottom**, and UV (0,0) is texture row 0 — three separate
  conventions that a renderer has to get right.
- **The sampler object is honoured.** The same frame drawn with a NEAREST and a
  LINEAR sampler differs only where the texture coordinates sit between texels:
  at uv (0.375, 0.375) nearest gives the red texel (`#800000`) and linear gives the
  four-texel blend (`#50201F`). Passing the wrong sampler, or ignoring its filter,
  fails that pixel.

`MinecraftVertexFormats` is the client-side half: it walks the game's
`VertexFormat`, checks that Minecraft's offsets are the packed ones, and maps its
element types (all integer types normalised) onto SDL's. The client logs its
verdict at startup, and it agreed with the test's hand-written layout:

```
Thermite: vertex format bridge PASSED — pitch 24: Position@0=float3, UV0@12=float2, Color@20=ubyte4
```

Two facts learned the hard way. `SDL_GPU_SAMPLECOUNT_1` is **0**, not 1: passing 1
asks for 2× multisampling on a sampler texture, which SDL rejects through its
debug assertion — and the assertion handler *hangs* the process instead of
returning NULL. And SDL has no 3-component byte vertex format, so Minecraft's
3-byte `NORMAL` cannot be expressed verbatim; the block format will need it
widened to four bytes or dropped.

What this does not cover: mipmaps and address modes other than clamp-to-edge,
texture arrays or atlases, the packed formats used by block and entity geometry
(they need the normal problem solved), or sampling from the game's real texture
objects.

**14. Vanilla's block format draws, and the bridge matches the game's own
meshes.** `./gradlew runVanillaBlockMesh` draws two indexed quads with
`core/block` using Minecraft's real 32-byte block vertex:

```
[Block] layout: pitch 32: Position@0=float3, Color@12=ubyte4, UV0@16=float2, UV2@24=short2, Normal@28=byte3
[Block] vertex: 4348 bytes SPIR-V, … inputs [Position@0 = 3 float, Color@1 = 4 float,
               UV2@3 = 2 components type 5, UV0@2 = 2 float]
[Block] bound 4 of 5 layout elements, vertex blocks [DynamicTransforms, Projection]
        (was [Fog, DynamicTransforms, Projection]), vertex samplers [Sampler2]
[Block] indexed quads: (40,120)=#800000 (280,120)=#004040 (160,120)=#000000
```

Four things make this different from the earlier tests:

- **The normal is dropped, not widened.** Minecraft stores it as three bytes and
  SDL has no 3-component byte format. `core/block.vsh` declares
  `in vec3 Normal` but never reads it, so the compiler drops the input,
  reflection does not report it, and the pipeline does not describe it — its
  bytes (and the pad byte) simply stay in the 32-byte pitch. Vanilla's
  `terrain` program *does* read the normal, so that one still needs an
  answer.
- **`UV2` is an integer attribute.** The shader declares `ivec2 UV2`,
  so the two shorts must be bound *un-normalised*. Binding them normalised does
  not merely change the colours: Metal rejects the pipeline with
  `Vertex attribute UV2(3) of type int2 cannot be read using
  MTLAttributeFormatShort2Normalized`. The lightmap makes the difference visible
  otherwise — 240 becomes 0.007 and clamps to the first texel.
- **The lightmap is a vertex-stage sampler.** `block.vsh` samples
  `Sampler2` per vertex, so the test needed `bindVertexSamplers`; its slot
  space is separate from the fragment stage's, and both are slot 0.
- **A dropped uniform block leaves a hole SDL cannot bind.** This was the
  interesting failure. The vertex stage declares `Fog` (imported for its
  functions, never read), `DynamicTransforms` and `Projection`;
  SPIRV-Cross keeps only the last two, and SDL_shadercross maps a block's SPIR-V
  *binding* straight to its Metal buffer index while telling SDL_GPU how many
  buffers the shader has by counting survivors. The MSL therefore used
  `buffer(1)` and `buffer(2)` while SDL bound two slots, and the draw
  failed with `missing Buffer binding at index 2`. `SpirvBindings` fixes it
  before cross-compilation: renumber the referenced variables 0..n-1 per
  descriptor set, leave unreferenced ones alone, and report the survivors' names
  in slot order — which is the order uniforms must be pushed in.

**And the bridge agrees with the game's own meshes.** A mixin on
`CompiledSectionMesh.uploadMeshLayer` captures the first solid section mesh the
game compiles and decodes it through `MinecraftVertexFormats`:

```
[Section] layer=SOLID format=pitch 32: Position@0=float3, Color@12=ubyte4,
          UV0@16=float2, UV2@24=short2, Normal@28=byte3 vertexBytes=2304
          indexBytes=none vertices=72 indices=108 mode=QUADS indexType=SHORT
[Section] vertex size 32 vs bridge pitch 32, mesh holds 72 vertices
[Section] vertex 0: Position=5.000,3.000,1.000 Color=127,127,127,255 UV0=0.500,0.648 UV2=0,232 Normal=0,-127,0
[Section] vertex 1: Position=5.000,3.000,0.000 Color=127,127,127,255 UV0=0.500,0.656 UV2=0,232 Normal=0,-127,0
```

That is real geometry: adjacent vertices one block apart, plausible lightmap
shorts, a normal pointing down, a colour byte of 127. Two facts come out of it
that no synthetic test would have produced:

- **The pitch is the format's vertex size (32), not the sum of its element sizes
  plus padding (31 + 1 computed as 33).** The first version of the bridge added
  the padding on top of the size and reported 33, which put every vertex after
  the first at the wrong offset and decoded `Position.z` as 1.7 × 10³⁸. The
  capture is what caught it, because only real data has a second vertex to get
  wrong.
- **Vanilla builds sections in `QUADS` mode, and `MeshData.indexBuffer()` is null
  for the opaque layers.** Indices are generated separately when the buffers are
  uploaded (the translucent layer's mesh did carry a 2076-byte index buffer for
  1038 indices). SDL_GPU has no quad primitive, so a renderer must either expand
  quads into triangles or generate the same index buffer vanilla does.

What this does not yet do: draw the captured mesh. It is decoded, not rendered —
that needs the game's texture atlas, the `ChunkSection` uniform array and the
quad expansion, and it is the next step.

**15. The game's own section mesh draws with its own atlas, in the game.**
`./gradlew runClient -PthermiteSectionDraw --args='--quickPlaySingleplayer "New
World"'` runs a test a few seconds after a world loads, and it is the first one
whose input nothing in this repository wrote: the atlas comes from the running
game's texture manager and the vertices from the section the game compiled.

```
Thermite: atlas 2048x2048, sprite block/redstone_block u=[0.9766,0.9844] v=[0.1953,0.2031]
Thermite: atlas colours PASSED — sprite png #AF1805 vs atlas region #AF1805
Thermite: atlas uploaded to SDL (16384 KiB)
Thermite: atlas sampling PASSED — centre #730C00 expected #7C0E00
[Section] bounds x[0.0,16.0] y[3.0,15.0] z[0.0,16.0] centre (8.0,9.0,8.0) scale 0.1
Thermite: section cover 2112 px, 297 distinct colours,
          bounding box [32,132,287,167] -> [64,132,319,167] with ChunkPosition +2
Thermite: section draw PASSED
```

Three pieces had to exist, and each has its own check:

- **Quad expansion** (`SdlGpuQuadIndex`). Vanilla's opaque section meshes are
  `QUADS` with a null `MeshData.indexBuffer`, so a renderer has to emit
  `0,1,2, 0,2,3` per quad itself. The block-format test now draws through the
  expansion rather than a literal index array, and asserts the exact pattern:
  reversing the winding fails the assertion before it can silently cull.
- **The atlas as bytes.** The stitched atlas only exists as a GPU texture, so it
  is read back with `TextureAtlas.dumpContents`, which is asynchronous — the PNG
  is written from a completion callback. Blocking the render thread to wait for
  it deadlocks (the callback needs that thread), so the test requests the dump on
  one tick and polls on later ones. Two checks: the atlas bytes agree with the
  same sprite's own PNG from the resource pack (`#AF1805` both), and a quad drawn
  with `core/block` whose UVs span `block/redstone_block` comes back at that
  sprite's colour (`#730C00` against `#7C0E00` at the sprite's centre).
- **`ChunkSection`.** Vanilla's `terrain` program takes `ModelViewMat`,
  `ChunkVisibility`, `TextureSize` and `ChunkPosition` from one std140 block, and
  `Globals` holds the camera. The section draws once with
  `ChunkVisibility = 0` — which makes `terrain.fsh` output `FogColor`, giving a
  coverage mask (2112 pixels) — once normally (297 distinct colours, so the atlas
  really is being sampled), and once with `ChunkPosition = (2,0,0)`, which must
  move the mesh by exactly `2 · scale · 160` pixels: it moved 32.

The framing is fitted from the mesh's own vertex bounds rather than fixed: the
first attempt hard-coded a translation that framed one section, put the next one
off-screen entirely (coverage 0), and a `0.1 → 0.18` scale change moved the
geometry out of the frame instead of zooming in. Fitting is the only version that
keeps working as the world changes what the first compiled section is.

Culling had to become a parameter (`SDL_GPU_CULLMODE_NONE`) to see a mesh of the
game's winding; vanilla's render types each pick their own, so this was going to
be needed anyway.

**16. A section draws where the game's own camera projects it.** Part 15 fitted a
model-view to the mesh's bounds, which proved the pipeline but not the camera:
the matrices were invented, `ChunkPosition` was chosen, and the camera sat at the
origin. `runClient -PthermiteSectionDraw` now reads the state the game used for
its last world frame and draws a section with it.

```
Thermite: section draw in disposable save "Thermite Test"
Thermite: game camera at (-338.70001220703125, 66.62000274658203,
          -196.39288330078125), yaw -132.64 pitch 18.49, window 1708x960
          [arg0=view(rotation);arg1=projection;arg2=cullingProjection;
           projection aspect 0.5621 vs window 0.5621;]
Thermite: game camera section (-320,48,-208) … vertices 48 box [180,97,311,208] hull 8 points
Thermite: game camera drawn [180,97,309,206] inside the projected hull
          [180,97,311,208] — 639 px inside, 0 outside, 97% of its box
Thermite: game camera box drawn [217,113,266,177] projected [217,112,268,179]
Thermite: game camera ChunkPosition +2 moved (5, -3), camera predicts (5, -3)
Thermite: game camera PASSED
```

The state comes from two mixins, because neither value is reachable from a tick:

- `LevelRenderer.renderLevel` is handed the camera, the view matrix, the
  projection and a culling projection. `LevelRendererMixin` copies them at its
  head into `FrameState`. Which argument is which is decided from structure, not
  position: the view matrix is a rotation (bottom row `0,0,0,1`, orthonormal
  3×3), a projection has a bottom row of about `0,0,-1,0`. The projection's
  `m00/m11` also has to match the window's aspect, which is a check the matrix
  cannot accidentally pass: `0.5621` against `0.5621` for 1708×960.
- A section's position is not in its `MeshData` — the vertices are section-local
  — so `RenderSectionMixin` reads `RenderSection.getRenderOrigin()` at the head
  of `upload(Map<ChunkSectionLayer, MeshData>, CompiledSectionMesh)` while both
  the mesh and the section are in scope. Sections re-upload when they rebuild,
  so captures are deduplicated by origin; the test waits for 24 of them (uploads
  arrive near-to-far) before it picks one.

Four checks, each able to fail for its own reason:

- **The drawn pixels lie inside the hull the camera projects the mesh into.** All
  639 covered pixels, 0 outside. The hull is the convex hull of every projected
  vertex, so it is an upper bound on the image that needs no knowledge of which
  faces are visible — cave sections, hillsides and floating quads all qualify.
- **A box whose corners this code knows.** Six quads on a 6-block cube centred
  in the section: a convex solid's silhouette *is* the hull, so the drawn box and
  the projected box have a right answer. They agree to 2 px on every side.
- **`ChunkPosition` still moves geometry by the projected amount.** `+2` blocks
  in x moved the image `(5, -3)` px; the projection predicted `(5, -3)`.
- **The section is worth looking at.** 97% of the hull's box is covered, so a
  draw that collapsed to a sliver cannot pass the containment test by default.

The checks are ordered so the evidence is logged before any of them throws: the
first version threw on the first mismatch and hid the two that followed.

**17. The whole view draws in one pass: every section the game culled in.**
The section draw before this one was a sample. This is the frame: the sections
are `LevelRenderer.visibleSections` for the frame being drawn, the meshes are the
ones the game uploaded for them, and the matrices are `renderLevel`'s own.

```
Thermite: moved to (-339.5, -24.0, -200.5) at surface -64 looking down, for the whole-view pass
Thermite: whole view — 94 sections visible, 63 drawn, 0 without a mesh, 0 not quads,
                        31 near plane, 5233 KiB of vertices, 251202 indices
Thermite: whole view — 167468 vertices in one buffer
Thermite: whole view — 49946 px covered (65% of the frame), 1695 distinct colours,
                        bounding box [0, 0, 319, 239]
Thermite: whole view — 49946 px inside the projected boxes, 0 outside; the boxes cover 74767 px
Thermite: whole view PASSED
```

The pieces:

- **The frame's section list.** `LevelRendererMixin` shadows `visibleSections`
  (an `ObjectArrayList<RenderSection>`) and copies the origins at the head of
  `prepareChunkRenders` — not at the head of `renderLevel`, where the cull has not
  run and the field still holds the previous frame. Sections are looked up in a
  per-origin store that `RenderSection.upload` fills, bounded at 96 MiB with
  oldest-first eviction, so a frame can draw a thousand sections without keeping
  a count cap that silently drops them.
- **Two buffers, one draw per section.** Every section's vertices go into one
  buffer and every section's indices into another; `firstIndex` and `firstVertex`
  select a section's slice. 47 sections cost 2 buffer creations, not 94.
- **Sections that straddle the near plane are left out and counted** (31 of 94
  here, because the camera was inside a hillside of a corrupted world). Their
  corners are behind the camera, so a CPU projection cannot say where they belong
  and drawing them would put pixels outside every box the test can check.
- **The check.** Every covered pixel must land inside the union of the drawn
  sections' projected boxes: 49,946 inside, 0 outside. The union is rasterised on
  the CPU from each section's eight projected corners (scanline fill of the convex
  hull), so a section drawn at the wrong `ChunkPosition`, or with the wrong
  matrix, lands outside it. A draw covering less than a fifth of the masked area
  fails as "sections are missing".
- **A vantage point, because the world is a copy of a corrupted one.** Before
  anything is captured the player is teleported 40 blocks above the surface height
  and pitched 35° down; a camera inside terrain is all near-plane sections and
  nothing to compare. This writes to the player position of the disposable save.

What the frame does not have yet: any layer other than `SOLID` (cutout leaves,
translucent water and glass are missing), entities, sky, and compositing into the
game's own window.

**18. Metal's world view reaches the game's window.** The previous claim rendered
the world offscreen and stopped. This one puts it on screen: the frame is read
back, uploaded into a GL texture through the same path the composite demo proved,
and blitted over the game's frame from a HUD element, which runs after the world
and after vanilla's HUD.

```
Thermite: whole view armed — 854x480 offscreen, composited over the world for 150 frames
Thermite: whole view started — device=metal target=R8G8B8A8_UNORM 854x480, texture=thermite:sdl_world
Thermite: whole view — blit into 427x240 gui units at frame 0
Thermite: whole view — game frame 1708x960 (gui scale 4), sampled 182400 px:
          39639 magenta (22%), 1062 distinct colours; written to run/thermite-composited.png
Thermite: whole composite PASSED — Metal's frame is in the game's window
Thermite: whole view — 150 frames, 95 sections last frame (24 near plane),
          374982 px covered (91%), 34938 px magenta; submit 1 ms, upload 4 ms per frame
```

The composite is verified by a marker the shader cannot produce: the image has a
24-pixel magenta border painted on the CPU side of the readback, and vanilla's sky
is never magenta. The game's own framebuffer (grabbed from a client tick, when the
main target holds a complete frame including its HUD pass) contains 22% magenta
against 19% expected from the border's area, so a missing, stale or partly drawn
overlay fails rather than passing on a stray pixel.

The cost is 1 ms to submit the offscreen frame and 4 ms to read 854×480 back,
upload it and blit it, single-threaded, with no pipelining. The pipelined shape
(submit this frame, drain the previous one) is what the cube composite demo does
and is the obvious next optimisation; the simple shape was chosen first so every
per-frame buffer could be released after its fence signalled.

What is still missing from the picture, in the order that matters: the sky (the
frame's clear colour is the magenta marker, so holes show magenta rather than
sky), the `CUTOUT` and `TRANSLUCENT` layers (leaves, glass, water), entity and
particle rendering, and any notion of the fog the game applies per frame. The
image is also a frame behind the world, because the HUD draws the previous
download.

**19. The world renders into a window SDL owns and presents it there.**
Claims 17 and 18 produced a world frame and then carried it to the screen through
Minecraft's own window — offscreen, read back, uploaded into a GL texture, blitted.
This one presents it the way a renderer does: SDL creates the window, claims it for
the GPU device, and hands back swapchain images that Metal draws the world into.

```
Thermite: SDL window view started — device=metal swapchainFormat=B8G8R8A8_UNORM
          window=854x480 points at 60,60, drawable=1708x960 px, atlas=2048x2048
Thermite: SDL window view — reference frame 1708x960, world viewport 1708x960+0+0
          (projection aspect 1.779, window 1708x960), sampled 182400 px:
          441 magenta (0%, expected 0%), 1598 distinct colours
Thermite: SDL window view PASSED
Thermite: SDL window view — 3480 frames (3480 presented, 0 skipped), 47 sections
          visible, 86 drawn (46 SOLID, 26 CUTOUT, 14 TRANSLUCENT; 18 near plane,
          0 with no mesh), 108792 vertices, swapchain 1708x960, 51 fps, 20 ms/frame
```

The pieces:

- **The window.** `device.createWindow(title, 854, 480)` then `SDL_ShowWindow` and
  `SDL_SyncWindow` — without both, the swapchain works perfectly and nothing is
  ever composited (claim 6's window demo learned this first). Then
  `SDL_SetWindowPosition` to a known spot, `SDL_GetGPUSwapchainTextureFormat` for
  the pipeline's colour format (BGRA8 here; the offscreen target is RGBA8, so the
  reference render below needs its own pipelines), and `SdlGpuSwapchain` for
  acquire/begin/present.
- **The frame.** `WholeViewScene` collects every visible section's mesh — all three
  layers — bakes the world position into each vertex, and packs them into one
  vertex and one index buffer. `WholeViewWindow` pushes the four uniform blocks once
  and draws one `drawIndexedPrimitives` per section per layer. Both this renderer
  and the composite renderer in claim 18 draw the same `WholeViewScene`, so what a
  pixel check measures offscreen is what the swapchain was asked to present.
- **The layers, in vanilla's order.** `SOLID` (terrain), `CUTOUT` (plants, leaves,
  flowers — the same fragment shader compiled with `ALPHA_CUTOUT` defined, so a
  leaf's transparent texels are discarded), and `TRANSLUCENT` (water, glass, ice —
  alpha blended, depth tested but not written, sections sorted back to front). The
  first version captured `SOLID` only and drew a green world with no plants in it.
- **The sky and the haze.** One triangle covers the viewport and a 16-byte uniform
  colours it with the frame's own fog colour (`renderLevel`'s `fogColour`, which
  `FogRenderer` derives from the sky colour). The same colour and the render
  distance fill vanilla's `Fog` block, so distance haze fades terrain towards the
  sky instead of stopping at a hard edge.
- **The check that cannot be seen.** macOS will not let a process read another
  window's pixels without Screen Recording permission — `screencapture` fails with
  "could not create image from display" — so the check does not pretend to read the
  window. Instead the identical scene (same uniforms, same geometry, same viewport,
  same pipelines for the target's format) is rendered into an offscreen target once,
  read back and measured: a 64×64 magenta square is drawn in the corner, no vanilla
  sky is magenta, and 441 of 182400 sampled pixels are magenta against 456 expected
  from the square's area. Magenta inside the viewport would mean the clear colour
  was showing through the terrain, so the check has an upper bound as well as a
  lower one. The frame is written to `run/thermite-sdl-window-frame.png`.
- **The game's own frame, beside it.** One client tick after the reference frame,
  `Screenshot.takeScreenshot` grabs Minecraft's GL frame to
  `run/thermite-gl-frame.png`, so the two can be compared rather than described.
- **The viewpoint.** The player is moved to forty blocks above the surface, pitched
  down, and put in flight (`SectionDrawTest.positionForView`, reused): a camera
  inside a hillside sees no sky and no plants, and a falling camera changes the
  visible section set every frame, which for a renderer that packs the visible set
  means rebuilding it every frame for ever.

What this does not do, and what each missing piece is:

- **The HUD, clouds, the sun and the moon, entities and particles.** None of them
  are in a chunk section mesh, so none are drawn: the window shows terrain, sky
  colour and fog. They are separate vanilla renderers with their own shaders and
  vertex formats.
- **Input.** The SDL window is a presentation surface with no input handling, so the
  game's keyboard and mouse still go to Minecraft's GLFW window. Showing the SDL
  window makes it key and takes the game's mouse capture with it, so the renderer
  hands focus straight back with `glfwFocusWindow` — otherwise the game ignores
  every key until the player clicks back into it.
- **Texture minification.** The block atlas is uploaded as a single mip level and
  sampled with `NEAREST` mip mode, so distant leaves and grass alias into speckle.
  Vanilla's atlas is a layered mipmap; generating mips here needs
  `SDL_GenerateMipmapsForGPUTexture` and a linear mip filter.
- **Cost.** Packing a frame's geometry copies every visible vertex: at render
  distance 28 with all three layers that can be 7 million vertices and 200 MB, and
  before the rebuild was throttled to 4 Hz the frame rate fell to 9 fps while the
  view streamed. A still view at a modest section count is 50 fps. The real fix is
  a persistent vertex and index buffer per section — the vertices are world space
  and never change — instead of one buffer rebuilt per frame.

**20. What the rest of the frame draws, measured before any of it is built.**
Claim 19 draws the world; the HUD, entities, particles, weather and text are drawn
by other renderers with other shaders. Rather than guess at the order to implement
them, `RenderType.draw(MeshData)` — the one call every finished batch goes through —
is counted by `RenderTypeCensus` (`-PthermiteRenderTypeCensus`), together with each
render type's pipeline, shader pair and vertex format. In the rain, in the
disposable save, over five seconds:

```
render type census — 4 render types, 2717 batches/s, 1720018 vertices/s
  958691/s vertices, 544/s batches — weather
      [minecraft:pipeline/weather_no_depth_write; minecraft:core/particle -> minecraft:core/particle]
      VertexFormat[Position, UV0, Color, UV2]
  728841/s vertices, 1086/s batches — lines
      [minecraft:pipeline/lines; minecraft:core/rendertype_lines -> minecraft:core/rendertype_lines]
      VertexFormat[Position, Color, Normal, LineWidth]
  26097/s vertices, 544/s batches — entity_cutout
      [minecraft:pipeline/entity_cutout; minecraft:core/entity -> minecraft:core/entity]
      VertexFormat[Position, Color, UV0, UV1, UV2, Normal]
  6389/s vertices, 544/s batches — debug_point
      [minecraft:pipeline/debug_points; minecraft:core/debug_point -> minecraft:core/position_color]
      VertexFormat[Position, Color, LineWidth]
```

What that decides:

- **Weather is the biggest single item and the easiest.** It is `core/particle`
  with `Position, UV0, Color, UV2` — the terrain format without `Normal`, and a
  shader already in the 34-pair corpus. Rain is one vertex-format entry away.
- **Entities are next**: `core/entity` with `Position, Color, UV0, UV1, UV2,
  Normal` (36-byte pitch, with the overlay `UV1` the terrain format does not have),
  and one `DynamicTransforms` per entity — which is a uniform *per draw*, the thing
  SDL_GPU's four-pushes-per-slot limit makes impossible. Entities are therefore
  blocked on uniform buffers with offsets, not on shaders.
- **`lines` is not what it looks like.** 700k vertices/s across a thousand batches
  is not the block outline; something in this client draws a lot of lines, and it
  would be the third-biggest item if it turns out to be visible geometry.
- **No GUI, no text, no particles.** They are not in this list, so in this version
  they do not go through `RenderType.draw` — the GUI has its own path through
  `GuiRenderer`, and the census has to be extended to whatever that is instead of
  assuming the same funnel.

**22. Entities: the mobs, the hand and the items on the ground.** Claim 20 said
entities come next and are blocked on per-draw uniforms; the previous round showed
there are no uniform buffers to bind and that per-draw pushes stop taking effect
after four per command buffer. So the per-entity matrix arrives as the vertices:
`EntityCapture` copies each batch and the `ModelViewMat` that was current at the
draw, and `EntityLayer` applies that matrix to every position while it packs the
frame's buffer, then draws with an identity `ModelViewMat`. The same trick the
terrain pass uses for section origins, with a full matrix instead of an offset.

What is in the pass:

- **Two programs.** `core/entity` draws mobs, the hand and block entities;
  `core/rendertype_item_entity_translucent_cull` draws the items lying on the
  ground, which vanilla gives its own program and which were the one visible thing
  missing from the first version. Both take the same six attributes and the same
  four blocks, so they differ here only in pipeline state (cutout vs blended), in
  their samplers (the entity program also samples the 16×16 overlay) and in their
  vertex layout — the item program's `UV1` is a `vec2`, the entity program's is the
  overlay's `ivec2`, and the pipeline is built from the batch's own format
  description rather than a guessed pitch.
- **Three textures.** The render type's own texture as `Sampler0` in the fragment
  stage, and the overlay and the lightmap as vertex-stage samplers — the lightmap
  is bound from the vertex stage exactly as in the weather pass. Textures are
  uploaded by identifier and cached: entity textures come out of the resource pack,
  the block atlas is the one the terrain already uploaded, and any other atlas is
  dumped through the game's own `TextureAtlas.dumpContents` and uploaded when the
  PNG appears.
- **Lighting on the CPU.** Both programs are compiled with
  `NO_CARDINAL_LIGHTING`, so `vertexColor = Color`, and
  `minecraft_mix_light`'s result is baked into the colour instead: the batch's own
  normals against vanilla's two fixed directions
  (`normalize(0.2, 1.0, -0.7)` and `normalize(-0.2, 1.0, 0.7)`, straight out of
  `Lighting`'s static initialiser). That is not a shortcut for speed — SDL_GPU has
  no three-component byte vertex format, so Minecraft's 3-byte normal cannot be
  bound at all.

Evidence, in the disposable save, from one run:

```
SDL window view — 7800 frames (7800 presented, 0 skipped), 2054 sections visible,
4333 drawn (1762 SOLID, 1773 CUTOUT, 798 TRANSLUCENT; ...), 8732468 vertices,
4333 stored meshes (272889 KiB), weather 0 frames (0 vertices last),
entities 8/8 batches (3288 vertices last), 0 without a texture, 0 stale,
pushes vertex=[2, 2, 1] fragment=[2, 2, 1], swapchain 1708x960, 32 fps, 31 ms per frame
```

`8/8` is "every batch captured this frame was drawn", and the push count is the
frame's whole uniform budget by stage and slot — three pushes at most, against the
four that take effect.

Positions are checked rather than eyeballed: the first time a render type is drawn
its baked vertices are projected through the frame's own matrix and viewport and
the box is logged, so "drawn" and "drawn where vanilla put it" are different
claims:

```
entity entity_cutout_no_cull — minecraft:textures/entity/cow/temperate_cow.png,
    viewport box [926, 290, 933, 301]
entity entity_cutout_no_cull — minecraft:textures/entity/pig/temperate_pig.png,
    viewport box [157, 214, 919, 591]
entity entity_cutout — minecraft:textures/atlas/blocks.png,
    viewport box [81, 673, 1627, 1474]
```

The cow's box is 7×11 px, which is the distant cow in the game's own frame at the
same spot; the pig's covers the pigs; the block-atlas box runs off the bottom of
the frame because it is the held item, a block's width from the camera. The same
frame's reference check still passes (`sampled 182400 px: 441 magenta`).

What this does not do yet:

- **The entity tone.** Entities use the white lightmap and the frame's
  `ColorModulator`, so they are lit at full brightness — the same 1.55×-too-bright
  gap as the terrain in claim 21. The lightmap is the fix for both.
- **Translucent entity variants** (`entity_translucent`, which the hand uses) are
  drawn with the cutout pipeline: opaque, no blending. The hand's skin is drawn, it
  just cannot be translucent.
- **The damage overlay** is a white 16×16 texture, so a hurt mob does not flash.
  Vanilla's overlay texture is generated at runtime; the same `dumpContents` route
  would get it.
- **Item entities can lag a frame**: their texture is the item atlas, which has no
  file and has to be dumped through the game, so the first frames that draw an item
  skip it (`0 without a texture` is the count that says it has caught up). The
  reference frame waits for that count to reach zero.

**23. The real lightmap: the world lit by vanilla's own numbers.** Every pass up to
here uploaded a white 16×16 texture where the lightmap belongs, so every vertex
asked for full brightness and the day was faked with one `ColorModulator` for the
frame — measured at 1.55× too bright in the rain, and unable to make a torch glow.
1.21.11 builds that table on the GPU: `core/lightmap` takes a `LightmapInfo` block
and paints sky light down one axis, block light down the other, with the cubic that
makes a torch warm, night vision, darkness and a gamma curve. `LightmapLayer` runs
that program into a 16×16 target each frame, and the terrain, weather and entity
passes sample it as `Sampler2` exactly as before. `ColorModulator` is white again.

**Where the numbers come from.** Not from a re-derivation. The block is seven
floats — ambient light factor, sky factor, block factor, night vision, darkness,
world darkening, brightness — and two colours, and working them back out means
re-deriving half of `LightTexture.updateLightTexture`: option values, mob-effect
blends, environment attributes, the dimension's ambient light. Each of those is a
chance to be subtly wrong in a way nobody can see until the light is wrong. So
`LightmapCapture` reads them out of the block the game itself fills, through a mixin
on `Std140Builder`. The shader is vanilla's, the numbers are vanilla's, so the table
is vanilla's — including the parts this project has no business guessing at.

Evidence, from the disposable save at noon:

```
SDL window view — 6000 frames (6000 presented, 0 skipped), 2051 sections visible,
4329 drawn (...), 8722344 vertices, ..., entities 8/8 batches (2832 vertices last),
0 without a texture, 0 stale, lightmap ambient=0.00 sky=1.00 block=1.50 night=0.00
darken=0.00 gamma=0.50 skyColour=(1.00,1.00,1.00), pushes vertex=[2, 2, 1]
fragment=[2, 2, 1], swapchain 1708x960, 30 fps, 33 ms per frame
```

The table itself is read back once and written to `run/thermite-lightmap.png`, and
both of its axes are logged as grey levels, because "the lightmap is uploaded" and
"the lightmap is a ramp" are different claims:

```
sky ramp   (block 0)  [25 35 45 55 67 79 92 105 120 135 151 168 185 204 225 251]
block ramp (sky 0)    [25 39 54 69 85 101 118 135 152 169 186 204 222 244 252 252]
corners:  sky 15/block 0  #FBFBFB      block 15/sky 0  #FCFCFC
```

Sky light 0 is 25/255 and sky light 15 is 251/255: the day and the night both live
in that axis, and a torch lives in the other one. **And the frame's brightness now
matches the game's own**: median luminance over the same world region of both frames
from the same tick is 71.8 against 78.2 — a ratio of **0.92**, where the
`ColorModulator` stand-in measured 1.55. That entry guessed the residual 8% was the
fog; claim 24 replaced the fog and the ratio moved to 1.03, but it also found that
two runs do not show the same scene, so the guess is neither confirmed nor refuted.

What is still approximate:

- **The fog**, which claim 24 replaces: the block is now the game's own, but nothing
  consumes `FogSkyEnd` or `FogCloudsEnd` yet — they belong to the sky pass and the
  clouds, and this renderer draws the sky as one flat colour.
- **The lightmap's mip level.** Vanilla's light texture is 16×16 with no mips, and so
  is this one, so this is the one place where "no mips" is exactly vanilla's choice.
- **Rain and night are untested against the game's frame.** The mechanism is
  vanilla's shader fed vanilla's factors, and the factors are logged every report
  (`sky=1.00` at noon); a rain or night run would show them move, and the frame
  comparison is the check to repeat.

**24. The fog is the game's own block, not a guess from the render distance.** Up to
here every pass filled `Fog` from the render distance — environmental start at 35% of
it, end at 95%, render-distance start at 75%, sky and clouds at the far plane. That
is a plausible haze and not what Minecraft draws: in 1.21.11 the fog comes from five
environment attributes (`FOG_COLOR`, `FOG_START_DISTANCE`, `FOG_END_DISTANCE`,
`SKY_FOG_END_DISTANCE`, `CLOUD_FOG_END_DISTANCE`) through `FogRenderer`, which picks
one of six sources by fog type — lava, water, powder snow, atmospheric — and writes
the result into a 64-byte block. Re-deriving it means re-deriving the attribute
probe, all four overrides, blindness and darkness on top. So it is read instead:
`FogRenderer.updateBuffer` takes the block's seven values as parameters and does
nothing but write them, so `FogCapture` copies them at that method's head, and
`WholeViewScene` fills `FogColor`, the four distances and the two ends from it. The
offscreen renderers, which have no game frame behind them, keep the old stand-in.

The numbers are checkable against `FogRenderer`'s own arithmetic, which is why the
report prints all seven and every report from this run shows the same block:

```
fog colour=(0.75,0.84,1.00,1.00) env=0.00..1024.00 distance=403.20..448.00
sky=448.00 clouds=1024.00 (colour = the frame's fog colour)
```

28 chunks of render distance is 448 blocks, and `403.20 = 448 − clamp(448 / 10, 4,
64)`: that is `FogRenderer.setupFog`'s own expression for where the render-distance
fade starts, computed from the render distance the fog was set up with, not from any
number this renderer chose. `sky=448.00` is `min(renderDistance, SKY_FOG_END_DISTANCE)`
and `clouds=1024.00` is the cloud attribute unchanged. A transposed block, the wrong
fog source or a distance in the wrong slot would not reproduce those three
relationships at once. The colour is cross-checked against the frame the report is
about: `renderLevel` is handed the same `Vector4f` that `setupFog` just wrote, so the
report says `(colour = the frame's fog colour)` and would say
`(colour DIFFERS ...)` if the two captures came from different frames.

**What it changed.** At 400 blocks vanilla is 39% fogged and only reaches the fog
colour at the render distance edge; the stand-in was 90% fogged at 400 and fully
fogged at 425.6. The two frames taken at the same tick now agree pixel by pixel over
the world region `(200, 200)–(1500, 700)`, split into three horizontal bands:

```
band        ours   game   median|Δ|   mean|Δ|
far         74.2   72.7        5.6       8.2
middle      70.8   69.0        6.0       9.2
near        78.1   75.4        6.3      11.0
```

so the difference is a few levels out of 255 rather than a different picture, and the
whole-region median luminance is 74.4 against 72.2 — ratio 1.03.

**What this run cannot say.** The lightmap entry's 0.92 came from a run whose game
frame measured 78.2; this run's game frame measures 72.2, and the `SDL window view`
passes that frame through untouched. The two runs do not show the same scene — the
camera is placed wherever the disposable save left the player, above the surface at
that `x, z` — so "0.92 → 1.03" is a comparison of two scenes, not of two fogs. It is
consistent with removing a haze that was too strong, and it is not a measurement that
could have failed for the reason under test. The controlled evidence is the block's
contents above; a controlled tone measurement needs both fogs in one run.

**25. The GUI is a different funnel, counted: five pipelines and 84 vertices a frame.**
Claim 20 found the HUD and text absent from `RenderType.draw` and left the census to be
extended to "whatever that is". It is `GuiRenderer`: a screen collects render state,
`GuiRenderer` turns it into meshes, and each mesh becomes a `Draw` with its own
pipeline, textures, scissor and index buffer. `GuiRenderer.recordMesh` is called once
per finished mesh, with the builder, pipeline, texture setup and scissor all in hand,
and immediately builds the mesh — so a head injection there is the last point that can
see the geometry without consuming it (`BufferBuilder` keeps its vertex count private,
which is what `VertexCounter` and a two-line mixin are for). `GuiCensus`
(`-PthermiteGuiCensus`) counts it; a second injection at `GuiRenderer.render` counts GUI
frames, because a rate per second is not a count per frame (see the entry below).

The numbers below are from one run that enabled **both** censuses, so "the GUI is not in
the render-type census" is an observation from a single frame sequence rather than a
comparison across runs. In the disposable save, 5 s each:

```
render type census — 3 render types, 1799 batches/s, 589038 vertices/s over 5.0 s
  lines, entity_cutout, debug_point  (no gui_*, and no text)
GUI census — 5 pipelines, 2946 GUI frames, 5.0 draws/frame, 2947/s draws,
             49505/s vertices over 5.0 s
```

| pipeline | draws/frame | vertices | format | shaders | blend (src / dst) | textures |
| --- | --- | --- | --- | --- | --- | --- |
| `gui_textured_premultiplied_alpha` | 1 | 40 | `Position, UV0, Color` | `position_tex_color` | `ONE` / `ONE_MINUS_SRC_ALPHA` | UI items atlas 512² |
| `gui_text` | 1 | 24 | `Position, Color, UV0, UV2` | `rendertype_text` | `SRC_ALPHA` / `ONE_MINUS_SRC_ALPHA` | font 256² + `Light Texture` 16² |
| `gui_textured` | 1 | 12 | `Position, UV0, Color` | `position_tex_color` | `SRC_ALPHA` / `ONE_MINUS_SRC_ALPHA` | GUI atlas 1024² |
| `vignette` | 1 | 4 | `Position, UV0, Color` | `position_tex_color` | `ZERO` / `ONE_MINUS_SRC_COLOR` | 256² |
| `crosshair` | 1 | 4 | `Position, UV0, Color` | `position_tex_color` | `ONE_MINUS_DST_COLOR` / `ONE_MINUS_SRC_COLOR` | GUI atlas 1024² |

Every pipeline reports exactly `1.0 draws/frame` and `noDepthTest=true`, and the whole
HUD is 5 draws, 84 vertices and 4 textures a frame. That is the number to hold against
the world's 4,348 draws and 9.7 million vertices: **the GUI is not a throughput problem,
it is a data-model problem.** One small vertex buffer, one draw per pipeline, nothing
worth batching harder than vanilla already does.

Only one of those textures carries a label (`UI items atlas`), so the census prints
labels where the game set one and sizes where it did not; the 256² beside
`rendertype_text` is the font atlas and the 1024² the widget atlas by pipeline and size,
not by name. That is a limitation of what a `GpuTextureView` exposes, not of the count.

What the count decides:

- **Three vertex formats, and none of them is the terrain's.** `Position, UV0, Color` is
  24 bytes, `Position, Color, UV0, UV2` is 28, and a screen's background
  (`minecraft:pipeline/gui`, `core/gui`, 1648 vertices in one draw, no textures) is
  `Position, Color` at 16. The terrain's 32-byte `Position, Color, UV0, UV2, Normal` is
  not one of them, so the GUI needs its own `SdlGpuVertexFormat.Layout`s; it is not a
  reuse of the section layout.
- **Blend state is what multiplies the pipelines, not shaders.** Three of the five share
  `core/position_tex_color` and the same format and differ only in blend, and two of
  those are not alpha blending at all: the vignette mixes by `ZERO/ONE_MINUS_SRC_COLOR`
  (it can only darken) and the crosshair by `ONE_MINUS_DST_COLOR/ONE_MINUS_SRC_COLOR`
  (it inverts). SDL_GPU has all four factors, so this costs one pipeline object each and
  no new code.
- **Text is lit by the world's lightmap.** `core/rendertype_text` fetches
  `texelFetch(Sampler2, UV2 / 16, 0)` in the vertex stage — the lightmap as a vertex
  sampler, indexed by `UV2`, exactly the arrangement the terrain pass already has — and
  the census shows the `Light Texture` 16² bound alongside the font atlas. Claim 23's
  table is therefore already the right one for the HUD.
- **The GUI draws with the fog off, and it has to.** `GameRenderer` calls
  `guiRenderer.render(fogRenderer.getBuffer(FogMode.NONE))`, and `getBuffer(NONE)` is the
  empty block: `FogColor = (0, 0, 0, 0)` with all six distances at `3.4e38`. `apply_fog`
  mixes by `fogValue * FogColor.a`, so alpha 0 disables it. A GUI pass that pushed the
  world's `Fog` block (claim 24) would fade the HUD towards the sky by its distance from
  the screen origin — a wrong pixel that looks like a wrong shader.
- **A screen is not the HUD.** The same run's first report caught the loading screen: 7
  pipelines, adding `core/gui` and `mojang_logo` with a `SRC_ALPHA/ONE` blend. The GUI
  pass will need that set too, but it is a different set, and the census separates them
  by pipeline name.

The check that could fail: the two censuses ran in one process and neither lists the
other's pipelines — `lines`, `entity_cutout` and `debug_point` are in the render-type
census and the five `gui_*`/`vignette`/`crosshair` pipelines are in the GUI census, with
no overlap. Both hooks are separate code paths into separate classes, so a `recordMesh`
that also served non-GUI draws, or a GUI element that still went through
`RenderType.draw`, would show up as an overlap in exactly that pair of lists.

**26. The HUD draws: five pipelines, 84 vertices, the game's own textures, where vanilla
puts them.** Claim 25 counted the GUI without drawing any of it. This draws exactly that
count: `GuiCapture` copies each mesh the game builds and `GuiLayer` replays it in one pass
over the whole frame.

*How the geometry gets here.* `GuiRenderer.recordMesh` is the funnel; `GuiRendererMixin`
arms `GuiCapture` at its head (pipeline, texture setup and scissor in hand) and
`BufferBuilderMixin` copies the mesh at the return of `BufferBuilder.build()`, which
`recordMesh` calls immediately. The vertices are copied exactly as the game packed them.

*One program per shader pair, one pipeline per blend equation.* Three of the HUD's five
pipelines share `core/position_tex_color` and the same 24-byte format and differ only in
blend, so the shader pair is compiled once and each pipeline is built from the game's own
`BlendFunction`, factor by factor:

```
GUI program core/position_tex_color ready — blocks vertex=[DynamicTransforms, Projection]
    fragment=[DynamicTransforms], samplers vertex=[] fragment=[Sampler0]
GUI program core/rendertype_text ready — blocks vertex=[DynamicTransforms, Projection]
    fragment=[Fog, DynamicTransforms], samplers vertex=[Sampler2] fragment=[Sampler0]
GUI draw order — [pipeline/vignette, pipeline/crosshair, pipeline/gui_textured,
                  pipeline/gui_textured_premultiplied_alpha, pipeline/gui_text]
```

Text is lit by claim 23's lightmap, fetched by the vertex stage as `Sampler2`;
`position_tex_color` needs no vertex sampler at all.

*The GUI's own matrices, and no fog.* GUI vertices are screen pixels: vanilla projects
them with `setOrtho(0, width/guiScale, height/guiScale, 0, 1000, 11000)` — y inverted — and
translates z by -11000 in `ModelViewMat` (`GuiRenderer`, `CachedOrthoProjectionMatrixBuffer`).
Both were read from the game and are reproduced with those numbers. The fog is the empty
block (`FogColor(0,0,0,0)`, every distance `3.4e38`) because `GameRenderer` hands
`GuiRenderer` `FogMode.NONE`; without it `apply_fog` would fade the HUD towards the sky by
its distance from the screen origin.

*Textures: the game's own pixels, and two flags it does not set.* The font atlas and the
item atlas exist only as GPU textures, and the route from another device's texture to this
one is the game's own dump — `TextureUtil.writeAsPNG`, the same call `TextureAtlas.dumpContents`
uses for the block atlas (claim 15). Two of the HUD's four textures are created without
`USAGE_COPY_SRC`, so the copy is refused:

```
java.lang.IllegalArgumentException: Texture needs USAGE_COPY_SRC to be a source for a copy
```

The item atlas is created as a colour target and a sample source only (`GuiRenderer`,
usage `12`), and every `ReloadableTexture` (the vignette) is created with `COPY_DST |
TEXTURE_BINDING` only. Two `@ModifyArg`s OR in the flag where those textures are created.
All four then upload from the game's own dump:

```
GUI texture 710-256x256 uploaded at 256x256
GUI texture 670-1024x1024 uploaded at 1024x1024
GUI texture UI_items_atlas-512x512 uploaded at 512x512
GUI texture 695-256x256 uploaded at 256x256
```

*The push budget.* The GUI's pushes are counted in the same per-slot counters as the world's,
because both are in one command buffer, and the pass de-duplicates a push whose block layout
matches the one before it:

```
GUI 5/5 meshes, 84 vertices, 5 draws, 4 textures, 0 without a program, 0 without a
    pipeline, 0 without a texture, 3720 frames drawn, 1 coalesced, pushes 7 (+3 matching
    layouts), pushes vertex=[4, 4, 1] fragment=[4, 3, 1]
```

Four is the ceiling claim 18 measured, and the GUI puts three slots exactly at it. The
de-duplication is what keeps it legal: without it the four `position_tex_color` batches would
each push `DynamicTransforms` again and the slot would see seven. A third GUI program
(`core/gui`, for a screen's background) would push past four and needs a different route.

*Where it lands.* The reference frame is rendered twice — with and without the GUI — and both
are compared against the game's own frame, same tick, same world. The hotbar's rectangle is
vanilla's own `182x22` GUI units at the bottom centre, the crosshair `16x16` at the centre:

```
hotbar [490, 872, 728, 88] (GUI scale 4): 96.9% of pixels within 24 levels of the game's
    own frame with the GUI, 7.0% without it
crosshair [822, 448, 64, 64]: 95.1% with, 88.9% without
whole frame [0, 0, 1708, 960]: 88.4% with, 82.4% without
```

96.9% against 7.0% in the hotbar is the claim: the HUD is drawn, and it is drawn where
vanilla puts it. The metric can fail for the reason under test — a HUD drawn at the wrong
scale, the wrong corner or the wrong blend would drop the "with" number towards the "without"
one — and the two images differ only in the `gui.draw` call, which is why both are measured.

**27. The atlas is mipmapped, and a GUI texture is re-read when it changes.**

**Mip levels.** The block atlas is 2048x2048 and was sampled with no mip levels, so
the distant terrain in the SDL window shimmered into speckle where the game's own
frame is smooth. It now has all twelve levels, generated on the GPU once:

```
Thermite: SDL window view — atlas 2048x2048 uploaded with 12 mip levels, generated on the GPU
```

`SDL_GenerateMipmapsForGPUTexture` aborts on a texture that lacks `COLOR_TARGET` (an
SDL debug assertion, `GenerateMipmaps texture must be created with SAMPLER and
COLOR_TARGET usage flags!`), so the atlas is created with both flags and the
generation is waited on before the first frame samples it. Two samplers are built from
one description: `sampler` minifies `LINEAR` with mip filtering and magnifies `NEAREST`
(vanilla's atlas is nearest above and linear below), and `samplerNoMips` is identical
except that it samples level 0 only.

The reference frame is then rendered **three** times: with the GUI, without it, and
with it using `samplerNoMips`. The first two answer "is the HUD there"; the second and
third answer "did the mip levels help", and the only difference between them is the
sampler:

```
distant terrain speckle in band [213, 240, 1281, 240] of 1708x960: 17.1% of adjacent
    pixel pairs differ by more than 12 levels with mipmaps, 20.6% without them
    (atlas mips generated, 12 levels)
```

Same frame, same tick, same vertices, same passes; 17.1% against 20.6% is the claim.
The metric can fail for the reason under test — a sampler that ignored the levels
would give the same number twice, and a wrong minification filter would push the
mipmapped number *up* — and the band is the far half of the screen where minification
is strongest by construction.

**A GUI texture is not a constant.** The HUD worked and screens did not: some
characters were blank and only some inventory icons appeared. The cause was that each
of the game's GUI textures was dumped **once**. The font atlas gains a glyph the first
time it is drawn, and the item atlas is *repacked* as more items are needed — opening
the inventory changed it from 512x512 to 1024x1024 in the run that found this:

```
GUI texture UI_items_atlas-512x512 uploaded at 512x512
GUI texture 718-256x256 uploaded at 256x256              ← a new font atlas, from the screen
GUI texture UI_items_atlas-1024x1024 uploaded at 1024x1024   ← the same atlas, repacked
```

So a texture is re-read when what is asked of it changes. The signal is the vertices of
the batches that sample it, hashed each frame: a new glyph or a newly packed icon
arrives as new UVs, and nothing else in the HUD moves. The copy in use stays bound until
its replacement lands, and is released only then, so a frame never draws a hole. Three
guards make that affordable:

- **Once per frame, not once per batch.** Several batches sample the item atlas; asking
  the same question per batch counted the same frame several times and re-read the atlas
  every frame (seventy-five reads in two minutes, with nothing on screen changing).
- **The request must hold for three frames.** Vanilla only rebuilds a GUI mesh when its
  content changes, so the captured set alternates between "everything" and "the ones
  that were rebuilt", and its hash alternates with it. A real change stays in the set.
- **At most one read per texture per half second, and one every 30 s regardless.** The
  item atlas is repacked while an animated icon is on screen, so the request changes
  several times a second; the 30 s read is the net for content that changes without the
  geometry moving.

Measured over a two-minute run that includes opening the inventory: forty-two reads
in total, thirty of them the startup burst where each texture is first seen and then
re-read as its content settles, and the steady state **exactly five reads per 30 s** —
one per texture, all of them the age net. Before the three guards it was eighty.

**28. What the heap is actually made of: 1413 MiB live, 2048 used, and 590 of the live set is ours.**

The window's progress line carries the heap against its ceiling and, every ten
seconds, what survives a forced collection. The two numbers answer different questions,
and only both together say whether the renderer is *holding* memory or *churning*
through it:

```
heap 1672/2048 MiB, 1413 live after a collection, swapchain 1708x960, 30 fps, 33 ms per frame
```

`-Xmx` is not set for `runClient`, so on this 8 GiB machine the JVM's ceiling is 2 GiB and
the whole-view scene is against it — 1413 MiB live, the rest allocation churn, GC running
continuously. Of that live set, two arrays are this renderer's:

- **293 MiB** of stored section meshes (`SectionMeshCapture` keeps every captured mesh,
  because a frame is rebuilt from them).
- **~300 MiB** of packed frame vertices: 9.38 M vertices at a 32-byte pitch.

Both are the same geometry, held twice. That is the memory problem, and it is measurable
now: the live figure is the number that has to move, and it cannot move because of
allocator tuning.

*The cheap fixes did not move it, and it is worth saying which is which.* The scratch
array is now reused between rebuilds instead of allocated per rebuild, the index pattern
is shared instead of expanded per section (28 MiB of indices and 4,000 `short[]` per
rebuild became 98 KiB), and the staging copy is a `memcpy` instead of 300 million
`mapped.set` calls — which is worth what it costs, 26 fps to 30 at the same view — but
the *peak* is unchanged at 2048, because a reused 300 MiB array is live memory rather
than garbage. Reuse traded garbage for retention, and the ceiling did not care.

**29. A screen draws: `core/gui`'s panel, measured against the game's own frame with the screen open.**

The one batch a screen draws that the HUD never does had no program. It has one now —
`core/gui`, `Position, Color` at 16 bytes, no textures — and with the inventory open the
funnel reports `13/15 meshes`, `0 without a program`:

```
GUI program core/gui ready — blocks vertex=[DynamicTransforms, Projection] fragment=[DynamicTransforms], samplers vertex=[] fragment=[]
```

Its shaders declare the same two blocks as the HUD's, so it costs no new uniform data —
and the push de-duplication now keys on the *layout* rather than on the program, because
every GUI program's blocks are filled from the same projection and the same translate.
Keying on the program name made each one push again: a screen's pushes fall from
`vertex=[10, 10, 1]` to `vertex=[8, 8, 1]`, against `[4, 4, 1]` for the HUD alone.

*The measurement.* With `-PthermiteOpenInventory` the screen now opens at frame 60 — before
the reference frame at 150 rather than after it — so the frame compared against the game's
own is a frame with a screen open, and the inventory's own panel (`176x166` GUI units at
the centre) is a region:

```
hotbar [490, 872, 728, 88] (GUI scale 4): 23.8% with the GUI, 5.1% without it
crosshair [822, 448, 64, 64]: 65.0% with, 5.2% without
screen panel [502, 148, 704, 664]: 89.9% with, 3.8% without
whole frame [0, 0, 1708, 960]: 34.1% with, 2.4% without
```

89.9% against 3.8% over the panel is the claim: the screen's own quad draws, and it draws
where vanilla puts it. The metric can fail for the reason under test — a wrong ortho, a
wrong blend or a missing program would land near the "without" number, as the panel did
before `core/gui` existed.

Three numbers in that list are not what they look like, and each is explained by the
screen being open rather than by a regression:

- The **hotbar** reads 23.8% here against 97.5% in claim 27, because with a screen open
  vanilla covers the whole frame with the screen's background before the HUD; the same
  run's HUD-only frames still report the earlier figure. The `crosshair`, likewise, is
  behind the panel.
- The **whole frame** at 34.1% is the part that is still missing: a screen also draws the
  *blurred world* behind the panel, which is a post-processed framebuffer the mesh funnel
  never sees. `core/gui` is the dimming quad on top of it.
- The **speckle** band lands inside the panel in this run (5.3% against 5.5%), which is
  why the mip claim is measured in a run without a screen.

*The flash.* Every GUI texture was read from inside the frame: `TextureUtil.writeAsPNG`
is a GL operation on Minecraft's own context that binds and unbinds textures and
framebuffers, and it ran after the game had drawn and before it presented — so the game's
window showed whatever the dump left bound, once per GUI content change. The reads now
happen on the client tick, between frames, and a frame that needs a fresh copy draws the
copy it already has. This is recorded as fixed by construction, not by eye: the run that
would have watched the game's window for a flash did not get far enough to be watched.

**30. One vertex buffer per section, uploaded once: the frame is a draw list.**

The whole-view pass no longer packs anything. `WholeViewScene.build` returns the sections
it draws (`List<Captured>`), their quad index counts and the layer ranges; `SectionBuffers`
holds one vertex buffer per cached section mesh, uploaded the first time a frame draws it;
`record` binds that buffer and draws `6 * quads` from index 0, because every section's
indices are the same `0,1,2, 0,2,3` pattern and the draw's `vertexOffset` is 0 in a buffer
that starts at the section's own first vertex. `Buffers` keeps only the shared index
pattern, sized to the largest section.

Uploads happen before the pass is recording, never inside the draw loop: a buffer created
mid-pass would acquire and submit a command buffer of its own for every section.

```
2047 sections visible, 4323 drawn, section buffers 219 MiB on the GPU, 12983 uploads,
heap 1648/2048 MiB, 1484 live after a collection, swapchain 1708x960, 39 fps, 26 ms
```

Against the packed frame's `30 fps, 33 ms` at the same view, and no 300 MB array built four
times a second.

*The budget was not enough to make it a cache.* With only a byte budget the section
buffers reached 511 MiB and 11,239 uploads for 2,792 drawn sections — each section
re-uploaded about four times as it fell out of the back of the cache and later came back
into view, because a section behind the player keeps its buffer until the budget forces
the eldest out. Dropping everything the frame does not draw (`retain`) took the cache to
219 MiB and made the upload count track the number of sections ever seen rather than the
number of frames.

*And the live set did not move, which is the lesson.* 1,484 MiB live at 2,047 sections
against 1,413 at 1,934 with the packed frame. The pack was never live — it was freed
right after the upload (claim 28), so it was churn, not retention. What the packing cost
was allocation and bandwidth, which is where the 33 ms → 26 ms came from; what is still
held is the ~293 MiB of section meshes the capture keeps on the CPU, and that is the next
and only remaining copy.

**31. Anisotropic sampling, and the dual-window flag.**

The atlas sampler filtered linearly in both directions, which is wrong for a plane seen
at a grazing angle: the mip level is chosen from the longest axis, so the ground's and a
grass plant's diagonal quads crawl and pop as the camera turns, even with the mip levels
present. Vanilla asks for 16x anisotropy. `createSampler` now sets `maxAnisotropy = 16`
when its `enableAnisotropy` argument is set, and the atlas is created with it:

```
speckle in band [213, 240, 1281, 240] of 1708x960: 16.3% of adjacent pixel pairs differ
    by more than 12 levels with mipmaps, 20.7% without them
```

16.3% against 17.0% for mips alone is a small change in a still-frame metric, which is the
point: the artefact this addresses is motion, and a single frame can only show the texel
pattern, not the crawl. The A/B is now mips+anisotropy against neither, so the two
variables are no longer separated — the earlier 17.0/20.6 measurement is the one that
isolates the mip levels, and this one is only "the sampler is closer to vanilla's".

`-PthermiteDualWindow` sets `-Dthermite.dualWindow=true`, logged in the arming line. It is
true by default because the reference frame is drawn by the game's own GL path and nothing
has been removed yet; the flag exists so that keeping both windows stays a deliberate mode
once GL starts coming out, rather than something that quietly disappears with it.

**32. Lines: the block outline and the hitboxes draw, as a line list.**

The entity funnel refused four render types by name - `lines`, `debug_point`,
`entity_shadow`, `leash` - and `lines` is the one that mattered: the block outline, the
hitboxes, and everything else vanilla draws with `core/rendertype_lines`. It was refused
because the capture had no kind for it, and it could not simply be added: SDL has no
three-component `BYTE` format and the line vertex format ends in Minecraft's packed
normal (`Position, Color, Normal`, pitch 20). The normal is now *omitted* from the layout
rather than the batch being dropped (`MinecraftVertexFormats.layoutIgnoring`), which leaves
the shader's `Normal` input unbound and read as zero: the lines shader uses it only to
widen each line along its own normal, so the line is one pixel instead of three.

Two more things were topology, not capture:

- A line list drawn as `TRIANGLELIST` connects vertices that never formed a triangle, so
  the box comes out as a web. `pipeline` now picks `LINELIST` for `Kind.LINES`.
- A line batch has no texture; the capture demanded one and its indices are `0,1, 2,3, ...`
  rather than the quad pattern.

```
entity program core/rendertype_lines ready — blocks vertex=[Globals, DynamicTransforms, Projection] fragment=[Fog, DynamicTransforms]
entity batch lines — texture null, 116 vertices, 174 indices
entities 11/11 batches (3600 vertices last), 0 without a texture
```

`-PthermiteDebugLayers` spawns 32 particles and is what exercises the rest of this.

*And particles are still not drawn, for a different reason.* `core/particle` is compiled
(weather already used it), `Kind.PARTICLE` captures anything drawn with it through
`RenderType.draw` - and 32 spawned flame particles produced **no batch at all**: not
captured, not refused, not named. So particles in this version do not go through the
render-type funnel the capture observes, and the next step is to find the path they do
take (the submit-node collector, most likely) rather than to add a filter. A kind that
never matches and a kind that matches nothing look identical in a draw count; they are
told apart by the capture log, which is why it names every batch it refuses.

**33. A screen dims the frame, and particles are not where the rest of the geometry is.**

With a screen open the window drew the world at full brightness under the panel, because
nothing told it that a screen replaces the world with a dimmed copy of itself. The dim is
reachable and the blur is not: vanilla blurs the game's own framebuffer through a
post-process (`GuiRenderState`'s `BEFORE_BLUR`/`AFTER_BLUR` strata sit around it), so there
is no texture for this renderer to sample, but the dark quad over the whole frame is the
same `core/gui` program the panel uses, in GUI units. Drawing it before the GUI moves the
whole-frame agreement from 34.1% to 89.5%, and the hotbar from 23.8% to 97.9% — the hotbar
number was low because vanilla has it dimmed behind the screen, not because the HUD was
wrong:

```
screen panel [502, 148, 704, 664] (GUI scale 4): 88.1% with the GUI
hotbar [490, 872, 728, 88]: 97.9% with
whole frame [0, 0, 1708, 960]: 89.5% with
```

What is still missing there is the blur alone, which is a post-process rather than a mesh.

*Particles take a different path, and it is now named.* `-PthermiteDebugLayers` spawns 32
flame particles; they produce no `RenderType.draw` call at all, so `Kind.PARTICLE` never
matches. A mixin on `ParticleFeatureRenderer.render` prints what does arrive:

```
particle path — 1 group state(s): QuadParticleRenderState Map int
```

That is the new render system's particle path: `ParticleEngine.extract` fills a
`QuadParticleRenderState` holding, per layer, a `float[]` and an `int[]` per particle, which
`ParticleFeatureRenderer` writes into a `MappableRingBuffer` and draws through a
`RenderPass` — no `MeshData`, no `RenderType`. So drawing particles means capturing either
that ring buffer's bytes (with the layer's texture and format) or the float array and
rebuilding the quads, not adding accept-rules to the existing capture.

**34. Thrown items bind: the packed normal is dropped, not the batch.**

An ender pearl, a snowball, a splash potion and an arrow are entities, drawn through
`core/rendertype_item_entity_translucent_cull` with the 36-byte item format. Their batches
were captured and then dropped by the pipeline:

```
cannot be given pitch 36: Position@0=float3, Color@12=ubyte4, UV0@16=float2, UV1@24=short2,
    UV2@28=short2, Normal@32=byte3 — BYTE has no 3-component SDL format (only 2 or 4)
cannot be given pitch 23: Position@0=float3, Color@12=ubyte4, Normal@16=byte3,
    LineWidth@19=float1 — same
```

The fix is one decision: the entity program declares `Normal` (that is what the CPU bake
shades with) and keeps it, while `ITEM`, `PARTICLE` and `LINES` are compiled with
`NO_CARDINAL_LIGHTING`, declare no `Normal` at all, and must have the element *omitted* from
the layout. The first attempt only fell back when the layout itself threw, which it never
does — `MinecraftVertexFormats` maps `BYTE` happily and the failure is in `toVertexInput` —
so the batch still failed and lines lost their fix for a run. After the change no batch
reports an unbindable format, the funnel draws 3 of 3 batches, and the line batch is back
(`416 vertices, 624 indices`).

*The ender pearl itself is still unobserved.* A client cannot add an entity the integrated
server does not know about — `addFreshEntity` on `ClientLevel` does nothing useful — so the
diagnostic spawns one and no pearl batch appears. The format that broke thrown items is what
was fixed and measured; the pearl is the same format, but "same format, therefore fixed" is
an inference, and the way to close it is a `/summon` on the disposable save's server.

**35. Particles are captured from the path they actually take.**

Particles never reach `RenderType.draw`, so the entity funnel's accept-rules could not help:
`ParticleEngine.extract` fills a `QuadParticleRenderState` with a `float[]` and an `int[]` per
particle, and `ParticleFeatureRenderer` writes those into a ring buffer and draws them through
a `RenderPass`. The capture now runs there instead, and it does not reimplement the quad
maths: the state's own `renderRotatedQuad(VertexConsumer, 12 floats, light, colour)` is called
with a consumer that writes the particle layout (`Position, UV0, Color, UV2`, pitch 28). The
twelve floats are position, the rotation quaternion and the four corner radii — the game's
particle parameters, not vertices — which is why calling its builder is the only way to get
the quads right.

```
particle program core/particle ready — blocks vertex=[DynamicTransforms, Projection] fragment=[Fog, DynamicTransforms]
particle harvest — 2 layer(s), counts 163 19
particle layer particle textures/atlas/particles.png — 4 vertices, first at (-9.032337, -7.7278643, -1.7168858), uv (0.7519531, 0.66015625)
entities 5/5 batches (3120 vertices last), 0 without a texture
```

182 particles harvested into two layers (the atlas is one texture; the layers differ in
blending), sane camera-relative positions and atlas UVs, and both drawn by the entity layer
with `core/particle` and the particle atlas as its texture.

*What is not verified: where they land.* The batch's screen box prints `[0, 0, 0, 0]` with
those vertices going in, and it prints the same with the harvested model-view and with
identity, which points at the box diagnostic rather than at the transform — but "the
vertices are right" and "the vertices are on screen" are different claims, and this is the
second of them.

Two mixin lessons paid for here. A mixin class is not a type another mixin can cast to
("unable to find corresponding type"), so the harvest is reached through an interface the
mixin implements; and everything in `dev.thermite.mixin` is owned by the mixin config, so
such interfaces cannot live there either ("is in a defined mixin package") — both were
startup crashes, not wrong pixels.

**36. Particles draw, in front of the camera, where they were spawned.**

Particles never reach `RenderType.draw`, so the entity funnel's accept-rules could not help:
`ParticleEngine.extract` fills a `QuadParticleRenderState` with a `float[]` and an `int[]` per
particle, and `ParticleFeatureRenderer` writes those into a ring buffer and draws them through
a `RenderPass`. The capture runs there, and it does not reimplement the quad maths: the
state's own `renderRotatedQuad(VertexConsumer, 12 floats, light, colour)` is called with a
consumer that writes the particle layout (`Position, UV0, Color, UV2`, pitch 28). The twelve
floats are position, a rotation quaternion and four corner radii - particle parameters, not
vertices - which is why calling its builder is the only way to get the quads right.

```
particle harvest — 2 layer(s), counts 163 19
particle packing check — batch 542e24c0 942bebbf 70ab953f ... , packed 542e24c0 942bebbf 70ab953f ..., pitch 28
entity particle textures/atlas/particles.png — viewport box [774, 364, 939, 554] vertices 192
    positions (0.42028856, 0.0921444, -3.3424551) (0.42028844, 0.37345192, -3.342455) ...
entities 9/9 batches (4032 vertices last)
```

182 particles harvested into two layers, byte-identical from the capture's batch into the
frame's packed buffer, and a 165x190 px box near the centre of 1708x960 with positions three
blocks in front of the camera - which is where the diagnostic spawns them.

*Three wrong turns to get that, all in the diagnostics rather than the renderer, and all worth
naming because each looked like a rendering bug:*

- The burst was spawned at the player's feet and measured two seconds later, ten blocks off to
  the side: `viewport box [-530, 918, -114, 1343]`. "Drawn" and "on screen" are separate
  claims, and the spawn point was the thing that separated them.
- `box()` and the position dump read a batch's place in the packed buffer by multiplying a
  **vertex count** by the pitch. The batches in one frame do not share a pitch (an entity is
  36 bytes, a particle 28), so the reader landed inside the wrong vertex - in UVs, then in
  denormals and NaN - for a batch whose bytes were provably identical at every step. The
  packed record now carries the byte offset alongside the vertex offset, and that is the only
  thing that made the numbers sane.
- The first version of the fix "corrected" the multiplier in the wrong direction, which made a
  good batch read as `(NaN, 0.6875, 0.40625)` - a UV where a position belongs - and produced a
  confident paragraph in this document claiming the capture was broken. The byte-level check
  that disproved it took one run.

**37. Particles are drawn and cannot be seen, and the picture is what said so.**

The numbers said the particles were fine; the frame said otherwise. Rendering the same tick's
frame and reading it back:

- our frame: terrain, rain, HUD - and no flames where the game's own frame has them;
- the capture: two layers, hundreds of particles;
- the geometry: `viewport box [774, 364, 939, 554]`, positions three blocks in front of the
  camera, byte-identical from the capture into the frame's buffer;
- the vertex bytes: `... ffffffff ...` - opaque white in the colour;
- the texture: the particle atlas dumped to `run/thermite-particles-atlas.png` has real
  sprites in it.

So everything that can be checked before the shader is right, and nothing appears. The
remaining possibilities are all in the shading, and the particle shaders say which are worth
testing:

```glsl
// particle.vsh
vertexColor = Color * texelFetch(Sampler2, UV2 / 16, 0);
// particle.fsh
vec4 color = texture(Sampler0, texCoord0) * vertexColor * ColorModulator;
if (color.a < 0.1) discard;
```

Three multipliers, three ways to be invisible: the lightmap fetch (a wrong `UV2` packing or a
stale lightmap gives black), the texture sample (a UV in the wrong space gives transparent,
which the `discard` turns into nothing at all), and `ColorModulator` (a block this renderer
fills itself). One of them is zeroing the colour, and the way to name it is to force each to a
known value in turn - full light, white texture, opaque and no depth test - and photograph the
frame after each.

That is where this stands: the capture is done, the geometry is done, and the last mile is a
shading question with three candidates and a one-run test each. What is *not* acceptable is the
state before the frame was read: a paragraph in this document claiming the capture was broken,
based on a box computation and no picture.

**38. Particles: the light was the multiplier, and it is now forced.**

Three candidates, one run. Forcing every particle's light coordinate to the bright corner of
the lightmap - without touching the pipeline, the texture, the geometry or the blending - puts
the flame burst on screen exactly where vanilla has it:

```
-PthermiteParticleLight   →  the flames appear, same frame, same place, same size
```

So the loss was the vertex stage's `texelFetch(Sampler2, UV2 / 16, 0)`: with the game's own light
coordinates that fetch is black here, and a black fragment with the texture's alpha blended onto
the world is nothing at all. The two other candidates - the texture sample and `ColorModulator` -
are excluded by the same picture: the sprite appears with its own colours and alpha.

*Why the fetch is black is not established*, and the thing that makes it interesting is that
the same lightmap texture lights the HUD's text correctly in the GUI pass. So it is either the
entity pass's sampler binding (the particle program declares `[Sampler2]`, which the entity layer
binds when it binds the program) or a difference between the lightmap the entity layer holds and
the one that is re-rendered each frame into the presented pass.

The forced light is on by default because the alternative today is invisible particles; the cost
is that particles do not darken at night, and `-Dthermite.particleLight=false` reproduces the
broken version for whoever takes the question next.

**39. The sky is captured, and it is not a render type.**

The sky is the last whole-screen thing missing, and it cannot be captured the way everything
else is: `SkyRenderer` owns its own buffers (dome, stars, sun, moon, sunrise glow) and draws them
with its own pipelines, so none of it reaches `RenderType.draw`. What it does hand over once a
frame is a `SkyRenderState`, and a mixin at the return of `extractRenderState` copies it:

```
skybox=NONE sun=0.049 moon=3.190 stars=0.000 phase=FULL_MOON colour=... sunrise=...
```

Those are the parameters every sky buffer is built from, so a renderer can draw the same sun and
moon without re-deriving the time of day. The geometry, read out of the class rather than
guessed: `renderSun` translates to `(0, 100, 0)`, scales by `(30, 1, 30)`, and draws a
four-vertex, six-index quad from the celestials atlas, inside a pose that has already been
rotated by `Y(-90)` and then `X(sunAngle * 360)`; the moon is the same shape at a smaller scale
with the phase selecting a cell of a 4x2 atlas. That is the whole job for the sun and moon - a
quad, a texture and two rotations - which is why capturing the state was the part worth doing
first.

**40. The sun and moon quads drew spikes, so they are opt-in again.**

The layer is written and compiles - vanilla's own numbers, `core/position_tex_color`, sprites out
of the celestials directory - and it is now behind `-PthermiteSkyLayer`, off by default. The frame
that made that decision showed *spastic polygons* across the window instead of a disc, which is
what a quad looks like when its pose or its index range is wrong: the sun and moon were being
drawn with indices that did not match the vertices uploaded for them, and the position through
`frame.view()` compounds it because the sky is camera-relative and the world matrix is not the
identity the entity pass bakes against.

Two candidate faults, both cheap to test one at a time: the index/vertex offsets in `draw` (the
moon is drawn with `firstIndex = 6, vertexOffset = 4` while the index buffer holds absolute
indices `6, 7, 8, 8, 9, 6`), and the pose, where the sun's local vertex needs
`X(angle * 360) * Y(-90) * (scale * v + (0, radius, 0))` and nothing else - no view matrix, since
vanilla draws the sky in a pose that is already camera-relative.

The lesson is the one this document keeps relearning: a layer that compiles and binds is not a
layer that draws, and the first frame out of it is the only evidence that counts. The window is
back to its previous state with the layer off.

**41. The window is driven by the world render, not by the HUD.**

It updated only in one camera mode, and the reason was structural: the frame was produced from a
HUD element (`HudElementRegistry.addLast(...)`), so the SDL window inherited every condition on
the HUD - an open screen, F1, and the third-person camera's own HUD differences. A viewer that
pauses when a menu opens is not a renderer.

The frame now runs from the tail of `LevelRenderer.renderLevel`, which is the one point that
happens exactly once per frame whatever the HUD is doing. Verified by the same frame the rest of
this file is verified with: the reference frame is still written, at frame 360, from the new hook.

What that frame showed is the night sky looking up - black, because the sky colour at night is
nearly black - and no moon, so the sun and moon layer's placement is still open: the quad is
drawn (the layer binds and the frame is not damaged by it any more) but it is not where the
camera is looking. The two suspects recorded in claim 40 stand: the pose, and now possibly the
sprite's alpha.

## Things we got wrong

Each is recorded because it was a plausible-looking result that was not
evidence, a plausible-looking setting that was plainly wrong, an assumption
carried over from the previous iteration that no longer held, or a measurement
that could not have failed for the reason under test.

**Only four uniform pushes take effect, and a whole view needs more.** The
whole-view pass pushed a `ChunkSection` block per section and drew: 47 pushes, 47
draws, and a black frame every time. Bisecting it needed seconds, not minutes, so
it went into a standalone test (`runMultiDraw`) that draws N quads and moves each
one with its own pushed `ModelOffset`:

```
[MultiDraw] 1 draw(s):  1482 px, box [6, 101, 44, 138]
[MultiDraw] 2 draw(s):  2926 px, box [6, 101, 82, 138]
[MultiDraw] 3 draw(s):  4408 px, box [6, 101, 121, 138]
[MultiDraw] 4 draw(s):  5852 px, box [6, 101, 159, 138]
[MultiDraw] 5 draw(s):  5852 px, box [6, 101, 159, 138]   ← unchanged, and so on
```

Every draw moves its quad one place further right, so the pixel count stops
growing exactly when the pushes stop being applied: **four pushes per slot per
command buffer**. Keeping the pushed memory alive until after submit did not
change it, so it is not a lifetime bug in the harness. The fix was to stop needing
a push per draw: each section's `ChunkPosition - CameraBlockPos + CameraOffset` is
a constant vector, so it is added to the section's vertex positions on the CPU
while the frame's buffers are built, every uniform is pushed once, and the draws
select their slice with `firstVertex`/`firstIndex`. 167,468 vertices cost one pass
of float adds and turn 47 pushes into 4.

**The number was right; the explanation was not.** That entry first said the
ceiling "matched the four uniform slots SDL_GPU documents". It does not: those are
four *slots* — four different blocks per stage, each of which can be pushed again
and again — while the ceiling is a count of *pushes into one slot*. The two fours
are unrelated, and saying they matched made the behaviour look understood when it
was not.

Bounding it took three more arrangements in the same harness, each reporting
coverage per column band so that "drawn in the wrong place" and "drawn on top of
the previous one" could not be confused:

```
 8 draw(s), push per draw:    5852 px, bands [1292, 1520, 1520, 1520, 0, 0, 0, 0]
 8 draw(s), one push:         1482 px, box [6, 101, 44, 138]
 8 draw(s), two pushes each:  5852 px, bands [1292, 1520, 1520, 1520, 0, 0, 0, 0]
 8 draw(s), all pushes first: 1482 px, box [275, 101, 313, 138]
 8 draw(s), one pass each:    5852 px, bands [1292, 1520, 1520, 1520, 0, 0, 0, 0]
 8 one-quad command buffers: 11704 px, box [6, 101, 313, 138]
```

- **Pushes are state, not a queue.** Pushing all eight blocks first puts every draw
  on the *last* one's offset, so a push means "the value for subsequent draws".
- **Not a count of pushes.** Two pushes before each draw — 16 pushes, 8 draws —
  still places four quads, exactly as one push per draw does.
- **Not a count of draws.** The terrain pass issues thousands of draws from one
  push and every one of them appears.
- **Per command buffer, not per pass.** Eight render passes inside one command
  buffer, each with its own push and draw, still places four; eight separate
  command buffers place all eight (11704 px covering every band). The vertex data,
  the layout, the matrix, the sampler bindings and the memory lifetime are
  therefore all fine.

So the phenomenon is reproducible and bounded, and its cause is *not* established.
SDL 3.4.14's Metal backend appends every push to a 32 KiB per-slot ring
(`UNIFORM_BUFFER_SIZE 32768`, 256-byte aligned) and rebinds from that buffer's
`drawOffset` at each draw — the dynamic-offset design that should make this work.
Either something in this build differs from that source or the ceiling is upstream
of it; it is recorded as measured, not as explained, and the renderer is built so
that it does not depend on the answer.

A colour-per-quad variant was tried to tell "the same quad drawn twice" from "the
later quad drawn with a stale transform", and it could not be read: the fragment
shader multiplies the vertex colour by an atlas sample whose four texels differ,
so the red channel came back as `35, 79, 124, 169` for four quads baked as
`40, 66, 92, 118`. A measurement whose two possible outcomes are indistinguishable
is not a measurement.

**`CameraOffset` is not the camera's fractional position.** The name says it is,
and writing `camera - floor(camera)` looked obviously right. `GlobalSettingsUniform`
writes `blockPos - cameraPos`: the *negative* fractional part. Combined with
`terrain.vsh`'s `Position + (ChunkPosition - CameraBlockPos) + CameraOffset`, the
two conventions differ by `2 * frac` — nearly a block. With the wrong sign the
image sat 9 px right and 6 px up from the projected hull, `274` of `586` covered
pixels fell outside it, and the six-block box was off by `(9, -6, 9, -8)` px.
Those measurements are what identified the sign: the CPU projection is
`Position + origin - camera`, and only `blockPos - cameraPos` makes the shader
agree with it. After the fix the same run reports 0 pixels outside, a box within
2 px and a `+2`-block shift of `(5, -3)` against a predicted `(5, -3)`.

**An instrumented client was killing the world it ran in.** Every in-game run so
far opened the same save (`run/saves/New World`) and was stopped by killing the
process, and this repository's own notes said to `rm -f session.lock` before
relaunching. Between 22:43 and 22:49 on Dec 17 the save went from clean to
scrambled: the session before reported no misplaced chunks, the next one reported
chunks whose data named a different position (`Expected [-30, -15], got [-31,
-13]`), and a later session reported 1676 of them. A scan of the region files
found the shape of the damage: 14007 chunk records, of which 1288 sat in the
wrong slot, 192 were duplicates of another chunk, and 227 chunks had no data left
at all; 35 header entries pointed at bytes that were not a chunk (compression
types of 65, 220, 94 …). Nothing in this mod writes world data — the only file it
writes is an atlas PNG in a temp directory — so the writes came from the game and
the trigger was the way it was stopped. `session.lock` exists to stop two
processes writing one save; removing it, and `SIGKILL`ing a client while its
integrated server is writing chunks, is how a region header ends up describing
data that is not there.

The fix is structural, because "be careful when killing it" is not a fix:

- **Tests open a disposable save.** `prepareTestWorld` copies the world to
  `run/saves/Thermite Test` once, and `-PthermiteSectionDraw` prepares it. A
  damaged copy costs nothing.
- **The test refuses any other save.** `SectionDrawTest` compares the save
  directory the running client opened (`IntegratedServer.getWorldPath(ROOT)`,
  normalised — the resource is the empty path, so the raw `getFileName()` is
  `"."`) against `-Dthermite.testWorld`, and refuses to draw anywhere else rather
  than trust the command line. Verified by pointing a run at the probe copy: it
  logged `REFUSED — this client opened save "Probe World"` and drew nothing.
- **The client leaves through the game's own path.** After the last check it
  calls `Minecraft.destroy()` from the tick: disconnect (which saves), close,
  exit. The run ends with `Stopping!`, `All dimensions are saved` and exit code
  0, so nobody has to kill it. `prepareTestWorld`, that interlock and the quit
  are what keep the real save out of reach: after the switch, `find
  run/saves/"New World" -newermt 08:30` returns nothing.

Three wrong answers were tried on the way and are worth recording:

- **`Minecraft.stop()` alone hangs on "Saving world".** `stop()` only clears the
  run flag; `Minecraft.main` then calls `destroy()`, which disconnects the level
  *after* the game loop has stopped, so the integrated server's save has no frame
  to pump and the window sits there until it is killed. This was the visible
  symptom: load a world and the game goes to "Saving world" and stays.
- **Disconnecting first and stopping later did not fire at all.** After the
  disconnect the test's handler never ran again: no `level == null` branch, no
  `isRunning()` false, no `TitleScreen`, and no exit. Two minutes in the game was
  still on the saving screen, and the run ended only because the window was
  closed by hand. Whatever the game does between the disconnect and the title
  screen, "wait for a state that means saved" is not a signal this harness can
  rely on.
- **A `SIGKILL` did not reproduce the damage on a copy.** A client was killed
  mid-load on a copy of the world and the next scan was identical (1288 wrong,
  227 lost, 35 garbage). That is not evidence the kill is innocent — the write it
  would have to interrupt lasts microseconds, and one attempt cannot hit it — but
  it is recorded because it is the closest thing to a reproduction attempt that
  was made, and it did not settle anything.

The original save has been left exactly as it was, at the user's instruction; a
read-only copy of its damaged state is at
`~/thermite-world-backup-20261218-082941`. The 227 chunks whose data is gone are
listed in that backup's scan (region `r.0.0.mca`-style coordinates); they are in
the spawn area, and they stay missing unless the world is restored from a backup
taken before 22:43 on Dec 17. The 1288 misplaced-but-present chunks can still be
put back in their own slots by rewriting each region from the coordinates inside
each record.

**GLFW symbol detection via `loaderLookup` does not work.** The first design put
GLFW handles alongside SDL's and tried to detect Minecraft by asking whether
`glfwInit` resolved through `SymbolLookup.loaderLookup()`. It does not: LWJGL
loads its natives `RTLD_LOCAL`, so their symbols are deliberately invisible to
the loader lookup. Detection fell through to the Homebrew branch, dlopen'd a
second `libglfw`, and produced duplicate Objective-C class warnings for
`GLFWHelper`, `GLFWApplicationDelegate`, `GLFWWindowDelegate`, `GLFWContentView`
and `GLFWWindow`. The fix was structural — move the handles into `SdlGlfw`,
which only the standalone tests reference — rather than a better runtime probe.

**OpenGL semantics for shaderc were the wrong target for SDL_GPU.** The
bgfx-era pipeline compiled GLSL with OpenGL semantics because bgfx's Metal
backend does its own binding remapping and never looks at descriptor sets.

SDL_GPU's does not: SDL_shadercross demands a descriptor set decoration on every
resource and reserves the numbers (uniform buffers in set 1 or 3, textures and
samplers in set 2 or 0). Under OpenGL semantics nothing carries a set, so the
first cross-compile to MSL fails with `Descriptor set index for graphics uniform
buffer must be 1 or 3!`. The fix is Vulkan 1.0 semantics and GLSL that declares
`layout(set = …, binding = …)`. The lesson generalises: the prewarm-era code is
a good reference for GLSL *normalisation* and a misleading one for compile
*settings*, because those settings belong to the consumer, and the consumer
changed.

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

**Vanilla's shaders are not `#version 120` any more.** This document said they
were, twice, from the bgfx-era pipeline's memory of 1.16. In 1.21.11 every shader
in `assets/minecraft/shaders` is `#version 330`, uniforms are already
`layout(std140) uniform` blocks, samplers are separate uniforms, and every
fragment shader declares exactly one `out vec4 fragColor`. That removed most of
the work the preparation pass was planned around — loose uniforms into a UBO,
`gl_FragColor` rewriting, `texture2D` renaming, `attribute`/`varying` keywords —
before any of it was written. The prep still has real work: imports, locations,
descriptor sets, the two builtin renames and defines. The lesson is the ordinary
one: check the corpus before designing the pass, which is what the census does
now.

**A byte count is not a content comparison.** To check that a define's *value*
reached shaderc, the first probe compiled `rendertype_end_portal.fsh` with
`PORTAL_LAYERS=15` and with `16` and compared the SPIR-V lengths. They were both
9484 bytes, which looks exactly like the define being dropped. It was not: the
loop bound is one `OpConstant` whose operands differ and whose instruction count
does not. Comparing the bytes themselves (two different hashes) was the check
that could actually fail. Same rule as ever — pick the observation that would
differ if the thing under test were broken, and here "length" was not it.

**"SDL ignores the push slot" was a probe that changed two things at once.** The
test pushes two uniform blocks per stage; to find out whether the slot index or
the push order decides which one a block lands in, a probe pushed a half-strength
`DynamicTransforms` at slot 1 and a full-strength one at slot 0, and the frame came
back at half strength. That looked conclusive: the first push had reached
`buffer(0)` regardless of its slot number, contradicting SDL's own Metal backend,
which binds `vertexUniformBuffers[slot]` at `index:slot`. It was not conclusive.
`position_color.fsh` multiplies by `ColorModulator` too, and the probe had left
the *fragment* stage's push at 0.5 — the halving came from there, and the vertex
stage's slots were never tested. Redoing it with the matrices made
non-interchangeable (a translation against a scaled projection, which compose to
different images) showed the slots work exactly as documented, and the test now
checks that instead. Two lessons, both already written down elsewhere in this
document: change one thing per probe, and prefer an observation that would differ
if the thing under test were broken.

**"No multisampling" is `SDL_GPU_SAMPLECOUNT_1 = 0`, not 1.** The first run of the
textured-program test created its 2×2 sampler texture with a sample count of 1,
the GL habit (`GL_ONE`/1 sample). SDL's enum starts at zero, so 1 meant 2×
multisampling, and 2× is invalid on a texture with the `SAMPLER` usage. SDL
rejected it through its debug assertion — and the assertion handler *hung* the
process in `SDL_CreateGPUTexture` for the full ten minutes of the test run rather
than returning NULL, which is the opposite of the failure mode the wrapper was
written to expect. `SDL_GPU_SAMPLECOUNT_1` had been in `SdlNative` all along with
its value in the javadoc. Lesson: the wrapper can only report failures SDL returns
as errors; a debug assertion is a hang, so a test needs its own timeout, and enum
values need reading rather than recalling.

**Padding added on top of the vertex size, rather than being part of it.** The
bridge built a layout from Minecraft's elements, added up their sizes (31 bytes
for the block format), then padded to the format's vertex size — 32 — by adding
*difference on top of* the size, giving a 33-byte pitch. Every synthetic test
still passed, because they all used the layout's own pitch to write and read the
same vertices; the bug was invisible until real data was decoded through the
layout, where vertex 1's `Position.z` came out as 1.7 × 10³⁸. The lesson is about
the shape of the test, not the arithmetic: a round trip that writes and reads
through the same wrong number cannot fail. Only a second source of truth — the
game's own `getVertexSize()` — could catch it, which is why the capture compares
them explicitly and prints both.

**Blocking the render thread on work whose callback needs the render thread.** The
atlas readback (`TextureAtlas.dumpContents` → `writeAsPNG`) queues a GPU copy and
writes the PNG from a completion callback, because that is how Minecraft's own
diagnostic dump works. The first version of the test called it and then polled for
the file in a loop — on the render thread — for fifteen seconds. The file never
appeared: the callback could not run while the thread it needed was busy waiting
for it. The failure looked like "the dump produces no PNG", which is a misleading
description of a deadlock. The fix is a two-phase request/poll across client ticks,
which is also what a real texture-upload path has to do.

**A round trip through one wrong number cannot fail.** Three separate bugs in this
increment survived every check until an *independent* observation appeared: the
atlas's ARGB unpacking (redstone came back blue, caught by comparing against the
sprite's own PNG), the quad's NDC bounds (0.02..0.98 is the right half of the
screen, not the whole of it, caught by the bounding box), and the section
transform (a fixed translation framed one section and put the next one off-screen,
caught by 0 pixels of coverage). In each case the code agreed with itself — wrote
and read through the same wrong assumption — and only a second source of truth
(the resource pack, the pixel bounding box, the mesh's own vertex bounds) could
disagree. That is the same lesson as the 33-byte pitch above, which is why the
section framing is now fitted from the mesh instead of hard-coded.

**A world with no grass in it, and the layer nobody read.** The window renderer
drew stone, dirt and trees with no plants, no flowers and no water, and the first
explanation — "no sky, so it looks wrong" — was wrong: the capture itself dropped
them. `SectionMeshCapture.inspect` began with

```java
if (mesh == null || origin == null || !layer.equals("SOLID")) {
    return;
}
```

because the earlier tests wanted one solid mesh to project, and the whole-view
renderer had inherited that filter. A frame built from `SOLID` alone is a world
with its grass, leaves, flowers and water missing — exactly what a player notices
first. The mixin now hands over every entry of the layer map, the scene draws them
in vanilla's order, and the progress line says so: `86 drawn (46 SOLID, 26 CUTOUT,
14 TRANSLUCENT)`.

**A uniform block in the wrong descriptor set is not counted.** The solid-fill
shader that paints the sky declared `layout(set = 0, binding = 0) uniform Fill`.
`SpirvBindings` follows Minecraft's convention — sets 1 and 3 are uniform buffers,
sets 0 and 2 are samplers — so the block was not counted, the shader was created
with `uniformBufferCount 0`, and the draw failed with

```
java.lang.IllegalArgumentException: uniformBufferCount 0 is below the shader's used count 1
```

The generated Metal still used `buffer(0)`; only the number SDL_GPU was told
disagreed. Set 1 fixed it.

**`frame.windowWidth() / frame.windowHeight()` is integer division.** Both are
`int`s, so the aspect ratio was `1`, and the world was drawn into a 912×912 square
inside a 1708×960 frame with magenta bands either side. The fix reads the ratio from
the projection matrix (`m11/m00`), which is also the more correct source: the matrix
is what the draw actually uses.

**The check that became the furniture.** The magenta border was the composite's
evidence in claim 18 — a colour vanilla never produces, in a shape whose share of
the frame can be computed. In a window that is meant to *show the world* it was in
the way, framing every image and covering the edge of the view. The marker is now a
64×64 square in the corner, drawn last with the depth test off: the same measurement
(441 sampled pixels against 456 expected) without the furniture.

**96 MiB is not enough meshes — and 512 MiB is not either, for a different
reason.** The store's budget evicted sections faster than they were rebuilt once a
camera moved, and the progress line showed it as holes: `209 with no mesh`, then
`1421 with no mesh`. Raising it to a fixed 512 MiB fixed the holes and then, after
twenty-two minutes of flying, killed the renderer:

```
Thermite: SDL window view failed (java.lang.OutOfMemoryError: Java heap space)
```

The budget was never the whole cost: a 7-million-vertex frame is another 224 MB of
packed vertices, and the scene baked each mesh into a fresh array before copying it
into the frame's. The budget is now a quarter of the heap (64–512 MiB) and
`bakedInto` writes straight into the frame's array. A fixed budget that ignores the
allocation it exists to feed is not a budget.

**A layer built before the texture it binds existed.** `WeatherLayer` was created
next to the other pipelines, above the lightmap — it only stores the handle and
binds it at draw time, so nothing complained at creation. The first draw did:

```
Thermite: SDL window view failed (java.lang.NullPointerException: Cannot invoke
"dev.thermite.sdl.SdlGpuTexture.handle()" because the return value of
"dev.thermite.sdl.SdlGpuRenderPass$TextureSamplerBinding.texture()" is null)
	at knot//dev.thermite.WeatherLayer.draw(WeatherLayer.java:196)
```

The lightmap is created after the pipelines, so `weather` had been constructed with
`null`. Moving the creation below the lightmap — and saying why in a comment — was
the whole fix. A class that holds a resource handle for later use moves the failure
to the first frame, which is why the stack trace named `draw` and not `create`.

**"The rain is drawn stretched."** The first SDL_GPU frame with rain in it showed
long, thin, mostly-vertical blue wedges across the whole view, and the obvious
reading was that the quads had been interpreted with the wrong vertex layout or the
wrong matrix — a 28-byte pitch instead of the terrain's 32 would do exactly that.
Then the game's own frame at the same camera was written beside it
(`run/thermite-gl-frame.png`) and showed the same long streaks. Vanilla's rain is
not a small sprite: each quad spans the fallen distance of a rain column, so the
streak *is* the geometry. The layout was right and the suspicion was wrong;
without a second source of truth for the same instant there would have been nothing
to check the guess against.

**A 3-byte normal is a vertex format SDL_GPU does not have.** The first entity
pass drew seven batches and then failed on the eighth:

```
Thermite: SDL window view failed (java.lang.IllegalArgumentException:
BYTE has no 3-component SDL format (only 2 or 4) — Minecraft's 3-byte NORMAL
cannot be bound as-is)
```

The terrain program declares the same `vec3 Normal` in the same 32-byte format and
has been drawing for days, which is why this looked like it should work: terrain's
shader never *reads* the normal, so it is not in the compiled reflection and is
never bound, and the layout's element is harmless. The entity shader does read it,
for one dot product, so the missing format became a pipeline failure. The fix says
what the constraint is: the entity programs are compiled with
`NO_CARDINAL_LIGHTING` (which is vanilla's own switch for "lighting is already in
the colour") and the shading is computed on the CPU. Unused, the normal drops out
of the reflection exactly as it does for terrain.

**A source edit that did not land looks exactly like a bug in the feature.** One
round of entity work was compiled and run, the log printed the *previous*
round's startup line, and the numbers were identical to the run before. Nothing was
wrong with the entity code: the file had not been written, so the compiled class was
the old one, and a log line that does not mention what the new code says is the only
reason it was noticed. Since then the rule is to grep the new message out of the log
before believing a run: `entity program … ready` per program, and
`entities 8/8 batches … 0 without a texture` per report.

**The reference frame can be earlier than the thing being tested.** The magenta
check runs at a fixed frame, and the item atlas has no file to read — it is dumped
through the game and lands a few frames later — so the frame that gets measured
skipped the items while the frame on screen had them. The check now waits until a
frame reports zero batches without a texture (with a cap, so a failure to load
cannot hang the run). A measured frame is a frame with everything in it, or the
measurement is of something else.

**A recorder armed at the head of a method that returns early.** Capturing the
`LightmapInfo` block by arming a thread-local at the head of
`LightTexture.updateLightTexture` and disarming it at the tail looked symmetrical.
The method returns early when the lightmap is not dirty, so the recorder stayed
armed and collected the next thirteen floats *any* pass wrote — and the progress
line faithfully reported them:

```
lightmap ambient=0.00 sky=1024.00 block=403.20 night=448.00 darken=1024.00 gamma=0.00
```

A 2 ms deadline did not help: the next block follows within the same millisecond.
The fix is to arm where the block is actually started rather than where the method
is entered — a redirect of `Std140Builder.intoBuffer` inside `updateLightTexture`,
which is reached only on the path that builds the block, and the recorder stops
itself after thirteen values. Two lessons worth keeping: a plausible-looking pair of
hooks is not evidence of symmetry, and a value that arrives from the wrong place
looks exactly like a value that is wrong.

**A GL fullscreen triangle renders the lightmap upside down on SDL_GPU.** With the
table being painted, the world came out almost black — sky visible, terrain barely
lit — and the readback said why:

```
sky ramp (block 0) [251 252 ... 25]      ← sky 0 bright, sky 15 dark
```

Vanilla's `core/screenquad` is written for GL, where `gl_Position.y = -1` is the
bottom of the target *and* texture coordinate `v = 0` is the bottom of the texture.
SDL_GPU keeps those two conventions apart: it samples with (0,0) at the **top-left**,
while NDC -1 is still the bottom of the render target. Rendering the triangle
unchanged paints the table mirrored, so a daylight vertex (sky 15) sampled the dark
end. Flipping y in the vertex stage is the whole fix, and the flipped ramp
`[25 35 … 251]` is the check.

**"The residual 8% is most likely the fog" was a guess wearing an explanation's
clothes.** The lightmap entry ended by naming the placeholder fog as the cause of the
remaining tone gap, and the next increment did replace the fog — but the comparison
it produced cannot support the attribution: the earlier run's game frame measured
78.2 and this one 72.2, because the camera sits wherever the disposable save last
left the player, so the two ratios describe two different views. A tone ratio is only
evidence *within* one run, where both frames are the same tick of the same scene;
across runs it is a scene comparison with the fog change along for the ride. The
honest form of this increment is the block's contents, checked against
`FogRenderer`'s own arithmetic, and the per-pixel agreement in the same run — with
the tone attribution left open until both fogs can be rendered in one run.

**"3009 draws/s, so about 20 draws a frame" was a frame rate wearing a count's
clothes.** The first GUI census had no frame counter and reported 3009 draws/s across
five pipelines and 50,558 vertices/s. Divided by the 30 fps the window renderer showed
in the previous run, that reads as twenty meshes per pipeline per frame — which is not
what a HUD does, and the arithmetic looked consistent enough not to question. Adding a
counter at `GuiRenderer.render` settled it in one report: 2,946 GUI frames in 5 s (the
client had nothing else to draw and was running at ~590 fps), 5.0 draws per frame, one
mesh per pipeline. The rate had been right all along and the frame rate had been
borrowed from a different run. A quantity per second is only a quantity once the
denominator is measured in the same run.

**"One presented frame is one GUI frame" was an assumption about two clocks.** The first
version of the GUI capture took everything recorded since the previous present, on the theory
that a frame is a frame. The draw-order log said otherwise: one presented frame's list held
the HUD twenty times over —

```
GUI draw order — [pipeline/vignette, pipeline/crosshair, pipeline/gui_textured,
    pipeline/gui_textured_premultiplied_alpha, pipeline/gui_text, pipeline/vignette, ... ]
```

— because the game records GUI frames at its own rate (measured at ~590 fps in the census
run) while this renderer presents at 14. Twenty overlapping HUDs are not one HUD: blending
makes the text heavier and the vignette darker, and the queue is unbounded. The fix is to take
the boundary from the game: `GuiRenderer.render` is the method a GUI frame lives in, so the
list is closed at its return and the renderer draws the last complete frame, reporting how
many frames it coalesced. The same run now says `5/5 meshes ... 1 coalesced`.

**A renderer that has stopped is not a renderer that is not there.** A format-string bug in
the progress line stopped the window renderer at frame 120; the run continued, and the client
died of `OutOfMemoryError` a minute later — the entity capture queue was still being filled by
`RenderType.draw` every frame with nothing draining it. A capture that only bounds its data by
"the renderer will take it" bounds nothing: both queues now have a hard cap (512 entity
batches, 256 GUI meshes), and the progress line carries the heap in MiB so the next one is
visible before it is fatal.

**A GUI texture can be dumped once.** The HUD drew, so the four textures it
samples were dumped once at first use and kept, and the window looked right. It was
wrong the moment a screen opened: the font atlas gains a glyph the first time it is
drawn, and the item atlas is repacked as more items are needed (512x512 → 1024x1024
when the inventory opened), so the copy held only the characters and icons that had
existed at the moment it was taken. What the window showed was not "some glyphs are
missing from the atlas" — it was "this copy of the atlas is old", and only the meshes
that did not exist then were affected. A GPU texture is not a constant; the game owns
it and changes it behind the renderer's back, and the only honest signal is what is
being asked of it.

**The mesh hash says when a texture changed — asked once per batch.** The first fix
hashed the vertices of every batch that sampled a texture and re-read on a different
hash, at a one-second poll. It re-read the item atlas 75 times in two minutes with
nothing on screen changing, so the trigger looked wrong in principle. It was not: the
hash is a good signal, but it was consulted inside the batch loop, so a texture used by
six batches counted as six frames of the same request, and `GuiRenderer`'s habit of only
rebuilding a mesh when its content changes makes the captured set alternate frame to
frame anyway. Resolving each texture once per frame and requiring the new request to
hold for three frames moved the steady state from about eighty reads to exactly five
per thirty seconds — and the remaining five are the age net, not the hash, which is the
measurement that says the flapping is gone rather than merely quieter.

**Reusing the frame's arrays would end the memory pressure.** The heap sat at 99% of
its 2 GiB ceiling and swung by half a gigabyte every few seconds, so the obvious cause
looked like churn: a 300 MB `byte[]` allocated four times a second, which is 1.2 GB a
second of garbage. The scratch array was made reusable, the index array went from 28 MB
expanded per section to a 98 KiB shared pattern, and the staging copy became a `memcpy`
(26 fps to 30 at the same view). The heap went on sitting at 99% and the peak did not
move by a megabyte, which is what the live-set measurement then explained: 1413 MiB of
the heap is *live*, and 600 of those are two copies of the same section geometry — one
in the mesh store, one packed for the frame. Reuse converts garbage into retention: the
peak had nowhere to fall to, because the array that used to be dropped between rebuilds
is now simply there. The fix is to stop having the second copy, not to allocate it
better.

**Removing the per-frame pack would halve the live set.** It looked like the obvious
half of the memory story: 293 MiB of stored section meshes plus ~300 MiB of packed frame
vertices is the same geometry twice, so uploading each section once should have taken the
live set from 1,413 MiB to about 800. It did not move at all — 1,484 MiB at a slightly
larger view. The pack was never live: it was freed immediately after the upload, so the
300 MiB was garbage, not retention, and the live figure had never included it. The saving
was real but it was in allocation and bandwidth (33 ms to 26 ms a frame), not in bytes
held. The bytes held are the capture's own CPU copies.

**The black square in the middle of the frame was the player, not the moon.** That was the
reading of a frame with `thermite.skyLayer` off, which still had a black shape in the middle
of it: two objects in one place were taken for one, and the sun and the moon were declared
innocent by a picture that could not acquit them. They are two faults drawn over each
other from that viewpoint - a moon behind an opaque black square, and a player whose skin
draws black - and the report that said so ("they are two different things") was right while
the measurement was not. A picture that puts two faults in one
pixel says nothing about either until one of them is removed. The moon's fault is the
sprite: `sun.png` and `moon/full_moon.png` are palette PNGs with no `tRNS` chunk, so the
moon is a disc on an *opaque black square*, and vanilla draws them with additive blending so
that black contributes nothing. This backend blended them with `SRC_ALPHA,
ONE_MINUS_SRC_ALPHA`, which turns "nothing" into a black square. The player's fault is
not the upload either - the skin this backend uploads is byte-identical to the 64x64 PNG in
the client jar (42481 bytes, `thermite-skin.png`) - and the report of what was on screen
named it before any log did: "the outer texture renders but the non-coloured pixels are
black, so I cannot see the inner layer". The pipeline was chosen by program, not by batch,
and every entity batch got the opaque pipeline, so the player's translucent outer layer
drew opaque black over the inner one, which is the same fault as the moon's square in a
second place. Pipelines are now keyed by layout *and* blend and the render type decides
(`entity_translucent` blends). With that, the player is drawn in its skin's colours rather
than black; whether those colours are the right ones is the next question, and the frame
that showed it was looking at the sea, so the moon's additive blend is still unverified.

**Particles were drawn, three blocks in front of the camera.** That claim came from a frame
that had a flame in it, and it was wrong twice over. The burst was spawned once, at frame 20,
of a diagnostic that is photographed at frame 360 - a flame lives about a second, so every
frame that was ever looked at had no particles in it, and the flame that was seen came from
somewhere else in the picture. The particles were also being baked with the frame's view
matrix although the game writes their quads through a pose that is already camera-relative:
the give-away is in the box diagnostic, which read `[-493, -122358, 37661, 920]` - a box
fifty times taller than the window - and in the positions, `(0.15, -0.60, 0.20)`, which are
the offsets the burst was spawned with, not places in the world. Baking those with the world
matrix subtracts the camera twice.

**The debug layers exercise the hitboxes.** The comment said so and the code only ever
spawned particles: F3+B is a keypress, and nothing in the diagnostic pressed it. In this
version hitboxes are not even the render-type line list that the note assumed - they are
gizmos, emitted by `EntityHitboxDebugRenderer.emitGizmos` and drawn from
`DrawableGizmoPrimitives`, which is a path of its own and one this backend has never
exercised.

**The particle batch was dropped for the index budget, and now it says so.** A frame's
entity batches share one 16-bit index buffer, the budget (65536 vertices) is spent in capture
order, and whatever comes last is dropped silently. Looking down at the terrain, with 21
entity batches drawn, the log reads `particle batch of 556 vertices dropped - 65504 of 65536
vertices already spent`, five times: the budget is exhausted to within 32 vertices and every
particle in the frame is thrown away. That is the whole of "particles render when I look at
the sky" - fewer entity batches in front of them, budget to spare - and it is the report that
pointed at it. The fix is not a bigger constant: 32-bit indices remove the cap, and until then
a batch that does not fit is at least named.

**The debug overlay's glyphs are garbled because the font atlas is wrong.** They were garbled
and the Game Menu's own text was crisp in the same frame, which pointed at the glyph set the
debug screen pulls. It is not the atlas: the overlay is drawn from a font that the game rebuilds
lazily, and with two renderers running the frame rate is halved, so the frames that were
captured held a partially rebuilt atlas. Hiding the other window makes it draw correctly. A
picture of a lazily-updated overlay is a picture of a moment, not of a fault.

**The particle quads are edge-on, so a billboard is needed.** They looked edge-on, and a
rotation matrix was added to face them at the camera. The measurement that should have come
first says the quads were already at 0.797 square-on, and that the capture's forward axis is the
other way round from this projection's: a burst three blocks in front of the eye is captured at
z = +1.63, so every quad was drawn behind the camera, seen edge-on because it was seen from
behind. One z flip fixed the appearance, the threshold, and the wrong places together.

**The two sky matrices differ, so the particle bake must be frame * inverse(harvest).** They do
differ - the log prints a rotation difference of -0.34, 0.57, -0.49 - and applying the
correction put the batch at [-88917, 2519, -1612, 394399], which is off screen. The harvest
matrix is not the view matrix of that pass; the identity plus a single axis flip is what matches
the capture, and the "correct" compensation was worse than doing nothing.

**The particle batch is dropped for the index budget, so a bigger budget will fix it.** It is
dropped - `particle batch of 556 vertices dropped - 65504 of 65536 vertices already spent`, five
times in one run - and a bigger budget is exactly what cannot fix it: 65536 is what a 16-bit
index can address. The frame is drawn in chunks now, in capture order, one buffer per chunk,
and the drop is named if a single batch exceeds the budget on its own.

**The cloud cells are three 32-bit ints per quad.** They are three *signed bytes*:
`CloudRenderer.encodeFace` does three `ByteBuffer.put((byte) ...)`, `quadCount` is
`position / 3`, and the pipeline declares the buffer texture as `TextureFormat.RED8I`, so the
shader's three `texelFetch` calls are three one-byte texels. Read as ints, quad `i`'s "cell x"
comes out of the bytes of quads `i` and `i + 1`, and the frame is one enormous square instead of
clouds. Read as *unsigned* bytes - the next attempt - a cell at -6 becomes 507 and the frame
fills with thin triangles stretched to the horizon.

**An integer texture can be sampled in SDL_GPU; a byte array needs one.** It cannot: the very
first cloud texture died in `SDL_CreateGPUTexture` with "'For any texture: usage cannot contain
SAMPLER for textures with an integer format'", which is a hard rule in `SDL_gpu.c:1283`. An
`R8_UNORM` texture read back byte-for-byte identical is what replaced it - and the frame still
had no cloud in it, so the texture was never the thing under test.

**The screen-space debug said the cloud draw was broken.** It said the opposite: the first
version of it put all four corners of every quad at the same clip position, so every triangle
had zero area and nothing could ever be rasterised. The quad that was "stuck to the screen"
afterwards was the draw working, not failing.

**The reference frame is a picture of the clouds.** Not for these runs: the frame the renderer
photographs at frame 150-600 was pointed at the ground, and the frustum count added afterwards
says why in one line - `cloud frustum - 18499 of 38312 vertices in front of the camera, 0 on
screen`. Every "no clouds" frame before that line existed was a picture of a camera looking the
other way, which cannot fail for the reason under test. What the frame does show, when the
camera is aimed up, is a single hairline of cloud geometry, so the geometry is still wrong - but
"nothing on screen" and "the mesh is off screen" are now different measurements.

**Vanilla's cloud pipeline has no blending.** It has `BlendFunction.TRANSLUCENT`; the fragment
shader fades a cloud's alpha with `FogCloudsEnd` and the blend is what makes that fade visible.
The pipeline built here had blending off, on the reasoning that "the fragment writes the colour,
not a mix of it", which is true of the colour and false of the alpha.

**A quad drawn as a triangle list over four vertices is a quad.** It is one triangle; the fourth
vertex is unused and the next triangle borrows two vertices from the next quad. The cloud mesh is
drawn with the same `SdlGpuQuadIndex.expand` index pattern the particle path uses.

**The held item is submitted outside `renderHandsWithItems`, so its geometry never reaches the
capture.** It does reach it, and always did: every hand window creates `item_entity_translucent_cull`
batches of 536 vertices, four times per presented frame. What never reached the *queue* was the
batch, because `MinecraftVertexFormats.layoutIgnoring` appended an offset for the element it was
told to skip, `Layout` refused the description, and `EntityCapture.observe` swallowed the
exception without a word. The window flag was right, the timing was right, and the batches were
dropped one layer further down - which the "hand 2655 calls / 0 in frame" line was reporting
truthfully and nobody could see, because the line printed a count that nothing else joined up.

**The hand window is entered once per presented frame.** It is entered about four times, and 48
of the frames in one run held the arm's batch while the queue read 0: the take happens once per
presented frame, and a queue that several entries fill and one takes from is not a queue that
loses things. With the layout fixed, the take reads 1 every frame.

**The picture the run writes is the frame the window presented.** It was the offscreen twin, and
the twin drew the sky fill, the terrain, the weather, the entities and the GUI and nothing else -
no sky disc, no sun, no moon, no clouds, no hand. Four commits of "the hand does not render" were
judged from a picture that never asked for one; the twin now goes through the same
`recordFrame` as the window, in the swapchain's own format, and the difference is visible in one
frame.

**The item and line programs drop `Normal`, so their layouts must drop it too.** Backwards: the
define that disables cardinal lighting makes the shader stop *using* the normal, and the
reflection still declares it, so a layout without it fails to build a pipeline - "shader input
Normal has no vertex element", four times in one run, and `entities 0/14 batches` drawn. Three
bytes are now bound as four, which the vertex already had room for.

**A silent catch in the capture is safe because the capture must never break a frame.** It broke
the frame's *contents* instead, and silently: a batch counted as captured, never queued, and the
only trace of it was a number in a log line that read 0. The catch names the throwable once now,
and that is what found the layout fault within one run.

**The hand's captured model view is its placement, so baking it puts the hand where it belongs.** It
is the camera's own rotation, and the placement is already in the vertices: `ItemRenderer` multiplies
the submit's pose into every vertex it writes, so baking the captured matrix rotated a correct model
by the camera. That is the whole of "the spear is on the wrong side and swings the wrong way when I
turn".

**Both hand paths carry z the same way round.** They do not. The arm arrives through the model
submitter with z positive towards the viewer (the first vertex reads `(-0.627, -1.523, 0.124)`), and
the held item arrives through the item submitter already in view space with z negative away from it
(`(0.782, -1.605, -0.025)`). Flipping both put the item behind the camera - drawn, depth-rejected,
invisible - and flipping neither put the arm there. The batch's mean z now decides, and the decision
is logged once per render type.

**A line list drawn with the mesh's index buffer is a line list.** A gizmo hitbox arrives as 1856
vertices with 2784 indices, and those indices are the builder's *quad* pattern (0,1,2, 2,3,0 per four
vertices). Under a line list topology that is 0-1, 2-2, 3-0, ... so every hitbox drew as a web of
lines back to one vertex, which is what "a bunch of lines that connect to the crosshair" was, and the
count also read past the vertices the batch had. A line list is indexed 0, 1, 2, 3, ... and its count
is its vertex count.

**The cloud mesh was rebuilt every frame because the capture hands out a fresh array.** It does
not. `CloudCapture` hands out a new array when the game rebuilds *its* mesh, and `CloudRenderer`
rebuilds only when `needsRebuild` is set, the camera's cell changes, the camera's position relative
to the cloud layer changes, or the cloud settings change - not on every frame, and not on every
step either. Counted: 2043 preparations produced 5 new arrays, and 5 rebuilds, in a run of 963
presented frames. The identity comparison this replaced was answering the right question. What
moved the clouds was the offset, next entry.

**The grid origin belongs to the mesh, so it can be baked in when the mesh is built.** The opposite.
`CloudRenderer` writes the `CloudInfo` block - `CloudOffset` included - on every frame, outside the
branch that rebuilds the cells, because the cells are numbered relative to the camera's cell and the
offset is the whole of the camera's motion within that cell. Baked in at rebuild time, the sheet
travels with the player and jumps a cell back at each boundary: up to twelve blocks of visible error
between rebuilds. The vertices now hold cell coordinates only and the model view is
`R * translate(this frame's offset)`, which the startup check scores against the baked vertex
(1.9e-06) and against the same cloud seen from two positions in a cell (12.0 blocks against -5.75).

**Clouds must not write depth, and culling them would hide them.** `RenderPipelines.CLOUDS` asks for
neither: `RenderPipeline.Builder.build()` defaults `cull` and `writeDepth` to true, and `FLAT_CLOUDS`
- the pipeline for clouds with "fancy" off - is the one that calls `withCull(false)`. Drawn with
`SDL_GPU_CULLMODE_NONE` and no depth write, a cloud showed its own far faces through its near ones,
and `core/rendertype_clouds.vsh` gives the far top face `1.0` against the near bottom face's `0.7`:
a white slab across the sky, and across the sun where one landed there. The frame now has the same
cloud faces as the game's own, from the same cells in the same frame.

**The entity program's shader already discards alpha below 0.1.** Only the item and particle
fragment shaders do: they hard-code `if (color.a < 0.1) discard;`. `core/entity.fsh` writes the same
test inside `#ifdef ALPHA_CUTOUT`, and every cutout pipeline in `RenderPipelines` - `entity_cutout`,
`entity_cutout_no_cull`, `entity_translucent` - passes `0.1` for it. Compiled with
`NO_CARDINAL_LIGHTING` alone, an entity's transparent texels were drawn with their own RGB, which is
black: the black spider, the black wind charge in hand. The count is asked of the compiled module
now, because the source contains the word either way: `OpKill`/`OpTerminateInvocation` read 1 for
`core/entity`, 1 for the item program, 1 for the particle program, and 0 for `core/rendertype_lines`,
which never discards.

**Vanilla tints the whole screen red when the player is hurt, and the window is missing that layer.**
It does not, in 1.21.11. `hurtTime` is read by `GameRenderer.bobHurt` (a camera tilt) and by
`LivingEntityRenderer` (a tint on the entity's own texture), and by nothing else that draws; `Gui`
has no reference to it at all. The only damage option in the language file is
`options.damageTiltStrength`, "the amount of camera shake caused by being hurt". The red screen was
remembered from an older version and recorded as a missing layer without being checked against this
one.

**A reused scratch array is the frame's data plus everything left over from a bigger one.** The
entity and GUI layers stopped allocating their packed vertex and index arrays every frame and
started reusing ones grown to the largest frame seen, and then kept uploading them with the
array's own length. The first run of that drew for a second and died in
`METAL_UploadToBuffer` with SIGSEGV: `SDL_CopyGPUBufferToBuffer` was told to read 256 kB out of a
4 kB arena staging area and write it into a GUI vertex buffer sized for the frame. The length of
every copy has to be the frame's - `vertexBytes`, `indexCount` - and never `.length` on a buffer
that is reused, and the uploads line now reports the bytes so that a frame copying 625 kB of GUI
for 2104 vertices is visible rather than plausible.

**The frame's upload batch is the window's, not the photographed frame's.** The twin that gets
photographed goes through the same `recordFrame`, and it inherited the window's batch because the
batch is a field on the layers rather than an argument. Its copies were then queued behind a
command buffer the twin had already submitted, and - worse - they could target an arena that the
next frame's `beginFrame` had retired, which is the same use-after-free in a different disguise.
Both layers take null for the twin now and fall back to their own one-shot uploads. The rule the
two crashes in a row teach: a copy queued into a batch is valid only until the next flush, so
nothing may queue into a batch it does not also flush, and nothing a batch refers to may be
released before that flush.

**A collector's MXBean collection time is its pause time.** It is not, for a concurrent
collector. `GarbageCollectorMXBean.getCollectionTime()` summed over ZGC's beans read "4 collections
in 101 ms" in the same intervals where G1 had shown a 103 ms stop-the-world pause, which looks like
ZGC failing to help and is actually ZGC's *cycles* - marking, relocation and the concurrent work
inside them - being timed, with the pauses themselves invisible to that API. The pauses are only in
the collector's own log: `-Xlog:gc*` to a file, which then reads 170 pauses with a largest of
0.062 ms and zero allocation stalls at a 2 GB heap against G1's 95-135 ms collections. Frame periods
are the arbiter either way; the MXBean number cannot be.

**Seven hundred binds a frame cost an Arena allocation each, and that is where the terrain stage's
0.6 ms went.** It did not. Each `SDL_BindGPUVertexBuffers` opened a confined `Arena`, allocated a
16-byte binding struct, and closed it, so a frame of 700 sections was 700 alloc/free pairs on the
render thread - worth removing, and removed, with one struct per pass written in place. The terrain
stage measured 0.33-0.70 ms before the change and 0.33-0.70 ms after it, and turning SDL_GPU's
validation layer off (it had been on since the first smoke test) did not move it either. Seven
hundred driver calls cost what they cost; the only thing that will move that number is making them
one call, which is the shared section arena plus an indirect draw, not less garbage around them.

**The cloud pipeline is culled like the game's, so fast clouds are fine too.** It is not: the game
has two cloud pipelines and only one of them culls. `CLOUDS` - the fancy mode, boxes with sides -
gets `cull` and `writeDepth` from `RenderPipeline.Builder.build()`'s defaults, and `FLAT_CLOUDS` is
the one that calls `withCull(false)`, because its mesh is a single horizontal quad per cell and
culling it drops whichever half faces away. This layer used the fancy pipeline's settings for both
modes, so with the game set to fast clouds - which `run/options.txt` was, `renderClouds:"fast"` -
the sky showed a strip of clouds instead of a layer. The mesh was never wrong: 4762 quads in fast
mode against 7189 in fancy, read off the log. The cull mode now follows the game's own option, with
one pipeline per mode and a line saying which is in use.

## Why we are not claiming Minecraft's window

Drawing into Minecraft's own window directly is still the obvious-looking path
and still the wrong first one.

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

So the strategy is not "find the flag that makes claiming safe". The three
realistic shapes, and where each stands now:

1. **Render offscreen, composite into Minecraft's GL frame — done.** Working,
   with the on-screen check described in claim 6. Reversible: no claim, no
   layer, no risk to the game's rendering.
2. **Present to a window owned by SDL, beside Minecraft's — done.** Claim 19
   builds it: a separate `NSWindow` with its own `CAMetalLayer`, claimed with
   `SDL_ClaimWindowForGPUDevice`, presenting the whole world through its
   swapchain. It side-steps the layer conflict by construction (the Metal layer
   is on another window) and removes the readback from the path entirely. What it
   does not do is make that window the game: the HUD, clouds, sun, entities and
   input all still belong to Minecraft's GL path, and the player drives the game
   from the GL window.
3. **Replace GL wholesale** for the whole frame. Correct long-term, far larger
   than a probe, and requires owning the display loop. Not started.

## What is next

Claims 19 to 26 put the world, the sky, fog, the weather, the entities, the light
they are lit by and the HUD on screen, and the census said what the rest of the
frame costs. The order below comes from that measurement, not from the order things are
noticed, and each step has a check that can fail for the reason it is testing.

1. **Per-draw state, without a push per draw — measured, not built.** SDL_GPU
   3.4.14 has no uniform-buffer binding at all: the only uniform interface is four
   pushed slots per stage, plus storage buffers, which
   `SDL_BindGPUVertexStorageBuffers` binds with no offset. Per-draw pushes stop
   taking effect after four per command buffer (`runMultiDraw`), so per-draw data
   cannot be pushed. What works, and is what the terrain pass already does, is to
   bake the per-draw matrix into the vertices while copying the batch and push
   once. Entities are the first consumer.
2. **Entities — done (claim 22).** Both entity-level programs, per-entity matrices
   baked into the vertices, CPU lighting, and screen-space boxes logged so "drawn"
   and "drawn where vanilla put it" stay separate claims.
3. **The real lightmap — done (claim 23).** `core/lightmap` run into a 16×16 target
   from the game's own `LightmapInfo` block, read out of the block rather than
   re-derived. The frame is now within 8% of the game's own brightness (0.92 against
   1.55 before), and the table's two axes are logged: sky 0→15 is 25→251, block 0→15
   is 25→252, so day, night and a torch all come from the same table.
   **The fog — done (claim 24).** The `Fog` block is the game's own, read at
   `FogRenderer.updateBuffer`, and checked against `setupFog`'s arithmetic
   (`403.20 = 448 − clamp(448 / 10, 4, 64)` at 28 chunks). Both frames in the same run
   now agree to a median of 6 levels out of 255 over the world region.
4. **GUI and 2D — done (claims 25 and 26).** The funnel is
   `GuiRenderer.recordMesh`; the HUD is 5 pipelines, 5 draws, 84 vertices and 4
   textures a frame, and they are drawn: 96.9% of the hotbar's pixels within 24 levels
   of the game's own frame, against 7.0% for the same frame without the GUI. Three
   vertex formats, five blend equations, text lit by the lightmap, the fog off. What is
   *not* drawn is a screen's blurred world (a post-processed framebuffer the mesh funnel
   never sees) and the `mojang_logo`. `core/gui`, the dimming quad over it, is drawn and
   measured (claim 29): 89.9% of the panel's pixels within 24 levels of the game's own
   frame against 3.8% without it. With one open (`-PthermiteOpenInventory`) the funnel
   reports `GUI 19/20 meshes, 636 vertices, 19 draws, 6 textures, 1 without a program` —
   the one without a program is the background — and `pushes vertex=[10, 10, 1]`, which
   is past the four-per-slot ceiling claim 18 measured, while the window keeps presenting
   and the screen's own text and item icons draw. Either the ceiling is narrower than
   the count suggests or the counter is counting something a rebind resets; the frames
   that would tell the two apart are not being compared yet, because the reference frame
   is taken before the screen opens. Moving it after the screen opens, and comparing the
   hotbar and the panel's rectangle against the game's own frame, is the experiment that
   settles it — and it is the prerequisite for `core/gui`, since the background is a
   fifth program with its own uniforms.
5. **A buffer per section, not a buffer per frame — and the heap that comes with it.**
   The vertices are world space and never change when the camera moves, so re-packing
   them every frame is pure waste: it is what makes a 2000-section view cost 39 ms a
   frame at 26 fps, and it is what keeps the heap near its ceiling — the frame's
   `byte[]` is ~310 MB of the ~1.5 GiB in use, next to 303 MB of stored section meshes,
   and a rebuild holds both the old and the new copy at once. Upload each section's mesh
   once into its own vertex and index buffer, keep them in a cache keyed by the capture,
   and draw with `CameraOffset` alone. The cheap half of this — dropping the CPU copies
   after the upload instead of holding them for the frame's lifetime — is done (claim
   27's run), and it is worth knowing exactly what it bought and what it did not:
   `SectionMeshCapture` held a whole view's packed vertices and indices alive after the
   upload, and the reference frame held two 1708x960 RGBA images (13 MB) after the
   comparison. Both are now freed where they are last read. Claim 28 then measured what
   is left: 1413 MiB live under a 2 GiB ceiling, of which 293 MiB is the stored section
   meshes and ~300 MiB is the packed frame — the same geometry held twice. Uploading each
   section's mesh into its own vertex buffer, at capture time and once, and drawing with
   the shared quad pattern from index 0, removes the packed frame entirely and lets the
   CPU copy go with it; the live set should fall by roughly 600 MiB, and the check is the
   live figure in the same progress line with the section count held equal. Reusing the
   scratch array instead (done, claim 28) moved fps and not one byte of the peak.

   *Where it plugs in, so the next session starts from the design and not from the
   reading.* The index side is already done: every section's pattern is the same
   `0,1,2, 0,2,3` per quad and `drawIndexedPrimitives` adds the draw's `vertexOffset`, so
   one shared pattern sized to the largest section serves all of them with
   `firstIndex = 0`. What is left is the vertex side: `WholeViewScene.build` stops
   packing at all and keeps `List<Captured> drawn` plus `layerFirst`/`layerCounts`; a
   `SectionBuffers` cache (access-ordered `IdentityHashMap<Captured, SdlGpuBuffer>` with a
   byte budget and eviction through the deferred free SDL already does) uploads a
   section's *origin-baked* bytes the first time a draw needs it; `record` binds that one
   buffer and draws `6 * quads` from index 0 with `vertexOffset = 0`; `Buffers` keeps only
   the shared index buffer. Then `SectionMeshCapture` can drop the CPU copy it makes for
   us — the game re-uploads a section when it changes, which is a new `Captured` and
   therefore a new buffer, so a stale one is only ever a missed eviction. The two
   acceptance checks are the ones already in the progress line: `live after a collection`
   should fall by ~600 MiB, and `ms per frame` should stop carrying the 4 Hz pack.
6. **Mip the atlas — done (claim 27).** Twelve levels generated on the GPU, a
   linear mip filter, and a same-frame A/B that differs only in the sampler: 17.1% of
   the adjacent pixel pairs in the distant band against 20.6% without the levels.
7. **Clouds, the sun and the moon.** `rendertype_clouds` needs its
   `isamplerBuffer` uploaded as the 4096-wide texture SDL_shadercross emulates, so
   this is a data-layout job before it is a rendering one.

Beyond that, unchanged from earlier rounds:

- **Input, or a decision not to have any.** A presentation window with no input is
  a viewer. Making the SDL window playable means either forwarding events into
  GLFW (fragile) or replacing the game's window and input loop outright (shape 3
  above), which is the point where "replace the GL path" stops being an
  experiment.
- **Drop the intermediate copy if resolution grows.** The readback lands in a
  `NativeImage` that `DynamicTexture.upload()` then reads. Uploading straight from
  the mapped readback buffer (`CommandEncoder.writeToTexture(...)`) removes that
  memcpy — 0.22 ms per frame at 1080p, noise at 320×240, which is why it is not
  done yet.
- **GPU-side handoff, only if SDL grows it.** Sharing the Metal texture with GL
  needs external-texture support that SDL 3.4.14 does not have (claim 8). Worth
  revisiting when the SDL version is bumped or the project vendors SDL, not before.
- **Decide on `SDL_ClaimWindowForGPUDevice` for the long term.** If the wholesale
  replacement in shape 3 happens, the claim becomes safe by construction, because
  Minecraft's GL context is gone. That is a reason to defer it, not to test it.

## Other known gaps

- **`fabric.mod.json` declares `"java": ">=21"` but the build targets release
  25** (`build.gradle`), so the classes are version 69 and will not load on 21.
  The metadata is wrong, not the build. Fix when packaging.
- **Native libraries are loaded from hardcoded paths** (`/opt/homebrew/lib`
  for SDL3, GLFW and shaderc; `vendor/sdl_shadercross/prefix/lib` for
  SDL_shadercross, which `tools/build-shadercross.sh` builds because it has no
  Homebrew formula and no release binaries). Fine for a dev machine; the mod
  needs bundled natives before it can ship.
- **Nothing has drawn with a vanilla shader.** Every pair compiles (claim 11),
  but compiling is not binding: no vanilla program has been given a vertex
  layout, uniform buffer or texture, and no frame has been checked against one.
- **`rendertype_clouds` needs a texture layout it does not ask for.** Its
  `isamplerBuffer` becomes a 4096-wide `texture2d<int>` through SDL_shadercross's
  texel-buffer emulation, so the cloud face data must be uploaded as that shape.
  Compiles today; would render garbage if bound as a 1D-like buffer.
- **The census compiles two of `entity`'s sixteen variants**, and its define
  table (`PIPELINE_VARIANTS`) is hand-written from reading `RenderPipelines`.
  A renderer needs the real (source, defines) pairs at draw time, which is a
  property of the pipeline definition, not of the shader file.
- **Turning reflection into an `SDL_GPUVertexInputState` is a test-local
  method, not an API.** `SdlGpuVanillaProgramTest.vertexInput` does it for one
  shader, and it has to consult the vertex data for formats and offsets anyway.
  A renderer needs the same logic keyed on Minecraft's vertex formats.
- **Sampler features beyond nearest/linear and clamp are untested.** No mipmaps,
  no address modes other than clamp-to-edge, no texture arrays, no 16-bit
  textures. Vanilla's `RenderType` sets its own sampler per pipeline (mipmapped
  for terrain, nearest for GUI), so this is a list of things to get right, not
  options.
- **Minecraft's 3-byte `NORMAL` has no SDL format.** `core/block` never reads it,
  so the pipeline omits the attribute and the bytes stay in the pitch. `terrain`
  does read it, so terrain shading still needs a decision: widen the vertex (a
  copy of every section's data), or drop the normal and light from something else.
- **Quad expansion assumes Minecraft's winding.** `SdlGpuQuadIndex` emits
  `0,1,2, 0,2,3` per quad; the in-game section test turns culling off to look at
  it, so the winding has not been confirmed against a culled render.
- **`ChunkSection.ModelViewMat` is per block, not per draw.** The test fills it
  from a fitted transform; vanilla updates one `ChunkSection` block per section
  per frame through a UBO pool, which is a different (and untested) data path.
- **The atlas has mip levels the test does not upload.** SDL gets mip 0 only, so
  `terrain`'s RGSS path is bypassed (`UseRgss = 0`) and minified terrain will
  alias. Vanilla generates a mip chain.
- **The normalisation mapping is assumed, not yet checked against the game.** The
  bridge maps Minecraft's integer element types to SDL's `_NORM` formats because
  that is the only interpretation that makes a colour byte of 255 white. The
  textured-program test proves the mapping works for data this repository wrote;
  the same check against a real `MeshData` has not been run.
- **SPIR-V is compiled without optimisation and never cached.** Every shader
  costs a shaderc + SPIRV-Cross pass at startup. The prewarm cache from the
  bgfx era is where that goes next, keyed on (asset, stage, defines, backend).
- **SDL_shadercross emits MSL 1.2.0 by default** (its documented default), which
  is what Metal on this machine accepts. If a future macOS raises the floor,
  the version is a property (`SDL_SHADERCROSS_PROP_SPIRV_MSL_VERSION_STRING`)
  that the pipeline does not set yet.
- **Both demos are gated off by default** (`-PthermiteDemoWindow`,
  `-PthermiteComposite`) because they block the client thread on GPU fences for
  a couple of seconds. Not acceptable for normal play.
- **The window demo's `SDL_ShowWindow` path is unverified visually.** See claim
  6's note: the composite demo does not share that gap.
- **`SdlGpuCommandBuffer.waitForFence` blocks the render thread.** Fine for a
  diagnostic readback; not for a steady-state path. This is the main thing that
  stands between the composite demo and a per-frame overlay.
- **The composite still copies pixels twice.** GPU → host in the download, then
  host → `NativeImage` → GL texture. The second copy is removable; see "What is
  next".
- **The composite demo assumes `Screenshot.takeScreenshot` reads the frame it
  thinks it does.** The grab is queued from a client tick because that runs
  before the frame's render; if Minecraft's frame order changes, the check
  would start failing with the world's colours in the overlay rectangle rather
  than silently passing, which is the failure mode to want.
- **`run/thermite-composite.png` is gitignored** (`run/` is). It is a per-run
  artefact, not committed evidence; regenerate it by running the demo.
- `SdlGpuHardcodeTriangleTest` and `SdlGpuClearOnlyTest` are leftover v9
  debugging entry points (`runHardcodeTriangle`, `runClearOnly`). They still
  compile and are occasionally useful for bisecting, but nothing depends on
  them.

## Commands

```bash
./gradlew compileJava compileClientJava      # both source sets
./gradlew runSmokeTest                       # 600-frame cube, GLFW window, exit 0
./gradlew runOffscreenReadback               # cube offscreen, no window, pixel check
./gradlew runOffscreenBenchmark              # per-frame cost of render + readback
./gradlew runGlslPipeline                    # GLSL -> SPIR-V -> MSL, rendered + compared
./gradlew runVanillaShaderCensus             # compile every vanilla shader pair
./gradlew runVanillaProgram                  # draw with one, pixels checked
./gradlew runVanillaTexturedProgram          # textured + packed vertices, pixels checked
./gradlew runVanillaBlockMesh                # block format, indexed quads, lightmap
./gradlew runMultiDraw                       # per-draw pushes: what takes effect, what does not
./gradlew prepareTestWorld                    # copy the save the tests may open
./gradlew runClient -PthermiteSectionDraw --args='--quickPlaySingleplayer "Thermite Test"'
                                             # in-game: game atlas, real section mesh,
                                             # the game's own camera; refuses other saves,
                                             # saves and quits by itself
tools/build-shadercross.sh                   # build SDL_shadercross (vendored, once)
./gradlew runClient                          # probe only; safe, read-only
./gradlew runClient -PthermiteDemoWindow     # SDL-owned window + pixel readback
./gradlew runClient -PthermiteComposite      # composite into the game's GL frame
./gradlew runClient -PthermiteRenderTypeCensus --args='--quickPlaySingleplayer "Thermite Test"'
                                             # count what every render type submits, with its
                                             # pipeline, shader pair and vertex format
./gradlew runClient -PthermiteGuiCensus -PthermiteRenderTypeCensus \
    --args='--quickPlaySingleplayer "Thermite Test"'
                                             # count what GuiRenderer records — pipelines,
                                             # shaders, formats, textures, draws per frame —
                                             # beside the render-type census, in one run
./gradlew runClient -PthermiteWholeViewWindow --args='--quickPlaySingleplayer "Thermite Test"'
                                             # the world in a window SDL owns and claims;
                                             # refuses other saves, writes
                                             # run/thermite-sdl-window-frame.png and
                                             # run/thermite-gl-frame.png
/usr/bin/python3 tools/window-list.py --owner java --size 854x508
                                             # what the window server has on screen
tools/check-ffi.sh                           # struct layout audit vs SDL3 headers
```

The composite demo needs a world, because the HUD only renders in one. To get
there without clicking, pass a quick-play target — and quote the name, or the
game receives the second word separately and logs
`Completely ignored arguments: [World]`:

```bash
./gradlew prepareTestWorld
./gradlew runClient -PthermiteComposite --args='--quickPlaySingleplayer "Thermite Test"'
```

Any run that opens a world for an experiment should open the disposable copy, for
the reason recorded under "an instrumented client was killing the world it ran
in": a client that gets killed while its integrated server is writing chunks can
scramble a region file, and the copy is there so that costs nothing.
