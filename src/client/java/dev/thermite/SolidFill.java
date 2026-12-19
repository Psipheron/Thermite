package dev.thermite;

import dev.thermite.sdl.SdlGpuDevice;
import dev.thermite.sdl.SdlGpuGraphicsPipeline;
import dev.thermite.sdl.SdlGpuRenderPass;
import dev.thermite.sdl.SdlGpuShader;
import dev.thermite.sdl.SdlGpuShaderCompiler;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static dev.thermite.sdl.SdlNative.SDL_GPU_CULLMODE_NONE;
import static dev.thermite.sdl.SdlNative.SDL_GPU_PRIMITIVETYPE_TRIANGLELIST;

/**
 * Fills the current viewport with one colour, as the sky behind the world.
 *
 * <p>The block lives in descriptor set 1, not set 0: {@code SpirvBindings} treats
 * sets 1 and 3 as uniform buffers and sets 0 and 2 as samplers, following
 * Minecraft's own shaders, and a block in the wrong set is not counted — which is
 * how the first version failed, with the MSL using {@code buffer(0)} while
 * SDL_GPU was told to bind no buffers at all.
 *
 * <p>Vanilla draws the sky with its own shader and geometry. This draws one
 * triangle that covers the viewport — the vertex shader synthesises its corners
 * from {@code gl_VertexIndex}, so there is no vertex buffer — and colours it with
 * a 16-byte uniform pushed per draw. The colour is the frame's own fog colour
 * ({@link FrameState.Frame#skyColour()}), which in the overworld is the sky
 * colour the frame was rendered under, so the sky and the fog agree.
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
            void main() {
                vec2 corner = vec2(float((gl_VertexIndex << 1) & 2), float(gl_VertexIndex & 2));
                gl_Position = vec4(corner * 2.0 - 1.0, 1.0, 1.0);
            }
            """;

    private static final String FRAGMENT_GLSL = """
            #version 450 core
            layout(set = 1, binding = 0) uniform Fill {
                vec4 colour;
            };
            layout(location = 0) out vec4 fragColor;
            void main() {
                fragColor = colour;
            }
            """;

    private final SdlGpuShader vs;
    private final SdlGpuShader fs;
    private final SdlGpuGraphicsPipeline pipeline;
    private boolean closed;

    private SolidFill(SdlGpuShader vs, SdlGpuShader fs, SdlGpuGraphicsPipeline pipeline) {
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
                    SdlGpuGraphicsPipeline.VertexInputDescription.empty(), vs, fs,
                    SDL_GPU_CULLMODE_NONE, /* blend= */ false, /* depthWrite= */ false,
                    /* depthTest= */ false);
        } catch (Throwable t) {
            vs.close();
            throw t;
        }
        return new SolidFill(vs, fs, pipeline);
    }

    /**
     * Fills the pass's current viewport. The caller sets the viewport, so the fill
     * covers exactly that rectangle.
     */
    void draw(SdlGpuRenderPass pass, float r, float g, float b, float a) throws Throwable {
        if (closed) {
            throw new IllegalStateException("solid fill is closed");
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment data = arena.allocate(16);
            data.set(ValueLayout.JAVA_FLOAT, 0, r);
            data.set(ValueLayout.JAVA_FLOAT, 4, g);
            data.set(ValueLayout.JAVA_FLOAT, 8, b);
            data.set(ValueLayout.JAVA_FLOAT, 12, a);
            pass.commandBuffer().pushFragmentUniformData(0, data, 16);
        }
        pass.bindGraphicsPipeline(pipeline.handle());
        pass.drawPrimitives(3, 1, 0, 0);
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        pipeline.close();
        vs.close();
        fs.close();
    }
}
