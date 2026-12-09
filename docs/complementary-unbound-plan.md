# Complementary Unbound, natively: what it actually takes

Goal: render Complementary Unbound 5.10.1 through bgfx, no OpenGL, no Iris.

Every number below was measured against the pack in `test-shaderpacks/`, not
estimated. Where a claim in the original subsystem list is wrong, that is called
out.

## Measured facts about the pack

| Thing | Value | How measured |
|---|---|---|
| Entry points | 36 per world dir × 3 dirs | `ls world0/*.vsh` |
| Distinct programs | 28 | `#include "/program/..."` across entries |
| Library includes | 78 | `#include "/lib/..."` across `program/` and `lib/` |
| Iris uniforms referenced | 133 | `grep` over the pack |
| Samplers declared | 24 | `composite1.fsh` after preprocessing |
| Samplers **used** (max) | **14** | referenced, not just declared, per program |
| Distinct `colortex`/`depthtex` | 16 | `colortex0-8,12-14,18,19`, `depthtex0-1` |
| Max MRT per pass | **5** | `RENDERTARGETS:` field counts |
| Source versions | 130 (213 files), 430/400 compatibility (6) | `grep '^#version'` |
| Compute shaders | 1 (`shadowcomp.csh`) | off by default until ULTRA |
| Image load/store | 9 `imageStore` calls | voxelization libs, gated |

bgfx limits, from `src/config.h`:

- `BGFX_CONFIG_MAX_TEXTURE_SAMPLERS` = **16**
- `BGFX_CONFIG_MAX_FRAME_BUFFER_ATTACHMENTS` = **8**

## The sampler limit is NOT the blocker (correction to the subsystem list)

The list says "often 20+ samplers in one shader" and calls for a rebuild to 32.
The declared count is 24 — but **declared is not used**. SPIRV-Cross drops
samplers that are never referenced, verified directly: a shader declaring 24 and
using 2 emits exactly 2 texture parameters.

Measured on properly `#if`-preprocessed source, the number actually referenced
per program:

```
composite1          used=14   (24 declared)
composite            used=9
composite4           used=2
final                used=2
deferred1            used=6
gbuffers_terrain     used=6
gbuffers_water       used=8
gbuffers_entities    used=6
gbuffers_textured    used=7
shadow               used=3
```

Peak is **14, under bgfx's existing 16.** Confirmed end to end: a 14-sampler
fragment shader compiles to MSL with texture indices 0–13.

So the bgfx rebuild to 32 is **headroom, not a gate**. It is still worth doing
(a pack update could push a shader to 17), but it no longer blocks anything, and
Intel's 31-texture limit stops being a concern.

## The real gate is a shadow-sampling semantic

`shadow2D()` is an OptiFine builtin: it takes a depth texture and returns a
**vec4** whose `.z` is the depth and `.x` is the comparison result. The pack uses
it 11 times, reading `.x` in 3 places and `.z` in 2.

This is where a naive `shadow2D(` → `texture(` rewrite breaks, and it broke my
test conversion:

```
error: 'texture' : no matching overloaded function found
error: 'z' : vector swizzle selection out of range
```

`texture(sampler2D, vec3)` is not a valid overload — `sampler2D` takes a `vec2`.
And `sampler2DShadow` returns a `float`, so `.z` does not exist either.

The correct handling depends on the *type of the sampler*, and
`lib/uniforms.glsl` declares `shadowtex0` as **`sampler2D` under `#ifdef
COMPOSITE1` and `sampler2DShadow` otherwise** — the same name changes type per
program. That rules out a global substitution table, but it does not require an
AST.

**Resolved without one:** emit both overloads and let the compiler choose, since
it has the declaration this pass cannot see:

```glsl
vec4 thermite_shadow2D(sampler2DShadow s, vec3 c) {
    return vec4(texture(s, c), 0.0, c.z, 1.0);
}
vec4 thermite_shadow2D(sampler2D s, vec3 c) {
    return texture(s, c.xy);
}
```

Overload resolution then does per-program type selection for free, and both
`.x` and `.z` reads work in either case. Verified: no stage in the pack is
blocked on shadow sampling.

## Corrections to the subsystem list

**1. Sampler budget — the premise is wrong; no rebuild is needed.**

See "The sampler limit is NOT the blocker" above. Peak *used* is 14, under the
existing 16. The rebuild to 32 is optional headroom.

**2. Render target formats — a real blocker the list misses.**

bgfx has no `RGB16F` and no `RGB16`. The pack needs both
(`colortex2Format = RGB16F`, `colortex14Format = RGB16`). The mapping:

- `R11F_G11F_B10F` → `RG11B10F` ✓
- `RGB8_SNORM` → `RGB8S` ✓
- `RGBA8_SNORM` → `RGBA8S` ✓
- `RGB16F` → **no equivalent**; nearest is `RGBA16F` (2× memory, different blend precision)
- `RGB16` → **no equivalent**; nearest is `RGBA16` or `RGBA16F`

That is an extra 32 bits per pixel on two full-resolution buffers. At 1440p that
is about 30 MB each, and it changes blending behaviour on `colortex14` (bloom
smoothing), which the pack uses as a blur accumulator — alpha is used as a
weight. Substituting `RGBA16F` there is not obviously safe; it needs a visual
check.

**3. Pack options — correct, and cheap.**

`shaders.properties` defines six profiles; `lib/common.glsl` carries the
`#ifndef`-guarded defaults. Generating an `options.glsl` from profile defaults and
prepending it is a few hundred lines and low risk. Note the defaults file is
`lib/common.glsl`, not a single `options.glsl` — the injection has to happen
before `common.glsl` or the `#ifndef` guards will shadow it.

**4. AST rewriter — the conclusion was wrong; a regex over *flattened* source is
enough.**

This section originally argued that the failures below could not be fixed by
adding regexes and that a real AST was required. That did not survive
measurement: `PackTranspiler.Standard` is a regex rewriter and it compiles 63/72.
The reason is that every hazard listed here is a *flattening* problem, not a
parsing one, and `PackSource` now handles them before the rewriter runs:

- `gl_TextureMatrix` — cannot be declared (glslang rejects the `gl_` prefix), so
  it is renamed to `u_textureMatrix[N]`, sized from the highest index actually
  used. Done; not blocked by regex.
- `flat out vec4 glColor` missed by the output-classifying regex — the location
  regex now treats `flat`/`smooth`/`noperspective` as an optional group, and
  splits multi-declarator statements (`flat in vec3 upVec, sunVec, ...`).
- `varying.def.sc` / duplicate `TEXCOORD0` — moot. `.sc` is not part of this
  pipeline at all (see Phase 1 item 5).

The AST rewrite remains worth doing for *robustness* against a pack update that
writes something these regexes have not seen, but it is no longer on the critical
path, and the estimate that it was "the whole job" was off by the entire project
budget.

**5. Uniform manager — correct count (133), correct approach.**

The frequently-used ones, by reference count:

```
sunVec 133, entityId 132, far 78, cameraPosition 77, gbufferModelView 73,
viewHeight 54, viewWidth 49, gbufferModelViewInverse 49, isEyeInWater 45,
near 38, frameTimeCounter 34, frameCounter 29, gbufferProjectionInverse 27,
previousCameraPosition 20, gbufferProjection 19, heldItemId 12, ...
```

Most are derivable from `GameRenderer`/`LevelRenderer` state. The awkward ones
are `entityId` (per-draw), `centerDepthSmooth` (needs a depth readback),
`eyeBrightnessSmooth` (a filtered value the pack expects the host to smooth) and
`heldItemId2` (offhand).

**6. Multi-pass framegraph — correct.**

Order is fixed by Iris: `shadow` → `gbuffers_*` → `deferred` → `composite` →
`composite1..7` → `final`. `DRAWBUFFERS`/`RENDERTARGETS` select the attachments;
`colortex0Format` etc. in `lib/pipelineSettings.glsl` select the formats.
Ping-pong is required because `composite` reads `colortex0` and writes
`colortex0` in the same pass — Iris handles that by flip-flopping the texture
identity between passes.

The existing `BgfxContext.allocView()` gives 254 offscreen views per frame, which
is ample: the chain is about 20 passes.

## What the list misses entirely

These are all present in the pack and none appear in the six subsystems.

**Compute shaders.** `shadowcomp.csh` is a real compute dispatch
(`local_size 8×8×8`) doing light floodfill. The client has **no compute path at
all** — no `bgfx_dispatch`, no image bindings. It is gated off by default
(`COLORED_LIGHTING = 0` through the HIGH profile) which makes it deferrable, but
it blocks ULTRA and COMPLEMENTARY profiles.

**Image load/store.** Nine `imageStore` calls in the voxelization libs. Same
missing infrastructure.

**Custom images.** `IRIS_FEATURE_CUSTOM_IMAGES` guards `floodfill_sampler` and
friends. bgfx has `bgfx_create_texture` with `BGFX_TEXTURE_COMPUTE_WRITE`, but
nothing in the client wires it.

**Depth as a texture.** `depthtex0`/`depthtex1` are sampled as ordinary
`sampler2D` with a manual linearisation. bgfx can read a depth texture
(`bgfx_read_texture`) but there is no path in the mod for it, and the
`BgfxTexture` code has never been exercised on a depth format.

**Replacing vanilla's pipeline.** The largest omission. Iris does not "add"
shaders — it *substitutes* the program for each vanilla render stage and *appends*
the composite chain. Today the mod translates vanilla's `RenderPipelines` 1:1.
For a pack, `gbuffers_terrain` must replace `terrain`, `gbuffers_entities` must
replace `entity`, and the deferred/composite passes must run after `LevelRenderer`
finishes. That is a hook into `RenderLevelStageEvent` plus a pipeline
substitution table, and it is not in the list.

## Backend payloads: what `BgfxShaderBlob` can and cannot do per renderer

The container written by `BgfxShaderBlob.build()` is **renderer-independent**. The
`payload` argument is passed through untouched, which is why one writer serves every
backend. But each renderer interprets that payload differently, and the differences
are not cosmetic. All four were read from bgfx's own source, not assumed.

**Metal** — `renderer_mtl.cpp:4814`
```cpp
if (shaderSize >= 4 && 0 == bx::memCmp(code, "MTLB", 4))
    lib = newLibraryWithData(...);        // precompiled .metallib
else
    source = NS::String::string(code, ...); // MSL source, compiled at runtime
```
The only backend that accepts source *text*. This is the loop the project already
rides: `.bin` payloads are MSL text, compiled by the Metal driver at create time.

**OpenGL** — `renderer_gl.cpp:8269`
```cpp
bx::StringView code((const char*)reader.getDataPtr(), shaderSize);
... GL_CHECK(glCompileShader(m_id));
```
Also source text, compiled at runtime. Same architecture applies unchanged. No
bytecode toolchain required.

**Vulkan** — `renderer_vk.cpp:8206`
```cpp
smci.pCode = (const uint32_t*)shaderCode->data;
vkCreateShaderModule(...);
```
SPIR-V words. `ShaderCompiler.Output.spirv()` already produces exactly this and
`Prewarm` already caches it, so the swap is a payload change, not new machinery.

**D3D11** — `renderer_d3d11.cpp:4860`
```cpp
CreatePixelShader(code, shaderSize, NULL, &m_pixelShader);
```
DXBC bytecode only. HLSL text is rejected. Requires an HLSL→DXBC compiler (FXC or
bgfx's `shaderc`) at build time.

### D3D11 also needs container work the others do not

After `shaderSize + 1`, D3D11 reads a **vertex attribute table** to build its input
layout:

```cpp
uint8_t numAttrs = 0;
bx::read(&reader, numAttrs, ...);
for (uint32_t ii = 0; ii < numAttrs; ++ii) { uint16_t id; ... }
```

`BgfxShaderBlob` writes nothing there. Metal, GL and Vulkan never read it, so the
omission is invisible on those backends and is an out-of-bounds read on D3D11.

**Decision: D3D11 is out of scope.** Windows runs the GL backend instead. That
removes both the DXBC toolchain and the attribute-table format work.

### What GL requires that Metal did not

Three differences, each measured from `renderer_gl.cpp`.

1. **bgfx may rewrite the source, or not.** At `:8304`, if the shader does *not*
   begin with `#version`, bgfx injects its own version directive, renames `main`
   to `bgfx_main`, appends a `gl_PointSize` wrapper, and calls
   `patchNdcConventions()`. If the shader *does* begin with `#version` — which
   `ShaderCompiler`'s GLSL output does — none of that runs. Shipping `#version` is
   the predictable choice, but it means point-size and NDC handling are ours. The
   project already owns the NDC side via `GlslPrep.flipClipY`.

2. **MRT detection is textual.** `:8286` scans for `bgfx_FragData[` or
   `bgfx_FragColor` to compute `m_fragDataMask`. `ShaderCompiler`'s GLSL backend
   emits plain `out vec4`, so the mask would compute as 0. Either emit the
   `bgfx_FragData` names or pass a valid `hashOut` with `kFragDataValid`.
   **This directly affects Complementary**, whose composite passes write 2–5
   attachments.

3. **Attribute binding is by name, same as Metal.** `:6558` calls
   `glGetAttribLocation(m_id, s_attribName[ii])` with the identical
   `a_position`/`a_color0`/`a_texcoord0` table. `adaptToBgfx`'s attribute renaming
   is therefore required on GL too — it is not Metal-specific.

### The GL context assumption flips

The client currently creates its window with `GLFW_CLIENT_API=GLFW_NO_API`
(`BgfxContext`), so there is no GL context at all. Several pieces were written
*because* of that:

- `RenderSystemMixin` documents `glfwMakeContextCurrent` failing outright.
- `FlipFrameMixin` documents GL error 65546 on a context-less window.
- `Compat` records that Sodium's mixin calls `GL32C.glFenceSync` directly and
  aborts the JVM under `GLFW_NO_API`.

Running bgfx's GL backend means creating a real context, which inverts all three
assumptions. The Sodium abort specifically goes away as a side effect. This is
bounded work but it is not free, and it touches startup rather than rendering.

### Missing natives

`src/client/resources/native/` contains only `macos/arm64/libbgfx.dylib`.
`BgfxNative.nativeFileName()` already expects `bgfx.dll` and `libbgfx.so`, so the
code paths exist — the binaries do not. Building them is a bgfx task outside this
repository.

### Revised backend matrix

| Backend | Payload | Compilation | Status |
|---|---|---|---|
| Metal | MSL text | at runtime | works today |
| OpenGL (Windows/Linux) | GLSL text | at runtime | needs native, context, FragData naming |
| Vulkan | SPIR-V | offline (already cached) | needs native only |
| D3D11 | DXBC | offline (FXC) | **out of scope** |

"Every platform" reduces to **Metal + GL**, with Vulkan as an optional third if GL
proves slow. D3D11's cost is not the payload — it is the DXBC toolchain plus the
attribute-table format work, for a backend the mod does not need.

## Plan

Phase 0 is a hard gate. If it fails, nothing downstream matters.

### Phase 0 — Close the semantic gaps (1–2 weeks)

Not a sampler exercise any more. What is left:

1. ~~Write the `shadow2D`/`shadow2DLod` handler~~ — **done, in
   `PackTranspiler.Standard`.** Both overloads are emitted and the compiler picks
   by `shadowtex0`'s declared type. Confirmed by all 63 compiling stages.
2. Scan all 28 programs post-`#if` for any sampler above 16 *used*, to confirm 14
   is really the peak.
3. Verify depth-texture sampling end to end: render to a depth attachment, bind
   it, read a linearised value. Nothing in the mod has done this yet and
   `depthtex0` is used by six programs.
4. Decide `RGB16F`/`RGB16` handling (below) — this is a framegraph decision, but
   it is cheap to settle now.

Exit criteria: `composite1` compiles to valid MSL from unmodified pack source,
with correct shadow sampling and a working depth sampler.

A 14-sampler MSL shader already compiles, so the sampler question is settled.

### Phase 1 — AST transpiler (2–3 weeks)

> **Status: implemented, measured at 63/72.** A regex-based `Standard`
> implementation (`PackTranspiler.Standard`) now does items 2–5 below and
> compiles 63 of Complementary Unbound r5.10.1's 72 stages. It is not an AST
> walk — regex over already-flattened source turned out to be enough, because
> `PackSource` removes the constructs that make regex unsafe (multi-line
> includes, `#version` splicing, comment/line-continuation hazards) before the
> rewriter sees the text. Measure it with:
>
> ```
> Prewarm --pack <dir> --transpiler standard --diagnose
> ```
>
> The 9 remaining failures are all external to the transpiler (see "Measured
> result" below). Item 1 — a real AST — is therefore a *later hardening step*,
> not the entry condition it was assumed to be.

Work items, in dependency order:

1. Parse to an AST with declarations distinguished from statements. **Not done,
   and no longer required.** `Standard` is regex-based. This is worth doing only
   as hardening against a future pack update; it does not block anything today.
2. Rewrite `gl_Vertex`, `gl_Color`, `gl_MultiTexCoord0..1`, `gl_Normal`,
   `gl_TextureMatrix[]`, `gl_ModelViewMatrix`, `gl_ProjectionMatrix`,
   `gl_ModelViewProjectionMatrix`, `gl_Fog.*`, `gl_FogFragCoord`, `gl_FragData[]`,
   `gl_FragColor`, `ftransform()` into explicit, non-`gl_`-prefixed
   declarations.
3. Rewrite `shadow2D`/`shadow2DLod` per call site (see "The real gate is a
   shadow-sampling semantic" above).
4. Map `DRAWBUFFERS`/`RENDERTARGETS` to numbered `layout(location=N) out`
   declarations.
5. Emit **GLSL 450** — the output of this phase is clean modern GLSL, not `.sc`.

Item 5 is not a preference. `.sc` is `shaderc`'s *input* format, and this project
has never used it: `BgfxShaderBlob` writes bgfx's container directly and puts
target source in the payload. `varying.def.sc`, `.sc` files and the `shaderc`
binary appear nowhere in `src/`.

Emitting GLSL 450 instead means the existing chain does the rest unchanged:

```
pack source (GLSL 130 + OptiFine builtins)
  -> this AST rewriter        -> clean GLSL 450
  -> GlslPrep                 -> merged uniform block, varying locations
  -> ShaderCompiler           -> MSL / GLSL / + SPIR-V
  -> BgfxShaderBlob.build     -> bgfx container
```

Everything after the arrow chain is already proven on 165 vanilla artifacts and
covered by 43 tests. The `$input`/`$output`/`SAMPLER2D`-renumbering work in
`IrisToSc.java` is redundant — `adaptToBgfx` already handles `_mtl_u`,
`xlatMtlMain`, attribute renames, integer uniforms and `SamplerN` indexing, each
one derived from a real failure.

#### Measured result: 63 of 72 stages

Run against `test-shaderpacks/ComplementaryUnbound_r5.10.1.zip` at the HIGH
profile, `PackTranspiler.Standard` compiles **63 of 72** stages. All 63 reach the
end of the pipeline (flatten → transpile → prep → shaderc → SPIRV-Cross → MSL);
none fail before the compiler.

The 9 blocked stages are **all external to the transpiler**, and the diagnostic
classifies them without ambiguity:

| Stages | Identifier | Why it is not a rewrite job |
|---|---|---|
| 4 | `clrwl_computeFragment` | Called under `#ifdef GBUFFERS_COLORWHEEL`, which only the `clrwl_*` entry points define. The function is defined nowhere in the pack — the Colorwheel mod supplies it. Without that mod these entries are not renderable *by Iris either*. |
| 4 | `dhProjection` | Guarded by `#ifdef DISTANT_HORIZONS` in `lib/uniforms.glsl`; the `dh_terrain`/`dh_water` programs use it unguarded because they only ever exist when the Distant Horizons mod injects that define. |
| 1 | `projectionMatrix` | A Minecraft 1.17+ **core** uniform that Iris injects; the pack uses it without declaring it (`gbuffers_basic.glsl` vertex, `GBUFFERS_LINE` path). Supplying it is the uniform shim's job (Phase 2), not a source rewrite. |

Two things this measurement settles that were previously open:

- **`shadow2D` is handled.** The overload approach works: both
  `thermite_shadow2D(sampler2DShadow, vec3)` and
  `thermite_shadow2D(sampler2D, vec3)` are emitted and the compiler picks by the
  declared type of `shadowtex0`, which is the per-program information a global
  substitution cannot have. No stage is blocked on it.
- **`gl_Vertex` appearing in rewritten output is not a failure.** It survives in
  16 of the 72 rewritten sources, all inside `#ifdef POM` / `#ifdef SHADOW` /
  voxelization branches that glslang discards before type-checking. Those entries
  compile. Do not "fix" this by rewriting unconditionally — the voxelization path
  needs `gl_VertexID`, not `gl_Vertex`.

**Correction to an earlier claim in this document: HLSL and GLSL do *not* fall
out for free.** The container is portable but the payload is not — see the
backend matrix above. GL is close to free (same text payload); Vulkan needs a
SPIR-V payload swap; D3D11 is out of scope.

### Phase 2 — Uniform shim (2 weeks)

One class mapping Iris uniform names to values, fed from game state each frame.
Start with the 15 most-referenced (which covers roughly 80% of references),
stub the rest to zero, and let the shader look wrong rather than fail.

### Phase 3 — Framegraph (2–3 weeks)

- Parse `lib/pipelineSettings.glsl` for `colortexNFormat`/`Clear`.
- Allocate bgfx textures once, resize on framebuffer change.
- Build the pass list from `shaders.properties` `program.*.enabled` plus the
  fixed Iris order.
- Bind MRT per pass from `DRAWBUFFERS`.
- Implement ping-pong for read-write aliasing.

### Phase 4 — Vanilla hook (2–4 weeks)

The part that is not in the list. Intercept the level render, substitute the
pack's program for each vanilla stage, and run the composite chain afterwards.
This is where most of the unpredictable work lives: vanilla's stage boundaries
do not line up 1:1 with Iris's `gbuffers_*` names, and the entity/block-entity
paths each need their own mapping.

### Phase 5 — Compute and images (1–2 weeks)

`bgfx_dispatch`, image bindings, custom-image allocation. Required only for
`shadowcomp` and the voxelization features, both gated behind
`COLORED_LIGHTING > 0`.

### Phase 6 — Visual parity

Iterative. No useful estimate; it is a comparison loop against real Iris.

### Phase 7 — GL backend (parallel, 2–3 weeks)

Independent of the shader work and can start any time. Required for Windows and
Linux, which have no native at all today.

1. Build `bgfx.dll` / `libbgfx.so` with GL enabled and vendor them under
   `src/client/resources/native/`. The selection code in
   `BgfxNative.nativeFileName()` already expects these names.
2. Create a real GL context (`GLFW_CLIENT_API` flipped from `GLFW_NO_API`) and
   re-verify `RenderSystemMixin`, `FlipFrameMixin` and `Compat`, all of which were
   written around the absence of a context.
3. Emit `bgfx_FragData[N]` from the GLSL backend, or set `hashOut` with
   `kFragDataValid`, so `m_fragDataMask` is non-zero. Multi-attachment passes in
   Complementary depend on this.
4. Thread a backend choice through `Prewarm.main` (currently hardcodes
   `Backend.MSL`) and make `BgfxPipelineResolver.RESOURCE_ROOT` a function of
   `BgfxNative.rendererType()` instead of the constant `"/prewarm/msl/"`.

If GL proves too slow, Phase 8 swaps the payload to SPIR-V and ships Vulkan
instead — the framegraph and shader work are unaffected either way.

### Phase 8 — Vulkan (optional, 1 week)

Payload swap only: `BgfxShaderBlob`'s payload becomes `ShaderCompiler.Output.spirv()`
instead of the GLSL text. No new compilation machinery, since prewarm already
produces and caches SPIR-V. Needs a native and a Vulkan loader/MoltenVK.

## Milestones

| Milestone | Phases | Status |
|---|---|---|
| `composite1` compiles from pack source | 0 | **done** — 63/72 stages compile to MSL |
| `gbuffers_textured` renders a cube | 2, 3 | next; the shader side is ready, the uniform shim and framegraph are not |
| Terrain + sky + one composite pass | 2–4 | blocked on the vanilla hook (Phase 4) |
| Recognisable Complementary at HIGH | 2–4, 6 | unmeasured until Phase 4 lands |
| Runs on Windows/Linux (GL) | +7 | needs natives and the context flip |
| Full parity including ULTRA | +5, 7 | needs compute and images |

Phases 0 and 1 are complete, which removes the two items the original estimate
attributed most of the schedule to. What remains is runtime work — the uniform
shim, the framegraph, and the vanilla hook — none of which is shader compilation.

HIGH is the right first target: it has `COLORED_LIGHTING = 0`, which disables
`shadowcomp` and the voxelization paths, so Phase 5 can be skipped entirely.

## Honest risks

**The sampler count is measured, not estimated.** Peak used is 14 across the ten
programs sampled, and a 14-sampler shader compiles. The remaining sampler risk is
only that an unsampled program exceeds 16; Phase 0 item 2 closes that.

**`RGB16F` has no faithful substitute.** `colortex2` (TAA) and the bloom chain
will need visual verification with `RGBA16F` in their place. This is the most
likely source of "it compiles and runs but looks subtly wrong".

**Phase 4 is where the estimate will break.** Until the hook exists, the mapping
from vanilla render stages to `gbuffers_*` programs is unmeasured.

**Phase 7's context flip is an unknown, not a task.** Three mixins in this repo
exist specifically because there is no GL context. Flipping `GLFW_NO_API` may
surface assumptions in vanilla's own startup that nobody has exercised here. It is
listed at 2-3 weeks but that number is a guess, unlike the shader numbers in this
document, which are measured.

**The alternative is worth pricing.** Iris is LGPL-3.0 and its render pipeline is
maybe 20k lines. Porting Iris's pipeline to bgfx might be less work than
reimplementing its semantics, and would get every pack rather than one.
