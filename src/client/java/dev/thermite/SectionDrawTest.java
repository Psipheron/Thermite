package dev.thermite;

import dev.thermite.glsl.GlslPrep;
import dev.thermite.glsl.MinecraftShaderCorpus;
import dev.thermite.sdl.SdlGpuBuffer;
import dev.thermite.sdl.SdlGpuCommandBuffer;
import dev.thermite.sdl.SdlGpuDevice;
import dev.thermite.sdl.SdlGpuGraphicsPipeline;
import dev.thermite.sdl.SdlGpuOffscreenTarget;
import dev.thermite.sdl.SdlGpuQuadIndex;
import dev.thermite.sdl.SdlGpuRenderPass;
import dev.thermite.sdl.SdlGpuSampler;
import dev.thermite.sdl.SdlGpuShader;
import dev.thermite.sdl.SdlGpuShaderCompiler;
import dev.thermite.sdl.SdlGpuTexture;
import dev.thermite.sdl.SdlGpuUpload;
import dev.thermite.sdl.SdlGpuVertexFormat;
import dev.thermite.sdl.SdlNative;

import net.minecraft.client.Minecraft;

import org.slf4j.Logger;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Draws the game's own texture atlas and the game's own section mesh, in-game,
 * offscreen, with vanilla's shaders.
 *
 * <p>Three things had to exist first: quad expansion (vanilla's opaque section
 * meshes are {@code QUADS} with no index buffer), the atlas as bytes SDL can
 * upload, and vanilla's uniform blocks — including {@code ChunkSection}, which the
 * backend tests always pushed as zeros.
 *
 * <p>Two parts, each with its own verdict:
 *
 * <ol>
 *   <li><b>Atlas.</b> A quad drawn with {@code core/block} whose UVs cover
 *       {@code minecraft:block/redstone_block} must come back as that sprite's own
 *       colours. The expected colour is taken from the atlas bytes at the sprite's
 *       centre, and the atlas bytes themselves are checked against the sprite's PNG
 *       from the resource pack — so an R/B swap in the GPU readback fails rather
 *       than passing quietly.</li>
 *   <li><b>Section mesh.</b> The captured {@code MeshData} is expanded into indices
 *       and drawn with {@code core/terrain}, with all four of its uniform blocks
 *       filled. Covered pixels are found by drawing once with
 *       {@code ChunkVisibility = 0}, which makes {@code terrain.fsh} output
 *       {@code FogColor} (red) wherever geometry is; then the same mesh is drawn
 *       with {@code ChunkVisibility = 1} and the textured pixels are checked for
 *       variety, and finally shifted by moving {@code ChunkSection.ChunkPosition}
 *       two blocks and requiring the covered pixels to move with it.</li>
 * </ol>
 *
 * <p>This runs a few seconds after a world loads, from a client tick, because the
 * atlas and a compiled section do not exist before that. Opt in with
 * {@code -Dthermite.sectionDraw=true}.
 */
final class SectionDrawTest {

    static final String ENABLE_PROPERTY = "thermite.sectionDraw";

    private static final int WIDTH = 320;
    private static final int HEIGHT = 240;
    private static final SdlGpuRenderPass.SdlFColor CLEAR = SdlGpuRenderPass.SdlFColor.BLACK;

    /** Red, so covered pixels cannot be confused with the clear colour. */
    private static final float[] FOG_RED = {1f, 0f, 0f, 0f};

    private static boolean done;
    private static boolean logged;

    private SectionDrawTest() {}

    static boolean enabled() {
        return Boolean.getBoolean(ENABLE_PROPERTY);
    }

    /** Called from a client tick; runs the test once the world has produced a mesh. */
    static void tick(Logger log) {
        if (done) {
            return;
        }
        SectionMeshCapture.Captured mesh = SectionMeshCapture.captured();
        if (mesh == null) {
            return;
        }
        Minecraft client = Minecraft.getInstance();
        BlockAtlas.Snapshot atlas;
        try {
            if (!BlockAtlas.requested()) {
                // Queue the GPU readback and come back next tick: the dump finishes
                // from a completion callback that needs the render thread to keep
                // running, so waiting here would deadlock.
                BlockAtlas.request(client);
                return;
            }
            atlas = BlockAtlas.poll(client);
            if (atlas == null) {
                return;
            }
        } catch (Throwable t) {
            done = true;
            log.error("Thermite: atlas capture failed", t);
            return;
        }
        done = true;
        try {
            run(log, client, mesh, atlas);
        } catch (Throwable t) {
            log.error("Thermite: section draw failed", t);
        }
    }

    private static void run(Logger log, Minecraft client, SectionMeshCapture.Captured mesh,
                            BlockAtlas.Snapshot atlas) throws Throwable {
        log.info("Thermite: atlas {}x{}, sprite {} u=[{},{}] v=[{},{}]",
                atlas.width(), atlas.height(), atlas.sprite(), atlas.u0(), atlas.u1(),
                atlas.v0(), atlas.v1());
        checkAtlasColours(log, client, atlas);

        try (SdlGpuDevice device = SdlGpuDevice.create();
             SdlGpuShaderCompiler compiler = SdlGpuShaderCompiler.create();
             SdlGpuOffscreenTarget target = SdlGpuOffscreenTarget.create(device, WIDTH, HEIGHT);
             SdlGpuTexture atlasTexture = device.createTexture(SDL_GPU_TEXTURETYPE_2D,
                     SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM, SDL_GPU_TEXTUREUSAGE_SAMPLER,
                     atlas.width(), atlas.height(), 1, 1, SDL_GPU_SAMPLECOUNT_1);
             SdlGpuTexture lightmap = device.createTexture(SDL_GPU_TEXTURETYPE_2D,
                     SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM, SDL_GPU_TEXTUREUSAGE_SAMPLER,
                     16, 16, 1, 1, SDL_GPU_SAMPLECOUNT_1);
             SdlGpuSampler sampler = device.createSampler(SDL_GPU_FILTER_NEAREST,
                     SDL_GPU_FILTER_NEAREST, SDL_GPU_SAMPLERMIPMAPMODE_NEAREST,
                     SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                     SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                     SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE, false, false)) {
            SdlGpuUpload.rgba8Texture(device, atlasTexture, atlas.rgba(), atlas.width(),
                    atlas.height(), "block atlas");
            SdlGpuUpload.rgba8Texture(device, lightmap, whiteLightmap(), 16, 16, "lightmap");
            log.info("Thermite: atlas uploaded to SDL ({} KiB)",
                    atlas.rgba().length / 1024);

            drawAtlasQuad(log, device, compiler, target, atlas, atlasTexture, lightmap, sampler);
            drawSection(log, device, compiler, target, mesh, atlas, atlasTexture, lightmap,
                    sampler);
        }
    }

    /**
     * The atlas bytes must agree with the same sprite's own PNG. Redstone is
     * strongly red, so an R/B swap in the readback or unpacking cannot pass.
     */
    private static void checkAtlasColours(Logger log, Minecraft client,
                                          BlockAtlas.Snapshot atlas) {
        int[] own = BlockAtlas.spriteOwnAverageColour(client);
        int[] fromAtlas = spriteAverage(atlas, atlas.u0(), atlas.v0(), atlas.u1(), atlas.v1());
        boolean red = own[0] > 120 && own[2] < 80;
        boolean agrees = Math.abs(own[0] - fromAtlas[0]) < 24
                && Math.abs(own[1] - fromAtlas[1]) < 24
                && Math.abs(own[2] - fromAtlas[2]) < 24;
        log.info("Thermite: atlas colours {} — sprite png {} vs atlas region {}",
                agrees ? "PASSED" : "FAILED", describe(own), describe(fromAtlas));
        if (!agrees || !red) {
            throw new IllegalStateException("atlas colours disagree: png " + describe(own)
                    + ", atlas " + describe(fromAtlas) + ", red sprite detected=" + red);
        }
    }

    private static int[] spriteAverage(BlockAtlas.Snapshot atlas, float u0, float v0,
                                       float u1, float v1) {
        int x0 = Math.round(u0 * atlas.width());
        int x1 = Math.round(u1 * atlas.width()) - 1;
        int y0 = Math.round(v0 * atlas.height());
        int y1 = Math.round(v1 * atlas.height()) - 1;
        return atlas.average(x0, y0, x1, y1);
    }

    private static String describe(int[] colour) {
        return String.format("#%02X%02X%02X", colour[0], colour[1], colour[2]);
    }

    // ── Part 1: the atlas, sampled ───────────────────────────────────────────

    private static void drawAtlasQuad(Logger log, SdlGpuDevice device,
                                      SdlGpuShaderCompiler compiler, SdlGpuOffscreenTarget target,
                                      BlockAtlas.Snapshot atlas, SdlGpuTexture atlasTexture,
                                      SdlGpuTexture lightmap, SdlGpuSampler sampler)
            throws Throwable {
        MinecraftShaderCorpus.Corpus corpus = MinecraftShaderCorpus.read(
                MinecraftShaderCorpus.locate());
        GlslPrep.Prepared prepared = GlslPrep.prepare(
                corpus.pairs().get("core/block").vertex(),
                corpus.pairs().get("core/block").fragment(), corpus.includes());
        SdlGpuShaderCompiler.Compiled vsCompiled = compiler.compileGlsl(
                "core/block.vsh", prepared.vertex(), SdlGpuShaderCompiler.STAGE_VERTEX, "main");
        SdlGpuShaderCompiler.Compiled fsCompiled = compiler.compileGlsl(
                "core/block.fsh", prepared.fragment(), SdlGpuShaderCompiler.STAGE_FRAGMENT,
                "main");
        SdlGpuShaderCompiler.Compiled[] compiled = {vsCompiled, fsCompiled};
        System.out.println("[Atlas] inputs " + vsCompiled.reflection().inputs()
                + " blocks " + vsCompiled.uniformBlocks() + "/" + fsCompiled.uniformBlocks());

        // One quad covering the left two thirds of the frame, its UVs spanning
        // exactly the reference sprite.
        float[] uvs = {atlas.u0(), atlas.v0(), atlas.u1(), atlas.v0(), atlas.u1(), atlas.v1(),
                atlas.u0(), atlas.v1()};
        // NDC, not a 0..1 screen fraction: -0.98..0.98 covers all but a thin border.
        byte[] vertices = packQuad(SECTION_LAYOUT, -0.98f, 0.98f, -0.98f, 0.98f, uvs, 240);
        short[] indices = SdlGpuQuadIndex.expand(4);
        int[] expected = spriteCentreAverage(atlas);

        SdlGpuShader vs = compiler.createShader(device, vsCompiled,
                vsCompiled.uniformBlocks().size());
        try (vs) {
            SdlGpuShader fs = compiler.createShader(device, fsCompiled,
                    fsCompiled.uniformBlocks().size());
            try (fs) {
                SdlGpuGraphicsPipeline pipeline = device.createGraphicsPipeline(
                        SDL_GPU_PRIMITIVETYPE_TRIANGLELIST, target.format(),
                        device.preferredDepthStencilFormat(),
                        SECTION_LAYOUT.toVertexInput(vsCompiled.reflection().inputs()), vs, fs);
                try (pipeline) {
                    SdlGpuBuffer vertexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_VERTEX,
                            vertices.length);
                    try (vertexBuffer) {
                        SdlGpuBuffer indexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_INDEX,
                                indices.length * Short.BYTES);
                        try (indexBuffer) {
                            SdlGpuUpload.bytes(device, vertexBuffer, vertices, "atlas quad");
                            SdlGpuUpload.shorts(device, indexBuffer, indices, "atlas quad");
                            float[] pixels = render(device, target, pipeline, vertexBuffer,
                                    indexBuffer, indices.length, atlasTexture, atlas, lightmap,
                                    sampler, compiled, identity(), identity(), 1f, 0);
                            int[] actual = pixel(pixels, WIDTH / 2, HEIGHT / 2);
                            int covered = countCovered(pixels);
                            System.out.println("[Atlas] covered " + covered + " px, box "
                                    + java.util.Arrays.toString(boundingBox(pixels))
                                    + ", centre " + describe(actual)
                                    + ", y=10 " + describe(pixel(pixels, 160, 10))
                                    + ", y=60 " + describe(pixel(pixels, 160, 60))
                                    + ", y=180 " + describe(pixel(pixels, 160, 180))
                                    + ", y=230 " + describe(pixel(pixels, 160, 230)));
                            boolean ok = near(actual, expected, 20);
                            log.info("Thermite: atlas sampling {} — centre {} expected {}",
                                    ok ? "PASSED" : "FAILED", describe(actual),
                                    describe(expected));
                            if (!ok) {
                                throw new IllegalStateException("atlas sampling: centre pixel "
                                        + describe(actual) + ", expected " + describe(expected));
                            }
                        }
                    }
                }
            }
        }
    }

    /** Average of the sprite's central texels; robust against edge-of-sprite filtering. */
    private static int[] spriteCentreAverage(BlockAtlas.Snapshot atlas) {
        int x0 = Math.round(atlas.u0() * atlas.width());
        int x1 = Math.round(atlas.u1() * atlas.width());
        int y0 = Math.round(atlas.v0() * atlas.height());
        int y1 = Math.round(atlas.v1() * atlas.height());
        int cx = (x0 + x1) / 2;
        int cy = (y0 + y1) / 2;
        return atlas.average(cx - 1, cy - 1, cx + 1, cy + 1);
    }

    // ── Part 2: the section mesh ─────────────────────────────────────────────

    private static void drawSection(Logger log, SdlGpuDevice device,
                                    SdlGpuShaderCompiler compiler, SdlGpuOffscreenTarget target,
                                    SectionMeshCapture.Captured mesh, BlockAtlas.Snapshot atlas,
                                    SdlGpuTexture atlasTexture, SdlGpuTexture lightmap,
                                    SdlGpuSampler sampler) throws Throwable {
        MinecraftShaderCorpus.Corpus corpus = MinecraftShaderCorpus.read(
                MinecraftShaderCorpus.locate());
        GlslPrep.Prepared prepared = GlslPrep.prepare(
                corpus.pairs().get("core/terrain").vertex(),
                corpus.pairs().get("core/terrain").fragment(), corpus.includes());
        SdlGpuShaderCompiler.Compiled vsCompiled = compiler.compileGlsl(
                "core/terrain.vsh", prepared.vertex(), SdlGpuShaderCompiler.STAGE_VERTEX, "main");
        SdlGpuShaderCompiler.Compiled fsCompiled = compiler.compileGlsl(
                "core/terrain.fsh", prepared.fragment(), SdlGpuShaderCompiler.STAGE_FRAGMENT,
                "main");
        SdlGpuShaderCompiler.Compiled[] compiled = {vsCompiled, fsCompiled};
        log.info("Thermite: terrain blocks v{} f{}", vsCompiled.uniformBlocks(),
                fsCompiled.uniformBlocks());

        short[] indices = SdlGpuQuadIndex.expand(mesh.vertexCount());
        log.info("Thermite: section {} vertices, {} quads, {} indices, {} bytes",
                mesh.vertexCount(), mesh.vertexCount() / 4, indices.length,
                mesh.vertices().length);

        SdlGpuShader vs = compiler.createShader(device, vsCompiled,
                vsCompiled.uniformBlocks().size());
        try (vs) {
            SdlGpuShader fs = compiler.createShader(device, fsCompiled,
                    fsCompiled.uniformBlocks().size());
            try (fs) {
                // Culling off: the captured section's winding is the game's, and this
                // is a visibility probe, not a faithful render of one face.
                SdlGpuGraphicsPipeline pipeline = device.createGraphicsPipeline(
                        SDL_GPU_PRIMITIVETYPE_TRIANGLELIST, target.format(),
                        device.preferredDepthStencilFormat(),
                        mesh.layout().toVertexInput(vsCompiled.reflection().inputs()), vs, fs,
                        SDL_GPU_CULLMODE_NONE);
                try (pipeline) {
                    SdlGpuBuffer vertexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_VERTEX,
                            mesh.vertices().length);
                    try (vertexBuffer) {
                        SdlGpuBuffer indexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_INDEX,
                                indices.length * Short.BYTES);
                        try (indexBuffer) {
                            SdlGpuUpload.bytes(device, vertexBuffer, mesh.vertices(),
                                    "section vertices");
                            SdlGpuUpload.shorts(device, indexBuffer, indices, "section indices");

                            // Frame 1: ChunkVisibility = 0 turns every covered pixel
                            // into FogColor, which gives a coverage mask to check.
                            float[] modelView = fitToFrame(mesh);
                            float[] mask = sectionFrame(device, target, pipeline, vertexBuffer,
                                    indexBuffer, indices.length, atlasTexture, lightmap, sampler,
                                    compiled, atlas, 0f, 0, modelView);
                            int covered = countCovered(mask);
                            // Frame 2: visibility on, textured.
                            float[] textured = sectionFrame(device, target, pipeline, vertexBuffer,
                                    indexBuffer, indices.length, atlasTexture, lightmap, sampler,
                                    compiled, atlas, 1f, 0, modelView);
                            int distinct = distinctColours(textured);
                            // Frame 3: same, ChunkPosition moved two blocks along x.
                            float[] shifted = sectionFrame(device, target, pipeline, vertexBuffer,
                                    indexBuffer, indices.length, atlasTexture, lightmap, sampler,
                                    compiled, atlas, 1f, 2, modelView);

                            int[] boxA = boundingBox(textured);
                            int[] boxB = boundingBox(shifted);
                            log.info("Thermite: section cover {} px, {} distinct colours, "
                                            + "bounding box {} -> {} with ChunkPosition +2",
                                    covered, distinct, java.util.Arrays.toString(boxA),
                                    java.util.Arrays.toString(boxB));

                            if (covered < WIDTH * HEIGHT / 100) {
                                throw new IllegalStateException("section mesh covered only "
                                        + covered + " pixels; the transform or the draw is wrong");
                            }
                            if (distinct < 8) {
                                throw new IllegalStateException("section mesh rendered "
                                        + distinct + " distinct colours; the atlas is not being "
                                        + "sampled");
                            }
                            int shift = boxB[0] - boxA[0];
                            // Two blocks at the fitted scale, in a 320-wide frame: the
                            // pixel shift is 2 * scale * (WIDTH / 2). Allow a few pixels
                            // for pixel-centre rounding.
                            int expectedShift = Math.round(2 * fittedScale * WIDTH / 2f);
                            if (Math.abs(shift - expectedShift) > 6) {
                                throw new IllegalStateException("ChunkPosition +2 moved the mesh "
                                        + shift + " px, expected about " + expectedShift
                                        + " — ChunkSection is not reaching the shader");
                            }
                            log.info("Thermite: section draw PASSED");
                        }
                    }
                }
            }
        }
    }

    /**
     * Draws one frame of the captured mesh and returns the RGBA pixels.
     *
     * @param visibility  {@code ChunkSection.ChunkVisibility}
     * @param chunkX      {@code ChunkSection.ChunkPosition}.x, in blocks
     */
    private static float[] sectionFrame(SdlGpuDevice device, SdlGpuOffscreenTarget target,
                                        SdlGpuGraphicsPipeline pipeline, SdlGpuBuffer vertexBuffer,
                                        SdlGpuBuffer indexBuffer, int indexCount,
                                        SdlGpuTexture atlas, SdlGpuTexture lightmap,
                                        SdlGpuSampler sampler,
                                        SdlGpuShaderCompiler.Compiled[] compiled,
                                        BlockAtlas.Snapshot snapshot, float visibility,
                                        int chunkX, float[] modelView) throws Throwable {
        return render(device, target, pipeline, vertexBuffer, indexBuffer, indexCount, atlas,
                snapshot, lightmap, sampler, compiled, modelView, identity(), visibility, chunkX);
    }

    /**
     * A model-view that centres the captured mesh in the frame.
     *
     * <p>Derived from the mesh's own vertex positions rather than assumed: sections
     * sit at different heights and can be a flat surface or a column, so a fixed
     * translation that framed one section put the next one off-screen entirely —
     * which is exactly what happened when this was hard-coded.
     */
    /** Set by {@link #fitToFrame} so the shift check uses the same scale. */
    private static float fittedScale = 1f;

    private static float[] fitToFrame(SectionMeshCapture.Captured mesh) {
        SdlGpuVertexFormat.Layout layout = mesh.layout();
        int positionElement = -1;
        for (int e = 0; e < layout.elements().size(); e++) {
            if (layout.elements().get(e).attribute().equals("Position")) {
                positionElement = e;
            }
        }
        if (positionElement < 0) {
            throw new IllegalStateException("layout has no Position element");
        }
        int offset = layout.offsets().get(positionElement);
        java.nio.FloatBuffer floats = ByteBuffer.wrap(mesh.vertices())
                .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, minZ = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
        for (int v = 0; v < mesh.vertexCount(); v++) {
            int base = v * layout.pitch() + offset;
            float x = floats.get(base / 4);
            float y = floats.get(base / 4 + 1);
            float z = floats.get(base / 4 + 2);
            minX = Math.min(minX, x);
            maxX = Math.max(maxX, x);
            minY = Math.min(minY, y);
            maxY = Math.max(maxY, y);
            minZ = Math.min(minZ, z);
            maxZ = Math.max(maxZ, z);
        }
        float cx = (minX + maxX) / 2f;
        float cy = (minY + maxY) / 2f;
        float cz = (minZ + maxZ) / 2f;
        float extent = Math.max(Math.max(maxX - minX, maxY - minY), Math.max(maxZ - minZ, 1f));
        // 1.6 NDC units across, so the mesh fills most of the frame with a margin.
        float scale = 1.6f / extent;
        fittedScale = scale;
        System.out.println("[Section] bounds x[" + minX + "," + maxX + "] y[" + minY + ","
                + maxY + "] z[" + minZ + "," + maxZ + "] centre (" + cx + "," + cy + ","
                + cz + ") scale " + scale);
        return multiply(scale(scale), translate(-cx, -cy, -cz));
    }

    // ── Rendering ───────────────────────────────────────────────────────────

    private static float[] render(SdlGpuDevice device, SdlGpuOffscreenTarget target,
                                        SdlGpuGraphicsPipeline pipeline, SdlGpuBuffer vertexBuffer,
                                        SdlGpuBuffer indexBuffer, int indexCount,
                                        SdlGpuTexture atlasTexture, BlockAtlas.Snapshot atlas,
                                        SdlGpuTexture lightmap, SdlGpuSampler sampler,
                                        SdlGpuShaderCompiler.Compiled[] compiled,
                                        float[] modelView, float[] projection,
                                        float chunkVisibility, int chunkX) throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment pixels = arena.allocate(target.byteSize());
            target.renderToRgba(CLEAR, (pass, width, height) -> {
                SdlGpuCommandBuffer cmdbuf = pass.commandBuffer();
                try (Arena tmp = Arena.ofConfined()) {
                    pushBlock(cmdbuf, tmp, compiled[0].uniformBlocks(), modelView, projection,
                            atlas, chunkVisibility, chunkX, true);
                    pushBlock(cmdbuf, tmp, compiled[1].uniformBlocks(), modelView, projection,
                            atlas, chunkVisibility, chunkX, false);
                }
                pass.bindGraphicsPipeline(pipeline.handle());
                pass.bindVertexBuffers(0, vertexBuffer);
                pass.bindIndexBuffer(indexBuffer, 0, SDL_GPU_INDEXELEMENTSIZE_16BIT);
                pass.bindVertexSamplers(0, lightmap, sampler);
                pass.bindFragmentSamplers(0, atlasTexture, sampler);
                pass.drawIndexedPrimitives(indexCount, 1, 0, 0, 0);
            }, pixels);
            // Copy out before the arena closes: returning the segment and reading it
            // later is a use-after-free, which is what "Already closed" means here.
            return toFloats(pixels);
        }
    }

    /** Pushes every uniform block the stage uses, by name. */
    private static void pushBlock(SdlGpuCommandBuffer cmdbuf, Arena arena, List<String> blocks,
                                  float[] modelView, float[] projection,
                                  BlockAtlas.Snapshot atlas, float chunkVisibility, int chunkX,
                                  boolean vertexStage) throws Throwable {
        for (int slot = 0; slot < blocks.size(); slot++) {
            MemorySegment data = blockData(arena, blocks.get(slot), modelView, projection, atlas,
                    chunkVisibility, chunkX);
            if (vertexStage) {
                cmdbuf.pushVertexUniformData(slot, data, (int) data.byteSize());
            } else {
                cmdbuf.pushFragmentUniformData(slot, data, (int) data.byteSize());
            }
        }
    }

    /**
     * Vanilla's uniform blocks, laid out per std140. The offsets are written out
     * rather than derived: an offset mistake shows up as a wrong picture, and the
     * test's job is to catch that, not to guess along with it.
     */
    private static MemorySegment blockData(Arena arena, String block, float[] modelView,
                                           float[] projection, BlockAtlas.Snapshot atlas,
                                           float chunkVisibility, int chunkX) {
        switch (block) {
            case "DynamicTransforms" -> {
                // mat4 ModelViewMat; vec4 ColorModulator; vec3 ModelOffset; mat4 TextureMat;
                MemorySegment data = arena.allocate(160);
                writeMatrix(data, 0, modelView);
                writeVec4(data, 64, 1f, 1f, 1f, 1f);
                writeMatrix(data, 96, identity());
                return data;
            }
            case "Projection" -> {
                MemorySegment data = arena.allocate(64);
                writeMatrix(data, 0, projection);
                return data;
            }
            case "Fog" -> {
                // FogColor with alpha 0: apply_fog mixes by fogValue * alpha, so the
                // shader leaves colours alone whatever the fog range says.
                MemorySegment data = arena.allocate(48);
                writeVec4(data, 0, FOG_RED[0], FOG_RED[1], FOG_RED[2], FOG_RED[3]);
                return data;
            }
            case "ChunkSection" -> {
                // mat4 ModelViewMat; float ChunkVisibility; ivec2 TextureSize;
                // ivec3 ChunkPosition. std140: 64, 64, 72, 80.
                MemorySegment data = arena.allocate(96);
                writeMatrix(data, 0, modelView);
                data.set(ValueLayout.JAVA_FLOAT, 64, chunkVisibility);
                data.set(ValueLayout.JAVA_INT, 72, atlas.width());
                data.set(ValueLayout.JAVA_INT, 76, atlas.height());
                data.set(ValueLayout.JAVA_INT, 80, chunkX);
                data.set(ValueLayout.JAVA_INT, 84, 0);
                data.set(ValueLayout.JAVA_INT, 88, 0);
                return data;
            }
            case "Globals" -> {
                // ivec3 CameraBlockPos; vec3 CameraOffset; vec2 ScreenSize;
                // float GlintAlpha; float GameTime; int MenuBlurRadius; int UseRgss.
                MemorySegment data = arena.allocate(64);
                data.set(ValueLayout.JAVA_INT, 0, 0);
                data.set(ValueLayout.JAVA_INT, 4, 0);
                data.set(ValueLayout.JAVA_INT, 8, 0);
                data.set(ValueLayout.JAVA_FLOAT, 16, 0f);
                data.set(ValueLayout.JAVA_FLOAT, 20, 0f);
                data.set(ValueLayout.JAVA_FLOAT, 24, 0f);
                data.set(ValueLayout.JAVA_FLOAT, 32, WIDTH);
                data.set(ValueLayout.JAVA_FLOAT, 36, HEIGHT);
                data.set(ValueLayout.JAVA_FLOAT, 40, 1f);
                data.set(ValueLayout.JAVA_FLOAT, 44, 0f);
                data.set(ValueLayout.JAVA_INT, 48, 0);
                data.set(ValueLayout.JAVA_INT, 52, 0);
                return data;
            }
            default -> throw new IllegalStateException("no uniform data for block " + block);
        }
    }

    // ── Geometry and pixels ─────────────────────────────────────────────────

    /** Minecraft's block vertex layout, as the capture reports it. */
    private static final SdlGpuVertexFormat.Layout SECTION_LAYOUT = SdlGpuVertexFormat.Layout.of(
            new SdlGpuVertexFormat.Element("Position", SdlGpuVertexFormat.BufferType.FLOAT, 3),
            new SdlGpuVertexFormat.Element("Color", SdlGpuVertexFormat.BufferType.UBYTE, 4),
            new SdlGpuVertexFormat.Element("UV0", SdlGpuVertexFormat.BufferType.FLOAT, 2),
            new SdlGpuVertexFormat.Element("UV2", SdlGpuVertexFormat.BufferType.SHORT, 2),
            new SdlGpuVertexFormat.Element("Normal", SdlGpuVertexFormat.BufferType.BYTE, 3))
            .withPadding(1);

    /** Packs one quad: positions within the given NDC bounds, the given UVs, white. */
    private static byte[] packQuad(SdlGpuVertexFormat.Layout layout, float x0, float x1,
                                   float y0, float y1, float[] uvs, int light) {
        ByteBuffer buffer = ByteBuffer.allocate(4 * layout.pitch()).order(ByteOrder.LITTLE_ENDIAN);
        float[] positions = {x0, y0, x1, y0, x1, y1, x0, y1};
        for (int corner = 0; corner < 4; corner++) {
            int base = corner * layout.pitch();
            for (int e = 0; e < layout.elements().size(); e++) {
                SdlGpuVertexFormat.Element element = layout.elements().get(e);
                int offset = base + layout.offsets().get(e);
                switch (element.attribute()) {
                    case "Position" -> {
                        buffer.putFloat(offset, positions[corner * 2]);
                        buffer.putFloat(offset + 4, positions[corner * 2 + 1]);
                        buffer.putFloat(offset + 8, 0f);
                    }
                    case "Color" -> {
                        for (int c = 0; c < 4; c++) {
                            buffer.put(offset + c, (byte) 255);
                        }
                    }
                    case "UV0" -> {
                        buffer.putFloat(offset, uvs[corner * 2]);
                        buffer.putFloat(offset + 4, uvs[corner * 2 + 1]);
                    }
                    case "UV2" -> {
                        buffer.putShort(offset, (short) light);
                        buffer.putShort(offset + 2, (short) light);
                    }
                    case "Normal" -> {
                        buffer.put(offset, (byte) 0);
                        buffer.put(offset + 1, (byte) 0);
                        buffer.put(offset + 2, (byte) 127);
                    }
                    default -> throw new IllegalStateException("unpacked " + element.attribute());
                }
            }
        }
        return buffer.array();
    }

    private static byte[] whiteLightmap() {
        byte[] pixels = new byte[16 * 16 * 4];
        java.util.Arrays.fill(pixels, (byte) 255);
        return pixels;
    }

    private static int[] pixel(float[] pixels, int x, int y) {
        int offset = (y * WIDTH + x) * 3;
        return new int[] {(int) pixels[offset], (int) pixels[offset + 1],
                (int) pixels[offset + 2]};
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

    /** Pixels that are not the clear colour (black). */
    private static int countCovered(float[] pixels) {
        int count = 0;
        for (int i = 0; i < WIDTH * HEIGHT; i++) {
            if (pixels[i * 3] + pixels[i * 3 + 1] + pixels[i * 3 + 2] > 24) {
                count++;
            }
        }
        return count;
    }

    private static int distinctColours(float[] pixels) {
        Map<Integer, Boolean> seen = new HashMap<>();
        for (int i = 0; i < WIDTH * HEIGHT; i++) {
            if (pixels[i * 3] + pixels[i * 3 + 1] + pixels[i * 3 + 2] <= 24) {
                continue;
            }
            int key = ((int) pixels[i * 3] << 16) | ((int) pixels[i * 3 + 1] << 8)
                    | (int) pixels[i * 3 + 2];
            seen.put(key, Boolean.TRUE);
        }
        return seen.size();
    }

    /** Left, top, right, bottom of the covered pixels, or zeros when nothing drew. */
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

    private static boolean near(int[] actual, int[] expected, int tolerance) {
        return Math.abs(actual[0] - expected[0]) <= tolerance
                && Math.abs(actual[1] - expected[1]) <= tolerance
                && Math.abs(actual[2] - expected[2]) <= tolerance;
    }

    // ── Column-major 4×4 matrices ────────────────────────────────────────────

    private static float[] identity() {
        return new float[] {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
    }

    private static float[] scale(float s) {
        return new float[] {s, 0, 0, 0, 0, s, 0, 0, 0, 0, s, 0, 0, 0, 0, 1};
    }

    private static float[] translate(float x, float y, float z) {
        return new float[] {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, x, y, z, 1};
    }

    private static float[] rotateX(float degrees) {
        double radians = Math.toRadians(degrees);
        float c = (float) Math.cos(radians);
        float s = (float) Math.sin(radians);
        return new float[] {1, 0, 0, 0, 0, c, s, 0, 0, -s, c, 0, 0, 0, 0, 1};
    }

    /** {@code a × b}, column-major. */
    private static float[] multiply(float[] a, float[] b) {
        float[] out = new float[16];
        for (int col = 0; col < 4; col++) {
            for (int row = 0; row < 4; row++) {
                float sum = 0;
                for (int k = 0; k < 4; k++) {
                    sum += a[k * 4 + row] * b[col * 4 + k];
                }
                out[col * 4 + row] = sum;
            }
        }
        return out;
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
