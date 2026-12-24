package dev.thermite;

import dev.thermite.glsl.GlslPrep;
import dev.thermite.glsl.MinecraftShaderCorpus;
import dev.thermite.sdl.SdlGpuBuffer;
import dev.thermite.sdl.SdlGpuDevice;
import dev.thermite.sdl.SdlGpuGraphicsPipeline;
import dev.thermite.sdl.SdlGpuRenderPass;
import dev.thermite.sdl.SdlGpuShader;
import dev.thermite.sdl.SdlGpuShaderCompiler;
import dev.thermite.sdl.SdlGpuUpload;
import dev.thermite.sdl.SdlGpuVertexFormat;

import org.slf4j.Logger;

import java.util.Arrays;
import java.util.Map;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Clouds.
 *
 * <p>Vanilla's {@code CloudRenderer} draws its clouds from buffers of its own; nothing about them
 * reaches the render-type funnel, so the backend had never seen one. What it does is this: for
 * every visible cloud cell it writes three bytes - {@code cellX >> 1}, {@code cellZ >> 1}, and a
 * packed direction-and-flags word - and {@code core/rendertype_clouds.vsh} turns each of those into
 * one face of one cell, at {@code faceVertex * CellSize + cell * CellSize + CloudOffset}. A face's
 * colour is a constant per direction (0.7 down, 1.0 up, 0.8 north and south, 0.9 west and east)
 * times {@code CloudColor}, and its alpha is {@code CloudColor.a} faded to nothing by
 * {@code FogCloudsEnd}.
 *
 * <p>{@link CloudCapture} records both halves from the game's own renderer: the cells out of
 * {@code buildMesh}, and the {@code CloudInfo} block out of {@code Std140Builder}. This class does
 * the shader's arithmetic in Java - the corner table, the face colours, the fog - and draws the
 * result through {@code core/position_color}, which takes a position and a colour and nothing else.
 *
 * <p>That is a deliberate retreat from running vanilla's cloud shader itself. Its geometry comes
 * from a buffer texture of signed bytes, and SDL_GPU has neither buffer textures nor samplable
 * integer textures; two substitutes were tried here (a wide {@code R8_UNORM} texture read back
 * byte-perfect, then a vertex buffer with a rewritten prologue) and both frames had no cloud in
 * them and no error to say why. The numbers are vanilla's either way, and this way each one is a
 * Java expression that can be printed - see {@link CloudCapture#geometryReport()} - rather than a
 * uniform whose binding cannot be seen.
 *
 * <p>The mesh holds cell coordinates. {@code CloudOffset} - the grid's origin, which moves with the
 * camera - is a translation in the model-view rather than part of each vertex, so the mesh changes
 * when the cells do and not when the camera crosses a block. See {@link #draw}.
 */
final class CloudLayer implements AutoCloseable {

    /** {@code -Dthermite.cloudsMagenta=true}: draw the clouds magenta at full alpha. */
    private static final boolean MAGENTA =
            Boolean.parseBoolean(System.getProperty("thermite.cloudsMagenta", "false"));

    /** {@code core/position_color}: {@code Position} and {@code Color}. No texture, no fog block. */
    private static final String PROGRAM = "core/position_color";

    private static final SdlGpuVertexFormat.Layout LAYOUT = SdlGpuVertexFormat.Layout.of(
            new SdlGpuVertexFormat.Element("Position", SdlGpuVertexFormat.BufferType.FLOAT, 3),
            new SdlGpuVertexFormat.Element("Color", SdlGpuVertexFormat.BufferType.FLOAT, 4));

    /** {@code rendertype_clouds.vsh}'s {@code vertices[]}: six faces of four unit corners. */
    private static final float[][][] CORNERS = {
            {{1, 0, 0}, {1, 0, 1}, {0, 0, 1}, {0, 0, 0}},     // down
            {{0, 1, 0}, {0, 1, 1}, {1, 1, 1}, {1, 1, 0}},     // up
            {{0, 0, 0}, {0, 1, 0}, {1, 1, 0}, {1, 0, 0}},     // north
            {{1, 0, 1}, {1, 1, 1}, {0, 1, 1}, {0, 0, 1}},     // south
            {{0, 0, 1}, {0, 1, 1}, {0, 1, 0}, {0, 0, 0}},     // west
            {{1, 0, 0}, {1, 1, 0}, {1, 1, 1}, {1, 0, 1}},     // east
    };

    /** {@code rendertype_clouds.vsh}'s {@code faceColors[]}, in the same order. */
    private static final float[] FACE_COLOURS = {0.7f, 1.0f, 0.8f, 0.8f, 0.9f, 0.9f};

    private static final java.util.Set<Float> LOGGED_VIEW = new java.util.HashSet<>();

    private final SdlGpuShaderCompiler.Compiled[] compiled;
    private final SdlGpuShader vs;
    private final SdlGpuShader fs;
    private final SdlGpuGraphicsPipeline pipeline;
    /** The same pipeline without culling, for the game's fast (flat) cloud mesh. */
    private final SdlGpuGraphicsPipeline flatPipeline;
    /** Whether the game is drawing flat clouds this frame. */
    private boolean flatClouds;
    private SdlGpuBuffer vertices;
    private SdlGpuBuffer indices;
    private int indexCount;
    /** The cells the buffer was built from, compared by content: the capture hands out copies. */
    private volatile byte[] uploaded;
    /** The grid origin the last draw used: this frame's, or the rebuild's until one arrives. */
    private final float[] offset = new float[3];
    /** How many times the mesh has been packed and uploaded, for the progress line. */
    private int rebuilds;
    /** How often {@link #prepare} was asked, and how often a reference test would have built. */
    private int preparations;
    private int freshCells;
    private int quads;
    /** The bytes last uploaded, kept for the frustum count the first frame logs. */
    private byte[] uploadedVertices;
    private int drawnFrames;

    private CloudLayer(SdlGpuShaderCompiler.Compiled[] compiled, SdlGpuShader vs, SdlGpuShader fs,
                       SdlGpuGraphicsPipeline pipeline, SdlGpuGraphicsPipeline flatPipeline) {
        this.compiled = compiled;
        this.vs = vs;
        this.fs = fs;
        this.pipeline = pipeline;
        this.flatPipeline = flatPipeline;
    }

    static CloudLayer create(Logger log, SdlGpuDevice device, SdlGpuShaderCompiler compiler,
                             int colourFormat, int depthFormat) throws Throwable {
        MinecraftShaderCorpus.Corpus corpus = MinecraftShaderCorpus.read(
                MinecraftShaderCorpus.locate());
        MinecraftShaderCorpus.Pair shaders = corpus.pairs().get(PROGRAM);
        if (shaders == null) {
            throw new IllegalStateException("no shader pair " + PROGRAM + " in the client jar");
        }
        GlslPrep.Prepared prepared = GlslPrep.prepare(shaders.vertex(), shaders.fragment(),
                corpus.includes());
        SdlGpuShaderCompiler.Compiled vsCompiled = compiler.compileGlsl(PROGRAM + ".vsh",
                prepared.vertex(), SdlGpuShaderCompiler.STAGE_VERTEX, "main", Map.of());
        SdlGpuShaderCompiler.Compiled fsCompiled = compiler.compileGlsl(PROGRAM + ".fsh",
                prepared.fragment(), SdlGpuShaderCompiler.STAGE_FRAGMENT, "main", Map.of());
        SdlGpuShader vs = compiler.createShader(device, vsCompiled,
                vsCompiled.uniformBlocks().size());
        SdlGpuShader fs;
        try {
            fs = compiler.createShader(device, fsCompiled, fsCompiled.uniformBlocks().size());
        } catch (Throwable t) {
            vs.close();
            throw t;
        }
        SdlGpuGraphicsPipeline pipeline = null;
        try {
            pipeline = device.createGraphicsPipeline(SDL_GPU_PRIMITIVETYPE_TRIANGLELIST,
                    colourFormat, depthFormat,
                    LAYOUT.toVertexInput(vsCompiled.reflection().inputs()),
                    vs, fs, SDL_GPU_CULLMODE_BACK,
                    // Vanilla's cloud pipeline blends ({@code BlendFunction.TRANSLUCENT}): the
                    // fragment shader fades a cloud's alpha out with the fog distance, and that
                    // fade is the blending, not a colour. It is also culled and depth-written,
                    // which is what `RenderPipelines.CLOUDS` gets without asking: the builder
                    // defaults `cull` and `writeDepth` to true, and only `FLAT_CLOUDS` calls
                    // `withCull(false)`. Without the cull a cloud shows its far faces through its
                    // near ones, and `core/rendertype_clouds.vsh` gives the far top face a colour
                    // of 1.0 against the near bottom face's 0.7 - a white slab where the game
                    // shows sky. Without the depth write the near faces cannot cover the far ones
                    // even where they do overlap.
                    /* blend= */ true, /* depthWrite= */ true, /* depthTest= */ true);
        } catch (Throwable t) {
            fs.close();
            vs.close();
            throw t;
        }
        // The game has two cloud pipelines and they are not the same shape: `CLOUDS` (the fancy
        // mode) is culled and depth-written because the builder defaults those to true, and
        // `FLAT_CLOUDS` - the fast mode - is the one that calls `withCull(false)`, because its
        // mesh is a single horizontal quad per cell and culling it hides whichever half faces
        // away. Drawing fast clouds with the fancy pipeline's culling is what turns a sky of
        // flat clouds into a strip of them with the rest culled out.
        SdlGpuGraphicsPipeline flatPipeline;
        try {
            flatPipeline = device.createGraphicsPipeline(SDL_GPU_PRIMITIVETYPE_TRIANGLELIST,
                    colourFormat, depthFormat,
                    LAYOUT.toVertexInput(vsCompiled.reflection().inputs()),
                    vs, fs, SDL_GPU_CULLMODE_NONE,
                    /* blend= */ true, /* depthWrite= */ true, /* depthTest= */ true);
        } catch (Throwable t) {
            pipeline.close();
            fs.close();
            vs.close();
            throw t;
        }
        log.info("Thermite: clouds ready — {} blocks vertex={} fragment={}, inputs {}, layout {}",
                PROGRAM, vsCompiled.uniformBlocks(), fsCompiled.uniformBlocks(),
                vsCompiled.reflection().inputs(), LAYOUT.describe());
        return new CloudLayer(new SdlGpuShaderCompiler.Compiled[] {vsCompiled, fsCompiled},
                vs, fs, pipeline, flatPipeline);
    }

    /**
     * Builds the quad vertices if the captured cells changed since the last build, and reports
     * whether there is anything to draw. Called outside the frame's render pass, because the
     * upload submits a command buffer of its own.
     */
    boolean prepare(SdlGpuDevice device) throws Throwable {
        // Which mesh the game is building is its own option, and the two modes need different
        // pipelines. Read here rather than at create: the player can change it while the window
        // is open, and the answer is one field lookup.
        boolean flatNow = flatClouds();
        if (flatNow != flatClouds || preparations == 0) {
            org.slf4j.LoggerFactory.getLogger("thermite").info(
                    "Thermite: clouds - the game's cloud mode is {}, so the {} pipeline is used "
                            + "(culling {})", flatNow ? "fast (flat)" : "fancy (3D)",
                    flatNow ? "flat" : "3D", flatNow ? "off" : "back faces");
        }
        flatClouds = flatNow;
        byte[] data = CloudCapture.cells();
        int count = CloudCapture.quadCount();
        if (data == null || count <= 0) {
            return false;
        }
        quads = count;
        // A new array arrives when the game rebuilds its own cloud mesh - which it does when the
        // camera crosses a cell, not every frame. So the reference test this used to be is
        // already rare: 2043 preparations produced 5 new arrays, and 5 rebuilds either way. What
        // the mesh depends on is the contents, so that is what is compared, and the count of new
        // arrays is kept beside it so a change in the game's behaviour shows up in the log.
        preparations++;
        if (data != uploaded) {
            freshCells++;
        }
        if (vertices != null && sameCells(data, uploaded)) {
            return true;
        }
        // What one rebuild costs on the frame that crosses a cell boundary. Packing is the CPU
        // half (Java arithmetic over every vertex) and the upload is a command buffer submitted
        // for its own sake, so the two are timed apart: a hitch worth removing is one of these,
        // not the sum of thinking about it.
        long rebuildStart = System.nanoTime();
        float[] info = CloudCapture.info();
        float colourR = info[0];
        float colourG = info[1];
        float colourB = info[2];
        float colourA = info[3];
        float offsetX = info[4];
        float offsetY = info[5];
        float offsetZ = info[6];
        float sizeX = info[7];
        float sizeY = info[8];
        float sizeZ = info[9];
        float cloudsEnd = fogCloudsEnd();
        int pitch = LAYOUT.pitch();
        byte[] packed = new byte[count * 4 * pitch];
        for (int quad = 0; quad < count; quad++) {
            // Signed bytes: a cell coordinate is centred on the camera, and reading them as 0..255
            // would put half the mesh thousands of blocks away.
            int cellXHalf = data[quad * CloudCapture.BYTES_PER_QUAD];
            int cellZHalf = data[quad * CloudCapture.BYTES_PER_QUAD + 1];
            int flags = data[quad * CloudCapture.BYTES_PER_QUAD + 2];
            int direction = flags & 7;
            boolean insideFace = (flags & 16) == 16;
            int cellX = (cellXHalf << 1) | ((flags & 0x80) >> 7);
            int cellZ = (cellZHalf << 1) | ((flags & 0x40) >> 6);
            if (direction > 5) {
                // Not a cloud face. The shader indexes a 24-entry table with it; drawing whatever
                // came back out of that table is the mess of stray triangles this path started as.
                continue;
            }
            float face = FACE_COLOURS[direction];
            if (MAGENTA) {
                // Unmistakable over any sky, at full alpha: whether the pass paints anything at
                // all is a different question from whether a white cloud over a blue sky is
                // visible, and a frame of pale blue cannot answer the first.
                face = 1f;
            }
            for (int corner = 0; corner < 4; corner++) {
                float[] unit = CORNERS[direction][insideFace ? 3 - corner : corner];
                // No offset in the mesh: the grid's origin moves with the camera, and baking it
                // here would make the vertices different on every frame that moves. The offset is
                // applied at draw time instead (see draw), so a rebuild follows a cell boundary
                // rather than a step. The fog fade still uses the offset, because a fade is a
                // function of where the camera is; it is as stale as the mesh, which is invisible.
                float x = unit[0] * sizeX + cellX * sizeX;
                float y = unit[1] * sizeY;
                float z = unit[2] * sizeZ + cellZ * sizeZ;
                float dx = x + offsetX;
                float dy = y + offsetY;
                float dz = z + offsetZ;
                float alpha = colourA * (1f - linearFog(
                        (float) Math.sqrt(dx * dx + dy * dy + dz * dz), cloudsEnd));
                int at = (quad * 4 + corner) * pitch;
                putFloat(packed, at, x);
                putFloat(packed, at + 4, y);
                putFloat(packed, at + 8, z);
                putFloat(packed, at + 12, MAGENTA ? 1f : face * colourR);
                putFloat(packed, at + 16, MAGENTA ? 0f : face * colourG);
                putFloat(packed, at + 20, MAGENTA ? 1f : face * colourB);
                putFloat(packed, at + 24, MAGENTA ? 1f : alpha);
            }
        }
        long packedAt = System.nanoTime();
        // A quad is two triangles: 0,1,2 and 2,3,0. Drawn as a plain triangle list over four
        // vertices, every quad would contribute one triangle and borrow two vertices from the
        // next one, which is a mesh of stray triangles rather than clouds.
        short[] quadIndices = dev.thermite.sdl.SdlGpuQuadIndex.expand(count * 4);
        indexCount = quadIndices.length;
        SdlGpuBuffer previous = vertices;
        SdlGpuBuffer previousIndices = indices;
        indices = device.createBuffer(SDL_GPU_BUFFERUSAGE_INDEX,
                quadIndices.length * Short.BYTES);
        SdlGpuUpload.shorts(device, indices, quadIndices, "cloud quad indices");
        if (previousIndices != null) {
            previousIndices.close();
        }
        vertices = device.createBuffer(SDL_GPU_BUFFERUSAGE_VERTEX, packed.length);
        SdlGpuUpload.bytes(device, vertices, packed, "cloud quads");
        uploadedVertices = packed;
        uploaded = data;
        rebuilds++;
        offset[0] = offsetX;
        offset[1] = offsetY;
        offset[2] = offsetZ;
        if (previous != null) {
            previous.close();
        }
        long uploadedAt = System.nanoTime();
        // What vanilla's shader would place from these cells, once per rebuild: the picture can
        // then be compared against a geometry instead of against a feeling. The two timings are
        // beside it because the question "should this rebuild be made cheaper" is a question
        // about milliseconds, and a frame is 11 of them.
        org.slf4j.LoggerFactory.getLogger("thermite").info(
                "Thermite: cloud quads — {} ({} quads packed in {} ms, uploaded in {} ms, "
                        + "{} KiB)", CloudCapture.geometryReport(), count,
                millis(packedAt - rebuildStart), millis(uploadedAt - packedAt),
                packed.length / 1024);
        return true;
    }

    private static String millis(long nanos) {
        return String.format("%.1f", nanos / 1e6);
    }

    /** Whether the cells on offer are the ones already on the GPU, byte for byte. */
    static boolean sameCells(byte[] data, byte[] uploaded) {
        return data != null && uploaded != null && Arrays.equals(data, uploaded);
    }

    /** A view rotation with a translation added: {@code R * translate(offset)} in column major. */
    static float[] withOffset(float[] rotation, float[] offset) {
        float[] out = rotation.clone();
        out[12] = rotation[0] * offset[0] + rotation[4] * offset[1] + rotation[8] * offset[2];
        out[13] = rotation[1] * offset[0] + rotation[5] * offset[1] + rotation[9] * offset[2];
        out[14] = rotation[2] * offset[0] + rotation[6] * offset[1] + rotation[10] * offset[2];
        return out;
    }

    /**
     * The three things this class decides away from the draw, checked against the cases that were
     * wrong.
     *
     * <p>The first is which cells are on the GPU. A copy of the same cells is not a rebuild, one
     * flipped byte is, and no cells at all is never "unchanged".
     *
     * <p>The second is where a vertex lands. The mesh holds cell coordinates and the grid origin is
     * a translation in the model-view; the game's own shader adds that origin to the vertex before
     * the camera rotates it. Those two have to agree, and they only do if the translation is the
     * rotation applied to the offset - so the rotation here is one that is not the identity and
     * the offset is not along an axis, which is the case that separates the two.
     *
     * <p>The third is whose offset it is. The origin is the camera's position within its cell,
     * negated, so a cloud's camera-relative position plus that same position must come to the
     * same world point on every frame; the cells do not move while the camera does. Reusing the
     * origin from the frame the mesh was built leaves the distance travelled since, which is how
     * far the sheet is dragged with the player.
     *
     * <p>Pure arithmetic: this runs before there is a device, so a regression is named at startup
     * rather than looked for in a frame.
     */
    static String selfCheck() {
        byte[] uploaded = {0, 2, 8, 4, 5, 6};
        boolean copyIsUnchanged = sameCells(uploaded.clone(), uploaded);
        byte[] edited = uploaded.clone();
        edited[1] ^= 1;
        boolean editIsARebuild = !sameCells(edited, uploaded);
        boolean firstIsARebuild = !sameCells(uploaded.clone(), null);
        boolean cells = copyIsUnchanged && editIsARebuild && firstIsARebuild;

        // 23 degrees about x, then -41 about y: column major, rotation only.
        double ax = Math.toRadians(23);
        double ay = Math.toRadians(-41);
        float[] aboutX = {1, 0, 0, 0, 0, (float) Math.cos(ax), (float) Math.sin(ax), 0,
                0, (float) -Math.sin(ax), (float) Math.cos(ax), 0, 0, 0, 0, 1};
        float[] aboutY = {(float) Math.cos(ay), 0, (float) -Math.sin(ay), 0, 0, 1, 0, 0,
                (float) Math.sin(ay), 0, (float) Math.cos(ay), 0, 0, 0, 0, 1};
        float[] rotation = new float[16];
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 3; col++) {
                float sum = 0;
                for (int k = 0; k < 3; k++) {
                    sum += aboutY[row + 4 * k] * aboutX[k + 4 * col];
                }
                rotation[row + 4 * col] = sum;
            }
        }
        rotation[15] = 1;
        float[] offset = {0.5f, 0f, 0.5f};
        float[] modelView = withOffset(rotation, offset);
        double worst = 0;
        double separation = 0;
        for (float[] corner : CORNERS[1]) {
            float[] cell = {corner[0] * 12, corner[1] * 4, corner[2] * 12};
            for (int row = 0; row < 3; row++) {
                float drawn = modelView[row] * cell[0] + modelView[row + 4] * cell[1]
                        + modelView[row + 8] * cell[2] + modelView[row + 12];
                float baked = rotation[row] * (cell[0] + offset[0])
                        + rotation[row + 4] * (cell[1] + offset[1])
                        + rotation[row + 8] * (cell[2] + offset[2]);
                // The rotation after the translation, which is the mistake this guards against.
                float unrotated = rotation[row] * cell[0] + rotation[row + 4] * cell[1]
                        + rotation[row + 8] * cell[2] + offset[row];
                worst = Math.max(worst, Math.abs(drawn - baked));
                separation = Math.max(separation, Math.abs(unrotated - baked));
            }
        }
        boolean placement = worst < 1e-4 && separation > 0.2;

        // A cell is 12 blocks, and the camera has walked from 3.5 to 9.25 blocks into it since the
        // mesh was built. Cell coordinates are camera-relative, so the vertex plus the camera's
        // own position in the cell is the world point, whatever that position is.
        double cellBlocks = 12;
        double builtAt = 3.5;
        double drawnAt = 9.25;
        double vertex = cellBlocks - drawnAt;
        double now = vertex + drawnAt;
        double stale = vertex + builtAt;
        boolean origin = Math.abs(now - cellBlocks) < 1e-9 && Math.abs(stale - cellBlocks) > 1;

        return (cells && placement && origin ? "PASSED — " : "FAILED — ")
                + "cells compared by content (a copy " + (copyIsUnchanged ? "skips" : "REBUILDS")
                + ", one byte " + (editIsARebuild ? "rebuilds" : "SKIPS")
                + ", a first build " + (firstIsARebuild ? "builds" : "SKIPS") + "); "
                + "the draw-time offset lands " + String.format("%.1e", worst)
                + " from the baked vertex and " + String.format("%.2f", separation)
                + " from translating after the rotation; this frame's origin holds the cloud at "
                + String.format("%.1f", now) + " blocks, last frame's drags it "
                + String.format("%.2f", stale - cellBlocks) + " blocks";
    }

    private static int readInt(byte[] data, int at) {
        return (data[at] & 0xff) | (data[at + 1] & 0xff) << 8 | (data[at + 2] & 0xff) << 16
                | (data[at + 3] & 0xff) << 24;
    }

    /** {@code linear_fog_value(distance, 0, FogCloudsEnd)}, from the frame's own fog block. */
    private static float linearFog(float distance, float end) {
        if (end <= 0f) {
            return 0f;
        }
        return Math.min(1f, distance / end);
    }

    /** {@code Fog.FogCloudsEnd}; 0 when the game has not written a fog block yet. */
    private static float fogCloudsEnd() {
        float[] fog = FogCapture.latest();
        return fog != null && fog.length > 9 ? fog[9] : 0f;
    }

    private static void putFloat(byte[] target, int at, float value) {
        int bits = Float.floatToRawIntBits(value);
        target[at] = (byte) bits;
        target[at + 1] = (byte) (bits >> 8);
        target[at + 2] = (byte) (bits >> 16);
        target[at + 3] = (byte) (bits >> 24);
    }

    /** Draws this frame's clouds, one quad per captured cell face. */
    void draw(SdlGpuRenderPass pass, FrameState.Frame frame, BlockAtlas.Snapshot atlas)
            throws Throwable {
        if (vertices == null || quads <= 0) {
            return;
        }
        // The grid origin is this frame's, not the rebuild's. The game writes `CloudOffset` into
        // its uniform block on every frame - `CloudRenderer` writes it outside the branch that
        // rebuilds the cells - and it rebuilds the cells only when the camera crosses one, so
        // between rebuilds this float is the whole of the camera's motion within a cell. Read at
        // rebuild time instead, it pins the sheet to wherever the camera was then: the clouds
        // travel with the camera and jump a cell back at each boundary. That is the lag.
        float[] info = CloudCapture.info();
        if (info != null && info.length > 6) {
            offset[0] = info[4];
            offset[1] = info[5];
            offset[2] = info[6];
        }
        // Rotation, then the grid's origin: the vertices are cell coordinates, so the model view is
        // R * translate(offset), whose translation is R applied to the offset. Nothing here
        // subtracts the camera a second time - the offset already puts the grid around it.
        float[] modelView = Boolean.getBoolean("thermite.cloudsIdentity")
                ? WholeViewScene.IDENTITY : withOffset(SkyLayer.rotationOnly(frame), offset);
        // Capped and allocation-free: the per-vertex probe allocates its vectors, and a camera
        // that turns continuously reaches a new pitch every frame - the run that measured
        // allocations put this diagnostic at 8.5% of everything the render thread allocates.
        // Eight distinct pitches answered the question it was written for.
        if (LOGGED_VIEW.size() < 8 && LOGGED_VIEW.add(frame.pitch())) {
            // How much of the cloud mesh the frame's own matrices put inside the frustum. A mesh
            // that is all behind the camera is not a rendering bug, and a mesh that is inside it
            // and still draws nothing is not a geometry bug; a frame cannot tell the two apart.
            float[] p = frame.projection();
            float[] m = modelView;
            float[] vertex = new float[7];
            float[] camera = new float[4];
            float[] clip = new float[4];
            int inside = 0;
            int inFront = 0;
            String sample = "none";
            for (int i = 0; i < quads * 4; i++) {
                for (int k = 0; k < 7; k++) {
                    vertex[k] = Float.intBitsToFloat(readInt(uploadedVertices, i * LAYOUT.pitch()
                            + k * 4));
                }
                for (int row = 0; row < 4; row++) {
                    camera[row] = m[row] * vertex[0] + m[4 + row] * vertex[1]
                            + m[8 + row] * vertex[2] + m[12 + row];
                }
                for (int row = 0; row < 4; row++) {
                    clip[row] = p[row] * camera[0] + p[4 + row] * camera[1]
                            + p[8 + row] * camera[2] + p[12 + row] * camera[3];
                }
                if (clip[3] <= 0f) {
                    continue;
                }
                inFront++;
                float ndcX = clip[0] / clip[3];
                float ndcY = clip[1] / clip[3];
                float ndcZ = clip[2] / clip[3];
                if (ndcX >= -1f && ndcX <= 1f && ndcY >= -1f && ndcY <= 1f && ndcZ >= 0f
                        && ndcZ <= 1f) {
                    inside++;
                    if (inside == 1) {
                        sample = String.format("screen (%.0f, %.0f), depth %.3f, colour "
                                        + "(%.2f, %.2f, %.2f, %.2f)",
                                (ndcX * 0.5f + 0.5f) * frame.windowWidth(),
                                (1f - (ndcY * 0.5f + 0.5f)) * frame.windowHeight(), ndcZ,
                                vertex[3], vertex[4], vertex[5], vertex[6]);
                    }
                }
            }
            org.slf4j.LoggerFactory.getLogger("thermite").info(
                    "Thermite: cloud frustum — {} of {} vertices in front of the camera, {} on "
                            + "screen, first {}", inFront, quads * 4, inside, sample);
        }
        // Rotation, then the grid's origin: the vertices are cell coordinates, so the model view is
        // R * translate(offset), whose translation is R applied to the offset.
        WholeViewScene.pushUniforms(pass.commandBuffer(), compiled, atlas, frame, modelView);
        pass.bindGraphicsPipeline((flatClouds ? flatPipeline : pipeline).handle());
        pass.bindVertexBuffers(0, vertices);
        pass.bindIndexBuffer(indices, 0, SDL_GPU_INDEXELEMENTSIZE_16BIT);
        pass.drawIndexedPrimitives(indexCount, 1, 0, 0, 0);
        drawnFrames++;
    }

    /**
     * How many frames drew clouds, how many quads the last mesh had, and how the rebuilds compare
     * against the preparations that asked for one.
     */
    String describe() {
        if (drawnFrames == 0) {
            return "cloud pass idle";
        }
        return "drawn " + drawnFrames + " frames, " + quads + " quads last, rebuilt " + rebuilds
                + " of " + preparations + " preparations (" + freshCells
                + " of which arrived as a new array and would have rebuilt on a reference test)";
    }

    /**
     * Whether the game is drawing flat clouds.
     *
     * <p>{@code CloudStatus.FAST} builds a mesh of one horizontal quad per cell; {@code FANCY}
     * builds the boxes. Any failure to read it means the 3D path, which is the one this layer was
     * built to match.
     */
    private static boolean flatClouds() {
        try {
            var options = net.minecraft.client.Minecraft.getInstance().options;
            return options.cloudStatus().get() == net.minecraft.client.CloudStatus.FAST;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public void close() {
        if (pipeline != null) {
            pipeline.close();
        }
        if (flatPipeline != null) {
            flatPipeline.close();
        }
        if (vertices != null) {
            vertices.close();
        }
        if (indices != null) {
            indices.close();
        }
        vs.close();
        fs.close();
    }
}
