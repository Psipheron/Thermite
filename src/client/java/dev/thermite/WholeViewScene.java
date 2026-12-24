package dev.thermite;

import dev.thermite.sdl.SdlGpuBuffer;
import dev.thermite.sdl.SdlGpuCommandBuffer;
import dev.thermite.sdl.SdlGpuDevice;
import dev.thermite.sdl.SdlGpuFrameUploads;
import dev.thermite.sdl.SdlGpuQuadIndex;
import dev.thermite.sdl.SdlGpuRenderPass;
import dev.thermite.sdl.SdlGpuShaderCompiler;
import dev.thermite.sdl.SdlGpuUpload;
import dev.thermite.sdl.SdlGpuVertexFormat;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;

import static dev.thermite.sdl.SdlNative.SDL_GPU_BUFFERUSAGE_INDEX;
import static dev.thermite.sdl.SdlNative.SDL_GPU_BUFFERUSAGE_VERTEX;
import static dev.thermite.sdl.SdlNative.SDL_GPU_INDEXELEMENTSIZE_16BIT;

/**
 * One frame of the whole-view renderer: every visible section's mesh packed into
 * a single vertex buffer and a single index buffer, plus the uniform blocks the
 * vanilla terrain shaders expect.
 *
 * <p>The offscreen composite renderer ({@link WholeViewRenderer}) and the
 * SDL-owned window renderer ({@link WholeViewWindow}) both draw exactly this, so
 * the pixels the window presents and the pixels a readback checks come from the
 * same code. Anything that can only be verified offscreen therefore describes
 * what the window is showing too, and the two cannot drift.
 *
 * <p><b>Why the geometry is packed.</b> SDL_GPU accepts only four uniform pushes
 * per slot per command buffer (measured: {@code runMultiDraw}), so a per-section
 * uniform is not available. Instead the section origin is baked into each vertex
 * on the CPU ({@link SectionMeshCapture#baked}) and one command buffer holds one
 * draw per section, differing only in {@code firstVertex}/{@code firstIndex}.
 *
 * <p>Instances own CPU-side arrays only. {@link #upload} hands them to the GPU and
 * returns the buffers, which the caller closes once the frame's fence has
 * signalled, so nothing outlives the command buffer that reads it.
 */
final class WholeViewScene {

    /** Minecraft's {@code BLOCK} format, the one section meshes are compiled in. */
    static final SdlGpuVertexFormat.Layout LAYOUT = SdlGpuVertexFormat.Layout.of(
            new SdlGpuVertexFormat.Element("Position", SdlGpuVertexFormat.BufferType.FLOAT, 3),
            new SdlGpuVertexFormat.Element("Color", SdlGpuVertexFormat.BufferType.UBYTE, 4),
            new SdlGpuVertexFormat.Element("UV0", SdlGpuVertexFormat.BufferType.FLOAT, 2),
            new SdlGpuVertexFormat.Element("UV2", SdlGpuVertexFormat.BufferType.SHORT, 2),
            new SdlGpuVertexFormat.Element("Normal", SdlGpuVertexFormat.BufferType.BYTE, 3))
            .withPadding(1);

    private final long signature;
    /**
     * This frame's packed geometry, dropped as soon as it is uploaded.
     *
     * <p>A whole view is about 310 MB of vertices at 2,000 sections. Keeping it for
     * the frame's lifetime means the CPU copy and the GPU copy are both live, and a
     * rebuild holds the old frame and the new one at once — 600 MB of packed geometry
     * in a process that also stores every section's own mesh. Nothing reads it after
     * {@link #upload}: the draws select slices with the integer arrays below.
     *
     * <p>The array itself belongs to the caller's {@link Scratch}, not to the scene, so
     * the next rebuild refills the same allocation instead of making a new one. A rebuild
     * happens four times a second and the array is a couple of hundred megabytes: fresh
     * arrays meant that much garbage per rebuild, which is what kept the heap pinned at
     * its ceiling with a live set a fraction of it.
     */
    /**
     * The sections this frame draws, in draw order, and how many indices each one needs.
     *
     * <p>No geometry is copied and no buffer is built here. Each section's vertices are
     * uploaded once, the first time a frame draws it, and live in {@link SectionBuffers}
     * keyed by the capture; a rebuild of this frame is a rebuild of a list.
     */
    private final List<SectionMeshCapture.Captured> drawn;
    private final int[] indexLength;
    private final int[] layerFirst;
    private final int[] layerCounts;
    /** How many of {@code drawn} the arena could hold this rebuild; the rest are not drawn. */
    private int placedSections;
    private final int nearPlane;
    private final int verticesInFrame;

    private WholeViewScene(long signature, List<SectionMeshCapture.Captured> drawn,
                           int[] indexLength, int[] layerFirst, int[] layerCounts, int nearPlane) {
        this.signature = signature;
        this.drawn = drawn;
        this.indexLength = indexLength;
        this.layerFirst = layerFirst;
        this.layerCounts = layerCounts;
        this.placedSections = drawn.size();
        this.nearPlane = nearPlane;
        int vertices = 0;
        for (SectionMeshCapture.Captured mesh : drawn) {
            vertices += mesh.vertexCount();
        }
        this.verticesInFrame = vertices;
    }

    /**
     * The layers a frame draws, in vanilla's order. {@code SOLID} is the terrain,
     * {@code CUTOUT} is the plants, leaves and other alpha-tested geometry, and
     * {@code TRANSLUCENT} is water, glass and ice, which is blended and drawn back
     * to front.
     */
    static final String[] LAYERS = {"SOLID", "CUTOUT", "TRANSLUCENT"};

    /**
     * Collects this frame's drawable sections, layer by layer. Returns
     * {@code null} when nothing in view has an uploaded mesh that can be drawn as
     * quads — the first frames after entering a world, when the sections near the
     * camera are still compiling.
     */
    static WholeViewScene build(FrameState.Frame frame) {
        List<SectionMeshCapture.Captured> drawn = new ArrayList<>();
        int[] layerFirst = new int[LAYERS.length];
        int[] layerCounts = new int[LAYERS.length];
        int nearPlane = 0;
        for (int layer = 0; layer < LAYERS.length; layer++) {
            layerFirst[layer] = drawn.size();
            boolean backToFront = LAYERS[layer].equals("TRANSLUCENT");
            List<SectionMeshCapture.Captured> layerMeshes = new ArrayList<>();
            List<FrameState.Origin> layerOrigins = new ArrayList<>();
            for (FrameState.Origin origin : frame.visible()) {
                SectionMeshCapture.Captured mesh = SectionMeshCapture.mesh(origin.x(), origin.y(),
                        origin.z(), LAYERS[layer]);
                if (mesh == null || mesh.vertexCount() <= 0 || !mesh.mode().equals("QUADS")) {
                    continue;
                }
                if (mesh.vertexCount() % 4 != 0) {
                    continue;
                }
                if (layer == 0 && nearestCornerClipW(origin, frame) < 1f) {
                    nearPlane++;
                }
                layerMeshes.add(mesh);
                layerOrigins.add(origin);
            }
            if (backToFront) {
                // Blending is order dependent: water behind water has to be drawn
                // first, so this layer goes farthest section first.
                List<Integer> order = new ArrayList<>(layerMeshes.size());
                for (int i = 0; i < layerMeshes.size(); i++) {
                    order.add(i);
                }
                order.sort((a, b) -> Double.compare(distanceSquared(layerOrigins.get(b), frame),
                        distanceSquared(layerOrigins.get(a), frame)));
                for (int i : order) {
                    drawn.add(layerMeshes.get(i));
                }
            } else {
                drawn.addAll(layerMeshes);
            }
            layerCounts[layer] = layerMeshes.size();
        }
        if (drawn.isEmpty()) {
            return null;
        }

        int[] indexLength = new int[drawn.size()];
        for (int i = 0; i < drawn.size(); i++) {
            indexLength[i] = drawn.get(i).vertexCount() / 4 * 6;
        }
        return new WholeViewScene(signature(frame), drawn, indexLength, layerFirst, layerCounts,
                nearPlane);
    }

    /**
     * Identifies the geometry a frame would draw, without copying it: the same
     * sections with the same vertex counts give the same value, which lets a
     * renderer keep its buffers while the view is still. An in-place edit that
     * leaves a section's vertex count alone is not detected.
     */
    static long signature(FrameState.Frame frame) {
        long hash = 0xcbf29ce484222325L;
        for (int layer = 0; layer < LAYERS.length; layer++) {
            for (FrameState.Origin origin : frame.visible()) {
                SectionMeshCapture.Captured mesh = SectionMeshCapture.mesh(origin.x(),
                        origin.y(), origin.z(), LAYERS[layer]);
                if (mesh == null || mesh.vertexCount() <= 0 || !mesh.mode().equals("QUADS")
                        || mesh.vertexCount() % 4 != 0) {
                    continue;
                }
                hash = mix(hash, layer);
                hash = mix(hash, origin.x());
                hash = mix(hash, origin.y());
                hash = mix(hash, origin.z());
                hash = mix(hash, mesh.vertexCount());
            }
        }
        return hash;
    }

    /** The value {@link #signature(FrameState.Frame)} returned for this geometry. */
    long signature() {
        return signature;
    }

    /**
     * The distance the frame's fog should reach, in blocks: the game's render
     * distance (chunks) times sixteen. Read from the client options rather than
     * from the frame, which does not carry it.
     */
    private static float renderDistanceBlocks(FrameState.Frame frame) {
        try {
            int chunks = net.minecraft.client.Minecraft.getInstance().options.renderDistance()
                    .get();
            return chunks * 16f;
        } catch (Throwable t) {
            return 256f;
        }
    }

    /**
     * A {@code Fog} block for a run with no game frame behind it: the frame's sky
     * colour and distances derived from the render distance.
     *
     * <p>This is what every run used before {@link FogCapture}, and the game's own
     * block showed how far off it was: the atmospheric fog ramps from 0 to 1024
     * blocks and the render-distance fade covers only the last tenth of the view
     * (403.2 to 448 at 28 chunks), where these fractions reach the fog colour at 95%
     * of the render distance and are four times as far along at 400 blocks. The
     * offscreen renderers only check geometry, so they keep the stand-in; the window
     * renderer reads the game's own block.
     */
    private static float[] placeholderFog(FrameState.Frame frame) {
        float[] sky = frame.skyColour();
        float far = Math.max(64f, frame.windowWidth() > 0 ? renderDistanceBlocks(frame) : 128f);
        return new float[] {sky == null ? 0.6f : sky[0], sky == null ? 0.7f : sky[1],
                sky == null ? 0.9f : sky[2], 1f,
                far * 0.35f, far * 0.95f, far * 0.75f, far, far, far};
    }

    /** Squared distance from the frame's camera to a section's origin, in blocks. */
    private static double distanceSquared(FrameState.Origin origin, FrameState.Frame frame) {
        double dx = origin.x() - frame.cameraX();
        double dy = origin.y() - frame.cameraY();
        double dz = origin.z() - frame.cameraZ();
        return dx * dx + dy * dy + dz * dz;
    }

    private static long mix(long hash, long value) {
        return (hash ^ value) * 0x100000001b3L;
    }

    /** Draws this frame records: one per section per layer. */
    int sections() {
        return indexLength.length;
    }

    /** Sections this frame draws in {@code layer}. */
    int layerSections(int layer) {
        return layerCounts[layer];
    }

    /** Layers in draw order; {@code layerName} names them. */
    int layerCount() {
        return LAYERS.length;
    }

    static String layerName(int layer) {
        return LAYERS[layer];
    }

    /** Sections skipped because they straddle the near plane; they still draw. */
    int nearPlane() {
        return nearPlane;
    }

    /** Total vertices across all sections, i.e. what one frame moves to the GPU. */
    int vertexCount() {
        return verticesInFrame;
    }

    /**
     * Creates and fills the one index buffer this frame needs.
     *
     * <p>The vertex side is not here any more: each section's vertices go to the GPU once,
     * in {@link SectionBuffers}, and are reused by every frame that draws that section.
     */
    Buffers upload(SdlGpuDevice device, SectionArena arena, SdlGpuFrameUploads frame)
            throws Throwable {
        // Every section's vertices go to the GPU here, before the pass is recording, and into
        // one buffer: the arena appends the meshes it does not already hold and writes the
        // frame's indirect draw commands. A rebuild uploads only what is new.
        placedSections = arena.upload(drawn, frame);
        int largest = 0;
        for (SectionMeshCapture.Captured mesh : drawn) {
            largest = Math.max(largest, mesh.vertexCount());
        }
        short[] indices = SdlGpuQuadIndex.expand(largest);
        SdlGpuBuffer indexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_INDEX,
                indices.length * Short.BYTES);
        try {
            SdlGpuUpload.shorts(device, indexBuffer, indices, "whole view indices");
        } catch (Throwable t) {
            indexBuffer.close();
            throw t;
        }
        return new Buffers(indexBuffer);
    }

    /**
     * Pushes every uniform block the compiled terrain stages declare, one push
     * per block per stage. The camera sits at the origin and the offset is baked
     * into the vertices, so this is the same data for every section.
     */
    void pushUniforms(SdlGpuCommandBuffer cmdbuf, SdlGpuShaderCompiler.Compiled[] compiled,
                      BlockAtlas.Snapshot atlas, FrameState.Frame frame) throws Throwable {
        pushUniforms(cmdbuf, compiled, atlas, frame, frame.view());
    }

    /**
     * Pushes every uniform block a compiled program declares, with
     * {@code modelView} as {@code ModelViewMat}.
     *
     * <p>The terrain pass passes the frame's view matrix, because its world
     * position is baked into the vertices. Any other pass — weather, and the
     * entities and GUI that come after — passes whatever matrix was current when
     * the game drew it, which is what that geometry's positions are relative to.
     */
    /**
     * The colour this push sets {@code ColorModulator} to, or null for white.
     *
     * <p>Only the sky uses anything else: `core/sky`'s whole fragment body is
     * `ColorModulator` run through the fog, so the sky colour has to arrive that way.
     */
    private static final ThreadLocal<float[]> MODULATOR = new ThreadLocal<>();

    /** One line per distinct fog array length, so the layout is visible once. */
    private static final java.util.Set<Integer> FOG_LOGGED = new java.util.HashSet<>();

    static void pushUniforms(SdlGpuCommandBuffer cmdbuf, SdlGpuShaderCompiler.Compiled[] compiled,
                             BlockAtlas.Snapshot atlas, FrameState.Frame frame, float[] modelView)
            throws Throwable {
        pushUniforms(cmdbuf, compiled, atlas, frame, modelView, null);
    }

    static void pushUniforms(SdlGpuCommandBuffer cmdbuf, SdlGpuShaderCompiler.Compiled[] compiled,
                             BlockAtlas.Snapshot atlas, FrameState.Frame frame, float[] modelView,
                             float[] modulator)
            throws Throwable {
        MODULATOR.set(modulator);
        try {
            pushUniformsInner(cmdbuf, compiled, atlas, frame, modelView);
        } finally {
            MODULATOR.remove();
        }
    }

    private static void pushUniformsInner(SdlGpuCommandBuffer cmdbuf,
                                          SdlGpuShaderCompiler.Compiled[] compiled,
                                          BlockAtlas.Snapshot atlas, FrameState.Frame frame,
                                          float[] modelView) throws Throwable {
        CameraGlobals globals = new CameraGlobals(0, 0, 0,
                (float) -frame.cameraX(), (float) -frame.cameraY(), (float) -frame.cameraZ());
        try (Arena tmp = Arena.ofConfined()) {
            for (int stage = 0; stage < compiled.length; stage++) {
                for (int slot = 0; slot < compiled[stage].uniformBlocks().size(); slot++) {
                    MemorySegment data = blockData(tmp,
                            compiled[stage].uniformBlocks().get(slot), frame, globals, atlas,
                            modelView);
                    if (stage == 0) {
                        cmdbuf.pushVertexUniformData(slot, data, (int) data.byteSize());
                    } else {
                        cmdbuf.pushFragmentUniformData(slot, data, (int) data.byteSize());
                    }
                    countPush(stage, slot);
                }
            }
        }
    }

    /**
     * Binds this frame's buffers and records the draws for one layer. The caller
     * binds the pipeline for that layer first: {@code CUTOUT} needs the shader
     * variant with {@code ALPHA_CUTOUT} defined, or a transparent atlas texel
     * becomes opaque black.
     */
    void record(SdlGpuRenderPass pass, Buffers buffers, int layer, SectionArena arena)
            throws Throwable {
        int first = layerFirst[layer];
        int count = Math.min(layerCounts[layer], Math.max(0, placedSections - first));
        if (count <= 0) {
            return;
        }
        // One bind of the arena, one bind of the shared quad index buffer, one call: the
        // commands carry each section's index count and its base vertex in the arena.
        pass.bindVertexBuffers(0, arena.vertexBuffer(), 0);
        pass.bindIndexBuffer(buffers.indexBuffer, 0, SDL_GPU_INDEXELEMENTSIZE_16BIT);
        pass.drawIndexedPrimitivesIndirect(arena.indirectBuffer(),
                first * SectionArena.COMMAND_BYTES, count);
    }

    /** This frame's GPU buffers; close once the command buffer using them has finished. */
    static final class Buffers implements AutoCloseable {

        private final SdlGpuBuffer indexBuffer;

        private Buffers(SdlGpuBuffer indexBuffer) {
            this.indexBuffer = indexBuffer;
        }

        @Override
        public void close() {
            indexBuffer.close();
        }
    }

    /**
     * Uniform pushes made this frame, by stage and slot. Only four take effect per
     * slot in one command buffer ({@code runMultiDraw}), so a renderer that keeps
     * adding passes to a frame needs to see the number rather than discover it as a
     * draw that quietly used the previous pass's data. Reported in the progress
     * line; {@link #resetPushes()} starts a frame.
     */
    private static final int[][] PUSHES = new int[2][8];

    /**
     * Counts a push into this frame's command buffer from any pass, so the reported
     * totals are the frame's real push budget rather than one pass's share of it.
     */
    static void countPush(int stage, int slot) {
        if (stage >= 0 && stage < PUSHES.length && slot < PUSHES[stage].length) {
            PUSHES[stage][slot]++;
        }
    }

    /** Zeroes the push counters; called once per frame before anything is drawn. */
    static void resetPushes() {
        PUSHES[0] = new int[PUSHES[0].length];
        PUSHES[1] = new int[PUSHES[1].length];
    }

    /** Pushes per stage and slot this frame, as {@code vertex=[..] fragment=[..]}. */
    static String pushCounts() {
        return "vertex=" + java.util.Arrays.toString(trim(PUSHES[0]))
                + " fragment=" + java.util.Arrays.toString(trim(PUSHES[1]));
    }

    private static int[] trim(int[] counts) {
        int last = -1;
        for (int i = 0; i < counts.length; i++) {
            if (counts[i] != 0) {
                last = i;
            }
        }
        return java.util.Arrays.copyOf(counts, last + 1);
    }

    /** What {@code Globals} and the rest need: camera at the origin, offset baked in. */
    private record CameraGlobals(int blockX, int blockY, int blockZ,
                                 float offsetX, float offsetY, float offsetZ) {}

    private static MemorySegment blockData(Arena arena, String block, FrameState.Frame frame,
                                           CameraGlobals globals, BlockAtlas.Snapshot atlas,
                                           float[] modelView) {
        switch (block) {
            case "ChunkSection" -> {
                MemorySegment data = arena.allocate(96);
                writeMatrix(data, 0, modelView);
                data.set(ValueLayout.JAVA_FLOAT, 64, 1f);           // ChunkVisibility
                data.set(ValueLayout.JAVA_INT, 72, atlas.width());  // TextureSize
                data.set(ValueLayout.JAVA_INT, 76, atlas.height());
                data.set(ValueLayout.JAVA_INT, 80, 0);              // ChunkPosition
                data.set(ValueLayout.JAVA_INT, 84, 0);
                data.set(ValueLayout.JAVA_INT, 88, 0);
                return data;
            }
            case "Globals" -> {
                MemorySegment data = arena.allocate(64);
                data.set(ValueLayout.JAVA_INT, 0, globals.blockX());
                data.set(ValueLayout.JAVA_INT, 4, globals.blockY());
                data.set(ValueLayout.JAVA_INT, 8, globals.blockZ());
                data.set(ValueLayout.JAVA_FLOAT, 16, globals.offsetX());
                data.set(ValueLayout.JAVA_FLOAT, 20, globals.offsetY());
                data.set(ValueLayout.JAVA_FLOAT, 24, globals.offsetZ());
                data.set(ValueLayout.JAVA_FLOAT, 32, frame.windowWidth());
                data.set(ValueLayout.JAVA_FLOAT, 36, frame.windowHeight());
                data.set(ValueLayout.JAVA_FLOAT, 40, 1f);   // GlintAlpha
                data.set(ValueLayout.JAVA_FLOAT, 44, 0f);   // GameTime
                data.set(ValueLayout.JAVA_INT, 48, 0);      // MenuBlurRadius
                data.set(ValueLayout.JAVA_INT, 52, 0);      // UseRgss
                return data;
            }
            case "Projection" -> {
                MemorySegment data = arena.allocate(64);
                writeMatrix(data, 0, frame.projection());
                return data;
            }
            case "Fog" -> {
                // vanilla's Fog block is 64 bytes: FogColor, four fog distances,
                // FogSkyEnd, FogCloudsEnd. The game's own values are used when it has
                // written a block (FogCapture); a run with no game frame to read — the
                // offscreen renderers — falls back to a function of the render
                // distance, which is what this block used to be for every run.
                MemorySegment data = arena.allocate(64);
                float[] fog = FogCapture.latest();
                if (fog == null) {
                    fog = placeholderFog(frame);
                }
                // What the block is about to be filled from, in the game's own order. std140
                // pads FogColor to a vec4 and the six distances after it; if the captured array
                // is not already in that shape, a sequential copy shifts every distance by one
                // slot - which for a particle two blocks from the eye is the difference between
                // no fog and total fog, and total fog multiplies by a colour whose alpha the
                // particle shader then discards on.
                if (FOG_LOGGED.add(fog.length)) {
                    StringBuilder text = new StringBuilder();
                    for (int i = 0; i < fog.length; i++) {
                        text.append(i).append('=').append(fog[i]).append(' ');
                    }
                    org.slf4j.LoggerFactory.getLogger("thermite").info(
                            "Thermite: fog block from {} floats: {}", fog.length, text.toString().trim());
                }
                for (int i = 0; i < fog.length; i++) {
                    data.set(ValueLayout.JAVA_FLOAT, i * 4L, fog[i]);
                }
                return data;
            }
            case "Lighting" -> {
                MemorySegment data = arena.allocate(32);
                float[][] lights = lights();
                float[] light0 = lights[0];
                float[] light1 = lights[1];
                data.set(ValueLayout.JAVA_FLOAT, 0, light0[0]);
                data.set(ValueLayout.JAVA_FLOAT, 4, light0[1]);
                data.set(ValueLayout.JAVA_FLOAT, 8, light0[2]);
                data.set(ValueLayout.JAVA_FLOAT, 16, light1[0]);
                data.set(ValueLayout.JAVA_FLOAT, 20, light1[1]);
                data.set(ValueLayout.JAVA_FLOAT, 24, light1[2]);
                return data;
            }
            case "DynamicTransforms" -> {
                MemorySegment data = arena.allocate(160);
                writeMatrix(data, 0, modelView);
                // ColorModulator is white: the day's brightness used to ride here as
                // one number for the frame, because the lightmap was a white texture.
                // It is now the table vanilla renders (LightmapLayer), so the day, the
                // rain and a torch all arrive per vertex through UV2 instead, and a
                // frame-wide number on top of that would count them twice.
                float[] modulator = MODULATOR.get();
                data.set(ValueLayout.JAVA_FLOAT, 64, modulator == null ? 1f : modulator[0]);
                data.set(ValueLayout.JAVA_FLOAT, 68, modulator == null ? 1f : modulator[1]);
                data.set(ValueLayout.JAVA_FLOAT, 72, modulator == null ? 1f : modulator[2]);
                data.set(ValueLayout.JAVA_FLOAT, 76, 1f);
                writeMatrix(data, 96, IDENTITY);
                return data;
            }
            default -> throw new IllegalStateException("no uniform data for block " + block);
        }
    }

    /**
     * The identity matrix, for a pass whose geometry already carries the transform
     * (entities: the draw's model-view is baked into the positions).
     */
    static final float[] IDENTITY = {1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f};

    /**
     * Vanilla's two diffuse lights, straight out of
     * {@code com.mojang.blaze3d.platform.Lighting}'s static initialiser:
     * {@code normalize(0.2, 1.0, -0.7)} and {@code normalize(-0.2, 1.0, 0.7)}, with
     * the mirrored pair for dimensions whose cardinal light type is the nether.
     * They are constants in the game, not values computed per frame, so this is a
     * copy of vanilla rather than a guess at it.
     *
     * @return {@code {light0, light1}}, each normalised
     */
    static float[][] lights() {
        float[] light0 = normalize(0.2f, 1f, -0.7f);
        float[] light1 = nether() ? normalize(-0.2f, -1f, 0.7f) : normalize(-0.2f, 1f, 0.7f);
        return new float[][] {light0, light1};
    }

    /** Whether the level's dimension uses the nether's cardinal light directions. */
    private static boolean nether() {
        try {
            net.minecraft.client.multiplayer.ClientLevel level =
                    net.minecraft.client.Minecraft.getInstance().level;
            if (level == null) {
                return false;
            }
            return level.dimensionType().cardinalLightType()
                    == net.minecraft.world.level.dimension.DimensionType.CardinalLightType.NETHER;
        } catch (Throwable t) {
            return false;
        }
    }

    private static float[] normalize(float x, float y, float z) {
        float length = (float) Math.sqrt(x * x + y * y + z * z);
        return new float[] {x / length, y / length, z / length};
    }

    private static void writeMatrix(MemorySegment dst, long offset, float[] m) {
        for (int i = 0; i < 16; i++) {
            dst.set(ValueLayout.JAVA_FLOAT, offset + (long) i * Float.BYTES, m[i]);
        }
    }

    private static float nearestCornerClipW(FrameState.Origin origin, FrameState.Frame frame) {
        float[] viewProjection = multiply(frame.projection(), frame.view());
        float min = Float.MAX_VALUE;
        for (int corner = 0; corner < 8; corner++) {
            float x = (float) (origin.x() + ((corner & 1) == 0 ? 0 : 16) - frame.cameraX());
            float y = (float) (origin.y() + ((corner & 2) == 0 ? 0 : 16) - frame.cameraY());
            float z = (float) (origin.z() + ((corner & 4) == 0 ? 0 : 16) - frame.cameraZ());
            float clipW = viewProjection[3] * x + viewProjection[7] * y
                    + viewProjection[11] * z + viewProjection[15];
            min = Math.min(min, clipW);
        }
        return min;
    }

    private static float[] multiply(float[] a, float[] b) {
        float[] out = new float[16];
        for (int col = 0; col < 4; col++) {
            for (int row = 0; row < 4; row++) {
                float sum = 0;
                for (int k = 0; k < 4; k++) {
                    sum += a[k * 4 + row] * b[col * 4 + k];
                }
                out[col * 4 + row] = sum;
            }
        }
        return out;
    }
}
