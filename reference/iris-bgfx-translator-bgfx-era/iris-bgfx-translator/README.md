# Iris / OptiFine to bgfx shader translator

This standalone C++17 tool provides a small GLSL 1.20/1.30 compatibility shim,
compiles the result to SPIR-V with glslang, and cross-compiles it with
SPIRV-Cross to bgfx `.sc` sources. The test runner writes a sample conversion,
prints the generated files, and invokes an existing bgfx `shaderc` for the
requested profiles.

## Dependencies and build

The project expects CMake package configurations for glslang and SPIRV-Cross
(`spirv-cross-core` and `spirv-cross-glsl`). It does not silently download or
build third-party dependencies. Find `shaderc` and the directory containing
`bgfx_shader.sh` in your bgfx checkout/build and provide their paths:

```sh
cmake -S . -B build -DIRIS_SHADERC=/path/to/shaderc \
  -DIRIS_BGFX_SHADER_INCLUDE=/path/to/bgfx/src
cmake --build build
ctest --test-dir build --output-on-failure
```

You can also run the harness directly:

```sh
build/test_iris_translator --shaderc /path/to/shaderc \
  --include /path/to/bgfx/src --output-dir build/generated
```

The harness always checks `metal` and `spirv`. On Windows it additionally
checks `s_5_0`; shaderc profile/platform support depends on how that bgfx binary
was built. Any missing profile or nonzero compiler result fails the harness.

## Notes and current scope

The shim handles the listed legacy keywords and common fixed-function built-ins,
`texture2D`, and `DRAWBUFFERS` metadata. It assigns locations to declared
`attribute`/`varying` interfaces in declaration order. Iris shader packs often
use additional compatibility built-ins, macros, includes, custom uniforms,
or nontrivial varying layouts; extend the shim for those shader-pack-specific
conventions. `varying.def.sc` entries are emitted from SPIR-V reflection. The
caller should combine vertex and fragment varying definitions consistently
when integrating both stages into a program.

The harness requires locally available tools and dependencies. It reports
compiler output verbatim, but cannot guarantee Metal or Direct3D backends are
available in every bgfx `shaderc` build or host environment.
