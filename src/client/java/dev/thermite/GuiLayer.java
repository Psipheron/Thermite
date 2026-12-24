package dev.thermite;

import com.mojang.blaze3d.platform.TextureUtil;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.DestFactor;
import com.mojang.blaze3d.platform.SourceFactor;
import com.mojang.blaze3d.textures.GpuTexture;

import dev.thermite.glsl.GlslPrep;
import dev.thermite.glsl.MinecraftShaderCorpus;
import dev.thermite.sdl.SdlGpuBuffer;
import dev.thermite.sdl.SdlGpuCommandBuffer;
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

import org.joml.Matrix4f;
import org.slf4j.Logger;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.IntUnaryOperator;
import java.util.stream.Stream;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Draws the GUI the game recorded this frame: the hotbar, its item icons, the text,
 * the crosshair and the vignette.
 *
 * <p>The batches come from {@link GuiCapture}, which copies each mesh's vertices and
 * indices while the game still holds them on the CPU, together with the pipeline the
 * game would have drawn it with. The pipeline is the load-bearing part: it names the
 * shader pair, the vertex format and the blend equation, so nothing here has to guess
 * which of the HUD's five pipelines is which.
 *
 * <p><b>One program per shader pair, one pipeline per blend equation.</b> The census
 * (claim 25) found three of the five HUD pipelines share
 * {@code core/position_tex_color} and the same 24-byte format and differ only in
 * blend — premultiplied alpha for item icons, plain alpha for blits, a darkening
 * multiply for the vignette, an inversion for the crosshair — while text is
 * {@code core/rendertype_text} in a 28-byte format. So the shader pairs are compiled
 * once and the pipelines are built per (colour format, shader pair, blend equation).
 * The blend equation is read from the game's own {@code BlendFunction} rather than
 * assumed, because a boolean cannot express two of them.
 *
 * <p><b>The GUI's own matrices.</b> GUI vertices are in screen pixels, and vanilla
 * places them with an orthographic projection over {@code [0, width/guiScale]} and a
 * model-view that translates z by -11000 (`CachedOrthoProjectionMatrixBuffer` with
 * zNear 1000, zFar 11000, y inverted, and {@code GuiRenderer}'s own translate). Both
 * are reproduced here with those exact numbers rather than invented, and the GUI draws
 * with the fog block disabled — {@code FogMode.NONE}, whose block is
 * {@code FogColor(0,0,0,0)} with every distance at {@code 3.4e38} — because
 * {@code apply_fog} would otherwise fade the HUD towards the sky by its distance from
 * the screen origin.
 *
 * <p><b>Text is lit by the world's lightmap.</b> {@code core/rendertype_text} fetches
 * {@code texelFetch(Sampler2, UV2 / 16, 0)} in the vertex stage, so the same 16×16
 * table claim 23 renders is bound as a vertex sampler for it; no new light is invented.
 */
final class GuiLayer implements AutoCloseable {

    /** The two shader pairs the HUD uses, by the name the game's pipeline reports. */
    private static final String POSITION_TEX_COLOR = "core/position_tex_color";
    private static final String TEXT = "core/rendertype_text";
    /**
     * The screen background: {@code Position, Color} at 16 bytes, no textures, and the
     * only one of the GUI's programs that a screen needs and the HUD never uses. Its
     * shaders declare the same two uniform blocks as the HUD's, which is why it can share
     * their pushes instead of adding its own.
     */
    private static final String GUI = "core/gui";

    /** Vanilla draws the HUD's quads through 16-bit indices; larger meshes are not GUI. */
    private static final int MAX_VERTICES = 65536;

    /** The GUI projection's depth range, from {@code CachedOrthoProjectionMatrixBuffer}. */
    private static final float GUI_Z_NEAR = 1000f;
    private static final float GUI_Z_FAR = 11000f;

    /** The z translation {@code GuiRenderer} puts in {@code ModelViewMat}. */
    private static final float GUI_Z = -11000f;

    /** One program's shaders, reflection and the pipelines built for it. */
    private static final class Program {
        final String name;
        final SdlGpuShader vs;
        final SdlGpuShader fs;
        final SdlGpuShaderCompiler.Compiled[] compiled;

        Program(String name, SdlGpuShader vs, SdlGpuShader fs,
                SdlGpuShaderCompiler.Compiled[] compiled) {
            this.name = name;
            this.vs = vs;
            this.fs = fs;
            this.compiled = compiled;
        }

        void close() {
            vs.close();
            fs.close();
        }
    }

    /** A pipeline is specific to one program, one format and one blend equation. */
    private record PipelineKey(int colourFormat, String program,
                               SdlGpuGraphicsPipeline.BlendState blend, String layout) {}

    private final Logger log;
    private final SdlGpuDevice device;
    private final SdlGpuTexture lightmap;
    private final SdlGpuSampler sampler;
    private final int depthFormat;
    private final Map<String, Program> programs = new LinkedHashMap<>();
    private final Map<PipelineKey, SdlGpuGraphicsPipeline> pipelines = new HashMap<>();
    /**
     * An uploaded copy of one of the game's GUI textures, and when it was read.
     *
     * <p>GUI textures are not static. The font atlas gains a glyph the first time it is
     * needed, and the item atlas is painted item by item — opening the inventory asks for
     * block models and names that were not there before. A dump taken once therefore
     * holds the characters and icons that existed at that moment, and the rest are simply
     * absent, which is exactly what the window showed. So a texture is re-read when what
     * is asked of it changes (see {@link #MAX_AGE_NANOS}), and the copy in use stays
     * bound until its replacement lands.
     */
    private record Uploaded(SdlGpuTexture texture, long nanos, long meshHash) {}

    /**
     * How long an uploaded GUI texture is trusted when nothing that samples it changed.
     *
     * <p>Reading a texture is not free — a 1024x1024 dump is 4 MB through the game's PNG
     * writer and back — so a plain timer is the wrong trigger: at one second it re-read
     * four textures a second, which is several megabytes and a PNG decode per second for
     * an atlas that had not changed. The meshes that sample a texture say when it changed:
     * a new glyph or a newly painted item arrives as new UVs in the vertices, so the
     * vertices of the batches using that texture are hashed each frame and a different
     * hash is what triggers a re-read. The age is then only a safety net for content that
     * changes without the geometry moving (an animated sprite).
     */
    private static final long MAX_AGE_NANOS = 30_000_000_000L;

    /**
     * The shortest time between two reads of the same texture.
     *
     * <p>The item atlas is repacked as icons arrive, so the positions of its sprites — and
     * with them the UVs of the vertices that sample it — move several times a second while
     * an animated icon is on screen. Each of those is a real change, and each one cost a
     * 4 MB PNG encode and decode: measured over a two-minute run, seventy-five re-reads.
     *
     * <p>Half a second bounded that at two a second, and the price was visible: a tint
     * animating on a hovered slot, or a creative menu's icons arriving, took the best part of a
     * second per texture to appear - and "GUI ... without a texture" skipped the batches in the
     * meantime, which is text that does not draw. The copy itself is 0.3-6 ms (measured in the
     * `uploaded in N ms` line), so fifty milliseconds is the tick rate rather than a limit: a
     * change is read on the next tick, and the worst case for a whole inventory is one tick per
     * dirty texture instead of half a second.
     *
     * <p>The real fix is to stop going through a PNG at all - a GPU readback straight into the
     * upload would be hundreds of microseconds and would make even this interval unnecessary -
     * and that is the next piece of work here, not a reason to leave the picture stale now.
     */
    private static final long MIN_INTERVAL_NANOS = 50_000_000L;

    /**
     * How many frames a changed request has to hold before a texture is re-read.
     *
     * <p>The hash is over the vertices of the batches captured <em>this</em> frame, and
     * vanilla only rebuilds a GUI mesh when its content changes: a text mesh drawn from
     * the same buffer two frames running is captured once and not again until it is
     * built. So the captured set alternates between every mesh and the ones that were
     * rebuilt, and the hash alternates with it. One quiet frame is enough to tell a real change
     * from that alternation; three frames was three frames of the delay above.
     */
    private static final int STABLE_FRAMES = 1;

    /** A texture request seen on the last frame, and how many frames it has held. */
    private record Pending(long meshHash, int frames) {}

    private final Map<GpuTexture, Uploaded> textures = new HashMap<>();
    private final Map<GpuTexture, Pending> candidates = new HashMap<>();
    private final Map<GpuTexture, Path> pendingDumps = new HashMap<>();
    /**
     * Textures whose content changed, waiting for the tick to read them again, with the
     * mesh hash they are being read for.
     */
    private final Map<GpuTexture, Long> requested = new java.util.IdentityHashMap<>();
    private final java.util.Set<String> skippedDraws = new java.util.HashSet<>();
    private final java.util.Set<GpuTexture> failedTextures =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private final Map<Integer, Long> warnedAbout = new HashMap<>();

    /** This frame's meshes, taken once so both of a frame's passes see them. */
    private List<GuiCapture.Batch> frameBatches = List.of();

    /** Signature of the uniforms pushed in this frame, so a matching program skips its push. */
    private String pushedLayout;
    private int pushes;
    private int skippedPushes;

    /** Whether the draw order has been logged: it decides which pipeline re-pushes a slot. */
    private boolean reportedOrder;

    private int lastCaptured;
    private int lastDrawn;
    private int lastVertices;
    private int lastIndices;
    private int lastSkippedProgram;
    private int lastSkippedPipeline;
    private int lastSkippedTexture;
    private int drawnFrames;
    private boolean closed;

    /** A screen's full-frame dim: {@code Position, Color}, the same bytes {@code core/gui} takes. */
    private static final SdlGpuVertexFormat.Layout DIM_LAYOUT = SdlGpuVertexFormat.Layout.of(
            new SdlGpuVertexFormat.Element("Position", SdlGpuVertexFormat.BufferType.FLOAT, 3),
            new SdlGpuVertexFormat.Element("Color", SdlGpuVertexFormat.BufferType.UBYTE, 4));

    /** Built on the first frame that has a screen open; the HUD never needs it. */
    private SdlGpuGraphicsPipeline dimPipeline;

    private GuiLayer(Logger log, SdlGpuDevice device, SdlGpuSampler sampler, SdlGpuTexture lightmap,
                     int depthFormat) {
        this.log = log;
        this.device = device;
        this.sampler = sampler;
        this.lightmap = lightmap;
        this.depthFormat = depthFormat;
    }

    /**
     * Compiles the HUD's two shader pairs.
     *
     * @param lightmap the frame's lightmap, sampled by the text program's vertex stage
     */
    static GuiLayer create(Logger log, SdlGpuDevice device, SdlGpuShaderCompiler compiler,
                           SdlGpuSampler sampler, SdlGpuTexture lightmap, int depthFormat)
            throws Throwable {
        MinecraftShaderCorpus.Corpus corpus = MinecraftShaderCorpus.read(
                MinecraftShaderCorpus.locate());
        GuiLayer layer = new GuiLayer(log, device, sampler, lightmap, depthFormat);
        try {
            layer.programs.put(POSITION_TEX_COLOR,
                    compile(layer, device, compiler, corpus, POSITION_TEX_COLOR));
            layer.programs.put(TEXT, compile(layer, device, compiler, corpus, TEXT));
            layer.programs.put(GUI, compile(layer, device, compiler, corpus, GUI));
        } catch (Throwable t) {
            layer.close();
            throw t;
        }
        return layer;
    }

    private static Program compile(GuiLayer layer, SdlGpuDevice device,
                                   SdlGpuShaderCompiler compiler,
                                   MinecraftShaderCorpus.Corpus corpus, String pair)
            throws Throwable {
        MinecraftShaderCorpus.Pair shaders = corpus.pairs().get(pair);
        if (shaders == null) {
            throw new IllegalStateException("no shader pair " + pair + " in the client jar");
        }
        GlslPrep.Prepared prepared = GlslPrep.prepare(shaders.vertex(), shaders.fragment(),
                corpus.includes());
        SdlGpuShaderCompiler.Compiled vsCompiled = compiler.compileGlsl(pair + ".vsh",
                prepared.vertex(), SdlGpuShaderCompiler.STAGE_VERTEX, "main", Map.of());
        SdlGpuShaderCompiler.Compiled fsCompiled;
        try {
            fsCompiled = compiler.compileGlsl(pair + ".fsh", prepared.fragment(),
                    SdlGpuShaderCompiler.STAGE_FRAGMENT, "main", Map.of());
        } catch (Throwable t) {
            layer.log.warn("Thermite: GUI program {} fragment stage failed — {}", pair, t);
            throw t;
        }
        SdlGpuShader vs = compiler.createShader(device, vsCompiled,
                vsCompiled.uniformBlocks().size());
        SdlGpuShader fs = null;
        try {
            fs = compiler.createShader(device, fsCompiled, fsCompiled.uniformBlocks().size());
        } catch (Throwable t) {
            vs.close();
            throw t;
        }
        layer.log.info("Thermite: GUI program {} ready — blocks vertex={} fragment={}, "
                        + "samplers vertex={} fragment={}", pair, vsCompiled.uniformBlocks(),
                fsCompiled.uniformBlocks(), vsCompiled.samplers(), fsCompiled.samplers());
        return new Program(pair, vs, fs,
                new SdlGpuShaderCompiler.Compiled[] {vsCompiled, fsCompiled});
    }

    /** Takes this frame's GUI meshes. Called once per frame, before either pass. */
    /** The frame's batch, so the GUI's copies join it instead of submitting their own. */
    private SdlGpuFrameUploads uploads;

    void uploads(SdlGpuFrameUploads batch) {
        this.uploads = batch;
    }

    /**
     * The GUI's own geometry, held across frames.
     *
     * <p>Every mesh in the frame is packed into one vertex and one index buffer already, so the
     * cost was not the number of buffers but what happens to them: two arrays allocated, two GPU
     * buffers created, two command buffers submitted to fill them, both buffers released - every
     * frame, for 2104 vertices of HUD. Measured at 0.2-0.26 ms of a 1.6-1.9 ms frame. Scratch
     * arrays and one arena each make it one copy per frame with nothing created or freed.
     */
    private byte[] scratchVertices = new byte[0];
    private short[] scratchIndices = new short[0];
    private SdlGpuBuffer vertexArena;
    private SdlGpuBuffer indexArena;
    private int vertexArenaBytes;
    private int indexArenaBytes;
    /** Arenas that grew out of use, released once the frame that drew from them is submitted. */
    private final java.util.List<SdlGpuBuffer> retiring = new java.util.ArrayList<>();

    void beginFrame() {
        for (SdlGpuBuffer old : retiring) {
            old.close();
        }
        retiring.clear();
        frameBatches = GuiCapture.take();
        lastCaptured = frameBatches.size();
        pushes = 0;
        skippedPushes = 0;
    }

    /**
     * Draws this frame's GUI meshes on top of everything already in the pass.
     *
     * <p>Called last, with the full swapchain as the viewport: the GUI is screen-space,
     * so it belongs over the whole frame rather than inside the world's viewport. The
     * pipelines carry a depth state with the test and the write disabled, which is what
     * vanilla's "no depth test" pipelines mean and what a pass with a depth attachment
     * requires.
     */
    void draw(SdlGpuRenderPass pass, FrameState.Frame frame, int colourFormat,
              int width, int height) throws Throwable {
        List<GuiCapture.Batch> batches = frameBatches;
        if (batches.isEmpty()) {
            return;
        }
        if (!reportedOrder) {
            reportedOrder = true;
            StringBuilder order = new StringBuilder();
            for (GuiCapture.Batch batch : batches) {
                if (order.length() > 0) {
                    order.append(", ");
                }
                order.append(batch.pipeline().getLocation().getPath());
            }
            // The order is the game's recording order, and it is what decides which
            // program's uniforms have to be pushed again before which draw.
            log.info("Thermite: GUI draw order — [{}]", order);
        }
        pass.setViewport(0, 0, width, height, 0f, 1f);
        // A push is state in *this* command buffer, so the dedupe starts empty for every
        // pass — the presented frame and the reference frame are different command
        // buffers and each needs its own copy of the data.
        pushedLayout = null;
        Matrix4f projection = guiProjection();
        List<Packed> packed = new ArrayList<>(batches.size());
        int vertexBytes = 0;
        int indexCount = 0;
        int vertices = 0;
        lastSkippedProgram = 0;
        lastSkippedTexture = 0;
        lastSkippedPipeline = 0;
        // What each texture is being asked to show this frame: the vertices of every batch
        // that samples it. A change there is the signal that the texture itself changed.
        Map<GpuTexture, Long> meshHashes = new HashMap<>();
        for (GuiCapture.Batch batch : batches) {
            if (batch.texture() != null) {
                long hash = hash(batch.vertices());
                meshHashes.merge(batch.texture(), hash,
                        (first, next) -> first * 0x9E3779B97F4A7C15L + next);
            }
        }
        // Resolved once per texture per frame, not once per batch: several batches sample
        // the item atlas, and asking the same question several times in one frame counted
        // as several frames of it holding still (see STABLE_FRAMES) and re-read the atlas
        // every frame anyway.
        Map<GpuTexture, SdlGpuTexture> resolved = new HashMap<>();
        for (Map.Entry<GpuTexture, Long> request : meshHashes.entrySet()) {
            try {
                resolved.put(request.getKey(), texture(request.getKey(), request.getValue()));
            } catch (Throwable t) {
                warnOnce(System.identityHashCode(request.getKey()),
                        "texture " + name(request.getKey()) + " cannot be read: " + t);
            }
        }
        for (GuiCapture.Batch batch : batches) {
            try {
                Program program = programs.get(programName(batch.pipeline()));
                if (program == null) {
                    lastSkippedProgram++;
                    continue;
                }
                int count = batch.indexCount();
                if (batch.vertexCount() <= 0 || count <= 0
                        || vertices + batch.vertexCount() > MAX_VERTICES) {
                    lastSkippedPipeline++;
                    continue;
                }
                SdlGpuTexture texture = resolved.get(batch.texture());
                if (texture == null) {
                    lastSkippedTexture++;
                    continue;
                }
                SdlGpuGraphicsPipeline pipeline = pipeline(program, colourFormat, batch);
                if (pipeline == null) {
                    lastSkippedPipeline++;
                    continue;
                }
                // Vertex buffers must hold 4-byte words between meshes; both GUI formats
                // are multiples of four, but the alignment is applied rather than assumed.
                vertexBytes = (vertexBytes + 3) & ~3;
                packed.add(new Packed(batch, program, pipeline, texture, vertexBytes,
                        indexCount, count));
                vertexBytes += batch.vertices().length;
                indexCount += count;
                vertices += batch.vertexCount();
            } catch (Throwable t) {
                lastSkippedPipeline++;
                if (skippedDraws.add(programName(batch.pipeline()) + " " + t)) {
                    log.warn("Thermite: GUI batch {} could not be prepared — {}",
                            programName(batch.pipeline()), String.valueOf(t));
                }
            }
        }
        if (packed.isEmpty()) {
            return;
        }

        byte[] vertexData = scratch(vertexBytes);
        short[] indexData = scratchIndices(indexCount);
        for (Packed entry : packed) {
            System.arraycopy(entry.batch().vertices(), 0, vertexData, entry.vertexBase(),
                    entry.batch().vertices().length);
            short[] indices = indices(entry);
            System.arraycopy(indices, 0, indexData, entry.firstIndex(), indices.length);
        }

        int indexBytes = indexCount * Short.BYTES;
        SdlGpuBuffer vertexBuffer;
        SdlGpuBuffer indexBuffer;
        boolean created = false;
        if (uploads == null) {
            // The photographed frame: recorded once, so a submission of its own is cheaper
            // than a second set of arena buffers to keep it apart from the window's.
            // The scratch arrays are longer than this frame's data - they are grown to the
            // largest frame seen and reused - so every length here is the frame's, never
            // the array's. Uploading the array's length copied past the end of the buffer
            // into it and took the process down inside METAL_UploadToBuffer.
            vertexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_VERTEX, vertexBytes);
            indexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_INDEX, indexBytes);
            SdlGpuUpload.bytes(device, vertexBuffer, 0, vertexData, 0, vertexBytes, "GUI vertices");
            SdlGpuUpload.shorts(device, indexBuffer,
                    java.util.Arrays.copyOf(indexData, indexCount), "GUI indices");
            created = true;
        } else {
            vertexBuffer = vertexArena(vertexBytes);
            indexBuffer = indexArena(indexBytes);
            uploads.buffer(vertexBuffer, 0, vertexData, 0, vertexBytes, "GUI vertices");
            uploads.shorts(indexBuffer, 0, indexData, indexCount, "GUI indices");
        }
        try {
            pass.bindIndexBuffer(indexBuffer, 0, SDL_GPU_INDEXELEMENTSIZE_16BIT);

            int drawn = 0;
            for (Packed entry : packed) {
                try {
                    pushUniforms(pass.commandBuffer(), entry.program(), projection);
                    pass.bindGraphicsPipeline(entry.pipeline().handle());
                    pass.bindVertexBuffers(0, vertexBuffer, entry.vertexBase());
                    pass.bindFragmentSamplers(0, entry.texture(), sampler);
                    bindVertexSamplers(pass, entry.program());
                    pass.drawIndexedPrimitives(entry.count(), 1, entry.firstIndex(), 0, 0);
                    drawn++;
                } catch (Throwable t) {
                    // One batch the GUI pass cannot describe — a screen's block, a
                    // sampler this renderer has no texture for, a format SDL cannot
                    // bind — is one batch, not the frame and not the window. Opening the
                    // inventory drew pipelines the HUD never uses and took the whole
                    // renderer down; this is the same lesson as the entity format.
                    lastSkippedPipeline++;
                    if (skippedDraws.add(entry.program().name + " " + t)) {
                        log.warn("Thermite: GUI batch {} skipped — {}", entry.program().name,
                                String.valueOf(t));
                    }
                }
            }
            lastDrawn = drawn;
            lastVertices = vertices;
            lastIndices = indexCount;
            if (drawn > 0) {
                drawnFrames++;
            }
        } finally {
            if (created) {
                vertexBuffer.close();
                indexBuffer.close();
            }
        }
    }

    /**
     * Dims the whole frame, the way vanilla does before a screen draws on top of it.
     *
     * <p>Minecraft replaces the world with a blurred copy and then lays a dark quad over
     * it; the blur is a post-process on the game's own framebuffer, so the SDL window has
     * no way to sample it (see the note in the status doc). What is reachable is the
     * dimming, and without it a screen sits on a live, full-brightness world — the panel
     * reads correctly and everything around it is wrong. This draws that quad, in GUI
     * units, with the same projection and the same {@code core/gui} program the panel
     * uses.
     */
    void drawDim(SdlGpuRenderPass pass, int colourFormat, int width, int height)
            throws Throwable {
        Program program = programs.get(GUI);
        if (program == null) {
            return;
        }
        if (dimPipeline == null) {
            // SRC_ALPHA / ONE_MINUS_SRC_ALPHA for colour, ONE / ONE_MINUS_SRC_ALPHA for
            // alpha: the ordinary "over" blend, which is what a menu's backdrop is.
            SdlGpuGraphicsPipeline.BlendState blend = SdlGpuGraphicsPipeline.BlendState.of(
                    SDL_GPU_BLENDFACTOR_SRC_ALPHA, SDL_GPU_BLENDFACTOR_ONE_MINUS_SRC_ALPHA,
                    SDL_GPU_BLENDFACTOR_ONE, SDL_GPU_BLENDFACTOR_ONE_MINUS_SRC_ALPHA);
            dimPipeline = device.createGraphicsPipeline(SDL_GPU_PRIMITIVETYPE_TRIANGLELIST,
                    colourFormat, depthFormat,
                    DIM_LAYOUT.toVertexInput(program.compiled[0].reflection().inputs()),
                    program.vs, program.fs, SDL_GPU_CULLMODE_NONE, blend,
                    /* depthWrite= */ false, /* depthTest= */ false);
        }
        float scale = Math.max(1f, Minecraft.getInstance().getWindow().getGuiScale());
        float w = width / scale;
        float h = height / scale;
        // 0.55 alpha: vanilla's menu backdrop is a dim rather than a black-out, and the
        // panel's own background is drawn opaque on top of it.
        byte[] vertices = new byte[4 * DIM_LAYOUT.pitch()];
        float[][] corners = {{0, 0}, {w, 0}, {w, h}, {0, h}};
        for (int i = 0; i < 4; i++) {
            int at = i * DIM_LAYOUT.pitch();
            for (int c = 0; c < 3; c++) {
                putFloat(vertices, at + c * 4, c < 2 ? corners[i][c] : 0f);
            }
            vertices[at + 12] = 0;
            vertices[at + 13] = 0;
            vertices[at + 14] = 0;
            vertices[at + 15] = (byte) 140;
        }
        short[] indices = {0, 1, 2, 2, 3, 0};
        SdlGpuBuffer vertexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_VERTEX, vertices.length);
        SdlGpuBuffer indexBuffer = null;
        try {
            SdlGpuUpload.bytes(device, vertexBuffer, vertices, "screen dim");
            indexBuffer = device.createBuffer(SDL_GPU_BUFFERUSAGE_INDEX,
                    indices.length * Short.BYTES);
            SdlGpuUpload.shorts(device, indexBuffer, indices, "screen dim indices");
            pushUniforms(pass.commandBuffer(), program, guiProjection());
            pass.bindGraphicsPipeline(dimPipeline.handle());
            pass.bindVertexBuffers(0, vertexBuffer, 0);
            pass.bindIndexBuffer(indexBuffer, 0, SDL_GPU_INDEXELEMENTSIZE_16BIT);
            pass.drawIndexedPrimitives(indices.length, 1, 0, 0, 0);
        } finally {
            vertexBuffer.close();
            if (indexBuffer != null) {
                indexBuffer.close();
            }
        }
    }

    private static void putFloat(byte[] target, int offset, float value) {
        int bits = Float.floatToIntBits(value);
        target[offset] = (byte) bits;
        target[offset + 1] = (byte) (bits >>> 8);
        target[offset + 2] = (byte) (bits >>> 16);
        target[offset + 3] = (byte) (bits >>> 24);
    }

    private record Packed(GuiCapture.Batch batch, Program program, SdlGpuGraphicsPipeline pipeline,
                          SdlGpuTexture texture, int vertexBase, int firstIndex, int count) {}

    /** A batch's indices as 16-bit, whichever width the game built them in. */
    private static short[] indices(Packed entry) {
        GuiCapture.Batch batch = entry.batch();
        short[] out = new short[entry.count()];
        if (batch.indices() == null) {
            // Vanilla generates (0,1,2, 2,3,0) per quad when a quad batch has no index
            // buffer; a GUI mesh always has one, but the fallback keeps a mismatch from
            // drawing garbage.
            for (int quad = 0; quad < out.length / 6; quad++) {
                int v = quad * 4;
                out[quad * 6] = (short) v;
                out[quad * 6 + 1] = (short) (v + 1);
                out[quad * 6 + 2] = (short) (v + 2);
                out[quad * 6 + 3] = (short) (v + 2);
                out[quad * 6 + 4] = (short) (v + 3);
                out[quad * 6 + 5] = (short) v;
            }
            return out;
        }
        ByteBuffer buffer = ByteBuffer.wrap(batch.indices()).order(ByteOrder.LITTLE_ENDIAN);
        if (batch.indices32()) {
            var source = buffer.asIntBuffer();
            for (int i = 0; i < out.length; i++) {
                out[i] = (short) source.get(i);
            }
        } else {
            var source = buffer.asShortBuffer();
            for (int i = 0; i < out.length; i++) {
                out[i] = source.get(i);
            }
        }
        return out;
    }

    /** FNV-1a over a mesh's bytes: cheap, and enough to notice different geometry. */
    private static long hash(byte[] bytes) {
        long hash = 0xcbf29ce484222325L;
        for (byte value : bytes) {
            hash = (hash ^ (value & 0xFF)) * 0x100000001b3L;
        }
        return hash;
    }

    /** {@code core/position_tex_color} or {@code core/rendertype_text}, by the pipeline's own name. */
    private static String programName(RenderPipeline pipeline) {
        try {
            var shader = pipeline.getVertexShader();
            if (shader == null) {
                return "";
            }
            String path = shader.getPath();
            int dot = path.lastIndexOf('.');
            return dot > 0 ? path.substring(0, dot) : path;
        } catch (Throwable t) {
            return "";
        }
    }

    /** The GUI's orthographic projection, from the game's window and GUI scale. */
    private static Matrix4f guiProjection() {
        var window = Minecraft.getInstance().getWindow();
        float scale = Math.max(1f, window.getGuiScale());
        float width = window.getWidth() / scale;
        float height = window.getHeight() / scale;
        // The game's own numbers: CachedOrthoProjectionMatrixBuffer("gui", 1000, 11000,
        // invertY = true) over the window's pixels divided by the GUI scale.
        return new Matrix4f().setOrtho(0f, width, height, 0f, GUI_Z_NEAR, GUI_Z_FAR);
    }

    /**
     * Builds (or reuses) the pipeline for one batch: the program's shaders, the batch's
     * own vertex format, and the blend equation the game's pipeline declares.
     */
    private SdlGpuGraphicsPipeline pipeline(Program program, int colourFormat,
                                            GuiCapture.Batch batch) throws Throwable {
        SdlGpuGraphicsPipeline.BlendState blend = blend(batch.pipeline());
        PipelineKey key = new PipelineKey(colourFormat, program.name, blend,
                batch.layout().describe());
        SdlGpuGraphicsPipeline existing = pipelines.get(key);
        if (existing != null) {
            return existing;
        }
        // Timed, because a pipeline built mid-frame is a shader compile on the render thread:
        // the first frame that opens a screen pays for every pipeline the HUD never used. The
        // number decides whether pre-warming is worth its startup cost, rather than assuming it.
        long started = System.nanoTime();
        SdlGpuGraphicsPipeline created = device.createGraphicsPipeline(
                SDL_GPU_PRIMITIVETYPE_TRIANGLELIST, colourFormat, depthFormat,
                batch.layout().toVertexInput(program.compiled[0].reflection().inputs()),
                program.vs, program.fs, SDL_GPU_CULLMODE_NONE, blend,
                /* depthWrite= */ false, /* depthTest= */ false);
        long tookMillis = (System.nanoTime() - started) / 1_000_000L;
        if (tookMillis >= 4) {
            log.warn("Thermite: GUI pipeline {} built in {} ms mid-frame", program.name,
                    tookMillis);
        } else {
            log.info("Thermite: GUI pipeline {} built in {} ms", program.name, tookMillis);
        }
        pipelines.put(key, created);
        return created;
    }

    /**
     * The SDL blend equation for the game's own {@code BlendFunction}, or {@code null}
     * when the pipeline does not blend.
     *
     * <p>Mapped factor by factor rather than by matching known functions: the HUD alone
     * uses four, and the next screen will use ones this has never seen.
     */
    private SdlGpuGraphicsPipeline.BlendState blend(RenderPipeline pipeline) {
        try {
            Optional<BlendFunction> function = pipeline.getBlendFunction();
            if (function.isEmpty()) {
                return null;
            }
            BlendFunction blend = function.get();
            return SdlGpuGraphicsPipeline.BlendState.of(factor(blend.sourceColor().name()),
                    factor(blend.destColor().name()),
                    factor(blend.sourceAlpha().name()),
                    factor(blend.destAlpha().name()));
        } catch (Throwable t) {
            warnOnce(pipeline.hashCode(), "blend state: " + t);
            return null;
        }
    }

    /** {@code SourceFactor}/{@code DestFactor} to {@code SDL_GPUBlendFactor}, by name. */
    private static int factor(String name) {
        return switch (name) {
            case "ZERO" -> SDL_GPU_BLENDFACTOR_ZERO;
            case "ONE" -> SDL_GPU_BLENDFACTOR_ONE;
            case "SRC_COLOR" -> SDL_GPU_BLENDFACTOR_SRC_COLOR;
            case "ONE_MINUS_SRC_COLOR" -> SDL_GPU_BLENDFACTOR_ONE_MINUS_SRC_COLOR;
            case "DST_COLOR" -> SDL_GPU_BLENDFACTOR_DST_COLOR;
            case "ONE_MINUS_DST_COLOR" -> SDL_GPU_BLENDFACTOR_ONE_MINUS_DST_COLOR;
            case "SRC_ALPHA" -> SDL_GPU_BLENDFACTOR_SRC_ALPHA;
            case "ONE_MINUS_SRC_ALPHA" -> SDL_GPU_BLENDFACTOR_ONE_MINUS_SRC_ALPHA;
            case "DST_ALPHA" -> SDL_GPU_BLENDFACTOR_DST_ALPHA;
            case "ONE_MINUS_DST_ALPHA" -> SDL_GPU_BLENDFACTOR_ONE_MINUS_DST_ALPHA;
            case "SRC_ALPHA_SATURATE" -> SDL_GPU_BLENDFACTOR_SRC_ALPHA_SATURATE;
            // Constant blend colours are set per pass with SDL_SetGPUBlendConstants, which
            // this renderer does not call; drawing with them would be a guess.
            default -> throw new IllegalStateException("no SDL blend factor for " + name);
        };
    }

    /**
     * Pushes a program's uniform blocks — once per distinct block layout per frame.
     *
     * <p>Both of the HUD's programs declare the same two blocks in the same slots with the
     * same values, so the second program's push would be a duplicate. Pushes are counted
     * per (stage, slot) per command buffer and only four take effect, so the duplicate is
     * skipped and the count is reported; a program with a different layout pushes its own.
     */
    private void pushUniforms(SdlGpuCommandBuffer cmdbuf, Program program, Matrix4f projection)
            throws Throwable {
        // The layout, not the program: every GUI program's blocks are filled from the same
        // numbers (one projection, one translate), so a second program that declares the
        // same blocks in the same slots needs no push at all. Keying on the program name
        // made each one push again, which is how a screen with three programs reached ten
        // pushes into one slot on the way to the ceiling.
        StringBuilder signature = new StringBuilder();
        for (int stage = 0; stage < 2; stage++) {
            signature.append(stage == 0 ? 'v' : 'f');
            signature.append(program.compiled[stage].uniformBlocks());
        }
        String layout = signature.toString();
        if (layout.equals(pushedLayout)) {
            skippedPushes++;
            return;
        }
        try (Arena arena = Arena.ofConfined()) {
            for (int stage = 0; stage < 2; stage++) {
                List<String> blocks = program.compiled[stage].uniformBlocks();
                for (int slot = 0; slot < blocks.size(); slot++) {
                    MemorySegment data = blockData(arena, blocks.get(slot), projection);
                    if (stage == 0) {
                        cmdbuf.pushVertexUniformData(slot, data, (int) data.byteSize());
                    } else {
                        cmdbuf.pushFragmentUniformData(slot, data, (int) data.byteSize());
                    }
                    pushes++;
                    // The frame's push budget is shared with the world pass, which runs in
                    // the same command buffer: count into the same place it does.
                    WholeViewScene.countPush(stage, slot);
                }
            }
        }
        pushedLayout = layout;
    }

    /**
     * The GUI's uniform data, by block name.
     *
     * <p>Only the three blocks the HUD's programs declare are known; anything else is an
     * error rather than a silently wrong matrix.
     */
    private static MemorySegment blockData(Arena arena, String block, Matrix4f projection) {
        switch (block) {
            case "Projection" -> {
                MemorySegment data = arena.allocate(64);
                float[] matrix = new float[16];
                projection.get(matrix);
                for (int i = 0; i < 16; i++) {
                    data.set(ValueLayout.JAVA_FLOAT, i * 4L, matrix[i]);
                }
                return data;
            }
            case "DynamicTransforms" -> {
                MemorySegment data = arena.allocate(160);
                float[] modelView = new float[16];
                new Matrix4f().translate(0f, 0f, GUI_Z).get(modelView);
                writeMatrix(data, 0, modelView);
                data.set(ValueLayout.JAVA_FLOAT, 64, 1f);    // ColorModulator
                data.set(ValueLayout.JAVA_FLOAT, 68, 1f);
                data.set(ValueLayout.JAVA_FLOAT, 72, 1f);
                data.set(ValueLayout.JAVA_FLOAT, 76, 1f);
                writeMatrix(data, 96, WholeViewScene.IDENTITY);   // TextureMat
                return data;
            }
            case "Fog" -> {
                // FogMode.NONE: the empty block. apply_fog mixes by fogValue * FogColor.a,
                // so alpha 0 turns it off and the screen-space distances never matter.
                MemorySegment data = arena.allocate(64);
                for (int i = 0; i < 4; i++) {
                    data.set(ValueLayout.JAVA_FLOAT, i * 4L, 0f);
                }
                for (int i = 4; i < 10; i++) {
                    data.set(ValueLayout.JAVA_FLOAT, i * 4L, Float.MAX_VALUE);
                }
                return data;
            }
            default -> throw new IllegalStateException("no GUI uniform data for block " + block);
        }
    }

    /**
     * Writes a column-major matrix into a std140 block, which is the order both JOML's
     * {@code get(float[])} and the shaders use.
     */
    private static void writeMatrix(MemorySegment data, long offset, float[] matrix) {
        for (int i = 0; i < 16; i++) {
            data.set(ValueLayout.JAVA_FLOAT, offset + i * 4L, matrix[i]);
        }
    }

    /** Binds the vertex-stage samplers the compiled program declares, by name. */
    private void bindVertexSamplers(SdlGpuRenderPass pass, Program program) throws Throwable {
        List<String> names = program.compiled[0].samplers();
        if (names.isEmpty()) {
            return;
        }
        SdlGpuRenderPass.TextureSamplerBinding[] bindings =
                new SdlGpuRenderPass.TextureSamplerBinding[names.size()];
        for (int slot = 0; slot < names.size(); slot++) {
            String name = names.get(slot);
            if (!name.equals("Sampler2")) {
                throw new IllegalStateException("GUI vertex sampler " + name
                        + " has no texture in this renderer");
            }
            bindings[slot] = new SdlGpuRenderPass.TextureSamplerBinding(lightmap, sampler);
        }
        pass.bindVertexSamplers(0, bindings);
    }

    /**
     * The SDL texture for a GUI texture, dumping it through the game's own
     * {@code TextureUtil.writeAsPNG} the first time it is seen.
     *
     * <p>The font atlas and the item atlas only exist as GPU textures — the first is
     * baked from glyphs, the second rendered by {@code GuiRenderer} at the current GUI
     * scale — so there is no file to read. The dump is asynchronous (it copies on the
     * GPU and writes from a completion callback), which is why this returns {@code null}
     * until the PNG appears and the mesh that needed it is skipped and counted.
     */
    private SdlGpuTexture texture(GpuTexture source, long meshHash) throws Throwable {
        if (source == null) {
            return null;
        }
        Uploaded uploaded = textures.get(source);
        long now = System.nanoTime();
        if (uploaded != null && uploaded.meshHash() == meshHash
                && now - uploaded.nanos() < MAX_AGE_NANOS) {
            return uploaded.texture();
        }
        if (failedTextures.contains(source)) {
            return uploaded == null ? null : uploaded.texture();
        }
        Pending pending = candidates.get(source);
        int frames = pending != null && pending.meshHash() == meshHash
                ? pending.frames() + 1 : 1;
        candidates.put(source, new Pending(meshHash, frames));
        if (uploaded != null && (frames < STABLE_FRAMES
                || now - uploaded.nanos() < MIN_INTERVAL_NANOS)) {
            // A change that came too soon after the last read, or one that has not held
            // still yet. The copy already bound is what the frame draws with.
            return uploaded.texture();
        }
        // Ask for a fresh copy. The work itself happens on the tick, between frames: the
        // dump is a GL operation on Minecraft's own context, and running it from inside a
        // frame is what made the game's window flash every time a screen's text changed.
        requested.put(source, meshHash);
        return uploaded == null ? null : uploaded.texture();
    }

    /**
     * Reads the game's GUI textures whose content changed, between frames.
     *
     * <p>Called from the client tick, never from the frame. {@code TextureUtil.writeAsPNG}
     * runs on Minecraft's own GL context — it binds and unbinds textures and framebuffers
     * — so calling it from this renderer's frame, after the game has drawn and before it
     * presents, was leaving the game's window showing whatever the dump had left bound.
     * That is the flash that came with every GUI update: it is not a bug in the SDL
     * drawing, it is a GL call made at a point where nothing owned the GL state.
     */
    /**
     * PNG dumps started since the process began, counted for the slow-frame line.
     *
     * <p>Each one is a GL readback plus a PNG encode and decode on the render thread - 0.3-9.5 ms
     * measured per texture - so a frame that took 15 ms with one of these in it has its cause,
     * and a frame that took 15 ms without one does not.
     */
    private int dumps;

    int dumps() {
        return dumps;
    }

    void serviceTextures() {
        if (requested.isEmpty()) {
            return;
        }
        for (Map.Entry<GpuTexture, Long> entry : List.copyOf(requested.entrySet())) {
            GpuTexture source = entry.getKey();
            try {
                Path dir = pendingDumps.get(source);
                if (dir == null) {
                    Path created = Files.createTempDirectory("thermite-gui-texture");
                    dumps++;
                    TextureUtil.writeAsPNG(created, name(source), source, 0,
                            IntUnaryOperator.identity());
                    pendingDumps.put(source, created);
                    continue;   // the PNG is written on a completion callback
                }
                Optional<Path> png = firstPng(dir);
                if (png.isEmpty()) {
                    continue;   // still in flight; the copy in use stays bound
                }
                try (NativeImage image = NativeImage.read(Files.newInputStream(png.get()))) {
                    long readStarted = System.nanoTime();
                    SdlGpuTexture fresh = upload(image, name(source));
                    pendingDumps.remove(source);
                    requested.remove(source);
                    long readNanos = System.nanoTime() - readStarted;
                    Uploaded uploaded = textures.put(source,
                            new Uploaded(fresh, System.nanoTime(), entry.getValue()));
                    if (uploaded != null) {
                        // Releasing a texture an in-flight command buffer reads is what
                        // SDL_GPU defers until that submission completes; the entity layer
                        // relies on the same deferral for its buffers.
                        uploaded.texture().close();
                    }
                    // The whole cost of getting a texture out of the game and into this
                    // renderer: a GL readback, a PNG written to disk, a PNG decoded, and an
                    // upload. It runs on the client tick, so its milliseconds are the game's.
                    log.info("Thermite: GUI texture {} {} at {}x{}, uploaded in {} ms",
                            name(source), uploaded == null ? "uploaded" : "refreshed",
                            image.getWidth(), image.getHeight(),
                            String.format("%.1f", readNanos / 1e6));
                }
            } catch (Throwable t) {
                // One unreadable texture must not take the tick with it: the meshes that
                // need it are skipped and counted, and the reason is in the log.
                failedTextures.add(source);
                requested.remove(source);
                warnOnce(System.identityHashCode(source),
                        "texture " + name(source) + " cannot be copied out: " + t);
            }
        }
    }

    /** A texture's label, or its size when the game did not name it. */
    private static String name(GpuTexture texture) {
        String label = texture.getLabel();
        String size = texture.getWidth(0) + "x" + texture.getHeight(0);
        if (label == null || label.isBlank()) {
            return "gui-" + size;
        }
        return label.replaceAll("[^A-Za-z0-9._-]", "_") + "-" + size;
    }

    private SdlGpuTexture upload(NativeImage image, String name) throws Throwable {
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
                rgba[i + 3] = (byte) ((packed >>> 24) & 0xFF);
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

    private void warnOnce(int key, String why) {
        long now = System.nanoTime();
        Long last = warnedAbout.get(key);
        if (last != null && now - last < 10_000_000_000L) {
            return;
        }
        warnedAbout.put(key, now);
        log.warn("Thermite: GUI draw skipped — {}", why);
    }

    /** One line for the progress report: what the HUD cost this frame. */
    String describe() {
        return String.format("%d/%d meshes, %d vertices, %d draws, %d textures, %d without a "
                        + "program, %d without a pipeline, %d without a texture, %d frames "
                        + "drawn, %d coalesced, pushes %d (+%d matching layouts)",
                lastDrawn, lastCaptured, lastVertices, lastDrawn, textures.size(),
                lastSkippedProgram, lastSkippedPipeline, lastSkippedTexture, drawnFrames,
                GuiCapture.coalesced(), pushes, skippedPushes);
    }

    /** A vertex scratch array of at least {@code bytes}, reused across frames. */
    private byte[] scratch(int bytes) {
        if (scratchVertices.length < bytes) {
            int size = Math.max(1 << 14, Integer.highestOneBit(Math.max(1, bytes)) * 2);
            scratchVertices = new byte[size];
        }
        return scratchVertices;
    }

    private short[] scratchIndices(int count) {
        if (scratchIndices.length < count) {
            int size = Math.max(1 << 12, Integer.highestOneBit(Math.max(1, count)) * 2);
            scratchIndices = new short[size];
        }
        return scratchIndices;
    }

    /** The vertex arena, grown when a frame needs more; the old one is released by SDL_GPU. */
    private SdlGpuBuffer vertexArena(int needed) throws Throwable {
        if (vertexArena == null || vertexArenaBytes < needed) {
            int bytes = Math.max(1 << 18, Integer.highestOneBit(Math.max(1, needed)) * 2);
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
            int bytes = Math.max(1 << 17, Integer.highestOneBit(Math.max(1, needed)) * 2);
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
        for (SdlGpuGraphicsPipeline pipeline : pipelines.values()) {
            pipeline.close();
        }
        pipelines.clear();
        for (Program program : programs.values()) {
            program.close();
        }
        programs.clear();
        for (Uploaded texture : textures.values()) {
            texture.texture().close();
        }
        textures.clear();
    }
}
