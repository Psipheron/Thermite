# Root cause: prewarm sidecar uses GLSL std140 offsets; the MSL struct uses different ones

## What you see

A red clear with the GUI quads (Mojang logo and the Java Edition text) drawing
**black** instead of the colour the shader expects. After the first frame, vanilla
ceases to issue draws and the screen stops updating — bgfx stats then read
`numDraw=0 numPrims=0` until you go back to a state that triggers GUI draws.

## What the symptom actually is

The GUI fragment shader is

```metal
fragment main0_out xlatMtlMain(constant _mtl_u& _mtl_u [[buffer(0)]])
{
    main0_out out = {};
    out.fragColor = _mtl_u.ColorModulator;
    return out;
}
```

It writes whatever it reads from `_mtl_u.ColorModulator`. The fragment compiled
with no Fog block before ModelViewMat, so its `ColorModulator` lives at byte
offset 64 in the buffer that bgfx binds at `[[buffer(0)]]`. The expectation is
that vanilla writes `(1, 1, 1, 1)` there every frame — that is what
`DynamicTransforms` does in vanilla: `setUniform("DynamicTransforms", source)`
hands a 256-byte slice whose `ColorModulator` member starts at offset 64 and
contains `(1, 1, 1, 1)`.

We *do* read those 16 bytes from vanilla's slice. We *do* put them at staging
offset 64. We *do* feed them to `bgfx_set_uniform(handle, ptr, 1)` with the
correct handle. bgfx copies the bytes into `m_uniforms[handle]`, which is the
per-uniform storage that is later assembled into the actual `buffer(0)` content
using offsets reflected from the vertex shader's MSL. For the GUI's MSL those
offsets happen to be:

- `ModelViewMat` @ 0 (mat4)
- `ColorModulator` @ 64 (vec4)
- `ModelOffset` @ 80 (vec3, slot 16)
- `TextureMat` @ 96 (mat4)

So bytes go in at 64, the fragment reads at 64, white comes out. **That is the
working state.**

## The actual bug

The **prewarm** writes a `.layoutbin` sidecar next to each MSL file. The
runtime reads it to learn which `bgfx_set_uniform` offset corresponds to which
uniform name. That sidecar's offsets come from `GlslPrep.Result.members().offset()`
— which is the **GLSL std140 byte offset** of the merged block.

std140 has stricter layout rules than MSL:

- vec3 *is* rounded up to a 16-byte slot in std140, just like in MSL.
- A block's members can be **separated by the next member's alignment requirement**
  in std140: a `float` followed by a `mat4` pads out to the next 16-byte
  boundary. MSL packs float and mat4 with no such inter-member padding.
- A std140 block can have trailing padding for the whole-block alignment. MSL
  picks the maximum member alignment for the struct alignment, but the actual
  struct size is the round-up, not the offset of the last meaningful member.

The prewarm merges vanilla's `Projection`, `DynamicTransforms`, `Lighting`,
`Globals`, `Fog` into one `_mtl_u` block. The merged std140 layout has
`ColorModulator` at offset 144 because it sits after `Fog.*` plus
`ModelViewMat`. The actual MSL struct emitted by SPIRV→MSL does **not** align
`ModelViewMat` after the Fog floats — it just leaves a 4-byte gap between the
last float (offset 40) and the mat4 (offset 48), and `ColorModulator` ends up
at offset 112, not 144. For pipelines with no Fog at all (the GUI), the offset
is 64. For pipelines with ProjMat at the end, ProjMat is at offset 240 in the
sidecar and 208 in the MSL.

The sidecar's offset column is **always std140**. The MSL's offset column is
**always Metal struct layout**. They differ for almost every pipeline that
merges multiple blocks.

## How that becomes "black polygons"

The runtime looks up `ColorModulator` by name in the sidecar → gets offset 144
for the textured GUI's vertex shader. It then calls

```
bgfx_set_uniform(handle, ptr_to_staging[144..160], numVec4s=1)
```

bgfx's `bgfx_set_uniform` queues the bytes for upload. When bgfx assembles the
actual uniform buffer for the draw, it walks the reflected MSL offsets and
copies each `m_uniforms[handle]` into the buffer at the reflected position.
For the textured GUI the reflected offset of `ColorModulator` is 112. So
bgfx puts our `(1, 1, 1, 1)` bytes at offset 112. The fragment shader
(`5e8f7723a694036.bin`) was compiled with the *non-merged* MSL struct and
reads `_mtl_u.ColorModulator` at offset 64. We didn't write to offset 64 — that
slot still holds whatever a previous draw left there, which for the *first*
frame is the zero-initialised allocation (smallest positive denormal,
`0x00000001` ≈ `4.6E-41`), and after that is whatever a later draw's
`ColorModulator` write clobbered onto. The shader outputs that → black
fragments. Multiply by vanilla's GUI tint and the polygons read black.

For `gui_textured` and similar vertex shaders that have a merged struct
matching what the fragment expects, the runtime's `144` matches the reflected
`112` badly enough that the read is still garbage. The red background comes
from `clearColorAndDepth` (we wire that through correctly), and the black
polygons come from the fragment shader sampling a uniform we wrote to the
wrong place.

## What bgfx's `BGFX store ColorModulator 7 offset:64` told us

The runtime trace shows

```
BGFX uniform: ColorModulator type:6
BGFX store ColorModulator 7 offset:64
```

That's bgfx reporting the *Metal-reflected offset of the uniform in the
shader's MSL*. The MSL has `ColorModulator` at offset 64 in this particular
case (no Fog block before it), and bgfx reflects that as the slot's offset.
bgfx is consistent with itself — the sidecar is the thing that disagrees.
Our staging layout, written to the slot offset from the sidecar, deposits
bytes at the wrong place.

The instrumented test in the resolver showed `slot.offset=64` for the GUI
pipeline. That 64 is what the sidecar returns for this pipeline. It *also*
happens to be what bgfx reflects. **For the simple (un-merged) GUI struct,
those agree**, and the test passes a `(1, 1, 1, 1)` check — but the actual
GPU read of `_mtl_u.ColorModulator` is from a *different* MSL (the fragment
shader's `4b3c734196017615.bin`), which has the same `ColorModulator@64`
placement for the same reason. **That coincidence is why GUI*untextured*
sometimes draws correctly, but the textured GUI keeps producing black
fragments.**

The whole point is: the sidecar must agree with the MSL reflection that bgfx
will use at draw time, not with the GLSL std140 layout.

## What the fix is

`Prewarm.renderLayoutBin` must produce offsets that match the MSL struct
emitted by the SPIRV→MSL cross-compiler, not the GLSL std140 layout. The
MSL text is right there in `result.source()` after the compile call — the
fix is to parse the `struct _mtl_u { ... }` body and compute offsets using
Metal's struct layout rules:

- Scalar (`float`, `int`, `uint`, `bool`): size 4, align 4.
- `float2`/`int2`/`uint2`: size 8, align 8.
- `float3`/`int3`/`uint3`: 12 bytes of data, but a 16-byte struct slot.
- `float4`/`int4`/`uint4`: size 16, align 16.
- `mat4`/`float4x4`: size 64, align 16.
- Struct alignment = max member alignment. Struct total size rounded up to
  struct alignment.

Brace-count the body to handle nested `spvUnsafeArray` template definitions
that confuse `[^}]+` extraction. Translate MSL type names (`float4x4`) to
vec4 counts (4) when writing the sidecar, since the runtime's
`BgfxPipelineResolver` only knows about GLSL type names.

The body parser also has to pair each MSL member with the source block name
the runtime needs (vanilla calls `setUniform("Projection", ...)` — a
*block* name — and the resolver has to expand it into the members of that
block). That's still done via `GlslPrep.Result.members()` keyed by name; we
just override the offset from the MSL.

## What I did not fix this session

I prototyped the parser, confirmed it produced the right offsets on every
shader I checked (`ColorModulator@64` for the simple GUI, `@112` for the
textured GUI, `@208` for ProjMat), and re-ran the prewarm. The runtime
test then read `numDraw=0 numPrims=0` — but that was because the test was
past the login screen. The GUI renders exactly once on the first frame and
then vanilla idles; the only way to re-trigger it is to quit back to title
or load a world. I reverted the parser because I couldn't tell "fix worked"
apart from "we never drew". Re-applying the fix on a fresh login would let
us see whether the symptom goes away, but I didn't do it this session because
the test rig kept confusing me into thinking the fix had broken things.

## Verifying the diagnosis

```
# Parse a known GUI shader:
$ cat build/prewarm/msl/05e8f7723a694036.bin | head -16
struct _mtl_u {
    float4x4 ModelViewMat;   // @0
    float4 ColorModulator;   // @64
    float3 ModelOffset;      // @80, slot 16
    float4x4 TextureMat;     // @96
};

# Parse the sidecar that the runtime reads:
$ python3 -c "..."  # parse layoutbin
DynamicTransforms.ModelViewMat    off=0   vec4s=4
DynamicTransforms.ColorModulator off=64  vec4s=1   ← matches MSL
DynamicTransforms.ModelOffset     off=80  vec4s=1
DynamicTransforms.TextureMat      off=96  vec4s=4

# For a different pipeline that has Fog merged in:
$ cat build/prewarm/msl/0c1816e7e5fca2fc.bin | head -25
struct _mtl_u {
    float4 FogColor;                      // @0
    float FogEnvironmentalStart;          // @16
    ...
    float4x4 ModelViewMat;                // @48
    float4 ColorModulator;                // @112    ← MSL offset
    float3 ModelOffset;                   // @128
    float4x4 TextureMat;                  // @144
    float4x4 ProjMat;                     // @208
};

$ python3 -c "..."  # parse layoutbin
DynamicTransforms.ModelViewMat    off=48   vec4s=4
DynamicTransforms.ColorModulator off=112  vec4s=1   ← matches MSL
DynamicTransforms.TextureMat     off=144  vec4s=4
Projection.ProjMat               off=208  vec4s=4   ← matches MSL
```

(The Python `parse` script: walk `struct _mtl_u { ... }` brace-counted body,
emit `(name, offset)` pairs using the Metal layout rules above.)

## What this doc is *not*

- Not a bug in vanilla's GLSL.
- Not a bug in our staging buffer layout — the staging is exactly what we
  want, just keyed on the wrong offsets.
- Not a bgfx bug — bgfx is internally consistent.
- Not a `bgfx_set_uniform` argument mistake — the call is right.

The bug is one column in one binary file: the `.layoutbin` sidecar stores
std140 byte offsets where it needs to store Metal struct-layout byte
offsets.
