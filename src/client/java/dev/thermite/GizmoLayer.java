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

import net.minecraft.client.Minecraft;

import java.util.List;
import java.util.Map;

import static dev.thermite.sdl.SdlNative.SDL_GPU_BUFFERUSAGE_INDEX;
import static dev.thermite.sdl.SdlNative.SDL_GPU_BUFFERUSAGE_VERTEX;
import static dev.thermite.sdl.SdlNative.SDL_GPU_CULLMODE_NONE;
import static dev.thermite.sdl.SdlNative.SDL_GPU_INDEXELEMENTSIZE_16BIT;
import static dev.thermite.sdl.SdlNative.SDL_GPU_PRIMITIVETYPE_TRIANGLELIST;

/**
 * Draws the gizmo lines {@link GizmoCapture} collected — the boxes F3+B draws around entities.
 *
 * <p>Each segment becomes one quad: two ends, each duplicated for the two sides of the line, with
 * the offset taken in view space and scaled so that it comes out the width vanilla asks for, in
 * pixels, at that distance. That is what {@code rendertype_lines} does in its vertex shader with
 * {@code gl_VertexID % 2} and {@code ScreenSize}; doing it on the CPU costs four vertices a line
 * and nothing per draw.
 *
 * <p>The quads go through vanilla's own {@code core/position_color}, the program the clouds and the
 * GUI use: position in, colour in, {@code Projection} and {@code DynamicTransforms} pushed. Blended
 * and depth tested, not depth written — a box is drawn over the entity it belongs to and must not
 * occlude the hand drawn after it.
 */
final class GizmoLayer implements AutoCloseable {

    private static final String PROGRAM = "core/position_color";

    /** Position and colour, the same 28-byte vertex the clouds are built with. */
    private static final SdlGpuVertexFormat.Layout LAYOUT = SdlGpuVertexFormat.Layout.of(
            new SdlGpuVertexFormat.Element("Position", SdlGpuVertexFormat.BufferType.FLOAT, 3),
            new SdlGpuVertexFormat.Element("Color", SdlGpuVertexFormat.BufferType.FLOAT, 4));

    private final org.slf4j.Logger log;
    private final SdlGpuDevice device;
    private final SdlGpuShaderCompiler.Compiled[] compiled;
    private final SdlGpuShader vs;
    private final SdlGpuShader fs;
    private final SdlGpuGraphicsPipeline pipeline;
    private SdlGpuBuffer vertices;
    private SdlGpuBuffer indices;
    private int indexCount;
    private List<GizmoCapture.Segment> uploaded = List.of();
    private int lines;
    private int drawnFrames;

    private GizmoLayer(org.slf4j.Logger log, SdlGpuDevice device,
                       SdlGpuShaderCompiler.Compiled[] compiled, SdlGpuShader vs, SdlGpuShader fs,
                       SdlGpuGraphicsPipeline pipeline) {
        this.log = log;
        this.device = device;
        this.compiled = compiled;
        this.vs = vs;
        this.fs = fs;
        this.pipeline = pipeline;
    }

    static GizmoLayer create(org.slf4j.Logger log, SdlGpuDevice device,
                             SdlGpuShaderCompiler compiler, int colourFormat, int depthFormat)
            throws Throwable {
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
        try {
            SdlGpuGraphicsPipeline pipeline = device.createGraphicsPipeline(
                    SDL_GPU_PRIMITIVETYPE_TRIANGLELIST, colourFormat, depthFormat,
                    LAYOUT.toVertexInput(vsCompiled.reflection().inputs()), vs, fs,
                    SDL_GPU_CULLMODE_NONE,
                    /* blend= */ true, /* depthWrite= */ false, /* depthTest= */ true);
            log.info("Thermite: gizmo lines ready — {}, inputs {}, layout {}", PROGRAM,
                    vsCompiled.reflection().inputs(), LAYOUT.describe());
            return new GizmoLayer(log, device,
                    new SdlGpuShaderCompiler.Compiled[] {vsCompiled, fsCompiled}, vs, fs, pipeline);
        } catch (Throwable t) {
            fs.close();
            vs.close();
            throw t;
        }
    }

    /**
     * Builds this frame's quads, if the capture has new segments. Called outside the pass, because
     * the upload submits a command buffer of its own.
     *
     * @return whether there is anything to draw
     */
    boolean prepare(SdlGpuDevice device, FrameState.Frame frame) throws Throwable {
        List<GizmoCapture.Segment> segments = GizmoCapture.segments();
        if (segments.isEmpty()) {
            return false;
        }
        if (segments == uploaded && vertices != null) {
            return true;
        }
        float[] view = frame.view();
        float[] projection = frame.projection();
        // `frame.view()` is the rotation only: the camera's translation is not in it (the progress
        // line prints its translation as (0, 0, 0) every frame), because every other vertex in this
        // renderer arrives already relative to the camera. A gizmo line's endpoints are world
        // coordinates, so the eye has to come off here - without it the boxes came out tens of
        // blocks behind the camera and the pass drew nothing at all.
        double eyeX = 0;
        double eyeY = 0;
        double eyeZ = 0;
        try {
            var camera = Minecraft.getInstance().gameRenderer.getMainCamera();
            eyeX = camera.position().x;
            eyeY = camera.position().y;
            eyeZ = camera.position().z;
        } catch (Throwable t) {
            return false;
        }
        // Pixels per view-space unit at one block of depth: the projection's f is 1/tan(fov/2), so
        // a point at depth |z| spans |z| / f per unit of NDC, and NDC is half the screen height.
        float halfHeight = Math.max(1f, frame.windowHeight()) * 0.5f;
        float f = Math.abs(projection[5]) < 1e-4f ? 1f : projection[5];
        int pitch = LAYOUT.pitch();
        byte[] packed = new byte[segments.size() * 4 * pitch];
        int used = 0;
        for (GizmoCapture.Segment segment : segments) {
            // View space: rotation only, because the endpoints are world coordinates and the
            // camera's translation has to be subtracted here - unlike every other captured batch,
            // which arrives already relative to the camera.
            float wx1 = (float) (segment.x1() - eyeX);
            float wy1 = (float) (segment.y1() - eyeY);
            float wz1 = (float) (segment.z1() - eyeZ);
            float wx2 = (float) (segment.x2() - eyeX);
            float wy2 = (float) (segment.y2() - eyeY);
            float wz2 = (float) (segment.z2() - eyeZ);
            float ax = view[0] * wx1 + view[4] * wy1 + view[8] * wz1;
            float ay = view[1] * wx1 + view[5] * wy1 + view[9] * wz1;
            float az = view[2] * wx1 + view[6] * wy1 + view[10] * wz1;
            float bx = view[0] * wx2 + view[4] * wy2 + view[8] * wz2;
            float by = view[1] * wx2 + view[5] * wy2 + view[9] * wz2;
            float bz = view[2] * wx2 + view[6] * wy2 + view[10] * wz2;
            if (az > -0.05f && bz > -0.05f) {
                continue;   // entirely behind the eye, and cheaper to drop than to clip
            }
            // The offset is perpendicular to the line on screen. With a perspective projection that
            // is the view-space cross product with the direction to the eye, projected; a line's
            // screen direction is close enough to its view-space direction for the widths used
            // here, so the perpendicular is taken in the plane across the segment and the eye.
            float dx = bx - ax;
            float dy = by - ay;
            float cx = ax * 0.5f + bx * 0.5f;
            float cy = ay * 0.5f + by * 0.5f;
            float cz = az * 0.5f + bz * 0.5f;
            float px = -dy;
            float py = dx;
            float length = (float) Math.sqrt(px * px + py * py);
            if (length < 1e-5f) {
                continue;
            }
            px /= length;
            py /= length;
            // Width in pixels, at this segment's depth.
            float width = segment.width() <= 0f ? 1f : segment.width();
            float halfA = width * 0.5f * Math.max(0.05f, Math.abs(az)) / (f * halfHeight);
            float halfB = width * 0.5f * Math.max(0.05f, Math.abs(bz)) / (f * halfHeight);
            int colour = segment.colour();
            float r = ((colour >> 16) & 0xFF) / 255f;
            float g = ((colour >> 8) & 0xFF) / 255f;
            float b = (colour & 0xFF) / 255f;
            float a = ((colour >>> 24) & 0xFF) / 255f;
            if (a <= 0f) {
                a = 1f;
            }
            // Four corners: start and end, each on both sides.
            put(packed, (used * 4) * pitch, pitch, ax, ay, az, px, py, halfA, r, g, b, a);
            put(packed, (used * 4 + 1) * pitch, pitch, ax, ay, az, -px, -py, halfA, r, g, b, a);
            put(packed, (used * 4 + 2) * pitch, pitch, bx, by, bz, px, py, halfB, r, g, b, a);
            put(packed, (used * 4 + 3) * pitch, pitch, bx, by, bz, -px, -py, halfB, r, g, b, a);
            used++;
        }
        if (used == 0) {
            return false;
        }
        byte[] data = used == segments.size() ? packed : java.util.Arrays.copyOf(packed,
                used * 4 * pitch);
        short[] quadIndices = dev.thermite.sdl.SdlGpuQuadIndex.expand(used * 4);
        SdlGpuBuffer previous = vertices;
        SdlGpuBuffer previousIndices = indices;
        indices = device.createBuffer(SDL_GPU_BUFFERUSAGE_INDEX,
                quadIndices.length * Short.BYTES);
        SdlGpuUpload.shorts(device, indices, quadIndices, "gizmo indices");
        if (previousIndices != null) {
            previousIndices.close();
        }
        vertices = device.createBuffer(SDL_GPU_BUFFERUSAGE_VERTEX, data.length);
        SdlGpuUpload.bytes(device, vertices, data, "gizmo lines");
        if (previous != null) {
            previous.close();
        }
        uploaded = segments;
        lines = used;
        indexCount = quadIndices.length;
        return true;
    }

    private static void put(byte[] data, int at, int pitch, float x, float y, float z,
                            float px, float py, float half, float r, float g, float b, float a) {
        writeFloat(data, at, x + px * half);
        writeFloat(data, at + 4, y + py * half);
        writeFloat(data, at + 8, z);
        writeFloat(data, at + 12, r);
        writeFloat(data, at + 16, g);
        writeFloat(data, at + 20, b);
        writeFloat(data, at + 24, a);
    }

    private static void writeFloat(byte[] target, int at, float value) {
        int bits = Float.floatToRawIntBits(value);
        target[at] = (byte) bits;
        target[at + 1] = (byte) (bits >> 8);
        target[at + 2] = (byte) (bits >> 16);
        target[at + 3] = (byte) (bits >> 24);
    }

    /** Draws this frame's boxes. The vertices are already in view space, so the model view is the
     * identity - the same arrangement the clouds use. */
    void draw(SdlGpuRenderPass pass, FrameState.Frame frame, BlockAtlas.Snapshot atlas)
            throws Throwable {
        if (vertices == null || indexCount == 0) {
            return;
        }
        WholeViewScene.pushUniforms(pass.commandBuffer(), compiled, atlas, frame,
                WholeViewScene.IDENTITY);
        pass.bindGraphicsPipeline(pipeline.handle());
        pass.bindVertexBuffers(0, vertices);
        pass.bindIndexBuffer(indices, 0, SDL_GPU_INDEXELEMENTSIZE_16BIT);
        pass.drawIndexedPrimitives(indexCount, 1, 0, 0, 0);
        drawnFrames++;
    }

    String describe() {
        if (drawnFrames == 0) {
            return "gizmo pass idle";
        }
        return "drawn " + drawnFrames + " frames, " + lines + " lines last";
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
