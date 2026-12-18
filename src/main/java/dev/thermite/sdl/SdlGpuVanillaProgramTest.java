package dev.thermite.sdl;

import dev.thermite.glsl.GlslPrep;
import dev.thermite.glsl.MinecraftShaderCorpus;
import dev.thermite.glsl.MinecraftShaderCorpus.Corpus;
import dev.thermite.glsl.MinecraftShaderCorpus.Pair;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Draws with one of Minecraft's own shaders and checks the pixels.
 *
 * <p>{@link SdlGpuVanillaShaderCensus} proves vanilla's GLSL compiles.
 * Compiling is not drawing: a shader can compile and still be bound to the wrong
 * uniform slot, fed a uniform block whose layout disagrees with std140, or given
 * a vertex layout whose attributes land at the wrong locations. This test takes
 * one real pair — {@code core/position_color}, the game's untextured-coloured
 * quad program — and draws a triangle with known vertex colours, then reads the
 * pixels back.
 *
 * <p>What it checks, each able to fail for the reason under test:
 *
 * <ol>
 *   <li><b>Colours arrive through the interpolator.</b> Three vertices with pure
 *       red, green and blue; the pixels next to each vertex must be that colour
 *       and the pixels outside the triangle must be the clear colour. A wrong
 *       varying location, a dropped attribute or a swapped component shows up
 *       here and nowhere else — no API returns an error for it.</li>
 *   <li><b>{@code ColorModulator} is read from its std140 offset.</b>
 *       {@code position_color.fsh} multiplies by it, so the same frame drawn with
 *       {@code ColorModulator = 0.5} must come back at half intensity. This is
 *       what catches a uniform block written at the wrong offsets — the shader
 *       would silently use zeros or garbage instead.</li>
 *   <li><b>The second uniform block is delivered too.</b> Scaling the projection
 *       matrix shrinks the triangle, so a pixel that was red must become the
 *       clear colour. Two blocks are pushed per stage here; this is the check
 *       that the second one arrives, rather than being dropped or overwritten by
 *       the first.</li>
 * </ol>
 *
 * <p>What it deliberately does not check: which push slot feeds which uniform
 * block. Every block {@code position_color} declares is a {@code mat4}, and the
 * shader multiplies the two it uses together, so swapping their slots still
 * renders the same image — verified by doing it. The mapping is therefore
 * untested here, and the test pushes each block at the index the preparation pass
 * assigned. A shader whose blocks are not interchangeable (vanilla's {@code Fog}
 * is six floats) would be the place to test it.
 *
 * <p>Run with {@code ./gradlew runVanillaProgram}; the client jar is found the
 * same way as the census ({@code -Dthermite.mcJar=…} overrides).
 */
public final class SdlGpuVanillaProgramTest {

    private static final int WIDTH = 320;
    private static final int HEIGHT = 240;

    /** The shader pair this test draws with. */
    private static final String SHADER = "core/position_color";

    /**
     * Vanilla's {@code POSITION_COLOR} has a packed {@code UBYTE4_NORM} colour;
     * this test uses unpacked {@code FLOAT4} instead, because the point here is
     * the pipeline and the uniform layout, not Minecraft's vertex packing. The
     * shader sees {@code vec4} either way — the format is the pipeline's choice,
     * which is exactly why it cannot be derived from the shader's reflection
     * alone.
     */
    private static final int VERTEX_PITCH = 7 * Float.BYTES;

    /** Clear colour: opaque black, which no vertex colour can produce. */
    private static final SdlGpuRenderPass.SdlFColor CLEAR = SdlGpuRenderPass.SdlFColor.BLACK;

    private static final long SIZEOF_DYNAMIC_TRANSFORMS = 160L;
    private static final long SIZEOF_PROJECTION = 64L;
    private static final long SIZEOF_FOG = 48L;

    private SdlGpuVanillaProgramTest() {}

    public static void main(String[] args) throws Throwable {
        if (!(boolean) SDL_Init.invokeExact(SDL_INIT_VIDEO)) {
            throw SdlNative.fail("SDL_Init", "VIDEO=0x" + Integer.toHexString(SDL_INIT_VIDEO));
        }
        try {
            run(MinecraftShaderCorpus.locate());
        } finally {
            SDL_Quit.invokeExact();
        }
    }

    private static void run(Path jar) throws Throwable {
        Corpus corpus = MinecraftShaderCorpus.read(jar);
        Pair pair = corpus.pairs().get(SHADER);
        if (pair == null) {
            throw new IllegalStateException("no shader pair " + SHADER + " in " + jar);
        }
        GlslPrep.Prepared prepared = GlslPrep.prepare(pair.vertex(), pair.fragment(),
                corpus.includes());
        System.out.println("[Vanilla] prepared " + SHADER + ": attributes " + prepared.attributes()
                + ", varyings " + prepared.varyings()
                + ", vertex blocks " + prepared.vertexStage().uniformBlocks()
                + ", fragment blocks " + prepared.fragmentStage().uniformBlocks());

        try (SdlGpuDevice device = SdlGpuDevice.create();
             SdlGpuShaderCompiler compiler = SdlGpuShaderCompiler.create();
             SdlGpuOffscreenTarget target = SdlGpuOffscreenTarget.create(device, WIDTH, HEIGHT)) {
            SdlGpuShaderCompiler.Compiled vsCompiled = compiler.compileGlsl(
                    SHADER + ".vsh", prepared.vertex(), SdlGpuShaderCompiler.STAGE_VERTEX, "main");
            SdlGpuShaderCompiler.Compiled fsCompiled = compiler.compileGlsl(
                    SHADER + ".fsh", prepared.fragment(), SdlGpuShaderCompiler.STAGE_FRAGMENT,
                    "main");
            System.out.println("[Vanilla] vertex: " + vsCompiled.spirvBytes() + " bytes SPIR-V, "
                    + vsCompiled.reflection().describe());
            System.out.println("[Vanilla] fragment: " + fsCompiled.spirvBytes() + " bytes SPIR-V, "
                    + fsCompiled.reflection().describe());

            SdlGpuShader vs = compiler.createShader(device, vsCompiled);
            try (vs) {
                SdlGpuShader fs = compiler.createShader(device, fsCompiled);
                try (fs) {
                    checkReflection(prepared, vsCompiled.reflection());
                    SdlGpuGraphicsPipeline pipeline = device.createGraphicsPipeline(
                            SDL_GPU_PRIMITIVETYPE_TRIANGLELIST,
                            target.format(),
                            device.preferredDepthStencilFormat(),
                            vertexInput(prepared, vsCompiled.reflection()),
                            vs, fs);
                    try (pipeline) {
                        drawAndCheck(device, target, pipeline, prepared);
                    }
                }
            }
        }
    }

    /**
     * The shader-side inputs must be the attributes the preparation pass named,
     * at the locations it assigned. If they are not, every later check about
     * vertex data would be testing the wrong correspondence.
     */
    private static void checkReflection(GlslPrep.Prepared prepared,
                                        SdlShaderCross.Reflection reflection) {
        List<String> expected = prepared.attributes();
        if (reflection.inputs().size() != expected.size()) {
            throw new IllegalStateException("shader declares " + reflection.inputs().size()
                    + " inputs but the preparation pass named " + expected.size() + ": " + expected);
        }
        for (int i = 0; i < expected.size(); i++) {
            SdlShaderCross.InputVar input = reflection.inputs().get(i);
            if (input.location() != i) {
                throw new IllegalStateException("input " + input.name() + " is at location "
                        + input.location() + ", expected " + i);
            }
        }
        // position_color declares `in vec3 Position; in vec4 Color;` in that order.
        if (!reflection.inputs().get(0).isFloatVector(3)
                || !reflection.inputs().get(1).isFloatVector(4)) {
            throw new IllegalStateException("unexpected input types: " + reflection.inputs());
        }
    }

    /**
     * Builds the vertex input state from reflection — location and width come
     * from the shader; format and offset come from the vertex data this test
     * supplies.
     */
    private static SdlGpuGraphicsPipeline.VertexInputDescription vertexInput(
            GlslPrep.Prepared prepared, SdlShaderCross.Reflection reflection) {
        SdlGpuGraphicsPipeline.VertexAttribute[] attributes =
                new SdlGpuGraphicsPipeline.VertexAttribute[reflection.inputs().size()];
        int offset = 0;
        for (int i = 0; i < attributes.length; i++) {
            SdlShaderCross.InputVar input = reflection.inputs().get(i);
            int format = switch (input.vectorSize()) {
                case 2 -> SDL_GPU_VERTEXELEMENTFORMAT_FLOAT2;
                case 3 -> SDL_GPU_VERTEXELEMENTFORMAT_FLOAT3;
                case 4 -> SDL_GPU_VERTEXELEMENTFORMAT_FLOAT4;
                default -> throw new IllegalStateException("no float format for "
                        + input.vectorSize() + " components (" + input.name() + ")");
            };
            attributes[i] = new SdlGpuGraphicsPipeline.VertexAttribute(
                    input.location(), 0, format, offset);
            offset += input.vectorSize() * Float.BYTES;
        }
        if (offset != VERTEX_PITCH) {
            throw new IllegalStateException("attributes total " + offset
                    + " bytes but the vertex data is " + VERTEX_PITCH + " bytes");
        }
        return new SdlGpuGraphicsPipeline.VertexInputDescription(
                new SdlGpuGraphicsPipeline.VertexBufferDescription[] {
                        new SdlGpuGraphicsPipeline.VertexBufferDescription(
                                0, VERTEX_PITCH, SDL_GPU_VERTEXINPUTRATE_VERTEX, 0)},
                attributes);
    }

    private static void drawAndCheck(SdlGpuDevice device, SdlGpuOffscreenTarget target,
                                     SdlGpuGraphicsPipeline pipeline, GlslPrep.Prepared prepared)
            throws Throwable {
        // Vertex data: a triangle whose vertices are the three colours, each
        // inset from the frame edge so the samples below sit inside it.
        float[] vertices = {
                // x,       y,     z,   r, g, b, a
                -0.8f, -0.8f, 0f, 1f, 0f, 0f, 1f,   // bottom left, red
                 0.8f, -0.8f, 0f, 0f, 1f, 0f, 1f,   // bottom right, green
                 0.0f,  0.8f, 0f, 0f, 0f, 1f, 1f,   // top centre, blue
        };
        SdlGpuBuffer vertexBuffer = device.createBuffer(
                SDL_GPU_BUFFERUSAGE_VERTEX, vertices.length * Float.BYTES);
        try (vertexBuffer) {
            SdlGpuUpload.floats(device, vertexBuffer, vertices, "vanilla triangle");
            checkFrame(device, target, pipeline, vertexBuffer, "plain",
                            // near each vertex: that vertex's colour
                            Map.of(new int[]{34, 214}, new int[]{255, 0, 0},
                                   new int[]{286, 214}, new int[]{0, 255, 0},
                                   new int[]{160, 26}, new int[]{0, 0, 255},
                                   new int[]{5, 5}, new int[]{0, 0, 0}),
                            (cmdbuf, arena) -> pushUniforms(cmdbuf, arena, prepared,
                                    identity(), identity(), 1f));
                    // ColorModulator 0.5 halves every channel.
                    checkFrame(device, target, pipeline, vertexBuffer, "modulator 0.5",
                            Map.of(new int[]{34, 214}, new int[]{127, 0, 0},
                                   new int[]{286, 214}, new int[]{0, 127, 0},
                                   new int[]{160, 26}, new int[]{0, 0, 127}),
                            (cmdbuf, arena) -> pushUniforms(cmdbuf, arena, prepared,
                                    identity(), identity(), 0.5f));
                    // Projection and model-view are now both non-trivial: the
                    // projection halves the triangle, the model-view shifts it
                    // right by 0.6 world units. The order they are applied in
                    // decides where it lands — half(x + 0.6) puts its left edge at
                    // x = 0.1 NDC, half(x) + 0.6 would put it at 0.4 — so the
                    // sample at x = 0.2 (screen 192) is inside the triangle only
                    // if each matrix reached its own block. Its colour is the
                    // barycentric mix at that point: 0.375 red, 0.125 green,
                    // 0.5 blue.
                    checkFrame(device, target, pipeline, vertexBuffer,
                            "shrunken and shifted",
                            Map.of(new int[]{34, 214}, new int[]{0, 0, 0},
                                   new int[]{286, 214}, new int[]{0, 0, 0},
                                   new int[]{160, 20}, new int[]{0, 0, 0},
                                   new int[]{192, 120}, new int[]{96, 32, 128}),
                            (cmdbuf, arena) -> pushUniforms(cmdbuf, arena, prepared,
                                    shiftRight(0.6f), halfScaleProjection(), 1f));
        }
    }

    /** Writes one frame's uniform data, in whatever order the test is probing. */
    @FunctionalInterface
    private interface UniformWriter {
        void push(SdlGpuCommandBuffer cmdbuf, Arena arena) throws Throwable;
    }

    /** Renders one frame with the given uniforms and checks the named pixels. */
    private static void checkFrame(SdlGpuDevice device, SdlGpuOffscreenTarget target,
                                   SdlGpuGraphicsPipeline pipeline, SdlGpuBuffer vertexBuffer,
                                   String label, Map<int[], int[]> samples,
                                   UniformWriter uniforms) throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment pixels = arena.allocate(target.byteSize());
            target.renderToRgba(CLEAR, (pass, width, height) -> {
                SdlGpuCommandBuffer cmdbuf = pass.commandBuffer();
                try (Arena tmp = Arena.ofConfined()) {
                    uniforms.push(cmdbuf, tmp);
                }
                pass.bindGraphicsPipeline(pipeline.handle());
                pass.bindVertexBuffers(0, vertexBuffer);
                pass.drawPrimitives(3, 1, 0, 0);
            }, pixels);

            StringBuilder report = new StringBuilder();
            for (Map.Entry<int[], int[]> sample : samples.entrySet()) {
                int x = sample.getKey()[0];
                int y = sample.getKey()[1];
                int[] expected = sample.getValue();
                int offset = (y * WIDTH + x) * 4;
                int r = pixels.get(ValueLayout.JAVA_BYTE, offset) & 0xFF;
                int g = pixels.get(ValueLayout.JAVA_BYTE, offset + 1) & 0xFF;
                int b = pixels.get(ValueLayout.JAVA_BYTE, offset + 2) & 0xFF;
                report.append(String.format(" (%d,%d)=#%02X%02X%02X~#%02X%02X%02X",
                        x, y, r, g, b, expected[0], expected[1], expected[2]));
                // Tolerance: interpolation moves the colour at a sample a few
                // pixels from its vertex, and 8-bit UNORM rounding is ±1.
                if (!near(r, expected[0]) || !near(g, expected[1]) || !near(b, expected[2])) {
                    throw new IllegalStateException(label + ": pixel (" + x + "," + y + ") is #"
                            + String.format("%02X%02X%02X", r, g, b) + ", expected #"
                            + String.format("%02X%02X%02X", expected[0], expected[1],
                            expected[2]) + " — samples:" + report);
                }
            }
            System.out.println("[Vanilla] " + label + ":" + report);
        }
    }

    private static boolean near(int actual, int expected) {
        return Math.abs(actual - expected) <= 24;
    }

    /**
     * Pushes every uniform block vanilla's two stages declare, at the slot the
     * preparation pass assigned it. An unknown block is an error: silently
     * skipping one would leave the shader reading whatever the slot held before.
     */
    private static void pushUniforms(SdlGpuCommandBuffer cmdbuf, Arena arena,
                                     GlslPrep.Prepared prepared, float[] modelView,
                                     float[] projection, float colorModulator) throws Throwable {
        List<String> vertexBlocks = prepared.vertexStage().uniformBlocks();
        for (int slot = 0; slot < vertexBlocks.size(); slot++) {
            MemorySegment data = blockData(arena, vertexBlocks.get(slot), modelView, projection,
                    colorModulator);
            cmdbuf.pushVertexUniformData(slot, data, (int) data.byteSize());
        }
        List<String> fragmentBlocks = prepared.fragmentStage().uniformBlocks();
        for (int slot = 0; slot < fragmentBlocks.size(); slot++) {
            MemorySegment data = blockData(arena, fragmentBlocks.get(slot), modelView, projection,
                    colorModulator);
            cmdbuf.pushFragmentUniformData(slot, data, (int) data.byteSize());
        }
    }

    private static MemorySegment blockData(Arena arena, String block, float[] modelView,
                                           float[] projection, float colorModulator) {
        switch (block) {
            case "DynamicTransforms" -> {
                // mat4 ModelViewMat; vec4 ColorModulator; vec3 ModelOffset; mat4 TextureMat;
                MemorySegment data = arena.allocate(SIZEOF_DYNAMIC_TRANSFORMS);
                writeMatrix(data, 0, modelView);
                writeVec4(data, 64, colorModulator, colorModulator, colorModulator, 1f);
                writeVec4(data, 80, 0f, 0f, 0f, 0f);
                writeMatrix(data, 96, identity());
                return data;
            }
            case "Projection" -> {
                MemorySegment data = arena.allocate(SIZEOF_PROJECTION);
                writeMatrix(data, 0, projection);
                return data;
            }
            case "Fog" -> {
                // Declared but unused by position_color: zeroed so that if it ever
                // becomes used, fog contributes nothing rather than garbage.
                return arena.allocate(SIZEOF_FOG);
            }
            default -> throw new IllegalStateException("no uniform data for block " + block);
        }
    }

    private static float[] identity() {
        return new float[] {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
    }

    /** Column-major translation, to be multiplied on the left of a position. */
    private static float[] shiftRight(float x) {
        return new float[] {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, x, 0, 0, 1};
    }

    private static float[] halfScaleProjection() {
        return new float[] {0.5f, 0, 0, 0, 0, 0.5f, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
    }

    private static void writeMatrix(MemorySegment dst, long offset, float[] m) {
        for (int i = 0; i < 16; i++) {
            dst.set(ValueLayout.JAVA_FLOAT, offset + (long) i * Float.BYTES, m[i]);
        }
    }

    private static void writeVec4(MemorySegment dst, long offset, float x, float y, float z,
                                  float w) {
        dst.set(ValueLayout.JAVA_FLOAT, offset, x);
        dst.set(ValueLayout.JAVA_FLOAT, offset + 4, y);
        dst.set(ValueLayout.JAVA_FLOAT, offset + 8, z);
        dst.set(ValueLayout.JAVA_FLOAT, offset + 12, w);
    }
}
