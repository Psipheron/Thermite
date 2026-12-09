# The pause-screen backdrop is blank because `Main / Color` is never rendered into

Status: **open**. The title/login screen was fixed (see *Related* below), but the
pause menu still shows a flat colour where vanilla should show a blurred copy of
the world behind it. This document records the diagnosis and the changes a fix
requires. Nothing here is implemented.

---

## Symptom

With the pause menu open the world is not visible behind the dimmed backdrop.
The menu itself draws correctly; only the backdrop is missing.

## What vanilla does

The pause backdrop is **not** a panorama. It is a post-process blur of the frame
that was already rendered:

1. The world is rendered into the main colour target (`Main / Color`).
2. `GameRenderer.processBlurEffect()` runs the `minecraft:blur` post chain
   (`assets/minecraft/post_effect/blur.json`), whose input is `Main / Color`.
3. The blurred result is written back to `Main / Color`.
4. The menu is drawn on top.

Confirmed by disassembling the 1.21.11 client:

```
GameRenderer.processBlurEffect()
  -> ShaderManager.getPostChain(BLUR_POST_CHAIN_ID, ...)   // "blur"
  -> PostChain.process(RenderTarget, GraphicsResourceAllocator)
```

and `GameRenderer.render` always calls `renderLevel` before drawing
`minecraft.screen`, so the world pass does run while a screen is open.

## Why it is blank

`Main / Color` is a real render-target texture (observed handle `0xbe1`,
`1708x960`), but **no pass ever writes to it**. Every pass whose colour
attachment is `Main / Color` is routed straight at the backbuffer instead.

From `BgfxRenderPass`'s constructor:

```java
boolean isMain = isMainTarget(colorAttachment);
boolean offscreen = !isMain && ... ;
...
} else {
    this.view = BgfxContext.VIEW_MAIN;              // 255
    this.frameBufferHandle = BgfxNative.backbufferHandle();   // 0xffff
}
```

`isMainTarget` is a label test (`label.startsWith("Main")`), so all of these go
to `fb=0xffff`:

```
pass route 'Sky disc'                 -> 'Main / Color'  main=true  fb=0xffff view=255 tex=0xbe1
pass route 'Clouds'                   -> 'Main / Color'  main=true  fb=0xffff view=255 tex=0xbe1
pass route 'GUI before blur'          -> 'Main / Color'  main=true  fb=0xffff view=255 tex=0x0
pass route 'Post pass minecraft:blur/1' -> 'Main / Color' main=true fb=0xffff view=255 tex=0xbe1
```

The blur chain therefore reads `0xbe1` and gets whatever was never written —
transparent black. Stage 0 (`FBO 0 / Color`, a real offscreen target) does render,
but its input is empty, so it blurs nothing and the result is a flat backdrop.

The same run shows the world is not drawn at all while a screen is open:

```
frames=300  numDraw=8    numPrims=612      <- title screen
frames=600  numDraw=645  numPrims=486290   <- world
frames=900  numDraw=8    numPrims=604      <- back to a screen
```

`Main / Color` route lines report `depth=0x0`, which is consistent with the world
passes relying on bgfx's implicit backbuffer depth rather than an explicit depth
attachment. This is recorded as an observation, not a conclusion — see *Open
question* below for the part of this that is not yet established.

## Why the title screen is different

The panorama is a **cube map** sampled directly by the `Cubemap` pass. It does
not go through `Main / Color` as an input, so it was unaffected by this routing
decision. It failed for an unrelated reason (texture created via
`bgfx_create_texture_2d` instead of `bgfx_create_texture_cube`), which is fixed.

---

## Required changes

There are two viable shapes. The first is the correct one; the second is a
narrower workaround.

### Option A — render `Main / Color` as a real target, then blit to the swapchain

This matches vanilla's own architecture and fixes the pause blur, future post
chains, and `presentTexture` all at once.

1. **Stop special-casing the main target in `BgfxRenderPass`.**
   In the constructor, treat `Main / Color` like any other
   `USAGE_RENDER_ATTACHMENT` texture: allocate a view via
   `BgfxContext.allocView()` and set `frameBufferHandle = t.frameBuffer(...)`
   instead of `BACKBUFFER`.
   - `isMainTarget` (`BgfxRenderPass:460`) becomes unnecessary for routing and
     should only be kept if something else depends on it.
   - The `depth=0x0` in every `Main / Color` route line indicates vanilla does
     not pass a depth view for the main target. It is the *main* render target,
     which owns its own depth attachment. That depth must be bound explicitly
     (see next point) or the world will render with no depth test.

2. **Give the main target a depth buffer.** World passes currently rely on
   bgfx's implicit backbuffer depth. As an offscreen target it needs an explicit
   depth texture created alongside `Main / Color` and attached via
   `BgfxTexture.frameBuffer(depthHandle(), mip)`. Check
   `RenderTarget`/`getDepthTextureView` for a view vanilla already exposes before
   creating a new one.

3. **Finish `Presenter` and call it from `presentTexture`.**
   - `presentTexture` in `BgfxCommandEncoder` is currently an empty method whose
     comment says a textured fragment shader cannot be reflected by this bgfx
     build. **That comment is stale.** The same run loaded 79 sampler-bearing
     programs, including `minecraft:blur/*` with
     `samplers=[InSampler]` and `stages={InSampler=0}`. Textured fragment shaders
     work; the old note in `BgfxPipelineResolver.build` is already marked
     "(superseded note kept below)".
   - `Presenter.blit(view, texture, w, h)` exists but is a stub: it does not bind
     a texture and is called from nowhere in the codebase (verified by grep). It
     must call `BgfxNative.setTexture(stage, sampler, handle, flags)` before
     `submit`, and its `BlitShader` fragment stage must actually sample the
     texture rather than emit the procedural test pattern.
   - `presentTexture(textureView)` should then blit `Main / Color` onto
     `BACKBUFFER` in a dedicated view. Note the existing `copyTextureToTexture`
     already uses `BgfxContext.BLIT_VIEW` for GPU blits and `bgfx_blit` requires
     `BGFX_TEXTURE_BLIT_DST` on the destination — the backbuffer is not a
     blittable texture, so a fullscreen draw (not `bgfx_blit`) is the right
     mechanism.

4. **Watch the view budget.** Every offscreen pass consumes
   `BgfxContext.allocView()`. Measured peak is 8 offscreen views against 254
   available, so moving the main target offscreen is affordable — but re-measure,
   because all `Main / Color` passes now allocate views instead of sharing
   `VIEW_MAIN`.

5. **Re-check the clip-space-Y flip.** `flippedTarget` is currently
   `offscreen && FLIP_CLIP_Y && ...`. Making the main target offscreen flips the
   world and the GUI, which will turn the image upside down unless the present
   blit compensates (or the main target is excluded from the flip). This is the
   most likely source of regression and needs a visual check.

6. **Re-check scissor conversion**, which is keyed off `flippedTarget` a few
   lines below in the same constructor.

### Option B — narrow workaround

Detect when a post pass samples `Main / Color`, and skip or stub that pass so no
blur is applied. The pause backdrop would then be the plain (dimmed) world rather
than a blurred one.

- Cheapest change, no routing risk.
- Loses the blur entirely.
- bgfx cannot sample the backbuffer, so a true "blur what is on screen" is not
  possible without Option A anyway; this only removes the attempt.
- Likely lands close to Option A in effort once the `Main / Color` input is
  needed for anything else.

---

## Suggested verification

The failure is visual and silent — nothing logs an error, the draws simply have
no effect — so a fix needs a screenshot, not just a log check.

1. `./gradlew runClient -PquickPlay="New World"`, open the pause menu.
2. Confirm `Main / Color` route lines now show a real `fb=0x...` rather than
   `0xffff`, and that `view` is no longer `255`.
3. Confirm the blur passes' input handle (`tex=0xbe1` or similar) matches the
   framebuffer the world was rendered into.
4. Screenshot the pause menu; the world should be visible and blurred behind it.
5. Re-run in-world to confirm the normal view is not inverted or clipped by the
   flip change (step 5 of Option A).

`-Dthermite.textureTrace=true` / `-PtextureTrace` prints per-pass bind
diagnostics; `-PcaptureFrames=N` captures a backbuffer screenshot.

## Open question

Draw counts while a screen is open are 8 draws / ~600 prims, i.e. no world
geometry. That is consistent with the backdrop being blank, but it is not yet
established *why* `renderLevel` produces no terrain draws while paused — whether
vanilla culls the level when a screen is open, or the geometry is drawn and then
overwritten. Establish this before implementing Option A: if the world genuinely
is not drawn while paused, making `Main / Color` a real target will not by
itself produce a blurred world, and the fix has a second part.

## Related

- Title/login panorama blank: caused by `BgfxTexture.allocate` always calling
  `bgfx_create_texture_2d` with `numLayers = 1`, collapsing the 6-face cube map
  into one unreachable 2D layer, while `panorama.fsh` declares
  `uniform samplerCube Sampler0`. Fixed by adding
  `bgfx_create_texture_cube` / `bgfx_update_texture_cube` bindings and an
  `isCubeMap()` check on `USAGE_CUBEMAP_COMPATIBLE && getDepthOrLayers() == 6`.
