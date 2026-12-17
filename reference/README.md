# reference/

Code that was written for the now-removed bgfx backend, kept for reading but **not
wired into any build source set.** None of these trees are in `build.gradle`,
none are on the active classpath, and they will not compile against the current
code.

Do not import from here into new code without porting the logic forward. Some of
it is correct and useful; all of it is wrong-target (bgfx) and will need
non-trivial adaptation for the SDL_GPU backend. See the per-tree notes below.

## prewarm-bgfx-era/

A GLSL → SPIR-V → MSL pipeline that ran at build time and produced the .metal
sources `BgfxPipelineResolver` looked up at runtime. The output stage was MSL
because bgfx's Metal backend wants Metal Shading Language.

For the new backend the same pipeline is still useful up to the SPIR-V stage
(see the design below), but the SPIR-V → MSL → metallib step is replaced by
SPIR-V → MSL/HLSL/DXIL depending on the target backend, with optional
xcrun-metal / DXC compilation to .metallib / .dxil. The single-class split is
preserved (GlslPrep, ShaderCompiler, PackTranspiler, MetalToolchain, …); the
output stage changes.

What to look at first:

- `GlslPrep.java` — the `#version 120` / loose-uniform / explicit-binding
  normalisation is identical to what any Vulkan-target pipeline needs, including
  the new one.
- `ShaderCompiler.java` — wraps `lwjgl-shaderc` (shaderc_compile_into_spv). Same
  pattern for the new pipeline.
- `PackSource.java`, `PackTranspiler.java`, `PackDiagnostics.java` — Iris pack
  parsing and stage rewrite. **Wrong target** in detail (rewrite rules target
  bgfx's MSL output), but the structure is reusable when we vendor Iris source
  per the plan.

## tests-bgfx-era/

Tests for the prewarm pipeline above. None reference bgfx APIs directly — they
exercise the prewarm tool's reflective entry points — so they should compile and
run against an equivalent new tool, once the SPIR-V → target-language stage is
in place.

`IrisConstructSupportTest` is the closest to what we will want when we start
vendoring Iris: it tests that the prep step recognises the constructs Iris packs
emit (varying/uniform renaming, attribute → in/out, texture2D → texture).

## iris-bgfx-translator-bgfx-era/

An external Python tool that translated Iris GLSL → bgfx-compatible HLSL/MSL
out-of-tree. The new plan replaces it with an in-process Java pipeline (shaderc
+ SPIRV-Cross via LWJGL), so this tree is historical only. Its translation
rules are not directly reusable.

## docs-bgfx-era/

Five design notes from the bgfx integration plus `THIRD_PARTY_NOTICES.md` from
when we shipped libbgfx. Useful reading for "what we tried and why it didn't",
not active documentation. The only doc that survived the reset into the live
`docs/` directory is `frame-hitches.md`, which is renderer-agnostic.
