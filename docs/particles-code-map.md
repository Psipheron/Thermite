# Particle rendering: where every piece lives

Every excerpt below is verbatim from the working tree, with its path and line range above
it. Line numbers are 1-based and inclusive. Grouped by the path a particle takes: capture
-> queue -> bake -> pipeline -> draw, then the diagnostic that spawns them and the
shaders they are drawn with.

## 1. The capture: the game's own quad maths

The particles never reach `RenderType.draw`. `ParticleEngine.extract` fills a `QuadParticleRenderState` per layer, and `ParticleFeatureRenderer` renders it. The capture calls the state's own `renderRotatedQuad` with a `VertexConsumer` of ours, so the quad maths is the game's, not a copy.

### `src/client/java/dev/thermite/ParticleCapture.java:1-150`

The capture itself: layout, the sink, and the harvest-time camera rotation.

```java
package dev.thermite;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexConsumer;

import dev.thermite.sdl.SdlGpuVertexFormat;

import net.minecraft.client.particle.SingleQuadParticle;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Copies the particles the game is about to draw, from the path they actually take.
 *
 * <p>Particles are not drawn through {@code RenderType.draw}: {@code ParticleEngine.extract}
 * fills a {@code QuadParticleRenderState} with a {@code float[]} and an {@code int[]} per
 * particle, and {@code ParticleFeatureRenderer} writes those into a ring buffer and draws
 * them through a {@code RenderPass}. There is no {@code MeshData} to copy and no render type
 * to match, which is why a capture hooked on the render-type funnel saw nothing at all.
 *
 * <p>What that state does have is {@code renderRotatedQuad}: given one particle's twelve
 * floats and its packed light and colour, it writes four vertices to a
 * {@code VertexConsumer}. This hands it a consumer that writes the particle layout, so the
 * quads are the game's own — the maths is called, not reimplemented.
 */
public final class ParticleCapture {

    /** Block format without Normal, which is what the particle shader samples. */
    static final SdlGpuVertexFormat.Layout LAYOUT = SdlGpuVertexFormat.Layout.of(
            new SdlGpuVertexFormat.Element("Position", SdlGpuVertexFormat.BufferType.FLOAT, 3),
            new SdlGpuVertexFormat.Element("UV0", SdlGpuVertexFormat.BufferType.FLOAT, 2),
            new SdlGpuVertexFormat.Element("Color", SdlGpuVertexFormat.BufferType.UBYTE, 4),
            new SdlGpuVertexFormat.Element("UV2", SdlGpuVertexFormat.BufferType.SHORT, 2));

    private ParticleCapture() {}

    /** One layer's particles, as the vertices the game would have drawn. */
    public record Layer(byte[] vertices, int vertexCount) {}

    /** What the harvest does with each layer it is handed. */
    public interface Sink {
        /** Returns where to write {@code particles} quads, or null to skip the layer. */
        QuadSink begin(SingleQuadParticle.Layer layer, int particles);

        void end(SingleQuadParticle.Layer layer, QuadSink sink, int particles) throws Throwable;
    }

    /**
     * Writes vertices, one after another, in {@link #LAYOUT}.
     *
     * <p>{@code renderRotatedQuad} calls {@code addVertex}, {@code setUv}, {@code setColor}
     * and {@code setLight} per vertex, in that order, so the cursor can advance on
     * {@code addVertex}. The two methods it never calls throw rather than writing zeros: a
     * future caller that needs them should say so, not draw a quad from stale state.
     */
    public static final class QuadSink implements VertexConsumer {

        private final Arena arena = Arena.ofConfined();
        private final MemorySegment data;
        private final int pitch;
        private int cursor;

        public QuadSink(int particles) {
            this.pitch = LAYOUT.pitch();
            this.data = arena.allocate((long) particles * 4 * pitch);
        }

        /** The vertices written so far, copied out of the confined arena. */
        public byte[] copy(int particles) {
            byte[] out = new byte[particles * 4 * pitch];
            for (int i = 0; i < out.length; i++) {
                out[i] = data.get(ValueLayout.JAVA_BYTE, i);
            }
            return out;
        }

        public void release() {
            arena.close();
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            data.set(ValueLayout.JAVA_FLOAT, cursor, x);
            data.set(ValueLayout.JAVA_FLOAT, cursor + 4L, y);
            data.set(ValueLayout.JAVA_FLOAT, cursor + 8L, z);
            cursor += pitch;
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            data.set(ValueLayout.JAVA_FLOAT, cursor - pitch + 12L, u);
            data.set(ValueLayout.JAVA_FLOAT, cursor - pitch + 16L, v);
            return this;
        }

        @Override
        public VertexConsumer setColor(int red, int green, int blue, int alpha) {
            long at = cursor - pitch + 20L;
            data.set(ValueLayout.JAVA_BYTE, at, (byte) red);
            data.set(ValueLayout.JAVA_BYTE, at + 1, (byte) green);
            data.set(ValueLayout.JAVA_BYTE, at + 2, (byte) blue);
            data.set(ValueLayout.JAVA_BYTE, at + 3, (byte) alpha);
            return this;
        }

        @Override
        public VertexConsumer setColor(int packed) {
            return setColor((packed >> 16) & 0xFF, (packed >> 8) & 0xFF, packed & 0xFF,
                    (packed >> 24) & 0xFF);
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            data.set(ValueLayout.JAVA_SHORT, cursor - pitch + 24L, (short) u);
            data.set(ValueLayout.JAVA_SHORT, cursor - pitch + 26L, (short) v);
            return this;
        }

        @Override
        public VertexConsumer setLight(int packedLight) {
            // Vanilla's own split: block light in the low half, sky light in the high half.
            return setUv2(packedLight & 0xFFFF, packedLight >> 16 & 0xFFFF);
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            throw new UnsupportedOperationException("particle quads have no overlay");
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            return this;
        }

        @Override
        public VertexConsumer setLineWidth(float width) {
            throw new UnsupportedOperationException("particle quads have no line width");
        }
    }

    /**
     * The camera's rotation at the moment the quads were built, as a 4x4 matrix.
     *
     * <p>Not the pass's model-view: during the particle pass that is the pass's own identity,
     * which says nothing about where the camera was pointing. The captured quads are written
     * in the camera frame of the moment they were built, so the draw has to undo exactly that
     * rotation and apply the current one - otherwise the particles behave as if they were
```

### `src/client/java/dev/thermite/mixin/QuadParticleRenderStateMixin.java:1-69`

The mixin that exposes the state's private storage and calls renderRotatedQuad.

```java
package dev.thermite.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;

import dev.thermite.ParticleCapture;
import dev.thermite.ParticleQuads;
import dev.thermite.ParticleStorage;

import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.QuadParticleRenderState;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Map;

/**
 * Hands the particle state's own quads to the capture.
 *
 * <p>The state holds, per layer, a {@code Storage} with a {@code float[]} and an
 * {@code int[]} per particle, and the quad maths lives in its {@code renderRotatedQuad}. Both
 * are private or protected, so this exposes one method that walks the map and calls them with
 * a consumer the capture supplies - the vertices then come from the game's code, not from a
 * copy of it kept in sync by hand.
 */
@Mixin(QuadParticleRenderState.class)
public abstract class QuadParticleRenderStateMixin implements ParticleQuads {

    @Shadow
    @Final
    private Map<SingleQuadParticle.Layer, ?> particles;

    @Shadow
    protected abstract void renderRotatedQuad(VertexConsumer consumer, float f0, float f1,
                                              float f2, float f3, float f4, float f5, float f6,
                                              float f7, float f8, float f9, float f10, float f11,
                                              int light, int colour);

    private static final java.util.Set<String> REPORTED = new java.util.HashSet<>();

    @Override
    public void thermite$harvest(ParticleCapture.Sink sink) throws Throwable {
        if (REPORTED.add("harvest " + particles.size())) {
            StringBuilder text = new StringBuilder();
            for (Map.Entry<SingleQuadParticle.Layer, ?> e : particles.entrySet()) {
                text.append(((ParticleStorage) e.getValue()).count()).append(' ');
            }
            org.slf4j.LoggerFactory.getLogger("thermite")
                    .info("Thermite: particle harvest — {} layer(s), counts {}", particles.size(),
                            text);
        }
        for (Map.Entry<SingleQuadParticle.Layer, ?> entry : particles.entrySet()) {
            ParticleStorage storage = (ParticleStorage) entry.getValue();
            int count = storage.count();
            if (count <= 0) {
                continue;
            }
            ParticleCapture.QuadSink target = sink.begin(entry.getKey(), count);
            if (target == null) {
                continue;
            }
            storage.forEachParticle((f0, f1, f2, f3, f4, f5, f6, f7, f8, f9, f10, f11, light,
                            colour) -> renderRotatedQuad(target, f0, f1, f2, f3, f4, f5, f6, f7,
                            f8, f9, f10, f11, light, colour));
            sink.end(entry.getKey(), target, count);
        }
    }
}
```

### `src/client/java/dev/thermite/mixin/ParticleFeatureRendererMixin.java:1-68`

Where the harvest is triggered: the render call particles actually take.

```java
package dev.thermite.mixin;

import dev.thermite.EntityCapture;
import dev.thermite.ParticleCapture;
import dev.thermite.ParticleQuads;

import net.minecraft.client.renderer.SubmitNodeCollection;
import net.minecraft.client.renderer.state.QuadParticleRenderState;
import net.minecraft.client.renderer.feature.ParticleFeatureRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Field;
import java.util.List;

/**
 * Finds out where particles are drawn, since they are not where everything else is.
 *
 * <p>Every other kind of geometry reaches the GPU through {@code RenderType.draw}, and the
 * capture hooks that. Thirty-two spawned particles produced no batch there at all, so they
 * take this path instead: {@code ParticleEngine.extract} builds a
 * {@code ParticlesRenderState}, which submits {@code ParticleGroupRenderState}s to a
 * {@code SubmitNodeCollection}, which this renderer draws. Nothing here is modified: the
 * group states are counted and their classes printed once, so the next step is written in
 * the log rather than guessed at.
 */
@Mixin(ParticleFeatureRenderer.class)
abstract class ParticleFeatureRendererMixin {

    @Inject(method = "render", at = @At("HEAD"))
    private void thermite$captureParticles(SubmitNodeCollection collection, CallbackInfo ci) {
        EntityCapture.describeParticleGroups(collection);
        for (Object group : collection.getParticleGroupRenderers()) {
            if (!(group instanceof QuadParticleRenderState state)) {
                continue;
            }
            try {
                ((ParticleQuads) (Object) state).thermite$harvest(
                        new ParticleCapture.Sink() {
                            @Override
                            public ParticleCapture.QuadSink begin(
                                    net.minecraft.client.particle.SingleQuadParticle.Layer layer,
                                    int particles) {
                                return new ParticleCapture.QuadSink(particles);
                            }

                            @Override
                            public void end(
                                    net.minecraft.client.particle.SingleQuadParticle.Layer layer,
                                    ParticleCapture.QuadSink sink, int particles) {
                                try {
                                    EntityCapture.acceptParticles(sink.copy(particles),
                                            particles * 4, layer.textureAtlasLocation(),
                                            "particle " + layer.textureAtlasLocation().getPath());
                                } finally {
                                    sink.release();
                                }
                            }
                        });
            } catch (Throwable t) {
                EntityCapture.particleFailed(String.valueOf(t));
            }
        }
    }
}
```

### `src/client/java/dev/thermite/ParticleStorage.java:1-17`

The interface the package-private storage implements so it can be walked.

```java
package dev.thermite;

import net.minecraft.client.renderer.state.QuadParticleRenderState;

/**
 * The two methods the capture needs from a particle layer's storage.
 *
 * <p>{@code QuadParticleRenderState$Storage} is package-private, so it cannot be named as a
 * type here. A mixin makes it implement this interface, and the methods are the class's own
 * — nothing is shadowed or reimplemented.
 */
public interface ParticleStorage {

    int count();

    void forEachParticle(QuadParticleRenderState.ParticleConsumer consumer);
}
```

### `src/client/java/dev/thermite/ParticleQuads.java:1-15`

The hook the mixin implements.

```java
package dev.thermite;

import dev.thermite.ParticleCapture;

/**
 * The particle state's quads, reachable from another mixin.
 *
 * <p>A mixin class is not a type the target class can be cast to - the attempt fails at
 * apply time with "unable to find corresponding type", because the cast is compiled into the
 * *other* class. An interface the mixin implements is.
 */
public interface ParticleQuads {

    void thermite$harvest(ParticleCapture.Sink sink) throws Throwable;
}
```

## 2. The queue: how a particle layer becomes a batch

A batch carries its vertices, an optional matrix, and a `Kind`. For particles the kind decides the program, the layout and the transform.

### `src/client/java/dev/thermite/EntityCapture.java:240-280`

`queueParticleLayer`: the batch as it is queued, including the harvest rotation.

```java
     */
    private static final java.util.Set<String> PARTICLE_FAILURES =
            Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    /** A particle layer that could not be captured, named once so it is a log line. */
    public static void particleFailed(String reason) {
        if (PARTICLE_FAILURES.add(reason)) {
            LOG.warn("Thermite: particle capture failed — {}", reason);
        }
    }

    private static final java.util.Set<String> PARTICLE_LOGGED =
            Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    public static void acceptParticles(byte[] vertices, int vertexCount, Identifier atlas,
                                       String name) {
        if (PARTICLE_LOGGED.add(name)) {
            java.nio.FloatBuffer f = ByteBuffer.wrap(vertices, 0, Math.min(28, vertices.length))
                    .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
            LOG.info("Thermite: particle layer {} — {} vertices, first at ({}, {}, {}), uv ({}, "
                    + "{})", name, vertexCount, f.get(0), f.get(1), f.get(2), f.get(3), f.get(4));
        }
        if (PENDING.size() >= MAX_PENDING) {
            PENDING.clear();
        }
        // The matrix the harvest ran under, kept so the draw can undo it. Particle vertices
        // are written in the coordinate frame of whatever pass built them, and that frame is
        // not necessarily the frame the window draws: the quads then land in the right shape
        // and the wrong place. world = inverse(harvest) * p, view = frame * world.
        PENDING.add(new Batch(vertices, vertexCount, null, false, vertexCount / 4 * 6,
                ParticleCapture.harvestRotation(), name, atlas, ParticleCapture.LAYOUT, Kind.PARTICLE,
                System.nanoTime()));
    }

    /**
     * Takes this frame's batches and clears the queue. Batches the game has stopped
     * submitting — a paused game, a level unload — are dropped rather than drawn.
     */
    static List<Batch> take() {
        List<Batch> batches;
        synchronized (PENDING) {
```

### `src/client/java/dev/thermite/EntityCapture.java:308-345`

`kind()`: which shader pair a render type maps to.

```java
    private static Kind kind(RenderType type) {
        var pipeline = type.pipeline();
        if (pipeline == null) {
            return null;
        }
        String shader = String.valueOf(pipeline.getVertexShader());
        if (shader.endsWith("core/entity")) {
            return Kind.ENTITY;
        }
        if (shader.endsWith("core/rendertype_item_entity_translucent_cull")) {
            return Kind.ITEM;
        }
        if (shader.endsWith("core/rendertype_lines")) {
            return Kind.LINES;
        }
        if (shader.endsWith("core/particle") && !shortName(String.valueOf(type)).startsWith("weather")) {
            return Kind.PARTICLE;
        }
        return null;
    }

    /**
     * The batch's vertex layout, dropping Minecraft's packed normal when SDL cannot take it.
     *
     * <p>{@code Position, Color, UV0, UV1, UV2, Normal} is the item-entity format at pitch
     * 36, and {@code Normal} is three {@code BYTE}s - a component count SDL does not have.
     * That is what threw "BYTE has no 3-component SDL format" and cost the thrown items
     * their batch: an ender pearl, a snowball, a splash potion and an arrow all draw
     * through {@code core/rendertype_item_entity_translucent_cull}, so all of them were
     * missing for the same line of code.
     *
     * <p>Dropping the element is right here rather than merely tolerable: the entity
     * programs are compiled with {@code NO_CARDINAL_LIGHTING}, so they declare no
     * {@code Normal} at all and the input could not be bound if it were described. The
     * lines program does declare it and reads it as zero, which only narrows its lines.
     */
    private static SdlGpuVertexFormat.Layout layout(
            com.mojang.blaze3d.vertex.VertexFormat format, Kind kind) {
```

## 3. The bake: where in space a particle quad is drawn

This is the part that has been wrong most often. The quads are written in the camera frame of the moment they were built; `PARTICLE_TO_VIEW` and `particleMatrix` decide how that becomes the frame's view space.

### `src/client/java/dev/thermite/EntityLayer.java:555-640`

The particle flags and the axis matrix: light forcing, depth, solid-texture scaffold, and `PARTICLE_TO_VIEW`.

```java
     * {@code texelFetch(Sampler2, UV2 / 16, 0)}. If the lightmap lookup is what is turning a
     * correctly placed, opaque, textured quad into nothing, forcing the UV2 coordinates shows
     * it - and shows it without touching the pipeline, the texture or the geometry.
     */
    private static final boolean FORCE_PARTICLE_LIGHT =
            Boolean.parseBoolean(System.getProperty("thermite.particleLight", "true"));

    /**
     * Whether a particle quad is already in view space when it is captured.
     *
     * <p>Its box reading {@code [-493, -122358, 37661, 920]} - a screen a hundred times too
     * tall - is one measurement that a transform has been applied twice. This flag draws
     * the same quads with the identity instead, so "the quads are in the wrong place" and
     * "the quads are not drawn at all" can be told apart by looking at one frame.
     */
    /**
     * Whether particle quads are depth tested against the world.
     *
     * <p>They should be: a flame inside a block is hidden by that block. This exists because
     * "they vanish when I look below the horizon" has two readings - the depth test doing its
     * job, or the depth of a rotated quad being wrong - and turning the test off tells them
     * apart in one frame. Nothing in the sky writes depth: the fill, the disc and the discs are
     * all created with depthWrite and depthTest false.
     */
    private static final boolean PARTICLE_DEPTH =
            Boolean.parseBoolean(System.getProperty("thermite.particleDepth", "true"));

    /**
     * The frame the particle capture writes in, mapped to this projection's frame.
     *
     * <p>A burst spawned three blocks in front of the eye comes out of the capture at
     * {@code (1.83, 0.68, 1.63)} - z positive - while this projection looks down negative z.
     * The capture's frame has its forward axis the other way round, so every quad was drawn
     * behind the camera: visible only when the view was turned away from it, gone as the
     * camera pitched, and edge-on (facing 0.002) for the same reason. One z flip is the whole
     * correction, and culling is off for particles, so the mirror costs no faces.
     */
    private static final float[] PARTICLE_TO_VIEW = {
            -1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, -1f, 0f,
            0f, 0f, 0f, 1f};

    /** The scaffold for "is it UV0 or is it the geometry": one texel of an opaque texture. */
    private static final boolean PARTICLE_SOLID =
            Boolean.parseBoolean(System.getProperty("thermite.particleSolid", "false"));

    private static final boolean PARTICLE_VIEW_SPACE =
            Boolean.parseBoolean(System.getProperty("thermite.particleViewSpace", "true"));

    private static final java.util.Set<String> PACKED_LOGGED = new java.util.HashSet<>();

    /** Writes {@code UV2 = (240, 240)} into every vertex of a particle batch. */
    private static void forceFullLight(byte[] vertexData, int offset, EntityCapture.Batch batch) {
        int pitch = batch.layout().pitch();
        for (int v = 0; v < batch.vertexCount(); v++) {
            int at = offset + v * pitch + 24;
            vertexData[at] = (byte) 240;
            vertexData[at + 1] = 0;
            vertexData[at + 2] = (byte) 240;
            vertexData[at + 3] = 0;
        }
    }

    /** The first {@code length} bytes of {@code data} as hex, so a shift is visible. */
    private static String hex(byte[] data, int offset, int length) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < length; i++) {
            text.append(String.format("%02x", data[offset + i] & 0xFF));
            if (i % 4 == 3) {
                text.append(' ');
            }
        }
        return text.toString();
    }

    /** The frame's world viewport, in pixels: x, y, width, height. */
    private static int[] viewport(FrameState.Frame frame) {
        return new int[] {0, 0, frame.windowWidth(), frame.windowHeight()};
    }

    /**
     * Logs, once per render type and texture, where that batch lands on screen — the
     * bounding box of its baked vertices projected through the frame's own matrix and
     * viewport. "An entity is drawn" and "the entity is where vanilla put it" are
     * different claims, and a box tells them apart without looking at two pictures and
```

### `src/client/java/dev/thermite/EntityLayer.java:640-760`

`particleMatrix`, `inverseRigid`, `multiply`: undo the harvest rotation, apply the current one, then the axes.

```java
     * different claims, and a box tells them apart without looking at two pictures and
     * guessing.
     */
    private void reportBoxes(FrameState.Frame frame, byte[] vertexData, List<Packed> packed) {
        for (Packed entry : packed) {
            EntityCapture.Batch batch = entry.batch();
            String key = batch.renderType() + " " + batch.texture();
            boolean particle = batch.kind() == EntityCapture.Kind.PARTICLE;
            // Every particle batch, not one per name: the two layers share a name and a
            // texture, and logging only the first hid the fact that one of them was the
            // four-vertex layer whose box was degenerate.
            boolean first = particle
                    ? PACKED_LOGGED.add("box " + entry.byteBase() + " " + batch.vertexCount())
                    : reportedBoxes.add(key);
            if (first && reportedBoxes.size() < 64) {
                if (particle) {
                    try {
                        float dot = facingValue(vertexData, entry);
                        if (dot < minFacing) {
                            minFacing = dot;
                        }
                    } catch (Throwable ignored) {
                        // a facing that cannot be computed is not a frame to lose
                    }
                }
                if (particle && PACKED_LOGGED.add("normal " + batch.vertexCount())) {
                    // Whether a quad faces the camera, as a number: the normal of its three
                    // baked positions against the view direction. Near zero means edge-on, and
                    // an edge-on quad is invisible however much geometry is in the buffer.
                    log.info("Thermite: particle facing — {}", facing(vertexData, entry));
                }
                if (particle) {
                    var player = Minecraft.getInstance().player;
                    log.info("Thermite: particle draw — {}, pitch {}, box {}", batch.vertexCount(),
                            player == null ? "?" : player.getXRot(),
                            box(vertexData, entry, frame));
                }
                if (particle && PACKED_LOGGED.add("space " + batch.vertexCount())) {
                    var player = Minecraft.getInstance().player;
                    log.info("Thermite: particle space — first position {}, player at {}",
                            positions(vertexData, entry),
                            player == null ? "no player"
                                    : player.getX() + " " + player.getY() + " " + player.getZ());
                }
                log.info("Thermite: entity {} — {}, viewport box {} {} {}{}{}", batch.renderType(),
                        batch.texture(), box(vertexData, entry, frame),
                        "vertices " + batch.vertexCount(), "bytes " + entry.byteBase(),
                        particle ? "positions " + positions(vertexData, entry) : "",
                        " first vertex " + firstVertex(vertexData, entry));
            }
        }
    }

    /**
     * The first baked vertex, attribute by attribute.
     *
     * <p>A batch that draws black has three candidates and this tells them apart without
     * another run: {@code UV0} says whether the right part of the texture is being asked
     * for, {@code Color} whether the vertex colour has been zeroed, and {@code UV2} whether
     * the lightmap is being asked for a texel that is black.
     */
    /**
     * The matrix that takes a particle vertex into this frame's view space.
     *
     * <p>The capture writes vertices in the frame of the pass that built them, and says which
     * frame that was. When it is the same as the frame being drawn the answer is the identity -
     * the two cancel - but when it is not, the quads land in the right shape at the wrong
     * place, which is "the particles are drawn somewhere else than in OpenGL". So the bake is
     * {@code frame * inverse(harvest)}, and the identity falls out of it when they agree.
     */
    private static float[] particleMatrix(EntityCapture.Batch batch, FrameState.Frame frame) {
        float[] harvest = batch.modelView();
        if (harvest == null) {
            return WholeViewScene.IDENTITY;
        }
        // The quads are written in the camera frame of the moment they were built, so the
        // draw undoes that rotation and applies the camera's current one. Without it they
        // behave like a decal on the window and turn twice as far as the world.
        float[] current = new float[16];
        try {
            var camera = net.minecraft.client.Minecraft.getInstance().gameRenderer
                    .getMainCamera();
            new org.joml.Matrix4f().rotation(camera.rotation()).get(current);
        } catch (Throwable t) {
            return PARTICLE_TO_VIEW;
        }
        float[] delta = multiply(current, inverseRigid(harvest));
        // Kept for the progress line: the angle between the harvest rotation and the draw one.
        // If this stays at zero while the camera turns, the capture is not stale and the
        // rotation compensation cannot be what moves the quads.
        lastDeltaYaw = (float) Math.toDegrees(Math.atan2(delta[2], delta[0]));
        if (Math.abs(lastDeltaYaw) > Math.abs(deltaYaw)) {
            deltaYaw = lastDeltaYaw;
        }
        if (Math.abs(lastDeltaPitch) > Math.abs(deltaPitch)) {
            deltaPitch = lastDeltaPitch;
        }
        lastDeltaPitch = (float) Math.toDegrees(Math.asin(Math.max(-1f, Math.min(1f, -delta[6]))));
        return multiply(delta, PARTICLE_TO_VIEW);
    }

    /** Inverse of a view matrix: its rotation transposed and its translation rotated back. */
    private static float[] inverseRigid(float[] m) {
        float[] out = new float[16];
        // Column-major: the rotation is the upper-left 3x3, and its inverse is its transpose.
        out[0] = m[0];  out[1] = m[4];  out[2] = m[8];
        out[4] = m[1];  out[5] = m[5];  out[6] = m[9];
        out[8] = m[2];  out[9] = m[6];  out[10] = m[10];
        float tx = m[12], ty = m[13], tz = m[14];
        out[12] = -(out[0] * tx + out[4] * ty + out[8] * tz);
        out[13] = -(out[1] * tx + out[5] * ty + out[9] * tz);
        out[14] = -(out[2] * tx + out[6] * ty + out[10] * tz);
        out[15] = 1f;
        return out;
    }

    /** Column-major 4x4 product, {@code a * b}. */
    private static float[] multiply(float[] a, float[] b) {
        float[] out = new float[16];
        for (int column = 0; column < 4; column++) {
            for (int row = 0; row < 4; row++) {
```

### `src/client/java/dev/thermite/EntityLayer.java:760-800`

`forceWhiteUv`: the scaffold that points every vertex at one known texel.

```java
            for (int row = 0; row < 4; row++) {
                float sum = 0f;
                for (int k = 0; k < 4; k++) {
                    sum += a[k * 4 + row] * b[column * 4 + k];
                }
                out[column * 4 + row] = sum;
            }
        }
        return out;
    }

    /** Points every vertex at the middle of a texture, so the sampled texel is known. */
    private static void forceWhiteUv(byte[] vertexData, int offset, EntityCapture.Batch batch) {
        var layout = batch.layout();
        int uv = -1;
        for (int i = 0; i < layout.elements().size(); i++) {
            if (layout.elements().get(i).attribute().equals("UV0")) {
                uv = layout.offsets().get(i);
            }
        }
        if (uv < 0) {
            return;
        }
        ByteBuffer view = ByteBuffer.wrap(vertexData).order(ByteOrder.LITTLE_ENDIAN);
        for (int v = 0; v < batch.vertexCount(); v++) {
            int at = offset + v * layout.pitch() + uv;
            view.putFloat(at, 0.5f);
            view.putFloat(at + 4, 0.5f);
        }
    }

    private static String firstVertex(byte[] vertexData, Packed entry) {
        var layout = entry.batch().layout();
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < layout.elements().size(); i++) {
            var element = layout.elements().get(i);
            int at = entry.byteBase() + layout.offsets().get(i);
            text.append(element.attribute()).append('=');
            if (element.type() == SdlGpuVertexFormat.BufferType.FLOAT) {
                java.nio.FloatBuffer f = ByteBuffer.wrap(vertexData, at, 4 * element.count())
                        .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
```

## 4. The draw: pipelines, packing and the draw call

Blend, topology and depth are chosen per batch; the vertex budget is spent in chunks.

### `src/client/java/dev/thermite/EntityLayer.java:238-300`

`pipeline()`: blend by render type, depth test by flag, one pipeline per layout and blend.

```java
    private Program pipeline(EntityCapture.Kind kind, SdlGpuVertexFormat.Layout layout,
                             boolean blend) throws Throwable {
        Program program = programs.get(kind);
        if (program == null) {
            return null;
        }
        String description = layout.describe() + (blend ? " blended" : " opaque");
        SdlGpuGraphicsPipeline existing = program.pipelines.get(description);
        if (existing != null) {
            program.pipeline = existing;
            program.pipelineLayout = description;
            return program;
        }
        SdlGpuGraphicsPipeline.VertexInputDescription input;
        try {
            input = layout.toVertexInput(program.compiled[0].reflection().inputs());
        } catch (Throwable t) {
            // A vertex format this program cannot be given is one batch, not the frame:
            // the batch is skipped and named. The failure that made this necessary was a
            // batch whose layout carries Minecraft's 3-byte normal while the compiled
            // program still asked for `Normal` — the entity program is compiled without
            // cardinal lighting precisely so that input disappears, so either a program
            // here needs a different define or a format needs a different layout.
            if (skippedFormats.add(program.name + " " + description + " "
                    + program.compiled[0].reflection().inputs())) {
                log.warn("Thermite: entity program {} cannot be given {} — {} ({})",
                        program.name, description, t.getMessage(),
                        program.compiled[0].reflection().inputs());
            }
            return null;
        }
        // The entity program is a cutout: opaque for the depth buffer, no blending. The
        // item program is translucent in vanilla and its shader already discards alpha
        // below 0.1.
        // Lines are a different topology, and getting that wrong is not a subtle wrong
        // pixel: a line list drawn as triangles connects vertices that never formed a
        // triangle, so an F3+B box comes out as a web between entities.
        int topology = kind == EntityCapture.Kind.LINES
                ? SDL_GPU_PRIMITIVETYPE_LINELIST : SDL_GPU_PRIMITIVETYPE_TRIANGLELIST;
        // Whether a batch blends is a property of its render type, not of its program: the
        // item and particle programs are always translucent, the entity program is opaque for
        // `entity_solid` and `entity_cutout_no_cull` and translucent for `entity_translucent`,
        // which is the player, the sheep's wool and the horse's markings.
        boolean translucent = blend || kind == EntityCapture.Kind.ITEM
                || kind == EntityCapture.Kind.PARTICLE;
        boolean depthTest = !(kind == EntityCapture.Kind.PARTICLE && !PARTICLE_DEPTH);
        SdlGpuGraphicsPipeline created = device.createGraphicsPipeline(topology,
                colourFormat, depthFormat, input,
                program.vs, program.fs, SDL_GPU_CULLMODE_NONE,
                /* blend= */ translucent, /* depthWrite= */ !translucent, depthTest);
        program.pipelines.put(description, created);
        program.pipeline = created;
        program.pipelineLayout = description;
        return program;
    }

    /**
     * Whether a batch blends. The render type's name is the game's own answer — the entity
     * program serves `entity_solid`, `entity_cutout_no_cull` and `entity_translucent`, and
     * only the last one is blended in vanilla.
     */
    /**
     * How many times a frame's entities were taken and drawn since the last progress line.
```

### `src/client/java/dev/thermite/EntityLayer.java:333-440`

`draw()` part one: chunking, the bake call, and where the particle matrix is chosen.

```java
    void draw(SdlGpuRenderPass pass, FrameState.Frame frame, BlockAtlas.Snapshot atlas)
            throws Throwable {
        drawCalls++;
        List<EntityCapture.Batch> batches = frameBatches;
        if (batches.isEmpty()) {
            return;
        }
        // One frame is not one buffer. A 16-bit index addresses 65536 vertices, and a frame
        // with enough entities in view needs more than that: the run that measured this read
        // "particle batch of 556 vertices dropped - 65504 of 65536 vertices already spent"
        // five times, and every particle in the frame went with it. Batches are packed into
        // as many chunks as the budget needs, in capture order, and each chunk is uploaded
        // and drawn with the same per-batch state - so a chunk boundary costs a buffer bind,
        // not a state flush.
        int drawn = 0;
        int noTexture = 0;
        int totalVertices = 0;
        Program bound = null;
        // The pipeline, not the program, is what has to be rebound: the same program serves
        // an opaque batch and a blended one.
        java.lang.foreign.MemorySegment boundPipeline = null;
        int cursor = 0;
        while (cursor < batches.size()) {
        List<Packed> packed = new ArrayList<>(batches.size());
        int vertexBytes = 0;
        int indexCount = 0;
        int vertices = 0;
        int i = cursor;
        for (; i < batches.size(); i++) {
            EntityCapture.Batch batch = batches.get(i);
            if (batch.vertexCount() <= 0) {
                skipped++;
                continue;
            }
            if (vertices + batch.vertexCount() > MAX_VERTICES) {
                if (vertices > 0) {
                    break;   // this batch starts the next chunk
                }
                // One batch larger than the budget cannot be chunked here; it is named
                // rather than dropped in silence.
                skipped++;
                if (batch.kind() == EntityCapture.Kind.PARTICLE
                        && PACKED_LOGGED.add("budget " + batch.vertexCount())) {
                    log.warn("Thermite: particle batch of {} vertices dropped - larger than"
                            + " the {}-vertex index budget", batch.vertexCount(), MAX_VERTICES);
                }
                continue;
            }
            int count = batch.indexCount() > 0 ? batch.indexCount()
                    : batch.kind() == EntityCapture.Kind.LINES
                            // A line list with no indices is 0,1, 2,3, ... — one index per
                            // vertex, two per line.
                            ? batch.vertexCount()
                            : (batch.vertexCount() / 4) * 6;
            packed.add(new Packed(batch, vertices, vertexBytes, indexCount, count));
            vertexBytes += batch.vertices().length;
            indexCount += count;
            vertices += batch.vertexCount();
        }
        cursor = i;
        if (packed.isEmpty()) {
            continue;   // nothing left that fits in a chunk
        }

        byte[] vertexData = new byte[vertexBytes];
        short[] indexData = new short[indexCount];
        int vertexOffset = 0;
        int indexOffset = 0;
        for (Packed entry : packed) {
            EntityCapture.Batch batch = entry.batch();
            System.arraycopy(batch.vertices(), 0, vertexData, vertexOffset, batch.vertices().length);
            if (batch.kind() == EntityCapture.Kind.PARTICLE
                    && PACKED_LOGGED.add("packed " + batch.renderType())) {
                // The three places one vertex exists: the batch the capture built, the packed
                // frame buffer after the copy, and (logged separately) the baked output. If
                // they disagree, the copy is what moved it, and the bytes say by how much.
                log.info("Thermite: particle packing check — batch {}, packed {}, pitch {}",
                        hex(batch.vertices(), 0, Math.min(32, batch.vertices().length)),
                        hex(vertexData, vertexOffset, Math.min(32, batch.vertices().length)),
                        batch.layout().pitch());
            }
            // A batch that carries its own matrix is baked with it. A particle layer carries
            // none: the game writes its quads through a pose that is already camera-relative,
            // so the transform that takes them into view space is the identity, not the
            // frame's view matrix. Baking the world matrix on top of vertices that already
            // had it applied is what threw the quads off screen while the box arithmetic -
            // which reads the baked positions - reported boxes four orders of magnitude too
            // wide.
            // Particles are baked in the frame they were harvested in, not this one: the
            // harvest pass and the world pass do not share a matrix, and applying either one
            // alone leaves the quads correctly shaped in the wrong place - which is the
            // difference between them being visible at 8 degrees of pitch and at 23.
            float[] matrix = batch.kind() == EntityCapture.Kind.PARTICLE
                    ? particleMatrix(batch, frame)
                    : batch.modelView() != null ? batch.modelView() : frame.view();
            bake(vertexData, vertexOffset, batch.vertexCount(), matrix, batch.layout());
            if (batch.kind() == EntityCapture.Kind.PARTICLE && FORCE_PARTICLE_LIGHT) {
                forceFullLight(vertexData, vertexOffset, batch);
            }
            int base = entry.vertexBase();
            if (batch.indices() != null) {
                if (batch.indices32()) {
                    java.nio.IntBuffer source = ByteBuffer.wrap(batch.indices())
                            .order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
                    for (int k = 0; k < entry.count(); k++) {
                        indexData[indexOffset + k] = (short) (source.get(k) + base);
                    }
                } else {
```

### `src/client/java/dev/thermite/EntityLayer.java:830-900`

`facingValue` and its report: how square-on a quad is, as a number.

```java
     */
    String deltaReport() {
        float yaw = Math.max(Math.abs(deltaYaw), Math.abs(lastDeltaYaw));
        float pitch = Math.max(Math.abs(deltaPitch), Math.abs(lastDeltaPitch));
        deltaYaw = 0f;
        deltaPitch = 0f;
        return String.format("%.2f/%.2f deg", yaw, pitch);
    }

    /** Smallest quad-to-camera dot product seen since the last progress line. */
    private float minFacing = 1f;

    /** The facing of the least square-on particle batch since the last progress line. */
    String facingReport() {
        float value = minFacing;
        minFacing = 1f;
        return String.format("%.3f", value);
    }

    /** {@link #facing} as a number, so a frame's worst quad can be tracked. */
    private static float facingValue(byte[] vertexData, Packed entry) {
        int pitch = entry.batch().layout().pitch();
        float[] p = new float[9];
        for (int v = 0; v < 3; v++) {
            java.nio.FloatBuffer f = ByteBuffer.wrap(vertexData, entry.byteBase() + v * pitch, 12)
                    .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
            for (int k = 0; k < 3; k++) {
                p[v * 3 + k] = f.get(k);
            }
        }
        float ax = p[3] - p[0], ay = p[4] - p[1], az = p[5] - p[2];
        float bx = p[6] - p[0], by = p[7] - p[1], bz = p[8] - p[2];
        float nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx;
        float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        float vlen = (float) Math.sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2]);
        if (len == 0f || vlen == 0f) {
            return 0f;
        }
        return Math.abs(nx * p[0] + ny * p[1] + nz * p[2]) / (len * vlen);
    }

    /** How square-on a quad is to the camera, from its own first three positions. */
    private static String facing(byte[] vertexData, Packed entry) {
        int pitch = entry.batch().layout().pitch();
        float[] p = new float[9];
        for (int v = 0; v < 3; v++) {
            java.nio.FloatBuffer f = ByteBuffer.wrap(vertexData, entry.byteBase() + v * pitch, 12)
                    .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
            for (int k = 0; k < 3; k++) {
                p[v * 3 + k] = f.get(k);
            }
        }
        float ax = p[3] - p[0], ay = p[4] - p[1], az = p[5] - p[2];
        float bx = p[6] - p[0], by = p[7] - p[1], bz = p[8] - p[2];
        float nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx;
        float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (len == 0f) {
            return "degenerate";
        }
        // The view direction for a camera-space point is the point itself.
        float vx = p[0], vy = p[1], vz = p[2];
        float vlen = (float) Math.sqrt(vx * vx + vy * vy + vz * vz);
        float dot = vlen == 0f ? 0f : Math.abs(nx * vx + ny * vy + nz * vz) / (len * vlen);
        return String.format("%.3f (1.0 is square-on, 0.0 is edge-on)", dot);
    }

    /** The first few baked positions, so a degenerate box can be read as NaN or as a place. */
    private static String positions(byte[] vertexData, Packed entry) {
        int pitch = entry.batch().layout().pitch();
        StringBuilder text = new StringBuilder();
        for (int v = 0; v < Math.min(4, entry.batch().vertexCount()); v++) {
```

## 5. The diagnostic that spawns them

Two spawn bugs have already been found here: along the look vector it goes underground as the camera pitches down, and above the head it lands on the near plane.

### `src/client/java/dev/thermite/WholeViewWindow.java:460-505`

The burst: three blocks ahead horizontally, half a block above the eye.

```java
            // re-aims the camera at -70 degrees every frame takes the camera away from
            // whoever is using the client. This is opt-in (`-PthermiteLookUp`) for that
            // reason; without it the camera belongs to the person holding the mouse.
            if (LOOK_UP) {
                player.setXRot(-70.0f);
            }
            // Three blocks ahead *horizontally* and half a block above the eye, so the burst
            // is neither inside the ground (which the depth test hides, correctly) nor beside
            // the camera (which the near plane clips). Both of those were measured here: along
            // the look vector it goes underground as the camera pitches down, and above the
            // head it lands at z = +0.05 in camera space, right on the near plane.
            var look = player.getLookAngle();
            double horizontal = Math.sqrt(look.x * look.x + look.z * look.z);
            var at = horizontal < 1.0e-4 ? player.getEyePosition().add(0, 0.5, 0)
                    : player.getEyePosition().add(look.x / horizontal * 3.0, 0.5,
                            look.z / horizontal * 3.0);
            // Every frame, not once: flames live about a second, so a burst spawned at frame
            // 20 has burned out by the time frame 360 is photographed, and a picture of a
            // frame with no particles in it says nothing about whether particles draw.
            if (PARTICLE_PROBE) {
                // One particle, three blocks due east of the eye, and nothing else: whatever
                // the capture writes for it says which way the capture's axes point.
                var east = player.getEyePosition().add(3.0, 0.0, 0.0);
                minecraft.level.addParticle(net.minecraft.core.particles.ParticleTypes.FLAME,
                        east.x, east.y, east.z, 0.0, 0.0, 0.0);
                if (PACKED_SPAWNED.add("probe " + (frames / 40))) {
                    log.info("Thermite: particle probe spawned 3 blocks east of the eye at {}",
                            east);
                }
            }
            if (PACKED_SPAWNED.add("spawn")) {
                log.info("Thermite: particle burst spawned at {} (player at {} {} {})",
                        at, player.getX(), player.getY(), player.getZ());
            }
            for (int i = 0; i < 8; i++) {
                minecraft.level.addParticle(net.minecraft.core.particles.ParticleTypes.FLAME,
                        at.x + (i - 4) * 0.15, at.y + (i % 3) * 0.15, at.z,
                        0.0, 0.01, 0.0);
            }
            // A thrown item, because that is the shape the packed normal broke: the ender
            // pearl, snowball and potion all draw as core/rendertype_item_entity_translucent_cull
            // with the 36-byte format.
            if (!debugLayersDone) {
                debugLayersDone = true;
                try {
                    var pearl = new net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl(
```

## 6. The shaders they are drawn with

`core/particle` from the client jar. The fragment shader is the one that discards on alpha, after multiplying by the lightmap texel.

### `assets/minecraft/shaders/core/particle.vsh:1-26` (from the client jar)


```glsl
#version 330

#moj_import <minecraft:fog.glsl>
#moj_import <minecraft:dynamictransforms.glsl>
#moj_import <minecraft:projection.glsl>

in vec3 Position;
in vec2 UV0;
in vec4 Color;
in ivec2 UV2;

uniform sampler2D Sampler2;

out float sphericalVertexDistance;
out float cylindricalVertexDistance;
out vec2 texCoord0;
out vec4 vertexColor;

void main() {
    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);

    sphericalVertexDistance = fog_spherical_distance(Position);
    cylindricalVertexDistance = fog_cylindrical_distance(Position);
    texCoord0 = UV0;
    vertexColor = Color * texelFetch(Sampler2, UV2 / 16, 0);
}
```

### `assets/minecraft/shaders/core/particle.fsh:1-21` (from the client jar)


```glsl
#version 330

#moj_import <minecraft:fog.glsl>
#moj_import <minecraft:dynamictransforms.glsl>

uniform sampler2D Sampler0;

in float sphericalVertexDistance;
in float cylindricalVertexDistance;
in vec2 texCoord0;
in vec4 vertexColor;

out vec4 fragColor;

void main() {
    vec4 color = texture(Sampler0, texCoord0) * vertexColor * ColorModulator;
    if (color.a < 0.1) {
        discard;
    }
    fragColor = apply_fog(color, sphericalVertexDistance, cylindricalVertexDistance, FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, FogColor);
}
```

## 7. What is measured, and what is not

The batch line prints, per batch: texture, viewport box, vertex count, byte offset, the first vertex attribute by attribute, the particle space sample, and the facing. The progress line prints `particle facing min` and `delta` (harvest-to-draw rotation).

Known measured values from the current build:

- positions are camera space: `(1.83, 0.68, 1.63)` for a burst three blocks ahead, vs
  player `(-399.9, 63.0, -186.7)`; `z` positive before `PARTICLE_TO_VIEW`.
- facing `0.690` to `0.797` with the identity, and `0.002` when the axis was wrong.
- fog factor ~0.002 at 2.5 blocks; `FogColor` alpha 1.0; lightmap `(15,15)` is `#FCFCFC`.
- no batch is dropped for the index budget since the chunking commit.

