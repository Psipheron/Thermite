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
 * <p>Three parts, each with its own verdict:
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
 *   <li><b>The game's camera.</b> The same mesh, and a box whose corners this file
 *       knows, drawn with the view matrix, projection and camera the game used for
 *       its last world frame, at the section's real {@code ChunkPosition}; the
 *       pixels have to land where a CPU projection of the same vertices says they
 *       land.</li>
 * </ol>
 *
 * <p>This runs a few seconds after a world loads, from a client tick, because the
 * atlas and a compiled section do not exist before that. Opt in with
 * {@code -Dthermite.sectionDraw=true}.
 */
final class SectionDrawTest {

    static final String ENABLE_PROPERTY = "thermite.sectionDraw";

    /**
     * The save folder this test is allowed to open. An instrumented client gets
     * killed — by a person, by a CI timeout, by a crash — and a kill that lands in
     * the middle of a chunk write scrambles a region file. The world this test
     * opens is therefore a disposable copy, and the test refuses to run anywhere
     * else rather than trust the operator to pass the right world.
     */
    static final String TEST_WORLD_PROPERTY = "thermite.testWorld";

    /** Whether to save and quit the game when the test finishes. */
    static final String QUIT_WHEN_DONE_PROPERTY = "thermite.quitWhenDone";

    private static final int WIDTH = 320;
    private static final int HEIGHT = 240;

    /** The whole-view pass renders at the window's aspect at half height. */
    private static final int VIEW_WIDTH = 320;
    private static final int VIEW_HEIGHT = 240;
    private static final SdlGpuRenderPass.SdlFColor CLEAR = SdlGpuRenderPass.SdlFColor.BLACK;

    /** Red, so covered pixels cannot be confused with the clear colour. */
    private static final float[] FOG_RED = {1f, 0f, 0f, 0f};

    private static final int MESHES_WANTED = 24;
    private static final long MESH_WAIT_NANOS = 20_000_000_000L;

    private static boolean done;
    private static boolean ran;
    private static boolean positioned;
    private static long positionedAtNanos;
    private static boolean checkedWorld;
    private static long firstMeshNanos;
    private static boolean quitAttempted;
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
        Minecraft client = Minecraft.getInstance();
        if (done) {
            if (ran) {
                quitStep(log, client);
            }
            return;
        }
        try {
            tickOnce(log, client);
        } finally {
            if (done && ran) {
                quitStep(log, client);
            }
        }
    }

    private static void tickOnce(Logger log, Minecraft client) {
        if (!checkedWorld) {
            String folder = saveFolder(client);
            if (folder.equals("<no world>")) {
                // Ticks start before the world does; the check needs a save folder.
                return;
            }
            checkedWorld = true;
            String expected = System.getProperty(TEST_WORLD_PROPERTY, "Thermite Test");
            if (!expected.equals(folder)) {
                done = true;
                log.error("Thermite: section draw REFUSED — this client opened save \"{}\", but "
                        + "the test only runs in the disposable save \"{}\". Copy it there first "
                        + "(./gradlew prepareTestWorld), or pass "
                        + "-D{}=<save> if you really mean it. Nothing was drawn and the game "
                        + "is left running; close it when you are done.", folder, expected,
                        TEST_WORLD_PROPERTY);
                return;
            }
            log.info("Thermite: section draw in disposable save \"{}\"", folder);
        }
        // Move the player to a viewpoint the whole-view pass can be judged from before
        // anything is captured: where they happen to log in may be inside a hillside, and
        // a frame full of sections that straddle the near plane has no projected boxes to
        // check against. This writes to the player's position in a disposable save.
        if (!positioned) {
            if (!positionForView(log, client)) {
                return;
            }
            positioned = true;
            positionedAtNanos = System.nanoTime();
            return;
        }
        if (System.nanoTime() - positionedAtNanos < 4_000_000_000L) {
            return;   // let the world stream in and sections compile around the new spot
        }
        List<SectionMeshCapture.Captured> meshes = SectionMeshCapture.captured();
        if (meshes.isEmpty()) {
            firstMeshNanos = System.nanoTime();
            return;
        }
        if (meshes.size() < MESHES_WANTED
                && System.nanoTime() - firstMeshNanos < MESH_WAIT_NANOS) {
            // Sections upload near-to-far, so the first one on its own is wherever the
            // player happens to stand. Wait for a spread of them: the camera test needs
            // one that is wholly in front of the camera and wholly inside the frame,
            // and the nearest sections fill the frame.
            return;
        }
        log.info("Thermite: {} captured sections after {} ms",
                meshes.size(), (System.nanoTime() - firstMeshNanos) / 1_000_000);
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
        ran = true;
        try {
            run(log, client, meshes, atlas);
        } catch (Throwable t) {
            log.error("Thermite: section draw failed", t);
        }
    }

    /**
     * Puts the player above their own position, looking down, and returns whether the
     * teleport was possible.
     *
     * <p>Flying was not enough: a camera parked in a hillside sees nothing but sections
     * that straddle its near plane, and those are the ones the whole-view check cannot
     * project. Forty blocks of clearance gives the view a horizon.
     */
    static boolean positionForView(Logger log, Minecraft client) {
        var level = client.level;
        var player = client.player;
        var server = client.getSingleplayerServer();
        if (level == null || player == null || server == null) {
            return false;
        }
        int x = (int) Math.floor(player.getX());
        int z = (int) Math.floor(player.getZ());
        int surface = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types
                .WORLD_SURFACE, x, z);
        double targetY = surface + 40;
        var players = server.getPlayerList().getPlayers();
        if (players.isEmpty()) {
            return false;
        }
        var serverPlayer = players.get(0);
        serverPlayer.teleportTo(server.overworld(), x + 0.5, targetY, z + 0.5,
                java.util.Set.of(), serverPlayer.getYRot(), 35f, true);
        // Hover rather than fall: a camera that keeps moving changes which sections
        // are visible every frame, and a renderer that rebuilds its frame for the
        // visible set then rebuilds it every frame for ever.
        serverPlayer.getAbilities().flying = true;
        serverPlayer.onUpdateAbilities();
        log.info("Thermite: moved to ({}, {}, {}) at surface {} looking down, for the "
                        + "whole-view pass", x + 0.5, targetY, z + 0.5, surface);
        return true;
    }

    /**
     * The save folder the running client opened, or {@code "<no world>"}.
     *
     * <p>{@code getServerDirectory()} is the world's own directory, so this reports
     * the folder the game is writing to rather than the name inside {@code
     * level.dat} — a copy keeps the original's level name, which would hide exactly
     * the mistake this check is for.
     */
    static String saveFolder(Minecraft client) {
        try {
            var server = client.getSingleplayerServer();
            if (server == null) {
                return "<no world>";
            }
            var path = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT);
            if (path == null) {
                return "<no world>";
            }
            // LevelResource.ROOT is the empty path, so the world path ends with it;
            // normalise before taking the folder name or it comes back as ".".
            return path.toAbsolutePath().normalize().getFileName().toString();
        } catch (Throwable t) {
            return "<unknown: " + t + ">";
        }
    }

    /**
     * Leaves the world the way the "Save and Quit to Title" button does, then quits.
     *
     * <p>The order matters and both halves are load-bearing. {@code Minecraft.stop()}
     * only clears the run flag; with a world still loaded the loop then exits while
     * the integrated server is saving, and the game sits on "Saving world" until it
     * is killed — which is what happened when this called {@code stop()} directly
     * with a world open. Disconnecting first lets the normal save finish while the
     * loop is still running, and only then is it safe to stop.
     */
    private static void quitStep(Logger log, Minecraft client) {
        if (!Boolean.parseBoolean(System.getProperty(QUIT_WHEN_DONE_PROPERTY, "true"))) {
            return;
        }
        if (quitAttempted) {
            return;
        }
        quitAttempted = true;
        // Minecraft.stop() only clears the run flag, and with a world attached the game
        // then stops ticking while the integrated server is still saving: "Saving world"
        // forever. destroy() is the same thing the game does after its loop ends --
        // disconnect (which saves), close, exit -- but called while the loop is still
        // running, so the save has something to pump it.
        log.info("Thermite: saving and quitting through Minecraft.destroy()");
        client.destroy();
    }

    private static void run(Logger log, Minecraft client,
                            List<SectionMeshCapture.Captured> meshes,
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
            drawSection(log, device, compiler, target, meshes.get(0), atlas, atlasTexture,
                    lightmap, sampler);
            drawWithGameCamera(log, device, compiler, target, meshes, atlas, atlasTexture,
                    lightmap, sampler);
            drawWholeView(log, device, compiler, atlas, atlasTexture, lightmap, sampler);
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

    // ── Part 3: the game's own camera ────────────────────────────────────────

    /**
     * Draws a section with the matrices and camera the game used for its last world
     * frame, and checks the result against the same projection computed on the CPU.
     *
     * <p>The state comes from {@link FrameState}, which a mixin fills at the head of
     * {@code LevelRenderer.renderLevel}: the view matrix, the projection, and the
     * camera position that {@code Globals} carries as a block position plus an offset
     * from it. The section's {@code ChunkPosition} comes from the mixin on
     * {@code RenderSection.upload}, because the mesh's vertices are section-local.
     *
     * <p>The check is that every drawn pixel lands inside the hull the CPU projection
     * puts the mesh in, that the image is not a sliver of that hull, and that moving
     * {@code ChunkPosition} two blocks moves the image by what the CPU projection
     * predicts. Two implementations of the same documented formula (GLSL in the
     * shader, plain arithmetic here) have to agree; a transposed matrix, a missing
     * camera offset or a section position of zero would put them in different places.
     */
    private static void drawWithGameCamera(Logger log, SdlGpuDevice device,
                                           SdlGpuShaderCompiler compiler,
                                           SdlGpuOffscreenTarget target,
                                           List<SectionMeshCapture.Captured> meshes,
                                           BlockAtlas.Snapshot atlas, SdlGpuTexture atlasTexture,
                                           SdlGpuTexture lightmap, SdlGpuSampler sampler)
            throws Throwable {
        FrameState.Frame frame = FrameState.latest();
        if (frame == null || frame.view() == null || frame.projection() == null) {
            log.warn("Thermite: game camera FAILED — frame state missing (view={}, projection={})",
                    frame != null && frame.view() != null,
                    frame != null && frame.projection() != null);
            return;
        }
        log.info("Thermite: game camera at ({}, {}, {}), yaw {} pitch {}, window {}x{} {}",
                frame.cameraX(), frame.cameraY(), frame.cameraZ(), frame.yaw(), frame.pitch(),
                frame.windowWidth(), frame.windowHeight(),
                frame.identified().isEmpty() ? "" : "[" + frame.identified() + "]");

        // The camera's world position split the way Globals wants it.
        int cameraBlockX = (int) Math.floor(frame.cameraX());
        int cameraBlockY = (int) Math.floor(frame.cameraY());
        int cameraBlockZ = (int) Math.floor(frame.cameraZ());
        // GlobalSettingsUniform writes CameraOffset as blockPos - cameraPos, not the
        // fractional part the name suggests. With the sign the other way, terrain.vsh
        // computes Position + origin + camera - 2*blockPos, which puts the geometry
        // 2*frac from where this file's projection expects it — measured at 9 px in x
        // and -6 px in y before the sign was corrected.
        CameraGlobals globals = new CameraGlobals(cameraBlockX, cameraBlockY, cameraBlockZ,
                (float) (cameraBlockX - frame.cameraX()),
                (float) (cameraBlockY - frame.cameraY()),
                (float) (cameraBlockZ - frame.cameraZ()));

        // A section can only be compared with a projection if all of it is in front
        // of the camera and inside the frame: a clipped vertex has no honest
        // projected position, and the camera's own section straddles the near plane.
        SectionMeshCapture.Captured best = null;
        Projected bestProjection = null;
        float bestArea = 0;
        for (SectionMeshCapture.Captured candidate : meshes) {
            Projected p = project(candidate, frame, 0, 0, 0);
            if (p == null) {
                log.info("Thermite: game camera candidate {} — nothing in front",
                        candidate.origin());
                continue;
            }
            boolean fits = p.box()[0] >= 0 && p.box()[1] >= 0
                    && p.box()[2] < WIDTH && p.box()[3] < HEIGHT;
            boolean inFront = p.minW() >= 1f;
            boolean cameraInside = frame.cameraX() >= candidate.originX() - 1
                    && frame.cameraX() < candidate.originX() + 17
                    && frame.cameraY() >= candidate.originY() - 1
                    && frame.cameraY() < candidate.originY() + 17
                    && frame.cameraZ() >= candidate.originZ() - 1
                    && frame.cameraZ() < candidate.originZ() + 17;
            float area = (float) (p.box()[2] - p.box()[0]) * (p.box()[3] - p.box()[1]);
            log.info("Thermite: game camera candidate {} {} vertices {} box {} nearest w {} "
                            + "fits {} inFront {} cameraInside {}",
                    candidate.origin(), candidate.formatName(), candidate.vertexCount(),
                    java.util.Arrays.toString(p.box()), String.format("%.2f", p.minW()),
                    fits, inFront, cameraInside);
            if (!fits || !inFront || cameraInside || area <= bestArea) {
                continue;
            }
            best = candidate;
            bestProjection = p;
            bestArea = area;
        }
        if (best == null) {
            log.warn("Thermite: game camera FAILED — none of {} captured sections is fully in "
                    + "front of the camera and inside the frame", meshes.size());
            return;
        }
        float[][] hull = convexHull(bestProjection);
        log.info("Thermite: game camera section {} {} vertices {} box {} hull {} points",
                best.origin(), best.formatName(), best.vertexCount(),
                java.util.Arrays.toString(bestProjection.box()), hull.length);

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
        short[] indices = SdlGpuQuadIndex.expand(best.vertexCount());
        SdlGpuShader vs = compiler.createShader(device, vsCompiled,
                vsCompiled.uniformBlocks().size());
        try (vs) {
            SdlGpuShader fs = compiler.createShader(device, fsCompiled,
                    fsCompiled.uniformBlocks().size());
            try (fs) {
                SdlGpuGraphicsPipeline pipeline = device.createGraphicsPipeline(
                        SDL_GPU_PRIMITIVETYPE_TRIANGLELIST, target.format(),
                        device.preferredDepthStencilFormat(),
                        best.layout().toVertexInput(vsCompiled.reflection().inputs()), vs, fs,
                        SDL_GPU_CULLMODE_NONE);
                try (pipeline) {
                    SdlGpuBuffer vertexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_VERTEX,
                            best.vertices().length);
                    try (vertexBuffer) {
                        SdlGpuBuffer indexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_INDEX,
                                indices.length * Short.BYTES);
                        try (indexBuffer) {
                            SdlGpuUpload.bytes(device, vertexBuffer, best.vertices(),
                                    "game camera vertices");
                            SdlGpuUpload.shorts(device, indexBuffer, indices,
                                    "game camera indices");

                            float[] pixels = renderGameCamera(device, target, pipeline,
                                    vertexBuffer, indexBuffer, indices.length, atlasTexture, atlas,
                                    lightmap, sampler, compiled, frame, globals,
                                    best.originX(), best.originY(), best.originZ());
                            int[] drawn = boundingBox(pixels);
                            String failure = null;
                            int inside = 0;
                            int outside = 0;
                            for (int y = drawn[1]; y <= drawn[3]; y++) {
                                for (int x = drawn[0]; x <= drawn[2]; x++) {
                                    int i = (y * WIDTH + x) * 3;
                                    if (pixels[i] + pixels[i + 1] + pixels[i + 2] <= 24) {
                                        continue;
                                    }
                                    if (insideHull(hull, x, y, 2f)) {
                                        inside++;
                                    } else {
                                        outside++;
                                    }
                                }
                            }
                            int hullArea = (bestProjection.box()[2] - bestProjection.box()[0])
                                    * (bestProjection.box()[3] - bestProjection.box()[1]);
                            int drawnArea = Math.max(0, drawn[2] - drawn[0])
                                    * Math.max(0, drawn[3] - drawn[1]);
                            float fill = hullArea <= 0 ? 0 : (float) drawnArea / hullArea;
                            log.info("Thermite: game camera drawn {} inside the projected hull "
                                            + "{} — {} px inside, {} outside, {}% of its box",
                                    java.util.Arrays.toString(drawn),
                                    java.util.Arrays.toString(bestProjection.box()),
                                    inside, outside, Math.round(fill * 100));

                            // A wrong matrix, a swapped row or a missing camera offset puts
                            // geometry outside the hull the camera projects it into. Only
                            // pixels on the outline may fall outside, from rounding.
                            // A wrong matrix, a swapped row or a camera offset with the
                            // wrong sign puts geometry outside the hull the camera
                            // projects it into. Only pixels on the outline may fall
                            // outside, from rasterisation and float rounding.
                            if (outside > Math.max(8, inside / 100)) {
                                failure = "game camera: " + outside
                                        + " drawn pixels are outside the hull the camera "
                                        + "projects the mesh into";
                            }
                            // A section that collapsed to a sliver would satisfy containment
                            // trivially, so the image also has to fill its share of the hull.
                            if (failure == null && fill < 0.35f) {
                                failure = "game camera: drawn pixels cover "
                                        + Math.round(fill * 100) + "% of the projected hull's "
                                        + "box, so the draw is not the section the camera sees";
                            }

                            // The mesh is whatever the section builds, so its silhouette can
                            // be a sliver of the hull. A 16-block box with corners this code
                            // knows exactly has a definite answer: the silhouette of a
                            // convex solid is the convex hull of its eight corners, so the
                            // drawn box and the projected box must agree to a pixel or two.
                            // Six blocks across, centred in the section: large enough to
                            // measure, small enough that neither the frame nor the near
                            // plane clips it, which would make the box comparison lie.
                            byte[] box = boxMesh(best.layout(), 6f, 5f, atlas.u0(), atlas.v0(),
                                    atlas.u1(), atlas.v1());
                            SectionMeshCapture.Captured boxSection = new SectionMeshCapture.Captured(
                                    box, 24, 36, "QUADS", "SHORT", best.layout(), "synthetic box",
                                    best.originX(), best.originY(), best.originZ());
                            SdlGpuBuffer boxVertices = device.createBuffer(SDL_GPU_BUFFERUSAGE_VERTEX,
                                    box.length);
                            try (boxVertices) {
                                SdlGpuUpload.bytes(device, boxVertices, box, "game camera box");
                                float[] boxPixels = renderGameCamera(device, target, pipeline,
                                        boxVertices, indexBuffer, 36, atlasTexture, atlas,
                                        lightmap, sampler, compiled, frame, globals,
                                        best.originX(), best.originY(), best.originZ());
                                int[] boxDrawn = boundingBox(boxPixels);
                                int[] boxExpected = project(boxSection, frame, 0, 0, 0).box();
                                log.info("Thermite: game camera box drawn {} projected {}",
                                        java.util.Arrays.toString(boxDrawn),
                                        java.util.Arrays.toString(boxExpected));
                                if (!boxNear(boxDrawn, boxExpected, 2)) {
                                    failure = "a 6-block box centred in the section draws at "
                                            + java.util.Arrays.toString(boxDrawn) + " but the "
                                            + "camera projects its corners to "
                                            + java.util.Arrays.toString(boxExpected);
                                }
                            }

                            // Move the section two blocks: the image has to move by what the
                            // camera's projection says it moves by.
                            Projected shiftedProjection = project(best, frame, 2, 0, 0);
                            float[] shiftedPixels = renderGameCamera(device, target, pipeline,
                                    vertexBuffer, indexBuffer, indices.length, atlasTexture,
                                    atlas, lightmap, sampler, compiled, frame, globals,
                                    best.originX() + 2, best.originY(), best.originZ());
                            int[] drawnShift = boundingBox(shiftedPixels);
                            int dxDrawn = drawnShift[0] - drawn[0];
                            int dyDrawn = drawnShift[1] - drawn[1];
                            int dxExpected = Math.round(shiftedProjection.box()[0]
                                    - bestProjection.box()[0]);
                            int dyExpected = Math.round(shiftedProjection.box()[1]
                                    - bestProjection.box()[1]);
                            log.info("Thermite: game camera ChunkPosition +2 moved ({}, {}), "
                                            + "camera predicts ({}, {})",
                                    dxDrawn, dyDrawn, dxExpected, dyExpected);
                            if (failure == null
                                    && (Math.abs(dxDrawn - dxExpected) > 4
                                    || Math.abs(dyDrawn - dyExpected) > 4)) {
                                failure = "ChunkPosition +2 moved the mesh ("
                                        + dxDrawn + ", " + dyDrawn + ") px but the camera "
                                        + "projects (" + dxExpected + ", " + dyExpected + ")";
                            }
                            if (failure != null) {
                                throw new IllegalStateException(failure);
                            }
                            log.info("Thermite: game camera PASSED");
                        }
                    }
                }
            }
        }
    }

    // ── Part 4: the whole view ───────────────────────────────────────────────

    /**
     * Draws every section the game culled in for this frame, in one pass, with one
     * draw call per section, and checks the result against a CPU projection of the
     * same boxes.
     *
     * <p>This is the first thing here that is not a sample: the section list is the
     * game's own {@code LevelRenderer.visibleSections} for the frame, the meshes are
     * the ones the game uploaded for those sections, and the matrices are the ones
     * {@code renderLevel} was called with. What is missing from a picture of the world
     * is what the test reports: layers other than {@code SOLID}, entities, the sky.
     *
     * <p>One vertex buffer and one index buffer hold every section, with
     * {@code vertexOffset} and {@code firstIndex} selecting one section's slice, so a
     * frame costs two buffer creations instead of one pair per section.
     */
    private static void drawWholeView(Logger log, SdlGpuDevice device,
                                      SdlGpuShaderCompiler compiler, BlockAtlas.Snapshot atlas,
                                      SdlGpuTexture atlasTexture, SdlGpuTexture lightmap,
                                      SdlGpuSampler sampler) throws Throwable {
        FrameState.Frame frame = FrameState.latest();
        if (frame == null || frame.view() == null || frame.projection() == null) {
            log.warn("Thermite: whole view FAILED — frame state missing");
            return;
        }
        List<FrameState.Origin> visible = frame.visible();
        if (visible.isEmpty()) {
            log.warn("Thermite: whole view FAILED — no visible sections captured");
            return;
        }

        // Collect the geometry first: everything in one vertex buffer, one index
        // buffer, and a per-section slice.
        List<SectionMeshCapture.Captured> drawn = new ArrayList<>();
        List<FrameState.Origin> drawnOrigins = new ArrayList<>();
        int missing = 0;
        int skipped = 0;
        int nearClipped = 0;
        int vertexBytes = 0;
        int indexCount = 0;
        for (FrameState.Origin origin : visible) {
            SectionMeshCapture.Captured mesh = SectionMeshCapture.mesh(origin.x(), origin.y(),
                    origin.z(), "SOLID");
            if (mesh == null) {
                missing++;
                continue;
            }
            if (!mesh.mode().equals("QUADS") || mesh.vertexCount() <= 0) {
                skipped++;
                continue;
            }
            if (nearestCornerClipW(origin, frame) < 1f) {
                // A section that straddles the near plane has no projected box: some of
                // its corners are behind the camera, so a CPU projection cannot say where
                // it should appear. Drawing it would put pixels outside every box the test
                // can check, so it is left out and counted.
                nearClipped++;
                continue;
            }
            drawn.add(mesh);
            drawnOrigins.add(origin);
            vertexBytes += mesh.vertices().length;
            indexCount += mesh.vertexCount() / 4 * 6;
        }
        log.info("Thermite: whole view — {} sections visible, {} drawn, {} without a mesh, "
                        + "{} not quads, {} near plane, {} KiB of vertices, {} indices",
                visible.size(), drawn.size(), missing, skipped, nearClipped,
                vertexBytes / 1024, indexCount);
        if (drawn.isEmpty()) {
            log.warn("Thermite: whole view FAILED — nothing to draw");
            return;
        }

        try (SdlGpuOffscreenTarget view = SdlGpuOffscreenTarget.create(device, VIEW_WIDTH,
                VIEW_HEIGHT)) {
            MinecraftShaderCorpus.Corpus corpus = MinecraftShaderCorpus.read(
                    MinecraftShaderCorpus.locate());
            GlslPrep.Prepared prepared = GlslPrep.prepare(
                    corpus.pairs().get("core/terrain").vertex(),
                    corpus.pairs().get("core/terrain").fragment(), corpus.includes());
            SdlGpuShaderCompiler.Compiled vsCompiled = compiler.compileGlsl("core/terrain.vsh",
                    prepared.vertex(), SdlGpuShaderCompiler.STAGE_VERTEX, "main");
            SdlGpuShaderCompiler.Compiled fsCompiled = compiler.compileGlsl("core/terrain.fsh",
                    prepared.fragment(), SdlGpuShaderCompiler.STAGE_FRAGMENT, "main");
            SdlGpuShaderCompiler.Compiled[] compiled = {vsCompiled, fsCompiled};
            SdlGpuVertexFormat.Layout layout = drawn.get(0).layout();
            SdlGpuShader vs = compiler.createShader(device, vsCompiled,
                    vsCompiled.uniformBlocks().size());
            try (vs) {
                SdlGpuShader fs = compiler.createShader(device, fsCompiled,
                        fsCompiled.uniformBlocks().size());
                try (fs) {
                    SdlGpuGraphicsPipeline pipeline = device.createGraphicsPipeline(
                            SDL_GPU_PRIMITIVETYPE_TRIANGLELIST, view.format(),
                            device.preferredDepthStencilFormat(),
                            layout.toVertexInput(vsCompiled.reflection().inputs()), vs, fs,
                            SDL_GPU_CULLMODE_NONE);
                    try (pipeline) {
                        byte[] vertices = new byte[vertexBytes];
                        short[] indices = new short[indexCount];
                        int[] vertexStart = new int[drawn.size()];
                        int[] firstIndex = new int[drawn.size()];
                        int[] indexLength = new int[drawn.size()];
                        int vertexCursor = 0;
                        int indexCursor = 0;
                        int quadVertexCursor = 0;
                        int positionOffset = layout.offsets().get(0);
                        java.nio.FloatBuffer vertexFloats = ByteBuffer.wrap(vertices)
                                .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
                        for (int i = 0; i < drawn.size(); i++) {
                            SectionMeshCapture.Captured mesh = drawn.get(i);
                            System.arraycopy(mesh.vertices(), 0, vertices, vertexCursor,
                                    mesh.vertices().length);
                            // Bake the section's camera-relative offset into its positions:
                            // terrain.vsh adds (ChunkPosition - CameraBlockPos) + CameraOffset,
                            // and only four uniform pushes per slot take effect in a pass, so
                            // 47 sections cannot each have their own. Moving the vertices is
                            // exact — the same float addition the shader would do — and lets
                            // one push serve every draw.
                            FrameState.Origin origin = drawnOrigins.get(i);
                            float offsetX = (float) (origin.x() - frame.cameraX());
                            float offsetY = (float) (origin.y() - frame.cameraY());
                            float offsetZ = (float) (origin.z() - frame.cameraZ());
                            int firstFloat = vertexCursor / Float.BYTES;
                            int stride = layout.pitch() / Float.BYTES;
                            for (int v = 0; v < mesh.vertexCount(); v++) {
                                int base = firstFloat + v * stride + positionOffset / Float.BYTES;
                                vertexFloats.put(base, vertexFloats.get(base) + offsetX);
                                vertexFloats.put(base + 1, vertexFloats.get(base + 1) + offsetY);
                                vertexFloats.put(base + 2, vertexFloats.get(base + 2) + offsetZ);
                            }
                            vertexStart[i] = vertexCursor / layout.pitch();
                            System.arraycopy(SdlGpuQuadIndex.expand(mesh.vertexCount()), 0,
                                    indices, indexCursor, mesh.vertexCount() / 4 * 6);
                            firstIndex[i] = indexCursor;
                            indexLength[i] = mesh.vertexCount() / 4 * 6;
                            vertexCursor += mesh.vertices().length;
                            indexCursor += mesh.vertexCount() / 4 * 6;
                            quadVertexCursor += mesh.vertexCount();
                        }
                        log.info("Thermite: whole view — {} vertices in one buffer",
                                quadVertexCursor);
                        int mismatched = 0;
                        for (SectionMeshCapture.Captured mesh : drawn) {
                            if (mesh.vertices().length != mesh.vertexCount() * layout.pitch()) {
                                mismatched++;
                            }
                        }
                        log.info("Thermite: whole view — pitch {}; {} sections whose bytes are "
                                        + "not vertices*pitch",
                                layout.pitch(), mismatched);

                        SdlGpuBuffer vertexBuffer = device.createBuffer(
                                SDL_GPU_BUFFERUSAGE_VERTEX, vertices.length);
                        try (vertexBuffer) {
                            SdlGpuBuffer indexBuffer = device.createBuffer(
                                    SDL_GPU_BUFFERUSAGE_INDEX,
                                    indices.length * Short.BYTES);
                            try (indexBuffer) {
                                SdlGpuUpload.bytes(device, vertexBuffer, vertices,
                                        "whole view vertices");
                                SdlGpuUpload.shorts(device, indexBuffer, indices,
                                        "whole view indices");

                                // The vertices are camera-relative now, so the shader's
                                // camera block is zero and ChunkPosition is zero for every
                                // section: one push of each block covers the whole frame.
                                CameraGlobals globals = new CameraGlobals(0, 0, 0, 0f, 0f, 0f);

                                float[] pixels = renderWholeView(view, pipeline, vertexBuffer,
                                        indexBuffer, drawnOrigins, vertexStart, firstIndex,
                                        indexLength, atlasTexture, atlas, lightmap, sampler,
                                        compiled, frame, globals, layout);

                                writePng(pixels, VIEW_WIDTH, VIEW_HEIGHT,
                                        "whole-view-" + VIEW_WIDTH + "x" + VIEW_HEIGHT + ".png");
                                int[] drawnBox = boundingBox(pixels, VIEW_WIDTH, VIEW_HEIGHT);
                                int covered = countCovered(pixels, VIEW_WIDTH, VIEW_HEIGHT);
                                int colours = distinctColours(pixels, VIEW_WIDTH, VIEW_HEIGHT);
                                log.info("Thermite: whole view — {} px covered ({}% of the "
                                                + "frame), {} distinct colours, bounding box {}",
                                        covered, Math.round(100f * covered
                                                / (VIEW_WIDTH * (long) VIEW_HEIGHT)), colours,
                                        java.util.Arrays.toString(drawnBox));

                                // Every covered pixel has to fall inside the union of the
                                // boxes the camera projects the drawn sections into. A
                                // section drawn at the wrong ChunkPosition, or with the
                                // wrong matrix, lands outside that union.
                                boolean[] mask = new boolean[VIEW_WIDTH * VIEW_HEIGHT];
                                int masked = 0;
                                for (FrameState.Origin origin : drawnOrigins) {
                                    masked += fillProjectedBox(mask, frame, origin);
                                }
                                int inside = 0;
                                int outside = 0;
                                for (int y = 0; y < VIEW_HEIGHT; y++) {
                                    for (int x = 0; x < VIEW_WIDTH; x++) {
                                        int i = (y * VIEW_WIDTH + x) * 3;
                                        if (pixels[i] + pixels[i + 1] + pixels[i + 2] <= 24) {
                                            continue;
                                        }
                                        if (mask[y * VIEW_WIDTH + x]) {
                                            inside++;
                                        } else {
                                            outside++;
                                        }
                                    }
                                }
                                log.info("Thermite: whole view — {} px inside the projected boxes,"
                                                + " {} outside; the boxes cover {} px",
                                        inside, outside, masked);
                                String failure = null;
                                if (outside > Math.max(64, inside / 100)) {
                                    failure = outside + " covered pixels are outside every "
                                            + "projected section box";
                                } else if (inside < maskCoverageFloor(masked)) {
                                    failure = "only " + inside + " of " + masked + " masked "
                                            + "pixels were drawn, so sections are missing";
                                }
                                if (failure != null) {
                                    throw new IllegalStateException("whole view: " + failure);
                                }
                                log.info("Thermite: whole view PASSED");
                            }
                        }
                    }
                }
            }
        }
    }

    /** Draws every collected section; the uniform blocks are pushed per draw. */
    private static float[] renderWholeView(SdlGpuOffscreenTarget view,
                                           SdlGpuGraphicsPipeline pipeline,
                                           SdlGpuBuffer vertexBuffer, SdlGpuBuffer indexBuffer,
                                           List<FrameState.Origin> origins, int[] vertexStart,
                                           int[] firstIndex, int[] indexLength,
                                           SdlGpuTexture atlasTexture, BlockAtlas.Snapshot atlas,
                                           SdlGpuTexture lightmap, SdlGpuSampler sampler,
                                           SdlGpuShaderCompiler.Compiled[] compiled,
                                           FrameState.Frame frame, CameraGlobals globals,
                                           SdlGpuVertexFormat.Layout layout) throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment pixels = arena.allocate(view.byteSize());
            view.renderToRgba(CLEAR, (pass, width, height) -> {
                SdlGpuCommandBuffer cmdbuf = pass.commandBuffer();
                try (Arena tmp = Arena.ofConfined()) {
                    for (int stage = 0; stage < compiled.length; stage++) {
                        for (int slot = 0; slot < compiled[stage].uniformBlocks().size(); slot++) {
                            String block = compiled[stage].uniformBlocks().get(slot);
                            MemorySegment data = gameBlockData(tmp, block, frame, globals, atlas,
                                    0, 0, 0);
                            if (stage == 0) {
                                cmdbuf.pushVertexUniformData(slot, data, (int) data.byteSize());
                            } else {
                                cmdbuf.pushFragmentUniformData(slot, data, (int) data.byteSize());
                            }
                        }
                    }
                }
                pass.bindGraphicsPipeline(pipeline.handle());
                pass.bindVertexBuffers(0, vertexBuffer);
                pass.bindIndexBuffer(indexBuffer, 0, SDL_GPU_INDEXELEMENTSIZE_16BIT);
                pass.bindVertexSamplers(0, lightmap, sampler);
                pass.bindFragmentSamplers(0, atlasTexture, sampler);
                for (int i = 0; i < origins.size(); i++) {
                    pass.drawIndexedPrimitives(indexLength[i], 1, firstIndex[i],
                            vertexStart[i], 0);
                }
            }, pixels);
            return toFloats(pixels, VIEW_WIDTH, VIEW_HEIGHT);
        }
    }

    /** Pixel box of a section's eight projected corners, or null when one is behind. */
    private static int[] projectBox(FrameState.Origin origin, FrameState.Frame frame) {
        float[] viewProjection = multiply(frame.projection(), frame.view());
        int left = Integer.MAX_VALUE, top = Integer.MAX_VALUE;
        int right = Integer.MIN_VALUE, bottom = Integer.MIN_VALUE;
        for (int corner = 0; corner < 8; corner++) {
            float x = (float) (origin.x() + ((corner & 1) == 0 ? 0 : 16) - frame.cameraX());
            float y = (float) (origin.y() + ((corner & 2) == 0 ? 0 : 16) - frame.cameraY());
            float z = (float) (origin.z() + ((corner & 4) == 0 ? 0 : 16) - frame.cameraZ());
            float clipW = viewProjection[3] * x + viewProjection[7] * y
                    + viewProjection[11] * z + viewProjection[15];
            if (clipW <= 1e-5f) {
                return null;
            }
            float clipX = viewProjection[0] * x + viewProjection[4] * y
                    + viewProjection[8] * z + viewProjection[12];
            float clipY = viewProjection[1] * x + viewProjection[5] * y
                    + viewProjection[9] * z + viewProjection[13];
            int px = Math.round((clipX / clipW + 1f) / 2f * VIEW_WIDTH);
            int py = Math.round((1f - clipY / clipW) / 2f * VIEW_HEIGHT);
            left = Math.min(left, px);
            right = Math.max(right, px);
            top = Math.min(top, py);
            bottom = Math.max(bottom, py);
        }
        return new int[] {left, top, right, bottom};
    }

    /** The smallest clip-space w of a section's eight corners: below 1 it straddles the near plane. */
    private static float nearestCornerClipW(FrameState.Origin origin, FrameState.Frame frame) {
        float[] viewProjection = multiply(frame.projection(), frame.view());
        float min = Float.MAX_VALUE;
        for (int corner = 0; corner < 8; corner++) {
            float x = (float) (origin.x() + ((corner & 1) == 0 ? 0 : 16) - frame.cameraX());
            float y = (float) (origin.y() + ((corner & 2) == 0 ? 0 : 16) - frame.cameraY());
            float z = (float) (origin.z() + ((corner & 4) == 0 ? 0 : 16) - frame.cameraZ());
            float clipW = viewProjection[3] * x + viewProjection[7] * y
                    + viewProjection[11] * z + viewProjection[15];
            min = Math.min(min, clipW);
        }
        return min;
    }

    /**
     * Rasterises the convex hull of a section's eight projected corners into
     * {@code mask} and returns how many pixels it set.
     */
    private static int fillProjectedBox(boolean[] mask, FrameState.Frame frame,
                                        FrameState.Origin origin) {
        float[] viewProjection = multiply(frame.projection(), frame.view());
        float[][] points = new float[8][];
        int n = 0;
        for (int corner = 0; corner < 8; corner++) {
            float x = origin.x() + ((corner & 1) == 0 ? 0 : 16);
            float y = origin.y() + ((corner & 2) == 0 ? 0 : 16);
            float z = origin.z() + ((corner & 4) == 0 ? 0 : 16);
            float wx = (float) (x - frame.cameraX());
            float wy = (float) (y - frame.cameraY());
            float wz = (float) (z - frame.cameraZ());
            float clipW = viewProjection[3] * wx + viewProjection[7] * wy
                    + viewProjection[11] * wz + viewProjection[15];
            if (clipW <= 1e-5f) {
                return 0;   // straddles the near plane: no honest projected box
            }
            float clipX = viewProjection[0] * wx + viewProjection[4] * wy
                    + viewProjection[8] * wz + viewProjection[12];
            float clipY = viewProjection[1] * wx + viewProjection[5] * wy
                    + viewProjection[9] * wz + viewProjection[13];
            points[n++] = new float[] {(clipX / clipW + 1f) / 2f * VIEW_WIDTH,
                    (1f - clipY / clipW) / 2f * VIEW_HEIGHT};
        }
        float[][] hull = convexHull(points, n);
        if (hull.length < 3) {
            return 0;
        }
        float minY = Float.MAX_VALUE;
        float maxY = -Float.MAX_VALUE;
        for (float[] point : hull) {
            minY = Math.min(minY, point[1]);
            maxY = Math.max(maxY, point[1]);
        }
        int set = 0;
        int firstRow = Math.max(0, (int) Math.floor(minY));
        int lastRow = Math.min(VIEW_HEIGHT - 1, (int) Math.ceil(maxY));
        float[] crossings = new float[hull.length];
        for (int row = firstRow; row <= lastRow; row++) {
            float sample = row + 0.5f;
            int count = 0;
            for (int i = 0; i < hull.length; i++) {
                float[] a = hull[i];
                float[] b = hull[(i + 1) % hull.length];
                if ((a[1] <= sample && b[1] > sample) || (b[1] <= sample && a[1] > sample)) {
                    float t = (sample - a[1]) / (b[1] - a[1]);
                    crossings[count++] = a[0] + t * (b[0] - a[0]);
                }
            }
            java.util.Arrays.sort(crossings, 0, count);
            for (int i = 0; i + 1 < count; i += 2) {
                int from = Math.max(0, (int) Math.ceil(crossings[i] - 2f));
                int to = Math.min(VIEW_WIDTH - 1, (int) Math.floor(crossings[i + 1] + 2f));
                for (int x = from; x <= to; x++) {
                    if (!mask[row * VIEW_WIDTH + x]) {
                        mask[row * VIEW_WIDTH + x] = true;
                        set++;
                    }
                }
            }
        }
        return set;
    }

    /** A draw that covers less of the projected boxes than this is missing sections. */
    private static int maskCoverageFloor(int masked) {
        return masked / 5;
    }

    /** Convex hull of {@code n} points (Andrew's monotone chain, counter-clockwise). */
    private static float[][] convexHull(float[][] points, int n) {
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) {
            order[i] = i;
        }
        java.util.Arrays.sort(order, (a, b) -> points[a][0] != points[b][0]
                ? Float.compare(points[a][0], points[b][0])
                : Float.compare(points[a][1], points[b][1]));
        float[][] chain = new float[2 * n + 1][];
        int k = 0;
        for (Integer i : order) {
            while (k >= 2 && cross(chain[k - 2], chain[k - 1], points[i]) <= 0) {
                k--;
            }
            chain[k++] = points[i];
        }
        for (int i = n - 2, lower = k + 1; i >= 0; i--) {
            while (k >= lower && cross(chain[k - 2], chain[k - 1], points[order[i]]) <= 0) {
                k--;
            }
            chain[k++] = points[order[i]];
        }
        return java.util.Arrays.copyOf(chain, Math.max(0, k - 1));
    }

    private static void writePng(float[] pixels, int width, int height, String name) {
        try {
            java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(width, height,
                    java.awt.image.BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int i = (y * width + x) * 3;
                    int rgb = ((int) pixels[i] << 16) | ((int) pixels[i + 1] << 8)
                            | (int) pixels[i + 2];
                    image.setRGB(x, y, rgb);
                }
            }
            javax.imageio.ImageIO.write(image, "png", new java.io.File("thermite-" + name));
        } catch (Throwable t) {
            System.out.println("[WholeView] could not write " + name + ": " + t);
        }
    }

    /** What {@code Globals} needs: the camera split into block position and offset. */
    private record CameraGlobals(int blockX, int blockY, int blockZ,
                                 float offsetX, float offsetY, float offsetZ) {}

    private static float[] renderGameCamera(SdlGpuDevice device, SdlGpuOffscreenTarget target,
                                            SdlGpuGraphicsPipeline pipeline,
                                            SdlGpuBuffer vertexBuffer, SdlGpuBuffer indexBuffer,
                                            int indexCount, SdlGpuTexture atlasTexture,
                                            BlockAtlas.Snapshot atlas, SdlGpuTexture lightmap,
                                            SdlGpuSampler sampler,
                                            SdlGpuShaderCompiler.Compiled[] compiled,
                                            FrameState.Frame frame, CameraGlobals globals,
                                            int chunkX, int chunkY, int chunkZ) throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment pixels = arena.allocate(target.byteSize());
            target.renderToRgba(CLEAR, (pass, width, height) -> {
                SdlGpuCommandBuffer cmdbuf = pass.commandBuffer();
                try (Arena tmp = Arena.ofConfined()) {
                    for (int stage = 0; stage < compiled.length; stage++) {
                        List<String> blocks = compiled[stage].uniformBlocks();
                        for (int slot = 0; slot < blocks.size(); slot++) {
                            MemorySegment data = gameBlockData(tmp, blocks.get(slot), frame,
                                    globals, atlas, chunkX, chunkY, chunkZ);
                            if (stage == 0) {
                                cmdbuf.pushVertexUniformData(slot, data, (int) data.byteSize());
                            } else {
                                cmdbuf.pushFragmentUniformData(slot, data, (int) data.byteSize());
                            }
                        }
                    }
                }
                pass.bindGraphicsPipeline(pipeline.handle());
                pass.bindVertexBuffers(0, vertexBuffer);
                pass.bindIndexBuffer(indexBuffer, 0, SDL_GPU_INDEXELEMENTSIZE_16BIT);
                pass.bindVertexSamplers(0, lightmap, sampler);
                pass.bindFragmentSamplers(0, atlasTexture, sampler);
                pass.drawIndexedPrimitives(indexCount, 1, 0, 0, 0);
            }, pixels);
            return toFloats(pixels);
        }
    }

    /**
     * The uniform block, by name, as the shader declared it. The names come from the
     * compiled SPIR-V, not from a table, so a block the shader does not use is never
     * filled and one it does use cannot be silently skipped.
     */
    private static MemorySegment gameBlockData(Arena arena, String block, FrameState.Frame frame,
                                               CameraGlobals globals, BlockAtlas.Snapshot atlas,
                                               int chunkX, int chunkY, int chunkZ) {
        switch (block) {
            case "ChunkSection" -> {
                MemorySegment data = arena.allocate(96);
                writeMatrix(data, 0, frame.view());
                data.set(ValueLayout.JAVA_FLOAT, 64, 1f);           // ChunkVisibility
                data.set(ValueLayout.JAVA_INT, 72, atlas.width());  // TextureSize
                data.set(ValueLayout.JAVA_INT, 76, atlas.height());
                data.set(ValueLayout.JAVA_INT, 80, chunkX);         // ChunkPosition
                data.set(ValueLayout.JAVA_INT, 84, chunkY);
                data.set(ValueLayout.JAVA_INT, 88, chunkZ);
                return data;
            }
            case "Globals" -> {
                MemorySegment data = arena.allocate(64);
                data.set(ValueLayout.JAVA_INT, 0, globals.blockX());
                data.set(ValueLayout.JAVA_INT, 4, globals.blockY());
                data.set(ValueLayout.JAVA_INT, 8, globals.blockZ());
                data.set(ValueLayout.JAVA_FLOAT, 16, globals.offsetX());
                data.set(ValueLayout.JAVA_FLOAT, 20, globals.offsetY());
                data.set(ValueLayout.JAVA_FLOAT, 24, globals.offsetZ());
                data.set(ValueLayout.JAVA_FLOAT, 32, frame.windowWidth()); // ScreenSize
                data.set(ValueLayout.JAVA_FLOAT, 36, frame.windowHeight());
                data.set(ValueLayout.JAVA_FLOAT, 40, 1f);   // GlintAlpha
                data.set(ValueLayout.JAVA_FLOAT, 44, 0f);   // GameTime
                data.set(ValueLayout.JAVA_INT, 48, 0);      // MenuBlurRadius
                data.set(ValueLayout.JAVA_INT, 52, 0);      // UseRgss
                return data;
            }
            case "Projection" -> {
                MemorySegment data = arena.allocate(64);
                writeMatrix(data, 0, frame.projection());
                return data;
            }
            case "Fog" -> {
                // FogColor.a = 0 multiplies every fog contribution away; the distances
                // are left at zero so the frame shows the section, not the sky.
                MemorySegment data = arena.allocate(48);
                writeVec4(data, 0, 0f, 0f, 0f, 0f);
                return data;
            }
            case "DynamicTransforms" -> {
                MemorySegment data = arena.allocate(160);
                writeMatrix(data, 0, identity());
                writeVec4(data, 64, 1f, 1f, 1f, 1f);
                writeMatrix(data, 96, identity());
                return data;
            }
            default -> throw new IllegalStateException("no uniform data for block " + block);
        }
    }

    /** Left, top, right, bottom within {@code tolerance} on every side. */
    private static boolean boxNear(int[] drawn, int[] expected, int tolerance) {
        if (drawn[2] < drawn[0] || drawn[3] < drawn[1]) {
            return false;
        }
        return Math.abs(drawn[0] - expected[0]) <= tolerance
                && Math.abs(drawn[1] - expected[1]) <= tolerance
                && Math.abs(drawn[2] - expected[2]) <= tolerance
                && Math.abs(drawn[3] - expected[3]) <= tolerance;
    }

    /** A projected mesh: pixel coordinates, the nearest vertex, and the box they span. */
    private record Projected(float[] xs, float[] ys, int[] box, float minW) {}

    /**
     * Projects the mesh's vertices the way {@code terrain.vsh} does, or returns null
     * when nothing is in front of the camera.
     *
     * <p>{@code chunkDx} shifts {@code ChunkPosition}, which is how the second frame
     * checks that moving a section moves the geometry by what the camera says.
     */
    private static Projected project(SectionMeshCapture.Captured mesh, FrameState.Frame frame,
                                     int chunkDx, int chunkDy, int chunkDz) {
        return project(mesh, frame, chunkDx, chunkDy, chunkDz, 0, 0, 0);
    }

    /** As above, with the camera moved by {@code (camDx, camDy, camDz)} blocks. */
    private static Projected project(SectionMeshCapture.Captured mesh, FrameState.Frame frame,
                                     int chunkDx, int chunkDy, int chunkDz,
                                     float camDx, float camDy, float camDz) {
        float[] viewProjection = multiply(frame.projection(), frame.view());
        SdlGpuVertexFormat.Layout layout = mesh.layout();
        int positionElement = -1;
        for (int e = 0; e < layout.elements().size(); e++) {
            if (layout.elements().get(e).attribute().equals("Position")) {
                positionElement = e;
            }
        }
        if (positionElement < 0) {
            return null;
        }
        int offset = layout.offsets().get(positionElement);
        java.nio.FloatBuffer floats = ByteBuffer.wrap(mesh.vertices())
                .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        int originX = mesh.originX() + chunkDx;
        int originY = mesh.originY() + chunkDy;
        int originZ = mesh.originZ() + chunkDz;
        float[] xs = new float[mesh.vertexCount()];
        float[] ys = new float[mesh.vertexCount()];
        int left = Integer.MAX_VALUE, top = Integer.MAX_VALUE;
        int right = Integer.MIN_VALUE, bottom = Integer.MIN_VALUE;
        float minW = Float.MAX_VALUE;
        int n = 0;
        for (int v = 0; v < mesh.vertexCount(); v++) {
            int base = v * layout.pitch() + offset;
            float x = floats.get(base / 4);
            float y = floats.get(base / 4 + 1);
            float z = floats.get(base / 4 + 2);
            // terrain.vsh: Position + (ChunkPosition - CameraBlockPos) + CameraOffset,
            // and ChunkPosition, CameraBlockPos and CameraOffset add back up to the
            // section origin minus the camera position. Done in double because a
            // section can be a long way from the camera.
            float wx = (float) (x + originX - frame.cameraX() - camDx);
            float wy = (float) (y + originY - frame.cameraY() - camDy);
            float wz = (float) (z + originZ - frame.cameraZ() - camDz);
            float clipW = viewProjection[3] * wx + viewProjection[7] * wy
                    + viewProjection[11] * wz + viewProjection[15];
            if (clipW <= 1e-5f) {
                continue;
            }
            float clipX = viewProjection[0] * wx + viewProjection[4] * wy
                    + viewProjection[8] * wz + viewProjection[12];
            float clipY = viewProjection[1] * wx + viewProjection[5] * wy
                    + viewProjection[9] * wz + viewProjection[13];
            float px = (clipX / clipW + 1f) / 2f * WIDTH;
            float py = (1f - clipY / clipW) / 2f * HEIGHT;
            xs[n] = px;
            ys[n] = py;
            minW = Math.min(minW, clipW);
            left = Math.min(left, (int) Math.floor(px));
            right = Math.max(right, (int) Math.ceil(px));
            top = Math.min(top, (int) Math.floor(py));
            bottom = Math.max(bottom, (int) Math.ceil(py));
            n++;
        }
        if (n == 0) {
            return null;
        }
        return new Projected(java.util.Arrays.copyOf(xs, n), java.util.Arrays.copyOf(ys, n),
                new int[] {left, top, right, bottom}, minW);
    }

    /** Andrew's monotone chain, counter-clockwise; the meshes are small enough. */
    private static float[][] convexHull(Projected p) {
        Integer[] order = new Integer[p.xs().length];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        java.util.Arrays.sort(order, (a, b) -> p.xs()[a] != p.xs()[b]
                ? Float.compare(p.xs()[a], p.xs()[b]) : Float.compare(p.ys()[a], p.ys()[b]));
        float[][] chain = new float[2 * order.length + 1][];
        int k = 0;
        for (Integer i : order) {
            float[] point = {p.xs()[i], p.ys()[i]};
            while (k >= 2 && cross(chain[k - 2], chain[k - 1], point) <= 0) {
                k--;
            }
            chain[k++] = point;
        }
        for (int i = order.length - 2, lower = k + 1; i >= 0; i--) {
            float[] point = {p.xs()[order[i]], p.ys()[order[i]]};
            while (k >= lower && cross(chain[k - 2], chain[k - 1], point) <= 0) {
                k--;
            }
            chain[k++] = point;
        }
        return java.util.Arrays.copyOf(chain, Math.max(0, k - 1));
    }

    /** A {@code size}³ box of six quads, textured with one atlas sprite. */
    private static byte[] boxMesh(SdlGpuVertexFormat.Layout layout, float size, float centre,
                                  float u0, float v0, float u1, float v1) {
        float[][][] faces = {
            {{size, 0, 0}, {size, 0, size}, {size, size, size}, {size, size, 0}},
            {{0, 0, 0}, {0, size, 0}, {0, size, size}, {0, 0, size}},
            {{0, size, 0}, {size, size, 0}, {size, size, size}, {0, size, size}},
            {{0, 0, 0}, {0, 0, size}, {size, 0, size}, {size, 0, 0}},
            {{0, 0, size}, {0, size, size}, {size, size, size}, {size, 0, size}},
            {{0, 0, 0}, {size, 0, 0}, {size, size, 0}, {0, size, 0}},
        };
        float[][] corners = {{0, 0}, {0, 1}, {1, 1}, {1, 0}};
        ByteBuffer buffer = ByteBuffer.allocate(24 * layout.pitch())
                .order(ByteOrder.LITTLE_ENDIAN);
        int vertex = 0;
        for (float[][] face : faces) {
            for (int corner = 0; corner < 4; corner++) {
                int base = vertex * layout.pitch();
                float[] position = {face[corner][0] + centre, face[corner][1] + centre,
                        face[corner][2] + centre};
                float u = u0 + (u1 - u0) * corners[corner][0];
                float v = v0 + (v1 - v0) * corners[corner][1];
                for (int e = 0; e < layout.elements().size(); e++) {
                    SdlGpuVertexFormat.Element element = layout.elements().get(e);
                    int offset = base + layout.offsets().get(e);
                    switch (element.attribute()) {
                        case "Position" -> {
                            buffer.putFloat(offset, position[0]);
                            buffer.putFloat(offset + 4, position[1]);
                            buffer.putFloat(offset + 8, position[2]);
                        }
                        case "Color" -> {
                            for (int c = 0; c < 4; c++) {
                                buffer.put(offset + c, (byte) 255);
                            }
                        }
                        case "UV0" -> {
                            buffer.putFloat(offset, u);
                            buffer.putFloat(offset + 4, v);
                        }
                        case "UV2" -> {
                            buffer.putShort(offset, (short) 0);
                            buffer.putShort(offset + 2, (short) 0);
                        }
                        case "Normal" -> {
                            buffer.put(offset, (byte) 0);
                            buffer.put(offset + 1, (byte) 0);
                            buffer.put(offset + 2, (byte) 127);
                        }
                        default -> throw new IllegalStateException("box " + element.attribute());
                    }
                }
                vertex++;
            }
        }
        return buffer.array();
    }

    private static float cross(float[] o, float[] a, float[] b) {
        return (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0]);
    }

    /** Whether the pixel centre is inside the convex hull, allowing a little slack. */
    private static boolean insideHull(float[][] hull, int px, int py, float slack) {
        if (hull.length < 3) {
            return true;
        }
        float x = px + 0.5f;
        float y = py + 0.5f;
        for (int i = 0; i < hull.length; i++) {
            float[] a = hull[i];
            float[] b = hull[(i + 1) % hull.length];
            float dx = b[0] - a[0];
            float dy = b[1] - a[1];
            float length = (float) Math.sqrt(dx * dx + dy * dy);
            if (length < 1e-6f) {
                continue;
            }
            // Counter-clockwise hull: inside is to the left of every edge.
            if ((dx * (y - a[1]) - dy * (x - a[0])) / length < -slack) {
                return false;
            }
        }
        return true;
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
        return toFloats(pixels, WIDTH, HEIGHT);
    }

    private static float[] toFloats(MemorySegment pixels, int width, int height) {
        float[] out = new float[width * height * 3];
        for (int i = 0; i < width * height; i++) {
            out[i * 3] = pixels.get(ValueLayout.JAVA_BYTE, i * 4) & 0xFF;
            out[i * 3 + 1] = pixels.get(ValueLayout.JAVA_BYTE, i * 4 + 1) & 0xFF;
            out[i * 3 + 2] = pixels.get(ValueLayout.JAVA_BYTE, i * 4 + 2) & 0xFF;
        }
        return out;
    }

    /** Pixels that are not the clear colour (black). */
    private static int countCovered(float[] pixels) {
        return countCovered(pixels, WIDTH, HEIGHT);
    }

    private static int countCovered(float[] pixels, int width, int height) {
        int count = 0;
        for (int i = 0; i < width * height; i++) {
            if (pixels[i * 3] + pixels[i * 3 + 1] + pixels[i * 3 + 2] > 24) {
                count++;
            }
        }
        return count;
    }

    private static int distinctColours(float[] pixels) {
        return distinctColours(pixels, WIDTH, HEIGHT);
    }

    private static int distinctColours(float[] pixels, int width, int height) {
        Map<Integer, Boolean> seen = new HashMap<>();
        for (int i = 0; i < width * height; i++) {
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
        return boundingBox(pixels, WIDTH, HEIGHT);
    }

    private static int[] boundingBox(float[] pixels, int width, int height) {
        int left = width, top = height, right = -1, bottom = -1;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int i = (y * width + x) * 3;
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
