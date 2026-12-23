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
 * <p>The vertices are in camera space once {@code CloudOffset} is added, so the model-view is the
 * camera's rotation only, with no translation - the same matrix the sky disc uses.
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
    private SdlGpuBuffer vertices;
    private SdlGpuBuffer indices;
    private int indexCount;
    /** The cells the buffer was built from, by identity: the capture hands out a fresh array. */
    private volatile byte[] uploaded;
    private int quads;
    /** The bytes last uploaded, kept for the frustum count the first frame logs. */
    private byte[] uploadedVertices;
    private int drawnFrames;

    private CloudLayer(SdlGpuShaderCompiler.Compiled[] compiled, SdlGpuShader vs, SdlGpuShader fs,
                       SdlGpuGraphicsPipeline pipeline) {
        this.compiled = compiled;
        this.vs = vs;
        this.fs = fs;
        this.pipeline = pipeline;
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
                    vs, fs, SDL_GPU_CULLMODE_NONE,
                    // Vanilla's cloud pipeline blends ({@code BlendFunction.TRANSLUCENT}): the
                    // fragment shader fades a cloud's alpha out with the fog distance, and that
                    // fade is the blending, not a colour. Depth-tested, because the terrain in
                    // front of a cloud has to win; not depth-written, because a cloud must not
                    // occlude what is drawn after it.
                    /* blend= */ true, /* depthWrite= */ false, /* depthTest= */ true);
        } catch (Throwable t) {
            fs.close();
            vs.close();
            throw t;
        }
        log.info("Thermite: clouds ready — {} blocks vertex={} fragment={}, inputs {}, layout {}",
                PROGRAM, vsCompiled.uniformBlocks(), fsCompiled.uniformBlocks(),
                vsCompiled.reflection().inputs(), LAYOUT.describe());
        return new CloudLayer(new SdlGpuShaderCompiler.Compiled[] {vsCompiled, fsCompiled},
                vs, fs, pipeline);
    }

    /**
     * Builds the quad vertices if the captured cells changed since the last build, and reports
     * whether there is anything to draw. Called outside the frame's render pass, because the
     * upload submits a command buffer of its own.
     */
    boolean prepare(SdlGpuDevice device) throws Throwable {
        byte[] data = CloudCapture.cells();
        int count = CloudCapture.quadCount();
        if (data == null || count <= 0) {
            return false;
        }
        quads = count;
        if (data == uploaded && vertices != null) {
            return true;
        }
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
                float x = unit[0] * sizeX + cellX * sizeX + offsetX;
                float y = unit[1] * sizeY + offsetY;
                float z = unit[2] * sizeZ + cellZ * sizeZ + offsetZ;
                float alpha = colourA * (1f - linearFog((float) Math.sqrt(x * x + y * y + z * z),
                        cloudsEnd));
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
        if (previous != null) {
            previous.close();
        }
        // What vanilla's shader would place from these cells, once per rebuild: the picture can
        // then be compared against a geometry instead of against a feeling.
        org.slf4j.LoggerFactory.getLogger("thermite").info("Thermite: cloud quads — {}",
                CloudCapture.geometryReport());
        return true;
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
        // Rotation only: CloudOffset already subtracts the camera from the cells, so this matrix
        // must not subtract it a second time - the mesh is built around the origin.
        if (LOGGED_VIEW.add(frame.pitch())) {
            // How much of the cloud mesh the frame's own matrices put inside the frustum. A mesh
            // that is all behind the camera is not a rendering bug, and a mesh that is inside it
            // and still draws nothing is not a geometry bug; a frame cannot tell the two apart.
            float[] p = frame.projection();
            float[] m = SkyLayer.rotationOnly(frame);
            float[] vertex = new float[7];
            int inside = 0;
            int inFront = 0;
            String sample = "none";
            for (int i = 0; i < quads * 4; i++) {
                for (int k = 0; k < 7; k++) {
                    vertex[k] = Float.intBitsToFloat(readInt(uploadedVertices, i * LAYOUT.pitch()
                            + k * 4));
                }
                float[] camera = new float[4];
                float[] clip = new float[4];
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
        WholeViewScene.pushUniforms(pass.commandBuffer(), compiled, atlas, frame,
                Boolean.getBoolean("thermite.cloudsIdentity")
                        ? WholeViewScene.IDENTITY : SkyLayer.rotationOnly(frame));
        pass.bindGraphicsPipeline(pipeline.handle());
        pass.bindVertexBuffers(0, vertices);
        pass.bindIndexBuffer(indices, 0, SDL_GPU_INDEXELEMENTSIZE_16BIT);
        pass.drawIndexedPrimitives(indexCount, 1, 0, 0, 0);
        drawnFrames++;
    }

    /** How many frames drew clouds, and how many quads the last mesh had, for the log. */
    String describe() {
        if (drawnFrames == 0) {
            return "cloud pass idle";
        }
        return "drawn " + drawnFrames + " frames, " + quads + " quads last";
    }

    @Override
    public void close() {
        if (pipeline != null) {
            pipeline.close();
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
