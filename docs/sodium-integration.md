# Sodium integration: where it stands

Status: **scaffolding only. Nothing renders through Sodium yet, and Sodium is not
loaded by default.** This document records what was measured, because two of the
assumptions carried in `Compat` turned out to be wrong and the plan changed
because of it.

## What was added

- `gradle.properties`: `sodium_version=0.8.12+mc1.21.11`.
- `build.gradle`: CaffeineMC repository as `exclusiveContent` (Loom injects
  `libraries.minecraft.net` first, and a miss there is a HEAD that times out
  rather than a 404, which stalls the whole resolve), plus `modCompileOnly`.
  `modRuntimeOnly` exists behind `-PsodiumRuntime` and is off by default.
- `dev.thermite.client.sodium`:
  - `SodiumBridge` — the only class safe to load without Sodium. Reflective
    discovery and the startup log line.
  - `SodiumRenderDevice` — a `RenderDevice` with no GL behind it. Every method is
    present; every GL-touching one does nothing.
  - `SodiumCommandList`, `SodiumDrawCommandList` — the same for the two command
    list interfaces.
- `Compat` — rewritten around the measurements below.
- `ExampleModClient` — logs `SodiumBridge.summary()` once.

## What was measured

All of this is from Sodium 0.8.12 against this tree, not inferred.

### 1. `RenderDevice` cannot initialise without a GL context

```
RenderDevice.<clinit>
  new GLRenderDevice()
    new DeviceFunctions(this)
      BufferStorageFunctions.pickBest(this)
        device.getCapabilities() -> GL.getCapabilities() -> null
        .getfield OpenGL44      -> NullPointerException
```

The constructor itself is clean; the NPE is one level deeper, in
`DeviceFunctions`. Because it escapes a static initialiser, `RenderDevice` is
left permanently unusable and later access reports
`NoClassDefFoundError: Could not initialize class RenderDevice`. Confirmed in the
client log:

```
(thermite/sodium) could not read Sodium RenderDevice.INSTANCE: ExceptionInInitializerError
(thermite/sodium) RenderDevice.getCapabilities() unusable: NoClassDefFoundError ...
```

`Compat` previously claimed the *constructor* needed `GLCapabilities`. That was
wrong, and the fix would have been aimed at the wrong frame.

### 2. Replacing `RenderDevice` cannot work on its own

Two independent problems, both measured by decompiling every class in the jar:

- **27 classes call `org.lwjgl.opengl.GL*` directly**, bypassing the
  `RenderDevice` abstraction. `GlProgram`, `GlShader` and every `GlUniform*`
  variant are a second GL path — chunk shader compilation and uniform binding
  never touch `CommandList`. So a bgfx `RenderDevice` would leave shader setup
  calling GL.
- **Sodium patches Minecraft and calls GL from the mixin.**
  `MinecraftMixin.handler$...$sodium$postRender` invokes `GL32C.glFenceSync`,
  `glClientWaitSync` and `glDeleteSync` directly. Under `GLFW_NO_API` that is
  what actually aborts the JVM, before any chunk draw:

  ```
  FATAL ERROR in native method: No context is current ...
    at org.lwjgl.opengl.GL32C.glFenceSync(Native Method)
    at Minecraft.handler$bbj000$sodium$postRender(Minecraft.java:6175)
  ```

  A `RenderDevice` substitution is never reached, because this runs from
  Minecraft's own tick.

## What follows

- **Hidden GL context** — the only option that survives Sodium's direct GL calls
  unmodified. Render into FBOs, present through bgfx. The GL driver stays in the
  hot path, so this is a compatibility shim, not a backend, but it keeps Sodium's
  optimisations working.
- **Patch or fork Sodium** — feasible privately under PolyForm Shield, but 27
  classes plus a mixin is a large surface to track across Sodium versions, and
  the licence restricts distributing a modified Sodium.
- **Own chunk renderer** — no licence entanglement, largest diff.

The scaffolding here is written so option 2 is expressible later, but the current
path is option 1. `SodiumCommandList.mapBuffer` and `createFence` are left as the
documented seams where bgfx would diverge (`writeBuffer` / frame boundaries rather
than mapped pointers and GL sync objects).

## Licence

Sodium is PolyForm Shield 1.0.0. It is never bundled: `modCompileOnly` only, no
`include`. The user installs it themselves.
