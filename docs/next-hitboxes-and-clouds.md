# Hitboxes and clouds: what to build next

Two pieces of the SDL_GPU backend were left after the particle work, and a third has been added
since: the in-hand item. It is now drawn — last in the frame, with the depth test off — and comes
out at the wrong place and size, because the placement vanilla applies is not in the matrix the
capture reads. Clouds are implemented and being verified; the gizmo lines that carry hitboxes now
reach the frame. Each section has the evidence that already exists and the pass criterion that
would tell success from a plausible-looking picture.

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

### What is drawn now

The lines reach the frame, and each of the four faults on the way is recorded in
`docs/sdlgpu-status.md`: the layout refused the format (so the batch never existed), the catch hid
it, the line program's `Normal` had no element to bind, and the index buffer was the quad pattern
drawn as a line list — that last one is why every box was a web of lines back to a single vertex.
`-PthermiteHitboxes` turns the overlay on from a flag, since F3+B is a keypress a run cannot press.
What is left is to check a box against the game's own window, box for box.

### Pass criterion

A frame with the overlay on shows the hitbox wireframes of the entities in view, at the entities'
positions, and the same frame with the overlay off shows none. A run that merely draws *a* line is
not a pass: the line has to be on the entity.

### Risk

The gizmo lists are per-frame and may be rebuilt while we read them. The capture must copy, not
hold references, exactly as `ParticleCapture` does.

---

## 2. Clouds: built, and not yet right (`CloudLayer`, `-PthermiteClouds`)

### What is measured

- `CloudRenderer.render` draws from its own buffers; nothing reaches the render-type funnel. It
  writes **three signed bytes per quad** - `cellX >> 1`, `cellZ >> 1`, direction and flags - and the
  pipeline declares the buffer texture as `TextureFormat.RED8I`. `quadCount` is `position / 3`.
- `CloudInfo` is a std140 block of ten floats: `CloudColor` (vec4 at 0), `CloudOffset` (vec3 at 16),
  `CellSize` (vec3 at 32). Measured in a run: `offset=(-9.2, 117.7, -10.7) cell=(12.0, 4.0, 12.0)`,
  colour `(1.00, 1.00, 1.00, 0.80)`, and the mesh spans **cellX, cellZ -86..86** (the world's cloud
  range, not the option's default).
- The fragment shader samples no texture at all: `vertexColor` times `1 - linear_fog_value(distance,
  0, FogCloudsEnd)`, with `FogCloudsEnd = 1024` from the frame's own fog block.
- The pipeline blends (`BlendFunction.TRANSLUCENT`), culls nothing, depth-tests and does not write
  depth.
- SDL_GPU has no buffer textures, **and refuses `SAMPLER` usage on any integer texture**:
  `'For any texture: usage cannot contain SAMPLER for textures with an integer format'`
  (`SDL_CreateGPUTexture`, `SDL_gpu.c:1283`).

### What is built

`CloudCapture` records the cells and the block from the game's own renderer. `CloudLayer` decodes
the cells in Java (the corner table, the face colours, the fog), builds a vertex buffer of
`quads * 4` position-and-colour vertices, and draws it indexed through `core/position_color`, after
the terrain and before the weather and entities. The numbers are vanilla's; the shader is a plain
one. `-PthermiteClouds` turns it on.

### What is wrong

The mesh draws, but only a hairline of it lands on screen. The last measurement is the one to
continue from, because it separates the two possibilities:

```
Thermite: cloud frustum — 18499 of 38312 vertices in front of the camera, 0 on screen, first none
Thermite: cloud frustum — 37809 of 38268 vertices in front of the camera, 247 on screen,
  first screen (802, 459), depth 0.998, colour (0.70, 0.70, 0.70, 0.76)
```

Almost the whole mesh is inside the *camera* and outside the *frame*, and the vertices that are on
screen sit at depth 0.998 - against the far plane. Either the model-view is not the one the frame
was drawn with, or the offset belongs to a different frame's cells than the ones being drawn (the
cells are captured on `buildMesh`, which runs every few frames, while the block is rewritten every
frame).

### The work, in the order it should be attempted

1. **Use the frame's own matrices for the clouds, not `SkyLayer.rotationOnly(frame)`.** Print the
   model-view the terrain pass pushes and the one the cloud pass pushes side by side; they are both
   the camera's, and one of them is not what this pass assumes.
2. **Pin the block to the cells.** Capture the `CloudInfo` block *at the same moment* as the cells
   (`CloudRenderer.render`'s `buildMesh` call), not per frame; a mesh drawn with a newer offset is a
   mesh at the wrong distance.
3. **Only then** consider going back to vanilla's own `core/rendertype_clouds` shader, for which the
   remaining untried path is a **`readonly buffer` storage buffer** (`std430 int cells[]`,
   `SDL_GPU_BUFFERUSAGE_GRAPHICS_STORAGE_READ`, `numStorageBuffers` from the reflection) - that is
   the faithful replacement for a buffer texture, and it needs a storage-buffer binding on the
   render pass, which the backend does not have yet.

### Pass criterion

`cloud frustum` reports most of the mesh on screen when the camera looks up, and the frame shows
the same cloud sheet the game's own window shows in the corresponding frame
(`run/thermite-gl-frame.png`, written at the same moment).

---

## 3. The in-hand item, and where it draws

### What we know

- What a hand batch is made of is settled. The held item arrives as
  `item_entity_translucent_cull` at pitch 36 (`Position/FLOAT3, Color/UBYTE4, UV0/FLOAT2,
  UV1/SHORT2, UV2/SHORT2, Normal/BYTE3`), `items.png` for its texture and `Sampler2` (the lightmap)
  for its light, 536 vertices per batch; the arm arrives as `entity_translucent`, 48 vertices. The
  shader still warns `Output of vertex shader 'texCoord1' not read by fragment shader`, which is a
  property of vanilla's own item shader rather than a fault here.
- Draw order is wrong independently of that. Vanilla renders the hand *last*, in
  `GameRenderer.render`, and immediately before it clears the main render target's **depth**
  texture to 1.0 (`CommandEncoder.clearDepthTexture(depth, 1.0)` at `GameRenderer.render`, four
  instructions before `renderItemInHand`). So the hand is drawn after `renderLevel` - which
  includes the clouds, the weather and the particles - and against a depth buffer with nothing in
  it. Here it is drawn with the entities, before the particles and against the world's depth
  buffer, which is why the terrain covers it.

### The work, in order

1. **Draw the hand after everything else**, as the last thing in the frame before the HUD. Done.
2. **Give it vanilla's depth buffer.** Either end the world pass and begin a second one that loads
   colour and clears depth, or draw the hand with the depth test off - the second is cheaper and
   is only wrong for the hand's own self-occlusion, which a block in hand does show. Done, with
   the second.
3. **Put it where vanilla puts it.** The remaining fault, described below.

### What is done, and what is not

`ItemInHandRenderer.renderHandsWithItems` is marked by a mixin, batches captured inside it carry a
hand flag, and `EntityLayer.drawHand` draws them after everything else with the depth test off (a
render pass here cannot re-clear the depth buffer mid-frame). That is the ordering half.

The delivery half is done too, and the earlier reading of it was wrong:

- The held item **does** reach the hand window. Every hand render creates
  `item_entity_translucent_cull` batches of 536 vertices — four per presented frame — and the arm
  arrives as 48 vertices of `entity_translucent`. `SubmitNodeCollector.submitItem` is what vanilla
  does, but the executor that builds the geometry runs while the capture's flag is still set.
  What was missing was never the batch; it was the queue.
- Two faults kept the batches out of the queue, and both were silent: `layoutIgnoring` appended an
  offset for the element it dropped, so `Layout` refused the description; and the catch in
  `EntityCapture.observe` swallowed the exception. The batch was counted as captured, never
  queued, and the progress line read `hand 2655 calls / 0 in frame` honestly and uselessly.
- With the layout fixed, the item and line programs still could not build a pipeline, because both
  declare `Normal` and the layout dropped it. Three bytes are bound as four now. The frame shows
  the result: `hand 1107 calls / 1 in frame`, `entities 1/15 batches`, and the written frame
  contains the arm and the item — dark, and far too large, but present. The F3+B gizmo lines draw
  too, for the first time.

The remaining fault is the **pose**, and the numbers say what it is:

- The first hand vertex reads `(-0.877, -1.543, 0.192)`, and the batch's own model-view is the
  camera's rotation with **no translation**: `[-0.326, 0.069, 0.943; 0, 0.997, -0.073; -0.945,
  -0.024, -0.325]`. Baking it puts the first vertex at NDC `(0.10, -2.60)` — off the bottom of the
  frame — while the rest of the model stretches across it, because a model built for a scale of
  0.4 and a corner placement is being drawn at unit scale at the origin.
- So the placement vanilla applies to a first-person item — `translate(±0.56, -0.52, -0.72)` then
  `rotateY(-45°)` and `scale(0.4)` in `ItemInHandRenderer`, plus the equip/bob/swing swings — is
  not in the matrix this capture reads. It is in the submit's own `pose`, which
  `SubmitNodeStorage.ItemSubmit` carries and `ItemFeatureRenderer` applies when it draws.

### What the executor said, and what it settled

The hook is in: `ItemFeatureRendererMixin` redirects the executor's one `ItemRenderer.renderItem`
call and reads the submit's `displayContext()` and pose. Three facts came out of it.

- The context is exactly the statement the capture needed: `FIRST_PERSON_RIGHT_HAND` for a held
  item, `GROUND` / `FIXED` for anything else. `nearOrigin` is now the third answer, not the first.
- The pose is **already in the vertices**: `ItemRenderer` multiplies it in, which is why the item
  arrives at `(0.787, -1.156, -0.476)` — bottom right, an arm's length in front.
- So the transform to draw with is the identity, and baking the model view the capture records is
  what rotated a correct model by the camera. The spear was on the wrong side and swung the wrong
  way because of it. Drawn with the identity it sits on the right, tip up, the same shape as the
  game's own frame.

Its z is decided per batch now, because the two hand paths disagree: the arm arrives +z forward and
the item -z forward, and the mean z of the batch says which (`hand orientation — ... mean z -0.200,
so kept as -z forward`).

What is left: the hand is dark, and its exact position is a few pixels off the game's. The lighting
is the place to look first — `bake` shades from the normal and multiplies the colour, and vanilla's
item shader multiplies by a lightmap texel as well.

### Pass criterion

A sword in hand is drawn over the terrain and over the particles, at the same screen position and
with the same texture as the game's own window, and a block in hand still shows its own faces in
the right order.

---

## 4. Open, in the order they were reported

Four things a player sees that are not yet explained. Each has the measurement that exists,
so the next session starts from data rather than from the report again.

### The sun is a bright square, not a disc

The sprite itself is a disc: `run/thermite-celestial-sun.png`, written from the game's own
resource, is a soft disc on black, and `sun.png` is a 32x32 palette PNG whose palette runs from
`(255, 255, 217)` at the centre to `(0, 0, 0)` at the corner. So the square is in the draw. It is
not the mip chain - six levels of that sprite do average to one texel, and the chain is gone now,
and the square remains. Next suspects, in order: the sampler bound for the sprite (a wrong
texture would give a white quad, which is what it looks like), and the UVs of the sun quad
(`SkyLayer.quad`).

### Closed: clouds are slow to re-render when the camera moves

It was not the rebuild. `CloudCapture.cells()` hands out a new array when the game rebuilds its own
mesh, and that happens at a cell boundary, not per frame: 2043 preparations produced 5 new arrays,
and 5 rebuilds either way, over 963 presented frames (`clouds: drawn 963 frames, 10176 quads last,
rebuilt 3 of 963 preparations` in one progress line). The error was the `CloudOffset` - the grid
origin - baked into the vertices when the mesh was built. The game rewrites that offset every frame
because it is the camera's motion within its own cell, so a baked one drags the sheet along with the
player and drops it back twelve blocks at each crossing. The vertices now hold cell coordinates
only; the model view is `R * translate(this frame's offset)`, and the startup check scores that
against the baked vertex (1.9e-06 apart) and against the same cloud from two positions in a cell
(12.0 blocks against -5.75 for the stale origin).

### The cloud mesh is still re-packed at every cell boundary

Recorded from a reader's note, and true of the game's own path: in vanilla, crossing a cloud cell
boundary makes `CloudRenderer.buildMesh` regenerate every cell on the CPU - 10,296 quads, 41,184
vertices, a megabyte of buffer - and re-upload it. The note's fix is the one this renderer already
takes for the *other* half of the same problem: upload the grid once and pass the camera-relative
X/Z scroll as a uniform. That is what `CloudLayer.draw` does now - the vertices hold cell
coordinates and the grid origin is `R * translate(offset)` in the model view - so a camera moving
*within* a cell costs no rebuild at all, and the measured run shows it: 2 rebuilds in 7,563
preparations (`clouds: drawn 7563 frames, 10164 quads last, rebuilt 2 of 7563 preparations`).

What is left is the rebuild that a boundary still causes, and it is a different cost: not a frame
cost but a hitch, one re-pack of ~10,176 quads and two new buffers (vertex and index) on the frame
the boundary is crossed. Three ways to remove it, cheapest first:

1. **Time it before touching it.** Done, and it is one log line per rebuild: `prepare` now measures
   the pack and the upload apart and prints both, with the vertex bytes, beside the geometry report.
   The next run's `Thermite: cloud quads — ... (10176 quads packed in X ms, uploaded in Y ms, 1113
   KiB)` is the number that decides whether items 2 and 3 are worth writing.
2. **Keep the index buffer.** `SdlGpuQuadIndex.expand` re-generates the same 0,1,2/2,3,0 pattern for
   every quad on every rebuild; its length only changes when the quad count does.
3. **Ring update.** Build the grid with one cell of slack on each side and, on a boundary, rewrite
   only the row and column that changed instead of all of it. That is the note's static-buffer idea
   taken all the way, and it needs the capture to say *which* cells changed rather than handing out
   a new array - the comparison `CloudLayer.sameCells` already does content-wise would have to
   become a diff.

### One near cloud still draws faces the game's frame does not

With the cull and the depth write in place, the same frame from both renderers agrees on the sun's
glow, on the cloud edges and on the sky where the white slab used to be - except on the nearest
cloud at the bottom of the frame, where our faces are darker than the game's. `buildExtrudedCell`
emits, per cell, an up face unless the camera is below the layer, a down face unless it is above,
side faces only on the far half of the grid and only where the neighbour is empty, and all six faces
with flag 16 for the 3x3 cells around the camera. Those flag-16 faces are the "inside" ones the
shader reverses the winding of, and they are the first thing to count: the capture already logs a
histogram of `flags & 7` and could log `flags & 16` beside it.

### Closed: there is no hurt tint to draw

Vanilla 1.21.11 has no full-screen damage flash. Asked of the client jar rather than of memory:
`hurtTime`, `hurtDuration` and `hurtDir` are read in exactly two places that draw anything -
`GameRenderer.bobHurt`, which tilts the camera, and `LivingEntityRenderer`, which tints the entity's
own texture - and `Gui` contains no reference to any of them. What `Gui.renderCameraOverlays` draws
is the vignette (`misc/vignette.png`, from `vignetteBrightness`), the portal, the nausea swirl, the
powder-snow outline and a piece of equipment's camera overlay. The language file's only
damage-related option is `options.damageTiltStrength`, "the amount of camera shake caused by being
hurt". The tilt is in the frame's own view matrix, which the window draws from, so the feedback the
game gives is already there; adding a red quad would be a difference from vanilla, not a fix.

### Closed: some entities were black - a spider, the wind charge in hand

Neither the vertex colour nor the lightmap: the transparent texels of the entity's own texture.
`core/entity.fsh` writes `if (color.a < ALPHA_CUTOUT) discard;` inside `#ifdef ALPHA_CUTOUT`, and the
entity program was compiled with `NO_CARDINAL_LIGHTING` alone, so nothing discarded and every
transparent texel painted its own RGB - black, since that is what an unused texel holds. The item
and particle shaders hard-code the same discard, which is why only the entity program was affected.
The define is now passed, and the compiled module is asked rather than the source: 1
`OpKill`/`OpTerminateInvocation` for `core/entity`, 1 for the item program, 1 for the particle
program, and 0 for `core/rendertype_lines`, which never discards.

## Order

Clouds first - built, and wrong in the way section 2 describes; the next attempt starts from the
frustum count. The hand next, because it is what the player looks at and because it needs a change
to the frame's pass structure that the clouds do not. Hitboxes last: they need a new capture and a
way to turn the overlay on, and their pipeline already exists.
