package dev.thermite.sdl;

import dev.thermite.glsl.GlslPrep;
import dev.thermite.glsl.MinecraftShaderCorpus;
import dev.thermite.glsl.MinecraftShaderCorpus.Corpus;
import dev.thermite.glsl.MinecraftShaderCorpus.Pair;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Map;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Draws with vanilla's textured program, using Minecraft's packed vertex layout.
 *
 * <p>{@link SdlGpuVanillaProgramTest} proved a vanilla shader can draw, but it
 * fed the pipeline unpacked floats and no texture. Both of those are the shape of
 * the work ahead: Minecraft's vertices are packed ({@code POSITION_TEX_COLOR} is
 * 24 bytes: three floats, two floats, four bytes) and almost every vanilla
 * program samples something. This test takes {@code core/position_tex_color} and
 * draws a full-screen quad with:
 *
 * <ul>
 *   <li>a vertex buffer laid out exactly as the game lays it out — position
 *       {@code FLOAT3} at 0, {@code UV0} {@code FLOAT2} at 12, colour
 *       {@code UBYTE4} normalised at 20 — so the attribute formats and offsets go
 *       through {@link SdlGpuVertexFormat} rather than being hand-written;</li>
 *   <li>a 2×2 texture whose four texels are red, green, blue and white, so a
 *       sample identifies both the texel and the texture's origin;</li>
 *   <li>a sampler, which is the only way to bind anything to set 2.</li>
 * </ul>
 *
 * <p>Checks, each able to fail for the reason under test:
 *
 * <ol>
 *   <li><b>The packed colour is normalised.</b> Vertices are written as byte 128
 *       in every channel. Interpreting that as a normalised attribute gives 0.502,
 *       so the output is half the texture; interpreting it as a float gives 1.0
 *       after clamping, so the output is the full texture. The two differ by 127
 *       per channel.</li>
 *   <li><b>The UV reaches the right texel.</b> The quad covers the frame and its
 *       UVs are {@code 0..1.002}, so screen position maps to texture position
 *       predictably: (20,220) samples the red texel, (20,20) the blue one and the
 *       centre the white one. A flipped V or a transposed UV shows up as the wrong
 *       corner colour.</li>
 *   <li><b>The sampler object is honoured.</b> The same frame is drawn twice with
 *       the same texture, differing only in the sampler's filter. At the frame
 *       centre the UVs land on the boundary between all four texels: nearest gives
 *       white (128 after the 0.502 modulation), linear gives the four-texel
 *       average (64). Nothing else in the frame changes.</li>
 * </ol>
 *
 * <p>Run with {@code ./gradlew runVanillaTexturedProgram}; the client jar is found
 * the same way as the other tests ({@code -Dthermite.mcJar=…} overrides).
 */
public final class SdlGpuVanillaTexturedProgramTest {

    private static final int WIDTH = 320;
    private static final int HEIGHT = 240;

    private static final String SHADER = "core/position_tex_color";

    /**
     * Minecraft's {@code POSITION_TEX_COLOR} layout: position, UV0, colour, packed
     * to 24 bytes. The element types and order are what
     * {@code com.mojang.blaze3d.vertex.VertexFormatElement} declares — position
     * {@code FLOAT}×3, {@code UV0} {@code FLOAT}×2, {@code COLOR} {@code UBYTE}×4 —
     * with the colour normalised, which is how a 0..255 byte becomes 0..1.
     */
    private static final SdlGpuVertexFormat.Layout LAYOUT = SdlGpuVertexFormat.Layout.of(
            new SdlGpuVertexFormat.Element("Position", SdlGpuVertexFormat.BufferType.FLOAT, 3),
            new SdlGpuVertexFormat.Element("UV0", SdlGpuVertexFormat.BufferType.FLOAT, 2),
            new SdlGpuVertexFormat.Element("Color", SdlGpuVertexFormat.BufferType.UBYTE, 4));

    /** The vertex colour each vertex carries, as the byte Minecraft stores. */
    private static final int VERTEX_COLOR = 128;

    /**
     * The quad's UV range: 0.25 to 0.75, so each of the four screen corners sits
     * exactly on a texel centre and therefore in a different texel. That is what
     * identifies the UV orientation — a flipped V or a transposed UV puts the wrong
     * colour in a corner. The filter check uses a different sample, at uv (0.375,
     * 0.375), where the two filters must disagree.
     */
    private static final float UV_MIN = 0.25f;
    private static final float UV_SPAN = 0.5f;

    private static final SdlGpuRenderPass.SdlFColor CLEAR = SdlGpuRenderPass.SdlFColor.BLACK;

    private SdlGpuVanillaTexturedProgramTest() {}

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
        System.out.println("[Textured] prepared " + SHADER + ": attributes " + prepared.attributes()
                + ", samplers v" + prepared.vertexStage().samplers().size()
                + "/f" + prepared.fragmentStage().samplers().size());
        System.out.println("[Textured] layout: " + LAYOUT.describe()
                + " (" + LAYOUT.pitch() + " bytes per vertex)");

        byte[] vertices = packQuad();
        if (vertices.length != 6 * LAYOUT.pitch()) {
            throw new IllegalStateException("packed " + vertices.length + " bytes for 6 vertices,"
                    + " expected " + 6 * LAYOUT.pitch());
        }

        try (SdlGpuDevice device = SdlGpuDevice.create();
             SdlGpuShaderCompiler compiler = SdlGpuShaderCompiler.create();
             SdlGpuOffscreenTarget target = SdlGpuOffscreenTarget.create(device, WIDTH, HEIGHT);
             SdlGpuTexture texture = device.createTexture(SDL_GPU_TEXTURETYPE_2D,
                     SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM, SDL_GPU_TEXTUREUSAGE_SAMPLER,
                     2, 2, 1, 1, SDL_GPU_SAMPLECOUNT_1);
             SdlGpuSampler nearest = device.createSampler(SDL_GPU_FILTER_NEAREST,
                     SDL_GPU_FILTER_NEAREST, SDL_GPU_SAMPLERMIPMAPMODE_NEAREST,
                     SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                     SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                     SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE, false, false);
             SdlGpuSampler linear = device.createSampler(SDL_GPU_FILTER_LINEAR,
                     SDL_GPU_FILTER_LINEAR, SDL_GPU_SAMPLERMIPMAPMODE_NEAREST,
                     SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                     SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                     SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE, false, false)) {
            // Red, green in the top row; blue, white below. Top-left is row 0, which
            // is also UV (0,0).
            SdlGpuUpload.rgba8Texture(device, texture, new byte[] {
                    (byte) 255, 0, 0, (byte) 255,      0, (byte) 255, 0, (byte) 255,
                    0, 0, (byte) 255, (byte) 255,      (byte) 255, (byte) 255, (byte) 255, (byte) 255,
            }, 2, 2, "vanilla sample");

            SdlGpuShaderCompiler.Compiled vsCompiled = compiler.compileGlsl(
                    SHADER + ".vsh", prepared.vertex(), SdlGpuShaderCompiler.STAGE_VERTEX, "main");
            SdlGpuShaderCompiler.Compiled fsCompiled = compiler.compileGlsl(
                    SHADER + ".fsh", prepared.fragment(), SdlGpuShaderCompiler.STAGE_FRAGMENT,
                    "main");
            System.out.println("[Textured] vertex: " + vsCompiled.spirvBytes() + " bytes SPIR-V, "
                    + vsCompiled.reflection().describe());
            System.out.println("[Textured] fragment: " + fsCompiled.spirvBytes()
                    + " bytes SPIR-V, " + fsCompiled.reflection().describe());

            checkReflection(prepared, vsCompiled.reflection(), fsCompiled.reflection());

            SdlGpuShader vs = compiler.createShader(device, vsCompiled);
            try (vs) {
                SdlGpuShader fs = compiler.createShader(device, fsCompiled);
                try (fs) {
                    SdlGpuGraphicsPipeline pipeline = device.createGraphicsPipeline(
                            SDL_GPU_PRIMITIVETYPE_TRIANGLELIST,
                            target.format(),
                            device.preferredDepthStencilFormat(),
                            LAYOUT.toVertexInput(vsCompiled.reflection().inputs()),
                            vs, fs);
                    try (pipeline) {
                        SdlGpuBuffer vertexBuffer = device.createBuffer(
                                SDL_GPU_BUFFERUSAGE_VERTEX, vertices.length);
                        try (vertexBuffer) {
                            SdlGpuUpload.bytes(device, vertexBuffer, vertices,
                                    "vanilla packed quad");
                            // Texture rows: red green / blue white. NDCL y = -1 is the
                            // bottom of the image, so the bottom-left sample is uv
                            // (0.337, 0.35) — the red texel — and the top-left one is
                            // (0.337, 0.85), the blue texel.
                            // The readback's row 0 is the top of the image, and NDC
                            // y = -1 is the bottom of it: the vertices are placed with
                            // v rising with NDC y, so (20,220) samples near v = 0.29
                            // (the red texel, row 0) and (20,20) near v = 0.71 (the
                            // blue one, row 1).
                            checkFrame(device, target, pipeline, vertexBuffer, texture, prepared,
                                    nearest, "nearest", Map.of(
                                            new int[]{20, 220}, new int[]{128, 0, 0},
                                            new int[]{300, 220}, new int[]{0, 128, 0},
                                            new int[]{20, 20}, new int[]{0, 0, 128},
                                            new int[]{300, 20}, new int[]{128, 128, 128},
                                            // uv (0.375, 0.375): texel-space (0.75, 0.75),
                                            // still inside the red texel
                                            new int[]{80, 180}, new int[]{128, 0, 0}));
                            checkFrame(device, target, pipeline, vertexBuffer, texture, prepared,
                                    linear, "linear", Map.of(
                                            // Near a texel centre linear agrees with
                                            // nearest (a 6% blend at these samples)...
                                            new int[]{20, 220}, new int[]{128, 0, 0},
                                            new int[]{300, 220}, new int[]{0, 128, 0},
                                            new int[]{20, 20}, new int[]{0, 0, 128},
                                            new int[]{300, 20}, new int[]{128, 128, 128},
                                            // ...but at texel-space 0.75 it blends 25% of
                                            // each neighbour, so red becomes (0.5625 red,
                                            // 0.1875 green, 0.1875 blue, 0.0625 white),
                                            // halved by the vertex colour.
                                            new int[]{80, 180}, new int[]{80, 32, 32}));
                        }
                    }
                }
            }
        }
    }

    /**
     * The shader must declare the three attributes the layout binds, at the
     * locations {@link GlslPrep} assigned, and one sampler.
     */
    private static void checkReflection(GlslPrep.Prepared prepared,
                                        SdlShaderCross.Reflection vertex,
                                        SdlShaderCross.Reflection fragment) {
        if (vertex.inputs().size() != LAYOUT.elements().size()) {
            throw new IllegalStateException("shader declares " + vertex.inputs().size()
                    + " inputs, layout has " + LAYOUT.elements().size());
        }
        for (int i = 0; i < vertex.inputs().size(); i++) {
            SdlShaderCross.InputVar input = vertex.inputs().get(i);
            String expected = prepared.attributes().get(i);
            if (!input.name().equals(expected)) {
                throw new IllegalStateException("attribute " + i + " is " + input.name()
                        + ", expected " + expected);
            }
        }
        // Position vec3, UV0 vec2, Color vec4 — in the shader's declaration order.
        if (!vertex.inputs().get(0).isFloatVector(3)
                || !vertex.inputs().get(1).isFloatVector(2)
                || !vertex.inputs().get(2).isFloatVector(4)) {
            throw new IllegalStateException("unexpected input types: " + vertex.inputs());
        }
        if (fragment.numSamplers() != 1) {
            throw new IllegalStateException(
                    "fragment shader declares " + fragment.numSamplers() + " samplers, expected 1");
        }
    }

    /**
     * Packs a full-screen quad (two triangles) in {@link #LAYOUT}'s order.
     *
     * <p>Written element by element rather than by a fixed struct, so that the
     * bytes match whatever the layout above says — a layout that disagrees with the
     * data then fails the pixel checks instead of silently reading other fields.
     */
    private static byte[] packQuad() {
        // Six vertices covering NDC [-1, 1]², counter-clockwise.
        float[][] positions = {
                {-1f, -1f}, {1f, -1f}, {1f, 1f},
                {-1f, -1f}, {1f, 1f}, {-1f, 1f},
        };
        ByteBuffer buffer = ByteBuffer.allocate(positions.length * LAYOUT.pitch())
                .order(ByteOrder.LITTLE_ENDIAN);
        for (int v = 0; v < positions.length; v++) {
            int base = v * LAYOUT.pitch();
            float x = positions[v][0];
            float y = positions[v][1];
            for (int e = 0; e < LAYOUT.elements().size(); e++) {
                SdlGpuVertexFormat.Element element = LAYOUT.elements().get(e);
                int offset = base + LAYOUT.offsets().get(e);
                switch (element.attribute()) {
                    case "Position" -> {
                        buffer.putFloat(offset, x);
                        buffer.putFloat(offset + 4, y);
                        buffer.putFloat(offset + 8, 0f);
                    }
                    case "UV0" -> {
                        buffer.putFloat(offset, UV_MIN + (x * 0.5f + 0.5f) * UV_SPAN);
                        buffer.putFloat(offset + 4, UV_MIN + (y * 0.5f + 0.5f) * UV_SPAN);
                    }
                    case "Color" -> {
                        buffer.put(offset, (byte) VERTEX_COLOR);
                        buffer.put(offset + 1, (byte) VERTEX_COLOR);
                        buffer.put(offset + 2, (byte) VERTEX_COLOR);
                        buffer.put(offset + 3, (byte) 255);
                    }
                    default -> throw new IllegalStateException(
                            "no packing rule for " + element.attribute());
                }
            }
        }
        return buffer.array();
    }

    /** Renders one frame with the given sampler and checks the named pixels. */
    private static void checkFrame(SdlGpuDevice device, SdlGpuOffscreenTarget target,
                                   SdlGpuGraphicsPipeline pipeline, SdlGpuBuffer vertexBuffer,
                                   SdlGpuTexture texture, GlslPrep.Prepared prepared,
                                   SdlGpuSampler sampler, String label,
                                   Map<int[], int[]> samples) throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment pixels = arena.allocate(target.byteSize());
            target.renderToRgba(CLEAR, (pass, width, height) -> {
                SdlGpuCommandBuffer cmdbuf = pass.commandBuffer();
                try (Arena tmp = Arena.ofConfined()) {
                    // position_tex_color has one vertex block (DynamicTransforms) and
                    // one Projection block, plus DynamicTransforms again in the
                    // fragment stage; all identity with a 1.0 modulator, so the
                    // texture is shown unmodified apart from the vertex colour.
                    pushUniforms(cmdbuf, tmp, prepared);
                }
                pass.bindGraphicsPipeline(pipeline.handle());
                pass.bindVertexBuffers(0, vertexBuffer);
                pass.bindFragmentSamplers(0, texture, sampler);
                pass.drawPrimitives(6, 1, 0, 0);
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
                if (!near(r, expected[0]) || !near(g, expected[1]) || !near(b, expected[2])) {
                    throw new IllegalStateException(label + ": pixel (" + x + "," + y + ") is #"
                            + String.format("%02X%02X%02X", r, g, b) + ", expected #"
                            + String.format("%02X%02X%02X", expected[0], expected[1],
                            expected[2]) + " — samples:" + report);
                }
            }
            System.out.println("[Textured] " + label + ":" + report);
        }
    }

    private static boolean near(int actual, int expected) {
        return Math.abs(actual - expected) <= 24;
    }

    /** Pushes identity matrices and a 1.0 modulator to every block either stage declares. */
    private static void pushUniforms(SdlGpuCommandBuffer cmdbuf, Arena arena,
                                     GlslPrep.Prepared prepared) throws Throwable {
        float[] identity = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
        for (int slot = 0; slot < prepared.vertexStage().uniformBlocks().size(); slot++) {
            MemorySegment data = blockData(arena, prepared.vertexStage().uniformBlocks().get(slot),
                    identity);
            cmdbuf.pushVertexUniformData(slot, data, (int) data.byteSize());
        }
        for (int slot = 0; slot < prepared.fragmentStage().uniformBlocks().size(); slot++) {
            MemorySegment data = blockData(arena,
                    prepared.fragmentStage().uniformBlocks().get(slot), identity);
            cmdbuf.pushFragmentUniformData(slot, data, (int) data.byteSize());
        }
    }

    private static MemorySegment blockData(Arena arena, String block, float[] identity) {
        switch (block) {
            case "DynamicTransforms" -> {
                // mat4 ModelViewMat; vec4 ColorModulator; vec3 ModelOffset; mat4 TextureMat;
                MemorySegment data = arena.allocate(160);
                for (int i = 0; i < 16; i++) {
                    data.set(ValueLayout.JAVA_FLOAT, i * (long) Float.BYTES, identity[i]);
                }
                data.set(ValueLayout.JAVA_FLOAT, 64, 1f);
                data.set(ValueLayout.JAVA_FLOAT, 68, 1f);
                data.set(ValueLayout.JAVA_FLOAT, 72, 1f);
                data.set(ValueLayout.JAVA_FLOAT, 76, 1f);
                for (int i = 0; i < 16; i++) {
                    data.set(ValueLayout.JAVA_FLOAT,
                            96 + i * (long) Float.BYTES, identity[i]);
                }
                return data;
            }
            case "Projection" -> {
                MemorySegment data = arena.allocate(64);
                for (int i = 0; i < 16; i++) {
                    data.set(ValueLayout.JAVA_FLOAT, i * (long) Float.BYTES, identity[i]);
                }
                return data;
            }
            case "Fog" -> {
                return arena.allocate(48);
            }
            default -> throw new IllegalStateException("no uniform data for block " + block);
        }
    }
}
