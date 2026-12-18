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
import java.util.List;
import java.util.Map;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Draws with vanilla's block program, using Minecraft's 32-byte block vertex and
 * an index buffer.
 *
 * <p>This is the shape world geometry arrives in. A compiled chunk section is a
 * list of quads: vertices in {@code POSITION_COLOR_TEX_LIGHTMAP_NORMAL} format
 * (position, colour, UV0, UV2, normal, one pad byte — 32 bytes) and an index
 * buffer whose 16-bit indices are relative to four vertices at a time. The
 * {@code block} program also has two things the earlier tests never exercised: a
 * sampler in the <em>vertex</em> stage (the lightmap) and an integer vertex
 * attribute ({@code ivec2 UV2}).
 *
 * <p>The normal is the awkward part. Minecraft stores it as three bytes, SDL has
 * no 3-component byte format, and {@code core/block.vsh} declares {@code in vec3
 * Normal} without ever reading it — the compiler drops the input, so reflection
 * does not report it and the pipeline does not describe it. Its three bytes plus
 * the pad stay in the pitch. {@code core/terrain} does read the normal, so it will
 * need a different answer; see the status doc.
 *
 * <p>Checks:
 *
 * <ol>
 *   <li><b>Indices address the right vertices.</b> Two quads share one buffer, the
 *       second at index offset 6; a wrong base vertex or index size gives the
 *       first quad's colours to the second.</li>
 *   <li><b>{@code UV2} is read as an integer.</b> The lightmap coordinate selects a
 *       texel of the lightmap texture; a normalised binding would turn {@code
 *       (240, 240)} into {@code (1, 1)} and sample the wrong corner, halving or
 *       brightening both quads.</li>
 *   <li><b>The vertex-stage sampler is bound.</b> The lightmap is mid-grey, so the
 *       vertex colour comes out at half intensity; leaving the vertex sampler
 *       unbound samples undefined data and the quads come out black or white.</li>
 * </ol>
 *
 * <p>Run with {@code ./gradlew runVanillaBlockMesh}.
 */
public final class SdlGpuBlockMeshTest {

    private static final int WIDTH = 320;
    private static final int HEIGHT = 240;

    private static final String SHADER = "core/block";

    /**
     * Minecraft's {@code BLOCK} format, element for element:
     * {@code Position} {@code FLOAT}×3, {@code Color} {@code UBYTE}×4, {@code UV0}
     * {@code FLOAT}×2, {@code UV2} {@code SHORT}×2, {@code Normal} {@code BYTE}×3,
     * then one pad byte — 32 bytes, as {@code VertexFormatElement} declares them.
     */
    private static final SdlGpuVertexFormat.Layout LAYOUT = SdlGpuVertexFormat.Layout.of(
            new SdlGpuVertexFormat.Element("Position", SdlGpuVertexFormat.BufferType.FLOAT, 3),
            new SdlGpuVertexFormat.Element("Color", SdlGpuVertexFormat.BufferType.UBYTE, 4),
            new SdlGpuVertexFormat.Element("UV0", SdlGpuVertexFormat.BufferType.FLOAT, 2),
            new SdlGpuVertexFormat.Element("UV2", SdlGpuVertexFormat.BufferType.SHORT, 2),
            new SdlGpuVertexFormat.Element("Normal", SdlGpuVertexFormat.BufferType.BYTE, 3))
            .withPadding(1);

    private static final SdlGpuRenderPass.SdlFColor CLEAR = SdlGpuRenderPass.SdlFColor.BLACK;

    /**
     * Half the lightmap's full-scale sample. {@code block.vsh} samples the lightmap
     * at {@code uv/256 + 0.5/16}, so a uniform grey texture scales the vertex colour
     * by that grey.
     */
    private static final int LIGHTMAP_GREY = 128;

    private SdlGpuBlockMeshTest() {}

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
        System.out.println("[Block] prepared " + SHADER + ": attributes " + prepared.attributes()
                + ", vertex samplers " + prepared.vertexStage().samplers().size()
                + ", fragment samplers " + prepared.fragmentStage().samplers().size());
        System.out.println("[Block] layout: " + LAYOUT.describe());

        try (SdlGpuDevice device = SdlGpuDevice.create();
             SdlGpuShaderCompiler compiler = SdlGpuShaderCompiler.create();
             SdlGpuOffscreenTarget target = SdlGpuOffscreenTarget.create(device, WIDTH, HEIGHT);
             // 4×4 atlas: each texel a different colour, so a sampled texel is
             // identifiable by its colour.
             SdlGpuTexture atlas = device.createTexture(SDL_GPU_TEXTURETYPE_2D,
                     SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM, SDL_GPU_TEXTUREUSAGE_SAMPLER,
                     4, 4, 1, 1, SDL_GPU_SAMPLECOUNT_1);
             // 16×16 uniform grey lightmap: the shader samples it per vertex, so the
             // whole frame is scaled by 128/255 if it is bound correctly.
             SdlGpuTexture lightmap = device.createTexture(SDL_GPU_TEXTURETYPE_2D,
                     SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM, SDL_GPU_TEXTUREUSAGE_SAMPLER,
                     16, 16, 1, 1, SDL_GPU_SAMPLECOUNT_1);
             SdlGpuSampler sampler = device.createSampler(SDL_GPU_FILTER_NEAREST,
                     SDL_GPU_FILTER_NEAREST, SDL_GPU_SAMPLERMIPMAPMODE_NEAREST,
                     SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                     SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                     SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE, false, false)) {
            SdlGpuUpload.rgba8Texture(device, atlas, atlasPixels(), 4, 4, "block atlas");
            SdlGpuUpload.rgba8Texture(device, lightmap, lightmapPixels(), 16, 16, "lightmap");

            SdlGpuShaderCompiler.Compiled vsCompiled = compiler.compileGlsl(
                    SHADER + ".vsh", prepared.vertex(), SdlGpuShaderCompiler.STAGE_VERTEX, "main");
            SdlGpuShaderCompiler.Compiled fsCompiled = compiler.compileGlsl(
                    SHADER + ".fsh", prepared.fragment(), SdlGpuShaderCompiler.STAGE_FRAGMENT,
                    "main");
            System.out.println("[Block] vertex: " + vsCompiled.spirvBytes() + " bytes SPIR-V, "
                    + vsCompiled.reflection().describe());
            System.out.println("[Block] fragment: " + fsCompiled.spirvBytes() + " bytes SPIR-V, "
                    + fsCompiled.reflection().describe());
            checkReflection(vsCompiled.reflection(), fsCompiled.reflection());

            SdlGpuGraphicsPipeline.VertexInputDescription vertexInput =
                    LAYOUT.toVertexInput(vsCompiled.reflection().inputs());
            System.out.println("[Block] bound " + vertexInput.attributes().length
                    + " of " + LAYOUT.elements().size() + " layout elements"
                    + ", vertex blocks " + vsCompiled.uniformBlocks()
                    + " (was " + prepared.vertexStage().uniformBlocks() + ")"
                    + ", vertex samplers " + vsCompiled.samplers()
                    + ", fragment blocks " + fsCompiled.uniformBlocks()
                    + ", fragment samplers " + fsCompiled.samplers());
            if (!vsCompiled.uniformBlocks().containsAll(List.of("DynamicTransforms", "Projection"))
                    || vsCompiled.uniformBlocks().contains("Fog")) {
                throw new IllegalStateException(
                        "expected Fog to be dropped and the other two kept: "
                                + vsCompiled.uniformBlocks());
            }

            byte[] vertices = packQuads();
            // Vanilla hands over quads with no index buffer; the expansion is what a
            // renderer has to add, so the test uses it rather than a literal.
            short[] indices = SdlGpuQuadIndex.expand(8);
            short[] expectedIndices = {0, 1, 2, 0, 2, 3, 4, 5, 6, 4, 6, 7};
            if (!java.util.Arrays.equals(indices, expectedIndices)) {
                throw new IllegalStateException("quad expansion produced "
                        + java.util.Arrays.toString(indices) + ", expected "
                        + java.util.Arrays.toString(expectedIndices));
            }
            System.out.println("[Block] expanded 2 quads into " + indices.length + " indices");
            if (vertices.length != 8 * LAYOUT.pitch()) {
                throw new IllegalStateException("packed " + vertices.length + " bytes for 8 vertices,"
                        + " expected " + 8 * LAYOUT.pitch());
            }

            // Declared block counts, not reflected counts: the vertex stage's Fog
            // block is dropped from the MSL but keeps binding 0, so the shader must
            // declare three slots or Metal leaves buffer(2) unbound. See
            // SdlShaderCross.compileGraphicsShader.
            SdlGpuShader vs = compiler.createShader(device, vsCompiled,
                    vsCompiled.uniformBlocks().size());
            try (vs) {
                SdlGpuShader fs = compiler.createShader(device, fsCompiled,
                        fsCompiled.uniformBlocks().size());
                try (fs) {
                    SdlGpuGraphicsPipeline pipeline = device.createGraphicsPipeline(
                            SDL_GPU_PRIMITIVETYPE_TRIANGLELIST,
                            target.format(),
                            device.preferredDepthStencilFormat(),
                            vertexInput, vs, fs);
                    try (pipeline) {
                        SdlGpuBuffer vertexBuffer = device.createBuffer(
                                SDL_GPU_BUFFERUSAGE_VERTEX, vertices.length);
                        try (vertexBuffer) {
                            SdlGpuBuffer indexBuffer = device.createBuffer(
                                    SDL_GPU_BUFFERUSAGE_INDEX, indices.length * Short.BYTES);
                            try (indexBuffer) {
                                SdlGpuUpload.bytes(device, vertexBuffer, vertices,
                                        "block vertices");
                                SdlGpuUpload.shorts(device, indexBuffer, indices, "block indices");
                                checkFrame(device, target, pipeline, vertexBuffer, indexBuffer,
                                        indices.length, atlas, lightmap, sampler, vsCompiled,
                                        fsCompiled);
                            }
                        }
                    }
                }
            }
        }
    }

    private static void checkReflection(SdlShaderCross.Reflection vertex,
                                        SdlShaderCross.Reflection fragment) {
        // The shader declares Position, Color, UV0, UV2, Normal; Normal is unused and
        // the compiler drops it, so four inputs survive.
        if (vertex.inputs().size() != 4) {
            throw new IllegalStateException(
                    "expected 4 live vertex inputs (Normal dropped), got " + vertex.inputs());
        }
        // Reflection does not keep declaration order (here UV2 comes before UV0), so
        // look the input up by name. UV2 must be an integer vector: it feeds ivec2.
        SdlShaderCross.InputVar uv2 = vertex.inputs().stream()
                .filter(input -> input.name().equals("UV2"))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("no UV2 input: " + vertex.inputs()));
        if (uv2.isFloatVector(2) || uv2.vectorSize() != 2) {
            throw new IllegalStateException("UV2 should be an integer vec2, got " + uv2);
        }
        if (vertex.numSamplers() != 1) {
            throw new IllegalStateException(
                    "vertex stage should sample the lightmap, got " + vertex.numSamplers());
        }
        if (fragment.numSamplers() != 1) {
            throw new IllegalStateException(
                    "fragment stage should sample the atlas, got " + fragment.numSamplers());
        }
    }

    /**
     * Two quads side by side: the left one samples the atlas's red texel and the
     * right one its green texel, with vertex colours chosen so the atlas texel,
     * the colour, and the lightmap each change exactly one channel by a known
     * amount.
     */
    private static byte[] packQuads() {
        // Each quad: x0,y0 .. x1,y1 in NDC, atlas uv, vertex colour bytes.
        float[][] quads = {
                // left quad covers the left half, red atlas texel, white colour
                {-0.9f, -0.9f, -0.1f, 0.9f, 0.125f, 0.125f, 255, 255, 255, 255},
                // right quad covers the right half, cyan atlas texel, half colour
                {0.1f, -0.9f, 0.9f, 0.9f, 0.375f, 0.375f, 128, 128, 128, 255},
        };
        ByteBuffer buffer = ByteBuffer.allocate(8 * LAYOUT.pitch())
                .order(ByteOrder.LITTLE_ENDIAN);
        for (int q = 0; q < quads.length; q++) {
            float[] quad = quads[q];
            float x0 = quad[0], y0 = quad[1], x1 = quad[2], y1 = quad[3];
            float u = quad[4], v = quad[5];
            float[] positions = {
                    x0, y0, x1, y0, x1, y1, x0, y1,
            };
            for (int corner = 0; corner < 4; corner++) {
                int base = (q * 4 + corner) * LAYOUT.pitch();
                for (int e = 0; e < LAYOUT.elements().size(); e++) {
                    SdlGpuVertexFormat.Element element = LAYOUT.elements().get(e);
                    int offset = base + LAYOUT.offsets().get(e);
                    switch (element.attribute()) {
                        case "Position" -> {
                            buffer.putFloat(offset, positions[corner * 2]);
                            buffer.putFloat(offset + 4, positions[corner * 2 + 1]);
                            buffer.putFloat(offset + 8, 0f);
                        }
                        case "Color" -> {
                            buffer.put(offset, (byte) quad[6]);
                            buffer.put(offset + 1, (byte) quad[7]);
                            buffer.put(offset + 2, (byte) quad[8]);
                            buffer.put(offset + 3, (byte) quad[9]);
                        }
                        case "UV0" -> {
                            buffer.putFloat(offset, u);
                            buffer.putFloat(offset + 4, v);
                        }
                        case "UV2" -> {
                            // Lightmap coordinates, integer shorts: full block light
                            // and full sky light.
                            buffer.putShort(offset, (short) 240);
                            buffer.putShort(offset + 2, (short) 240);
                        }
                        case "Normal" -> {
                            buffer.put(offset, (byte) 0);
                            buffer.put(offset + 1, (byte) 0);
                            buffer.put(offset + 2, (byte) 127);
                        }
                        default -> throw new IllegalStateException(
                                "no packing rule for " + element.attribute());
                    }
                }
            }
        }
        return buffer.array();
    }

    /** Renders the two quads and checks the pixels. */
    private static void checkFrame(SdlGpuDevice device, SdlGpuOffscreenTarget target,
                                   SdlGpuGraphicsPipeline pipeline, SdlGpuBuffer vertexBuffer,
                                   SdlGpuBuffer indexBuffer, int indexCount,
                                   SdlGpuTexture atlas, SdlGpuTexture lightmap,
                                   SdlGpuSampler sampler, SdlGpuShaderCompiler.Compiled vertex,
                                   SdlGpuShaderCompiler.Compiled fragment) throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment pixels = arena.allocate(target.byteSize());
            target.renderToRgba(CLEAR, (pass, width, height) -> {
                SdlGpuCommandBuffer cmdbuf = pass.commandBuffer();
                try (Arena tmp = Arena.ofConfined()) {
                    pushUniforms(cmdbuf, tmp, vertex, fragment);
                }
                pass.bindGraphicsPipeline(pipeline.handle());
                pass.bindVertexBuffers(0, vertexBuffer);
                pass.bindIndexBuffer(indexBuffer, 0, SDL_GPU_INDEXELEMENTSIZE_16BIT);
                pass.bindVertexSamplers(0, lightmap, sampler);
                pass.bindFragmentSamplers(0, atlas, sampler);
                pass.drawIndexedPrimitives(indexCount, 1, 0, 0, 0);
            }, pixels);

            // The left quad is white colour × red atlas texel × grey lightmap;
            // the right one is half-grey colour × cyan texel × grey lightmap.
            Map<int[], int[]> samples = Map.of(
                    new int[]{40, 120}, new int[]{128, 0, 0},
                    new int[]{280, 120}, new int[]{0, 64, 64},
                    // the gap between the quads is the clear colour
                    new int[]{160, 120}, new int[]{0, 0, 0});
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
                    throw new IllegalStateException("block mesh: pixel (" + x + "," + y + ") is #"
                            + String.format("%02X%02X%02X", r, g, b) + ", expected #"
                            + String.format("%02X%02X%02X", expected[0], expected[1],
                            expected[2]) + " — samples:" + report);
                }
            }
            System.out.println("[Block] indexed quads:" + report);
        }
    }

    private static boolean near(int actual, int expected) {
        return Math.abs(actual - expected) <= 24;
    }

    /**
     * 4×4 atlas with a distinct colour per texel, so the sampled texel is
     * identifiable: (0,0) red, (1,0) green, (2,0) blue, (3,0) yellow, (0,1)
     * magenta, (1,1) cyan, (2,1) white, (3,1) grey.
     */
    private static byte[] atlasPixels() {
        int[][] texels = {
                {255, 0, 0}, {0, 255, 0}, {0, 0, 255}, {255, 255, 0},
                {255, 0, 255}, {0, 255, 255}, {255, 255, 255}, {128, 128, 128},
        };
        byte[] pixels = new byte[4 * 4 * 4];
        for (int i = 0; i < 16; i++) {
            int[] texel = texels[i % texels.length];
            pixels[i * 4] = (byte) texel[0];
            pixels[i * 4 + 1] = (byte) texel[1];
            pixels[i * 4 + 2] = (byte) texel[2];
            pixels[i * 4 + 3] = (byte) 255;
        }
        return pixels;
    }

    /**
     * 16×16 lightmap that is {@link #LIGHTMAP_GREY} at the texel UV2 = (240, 240)
     * selects — {@code uv/256 + 0.5/16} = 0.969, the last texel — and a quarter as
     * bright everywhere else.
     *
     * <p>The difference is what makes the integer-attribute check work: a normalised
     * binding turns 240 into 0.007, which clamps to the *first* texel, so the frame
     * comes out at 64 instead of 128 per channel.
     */
    private static byte[] lightmapPixels() {
        byte[] pixels = new byte[16 * 16 * 4];
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
                int value = (x == 15 && y == 15) ? LIGHTMAP_GREY : LIGHTMAP_GREY / 4;
                int i = (y * 16 + x) * 4;
                pixels[i] = (byte) value;
                pixels[i + 1] = (byte) value;
                pixels[i + 2] = (byte) value;
                pixels[i + 3] = (byte) 255;
            }
        }
        return pixels;
    }

    /**
     * Pushes the blocks the compiler kept, in the order it kept them — which is the
     * slot order, not the order the source declared them in.
     */
    private static void pushUniforms(SdlGpuCommandBuffer cmdbuf, Arena arena,
                                     SdlGpuShaderCompiler.Compiled vertex,
                                     SdlGpuShaderCompiler.Compiled fragment) throws Throwable {
        float[] identity = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
        for (int slot = 0; slot < vertex.uniformBlocks().size(); slot++) {
            MemorySegment data = blockData(arena, vertex.uniformBlocks().get(slot), identity);
            cmdbuf.pushVertexUniformData(slot, data, (int) data.byteSize());
        }
        for (int slot = 0; slot < fragment.uniformBlocks().size(); slot++) {
            MemorySegment data = blockData(arena, fragment.uniformBlocks().get(slot), identity);
            cmdbuf.pushFragmentUniformData(slot, data, (int) data.byteSize());
        }
    }

    private static MemorySegment blockData(Arena arena, String block, float[] identity) {
        switch (block) {
            case "DynamicTransforms" -> {
                MemorySegment data = arena.allocate(160);
                for (int i = 0; i < 16; i++) {
                    data.set(ValueLayout.JAVA_FLOAT, i * (long) Float.BYTES, identity[i]);
                }
                data.set(ValueLayout.JAVA_FLOAT, 64, 1f);
                data.set(ValueLayout.JAVA_FLOAT, 68, 1f);
                data.set(ValueLayout.JAVA_FLOAT, 72, 1f);
                data.set(ValueLayout.JAVA_FLOAT, 76, 1f);
                for (int i = 0; i < 16; i++) {
                    data.set(ValueLayout.JAVA_FLOAT, 96 + i * (long) Float.BYTES, identity[i]);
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
                // Fog ends immediately, so apply_fog leaves the colour alone.
                MemorySegment data = arena.allocate(48);
                return data;
            }
            default -> throw new IllegalStateException("no uniform data for block " + block);
        }
    }
}
