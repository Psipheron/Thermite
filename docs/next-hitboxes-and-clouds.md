# Hitboxes and clouds: what to build next

Two pieces of the SDL_GPU backend remain after the particle work. Neither is started. This is the
plan for each, in the order it should be attempted, with the evidence that already exists and the
pass criterion that would tell success from a plausible-looking picture.

---

## 1. Hitboxes (F3+B), and the gizmo path behind them

### What we know

- Hitboxes do not go through `RenderType.draw`, so the capture has never seen one. In 1.21.11 they
  are **gizmos**: `EntityHitboxDebugRenderer.emitGizmos(...)` emits lines into a
  `SimpleGizmoCollector`, `LevelRenderer.finalizeGizmoCollection()` turns that into
  `DrawableGizmoPrimitives`, and `DrawableGizmoPrimitives$Group.render(...)` draws them.
- The group holds `lines`, `quads`, `triangleFans`, `texts` and `points`, each a list of small
  records with `Vec3` endpoints and a packed `int` colour - all plain data, all readable.
- The line pipeline already exists: `EntityCapture.Kind.LINES` draws `core/rendertype_lines` as a
  `LINELIST` with no texture and no depth test, and that path is exercised and working.
- The debug overlay has never been turned on by a run. F3+B is a keypress; the diagnostic must set
  the flag itself, or the path is never exercised at all.

### The work, in order

1. **Capture the gizmo primitives.** Mixin `DrawableGizmoPrimitives$Group.render` at `HEAD`, or
   better `LevelRenderer.finalizeGizmoCollection` at `RETURN`, and copy the `lines` list of the
   `standardPrimitives` group. Each line is two `Vec3`s and an `int` colour - 24 bytes per vertex in
   the layout `Position` + `Color`, which is a subset of the line layout already in use.
2. **Transform them the way the game does.** Gizmos are emitted in world coordinates and the group
   is rendered with the camera's pose. The particle work established what that costs: `frame.view()`
   is rotation-only here, so the camera translation has to come from the same place the entities
   get theirs, and a quad must not have a position transform applied to its corners.
3. **Draw them after the world, before the HUD**, with the existing `LINES` pipeline. Depth test on
   for the standard group, off for the always-on-top group (`alwaysOnTopPrimitives`).
4. **Turn the overlay on in the diagnostic** so a run exercises it: set the debug flag that F3+B
   sets, or emit one gizmo line of our own at a known place and check that it draws.

### Pass criterion

A frame with the overlay on shows the hitbox wireframes of the entities in view, at the entities'
positions, and the same frame with the overlay off shows none. A run that merely draws *a* line is
not a pass: the line has to be on the entity.

### Risk

The gizmo lists are per-frame and may be rebuilt while we read them. The capture must copy, not
hold references, exactly as `ParticleCapture` does.

---

## 2. Clouds

### What we know

- `CloudRenderer.render(...)` draws clouds from its own buffers; nothing reaches the render-type
  funnel. Measured at `~9715 quads` in one run - 38860 vertices, more than the entity pass's whole
  index budget, which is why they are their own path.
- The shader has **no vertex buffer**: `rendertype_clouds.vsh` computes every vertex from
  `gl_VertexID` and reads three `int`s per quad from `isamplerBuffer CloudFaces`, then places the
  quad from a `CloudInfo` block (`CloudColor` vec4, `CloudOffset` vec3, `CellSize` vec3).
- The fragment shader samples **no texture at all**: `vertexColor` multiplied by a fog value.
- Half the capture exists already: `CloudRendererMixin` copies the cells out of `buildMesh`'s
  `ByteBuffer`, and `Std140BuilderMixin` routes the `CloudInfo` writes into `CloudCapture` while the
  cloud renderer is inside its render call. The progress line carries a `clouds: …` field from it.
- SDL_GPU has **no buffer textures**, which is the one real obstacle.

### The work, in order

1. **Confirm the capture** with the existing `clouds: …` field. `no clouds captured` means the hook
   is not firing; `9715 quads, colour=(…) offset=(…) cell=8.0` means the data is there.
2. **Emulate the buffer texture.** Upload the cells - three `int`s per quad, little-endian - as a
   one-row-per-thousand `R32_UINT` 2D texture (`CloudCapture.WIDTH = 1024`), and rewrite the shader
   before compiling:
   - `uniform isamplerBuffer CloudFaces;` -> `uniform isampler2D CloudFaces;`
   - `texelFetch(CloudFaces, i)` -> `texelFetch(CloudFaces, ivec2(i % W, i / W), 0)`
   with `W` a `#define`. `GlslPrep` already returns a string, so this is a substitution on its
   output, next to the existing `NO_CARDINAL_LIGHTING` defines.
3. **Fill the `CloudInfo` block** from `CloudCapture.info()`, as a std140 block of its own, in the
   same push path the sky disc uses.
4. **Draw** with `CoreGraphicsPipeline` topology `TRIANGLELIST`, no vertex buffer, one
   `drawIndexedPrimitives`-equivalent - SDL needs a vertex input description, so the shader must
   declare no attributes and the pipeline a zero-element input layout; check that SDL accepts it,
   because this is the piece that is unlike anything already built.
5. **Order and state**: clouds are drawn after terrain, with depth test on, depth write off, no
   culling (the shader's face winding is not ours to trust), and the frame's fog.

### Pass criterion

The `clouds:` line reports thousands of quads, the cloud texture is not required at all, and the
frame shows cloud geometry at cloud height that moves with the world when the camera turns.
Failure looks like: nothing drawn (pipeline refused the empty vertex input), or clouds drawn as a
solid slab (the cell fetch reading the wrong index).

### Risk

The empty-vertex-input pipeline is the unknown. If SDL refuses it, the fallback is to upload a
vertex buffer of `quadCount * 4` dummy vertices and draw with `gl_VertexID` semantics replaced by
an `VertexIndex` attribute - which is a bigger change and should be the second attempt, not the
first.

---

## Order

Clouds first. The capture is half-built and the data path is already logged, so the next run either
confirms it or says the hook is dead. Hitboxes second: they need a new capture and a way to turn the
overlay on, and their pipeline already exists.
