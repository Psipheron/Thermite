# thermite

A bgfx-backed renderer for Minecraft Java Edition, replacing the OpenGL backend.

Status: **First frame presenting.** The game runs with no OpenGL context and
bgfx owns the window; frames present through Metal. Nothing is drawn yet — the
image is a clear colour. Chunk rendering is not started.

<br>

## What works today

**Prewarm** — `./gradlew prewarmShaders` cross-compiles every vanilla shader
program to target shader source, optionally to a compiled Metal library.

```
prewarm: 87 pipelines, 103 stages (103 compiled, 0 cached, 0 failed)
  glsl->spirv     646 ms (sum)
  spirv->target   201 ms (sum)
  metal         15255 ms (sum)
  wall           2450 ms on 8 threads
```

Warm run: 11 ms, 103 cached, 1.2 MB of `MTLB` artifacts.

**Device** — the game boots with **no OpenGL context** and bgfx owns the window:

```
(thermite/bgfx) loaded bgfx native from /native/macos/arm64/libbgfx.dylib
(thermite/bgfx) bgfx initialised: Metal (1708x960) via .../libbgfx.dylib
(thermite/bgfx) presented 300 frames (1708x960)
(thermite/bgfx) presented 600 frames (1708x960)
Backend library: LWJGL version 3.3.3-snapshot
```

No `Cannot swap buffers` errors, no LWJGL version warnings, Minecraft's LWJGL
untouched at 3.3.3. The frame loop turns at vsync with nothing drawn.

<br>

## Pipeline

```
GLSL (.vsh/.fsh + #moj_import includes)
  -> GlslPrep          resolve imports, merge uniform blocks, deconflict names
  -> shaderc           GLSL -> SPIR-V 1.0, OpenGL 4.5 semantics
  -> SPIRV-Cross       SPIR-V -> MSL / HLSL / GLSL
  -> xcrun metal       MSL -> .metallib (MTLB)   [optional, macOS only]
  -> build/prewarm/    cache keyed on (asset, stage, defines)
```

Runtime:

```
GLFW window (GLFW_NO_API)
  -> bgfx_init over NSWindow / HWND / Display+Window
  -> BgfxDevice implements GpuDevice   (replaces GlDevice)
  -> bgfx_frame once per frame         (replaces glfwSwapBuffers)
```

<br>

## Usage

```bash
./gradlew runClient                 # boots with bgfx on Metal
./gradlew prewarmShaders            # SPIR-V + MSL source
./gradlew prewarmShaders -Pmetallib # also compile Metal binaries (needs Xcode)
```

The prewarm tool reads `build/mc-client.jar`:

```bash
cp ~/.gradle/caches/fabric-loom/1.21.11/minecraft-client.jar build/mc-client.jar
```

<br>

## Design notes

**bgfx is called through `java.lang.foreign`, not lwjgl-bgfx.** No LWJGL bgfx
binding works here. 3.3.x bindings pair with natives that deadlock in
`bgfx_init` on current macOS (parked in `_dispatch_semaphore_wait_slow`, for
Metal and Vulkan alike); 3.4.x bindings pair with a native that works but call
`JNI.invokeCSSCCV`, absent from Minecraft's pinned LWJGL 3.3.3. Mixing 3.4 Java
with 3.3 natives trips LWJGL's version guard, and every 3.3.x binding lacks
`bgfx_weld_vertices`. Calling the library directly removes the dependency
entirely — see `BgfxNative`.

**Struct offsets are pinned.** `BGFXInit`, `BGFXResolution`, `BGFXPlatformData`
and `BGFXCaps` are laid out by hand from the LWJGL 3.4.3 binding, which is
generated from the same headers as the native. `bgfx_init_ctor` fills the
defaults; only the fields we set are written. A bgfx upgrade needs these
re-checked.

**The renderer is pinned per platform.** Left to autodetect, bgfx reports `Noop`
on macOS — Metal is weakly linked — and presents nothing.

**Cancelling `initRenderer` cancels more than `GlDevice`.** It also sets
`DEVICE`, `dynamicUniforms` and `apiDescription`. `dynamicUniforms` is needed
before the first frame or `GuiRenderer` throws.

**The compile unit is not the shader file.** The corpus is the 87
`RenderPipeline` constants in `RenderPipelines`, each carrying its own
`shaderDefines`. One `.fsh` yields several programs (`terrain.fsh` appears with
four `ALPHA_CUTOUT` values). `PipelineCensus` enumerates them reflectively so a
version bump does not break the tool.

**Uniform blocks are merged.** bgfx binds one uniform buffer per stage; vanilla
has up to four. `GlslPrep` merges them into one block and emits a `.layout`
sidecar with byte offsets. Names are preserved unless they collide, because
vanilla accesses members unqualified (`ColorModulator`, not
`DynamicTransforms.ColorModulator`).

**OpenGL semantics, not Vulkan.** `terrain.fsh` declares
`sampleNearest(sampler2D sampler, ...)`; `sampler` is reserved under Vulkan.
Targeting Vulkan also fails shaderc's optimizer at SPIR-V 1.3. OpenGL/4.5 at
SPIR-V 1.0 avoids both.

**Precompiled `MTLB` matters.** bgfx falls back to `newLibraryWithSource` when
the payload is not `MTLB`, which pays Apple's compiler at every start — the cost
the prewarm exists to avoid. Without `-Pmetallib` the output is source.

<br>

## Sodium

`Compat` records the constraint rather than hiding it. Sodium 0.8.x does not
consume a graphics abstraction: `RenderDevice.INSTANCE` is
`new GLRenderDevice()`, whose constructor needs `GLCapabilities`, which needs a
live GL context. Under `GLFW_NO_API` there is none, so Sodium cannot initialise.

Three strategies, documented in `Compat`:

- `HIDDEN_GL_CONTEXT` — keep a never-presented GL context; Sodium unmodified.
  A shim, not a backend: the GL driver stays in the hot path.
- `REPLACE_GL_LAYER` — swap `GLRenderDevice` for a bgfx-backed one. Feasible
  because Sodium's chunk pipeline drives its own `CommandList` /
  `MultiDrawBatch` interfaces. The only option satisfying both goals.
- `SKIP_SODIUM` — own chunk renderer.

Nothing in the skeleton assumes Sodium is present, so the decision is open.
Note Sodium 0.8.15+ is PolyForm Shield 1.0.0, which restricts competing use.

<br>

## Not yet done

- **Shader container.** bgfx's `createShader` wants a versioned header (`VSH`/
  `FSH` magic, hash in/out, uniform table, texture info, attribs) wrapping the
  payload. Until it exists, `precompilePipeline` returns `InertPipeline`, which
  reports `isValid() == true` so the resource-load gate passes — vanilla only
  calls that, and `RenderPass.setPipeline` takes the `RenderPipeline`, not the
  compiled one. That is a deliberate lie to unblock the frame loop and must be
  replaced, not extended. Building the container is the join point with the
  prewarm: same `(vertexShader, fragmentShader, shaderDefines)` key.
- **Present blit.** `presentTexture` currently clears. It needs a fullscreen
  triangle sampling Minecraft's final target.
- **Draw path.** `setPipeline`, `bindTexture`, `setUniform`, `drawIndexed` and
  `drawMultipleIndexed` are stubs that document intent.
- **Texture/buffer allocation.** `BgfxTexture`/`BgfxBuffer` hold Java-side state
  only; nothing calls `bgfx_create_texture_2d`. `BgfxBuffer` retains a CPU copy,
  which is a placeholder — real chunk uploads must stream through bgfx.
- **Indirect draws.** Needed for Sodium's multi-draw. Note bgfx loops per entry
  on Metal and declines indirect entirely on D3D12.
- **Windows/Linux natives.** Only `native/macos/arm64/libbgfx.dylib` is bundled.
