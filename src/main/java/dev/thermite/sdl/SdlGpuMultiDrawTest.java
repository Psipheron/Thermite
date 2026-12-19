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

import static dev.thermite.sdl.SdlNative.*;

/**
 * Draws several quads with several draw calls and measures where each one landed.
 *
 * <p>This exists because one pass with several draws lost everything after the
 * first: a 320×240 whole-view pass with one section covered 11,960 pixels and the
 * same pass with two sections covered zero. The likely suspects are the per-draw
 * uniform push and the per-draw {@code firstVertex}/{@code firstIndex} slice, and
 * neither can be bisected in the game — a client run takes minutes. Here each
 * draw is separated from the next by exactly one thing, so the answers come in
 * seconds.
 *
 * <p>The quads sit at different x positions in one vertex buffer, each with its
 * own slice of the index buffer, and are moved apart by pushing
 * {@code DynamicTransforms.ModelOffset} before each draw. Coverage is reported
 * per column band, one band per quad: a quad drawn in its own place lights up its
 * own band, and a quad drawn where another one already is adds nothing. That is
 * what makes "the push stopped being applied" visible, which a single pixel total
 * cannot show.
 *
 * <p><b>What it found.</b> Four per-draw pushes to one slot take effect; the fifth
 * and every one after it is ignored, and those draws keep whatever was bound at
 * the fourth:
 *
 * <pre>
 * 8 quads, 1024 bytes of vertices, 48 indices, pitch 32
 *  1 draw(s), push per draw: 1482 px, box [6, 101, 44, 138], bands [1292, 190, 0, 0, 0, 0, 0, 0]
 *  2 draw(s), push per draw: 2926 px, box [6, 101, 82, 138], bands [1292, 1520, 114, 0, ...]
 *  3 draw(s), push per draw: 4408 px, box [6, 101, 121, 138], bands [1292, 1520, 1520, 76, ...]
 *  4 draw(s), push per draw: 5852 px, box [6, 101, 159, 138], bands [1292, 1520, 1520, 1520, 0, ...]
 *  8 draw(s), push per draw: 5852 px, box [6, 101, 159, 138], bands [1292, 1520, 1520, 1520, 0, ...]
 *  8 draw(s), one push:      1482 px, box [6, 101, 44, 138]
 *  8 draw(s), two pushes each: 5852 px, box [6, 101, 159, 138], bands [1292, 1520, 1520, 1520, 0, ...]
 *  8 draw(s), all pushes first: 1482 px, box [275, 101, 313, 138]
 *  8 draw(s), one pass each:  5852 px, box [6, 101, 159, 138], bands [1292, 1520, 1520, 1520, 0, ...]
 *  8 one-quad command buffers: 11704 px, box [6, 101, 313, 138]
 * </pre>
 *
 * <p>The last three lines are what separate the explanations:
 *
 * <ul>
 *   <li><b>Pushes are state, not a queue.</b> Pushing all eight blocks before the
 *       first draw leaves every draw on the <em>last</em> block's offset — one quad
 *       on screen at x 275-313 — so a push is "the value for subsequent draws",
 *       not a snapshot attached to a draw.</li>
 *   <li><b>The ceiling is not a count of pushes.</b> Two pushes before every draw
 *       (16 pushes, 8 draws) places exactly four quads, the same as one push per
 *       draw. It is not a count of draws either: the terrain pass issues thousands
 *       of draws from one push.</li>
 *   <li><b>It is per command buffer, not per pass.</b> Eight render passes in one
 *       command buffer, each with its own push and draw, still places four. Eight
 *       separate command buffers place all eight: 11704 px covering every band, so
 *       the data, the layout, the matrix and the memory lifetime are all fine.</li>
 * </ul>
 *
 * <p>Keeping the pushed memory alive until after submit changes nothing, so it is
 * not a lifetime bug in this test. What the ceiling <em>is</em> remains unknown:
 * SDL 3.4.14 documents four uniform <em>slots</em> per stage (four different
 * blocks, each pushed repeatedly), and its Metal backend appends every push to a
 * 32 KiB per-slot ring with 256-byte alignment
 * ({@code UNIFORM_BUFFER_SIZE 32768}, {@code SDL_gpu_metal.m}) and rebinds from
 * {@code drawOffset} at each draw, which is the dynamic-offset design this test
 * would expect to work. It does not, and the earlier reading of the number four as
 * "the four slots SDL mentions" was wrong — the two fours are different things.
 *
 * <p>What a renderer does with that: bake per-draw data into geometry and push
 * once. The whole-view pass adds each section's {@code ChunkPosition -
 * CameraBlockPos + CameraOffset} to its vertices and selects slices with
 * {@code firstVertex}/{@code firstIndex}; 47 sections, four pushes, every section
 * drawn. The same shape is the plan for entities.
 *
 * <p>Run with {@code ./gradlew runMultiDraw}.
 */
public final class SdlGpuMultiDrawTest {

    private static final int WIDTH = 320;
    private static final int HEIGHT = 240;
    private static final String SHADER = "core/block";
    private static final SdlGpuRenderPass.SdlFColor CLEAR = SdlGpuRenderPass.SdlFColor.BLACK;

    /** Four quads, left to right, in one buffer. */
    private static final int QUADS = 8;

    private static final SdlGpuVertexFormat.Layout LAYOUT = SdlGpuVertexFormat.Layout.of(
            new SdlGpuVertexFormat.Element("Position", SdlGpuVertexFormat.BufferType.FLOAT, 3),
            new SdlGpuVertexFormat.Element("Color", SdlGpuVertexFormat.BufferType.UBYTE, 4),
            new SdlGpuVertexFormat.Element("UV0", SdlGpuVertexFormat.BufferType.FLOAT, 2),
            new SdlGpuVertexFormat.Element("UV2", SdlGpuVertexFormat.BufferType.SHORT, 2),
            new SdlGpuVertexFormat.Element("Normal", SdlGpuVertexFormat.BufferType.BYTE, 3))
            .withPadding(1);

    private SdlGpuMultiDrawTest() {}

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
        GlslPrep.Prepared prepared = GlslPrep.prepare(pair.vertex(), pair.fragment(),
                corpus.includes());

        try (SdlGpuDevice device = SdlGpuDevice.create();
             SdlGpuShaderCompiler compiler = SdlGpuShaderCompiler.create();
             SdlGpuOffscreenTarget target = SdlGpuOffscreenTarget.create(device, WIDTH, HEIGHT);
             SdlGpuTexture atlas = device.createTexture(SDL_GPU_TEXTURETYPE_2D,
                     SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM, SDL_GPU_TEXTUREUSAGE_SAMPLER,
                     4, 4, 1, 1, SDL_GPU_SAMPLECOUNT_1);
             SdlGpuTexture lightmap = device.createTexture(SDL_GPU_TEXTURETYPE_2D,
                     SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM, SDL_GPU_TEXTUREUSAGE_SAMPLER,
                     16, 16, 1, 1, SDL_GPU_SAMPLECOUNT_1);
             SdlGpuSampler sampler = device.createSampler(SDL_GPU_FILTER_NEAREST,
                     SDL_GPU_FILTER_NEAREST, SDL_GPU_SAMPLERMIPMAPMODE_NEAREST,
                     SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                     SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                     SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE, false, false)) {
            SdlGpuUpload.rgba8Texture(device, atlas, atlasPixels(), 4, 4, "atlas");
            SdlGpuUpload.rgba8Texture(device, lightmap, solid(255), 16, 16, "lightmap");

            SdlGpuShaderCompiler.Compiled vsCompiled = compiler.compileGlsl(SHADER + ".vsh",
                    prepared.vertex(), SdlGpuShaderCompiler.STAGE_VERTEX, "main");
            SdlGpuShaderCompiler.Compiled fsCompiled = compiler.compileGlsl(SHADER + ".fsh",
                    prepared.fragment(), SdlGpuShaderCompiler.STAGE_FRAGMENT, "main");
            SdlGpuGraphicsPipeline.VertexInputDescription vertexInput =
                    LAYOUT.toVertexInput(vsCompiled.reflection().inputs());

            byte[] vertices = packQuads();
            short[] indices = SdlGpuQuadIndex.expand(QUADS * 4);
            System.out.println("[MultiDraw] " + QUADS + " quads, " + vertices.length
                    + " bytes of vertices, " + indices.length + " indices, pitch "
                    + LAYOUT.pitch());

            SdlGpuShader vs = compiler.createShader(device, vsCompiled,
                    vsCompiled.uniformBlocks().size());
            try (vs) {
                SdlGpuShader fs = compiler.createShader(device, fsCompiled,
                        fsCompiled.uniformBlocks().size());
                try (fs) {
                    SdlGpuGraphicsPipeline pipeline = device.createGraphicsPipeline(
                            SDL_GPU_PRIMITIVETYPE_TRIANGLELIST, target.format(),
                            device.preferredDepthStencilFormat(), vertexInput, vs, fs,
                            SDL_GPU_CULLMODE_NONE);
                    try (pipeline) {
                        SdlGpuBuffer vertexBuffer = device.createBuffer(
                                SDL_GPU_BUFFERUSAGE_VERTEX, vertices.length);
                        try (vertexBuffer) {
                            SdlGpuBuffer indexBuffer = device.createBuffer(
                                    SDL_GPU_BUFFERUSAGE_INDEX, indices.length * Short.BYTES);
                            try (indexBuffer) {
                                SdlGpuUpload.bytes(device, vertexBuffer, vertices, "quads");
                                SdlGpuUpload.shorts(device, indexBuffer, indices, "quad indices");

                                for (int draws = 1; draws <= QUADS; draws++) {
                                    float[] pixels = render(device, target, pipeline, vertexBuffer,
                                            indexBuffer, 0, draws, Mode.INTERLEAVED, atlas,
                                            lightmap, sampler, vsCompiled, fsCompiled);
                                    int covered = countCovered(pixels);
                                    int[] box = boundingBox(pixels);
                                    System.out.println("[MultiDraw] " + draws + " draw(s), "
                                            + "push per draw: " + covered + " px, box "
                                            + java.util.Arrays.toString(box) + ", bands "
                                            + java.util.Arrays.toString(bands(pixels)));
                                }
                                float[] onePush = render(device, target, pipeline, vertexBuffer,
                                        indexBuffer, 0, QUADS, Mode.ONE_PUSH, atlas, lightmap,
                                        sampler, vsCompiled, fsCompiled);
                                System.out.println("[MultiDraw] " + QUADS + " draw(s), one push: "
                                        + countCovered(onePush) + " px, box "
                                        + java.util.Arrays.toString(boundingBox(onePush)));
                                // Two pushes per draw: a ceiling counted in pushes places half
                                // as many quads; one counted in draws places them all.
                                float[] doubled = render(device, target, pipeline, vertexBuffer,
                                        indexBuffer, 0, QUADS, Mode.DOUBLE_PUSH, atlas, lightmap,
                                        sampler, vsCompiled, fsCompiled);
                                System.out.println("[MultiDraw] " + QUADS
                                        + " draw(s), two pushes each: " + countCovered(doubled)
                                        + " px, box "
                                        + java.util.Arrays.toString(boundingBox(doubled))
                                        + ", bands " + java.util.Arrays.toString(bands(doubled)));
                                // Every push first, then every draw: if the binding is applied
                                // at draw time, all quads land on the last push's offset.
                                float[] pushedFirst = render(device, target, pipeline,
                                        vertexBuffer, indexBuffer, 0, QUADS, Mode.PUSH_ALL_FIRST,
                                        atlas, lightmap, sampler, vsCompiled, fsCompiled);
                                System.out.println("[MultiDraw] " + QUADS
                                        + " draw(s), all pushes first: " + countCovered(pushedFirst)
                                        + " px, box "
                                        + java.util.Arrays.toString(boundingBox(pushedFirst)));
                                // One render pass per draw, same command buffer: does a new
                                // pass give the uniform binding a fresh budget?
                                float[] perPass = render(device, target, pipeline, vertexBuffer,
                                        indexBuffer, 0, QUADS, Mode.PASS_PER_DRAW, atlas,
                                        lightmap, sampler, vsCompiled, fsCompiled);
                                System.out.println("[MultiDraw] " + QUADS
                                        + " draw(s), one pass each: " + countCovered(perPass)
                                        + " px, box "
                                        + java.util.Arrays.toString(boundingBox(perPass))
                                        + ", bands " + java.util.Arrays.toString(bands(perPass)));
                                // One quad per command buffer: the same per-draw push, but no
                                // second push in the same command buffer. If this places all
                                // quads and the interleaved case above does not, the ceiling is
                                // per command buffer and not in the data.
                                float[] split = new float[WIDTH * HEIGHT * 3];
                                for (int quad = 0; quad < QUADS; quad++) {
                                    float[] one = render(device, target, pipeline, vertexBuffer,
                                            indexBuffer, quad, 1, Mode.INTERLEAVED, atlas,
                                            lightmap, sampler, vsCompiled, fsCompiled);
                                    for (int i = 0; i < split.length; i++) {
                                        split[i] = Math.max(split[i], one[i]);
                                    }
                                }
                                System.out.println("[MultiDraw] " + QUADS
                                        + " one-quad command buffers: " + countCovered(split)
                                        + " px, box " + java.util.Arrays.toString(
                                                boundingBox(split)));
                            }
                        }
                    }
                }
            }
        }
    }

    /** How the per-draw uniform is ordered against the draws that read it. */
    private enum Mode {
        /** Push, draw, push, draw: the shape a per-draw uniform wants. */
        INTERLEAVED,
        /** Two pushes before each draw: is the ceiling counted in pushes? */
        DOUBLE_PUSH,
        /** One push for every draw: all quads must land on the same offset. */
        ONE_PUSH,
        /** Every push first, then every draw. */
        PUSH_ALL_FIRST,
        /** One render pass per draw, each into the same textures with LOAD. */
        PASS_PER_DRAW,
    }

    private static float[] render(SdlGpuDevice device, SdlGpuOffscreenTarget target,
                                  SdlGpuGraphicsPipeline pipeline, SdlGpuBuffer vertexBuffer,
                                  SdlGpuBuffer indexBuffer, int firstQuad, int draws, Mode mode,
                                  SdlGpuTexture atlas, SdlGpuTexture lightmap,
                                  SdlGpuSampler sampler,
                                  SdlGpuShaderCompiler.Compiled vsCompiled,
                                  SdlGpuShaderCompiler.Compiled fsCompiled) throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment pixels = arena.allocate(target.byteSize());
            // Every pushed block lives in this arena, which stays open until after the
            // command buffer has been submitted: whether SDL copies push data or holds
            // the pointer is exactly what this test is for.
            MemorySegment frames = arena.allocate(160L * (1 + draws));
            target.renderToRgba(CLEAR, (pass, width, height) -> {
                SdlGpuCommandBuffer cmdbuf = pass.commandBuffer();
                MemorySegment scratchBlock = frames.asSlice(0, 160);
                for (int stage = 0; stage < 2; stage++) {
                    List<String> blocks = stage == 0
                            ? vsCompiled.uniformBlocks() : fsCompiled.uniformBlocks();
                    for (int slot = 0; slot < blocks.size(); slot++) {
                        MemorySegment data = blockData(scratchBlock, blocks.get(slot));
                        if (stage == 0) {
                            cmdbuf.pushVertexUniformData(slot, data, (int) data.byteSize());
                        } else {
                            cmdbuf.pushFragmentUniformData(slot, data, (int) data.byteSize());
                        }
                    }
                }
                SdlGpuRenderPass[] current = {pass};
                Runnable bindAll = () -> {
                    try {
                        current[0].bindGraphicsPipeline(pipeline.handle());
                        current[0].bindVertexBuffers(0, vertexBuffer);
                        current[0].bindIndexBuffer(indexBuffer, 0,
                                SDL_GPU_INDEXELEMENTSIZE_16BIT);
                        current[0].bindVertexSamplers(0, lightmap, sampler);
                        current[0].bindFragmentSamplers(0, atlas, sampler);
                    } catch (Throwable t) {
                        throw new IllegalStateException(t);
                    }
                };
                bindAll.run();
                int transformSlot = vsCompiled.uniformBlocks().indexOf("DynamicTransforms");
                if (mode == Mode.PUSH_ALL_FIRST) {
                    for (int i = 0; i < draws; i++) {
                        cmdbuf.pushVertexUniformData(transformSlot,
                                transforms(frames, i, firstQuad + i), 160);
                    }
                }
                for (int i = 0; i < draws; i++) {
                    if (mode == Mode.PASS_PER_DRAW && i > 0) {
                        // Same command buffer, new pass, colour and depth loaded.
                        current[0].end();
                        current[0] = cmdbuf.beginRenderPass(
                                new SdlGpuRenderPass.ColorTargetInfo[] {
                                        SdlGpuRenderPass.ColorTargetInfo.forLoad(
                                                target.colourTexture().handle())
                                },
                                SdlGpuRenderPass.DepthStencilTargetInfo.forLoad(
                                        target.depthTexture().handle()));
                        bindAll.run();
                    }
                    if (mode == Mode.INTERLEAVED || mode == Mode.DOUBLE_PUSH
                            || mode == Mode.PASS_PER_DRAW
                            || (mode == Mode.ONE_PUSH && i == 0)) {
                        cmdbuf.pushVertexUniformData(transformSlot,
                                transforms(frames, i, firstQuad + i), 160);
                    }
                    if (mode == Mode.DOUBLE_PUSH) {
                        // A throwaway push of the same data first: the second push is the
                        // one the draw must use, so a ceiling counted in pushes shows up as
                        // half as many placed quads.
                        cmdbuf.pushVertexUniformData(transformSlot,
                                transforms(frames, 0, firstQuad + i), 160);
                    }
                    current[0].drawIndexedPrimitives(6, 1, i * 6, i * 4, 0);
                }
                if (mode == Mode.PASS_PER_DRAW && !current[0].ended()) {
                    // The only pass this test ends itself is the last one; the
                    // target closes the pass it opened when a scene leaves it open.
                    current[0].end();
                }
            }, pixels);
            return toFloats(pixels);
        }
    }

    /** {@code DynamicTransforms} for quad {@code quad}, written into block {@code slot}. */
    private static MemorySegment transforms(MemorySegment frames, int slot, int quad) {
        MemorySegment transforms = frames.asSlice(160L * (slot + 1), 160);
        writeIdentity(transforms, 0);
        transforms.set(ValueLayout.JAVA_FLOAT, 64, 1f);      // ColorModulator
        transforms.set(ValueLayout.JAVA_FLOAT, 68, 1f);
        transforms.set(ValueLayout.JAVA_FLOAT, 72, 1f);
        transforms.set(ValueLayout.JAVA_FLOAT, 76, 1f);
        // ModelOffset: shift this quad to its own place on screen.
        transforms.set(ValueLayout.JAVA_FLOAT, 80, (quad - 3.5f) * 2f);
        transforms.set(ValueLayout.JAVA_FLOAT, 84, 0f);
        transforms.set(ValueLayout.JAVA_FLOAT, 88, 0f);
        writeIdentity(transforms, 96);
        return transforms;
    }

    private static MemorySegment blockData(MemorySegment data, String block) {
        switch (block) {
            case "DynamicTransforms" -> {
                writeIdentity(data, 0);
                data.set(ValueLayout.JAVA_FLOAT, 64, 1f);
                data.set(ValueLayout.JAVA_FLOAT, 68, 1f);
                data.set(ValueLayout.JAVA_FLOAT, 72, 1f);
                data.set(ValueLayout.JAVA_FLOAT, 76, 1f);
                writeIdentity(data, 96);
                return data;
            }
            case "Projection" -> {
                // A 16-block-wide orthographic box, so 4 quads at x = -4.5..4.5 fit.
                float[] m = {
                        0.12f, 0f, 0f, 0f,
                        0f, 0.12f * WIDTH / HEIGHT, 0f, 0f,
                        0f, 0f, -0.001f, 0f,
                        0f, 0f, 0f, 1f,
                };
                writeMatrix(data, 0, m);
                return data;
            }
            case "Fog" -> {
                return data;
            }
            default -> throw new IllegalStateException("no data for " + block);
        }
    }

    private static void writeIdentity(MemorySegment dst, long offset) {
        writeMatrix(dst, offset, new float[] {1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f,
                0f, 0f, 0f, 1f});
    }

    private static void writeMatrix(MemorySegment dst, long offset, float[] m) {
        for (int i = 0; i < 16; i++) {
            dst.set(ValueLayout.JAVA_FLOAT, offset + (long) i * Float.BYTES, m[i]);
        }
    }

    private static int countCovered(float[] pixels) {
        int covered = 0;
        for (int i = 0; i < pixels.length; i += 3) {
            if (pixels[i] + pixels[i + 1] + pixels[i + 2] > 24) {
                covered++;
            }
        }
        return covered;
    }

    /**
     * Covered pixels per column band, one band per quad. A quad in its own place
     * lights up its own band; a quad drawn where another one already is adds
     * nothing, which is what makes "the push stopped being applied" visible
     * instead of a total that could hide an overlap.
     */
    private static int[] bands(float[] pixels) {
        int[] counts = new int[QUADS];
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                int i = (y * WIDTH + x) * 3;
                if (pixels[i] + pixels[i + 1] + pixels[i + 2] > 24) {
                    counts[x / (WIDTH / QUADS)]++;
                }
            }
        }
        return counts;
    }

    private static int[] boundingBox(float[] pixels) {
        int left = WIDTH, top = HEIGHT, right = -1, bottom = -1;
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                int i = (y * WIDTH + x) * 3;
                if (pixels[i] + pixels[i + 1] + pixels[i + 2] <= 24) {
                    continue;
                }
                left = Math.min(left, x);
                right = Math.max(right, x);
                top = Math.min(top, y);
                bottom = Math.max(bottom, y);
            }
        }
        return new int[] {left, top, right, bottom};
    }

    private static float[] toFloats(MemorySegment pixels) {
        float[] out = new float[WIDTH * HEIGHT * 3];
        for (int i = 0; i < WIDTH * HEIGHT; i++) {
            out[i * 3] = pixels.get(ValueLayout.JAVA_BYTE, i * 4) & 0xFF;
            out[i * 3 + 1] = pixels.get(ValueLayout.JAVA_BYTE, i * 4 + 1) & 0xFF;
            out[i * 3 + 2] = pixels.get(ValueLayout.JAVA_BYTE, i * 4 + 2) & 0xFF;
        }
        return out;
    }

    /** Four 2×2 quads side by side in one buffer, x from -1 to 1 each. */
    private static byte[] packQuads() {
        ByteBuffer buffer = ByteBuffer.allocate(QUADS * 4 * LAYOUT.pitch())
                .order(ByteOrder.LITTLE_ENDIAN);
        for (int quad = 0; quad < QUADS; quad++) {
            float x0 = -1f;
            float x1 = 1f;
            float y0 = -1f;
            float y1 = 1f;
            float[] positions = {x0, y0, 0, x1, y0, 0, x1, y1, 0, x0, y1, 0};
            for (int corner = 0; corner < 4; corner++) {
                int base = (quad * 4 + corner) * LAYOUT.pitch();
                for (SdlGpuVertexFormat.Element element : LAYOUT.elements()) {
                    int offset = base + LAYOUT.offsets().get(LAYOUT.elements().indexOf(element));
                    switch (element.attribute()) {
                        case "Position" -> {
                            buffer.putFloat(offset, positions[corner * 3]);
                            buffer.putFloat(offset + 4, positions[corner * 3 + 1]);
                            buffer.putFloat(offset + 8, 0f);
                        }
                        case "Color" -> {
                            for (int c = 0; c < 4; c++) {
                                buffer.put(offset + c, (byte) 255);
                            }
                        }
                        case "UV0" -> {
                            buffer.putFloat(offset, corner == 1 || corner == 2 ? 0.9f : 0.1f);
                            buffer.putFloat(offset + 4, corner >= 2 ? 0.9f : 0.1f);
                        }
                        case "UV2" -> {
                            buffer.putShort(offset, (short) 240);
                            buffer.putShort(offset + 2, (short) 240);
                        }
                        case "Normal" -> {
                            buffer.put(offset, (byte) 0);
                            buffer.put(offset + 1, (byte) 0);
                            buffer.put(offset + 2, (byte) 127);
                        }
                        default -> throw new IllegalStateException(element.attribute());
                    }
                }
            }
        }
        return buffer.array();
    }

    /** A 4×4 atlas of distinct colours. */
    private static byte[] atlasPixels() {
        byte[] pixels = new byte[4 * 4 * 4];
        for (int i = 0; i < 16; i++) {
            pixels[i * 4] = (byte) (40 + i * 12);
            pixels[i * 4 + 1] = (byte) 200;
            pixels[i * 4 + 2] = (byte) (255 - i * 12);
            pixels[i * 4 + 3] = (byte) 255;
        }
        return pixels;
    }

    private static byte[] solid(int value) {
        byte[] pixels = new byte[16 * 16 * 4];
        for (int i = 0; i < 16 * 16; i++) {
            pixels[i * 4] = (byte) value;
            pixels[i * 4 + 1] = (byte) value;
            pixels[i * 4 + 2] = (byte) value;
            pixels[i * 4 + 3] = (byte) 255;
        }
        return pixels;
    }
}
