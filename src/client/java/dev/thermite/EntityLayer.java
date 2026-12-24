package dev.thermite;

import com.mojang.blaze3d.platform.NativeImage;

import dev.thermite.glsl.GlslPrep;
import dev.thermite.glsl.MinecraftShaderCorpus;
import dev.thermite.sdl.SdlGpuBuffer;
import dev.thermite.sdl.SdlGpuDevice;
import dev.thermite.sdl.SdlGpuFrameUploads;
import dev.thermite.sdl.SdlGpuGraphicsPipeline;
import dev.thermite.sdl.SdlGpuRenderPass;
import dev.thermite.sdl.SdlGpuSampler;
import dev.thermite.sdl.SdlGpuShader;
import dev.thermite.sdl.SdlGpuShaderCompiler;
import dev.thermite.sdl.SdlGpuTexture;
import dev.thermite.sdl.SdlGpuUpload;
import dev.thermite.sdl.SdlGpuVertexFormat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.Identifier;

import org.slf4j.Logger;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Draws the entities the game submitted this frame: dropped items, mobs, the hand,
 * and anything else that goes through one of the two entity-level programs.
 *
 * <p>The batch comes from {@link EntityCapture}, which copies the vertices, the
 * indices and the {@code ModelViewMat} that was current at the draw. That matrix is
 * the whole problem: vanilla sets it per entity (the pose stack is translated and
 * rotated per entity), and this backend cannot push a uniform per draw — four
 * pushes per slot take effect in a command buffer, measured in
 * {@code runMultiDraw}. So the matrix is applied on the CPU while the frame's
 * vertex buffer is packed, and the shader is given an identity
 * {@code ModelViewMat}. That is the same shape as the terrain pass, which bakes
 * each section's origin into its vertices for the same reason; the difference is
 * that entities need a full matrix, not an offset.
 *
 * <p><b>Two programs, one pass.</b> {@code core/entity} draws mobs, the hand and
 * block entities; {@code core/rendertype_item_entity_translucent_cull} draws the
 * items lying on the ground, which are a separate program in vanilla and were the
 * one visible thing missing from the first version of this pass. Both take the same
 * six attributes and the same four blocks, so they differ here only in pipeline
 * state, sampler set and vertex layout — the item program's {@code UV1} is a
 * {@code vec2}, the entity program's is the overlay's {@code ivec2}.
 *
 * <p><b>Why the lighting is baked.</b> SDL_GPU has no three-component byte vertex
 * format, so Minecraft's 3-byte normal cannot be bound — and the only thing these
 * shaders do with it is one dot product against vanilla's two fixed light
 * directions. So both programs are compiled with {@code NO_CARDINAL_LIGHTING},
 * which makes {@code vertexColor = Color}, and the shading is computed on the CPU
 * while the vertices are copied. Unused, the normal drops out of the reflection and
 * is never bound, which is also why the terrain program can declare it and not bind
 * it.
 */
final class EntityLayer implements AutoCloseable {

    /** 16-bit indices cap a frame at 65536 vertices; entity batches are far smaller. */
    private static final int MAX_VERTICES = Integer.getInteger(
            "thermite.entityVertexBudget", 65536);

    /** The block atlas is already uploaded; this is its identifier. */
    private static final Identifier BLOCK_ATLAS =
            Identifier.withDefaultNamespace("textures/atlas/blocks.png");

    /** One program's shaders, reflection, and the pipeline built for a layout. */
    private static final class Program {
        final EntityCapture.Kind kind;
        final String name;
        final SdlGpuShader vs;
        final SdlGpuShader fs;
        final SdlGpuShaderCompiler.Compiled[] compiled;
        /**
         * Pipelines by layout and blend. One per key, because blend state is part of the
         * pipeline and a frame holds both kinds at once: the player's outer skin layer is
         * drawn from the same texture and format as its inner one and differs only in being
         * translucent, so a single pipeline per program drew the outer layer opaque - black
         * where the layer is transparent, and over the layer underneath.
         */
        final Map<String, SdlGpuGraphicsPipeline> pipelines = new HashMap<>();
        SdlGpuGraphicsPipeline pipeline;
        String pipelineLayout;

        Program(EntityCapture.Kind kind, String name, SdlGpuShader vs, SdlGpuShader fs,
                SdlGpuShaderCompiler.Compiled[] compiled) {
            this.kind = kind;
            this.name = name;
            this.vs = vs;
            this.fs = fs;
            this.compiled = compiled;
        }

        void close() {
            for (SdlGpuGraphicsPipeline each : pipelines.values()) {
                each.close();
            }
            pipelines.clear();
            vs.close();
            fs.close();
        }
    }

    private final Logger log;
    private final SdlGpuDevice device;
    private final Map<EntityCapture.Kind, Program> programs = new HashMap<>();
    private final SdlGpuTexture lightmap;
    private final SdlGpuTexture blockAtlas;
    private SdlGpuTexture overlay;
    private SdlGpuSampler sampler;
    private final int colourFormat;
    private final int depthFormat;
    private final Minecraft client;

    /** Uploaded textures by identifier. */
    private final Map<Identifier, SdlGpuTexture> textures = new HashMap<>();
    private final Map<Identifier, Path> pendingAtlasDumps = new HashMap<>();
    private final Map<Identifier, Long> warnedAbout = new HashMap<>();
    private final Set<String> reportedBoxes = new HashSet<>();
    private final Set<String> skippedFormats = new HashSet<>();

    /** This frame's batches, taken once so both of a frame's passes see them. */
    private List<EntityCapture.Batch> frameBatches = List.of();

    private boolean closed;
    private int drawnFrames;
    private int lastBatches;
    private int lastCaptured;
    private int lastSkippedTexture;
    private int lastVertices;
    private int skipped;
    /** Calls per progress line, so a frame that draws its entities twice is visible. */
    private int beginCalls;
    private int drawCalls;

    private EntityLayer(Logger log, SdlGpuDevice device, int colourFormat, int depthFormat,
                        SdlGpuTexture lightmap, SdlGpuTexture blockAtlas) {
        this.log = log;
        this.device = device;
        this.colourFormat = colourFormat;
        this.depthFormat = depthFormat;
        this.lightmap = lightmap;
        this.blockAtlas = blockAtlas;
        this.client = Minecraft.getInstance();
    }

    /**
     * Compiles both entity programs and uploads the overlay. Pipelines wait until the
     * first batch, because the vertex layout comes from the batch's own format.
     *
     * @param lightmap   the frame's lightmap, sampled from the vertex stage
     * @param blockAtlas the game's block atlas, uploaded once for the terrain and
     *                   reused here — the hand samples it
     */
    static EntityLayer create(Logger log, SdlGpuDevice device, SdlGpuShaderCompiler compiler,
                              int colourFormat, int depthFormat, SdlGpuTexture lightmap,
                              SdlGpuTexture blockAtlas) throws Throwable {
        MinecraftShaderCorpus.Corpus corpus = MinecraftShaderCorpus.read(
                MinecraftShaderCorpus.locate());
        EntityLayer layer = new EntityLayer(log, device, colourFormat, depthFormat, lightmap,
                blockAtlas);
        try {
            layer.sampler = device.createSampler(SDL_GPU_FILTER_NEAREST, SDL_GPU_FILTER_NEAREST,
                    SDL_GPU_SAMPLERMIPMAPMODE_NEAREST,
                    SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                    SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                    SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE, false, false);
            layer.overlay = white(device, 16);
            layer.programs.put(EntityCapture.Kind.ENTITY, compile(log, device, compiler, corpus,
                    EntityCapture.Kind.ENTITY, "core/entity"));
            layer.programs.put(EntityCapture.Kind.ITEM, compile(log, device, compiler, corpus,
                    EntityCapture.Kind.ITEM, "core/rendertype_item_entity_translucent_cull"));
            layer.programs.put(EntityCapture.Kind.PARTICLE, compile(log, device, compiler, corpus,
                    EntityCapture.Kind.PARTICLE, "core/particle"));
            layer.programs.put(EntityCapture.Kind.LINES, compile(log, device, compiler, corpus,
                    EntityCapture.Kind.LINES, "core/rendertype_lines"));
        } catch (Throwable t) {
            layer.close();
            throw t;
        }
        return layer;
    }

    private static Program compile(Logger log, SdlGpuDevice device,
                                   SdlGpuShaderCompiler compiler,
                                   MinecraftShaderCorpus.Corpus corpus,
                                   EntityCapture.Kind kind, String pair) throws Throwable {
        MinecraftShaderCorpus.Pair shaders = corpus.pairs().get(pair);
        if (shaders == null) {
            throw new IllegalStateException("no shader pair " + pair + " in the client jar");
        }
        GlslPrep.Prepared prepared = GlslPrep.prepare(shaders.vertex(), shaders.fragment(),
                corpus.includes());
        // NO_CARDINAL_LIGHTING makes `vertexColor = Color` and drops the normal from the
        // shader's inputs; the lighting is baked into the colours on the CPU instead.
        //
        // ALPHA_CUTOUT is vanilla's own define, and `core/entity.fsh` has no other way to drop a
        // transparent texel: the discard is inside `#ifdef ALPHA_CUTOUT`, and every cutout pipeline
        // in `RenderPipelines` - `entity_cutout`, `entity_cutout_no_cull`, `entity_translucent` -
        // passes 0.1 for it. Compiled without it, an entity's transparent texels are drawn with
        // their own RGB, which is black: a spider reads as a black spider and a wind charge in the
        // hand reads as a black one. The item and particle programs do not have this problem
        // because their fragment shaders hard-code `if (color.a < 0.1) discard;`.
        Map<String, String> defines = kind == EntityCapture.Kind.ENTITY
                ? Map.of("NO_CARDINAL_LIGHTING", "1", "ALPHA_CUTOUT", "0.1")
                : Map.of("NO_CARDINAL_LIGHTING", "1");
        SdlGpuShaderCompiler.Compiled vsCompiled = compiler.compileGlsl(pair + ".vsh",
                prepared.vertex(), SdlGpuShaderCompiler.STAGE_VERTEX, "main", defines);
        SdlGpuShaderCompiler.Compiled fsCompiled = compiler.compileGlsl(pair + ".fsh",
                prepared.fragment(), SdlGpuShaderCompiler.STAGE_FRAGMENT, "main", defines);
        SdlGpuShader vs = compiler.createShader(device, vsCompiled,
                vsCompiled.uniformBlocks().size());
        SdlGpuShader fs = null;
        try {
            fs = compiler.createShader(device, fsCompiled, fsCompiled.uniformBlocks().size());
        } catch (Throwable t) {
            vs.close();
            throw t;
        }
        // The discard count is asked of the compiled module, not of the source: `#ifdef
        // ALPHA_CUTOUT` leaves the word in the text either way. `core/rendertype_lines` never
        // discards, so its 0 beside these numbers is the control.
        log.info("Thermite: entity program {} ready — blocks vertex={} fragment={}, samplers "
                        + "vertex={} fragment={}, {} discard(s) for transparent texels",
                pair, vsCompiled.uniformBlocks(), fsCompiled.uniformBlocks(),
                vsCompiled.samplers(), fsCompiled.samplers(),
                dev.thermite.sdl.SpirvBindings.discards(fsCompiled.spirv()));
        return new Program(kind, pair, vs, fs,
                new SdlGpuShaderCompiler.Compiled[] {vsCompiled, fsCompiled});
    }

    /**
     * Builds a program's pipeline for the vertex layout its batches actually use. The
     * layout is Minecraft's own format description, so the pipeline matches the bytes
     * rather than a guessed pitch.
     */
    private Program pipeline(EntityCapture.Kind kind, SdlGpuVertexFormat.Layout layout,
                             boolean blend) throws Throwable {
        return pipeline(kind, layout, blend, false);
    }

    /**
     * As above, with the depth test switched off for the hand.
     *
     * <p>Vanilla draws the held item against a depth buffer it has just cleared to 1.0, so nothing
     * in the world can cover it. This pass cannot clear the depth buffer in the middle of itself,
     * so the hand is drawn last with the depth test off instead: the same pixels for a single held
     * model, and a known difference for a hand that occludes itself.
     */
    private Program pipeline(EntityCapture.Kind kind, SdlGpuVertexFormat.Layout layout,
                             boolean blend, boolean noDepth) throws Throwable {
        Program program = programs.get(kind);
        if (program == null) {
            return null;
        }
        String description = layout.describe() + (blend ? " blended" : " opaque")
                + (noDepth ? " no-depth" : "");
        SdlGpuGraphicsPipeline existing = program.pipelines.get(description);
        if (existing != null) {
            program.pipeline = existing;
            program.pipelineLayout = description;
            return program;
        }
        SdlGpuGraphicsPipeline.VertexInputDescription input;
        try {
            input = layout.toVertexInput(program.compiled[0].reflection().inputs());
        } catch (Throwable t) {
            // A vertex format this program cannot be given is one batch, not the frame:
            // the batch is skipped and named. The failure that made this necessary was a
            // batch whose layout carries Minecraft's 3-byte normal while the compiled
            // program still asked for `Normal` — the entity program is compiled without
            // cardinal lighting precisely so that input disappears, so either a program
            // here needs a different define or a format needs a different layout.
            if (skippedFormats.add(program.name + " " + description + " "
                    + program.compiled[0].reflection().inputs())) {
                log.warn("Thermite: entity program {} cannot be given {} — {} ({})",
                        program.name, description, t.getMessage(),
                        program.compiled[0].reflection().inputs());
            }
            return null;
        }
        // The entity program is a cutout: opaque for the depth buffer, no blending, and the
        // fragment shader discards alpha below 0.1 through `ALPHA_CUTOUT` (see compile). The
        // item program is translucent in vanilla and its shader hard-codes the same discard.
        // Every batch here is triangles, the lines included. A gizmo line is four vertices - the
        // two ends, each duplicated for the two sides of the line - and its mesh carries the quad
        // index pattern: the run that measured it reads 1856 vertices with 2784 indices, and
        // 1856 / 4 * 6 is 2784. `rendertype_lines` turns each vertex into a screen-space offset
        // with `gl_VertexID % 2`, which is what makes the quad 1-2 px wide. Drawn as a LINELIST
        // instead - with or without those indices - the pairs land between vertices that never
        // formed a line, which is the web of lines that F3+B has been drawing.
        int topology = SDL_GPU_PRIMITIVETYPE_TRIANGLELIST;
        // Whether a batch blends is a property of its render type, not of its program: the
        // item and particle programs are always translucent, the entity program is opaque for
        // `entity_solid` and `entity_cutout_no_cull` and translucent for `entity_translucent`,
        // which is the player, the sheep's wool and the horse's markings.
        boolean translucent = blend || kind == EntityCapture.Kind.ITEM
                || kind == EntityCapture.Kind.PARTICLE;
        boolean depthTest = !noDepth && !(kind == EntityCapture.Kind.PARTICLE && !PARTICLE_DEPTH);
        long started = System.nanoTime();
        SdlGpuGraphicsPipeline created = device.createGraphicsPipeline(topology,
                colourFormat, depthFormat, input,
                program.vs, program.fs, SDL_GPU_CULLMODE_NONE,
                /* blend= */ translucent, /* depthWrite= */ !translucent, depthTest);
        long tookMillis = (System.nanoTime() - started) / 1_000_000L;
        if (tookMillis >= 4) {
            log.warn("Thermite: entity pipeline {} built in {} ms mid-frame", program.name,
                    tookMillis);
        } else {
            log.info("Thermite: entity pipeline {} built in {} ms", program.name, tookMillis);
        }
        program.pipelines.put(description, created);
        program.pipeline = created;
        program.pipelineLayout = description;
        return program;
    }

    /**
     * Whether a batch blends. The render type's name is the game's own answer — the entity
     * program serves `entity_solid`, `entity_cutout_no_cull` and `entity_translucent`, and
     * only the last one is blended in vanilla.
     */
    /**
     * How many times a frame's entities were taken and drawn since the last progress line.
     *
     * <p>One and one is right. Two of each per presented frame would double the batches in
     * the budget, halve the frame rate, and put a second copy of every quad a little away
     * from the first - which is what "two suns about 30% apart" describes.
     */
    String callCounts() {
        String text = beginCalls + " takes, " + drawCalls + " draws";
        beginCalls = 0;
        drawCalls = 0;
        return text;
    }

    private static final java.util.Set<String> PARTICLE_CLIP_LOG = new java.util.HashSet<>();

    /** The distinct atlases this frame's particle batches sample. */
    private List<Identifier> particleTextures() {
        java.util.LinkedHashMap<Identifier, Boolean> found = new java.util.LinkedHashMap<>();
        for (EntityCapture.Batch batch : frameBatches) {
            if (batch.kind() == EntityCapture.Kind.PARTICLE && batch.texture() != null
                    && batch.vertexCount() > 0) {
                found.put(batch.texture(), Boolean.TRUE);
            }
        }
        return new ArrayList<>(found.keySet());
    }

    /** The batches that are not particles. */
    private static List<EntityCapture.Batch> withoutParticles(List<EntityCapture.Batch> all) {
        List<EntityCapture.Batch> rest = new ArrayList<>(all.size());
        for (EntityCapture.Batch batch : all) {
            if (batch.kind() != EntityCapture.Kind.PARTICLE) {
                rest.add(batch);
            }
        }
        return rest;
    }

    /** Draws only the particle batches, baked with {@code matrix}, into one half of the viewport. */
    private void drawParticlesWith(SdlGpuRenderPass pass, FrameState.Frame frame,
                                   BlockAtlas.Snapshot atlas, float[] matrix, int half,
                                   Identifier onlyTexture) throws Throwable {
        List<EntityCapture.Batch> particles = new ArrayList<>();
        int vertexBytes = 0;
        for (EntityCapture.Batch batch : frameBatches) {
            if (batch.kind() != EntityCapture.Kind.PARTICLE || batch.vertexCount() <= 0) {
                continue;
            }
            if (onlyTexture != null && !onlyTexture.equals(batch.texture())) {
                continue;
            }
            particles.add(batch);
            vertexBytes += batch.vertices().length;
        }
        if (particles.isEmpty()) {
            return;
        }
        byte[] data = new byte[vertexBytes];
        int vertices = 0;
        int offset = 0;
        for (EntityCapture.Batch batch : particles) {
            System.arraycopy(batch.vertices(), 0, data, offset, batch.vertices().length);
            bake(data, offset, batch.vertexCount(), matrix, batch.layout());
            if (FORCE_PARTICLE_LIGHT) {
                forceFullLight(data, offset, batch);
            }
            offset += batch.vertices().length;
            vertices += batch.vertexCount();
        }
        // A duplicate is a batch whose first vertex matches another batch's: same geometry, drawn
        // twice, once with each transform. Counting them is how "two particles for every one" is
        // told apart from "one particle drawn in two places".
        int duplicates = 0;
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (EntityCapture.Batch batch : particles) {
            String key = rawPosition(batch.vertices(), 0, batch) + " " + batch.vertexCount();
            if (!seen.add(key)) {
                duplicates++;
            }
        }
        if (PARTICLE_COUNT_LOG.add(String.valueOf(onlyTexture))) {
            EntityCapture.Batch firstParticle = particles.get(0);
            log.info("Thermite: particle draw — {} batch(es) for atlas {}, {} vertices, {} with the "
                            + "same first vertex as another; first batch pitch {} starts at {} "
                            + "(the burst should be at {})",
                    particles.size(), onlyTexture, vertices, duplicates,
                    firstParticle.layout().pitch(), rawPosition(firstParticle.vertices(), 0, firstParticle),
                    expectedBurst(frame));
        }
        if (PARTICLE_CLIP_LOG.add(String.valueOf(onlyTexture))) {
            // Clip coordinates of the first vertex, so the depth the rasteriser sees is a number:
            // z/w near 1 means the quad is against the near plane and will cover whatever is
            // drawn under it, which is "particles obscure blocks".
            float[] p = frame.projection();
            java.nio.FloatBuffer f = ByteBuffer.wrap(data, 0, 12)
                    .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
            float x = f.get(0), y = f.get(1), z = f.get(2);
            float cx = p[0] * x + p[4] * y + p[8] * z + p[12];
            float cy = p[1] * x + p[5] * y + p[9] * z + p[13];
            float cz = p[2] * x + p[6] * y + p[10] * z + p[14];
            float cw = p[3] * x + p[7] * y + p[11] * z + p[15];
            log.info("Thermite: particle clip {} — {}", onlyTexture, String.format(
                    "camera-space (%.3f, %.3f, %.3f) w %.3f ndc (%.3f, %.3f, %.3f) "
                            + "screen (%.0f, %.0f) of %dx%d",
                    x, y, z, cw, cx / cw, cy / cw, cz / cw,
                    (cx / cw * 0.5f + 0.5f) * frame.windowWidth(),
                    (1f - (cy / cw * 0.5f + 0.5f)) * frame.windowHeight(),
                    frame.windowWidth(), frame.windowHeight()));
        }
        SdlGpuBuffer vertexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_VERTEX, data.length);
        SdlGpuBuffer indexBuffer = null;
        try {
            SdlGpuUpload.bytes(device, vertexBuffer, data, "particle comparison vertices");
            short[] indices = dev.thermite.sdl.SdlGpuQuadIndex.expand(vertices);
            indexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_INDEX,
                    indices.length * Short.BYTES);
            SdlGpuUpload.shorts(device, indexBuffer, indices, "particle comparison indices");
            Program program = pipeline(EntityCapture.Kind.PARTICLE, ParticleCapture.LAYOUT, true);
            if (program == null) {
                return;
            }
            WholeViewScene.pushUniforms(pass.commandBuffer(), program.compiled, atlas, frame,
                    WholeViewScene.IDENTITY);
            pass.bindGraphicsPipeline(program.pipeline.handle());
            bindVertexSamplers(pass, program);
            float width = frame.windowWidth();
            float height = frame.windowHeight();
            if (half < 0) {
                pass.setViewport(0f, 0f, width, height, 0f, 1f);
            } else {
                pass.setViewport(half == 0 ? width * 0.5f : 0f, 0f, width * 0.5f, height, 0f, 1f);
            }
            Identifier wanted = onlyTexture != null ? onlyTexture
                    : Identifier.withDefaultNamespace("textures/atlas/particles.png");
            SdlGpuTexture texture = texture(wanted);
            if (texture != null) {
                pass.bindFragmentSamplers(0, texture, sampler);
            }
            pass.bindVertexBuffers(0, vertexBuffer);
            pass.bindIndexBuffer(indexBuffer, 0, SDL_GPU_INDEXELEMENTSIZE_16BIT);
            pass.drawIndexedPrimitives(indices.length, 1, 0, 0, 0);
            if (half >= 0) {
                pass.setViewport(0f, 0f, width, height, 0f, 1f);
            }
        } finally {
            vertexBuffer.close();
            if (indexBuffer != null) {
                indexBuffer.close();
            }
        }
    }

    private static boolean blends(EntityCapture.Batch batch) {
        return batch.renderType().contains("translucent");
    }

    /**
     * Takes this frame's batches. Called once per frame, before either of the frame's
     * passes, so the swapchain pass and the reference pass draw the same entities —
     * the reference frame is what the check measures.
     */
    /**
     * The frame's vertex and index data, held across frames and reused.
     *
     * <p>A frame of entities used to allocate a byte array and a short array per chunk, create
     * two GPU buffers, submit two command buffers to fill them, and release both. The draw that
     * follows is twenty-four vertices; the cost was all in the setup, and it was 0.3-0.4 ms of a
     * 1.6-1.9 ms frame. The arrays are scratch now, and the GPU buffers are one arena each,
     * bound at the offset this chunk was staged at - the same bytes, one copy per frame, and no
     * buffer created or released in the steady state.
     */
    private byte[] scratchVertices = new byte[0];
    private short[] scratchIndices = new short[0];
    private SdlGpuBuffer vertexArena;
    private SdlGpuBuffer indexArena;
    private int vertexArenaBytes;
    private int indexArenaBytes;
    /**
     * Arenas that grew out of use, released once the frame that last drew from them has been
     * submitted.
     *
     * <p>Releasing one the moment it is replaced is a use-after-free: a chunk of the current
     * frame has already queued its copy against the old buffer, and nothing has been submitted
     * that refers to it, so SDL frees it at once and the copy writes into freed memory. The
     * first run of the arena hit exactly that, inside `METAL_UploadToBuffer`.
     */
    private final java.util.List<SdlGpuBuffer> retiring = new java.util.ArrayList<>();
    /** Where this frame's staging has got to in each arena; reset at the start of the frame. */
    private int vertexUsed;
    private int indexUsed;
    /** Set from the window: whether this frame queues its copies into the frame's batch. */
    private SdlGpuFrameUploads uploads;

    /** The frame's batch, so {@link #draw} stages copies instead of submitting its own. */
    void uploads(SdlGpuFrameUploads batch) {
        this.uploads = batch;
    }

    void beginFrame() {
        beginCalls++;
        frames++;
        for (SdlGpuBuffer old : retiring) {
            old.close();
        }
        retiring.clear();
        vertexUsed = 0;
        indexUsed = 0;
        frameBatches = EntityCapture.take();
        lastCaptured = frameBatches.size();
        int queued = EntityCapture.handPendingSize();
        handBatches = EntityCapture.takeHand();
        handInFrame = handBatches.size();
        // Every hand batch the game created, against what this frame was handed, and what is
        // still waiting when the frame asks. The run that read "hand 2655 calls / 0 in frame"
        // had hand batches created throughout, so one of these three numbers is the one that
        // does not add up and this line is how it will say which.
        if (frames < 40 || frames % 120 == 0) {
            log.info("Thermite: hand queue — takeHand gave {} (queued {} at the take, {} taken "
                            + "from the hand queue so far), frame {}",
                    handInFrame, queued, dev.thermite.HandCapture.handBatches(), frames);
        }
    }

    /**
     * Draws this frame's entity batches. Called inside the frame's render pass, after
     * the terrain layers: entities are part of the world and are depth tested against
     * it, unlike the marker and the sky.
     */
    /** True while {@link #drawHand} is drawing: see {@link #pipeline} for the depth state. */
    private boolean handPass;
    /** Render types whose hand batch has been dumped, so the arm and the item both report. */
    private static final java.util.Set<String> HAND_CANDIDATE_LOGGED =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    private static final java.util.Set<String> HAND_DUMPED =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());
    private int frames;
    private int handInFrame;
    private List<EntityCapture.Batch> handBatches = List.of();
    /** Hand batches in the frame being drawn, for the progress line. */
    int handInFrame() {
        return handInFrame;
    }

    private static List<EntityCapture.Batch> onlyHand(List<EntityCapture.Batch> batches) {
        List<EntityCapture.Batch> out = new ArrayList<>();
        for (EntityCapture.Batch batch : batches) {
            if (batch.hand()) {
                out.add(batch);
            }
        }
        return out;
    }

    private static List<EntityCapture.Batch> withoutHand(List<EntityCapture.Batch> batches) {
        List<EntityCapture.Batch> out = new ArrayList<>();
        for (EntityCapture.Batch batch : batches) {
            if (!batch.hand()) {
                out.add(batch);
            }
        }
        return out;
    }

    /**
     * Draws the held item and the arm, after everything else in the frame.
     *
     * <p>The hand is captured through the same funnel as the world's entities, so it has to be
     * drawn apart from them: vanilla draws it after the whole level - clouds, weather and
     * particles included - and against a cleared depth buffer. Drawing it with the entities is
     * what let the terrain cover it.
     */
    void drawHand(SdlGpuRenderPass pass, FrameState.Frame frame, BlockAtlas.Snapshot atlas)
            throws Throwable {
        handPass = true;
        try {
            draw(pass, frame, atlas);
        } finally {
            handPass = false;
        }
    }

    void draw(SdlGpuRenderPass pass, FrameState.Frame frame, BlockAtlas.Snapshot atlas)
            throws Throwable {
        if (!handPass) {
            drawCalls++;
        }
        // The hand is drawn by the same code, in a pass of its own, from its own queue: vanilla
        // draws the hand after everything else, against a depth buffer of its own.
        List<EntityCapture.Batch> batches = handPass ? handBatches : withoutParticles(frameBatches);
        batches = handPass ? batches : withoutHand(batches);
        if (batches.isEmpty()) {
            if (handPass) {
                return;
            }
            for (Identifier particleAtlas : particleTextures()) {
                float[] onlyMatrix = particleAtlas.getPath().contains("blocks")
                        ? WholeViewScene.IDENTITY : particleTranspose(frame);
                drawParticlesWith(pass, frame, atlas, onlyMatrix, -1, particleAtlas);
            }
            lastBatches = 0;
            return;
        }
        if (PARTICLE_SBS) {
            // The experiment that should have come first: the same particle quads drawn twice in
            // one frame, identity on the left and the transposed rotation on the right. One image
            // says which transform agrees with the world, with no second run.
            drawParticlesWith(pass, frame, atlas, WholeViewScene.IDENTITY, 0, null);
            drawParticlesWith(pass, frame, atlas, particleTranspose(frame), 1, null);
            return;
        }
        // One frame is not one buffer. A 16-bit index addresses 65536 vertices, and a frame
        // with enough entities in view needs more than that: the run that measured this read
        // "particle batch of 556 vertices dropped - 65504 of 65536 vertices already spent"
        // five times, and every particle in the frame went with it. Batches are packed into
        // as many chunks as the budget needs, in capture order, and each chunk is uploaded
        // and drawn with the same per-batch state - so a chunk boundary costs a buffer bind,
        // not a state flush.
        if (handPass && batches.get(0) != null
                && HAND_DUMPED.add(batches.get(0).renderType())) {
            EntityCapture.Batch first = batches.get(0);
            java.nio.FloatBuffer f = java.nio.ByteBuffer.wrap(first.vertices(), 0,
                    Math.min(36, first.vertices().length)).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .asFloatBuffer();
            StringBuilder values = new StringBuilder();
            for (int i = 0; i < f.limit(); i++) {
                values.append(i > 0 ? " " : "").append(String.format("%.3f", f.get(i)));
            }
            log.info("Thermite: hand batch — {} vertices of {}, layout {}, pose {}, first vertex "
                            + "[{}]", first.vertexCount(), first.renderType(), first.layout(),
                    java.util.Arrays.toString(first.modelView()), values);
            // Where the first vertex lands, as the GPU will compute it: the z flipped, the pose
            // multiplied in, then the frame's projection. A vertex that is on screen has |x| and
            // |y| inside 1 and z inside the depth range; a hand that is drawn and invisible is a
            // vertex that is not.
            float rawX = f.get(0);
            float rawY = f.get(1);
            float rawZ = -f.get(2);
            float[] pose = first.modelView() != null ? first.modelView()
                    : WholeViewScene.IDENTITY;
            float px = pose[0] * rawX + pose[4] * rawY + pose[8] * rawZ + pose[12];
            float py = pose[1] * rawX + pose[5] * rawY + pose[9] * rawZ + pose[13];
            float pz = pose[2] * rawX + pose[6] * rawY + pose[10] * rawZ + pose[14];
            float[] identity = WholeViewScene.IDENTITY;
            float ix = identity[0] * rawX + identity[4] * rawY + identity[8] * rawZ + identity[12];
            float iy = identity[1] * rawX + identity[5] * rawY + identity[9] * rawZ + identity[13];
            float iz = identity[2] * rawX + identity[6] * rawY + identity[10] * rawZ + identity[14];
            float[] p = frame.projection();
            // Where the first vertex lands under each candidate transform, as the GPU would
            // compute it. Four candidates, one line: the batch's own model view, with the submit
            // pose multiplied in, the pose alone, and the identity. "Drawn but invisible" and
            // "drawn in the wrong place" are both decided by which of these lands inside |x|,|y|
            // < 1 with a positive w.
            float[] own = first.modelView() != null ? first.modelView() : WholeViewScene.IDENTITY;
            float[] submitPose = dev.thermite.HandCapture.itemPose();
            float[] withPose = dev.thermite.HandCapture.itemModelView(own);
            float[] projection = frame.projection();
            // Every candidate transform, scored on every vertex of the batch rather than on the
            // first one: what fraction of them end up inside the frustum, and where the batch's
            // centre lands. "Drawn but invisible" is a fraction of zero with a positive w;
            // "drawn in the wrong place" is a positive fraction with the centre outside.
            float[] poseForScore = dev.thermite.HandCapture.itemPose();
            float[] projectionForScore = frame.projection();
            String[] names = {"model view", "its transpose", "frame view", "identity",
                    "model view * pose"};
            float[][] candidates = {own, transpose3(own), frame.view(), WholeViewScene.IDENTITY,
                    dev.thermite.HandCapture.itemModelView(own)};
            for (int c = 0; c < candidates.length; c++) {
                log.info("Thermite: hand candidate — {} {}: {}", first.renderType(), names[c],
                        score(first, candidates[c], projectionForScore));
            }
            if (HAND_CANDIDATE_LOGGED.add(first.renderType())) {
                log.info("Thermite: hand batch — {} of {}, {} vertices, pose {}",
                        first.renderType(), first.kind(), first.vertexCount(),
                        java.util.Arrays.toString(poseForScore));
            }
        }
        int drawn = 0;
        int noTexture = 0;
        int totalVertices = 0;
        Program bound = null;
        // The hand is drawn in a pose of its own - translated, scaled, bobbing - and that pose is
        // the ModelViewMat its batch was captured under. The world's batches are already
        // camera-relative and take the identity, which is why one matrix for every batch used to
        // be right and the hand came out at the origin at the wrong size.
        float[] boundModelView = null;
        // The pipeline, not the program, is what has to be rebound: the same program serves
        // an opaque batch and a blended one.
        java.lang.foreign.MemorySegment boundPipeline = null;
        int cursor = 0;
        while (cursor < batches.size()) {
        List<Packed> packed = new ArrayList<>(batches.size());
        int vertexBytes = 0;
        int indexCount = 0;
        int vertices = 0;
        int i = cursor;
        for (; i < batches.size(); i++) {
            EntityCapture.Batch batch = batches.get(i);
            if (batch.vertexCount() <= 0) {
                skipped++;
                continue;
            }
            if (vertices + batch.vertexCount() > MAX_VERTICES) {
                if (vertices > 0) {
                    break;   // this batch starts the next chunk
                }
                // One batch larger than the budget cannot be chunked here; it is named
                // rather than dropped in silence.
                skipped++;
                if (batch.kind() == EntityCapture.Kind.PARTICLE
                        && PACKED_LOGGED.add("budget " + batch.vertexCount())) {
                    log.warn("Thermite: particle batch of {} vertices dropped - larger than"
                            + " the {}-vertex index budget", batch.vertexCount(), MAX_VERTICES);
                }
                continue;
            }
            // Gizmo lines are quads like everything else: four vertices and six indices per line,
            // and the mesh supplies them. A batch that somehow arrives without indices gets the
            // quad pattern generated, never "one index per vertex" - that is the LINELIST reading
            // that drew the web.
            int count = batch.indexCount() > 0 ? batch.indexCount()
                    : (batch.vertexCount() / 4) * 6;
            packed.add(new Packed(batch, vertices, vertexBytes, indexCount, count));
            vertexBytes += batch.vertices().length;
            indexCount += count;
            vertices += batch.vertexCount();
        }
        cursor = i;
        if (packed.isEmpty()) {
            continue;   // nothing left that fits in a chunk
        }

        byte[] vertexData = scratch(vertexBytes);
        short[] indexData = scratchIndices(indexCount);
        int vertexOffset = 0;
        int indexOffset = 0;
        for (Packed entry : packed) {
            EntityCapture.Batch batch = entry.batch();
            System.arraycopy(batch.vertices(), 0, vertexData, vertexOffset, batch.vertices().length);
            // No axis flip for the hand. It had one because a run showed the arm's first vertex at
            // z = +0.124 and the projection rejects that as behind the camera - but that vertex
            // was in a space the draw never uses. Scoring every candidate on every vertex of both
            // batches says what the space is: with the frame's own view matrix the arm has 100% of
            // its vertices inside the frustum (centre 0.17, -0.54) and the held item 83% (centre
            // 0.71, -0.59); with the captured model view, its transpose, the identity or the
            // submit pose multiplied in, both are 0%. A flip would move them back out again.
            if (batch.kind() == EntityCapture.Kind.PARTICLE
                    && PACKED_LOGGED.add("packed " + batch.renderType())) {
                // The three places one vertex exists: the batch the capture built, the packed
                // frame buffer after the copy, and (logged separately) the baked output. If
                // they disagree, the copy is what moved it, and the bytes say by how much.
                log.info("Thermite: particle packing check — batch {}, packed {}, pitch {}",
                        hex(batch.vertices(), 0, Math.min(32, batch.vertices().length)),
                        hex(vertexData, vertexOffset, Math.min(32, batch.vertices().length)),
                        batch.layout().pitch());
            }
            // A batch that carries its own matrix is baked with it. A particle layer carries
            // none: the game writes its quads through a pose that is already camera-relative,
            // so the transform that takes them into view space is the identity, not the
            // frame's view matrix. Baking the world matrix on top of vertices that already
            // had it applied is what threw the quads off screen while the box arithmetic -
            // which reads the baked positions - reported boxes four orders of magnitude too
            // wide.
            // Particles are baked in the frame they were harvested in, not this one: the
            // harvest pass and the world pass do not share a matrix, and applying either one
            // alone leaves the quads correctly shaped in the wrong place - which is the
            // difference between them being visible at 8 degrees of pitch and at 23.
            if (batch.kind() == EntityCapture.Kind.PARTICLE && RAW_LOGGED.add("raw")) {
                // The raw first position, before any matrix, next to what this frame's own view
                // matrix says the burst's spawn point should be in camera space. If the two
                // agree, the vertices are this frame's camera space and the identity is the
                // whole transform; if they disagree, the batch is from another frame and no
                // matrix applied at draw time can fix it.
                log.info("Thermite: particle raw {} vs expected {} (view matrix applied to the "
                                + "burst's spawn point)",
                        rawPosition(vertexData, vertexOffset, batch),
                        expectedBurst(frame));
            }
            // The hand is drawn with the model view the game set for it. That matrix is recorded
            // as the batch's own - `ModelViewMat` while the hand was being submitted, and the same
            // one at the draw - and it is what vanilla multiplies the submitted model by. Two
            // attempts at "explaining" it failed: the identity left the arm pointing where the
            // camera pointed (a third of a turn off), and its transpose put the arm out of the
            // frame entirely. The z question above is separate and still applies.
            // The hand is drawn with the frame's view matrix, like the world: the same score says
            // the captured model view is a different matrix again for the arm (0% on screen) and
            // numerically the frame's for the item.
            float[] matrix = batch.kind() == EntityCapture.Kind.PARTICLE
                    ? particleMatrix(batch, frame)
                    : batch.hand() ? frame.view()
                            : batch.modelView() != null ? batch.modelView() : frame.view();
            bake(vertexData, vertexOffset, batch.vertexCount(), matrix, batch.layout());
            if (batch.kind() == EntityCapture.Kind.PARTICLE && FORCE_PARTICLE_LIGHT) {
                forceFullLight(vertexData, vertexOffset, batch);
            }
            int base = entry.vertexBase();
            if (batch.indices() != null) {
                if (batch.indices32()) {
                    java.nio.IntBuffer source = ByteBuffer.wrap(batch.indices())
                            .order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
                    for (int k = 0; k < entry.count(); k++) {
                        indexData[indexOffset + k] = (short) (source.get(k) + base);
                    }
                } else {
                    java.nio.ShortBuffer source = ByteBuffer.wrap(batch.indices())
                            .order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
                    for (int k = 0; k < entry.count(); k++) {
                        indexData[indexOffset + k] = (short) ((source.get(k) & 0xFFFF) + base);
                    }
                }
            } else {
                // Vanilla leaves the index buffer null for quad batches and lets the
                // uploader generate them: (0,1,2, 2,3,0) per quad.
                for (int quad = 0; quad < entry.count() / 6; quad++) {
                    int v = base + quad * 4;
                    int target = indexOffset + quad * 6;
                    indexData[target] = (short) v;
                    indexData[target + 1] = (short) (v + 1);
                    indexData[target + 2] = (short) (v + 2);
                    indexData[target + 3] = (short) (v + 2);
                    indexData[target + 4] = (short) (v + 3);
                    indexData[target + 5] = (short) v;
                }
            }
            vertexOffset += batch.vertices().length;
            indexOffset += entry.count();
        }

        int indexBytes = indexData.length * Short.BYTES;
        SdlGpuBuffer vertexBuffer;
        SdlGpuBuffer indexBuffer;
        int vertexBase = 0;
        int indexBase = 0;
        boolean created = false;
        if (uploads == null) {
            // The photographed frame: one recording, so one submission of its own is cheaper
            // than a second set of arena buffers to keep it apart from the window's.
            vertexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_VERTEX, vertexBytes);
            indexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_INDEX, indexBytes);
            SdlGpuUpload.bytes(device, vertexBuffer, 0, vertexData, 0, vertexBytes,
                    "entity vertices");
            SdlGpuUpload.shorts(device, indexBuffer,
                    java.util.Arrays.copyOf(indexData, indexCount), "entity indices");
            created = true;
        } else {
            vertexBuffer = vertexArena(vertexUsed + vertexBytes);
            indexBuffer = indexArena(indexUsed + indexBytes);
            vertexBase = vertexUsed;
            indexBase = indexUsed;
            uploads.buffer(vertexBuffer, vertexBase, vertexData, 0, vertexBytes, "entity vertices");
            // The scratch array is longer than this chunk's indices: it is grown to the largest
            // chunk seen and reused. Copying its length wrote past the arena's region and took
            // the process down inside METAL_UploadToBuffer; the length is the chunk's.
            uploads.shorts(indexBuffer, indexBase, indexData, indexCount, "entity indices");
            vertexUsed += vertexBytes;
            indexUsed += indexBytes;
        }
        try {
            reportBoxes(frame, vertexData, packed);
            pass.bindVertexBuffers(0, vertexBuffer, vertexBase);
            pass.bindIndexBuffer(indexBuffer, indexBase, SDL_GPU_INDEXELEMENTSIZE_16BIT);

            for (Packed entry : packed) {
                boolean textured = entry.batch().texture() != null;
                SdlGpuTexture texture = textured ? texture(entry.batch().texture()) : null;
                if (textured && texture == null) {
                    noTexture++;
                    continue;
                }
                Program program = pipeline(entry.batch().kind(), entry.batch().layout(),
                        blends(entry.batch()), handPass);
                if (program == null) {
                    continue;
                }
                // The hand's batch carries its own pose, but pushing it put the hand out of the
                // frame entirely, while the identity at least drew it - in the wrong place and
                // size. Which space the hand's vertices are in is the open question, so this
                // stays at the identity until the dump in the next paragraph answers it.
                float[] modelView = WholeViewScene.IDENTITY;
                if (program != bound || modelView != boundModelView) {
                    // A push is state for the draws after it, so a program change needs
                    // its own blocks pushed again.
                    WholeViewScene.pushUniforms(pass.commandBuffer(), program.compiled, atlas,
                            frame, modelView);
                    bound = program;
                    boundModelView = modelView;
                }
                if (!program.pipeline.handle().equals(boundPipeline)) {
                    pass.bindGraphicsPipeline(program.pipeline.handle());
                    bindVertexSamplers(pass, program);
                    boundPipeline = program.pipeline.handle();
                }
                if (texture != null) {
                    pass.bindFragmentSamplers(0, texture, sampler);
                }
                pass.drawIndexedPrimitives(entry.count(), 1, entry.firstIndex(), 0, 0);
                drawn++;
            }
        } finally {
            if (created) {
                vertexBuffer.close();
                indexBuffer.close();
            }
        }
        totalVertices += vertices;
        }   // one chunk per iteration
        if (handPass) {
            // The hand pass draws the hand and nothing else. It used to fall through to the
            // particle loop below, so every particle was drawn twice - once by the world pass and
            // once here, with the hand's uniforms - which looked like a second copy of each
            // particle moving against the camera. It stayed hidden while the hand had no batches,
            // because the pass returned early.
            lastBatches = drawn;
            lastSkippedTexture = noTexture;
            lastVertices = totalVertices;
            return;
        }
        // Particles last, in the order vanilla draws them: terrain, entities, then particles.
        // Drawing them before the entities is why a particle never hid a cow and always covered
        // the ground.
        // Particles are drawn in a pass of their own, with indices generated from their own
        // vertex count. The side-by-side comparison showed those quads drawing correctly - the
        // same texture, pipeline and uniforms - while the shared packed path drew none of them,
        // so the fault is in the packing (the per-batch index base), not in the transform.
        // One draw per atlas: the particle layers do not share a texture. Flames sample
        // `particles.png`; block-break and dust sample `blocks.png` at block coordinates, and a
        // pass that binds one atlas for all of them paints those quads from the wrong image,
        // which is why broken dirt came out grey.
        // Every layer takes the same transform. The block atlas used to get the identity on the
        // strength of its first vertex sitting on the camera plane - but both kinds are captured
        // through the same route, in the camera frame of the moment they were built (pitch 28,
        // three blocks in front of the eye: the block batch's first vertex reads (-2.760, 0.643,
        // -2.025)), so both need that frame undone and the current one applied. With the identity
        // the block quads behaved like a decal on the window and swung the wrong way as the
        // camera turned, which is exactly the difference between the flames and the broken dirt.
        float[] matrix = particleTranspose(frame);
        for (Identifier particleAtlas : particleTextures()) {
            drawParticlesWith(pass, frame, atlas, matrix, -1, particleAtlas);
        }

        lastBatches = drawn;
        lastSkippedTexture = noTexture;
        lastVertices = totalVertices;
        if (drawn > 0) {
            drawnFrames++;
        }
    }

    /**
     * One batch's place in the frame's buffers.
     *
     * <p>{@code vertexBase} counts vertices and {@code byteBase} counts bytes: the batches in
     * one frame do not share a pitch (an entity is 36 bytes, a particle 28), so a byte offset
     * cannot be recovered by multiplying a vertex count - which is what the box diagnostic
     * did, and why it reported NaN for a batch whose bytes were provably identical at every
     * step.
     */
    private record Packed(EntityCapture.Batch batch, int vertexBase, int byteBase, int firstIndex,
                          int count) {}

    /**
     * Light every particle as if it were in full sky and block light - a stopgap, on by default.
     *
     * <p>With the game's own light coordinates the particles are drawn and invisible: the
     * vertex shader multiplies the colour by {@code texelFetch(Sampler2, UV2 / 16, 0)}, and
     * whatever that fetch returns here is black. Forcing the coordinates to the bright corner
     * of the lightmap puts the flames on screen exactly where vanilla has them (measured: the
     * same flame burst, same frame, same place), which is what named the multiplier.
     *
     * <p>What is *not* established is why: the same lightmap and the same coordinates light the
     * HUD's text correctly in the GUI pass, so this is either the entity pass's sampler binding
     * or the lightmap texture the entity layer holds. Forcing the light makes particles work
     * today at the cost of not darkening at night; {@code -Dthermite.particleLight=false}
     * reproduces the invisible version for whoever picks the question up.
     *
     * <p>The particle vertex shader multiplies the colour by
     * {@code texelFetch(Sampler2, UV2 / 16, 0)}. If the lightmap lookup is what is turning a
     * correctly placed, opaque, textured quad into nothing, forcing the UV2 coordinates shows
     * it - and shows it without touching the pipeline, the texture or the geometry.
     */
    private static final boolean FORCE_PARTICLE_LIGHT =
            Boolean.parseBoolean(System.getProperty("thermite.particleLight", "true"));

    /**
     * Whether a particle quad is already in view space when it is captured.
     *
     * <p>Its box reading {@code [-493, -122358, 37661, 920]} - a screen a hundred times too
     * tall - is one measurement that a transform has been applied twice. This flag draws
     * the same quads with the identity instead, so "the quads are in the wrong place" and
     * "the quads are not drawn at all" can be told apart by looking at one frame.
     */
    /**
     * Whether particle quads are depth tested against the world.
     *
     * <p>They should be: a flame inside a block is hidden by that block. This exists because
     * "they vanish when I look below the horizon" has two readings - the depth test doing its
     * job, or the depth of a rotated quad being wrong - and turning the test off tells them
     * apart in one frame. Nothing in the sky writes depth: the fill, the disc and the discs are
     * all created with depthWrite and depthTest false.
     */
    private static final boolean PARTICLE_DEPTH =
            Boolean.parseBoolean(System.getProperty("thermite.particleDepth", "true"));

    /**
     * The frame the particle capture writes in, mapped to this projection's frame.
     *
     * <p>A burst spawned three blocks in front of the eye comes out of the capture at
     * {@code (1.83, 0.68, 1.63)} - z positive - while this projection looks down negative z.
     * The capture's frame has its forward axis the other way round, so every quad was drawn
     * behind the camera: visible only when the view was turned away from it, gone as the
     * camera pitched, and edge-on (facing 0.002) for the same reason. One z flip is the whole
     * correction, and culling is off for particles, so the mirror costs no faces.
     */
    private static final float[] PARTICLE_TO_VIEW = {
            -1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, -1f, 0f,
            0f, 0f, 0f, 1f};

    /** The scaffold for "is it UV0 or is it the geometry": one texel of an opaque texture. */
    /** Side-by-side comparison: identity on the left half of the viewport, transpose on the right. */
    private static final boolean PARTICLE_SBS =
            Boolean.parseBoolean(System.getProperty("thermite.particleSideBySide", "false"));

    private static final boolean PARTICLE_SOLID =
            Boolean.parseBoolean(System.getProperty("thermite.particleSolid", "false"));

    private static final boolean PARTICLE_VIEW_SPACE =
            Boolean.parseBoolean(System.getProperty("thermite.particleViewSpace", "true"));

    private static final java.util.Set<String> PACKED_LOGGED = new java.util.HashSet<>();

    /** Particle atlases whose batch count has been reported. */
    private static final java.util.Set<String> PARTICLE_COUNT_LOG = new java.util.HashSet<>();

    /** Hand orientation decisions already reported, so each render type says its piece once. */
    private static final java.util.Set<String> HAND_ORIENTED =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    /** Writes {@code UV2 = (240, 240)} into every vertex of a particle batch. */
    private static void forceFullLight(byte[] vertexData, int offset, EntityCapture.Batch batch) {
        int pitch = batch.layout().pitch();
        for (int v = 0; v < batch.vertexCount(); v++) {
            int at = offset + v * pitch + 24;
            vertexData[at] = (byte) 240;
            vertexData[at + 1] = 0;
            vertexData[at + 2] = (byte) 240;
            vertexData[at + 3] = 0;
        }
    }

    /** The first {@code length} bytes of {@code data} as hex, so a shift is visible. */
    /**
     * Negates every vertex's z - the third float of the {@code Position} element.
     *
     * <p>The hand's vertices are camera-relative like the world's, but its z runs the other way
     * round: the dump reads the first vertex of the arm as {@code (-0.627, -1.523, 0.124)}, and a
     * z of +0.124 in this projection puts the vertex behind the near plane, which is why the arm
     * was drawn as black polygons at the frame's edges, half clipped. The particle capture needed
     * the same flip for the same reason.
     */

    /** A vertex through a column-major matrix and the frame's projection, as NDC. */
    private static String ndcOf(float x, float y, float z, float[] m, float[] projection) {
        float px = m[0] * x + m[4] * y + m[8] * z + m[12];
        float py = m[1] * x + m[5] * y + m[9] * z + m[13];
        float pz = m[2] * x + m[6] * y + m[10] * z + m[14];
        return ndc(projection[0] * px, projection[5] * py,
                projection[10] * pz + projection[14], -pz);
    }

    /**
     * A clip-space triple as NDC, with the w component named: the perspective divide is where an
     * off-screen vertex stops looking like a coordinate and starts looking like a number.
     */
    private static String ndc(float x, float y, float z, float w) {
        if (Math.abs(w) < 1e-6f) {
            return "w=0";
        }
        return String.format("%.2f, %.2f, %.2f (w %.2f)", x / w, y / w, z / w, w);
    }

    /**
     * How a matrix treats a batch: the fraction of vertices with a positive w inside the
     * frustum, and the mean NDC of the whole batch.
     *
     * <p>This is what "on screen" means for geometry that is drawn but not seen: a vertex with
     * w &lt; 0 is behind the camera, and one with |x| or |y| &gt; 1 is outside the frame. Counting
     * the batch says which of them is the case, where looking at one vertex says whichever the
     * first vertex happens to be.
     */
    private static String score(EntityCapture.Batch batch, float[] m, float[] projection) {
        byte[] vertices = batch.vertices();
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(vertices)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int pitch = batch.layout().pitch();
        int count = batch.vertexCount();
        int inside = 0;
        int sampled = 0;
        double sx = 0, sy = 0;
        for (int v = 0; v < count; v += 4) {
            int at = v * pitch;
            if (at + 12 > vertices.length) {
                break;
            }
            float x = buffer.getFloat(at);
            float y = buffer.getFloat(at + 4);
            float z = buffer.getFloat(at + 8);
            float px = m[0] * x + m[4] * y + m[8] * z + m[12];
            float py = m[1] * x + m[5] * y + m[9] * z + m[13];
            float pz = m[2] * x + m[6] * y + m[10] * z + m[14];
            float w = -pz;
            sampled++;
            if (w > 1e-4f) {
                float nx = projection[0] * px / w;
                float ny = projection[5] * py / w;
                sx += nx;
                sy += ny;
                if (Math.abs(nx) <= 1f && Math.abs(ny) <= 1f) {
                    inside++;
                }
            }
        }
        double mx = sampled == 0 ? 0 : sx / sampled;
        double my = sampled == 0 ? 0 : sy / sampled;
        return String.format("%.0f%% of %d vertices on screen, centre (%.2f, %.2f)",
                100.0 * inside / Math.max(1, sampled), sampled, mx, my);
    }

    /** The inverse of a rotation stored as a 4x4 column-major matrix: its upper-left transpose. */
    private static float[] transpose3(float[] m) {
        float[] out = m.clone();
        for (int row = 0; row < 3; row++) {
            for (int column = 0; column < 3; column++) {
                out[column * 4 + row] = m[row * 4 + column];
            }
        }
        return out;
    }

    private static void flipZ(byte[] data, int offset, int vertices,
                              SdlGpuVertexFormat.Layout layout) {
        int pitch = layout.pitch();
        for (int i = 0; i < vertices; i++) {
            int at = offset + i * pitch + 8;
            if (at + 4 > data.length) {
                return;
            }
            int bits = (data[at] & 0xff) | (data[at + 1] & 0xff) << 8
                    | (data[at + 2] & 0xff) << 16 | (data[at + 3] & 0xff) << 24;
            int flipped = Float.floatToRawIntBits(-Float.intBitsToFloat(bits));
            data[at] = (byte) flipped;
            data[at + 1] = (byte) (flipped >> 8);
            data[at + 2] = (byte) (flipped >> 16);
            data[at + 3] = (byte) (flipped >> 24);
        }
    }

    private static String hex(byte[] data, int offset, int length) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < length; i++) {
            text.append(String.format("%02x", data[offset + i] & 0xFF));
            if (i % 4 == 3) {
                text.append(' ');
            }
        }
        return text.toString();
    }

    /** The frame's world viewport, in pixels: x, y, width, height. */
    private static int[] viewport(FrameState.Frame frame) {
        return new int[] {0, 0, frame.windowWidth(), frame.windowHeight()};
    }

    /**
     * Logs, once per render type and texture, where that batch lands on screen — the
     * bounding box of its baked vertices projected through the frame's own matrix and
     * viewport. "An entity is drawn" and "the entity is where vanilla put it" are
     * different claims, and a box tells them apart without looking at two pictures and
     * guessing.
     */
    private void reportBoxes(FrameState.Frame frame, byte[] vertexData, List<Packed> packed) {
        for (Packed entry : packed) {
            EntityCapture.Batch batch = entry.batch();
            String key = batch.renderType() + " " + batch.texture();
            boolean particle = batch.kind() == EntityCapture.Kind.PARTICLE;
            // Every particle batch, not one per name: the two layers share a name and a
            // texture, and logging only the first hid the fact that one of them was the
            // four-vertex layer whose box was degenerate.
            boolean first = particle
                    ? PACKED_LOGGED.add("box " + entry.byteBase() + " " + batch.vertexCount())
                    : reportedBoxes.add(key);
            if (first && reportedBoxes.size() < 64) {
                if (particle) {
                    try {
                        float dot = facingValue(vertexData, entry);
                        if (dot < minFacing) {
                            minFacing = dot;
                        }
                    } catch (Throwable ignored) {
                        // a facing that cannot be computed is not a frame to lose
                    }
                }
                if (particle && PACKED_LOGGED.add("normal " + batch.vertexCount())) {
                    // Whether a quad faces the camera, as a number: the normal of its three
                    // baked positions against the view direction. Near zero means edge-on, and
                    // an edge-on quad is invisible however much geometry is in the buffer.
                    log.info("Thermite: particle facing — {}", facing(vertexData, entry));
                }
                if (particle) {
                    var player = Minecraft.getInstance().player;
                    log.info("Thermite: particle draw — {}, pitch {}, box {}", batch.vertexCount(),
                            player == null ? "?" : player.getXRot(),
                            box(vertexData, entry, frame));
                }
                if (particle && PACKED_LOGGED.add("space " + batch.vertexCount())) {
                    var player = Minecraft.getInstance().player;
                    log.info("Thermite: particle space — first position {}, player at {}",
                            positions(vertexData, entry),
                            player == null ? "no player"
                                    : player.getX() + " " + player.getY() + " " + player.getZ());
                }
                log.info("Thermite: entity {} — {}, viewport box {} {} {}{}{}", batch.renderType(),
                        batch.texture(), box(vertexData, entry, frame),
                        "vertices " + batch.vertexCount(), "bytes " + entry.byteBase(),
                        particle ? "positions " + positions(vertexData, entry) : "",
                        " first vertex " + firstVertex(vertexData, entry));
            }
        }
    }

    /**
     * The first baked vertex, attribute by attribute.
     *
     * <p>A batch that draws black has three candidates and this tells them apart without
     * another run: {@code UV0} says whether the right part of the texture is being asked
     * for, {@code Color} whether the vertex colour has been zeroed, and {@code UV2} whether
     * the lightmap is being asked for a texel that is black.
     */
    /**
     * The matrix that takes a particle vertex into this frame's view space.
     *
     * <p>The capture writes vertices in the frame of the pass that built them, and says which
     * frame that was. When it is the same as the frame being drawn the answer is the identity -
     * the two cancel - but when it is not, the quads land in the right shape at the wrong
     * place, which is "the particles are drawn somewhere else than in OpenGL". So the bake is
     * {@code frame * inverse(harvest)}, and the identity falls out of it when they agree.
     */
    /** The transposed camera rotation on its own, for the comparison's right half. */
    private static float[] particleTranspose(FrameState.Frame frame) {
        try {
            var camera = Minecraft.getInstance().gameRenderer.getMainCamera();
            float[] matrix = new float[16];
            new org.joml.Matrix4f().rotation(camera.rotation().conjugate()).get(matrix);
            return matrix;
        } catch (Throwable t) {
            return WholeViewScene.IDENTITY;
        }
    }

    private static float[] particleMatrix(EntityCapture.Batch batch, FrameState.Frame frame) {
        float[] harvest = batch.modelView();
        if (harvest == null) {
            return WholeViewScene.IDENTITY;
        }
        // The quads are written in the camera frame of the moment they were built, so the
        // draw undoes that rotation and applies the camera's current one. Without it they
        // behave like a decal on the window and turn twice as far as the world.
        // View space already: `frame.view()` is rotation-only here (translation (0,0,0),
        // basis length 1.000 - logged every 120 frames), and the capture writes particles
        // already rotated and translated for the camera. So the transform is the identity, and
        // the axis mirror that used to live here was applied to a position: mirroring a
        // view-space point makes it rotate the wrong way as the camera turns, which is the
        // "moves with the double of the view angle" symptom. Handedness, if the sprite needs
        // it, belongs in the texture coordinates, not in the position.
        // The quads are built facing +Z in the frame they are captured in, and a quad facing
        // the camera in view space has its normal along the camera's forward direction. With
        // R the world-to-view rotation (R * f = (0, 0, -1)), f = -R^T * (0, 0, 1): the
        // transpose, not the rotation. Facing 0.006 with the identity and 0.025 with the
        // rotation are both edge-on, which is what that algebra predicts.
        float[] current = new float[16];
        try {
            var camera = Minecraft.getInstance().gameRenderer.getMainCamera();
            new org.joml.Matrix4f().rotation(camera.rotation().conjugate()).get(current);
        } catch (Throwable t) {
            return WholeViewScene.IDENTITY;
        }
        return current;
    }

    private static final java.util.Set<String> RAW_LOGGED = new java.util.HashSet<>();

    /** The first position of a batch as the capture wrote it, before any baking. */
    private static String rawPosition(byte[] vertexData, int offset, EntityCapture.Batch batch) {
        java.nio.FloatBuffer f = ByteBuffer.wrap(vertexData, offset, 12)
                .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        return String.format("(%.3f, %.3f, %.3f)", f.get(0), f.get(1), f.get(2));
    }

    /**
     * Where the diagnostic's burst should be in camera space, computed from the frame's own
     * view matrix rather than from the capture: eye plus three blocks along the player's yaw,
     * plus half a block up.
     */
    private static String expectedBurst(FrameState.Frame frame) {
        try {
            var minecraft = Minecraft.getInstance();
            if (minecraft.player == null) {
                return "no player";
            }
            var player = minecraft.player;
            double yaw = Math.toRadians(player.getYRot());
            double fx = -Math.sin(yaw);
            double fz = Math.cos(yaw);
            var eye = player.getEyePosition();
            float x = (float) (eye.x + 3.0 * fx);
            float y = (float) (eye.y + 0.5);
            float z = (float) (eye.z + 3.0 * fz);
            float[] m = frame.view();
            return String.format("(%.3f, %.3f, %.3f) from world (%.2f, %.2f, %.2f)",
                    m[0] * x + m[4] * y + m[8] * z + m[12],
                    m[1] * x + m[5] * y + m[9] * z + m[13],
                    m[2] * x + m[6] * y + m[10] * z + m[14], x, y, z);
        } catch (Throwable t) {
            return "unavailable";
        }
    }

    /** Inverse of a view matrix: its rotation transposed and its translation rotated back. */
    private static float[] inverseRigid(float[] m) {
        float[] out = new float[16];
        // Column-major: the rotation is the upper-left 3x3, and its inverse is its transpose.
        out[0] = m[0];  out[1] = m[4];  out[2] = m[8];
        out[4] = m[1];  out[5] = m[5];  out[6] = m[9];
        out[8] = m[2];  out[9] = m[6];  out[10] = m[10];
        float tx = m[12], ty = m[13], tz = m[14];
        out[12] = -(out[0] * tx + out[4] * ty + out[8] * tz);
        out[13] = -(out[1] * tx + out[5] * ty + out[9] * tz);
        out[14] = -(out[2] * tx + out[6] * ty + out[10] * tz);
        out[15] = 1f;
        return out;
    }

    /** Column-major 4x4 product, {@code a * b}. */
    private static float[] multiply(float[] a, float[] b) {
        float[] out = new float[16];
        for (int column = 0; column < 4; column++) {
            for (int row = 0; row < 4; row++) {
                float sum = 0f;
                for (int k = 0; k < 4; k++) {
                    sum += a[k * 4 + row] * b[column * 4 + k];
                }
                out[column * 4 + row] = sum;
            }
        }
        return out;
    }

    /** Points every vertex at the middle of a texture, so the sampled texel is known. */
    private static void forceWhiteUv(byte[] vertexData, int offset, EntityCapture.Batch batch) {
        var layout = batch.layout();
        int uv = -1;
        for (int i = 0; i < layout.elements().size(); i++) {
            if (layout.elements().get(i).attribute().equals("UV0")) {
                uv = layout.offsets().get(i);
            }
        }
        if (uv < 0) {
            return;
        }
        ByteBuffer view = ByteBuffer.wrap(vertexData).order(ByteOrder.LITTLE_ENDIAN);
        for (int v = 0; v < batch.vertexCount(); v++) {
            int at = offset + v * layout.pitch() + uv;
            view.putFloat(at, 0.5f);
            view.putFloat(at + 4, 0.5f);
        }
    }

    private static String firstVertex(byte[] vertexData, Packed entry) {
        var layout = entry.batch().layout();
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < layout.elements().size(); i++) {
            var element = layout.elements().get(i);
            int at = entry.byteBase() + layout.offsets().get(i);
            text.append(element.attribute()).append('=');
            if (element.type() == SdlGpuVertexFormat.BufferType.FLOAT) {
                java.nio.FloatBuffer f = ByteBuffer.wrap(vertexData, at, 4 * element.count())
                        .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
                for (int k = 0; k < element.count(); k++) {
                    text.append(String.format("%.3f ", f.get(k)));
                }
            } else if (element.type() == SdlGpuVertexFormat.BufferType.UBYTE) {
                for (int k = 0; k < element.count(); k++) {
                    text.append(vertexData[at + k] & 0xFF).append(' ');
                }
            } else if (element.type() == SdlGpuVertexFormat.BufferType.SHORT) {
                java.nio.ShortBuffer sh = ByteBuffer.wrap(vertexData, at, 2 * element.count())
                        .order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
                for (int k = 0; k < element.count(); k++) {
                    text.append(sh.get(k) & 0xFFFF).append(' ');
                }
            }
            text.append(' ');
        }
        return text.toString().trim();
    }

    /** Largest harvest-to-draw rotation seen since the last progress line, in degrees. */
    private static float deltaYaw;
    private static float deltaPitch;
    private static float lastDeltaYaw;
    private static float lastDeltaPitch;

    /**
     * How far the harvest rotation was from the draw rotation, at its worst since the last
     * progress line. "Particles trail the camera" and "the rotation delta is zero" cannot both
     * be true, and this line says which.
     */
    String deltaReport() {
        float yaw = Math.max(Math.abs(deltaYaw), Math.abs(lastDeltaYaw));
        float pitch = Math.max(Math.abs(deltaPitch), Math.abs(lastDeltaPitch));
        deltaYaw = 0f;
        deltaPitch = 0f;
        return String.format("%.2f/%.2f deg", yaw, pitch);
    }

    /** Smallest quad-to-camera dot product seen since the last progress line. */
    private float minFacing = 1f;

    /** The facing of the least square-on particle batch since the last progress line. */
    String facingReport() {
        float value = minFacing;
        minFacing = 1f;
        return String.format("%.3f", value);
    }

    /** {@link #facing} as a number, so a frame's worst quad can be tracked. */
    private static float facingValue(byte[] vertexData, Packed entry) {
        int pitch = entry.batch().layout().pitch();
        float[] p = new float[9];
        for (int v = 0; v < 3; v++) {
            java.nio.FloatBuffer f = ByteBuffer.wrap(vertexData, entry.byteBase() + v * pitch, 12)
                    .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
            for (int k = 0; k < 3; k++) {
                p[v * 3 + k] = f.get(k);
            }
        }
        float ax = p[3] - p[0], ay = p[4] - p[1], az = p[5] - p[2];
        float bx = p[6] - p[0], by = p[7] - p[1], bz = p[8] - p[2];
        float nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx;
        float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        float vlen = (float) Math.sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2]);
        if (len == 0f || vlen == 0f) {
            return 0f;
        }
        return Math.abs(nx * p[0] + ny * p[1] + nz * p[2]) / (len * vlen);
    }

    /** How square-on a quad is to the camera, from its own first three positions. */
    private static String facing(byte[] vertexData, Packed entry) {
        int pitch = entry.batch().layout().pitch();
        float[] p = new float[9];
        for (int v = 0; v < 3; v++) {
            java.nio.FloatBuffer f = ByteBuffer.wrap(vertexData, entry.byteBase() + v * pitch, 12)
                    .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
            for (int k = 0; k < 3; k++) {
                p[v * 3 + k] = f.get(k);
            }
        }
        float ax = p[3] - p[0], ay = p[4] - p[1], az = p[5] - p[2];
        float bx = p[6] - p[0], by = p[7] - p[1], bz = p[8] - p[2];
        float nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx;
        float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (len == 0f) {
            return "degenerate";
        }
        // The view direction for a camera-space point is the point itself.
        float vx = p[0], vy = p[1], vz = p[2];
        float vlen = (float) Math.sqrt(vx * vx + vy * vy + vz * vz);
        float dot = vlen == 0f ? 0f : Math.abs(nx * vx + ny * vy + nz * vz) / (len * vlen);
        return String.format("%.3f (1.0 is square-on, 0.0 is edge-on)", dot);
    }

    /** The first few baked positions, so a degenerate box can be read as NaN or as a place. */
    private static String positions(byte[] vertexData, Packed entry) {
        int pitch = entry.batch().layout().pitch();
        StringBuilder text = new StringBuilder();
        for (int v = 0; v < Math.min(4, entry.batch().vertexCount()); v++) {
            java.nio.FloatBuffer floats = ByteBuffer.wrap(
                    vertexData, entry.byteBase() + v * pitch, 12)
                    .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
            text.append('(').append(floats.get(0)).append(", ").append(floats.get(1))
                    .append(", ").append(floats.get(2)).append(") ");
        }
        return text.toString();
    }

    /** Screen bounding box of one batch through the frame's projection and viewport. */
    private static String box(byte[] vertexData, Packed entry, FrameState.Frame frame) {
        float[] p = frame.projection();
        int[] viewport = viewport(frame);
        int pitch = entry.batch().layout().pitch();
        float minX = Float.MAX_VALUE;
        float minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE;
        float maxY = -Float.MAX_VALUE;
        boolean any = false;
        for (int v = 0; v < entry.batch().vertexCount(); v++) {
            // vertexBase counts vertices, not bytes: Packed is built with the running vertex
            // total and the bytes are copied at a separately tracked offset. Reading it as a
            // byte offset - which an earlier "fix" here did - lands inside the wrong vertex
            // and makes a perfectly good batch look like NaN.
            int at = entry.byteBase() + v * pitch;
            java.nio.FloatBuffer floats = ByteBuffer.wrap(vertexData, at, 12)
                    .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
            float x = floats.get(0);
            float y = floats.get(1);
            float z = floats.get(2);
            float clipX = p[0] * x + p[4] * y + p[8] * z + p[12];
            float clipY = p[1] * x + p[5] * y + p[9] * z + p[13];
            float clipW = p[3] * x + p[7] * y + p[11] * z + p[15];
            if (clipW <= 0f) {
                continue;
            }
            float screenX = viewport[0] + (clipX / clipW * 0.5f + 0.5f) * viewport[2];
            float screenY = viewport[1] + (1f - (clipY / clipW * 0.5f + 0.5f)) * viewport[3];
            minX = Math.min(minX, screenX);
            minY = Math.min(minY, screenY);
            maxX = Math.max(maxX, screenX);
            maxY = Math.max(maxY, screenY);
            any = true;
        }
        if (!any) {
            return "behind the camera";
        }
        return String.format("[%d, %d, %d, %d]", Math.round(minX), Math.round(minY),
                Math.round(maxX), Math.round(maxY));
    }

    /** Binds the vertex-stage samplers in the order the compiled shader declares them. */
    private void bindVertexSamplers(SdlGpuRenderPass pass, Program program) throws Throwable {
        List<String> names = program.compiled[0].samplers();
        if (names.isEmpty()) {
            return;
        }
        SdlGpuRenderPass.TextureSamplerBinding[] bindings =
                new SdlGpuRenderPass.TextureSamplerBinding[names.size()];
        for (int slot = 0; slot < names.size(); slot++) {
            String name = names.get(slot);
            // Sampler1 is the entity overlay, Sampler2 the lightmap. The item program
            // has only the lightmap.
            bindings[slot] = new SdlGpuRenderPass.TextureSamplerBinding(
                    name.equals("Sampler2") ? lightmap : overlay, sampler);
        }
        pass.bindVertexSamplers(0, bindings);
    }

    /**
     * Applies the draw's model-view matrix to every position, and vanilla's two-light
     * shading to every colour, in place, using the batch's own layout.
     *
     * <p>{@code minecraft_mix_light} from {@code light.glsl}:
     * {@code min(1, (max(0, dot(light0, n)) + max(0, dot(light1, n))) * 0.6 + 0.4)}.
     * The normals are the batch's own, already in view space because the game
     * transforms them with the pose stack — which is also why the light directions are
     * constants rather than something that rotates with the camera.
     */
    private static void bake(byte[] vertices, int offset, int count, float[] m,
                             SdlGpuVertexFormat.Layout layout) {
        int pitch = layout.pitch();
        java.nio.FloatBuffer floats = ByteBuffer.wrap(vertices, offset, count * pitch)
                .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        int stride = pitch / Float.BYTES;
        int colourAt = element(layout, "Color");
        int normalAt = element(layout, "Normal");
        float[][] lights = WholeViewScene.lights();
        for (int v = 0; v < count; v++) {
            int base = v * stride;
            float x = floats.get(base);
            float y = floats.get(base + 1);
            float z = floats.get(base + 2);
            floats.put(base, m[0] * x + m[4] * y + m[8] * z + m[12]);
            floats.put(base + 1, m[1] * x + m[5] * y + m[9] * z + m[13]);
            floats.put(base + 2, m[2] * x + m[6] * y + m[10] * z + m[14]);

            int vertexAt = offset + v * pitch;
            float shade = 1f;
            if (normalAt >= 0) {
                float nx = vertices[vertexAt + normalAt] / 127f;
                float ny = vertices[vertexAt + normalAt + 1] / 127f;
                float nz = vertices[vertexAt + normalAt + 2] / 127f;
                float diffuse = Math.max(0f, lights[0][0] * nx + lights[0][1] * ny
                        + lights[0][2] * nz)
                        + Math.max(0f, lights[1][0] * nx + lights[1][1] * ny
                        + lights[1][2] * nz);
                shade = Math.min(1f, diffuse * 0.6f + 0.4f);
            }
            if (colourAt >= 0) {
                for (int c = 0; c < 3; c++) {
                    int value = Math.round((vertices[vertexAt + colourAt + c] & 0xFF) * shade);
                    vertices[vertexAt + colourAt + c] = (byte) Math.min(255, value);
                }
            }
        }
    }

    /** Byte offset of an attribute in the layout, or -1 when the format lacks it. */
    private static int element(SdlGpuVertexFormat.Layout layout, String attribute) {
        for (int i = 0; i < layout.elements().size(); i++) {
            if (layout.elements().get(i).attribute().equals(attribute)) {
                return layout.offsets().get(i);
            }
        }
        return -1;
    }

    /** Batches and vertices in the last frame. */
    int lastBatches() {
        return lastBatches;
    }

    int lastVertices() {
        return lastVertices;
    }

    /** Batches captured this frame, and drawn. */
    int lastCaptured() {
        return lastCaptured;
    }

    /** Batches that had no drawable texture yet (an atlas dump still in flight). */
    int lastSkippedTexture() {
        return lastSkippedTexture;
    }

    int drawnFrames() {
        return drawnFrames;
    }

    int skipped() {
        return skipped;
    }

    /**
     * The GPU texture for an identifier, uploading it the first time it is asked for.
     * Atlases are generated at runtime and have no file to read, so they are dumped
     * through the game's own {@code TextureAtlas.dumpContents} — the same route the
     * block atlas takes — and are {@code null} until the dump lands.
     */
    private SdlGpuTexture texture(Identifier id) {
        if (id.equals(BLOCK_ATLAS)) {
            return blockAtlas;
        }
        if (textures.containsKey(id)) {
            return textures.get(id);
        }
        try {
            if (id.getPath().startsWith("textures/atlas/")) {
                return atlasTexture(id);
            }
            Optional<net.minecraft.server.packs.resources.Resource> resource =
                    client.getResourceManager().getResource(id);
            if (resource.isEmpty()) {
                warn(id, "no resource");
                return null;
            }
            try (InputStream in = resource.get().open(); NativeImage image = NativeImage.read(in)) {
                SdlGpuTexture texture = upload(image, id.toString());
                textures.put(id, texture);
                return texture;
            }
        } catch (Throwable t) {
            warn(id, String.valueOf(t));
            return null;
        }
    }

    /** Dumps a runtime-stitched atlas once and uploads it when the PNG appears. */
    private SdlGpuTexture atlasTexture(Identifier id) throws Throwable {
        Path dir = pendingAtlasDumps.get(id);
        if (dir == null) {
            var texture = client.getTextureManager().getTexture(id);
            if (!(texture instanceof TextureAtlas)) {
                warn(id, "not a stitched atlas: " + (texture == null ? "absent"
                        : texture.getClass().getName()));
                return null;
            }
            Path created = Files.createTempDirectory("thermite-entity-atlas");
            ((TextureAtlas) texture).dumpContents(id, created);
            pendingAtlasDumps.put(id, created);
            return null;
        }
        Optional<Path> png = firstPng(dir);
        if (png.isEmpty()) {
            return null;
        }
        try (NativeImage image = NativeImage.read(Files.newInputStream(png.get()))) {
            SdlGpuTexture texture = upload(image, id.toString());
            textures.put(id, texture);
            pendingAtlasDumps.remove(id);
            log.info("Thermite: entity atlas {} uploaded at {}x{}", id,
                    image.getWidth(), image.getHeight());
            if (id.getPath().contains("particles")) {
                // The particle atlas is the one texture whose content decides whether a
                // particle batch is visible at all: a blank dump samples transparent texels
                // and draws nothing, which looks exactly like a pipeline that never ran.
                try {
                    Path copy = client.gameDirectory.toPath()
                            .resolve("thermite-particles-atlas.png").toAbsolutePath();
                    image.writeToFile(copy);
                    log.info("Thermite: particle atlas written to {}", copy);
                } catch (Throwable t) {
                    log.warn("Thermite: particle atlas copy failed ({})", String.valueOf(t));
                }
            }
            return texture;
        }
    }

    private SdlGpuTexture upload(NativeImage image, String name) throws Throwable {
        // A player's skin is the one texture on this path whose content can be checked
        // against a file: the default skins ship in the client jar, so a dump that differs
        // from that PNG says the pixels were moved, and one that matches says they were not
        // and the fault is in the sampling or the matrix.
        if (name.contains("/entity/player/")) {
            try {
                Path copy = client.gameDirectory.toPath()
                        .resolve("thermite-skin.png").toAbsolutePath();
                image.writeToFile(copy);
                log.info("Thermite: uploaded skin {} at {}x{} written to {}", name,
                        image.getWidth(), image.getHeight(), copy);
            } catch (Throwable t) {
                log.warn("Thermite: skin dump failed ({})", String.valueOf(t));
            }
        }
        int width = image.getWidth();
        int height = image.getHeight();
        byte[] rgba = new byte[width * height * 4];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int packed = image.getPixel(x, y);
                int i = (y * width + x) * 4;
                rgba[i] = (byte) ((packed >> 16) & 0xFF);
                rgba[i + 1] = (byte) ((packed >> 8) & 0xFF);
                rgba[i + 2] = (byte) (packed & 0xFF);
                rgba[i + 3] = (byte) ((packed >> 24) & 0xFF);
            }
        }
        SdlGpuTexture texture = device.createTexture(SDL_GPU_TEXTURETYPE_2D,
                SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM, SDL_GPU_TEXTUREUSAGE_SAMPLER,
                width, height, 1, 1, SDL_GPU_SAMPLECOUNT_1);
        try {
            SdlGpuUpload.rgba8Texture(device, texture, rgba, width, height, name);
        } catch (Throwable t) {
            texture.close();
            throw t;
        }
        return texture;
    }

    /** One line per identifier: a missing texture would otherwise log every frame. */
    private void warn(Identifier id, String why) {
        long now = System.nanoTime();
        Long last = warnedAbout.get(id);
        if (last != null && now - last < 10_000_000_000L) {
            return;
        }
        warnedAbout.put(id, now);
        log.warn("Thermite: entity texture {} not drawable — {}", id, why);
    }

    private static Optional<Path> firstPng(Path dir) throws Throwable {
        try (Stream<Path> files = Files.list(dir)) {
            return files
                    .filter(path -> path.getFileName().toString().endsWith(".png"))
                    .filter(path -> {
                        try {
                            return Files.size(path) > 0;
                        } catch (java.io.IOException e) {
                            return false;
                        }
                    })
                    .min(Comparator.comparing(Path::toString));
        }
    }

    /** A {@code size}×{@code size} white texture, for the entity overlay. */
    private static SdlGpuTexture white(SdlGpuDevice device, int size) throws Throwable {
        byte[] rgba = new byte[size * size * 4];
        java.util.Arrays.fill(rgba, (byte) 255);
        SdlGpuTexture texture = device.createTexture(SDL_GPU_TEXTURETYPE_2D,
                SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM, SDL_GPU_TEXTUREUSAGE_SAMPLER,
                size, size, 1, 1, SDL_GPU_SAMPLECOUNT_1);
        try {
            SdlGpuUpload.rgba8Texture(device, texture, rgba, size, size, "entity overlay");
        } catch (Throwable t) {
            texture.close();
            throw t;
        }
        return texture;
    }

    /** A vertex scratch array of at least {@code bytes}, reused across chunks and frames. */
    private byte[] scratch(int bytes) {
        if (scratchVertices.length < bytes) {
            // Grow to the next power of two, so a chunk that grows a little does not reallocate
            // every frame.
            int size = Math.max(1 << 16, Integer.highestOneBit(Math.max(1, bytes)) * 2);
            scratchVertices = new byte[size];
        }
        return scratchVertices;
    }

    private short[] scratchIndices(int count) {
        if (scratchIndices.length < count) {
            int size = Math.max(1 << 14, Integer.highestOneBit(Math.max(1, count)) * 2);
            scratchIndices = new short[size];
        }
        return scratchIndices;
    }

    /** The vertex arena, grown when a frame needs more; the old one is released by SDL_GPU. */
    private SdlGpuBuffer vertexArena(int needed) throws Throwable {
        if (vertexArena == null || vertexArenaBytes < needed) {
            int bytes = Math.max(1 << 20, Integer.highestOneBit(Math.max(1, needed)) * 2);
            SdlGpuBuffer fresh = device.createBuffer(SDL_GPU_BUFFERUSAGE_VERTEX, bytes);
            if (vertexArena != null) {
                retiring.add(vertexArena);
            }
            vertexArena = fresh;
            vertexArenaBytes = bytes;
        }
        return vertexArena;
    }

    private SdlGpuBuffer indexArena(int needed) throws Throwable {
        if (indexArena == null || indexArenaBytes < needed) {
            int bytes = Math.max(1 << 18, Integer.highestOneBit(Math.max(1, needed)) * 2);
            SdlGpuBuffer fresh = device.createBuffer(SDL_GPU_BUFFERUSAGE_INDEX, bytes);
            if (indexArena != null) {
                retiring.add(indexArena);
            }
            indexArena = fresh;
            indexArenaBytes = bytes;
        }
        return indexArena;
    }

    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (vertexArena != null) {
            vertexArena.close();
            vertexArena = null;
        }
        if (indexArena != null) {
            indexArena.close();
            indexArena = null;
        }
        for (Program program : programs.values()) {
            program.close();
        }
        programs.clear();
        if (sampler != null) {
            sampler.close();
        }
        if (overlay != null) {
            overlay.close();
        }
        for (SdlGpuTexture texture : textures.values()) {
            texture.close();
        }
        textures.clear();
    }
}
