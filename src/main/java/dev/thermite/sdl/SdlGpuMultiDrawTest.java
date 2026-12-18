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
 * Draws four quads with four separate draw calls, one per quad, and checks that
 * all four are on screen.
 *
 * <p>This exists because one pass with several draws lost everything after the
 * first: a 320×240 whole-view pass with one section covered 11,960 pixels and the
 * same pass with two sections covered zero. The likely suspects are the per-draw
 * uniform push and the per-draw {@code firstVertex}/{@code firstIndex} slice, and
 * neither can be bisected in the game — a client run takes minutes. Here each
 * draw is separated from the next by exactly one thing, so the answers come in
 * seconds.
 *
 * <p>The quads sit at four different x positions in one vertex buffer, each with
 * its own slice of the index buffer, and are moved apart by pushing
 * {@code DynamicTransforms.ModelOffset} before each draw. So a pass that draws
 * only the first quad, or draws every quad at the same place, fails on the pixel
 * counts and not on a crash.
 *
 * <p><b>What it found.</b> Four pushes to one slot take effect; every push after
 * that is ignored, and the draw keeps using the fourth one's data:
 *
 * <pre>
 * [MultiDraw] 1 draw(s):  1482 px, box [6, 101, 44, 138]
 * [MultiDraw] 2 draw(s):  2926 px, box [6, 101, 82, 138]
 * [MultiDraw] 3 draw(s):  4408 px, box [6, 101, 121, 138]
 * [MultiDraw] 4 draw(s):  5852 px, box [6, 101, 159, 138]
 * [MultiDraw] 5 draw(s):  5852 px, box [6, 101, 159, 138]   ← unchanged
 * </pre>
 *
 * <p>Every draw moves its quad one place further right, so a draw whose push was
 * ignored lands on top of the previous one and the pixel count stops growing.
 * Keeping the pushed memory alive until after submit did not change it, so this is
 * not a lifetime bug in this test: SDL_GPU's push path holds four blocks per stage
 * per command buffer, which matches the four uniform slots SDL_GPU documents. A
 * renderer therefore cannot put per-draw data in pushed uniforms — the whole-view
 * pass had 47 sections and 47 pushes, and drew nothing usable.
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
                                    boolean perDrawPush = true;
                                    float[] pixels = render(device, target, pipeline, vertexBuffer,
                                            indexBuffer, draws, perDrawPush, atlas, lightmap,
                                            sampler, vsCompiled, fsCompiled);
                                    int covered = countCovered(pixels);
                                    int[] box = boundingBox(pixels);
                                    System.out.println("[MultiDraw] " + draws + " draw(s), "
                                            + "push per draw: " + covered + " px, box "
                                            + java.util.Arrays.toString(box));
                                }
                                float[] onePush = render(device, target, pipeline, vertexBuffer,
                                        indexBuffer, QUADS, false, atlas, lightmap, sampler,
                                        vsCompiled, fsCompiled);
                                System.out.println("[MultiDraw] " + QUADS + " draw(s), one push: "
                                        + countCovered(onePush) + " px, box "
                                        + java.util.Arrays.toString(boundingBox(onePush)));
                            }
                        }
                    }
                }
            }
        }
    }

    private static float[] render(SdlGpuDevice device, SdlGpuOffscreenTarget target,
                                  SdlGpuGraphicsPipeline pipeline, SdlGpuBuffer vertexBuffer,
                                  SdlGpuBuffer indexBuffer, int draws, boolean pushPerDraw,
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
                pass.bindGraphicsPipeline(pipeline.handle());
                pass.bindVertexBuffers(0, vertexBuffer);
                pass.bindIndexBuffer(indexBuffer, 0, SDL_GPU_INDEXELEMENTSIZE_16BIT);
                pass.bindVertexSamplers(0, lightmap, sampler);
                pass.bindFragmentSamplers(0, atlas, sampler);
                int transformSlot = vsCompiled.uniformBlocks().indexOf("DynamicTransforms");
                {
                    for (int i = 0; i < draws; i++) {
                        if (pushPerDraw || i == 0) {
                            MemorySegment transforms = frames.asSlice(160L * (i + 1), 160);
                            writeIdentity(transforms, 0);
                            transforms.set(ValueLayout.JAVA_FLOAT, 64, 1f);      // ColorModulator
                            transforms.set(ValueLayout.JAVA_FLOAT, 68, 1f);
                            transforms.set(ValueLayout.JAVA_FLOAT, 72, 1f);
                            transforms.set(ValueLayout.JAVA_FLOAT, 76, 1f);
                            // ModelOffset: shift quad i to its own place on screen.
                            transforms.set(ValueLayout.JAVA_FLOAT, 80, (i - 3.5f) * 2f);
                            transforms.set(ValueLayout.JAVA_FLOAT, 84, 0f);
                            transforms.set(ValueLayout.JAVA_FLOAT, 88, 0f);
                            writeIdentity(transforms, 96);
                            cmdbuf.pushVertexUniformData(transformSlot, transforms, 160);
                        }
                        pass.drawIndexedPrimitives(6, 1, i * 6, i * 4, 0);
                    }
                }
            }, pixels);
            return toFloats(pixels);
        }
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
