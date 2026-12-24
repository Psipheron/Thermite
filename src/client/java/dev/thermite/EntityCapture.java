package dev.thermite;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.MeshData;

import dev.thermite.sdl.SdlGpuVertexFormat;

import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.resources.Identifier;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps the entity batches the game submitted this frame, so the SDL_GPU window
 * can draw them itself.
 *
 * <p>Entities reach the GPU through the same funnel as weather —
 * {@code RenderType.draw(MeshData)} — but unlike weather there is one batch per
 * entity texture, each with its own model-view matrix: vanilla translates and
 * rotates the pose stack per entity and lets {@code ModelViewMat} place the
 * vertices. SDL_GPU cannot push a uniform per draw (see {@link WholeViewWindow} and
 * the status doc: only four pushes per slot take effect in a command buffer), so
 * the matrix has to arrive some other way. It arrives as the vertices: this class
 * copies the batch and the matrix, and {@link EntityLayer} bakes the matrix into
 * the positions before the frame is drawn, exactly as the terrain pass bakes each
 * section's origin.
 *
 * <p>The texture is part of the render type, not of the mesh. The render setup's
 * {@code toString} names every texture it binds, so the identifier is read out of
 * that — the same string the census and the weather capture already read, and the
 * one string in this API that is the game's own words rather than a guess at how
 * its internals are shaped.
 */
public final class EntityCapture {

    /** Same switch as the renderer this feeds. */
    static final String ENABLE_PROPERTY = WholeViewWindow.ENABLE_PROPERTY;

    /** One batch is a few thousand vertices; anything larger is not an entity. */
    private static final int MAX_BYTES = 4 * 1024 * 1024;

    /** Older than this and the game is no longer drawing entities at all. */
    private static final long STALE_NANOS = 1_500_000_000L;

    /**
     * A bound on the queue for the case where nobody takes it: if the renderer that
     * drains this has stopped — a failed pass, a closed window — the game keeps calling
     * {@code RenderType.draw} and this list would otherwise grow until the heap is gone.
     * That is not hypothetical: a format-string bug in the GUI pass stopped the renderer
     * and the client ran out of memory a minute later.
     */
    private static final int MAX_PENDING = 512;

    /** Trace keys already logged, so the hand's capture and take are each reported once. */
    private static final java.util.Set<Integer> HAND_TRACE = new java.util.HashSet<>();
    private static final java.util.Set<Integer> TAKE_TRACE = new java.util.HashSet<>();

    /** Every {@code minecraft:textures/….png} a render setup names. */
    private static final Pattern TEXTURE =
            Pattern.compile("(minecraft:textures/[A-Za-z0-9_./-]+\\.png)");

    /**
     * One entity batch.
     *
     * @param vertices    packed vertices in the entity format (pitch 36)
     * @param vertexCount vertices in the batch
     * @param indices     the batch's own indices, or {@code null} when it has none
     * @param indices32   whether {@code indices} are 32-bit
     * @param indexCount  indices in the batch, whether given or generated later
     * @param modelView   {@code ModelViewMat} at the draw, column-major
     * @param renderType  the render type's short name, for the log
     * @param texture     the texture the render type binds as {@code Sampler0}
     * @param nanos       when it was captured, so a stale batch can be dropped
     */
    public record Batch(byte[] vertices, int vertexCount, byte[] indices, boolean indices32,
                        int indexCount, float[] modelView, String renderType,
                        Identifier texture, SdlGpuVertexFormat.Layout layout, Kind kind,
                        long nanos, boolean hand) {}

    /**
     * Which program draws the batch. Both are {@code core/}-level Minecraft shaders
     * with the same six attributes and the same uniforms; only the fragment work
     * differs — {@code core/entity} samples an overlay and a lightmap in the vertex
     * stage, {@code core/rendertype_item_entity_translucent_cull} samples only the
     * lightmap and blends.
     */
    public enum Kind {
        /** {@code core/entity}: mobs, the hand, block entities. */
        ENTITY,
        /** {@code core/rendertype_item_entity_translucent_cull}: items on the ground. */
        ITEM,
        /**
         * {@code core/particle}: the particles vanilla draws through the render-type
         * funnel. Weather is the same program but is drawn by {@link WeatherLayer}, which
         * owns the rain and snow textures, so a weather batch is not captured here.
         */
        PARTICLE,
        /**
         * {@code core/rendertype_lines}: the F3+B hitboxes and every other debug line —
         * a LINELIST with no texture and no depth test, which is why "hitboxes do not
         * draw" was a pipeline-topology question and not a capture one.
         */
        LINES,
    }

    private static final List<Batch> PENDING =
            Collections.synchronizedList(new ArrayList<>());

    /**
     * The hand's batches, in a queue of their own.
     *
     * <p>The hand is captured on the same funnel as the world, but the world's queue is taken and
     * cleared at one instant and the hand is drawn at another. The run that measured this read
     * `hand 1902 calls / 0 in frame` with the hand's batches created every frame - 1902 hand
     * renders and no hand in 1902 frames. A queue of its own removes that interaction, and it is
     * what the hand's batches should have been all along.
     */
    private static final List<Batch> HAND_PENDING =
            Collections.synchronizedList(new ArrayList<>());
    private static volatile List<Batch> handLatest = List.of();
    private static volatile long handLatestNanos;
    /** How many times a frame has asked for the hand's batches. */
    private static volatile int takes;

    /** Render types already reported, so the log names each one once. */
    private static final java.util.Set<String> REPORTED =
            Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    /** Failures already reported, so a broken batch names its cause once. */
    private static final java.util.Set<String> FAILED =
            Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger("thermite");

    /** How many batches were dropped because no texture could be resolved. */
    private static volatile int droppedForTexture;

    /** How many batches the last {@link #take()} threw away as stale. */
    private static volatile int stale;

    private EntityCapture() {}

    /** What the particle path hands over, so its shape is in the log and not in a guess. */
    public static void describeParticleGroups(
            net.minecraft.client.renderer.SubmitNodeCollection collection) {
        try {
            java.util.List<?> groups = collection.getParticleGroupRenderers();
            StringBuilder text = new StringBuilder();
            for (Object group : groups) {
                text.append(group.getClass().getSimpleName());
                for (java.lang.reflect.Field field : group.getClass().getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    field.setAccessible(true);
                    text.append(' ').append(field.getType().getSimpleName());
                }
                text.append(' ');
            }
            if (REPORTED.add("particles " + text)) {
                LOG.info("Thermite: particle path — {} group state(s): {}", groups.size(), text);
            }
        } catch (Throwable t) {
            if (REPORTED.add("particles " + t)) {
                LOG.info("Thermite: particle path could not be described — {}", String.valueOf(t));
            }
        }
    }

    static boolean enabled() {
        return Boolean.parseBoolean(System.getProperty(ENABLE_PROPERTY, "false"));
    }

    /** Called from the {@code RenderType.draw} mixin for every batch. */
    /**
     * The byte array this mesh was last captured into, if it is still the right size.
     *
     * <p>Bounded: a long session sees thousands of distinct meshes, and holding one array each
     * would be the memory this is meant to save. The map is cleared when it reaches the bound,
     * which costs one round of allocations every few thousand meshes rather than one a frame.
     */
    private static final java.util.Map<MeshData, byte[]> SCRATCH =
            java.util.Collections.synchronizedMap(new java.util.IdentityHashMap<>());
    private static final int SCRATCH_MAX = 512;

    private static byte[] scratchFor(MeshData mesh, int length) {
        synchronized (SCRATCH) {
            byte[] existing = SCRATCH.get(mesh);
            if (existing != null && existing.length == length) {
                return existing;
            }
            if (SCRATCH.size() >= SCRATCH_MAX) {
                SCRATCH.clear();
            }
            byte[] created = new byte[length];
            SCRATCH.put(mesh, created);
            return created;
        }
    }

    public static void observe(RenderType type, MeshData mesh) {
        if (!enabled() || type == null || mesh == null) {
            return;
        }
        try {
            Kind kind = kind(type);
            if (dev.thermite.HandCapture.inHand()) {
                dev.thermite.HandCapture.note((kind == null ? "rejected-kind " : "kind " + kind + " ")
                        + shortName(String.valueOf(type)));
            }
            if (kind == null) {
                var pipeline = type.pipeline();
                String name = shortName(String.valueOf(type));
                if (REPORTED.add(name)) {
                    // What is being drawn that is not an entity: the item on the ground,
                    // the text, the lines. One line each, so a missing thing is a name in
                    // the log rather than a shape that never appears.
                    LOG.info("Thermite: not an entity render type — {} ({})", name,
                            pipeline == null ? "no pipeline"
                                    : String.valueOf(pipeline.getVertexShader()));
                }
                return;
            }
            ByteBuffer buffer = mesh.vertexBuffer();
            if (buffer == null) {
                return;
            }
            int length = buffer.remaining();
            if (length <= 0 || length > MAX_BYTES) {
                return;
            }
            // The same mesh is observed again every frame it is drawn, and its bytes have to be
            // copied each time because a buffer can be rewritten in place. What need not happen
            // each time is the *allocation*: a mesh keeps its byte array, reused while its length
            // matches. This was 5.6% of the render thread's allocations.
            byte[] vertices = scratchFor(mesh, length);
            buffer.duplicate().get(vertices);

            ByteBuffer indexBuffer = mesh.indexBuffer();
            byte[] indices = null;
            boolean indices32 = false;
            if (indexBuffer != null && indexBuffer.remaining() > 0) {
                indices = new byte[indexBuffer.remaining()];
                indexBuffer.duplicate().get(indices);
                indices32 = String.valueOf(mesh.drawState().indexType()).contains("INT");
            }

            float[] modelView = new float[16];
            RenderSystem.getModelViewMatrix().get(modelView);

            String text = String.valueOf(type);
            Identifier texture = textureOf(text);
            if (texture == null && kind != Kind.LINES) {
                // A line batch has no texture at all: its colour comes from the vertex.
                // Anything else that names no texture is named here, once, because the
                // reason a kind of geometry never appears is usually this line.
                if (REPORTED.add("no-texture " + shortName(text))) {
                    LOG.info("Thermite: {} has no texture in its render type — {}",
                            shortName(text), text);
                }
                droppedForTexture++;
                return;
            }
            String name = shortName(text);
            if (REPORTED.add(name + " " + texture)) {
                // What was captured, in the game's own words: a texture that does not
                // load is then a name in the log rather than an empty frame.
                LOG.info("Thermite: entity batch {} — texture {}, {} vertices, {} indices, "
                                + "vertexFormat {}", name, texture,
                        mesh.drawState().vertexCount(), mesh.drawState().indexCount(),
                        mesh.drawState().format());
                if (kind == Kind.LINES) {
                    // Whether the gizmo geometry is a line list or thin quads is the difference
                    // between one straight line and a fan of triangles between box corners, and
                    // the counts alone do not say which: 1856 vertices with 2784 indices is
                    // 4-vertices-6-indices per line, but it is also exactly what a list with a
                    // stale index buffer would look like. The first indices and the first
                    // positions say it outright.
                    LOG.info("Thermite: gizmo batch — first indices {}, first positions {}",
                            firstIndices(indices, indices32),
                            firstPositions(vertices, mesh.drawState().vertexCount(),
                                    MinecraftVertexFormats.layout(
                                            mesh.drawState().format()).pitch()));
                }
            }
            if (PENDING.size() >= MAX_PENDING) {
                PENDING.clear();
            }
            // The window is not enough: in this version the hand *submits* its item to a
            // SubmitNodeCollection (SubmitNodeStorage.ItemSubmit) and the geometry is built and
            // drawn later, outside renderHandsWithItems, so the flag is already off. What is left
            // is where the geometry is: a held item is drawn at the camera, within a block or two
            // of the origin, and a dropped item on the ground is not.
            // Three answers, best first: the executor says this is a first-person item; the
            // hand window is open; or the vertices sit where a held item is built. The first
            // is the game's own statement, and it is what replaced the third.
            boolean submittedItem = dev.thermite.HandCapture.inItem();
            boolean hand = submittedItem
                    || dev.thermite.HandCapture.inHand()
                    || (kind == Kind.ITEM
                            && nearOrigin(vertices, mesh.drawState().vertexCount(),
                                    layout(mesh.drawState().format(), kind).pitch()));
            boolean nearCamera = kind == Kind.ITEM && nearOrigin(vertices,
                    mesh.drawState().vertexCount(),
                    layout(mesh.drawState().format(), kind).pitch());
            if (!submittedItem && nearCamera) {
                // The two matrices that could place this batch, and the vertex they would move:
                // written once so the choice between them is arithmetic rather than a guess.
                java.nio.FloatBuffer first = java.nio.ByteBuffer.wrap(vertices)
                        .order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
                dev.thermite.HandCapture.describeItem(name, modelView,
                        new float[] {first.get(0), first.get(1), first.get(2)});
            }
            if (hand) {
                dev.thermite.HandCapture.tookBatch();
                // The trace: a hand batch is created here and has to still be in PENDING when the
                // frame takes it. Both ends say how many they saw, so a batch that is created and
                // never taken is a line that is missing, not a theory.
                if (HAND_TRACE.add(dev.thermite.HandCapture.handBatches() / 50)) {
                    LOG.info("Thermite: hand trace — batch #{} created ({} vertices, {}), "
                                    + "PENDING now {}", dev.thermite.HandCapture.handBatches(),
                            mesh.drawState().vertexCount(), name, PENDING.size() + 1);
                }
            }
            Batch batch = new Batch(vertices, mesh.drawState().vertexCount(), indices, indices32,
                    mesh.drawState().indexCount(), modelView, name, texture,
                    layout(mesh.drawState().format(), kind), kind, System.nanoTime(), hand);
            if (hand) {
                dev.thermite.HandCapture.note("captured " + name);
                HAND_PENDING.add(batch);
                int created = dev.thermite.HandCapture.handBatches();
                if (created <= 8 || created % 200 == 0) {
                    LOG.info("Thermite: hand queue — added a {} batch, {} now waiting, queue {}",
                            name, HAND_PENDING.size(), System.identityHashCode(HAND_PENDING));
                }
            } else {
                PENDING.add(batch);
            }
        } catch (Throwable t) {
            // The capture must never break the frame it is observing — but it must not lose a
            // whole layer in silence either, which is what this catch did: a batch that threw
            // here was counted as captured and then never queued, and nothing said so.
            if (FAILED.add(String.valueOf(t))) {
                LOG.warn("Thermite: entity capture threw — every batch that throws here is "
                        + "dropped", t);
            }
        }
    }

    /**
     * Whether a batch's vertices all sit within a few blocks of the camera.
     *
     * <p>A held item is built in camera space: its corners are about a block from the eye. A
     * dropped item, a chest, a mob - everything else that shares the item program - is metres
     * away, because the world's geometry is camera-relative. Four blocks is wide enough for the
     * bob and the swing and far narrower than any world geometry that reaches this program.
     */
    private static boolean nearOrigin(byte[] vertices, int count, int pitch) {
        java.nio.FloatBuffer f = java.nio.ByteBuffer.wrap(vertices)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        int sampled = Math.min(count, Math.min(64, vertices.length / Math.max(1, pitch)));
        for (int i = 0; i < sampled; i++) {
            int at = i * pitch / 4;
            if (at + 2 >= f.limit()) {
                return false;
            }
            if (Math.abs(f.get(at)) > 4f || Math.abs(f.get(at + 1)) > 4f
                    || Math.abs(f.get(at + 2)) > 4f) {
                return false;
            }
        }
        return sampled > 0;
    }

    /**
     * Queues one layer of particles, already in vertex form.
     *
     * <p>Particles do not come through {@code RenderType.draw} at all, so their capture runs
     * on the state that owns the quads ({@link ParticleCapture}) and hands the result here:
     * from this point they are a batch like any other, drawn by the entity layer's
     * {@code core/particle} program with the particle atlas as its texture.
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
                System.nanoTime(), false));
    }

    /**
     * Takes this frame's batches and clears the queue. Batches the game has stopped
     * submitting — a paused game, a level unload — are dropped rather than drawn.
     */
    static List<Batch> take() {
        List<Batch> batches;
        synchronized (PENDING) {
            batches = List.copyOf(PENDING);
            PENDING.clear();
        }
        int hand = 0;
        for (Batch batch : batches) {
            if (batch.hand()) {
                hand++;
            }
        }
        if (hand > 0 && TAKE_TRACE.add(batches.size() + hand * 1000)) {
            LOG.info("Thermite: hand trace — take saw {} batches, {} of them hand", batches.size(),
                    hand);
        }
        long now = System.nanoTime();
        List<Batch> fresh = new ArrayList<>(batches.size());
        int dropped = 0;
        for (Batch batch : batches) {
            if (now - batch.nanos() <= STALE_NANOS) {
                fresh.add(batch);
            } else {
                dropped++;
            }
        }
        stale = dropped;
        return fresh;
    }

    /** How many hand batches are waiting, for the trace at the hand renderer's entry. */
    static int handPendingSize() {
        return HAND_PENDING.size();
    }

    /**
     * The hand's batches for this frame: the newest set, kept until a newer one arrives.
     *
     * <p>Draining the queue per frame is what made the hand vanish. The window's hook runs at the
     * tail of <em>every</em> {@code renderLevel}, and the game calls that more than once per
     * presented frame - the trace reads four hand renders per frame - so the first call drew the
     * hand, emptied the queue, and the call that was actually presented found nothing. Keeping the
     * last non-empty set means the hand is drawn by every pass that draws the frame at all; a
     * second without a hand render (a screen, a dead player) drops it.
     */
    static List<Batch> takeHand() {
        takes++;
        if (takes <= 8 || takes % 120 == 0) {
            LOG.info("Thermite: hand queue — take #{} sees {} waiting, queue {}", takes,
                    HAND_PENDING.size(), System.identityHashCode(HAND_PENDING));
        }
        synchronized (HAND_PENDING) {
            if (!HAND_PENDING.isEmpty()) {
                handLatest = List.copyOf(HAND_PENDING);
                handLatestNanos = System.nanoTime();
                HAND_PENDING.clear();
            }
        }
        if (System.nanoTime() - handLatestNanos > 1_000_000_000L) {
            return List.of();
        }
        return handLatest;
    }

    static int droppedForTexture() {
        return droppedForTexture;
    }

    /** Batches the last take dropped for being older than the freshness window. */
    static int stale() {
        return stale;
    }

    /** The program a render type needs, or null if this capture does not draw it. */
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
            // Not captured. The mesh the game hands over for a gizmo line has no index buffer and a
            // stride that does not match its declared format (read at 23 bytes the second position
            // comes out as (3147776, -4.4e17, 6.5e9)), so every attempt to draw it produced fans of
            // coloured polygons. The boxes are read from the gizmos themselves instead:
            // GizmoCapture and GizmoLayer.
            if (REPORTED.add("lines are gizmos")) {
                LOG.info("Thermite: gizmo lines are not captured as geometry — they are read from "
                        + "DrawableGizmoPrimitives and drawn by GizmoLayer");
            }
            return null;
        }
        if (shader.endsWith("core/particle") && !shortName(String.valueOf(type)).startsWith("weather")) {
            return Kind.PARTICLE;
        }
        return null;
    }

    /**
     * The batch's vertex layout, with every element the game's format carries.
     *
     * <p>The history here is worth keeping. {@code Position, Color, UV0, UV1, UV2, Normal} is
     * the item-entity format at pitch 36, and {@code Normal} is three {@code BYTE}s — a
     * component count SDL does not have. The normal was dropped to get past that, and dropping
     * it then failed for the opposite reason: the item and line programs both declare
     * {@code Normal} in their reflection (the define that disables cardinal lighting makes the
     * shader stop <em>using</em> it, not stop <em>declaring</em> it), so the pipeline refused
     * the layout and the whole batch was skipped — every held item, every thrown item, every
     * debug line, with nothing in the log until the capture stopped swallowing the exception.
     *
     * <p>So the normal stays, and the backend binds three bytes as a four-component format.
     */
    private static SdlGpuVertexFormat.Layout layout(
            com.mojang.blaze3d.vertex.VertexFormat format, Kind kind) {
        return MinecraftVertexFormats.layout(format);
    }

    /** The first twelve indices of a batch, as the game wrote them. */
    private static String firstIndices(byte[] indices, boolean indices32) {
        if (indices == null || indices.length == 0) {
            return "none";
        }
        StringBuilder text = new StringBuilder();
        if (indices32) {
            java.nio.IntBuffer buffer = java.nio.ByteBuffer.wrap(indices)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN).asIntBuffer();
            for (int i = 0; i < Math.min(12, buffer.limit()); i++) {
                text.append(i > 0 ? ", " : "").append(buffer.get(i));
            }
        } else {
            java.nio.ShortBuffer buffer = java.nio.ByteBuffer.wrap(indices)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer();
            for (int i = 0; i < Math.min(12, buffer.limit()); i++) {
                text.append(i > 0 ? ", " : "").append(buffer.get(i) & 0xFFFF);
            }
        }
        return text.toString();
    }

    /** The first eight positions of a batch, as the game wrote them. */
    private static String firstPositions(byte[] vertices, int count, int pitch) {
        java.nio.FloatBuffer buffer = java.nio.ByteBuffer.wrap(vertices)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        int stride = pitch / Float.BYTES;
        StringBuilder text = new StringBuilder();
        for (int v = 0; v < Math.min(8, count); v++) {
            int at = v * stride;
            if (at + 2 >= buffer.limit()) {
                break;
            }
            text.append(v > 0 ? "; " : "").append(String.format("(%.2f, %.2f, %.2f)",
                    buffer.get(at), buffer.get(at + 1), buffer.get(at + 2)));
        }
        return text.toString();
    }

    private static Identifier textureOf(String renderTypeText) {
        Matcher matcher = TEXTURE.matcher(renderTypeText);
        if (!matcher.find()) {
            return null;
        }
        return Identifier.parse(matcher.group(1));
    }

    /** The render type's name without the whole render setup behind it. */
    private static String shortName(String renderTypeText) {
        String text = renderTypeText;
        int cut = text.indexOf(":RenderSetup");
        if (cut > 0) {
            text = text.substring(0, cut);
        }
        return text.replace("RenderType[", "");
    }
}
