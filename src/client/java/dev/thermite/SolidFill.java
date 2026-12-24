package dev.thermite;

import dev.thermite.sdl.SdlGpuBuffer;
import dev.thermite.sdl.SdlGpuDevice;
import dev.thermite.sdl.SdlGpuFrameUploads;
import dev.thermite.sdl.SdlGpuGraphicsPipeline;
import dev.thermite.sdl.SdlGpuRenderPass;
import dev.thermite.sdl.SdlGpuShader;
import dev.thermite.sdl.SdlGpuShaderCompiler;
import dev.thermite.sdl.SdlGpuUpload;
import dev.thermite.sdl.SdlGpuVertexFormat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static dev.thermite.sdl.SdlNative.SDL_GPU_BUFFERUSAGE_VERTEX;
import static dev.thermite.sdl.SdlNative.SDL_GPU_CULLMODE_NONE;
import static dev.thermite.sdl.SdlNative.SDL_GPU_PRIMITIVETYPE_TRIANGLELIST;

/**
 * Fills the current viewport with one colour, as the sky behind the world and as
 * the frame's marker.
 *
 * <p>Vanilla draws the sky with its own shader and geometry. This draws one
 * triangle that covers the viewport — the vertex shader synthesises its corners
 * from {@code gl_VertexIndex}, so the only vertex data is three copies of the
 * colour — and the colour is the frame's own fog colour
 * ({@link FrameState.Frame#skyColour()}), which in the overworld is the sky colour
 * the frame was rendered under, so the sky and the fog agree.
 *
 * <p><b>Why the colour is a vertex attribute and not a uniform.</b> It was a
 * {@code vec4} pushed per draw, which is the obvious way. But only four uniform
 * pushes per slot take effect in one command buffer (measured in
 * {@code runMultiDraw}), and the fragment stage's slot 0 is where the terrain,
 * weather and entity passes each push their own {@code Fog} block. The sky and the
 * marker spent two of those four on one colour each, which left no room for
 * entities — with five pushes the marker would silently have been drawn in the
 * sky's colour, and the marker's magenta check is exactly what catches that. Three
 * vertices of {@code vec4} cost 48 bytes and no push at all.
 *
 * <p>It writes no depth and does not test it. Drawn first it is the sky, which
 * nothing can be behind; drawn last with a small viewport it is the magenta marker
 * that says which frame is ours. Testing depth in either case would only get in
 * the way: the sky quad sits at the far plane, and the marker is meant to show over
 * whatever the world already wrote.
 *
 * <p><b>Why not just clear to the sky colour.</b> The magenta border that frames
 * the world is the frame's marker — it is the one colour vanilla never produces,
 * and its share of the frame is a measured number ({@code WholeViewWindow}'s
 * reference check). Clearing to sky would leave the border with nothing to come
 * from, and clearing to magenta leaves the holes in the terrain magenta instead of
 * sky. Drawing the sky over a magenta clear gives both.
 */
final class SolidFill implements AutoCloseable {

    private static final String VERTEX_GLSL = """
            #version 450 core
            layout(location = 0) in vec4 Colour;
            layout(location = 0) out vec4 fillColour;
            void main() {
                vec2 corner = vec2(float((gl_VertexIndex << 1) & 2), float(gl_VertexIndex & 2));
                gl_Position = vec4(corner * 2.0 - 1.0, 1.0, 1.0);
                fillColour = Colour;
            }
            """;

    private static final String FRAGMENT_GLSL = """
            #version 450 core
            layout(location = 0) in vec4 fillColour;
            layout(location = 0) out vec4 fragColor;
            void main() {
                fragColor = fillColour;
            }
            """;

    /** One {@code vec4} per vertex, three vertices per fill. */
    private static final SdlGpuVertexFormat.Layout LAYOUT = SdlGpuVertexFormat.Layout.of(
            new SdlGpuVertexFormat.Element("Colour", SdlGpuVertexFormat.BufferType.FLOAT, 4));

    /**
     * How many fills' colours are held at once.
     *
     * <p>The colour is a vertex attribute, so a fill's colour has to be in a buffer before the
     * pass draws it, and every copy this renderer queues lands before the pass that reads it.
     * A frame fills twice - the sky and then the marker over it - and both draws read after
     * both copies, so each needs its own buffer or the second colour would paint the first
     * fill. Eight is far more than a frame uses and costs 8 * 3 * 16 bytes.
     */
    private static final int FILL_BUFFERS = 8;

    private final SdlGpuDevice device;
    private final SdlGpuShader vs;
    private final SdlGpuShader fs;
    private final SdlGpuGraphicsPipeline pipeline;
    /** Persistent colour buffers, so a fill costs a copy rather than a buffer creation. */
    private final SdlGpuBuffer[] fills = new SdlGpuBuffer[FILL_BUFFERS];
    /**
     * The colour each of those buffers already holds, so a frame that fills twice with the same
     * colours - which is every frame in a still scene, and the marker every frame of all - queues
     * no copy at all. A queued copy is a submission, and a submission per frame for a colour
     * that has not changed is the cost this is here to avoid.
     */
    private final float[][] filled = new float[FILL_BUFFERS][];
    private int fillSlot;
    private boolean closed;

    private SolidFill(SdlGpuDevice device, SdlGpuShader vs, SdlGpuShader fs,
                      SdlGpuGraphicsPipeline pipeline) {
        this.device = device;
        this.vs = vs;
        this.fs = fs;
        this.pipeline = pipeline;
    }

    /**
     * Compiles and creates the pipeline, for colour targets of {@code colourFormat}
     * and passes that carry a depth target of {@code depthFormat}.
     */
    static SolidFill create(SdlGpuDevice device, SdlGpuShaderCompiler compiler, int colourFormat,
                            int depthFormat) throws Throwable {
        SdlGpuShaderCompiler.Compiled vsCompiled = compiler.compileGlsl("solid_fill.vsh",
                VERTEX_GLSL, SdlGpuShaderCompiler.STAGE_VERTEX, "main");
        SdlGpuShaderCompiler.Compiled fsCompiled = compiler.compileGlsl("solid_fill.fsh",
                FRAGMENT_GLSL, SdlGpuShaderCompiler.STAGE_FRAGMENT, "main");
        // Both stages declare their block count rather than 0: SPIR-V cross keeps a
        // slot for the block a stage does not read, and SDL_GPU rejects a shader
        // created with fewer slots than the generated MSL uses ("uniformBufferCount
        // 0 is below the shader's used count 1", which is how the first version of
        // this class failed).
        SdlGpuShader vs = compiler.createShader(device, vsCompiled,
                vsCompiled.uniformBlocks().size());
        SdlGpuShader fs;
        SdlGpuGraphicsPipeline pipeline;
        try {
            fs = compiler.createShader(device, fsCompiled, fsCompiled.uniformBlocks().size());
            // No depth test and no depth write: this either goes first (the sky,
            // which nothing can be behind) or last (a marker, which has to show over
            // whatever the world drew), and neither wants to touch the depth buffer.
            pipeline = device.createGraphicsPipeline(SDL_GPU_PRIMITIVETYPE_TRIANGLELIST,
                    colourFormat, depthFormat,
                    LAYOUT.toVertexInput(vsCompiled.reflection().inputs()), vs, fs,
                    SDL_GPU_CULLMODE_NONE, /* blend= */ false, /* depthWrite= */ false,
                    /* depthTest= */ false);
        } catch (Throwable t) {
            vs.close();
            throw t;
        }
        SolidFill fill = new SolidFill(device, vs, fs, pipeline);
        try {
            for (int i = 0; i < FILL_BUFFERS; i++) {
                fill.fills[i] = device.createBuffer(SDL_GPU_BUFFERUSAGE_VERTEX, 3 * LAYOUT.pitch());
            }
        } catch (Throwable t) {
            fill.close();
            throw t;
        }
        return fill;
    }

    /**
     * Fills the pass's current viewport. The caller sets the viewport, so the fill
     * covers exactly that rectangle.
     */
    /**
     * Fills the pass's viewport, staging this colour into one of the persistent buffers and
     * queueing its copy into {@code uploads}.
     *
     * <p>This is the frame's path. The one-shot {@link #draw(SdlGpuRenderPass, float, float,
     * float, float)} below exists for the frame that is photographed once, where a submission
     * of its own is cheaper than a second set of buffers.
     */
    void draw(SdlGpuRenderPass pass, float r, float g, float b, float a,
              SdlGpuFrameUploads uploads) throws Throwable {
        if (closed) {
            throw new IllegalStateException("solid fill is closed");
        }
        int slot = fillSlot++ % FILL_BUFFERS;
        SdlGpuBuffer vertices = fills[slot];
        float[] colour = {r, g, b, a};
        if (!java.util.Arrays.equals(filled[slot], colour)) {
            filled[slot] = colour;
            uploads.buffer(vertices, fill(r, g, b, a), "fill colour");
        }
        pass.bindGraphicsPipeline(pipeline.handle());
        pass.bindVertexBuffers(0, vertices);
        pass.drawPrimitives(3, 1, 0, 0);
    }

    void draw(SdlGpuRenderPass pass, float r, float g, float b, float a) throws Throwable {
        if (closed) {
            throw new IllegalStateException("solid fill is closed");
        }
        // The colour is a vertex attribute, not a pushed uniform: the frame's
        // fragment uniform slots are the scarce resource (only four pushes per slot
        // take effect in one command buffer), and the sky and the marker would spend
        // two of them on one colour each.
        SdlGpuBuffer vertices = device.createBuffer(SDL_GPU_BUFFERUSAGE_VERTEX, 3 * LAYOUT.pitch());
        try {
            SdlGpuUpload.bytes(device, vertices, fill(r, g, b, a), "fill colour");
            pass.bindGraphicsPipeline(pipeline.handle());
            pass.bindVertexBuffers(0, vertices);
            pass.drawPrimitives(3, 1, 0, 0);
        } finally {
            // SDL_GPU frees the buffer once the command buffer using it has finished.
            vertices.close();
        }
    }

    /** Three identical vertices: one colour for the whole triangle. */
    private static byte[] fill(float r, float g, float b, float a) {
        ByteBuffer vertices = ByteBuffer.allocate(3 * LAYOUT.pitch()).order(ByteOrder.LITTLE_ENDIAN);
        for (int vertex = 0; vertex < 3; vertex++) {
            int base = vertex * LAYOUT.pitch();
            vertices.putFloat(base, r);
            vertices.putFloat(base + 4, g);
            vertices.putFloat(base + 8, b);
            vertices.putFloat(base + 12, a);
        }
        return vertices.array();
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        for (int i = 0; i < FILL_BUFFERS; i++) {
            if (fills[i] != null) {
                fills[i].close();
            }
        }
        pipeline.close();
        vs.close();
        fs.close();
    }
}
