package dev.thermite.client.bgfx;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.thermite.client.bgfx.ffm.BgfxNative;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.Collection;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.function.Supplier;

/**
 * A single render pass, translated one-for-one into bgfx view 0.
 *
 * <p>bgfx has no deferred command list: {@code bgfx_set_*} and {@code bgfx_submit}
 * are themselves the submission, ordered into the current view. So every vanilla
 * call on this interface is forwarded to bgfx as it arrives, and {@link #close()}
 * only has to make sure a view was actually touched (a clear with no draw still
 * has to be executed at {@code bgfx_frame}).
 *
 * <h2>Uniform model</h2>
 *
 * <p>Vanilla calls {@code setUniform("DynamicTransforms", slice)} with a
 * <em>whole block</em>, but bgfx binds uniforms per member, so the block name is
 * expanded through {@link BgfxPipelineResolver.Program#uniformBlocks()} into its
 * members. Each member's bytes are copied out of the slice at its std140 offset
 * (the sidecar's {@code blockOffset}) and handed to {@code bgfx_set_uniform} with
 * the pre-created handle. bgfx then places them at the Metal-reflected offset
 * inside {@code _mtl_u}; we never compute that offset ourselves.
 *
 * <p>Every draw resets uniform state (bgfx {@code discard} on submit with
 * {@code BGFX_DISCARD_ALL}), so the same block is re-set for each draw that needs
 * it — which is why the uniforms bound so far are tracked per pass and replayed
 * on every {@code drawIndexed}.
 */
public final class BgfxRenderPass implements RenderPass {

    private static final Logger LOG = LoggerFactory.getLogger("thermite/pass");

    /** BGFX_DISCARD_* bits. */
    private static final int DISCARD_ALL = 0xff;

    /**
     * {@code UINT32_MAX} as bgfx's "no upper bound" vertex count.
     *
     * <p>{@code bgfx_set_dynamic_vertex_buffer} clamps internally:
     * {@code min(dvb.m_numVertices - startVertex, numVertices)}. Passing the
     * maximum therefore means "to the end of the allocation", which is what an
     * arena range needs when the caller only knows the index count.
     */
    private static final int VERTEX_COUNT_UNBOUNDED = 0xffffffff;

    private final BgfxDevice device;
    private final Supplier<String> label;
    private final OptionalInt clearColor;
    private final OptionalDouble clearDepth;

    /**
     * The colour texture this pass renders into, or null for the backbuffer.
     *
     * <p>Vanilla records every pass against a {@code GpuTextureView}: the main
     * target (label {@code Main...}) is the visible backbuffer, while anything else
     * (the lightmap, post targets) is an offscreen texture that must be rendered to
     * and then sampled. Ignoring this — always rendering to the backbuffer — was
     * why the lightmap never got content (black text) and its quad leaked onto the
     * title screen.
     */
    private final GpuTextureView colorAttachment;

    /**
     * The depth attachment this pass renders into, or null.
     *
     * <p>Vanilla passes this separately from the colour target because a
     * framebuffer can reuse one depth buffer across several colour passes, and
     * the world pass relies on that. Discarding it (as this class used to) leaves
     * every depth-tested pipeline running without a depth buffer.
     */
    private final GpuTextureView depthAttachment;

    /** bgfx view this pass submits to; {@link BgfxContext#VIEW_MAIN} for the backbuffer. */
    private final int view;

    /** Frame buffer to bind for this view; 0xffff selects the backbuffer. */
    private final int frameBufferHandle;

    /** Width/height in pixels of this pass's target (backbuffer or offscreen texture). */
    private final int targetWidth;
    private final int targetHeight;

    private boolean closed;

    /** The resolved program for the pipeline last passed to {@link #setPipeline}. */
    private BgfxPipelineResolver.Program program;

    /**
     * Uniform blocks set since the last draw, keyed by block name.
     *
     * <p>Deferred rather than expanded on the spot: vanilla calls
     * {@code bindDefaultUniforms} (Projection, Fog, Globals, Lighting, and often
     * DynamicTransforms) <em>before</em> the first {@code setPipeline}, at which
     * point no program is resolved and there is nothing to expand a block into. The
     * raw block is captured here and expanded into bgfx uniforms at draw time,
     * after the pipeline is bound.
     */
    private final java.util.Map<String, byte[]> pendingUniformBlocks = new java.util.LinkedHashMap<>();

    /** Samplers bound since the last draw: name → view. */
    private final java.util.Map<String, GpuTextureView> textures = new java.util.LinkedHashMap<>();
    private final java.util.Map<String, GpuSampler> samplers = new java.util.LinkedHashMap<>();

    /** Buffers bound since the last draw. */
    private BgfxBuffer vertexBuffer;
    private BgfxBuffer indexBuffer;
    private VertexFormat.IndexType indexType;

    /** Scissor state; -1 means "disabled". */
    private int scissorX = -1, scissorY = -1, scissorW, scissorH;

    /** Accumulated state mask from the current pipeline, for {@code bgfx_set_state}. */
    private long state;

    /** Draws submitted, and draws dropped for want of a program or a buffer. */
    private int drawsSubmitted;
    private int drawsDropped;

    /** Per-draw lines for the one traced frame; empty unless tracing. */
    private final java.util.List<String> trace = new java.util.ArrayList<>();

    /**
     * Frame number whose draws are logged in full, or -1.
     *
     * <p>{@code -Dthermite.traceFrame=N} sets this. A per-draw trace is the only
     * way to see which draws reached the presented frame and with what state; the
     * periodic frame counters cannot say that.
     */
    private static final long TRACE_FRAME = Long.getLong("thermite.traceFrame", -1);

    BgfxRenderPass(BgfxDevice device, Supplier<String> label,
                   GpuTextureView colorAttachment,
                   OptionalInt clearColor,
                   GpuTextureView depthAttachment, OptionalDouble clearDepth) {
        this.device = device;
        this.label = label;
        this.clearColor = clearColor;
        this.clearDepth = clearDepth;
        this.colorAttachment = colorAttachment;
        this.depthAttachment = depthAttachment;

        // Diagnostic: sprite atlases are assembled once (CPU upload / first-fill)
        // and afterwards only overlaid by the "Animate" pass, which must NOT clear
        // or every static sprite is erased and only animated ones survive — which
        // presents as buttons missing while text still renders. Record whether any
        // atlas-directed pass carries a clear so this can be confirmed from a log.
        if (Boolean.getBoolean("thermite.textureTrace")) {
            String target = labelOf(colorAttachment);
            if (target.contains("atlas/")) {
                System.out.printf("atlas pass '%s' -> '%s' clearColor=%s clearDepth=%s%n",
                        safeLabel(label), target,
                        clearColor.isPresent()
                                ? String.format("0x%08x", clearColor.getAsInt()) : "none",
                        clearDepth);
            }
        }

        // Routing. Vanilla does not draw the frame into the backbuffer directly.
        // In 1.21.11 it renders every GUI/world pass into a real render-target
        // texture labelled "Main / Color" (created with usage 15, i.e. it carries
        // USAGE_RENDER_ATTACHMENT), and then calls
        // CommandEncoder.presentTexture(mainColorView) to blit that texture onto
        // the swapchain. So "is it a render target" is the wrong test: the MAIN
        // target is one too. The distinction that matters is whether this pass
        // writes the framebuffer that will be presented (label "Main") or an
        // intermediate that is sampled later (the lightmap, post-processing).
        //
        // The Main target draws straight into the backbuffer, which is exactly the
        // framebuffer presentTexture would blit it to; presentTexture is therefore
        // a no-op and the two paths agree. Everything else needs its own
        // framebuffer so it can be rendered and then sampled.
        boolean isMain = isMainTarget(colorAttachment);
        boolean offscreen = !isMain
                && colorAttachment != null
                && colorAttachment.texture() instanceof BgfxTexture t
                && t.isRenderTarget();
        if (offscreen) {
            BgfxTexture t = (BgfxTexture) colorAttachment.texture();
            this.view = BgfxContext.allocView();
            // The depth attachment has to reach the frame buffer, not just the
            // clear: a pass that declares a depth target and does not get one is
            // rendered with no depth test at all, which for the world means every
            // triangle paints in submission order.
            this.frameBufferHandle = t.frameBuffer(depthHandle());
            this.targetWidth = t.getWidth(0);
            this.targetHeight = t.getHeight(0);
            if (clearDepth.isPresent() && depthAttachment == null) {
                LOG.warn("pass '{}' asks for a depth clear but supplies no depth "
                        + "attachment; the clear will be ignored", label.get());
            }
        } else {
            this.view = BgfxContext.VIEW_MAIN;
            this.frameBufferHandle = BgfxNative.backbufferHandle();
            this.targetWidth = BgfxContext.backbufferWidth();
            this.targetHeight = BgfxContext.backbufferHeight();
        }
    }

    /**
     * The bgfx handle of the depth attachment, or 0xffff when this pass has none.
     *
     * <p>The backbuffer's depth comes from bgfx itself, so a pass targeting it
     * never needs an explicit depth texture; only offscreen passes do.
     */
    private int depthHandle() {
        if (depthAttachment == null) return 0xffff;
        if (!(depthAttachment.texture() instanceof BgfxTexture t)) return 0xffff;
        int h = t.handle();
        return h == 0 ? 0xffff : h;
    }

    /** True when {@code view} is vanilla's main framebuffer that gets presented. */
    private static boolean isMainTarget(GpuTextureView view) {
        if (view == null || view.texture() == null) return true;
        try {
            String label = view.texture().getLabel();
            return label != null && label.startsWith("Main");
        } catch (RuntimeException ignored) {
            return true;
        }
    }

    /** True when this pass renders into a sprite atlas page. */
    private boolean isAtlasPass() {
        return labelOf(colorAttachment).contains("atlas/");
    }

    /**
     * Whether to negate the Y row of each sprite-fill projection.
     *
     * <p>On by default; {@code -Dthermite.noFlipSpriteY=true} disables it for
     * bisecting.
     *
     * <p>Vanilla fills sprite atlases (gui.png, blocks.png, particles.png — every
     * page stitched by {@code SpriteLoader}) by drawing one quad per sprite into
     * an offscreen render target, with a projection that maps the atlas's top-left
     * origin to the top of the target. Read back, though, the target comes out
     * vertically mirrored: the GUI atlas's content lands at rows 470..1023 of 1024
     * — the reflection of 0..553 — while the CPU-uploaded font atlas reads back
     * correctly top-anchored. So the fill pass genuinely writes the atlas upside
     * down, and every consumer's UVs then land in the untouched half and are
     * discarded by the shader's {@code if (alpha == 0) discard}. That is why
     * buttons and icons were invisible while text still rendered.
     *
     * <p>Reflecting the projection reverses triangle winding, so the quads are
     * culled and the atlas comes back empty — which is exactly what the first
     * attempt at this did. The two have to move together: reflect the projection
     * and disable culling on the same passes (see {@link #applyStateAndBindings}).
     * Culling axis-aligned full-cover quads has no visual effect anyway.
     */
    private static final boolean FLIP_ATLAS = !Boolean.getBoolean("thermite.noFlipSpriteY");

    private static boolean tracing() {
        return BgfxContext.framesPresented() == TRACE_FRAME;
    }

    /** Renders a pass-label supplier defensively, since it may throw. */
    private static String safeLabel(Supplier<String> s) {
        if (s == null) return "null";
        try {
            return String.valueOf(s.get());
        } catch (RuntimeException e) {
            return "?";
        }
    }

    /** The texture label behind a view, or a placeholder when there is none. */
    private static String labelOf(GpuTextureView view) {
        if (view == null) return "null";
        if (view.texture() == null) return "texNull";
        try {
            return String.valueOf(view.texture().getLabel());
        } catch (RuntimeException e) {
            return "?";
        }
    }

    // ---------------------------------------------------------------- debug

    @Override
    public void pushDebugGroup(Supplier<String> label) {
        BgfxNative.setMarker(label.get());
    }

    @Override
    public void popDebugGroup() {
        // bgfx has no marker stack; markers are one-shot annotations.
    }

    // ---------------------------------------------------------------- state

    @Override
    public void setPipeline(RenderPipeline pipeline) {
        program = BgfxPipelineResolver.resolve(pipeline);
        if (program == null) {
            // Reported once per pipeline, not per draw: a pass resolves its
            // pipeline on every frame and a per-frame warning buries the log. The
            // summary at frame exit says how many draws were lost.
            if (unresolvedPipelines.add(String.valueOf(pipeline.getLocation()))) {
                LOG.warn("no bgfx program for pipeline {}; draws in this pass are skipped",
                        pipeline.getLocation());
            }
            return;
        }
        state = BgfxState.of(pipeline);
    }

    /**
     * Pipelines that failed to resolve, reported once each.
     *
     * <p>Static because resolution is global: the same pipeline is requested by
     * every pass of every frame, and the interesting fact is the first failure.
     */
    private static final java.util.Set<String> unresolvedPipelines =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    /** Pipeline location strings that have no bgfx program, in first-seen order. */
    static java.util.Set<String> unresolved() {
        return java.util.Collections.unmodifiableSet(unresolvedPipelines);
    }

    @Override
    public void bindTexture(String name, GpuTextureView view, GpuSampler sampler) {
        if (view == null) {
            textures.remove(name);
            samplers.remove(name);
            return;
        }
        textures.put(name, view);
        samplers.put(name, sampler);
    }

    @Override
    public void setUniform(String name, GpuBuffer buffer) {
        setUniform(name, buffer.slice());
    }

    /**
     * Captures a vanilla uniform <em>block</em> for the next draw.
     *
     * <p>Deferred, not expanded now: vanilla calls this before {@code setPipeline}
     * for the default uniforms, and expansion needs the resolved program. The raw
     * per-block std140 bytes are copied here (the source buffer may be rewritten
     * before the draw) and expanded at draw time.
     */
    @Override
    public void setUniform(String name, GpuBufferSlice slice) {
        if (!(slice.buffer() instanceof BgfxBuffer buffer) || buffer.staging == null) return;
        int base = (int) slice.offset();
        int length = (int) slice.length();
        if (Boolean.getBoolean("thermite.textureTrace") && "SpriteAnimationInfo".equals(name)) {
            System.out.printf("uniform %s slice len=%d offset=%d%n", name, length, base);
        }
        if (length <= 0) return;
        if (base + length > buffer.staging.capacity()) {
            length = Math.max(0, buffer.staging.capacity() - base);
        }
        if (length <= 0) return;
        byte[] bytes = new byte[length];
        java.nio.ByteBuffer src = buffer.staging.duplicate();
        src.position(base);
        src.get(bytes);
        pendingUniformBlocks.put(name, bytes);
    }

    @Override
    public void enableScissor(int x, int y, int width, int height) {
        scissorX = x;
        scissorY = y;
        scissorW = width;
        scissorH = height;
    }

    @Override
    public void disableScissor() {
        scissorX = -1;
    }

    // ---------------------------------------------------------------- geometry

    @Override
    public void setVertexBuffer(int slot, GpuBuffer buffer) {
        if (buffer instanceof BgfxBuffer b) {
            vertexBuffer = b;
        }
    }

    @Override
    public void setIndexBuffer(GpuBuffer buffer, VertexFormat.IndexType type) {
        if (buffer instanceof BgfxBuffer b) {
            indexBuffer = b;
            indexType = type;
        }
    }

    /**
     * Records an indexed draw.
     *
     * <p>The parameter order is Mojang's, and it is <em>not</em> the obvious one:
     * {@code drawIndexed(baseVertex, firstIndex, indexCount, instanceCount)}. Read
     * off the GL backend's {@code drawFromBuffers}, whose {@code _drawElements}
     * call takes count = the third argument, first-index = the second, and the
     * {@code glDrawElementsBaseVertex} base-vertex = the first. GuiRenderer passes
     * {@code (baseVertex, 0, indexCount, 1)}, which only lines up under this
     * ordering. Treating them as (indexCount, instanceCount, firstIndex,
     * baseVertex) — the naive reading — binds an empty index range and the draw
     * silently paints nothing.
     */
    @Override
    public void drawIndexed(int baseVertex, int firstIndex, int indexCount, int instanceCount) {
        if (program == null || indexCount <= 0) {
            drawsDropped++;
            if (tracing()) trace.add("drop drawIndexed idx=" + indexCount + " prog=" + program);
            return;
        }
        flushDraw(indexCount, firstIndex, baseVertex);
    }

    @Override
    public <T> void drawMultipleIndexed(Collection<Draw<T>> draws,
                                        GpuBuffer indexBuffer,
                                        VertexFormat.IndexType indexType,
                                        Collection<String> uniforms,
                                        T uniformOwner) {
        if (program == null) return;
        if (indexBuffer instanceof BgfxBuffer b) {
            this.indexBuffer = b;
            this.indexType = indexType;
        }
        for (Draw<T> draw : draws) {
            if (draw.vertexBuffer() instanceof BgfxBuffer vb) {
                vertexBuffer = vb;
            }
            if (draw.uniformUploaderConsumer() != null) {
                // Vanilla's per-draw uniform uploader writes into the slice before
                // the draw; our setUniform reads the buffer directly, so nothing
                // extra is needed here.
                draw.uniformUploaderConsumer().accept(uniformOwner,
                        (n, s) -> setUniform(n, s));
            }
            flushDraw(draw.indexCount(), draw.firstIndex(), 0);
        }
    }

    /**
     * Records a non-indexed draw: {@code draw(firstVertex, vertexCount)}.
     *
     * <p>The parameter order is again not the suggestive one. The GL backend's
     * {@code draw(a, b)} ends in {@code _drawArrays(mode, a, b)}, and
     * {@code _drawArrays} forwards straight to {@code glDrawArrays(mode, first, count)}.
     * So {@code a} is the first vertex and {@code b} the vertex count.
     *
     * <p>Two shapes arrive here. Buffered geometry binds a vertex stream and draws
     * a sub-range of it, which maps onto {@code bgfx_set_vertex_buffer}'s start and
     * count. <b>Procedural</b> geometry binds no stream at all and synthesises its
     * vertices from {@code gl_VertexID} in the shader — which is how vanilla fills
     * the GUI atlas: {@code animate_sprite_blit} draws one six-vertex quad per
     * sprite into the atlas render target, sampling the sprite's own texture. bgfx
     * expresses that with {@code setVertexCount}, not {@code setVertexBuffer}
     * (its {@code setVertexCount} asserts that no stream is already set, and sets
     * the stream mask to "none"), after which the Metal backend issues
     * {@code drawPrimitives(type, 0, numVertices, numInstances)}.
     *
     * <p>Bailing out when {@code vertexBuffer == null} — as an earlier revision
     * did — silently dropped every atlas blit, so the whole GUI atlas stayed black
     * and every button and sprite drawn from it rendered black, while the title
     * wordmark (uploaded directly, not blitted into an atlas) still appeared.
     */
    @Override
    public void draw(int firstVertex, int vertexCount) {
        if (program == null || vertexCount <= 0) {
            drawsDropped++;
            if (tracing()) trace.add("drop draw count=" + vertexCount + " prog=" + program);
            return;
        }

        if (vertexBuffer != null) {
            vertexBuffer.uploadVertex(program.vbLayout());
            if (!vertexBuffer.uploaded || !vertexBuffer.hasHandle()) {
                // Same guard as bindVertexBuffer: a rejected allocation must drop
                // the draw rather than leave a stale stream bound.
                drawsDropped++;
                if (tracing()) trace.add("drop draw: vertex upload failed");
                return;
            }
            if (vertexBuffer.arenaBacked()) {
                vertexBuffer.bindArenaVertex(firstVertex, vertexCount, program.vbLayout());
            } else {
                vertexBuffer.bindOwnedVertex(firstVertex, vertexCount);
            }
        } else {
            // Procedural draw: no stream, the shader builds geometry from the
            // vertex id. bgfx's drawPrimitives always starts at vertex 0, so the
            // first-vertex offset cannot be expressed here; vanilla's procedural
            // passes all use 0.
            BgfxNative.setVertexCount(vertexCount);
        }
        applyStateAndBindings();
        submit();
        drawsSubmitted++;
        traceAtlasFill(firstVertex, vertexCount);
        if (tracing()) {
            trace.add("draw first=" + firstVertex + " count=" + vertexCount
                    + " prog=" + program.handle()
                    + (vertexBuffer != null ? " vb" : " procedural")
                    + " tex=" + textures.keySet()
                    + " blocks=" + pendingUniformBlocks.keySet()
                    + " state=0x" + Long.toHexString(state)
                    + " view=" + view + " fb=0x" + Integer.toHexString(frameBufferHandle)
                    + " depth=" + (depthAttachment != null
                            ? depthAttachment.texture().getLabel() : "null")
                    + " scissor=" + (scissorX < 0 ? "off" : scissorX + "," + scissorY
                            + " " + scissorW + "x" + scissorH));
        }
    }

    /**
     * Logs the first few atlas-fill draws, when {@code -Dthermite.textureTrace} is on.
     *
     * <p>Atlas pages are filled by a procedural blit into an offscreen render
     * target, not by a CPU upload — {@code SpriteLoader} creates one render pass
     * per page and draws six vertices per sprite. If that draw is dropped, or
     * lands in the wrong view, the atlas stays at its clear colour and every
     * widget sampled from it (button backgrounds, panels, icons) draws black while
     * text — which samples a directly uploaded font atlas — still appears.
     *
     * <p>Kept as a permanent diagnostic because the failure is silent: nothing
     * reports an error, the draws simply have no visible effect.
     */
    private void traceAtlasFill(int firstVertex, int vertexCount) {
        if (!Boolean.getBoolean("thermite.textureTrace")) return;
        String target = labelOf(colorAttachment);
        if (!target.contains("atlas/")) return;
        int n = ATLAS_FILL_COUNT.merge(target + "|" + firstVertex, 1, Integer::sum);
        if (n != 1 && n != 2 && n != 50) return;
        System.out.printf("atlas fill %s first=%d count=%d %s prog=%d (occurrence %d)%n",
                target, firstVertex, vertexCount,
                vertexBuffer != null ? "vb" : "procedural", program.handle(), n);
    }

    /** {@code atlas|firstVertex} → number of draws seen, for the atlas-fill trace. */
    private static final java.util.Map<String, Integer> ATLAS_FILL_COUNT =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>());

    /** One-shot guard for {@code thermite.uniformDump}; keys are block/member. */
    private static final java.util.Set<String> DEBUG_DUMPED =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    private void flushDraw(int indexCount, int firstIndex, int baseVertex) {
        if (!bindVertexBuffer(baseVertex, VERTEX_COUNT_UNBOUNDED)) {
            drawsDropped++;
            if (tracing()) trace.add("drop indexed: no usable vertex stream idx=" + indexCount);
            return;
        }
        if (!bindIndexBuffer(firstIndex, indexCount)) {
            drawsDropped++;
            if (tracing()) trace.add("drop indexed: no usable index buffer idx=" + indexCount);
            return;
        }
        applyStateAndBindings();
        submit();
        drawsSubmitted++;
        if (tracing()) {
            StringBuilder tex = new StringBuilder();
            for (var e : textures.entrySet()) {
                if (tex.length() > 0) tex.append(", ");
                tex.append(e.getKey()).append('=').append(labelOf(e.getValue()));
            }
            trace.add("drawIndexed idx=" + indexCount + " first=" + firstIndex
                    + " base=" + baseVertex + " prog=" + program.handle()
                    + " tex={" + tex + "}"
                    + " blocks=" + pendingUniformBlocks.keySet()
                    + " state=0x" + Long.toHexString(state)
                    + " view=" + view + " fb=0x" + Integer.toHexString(frameBufferHandle)
                    + " depth=" + (depthAttachment != null
                            ? depthAttachment.texture().getLabel() : "null")
                    + " scissor=" + (scissorX < 0 ? "off" : scissorX + "," + scissorY
                            + " " + scissorW + "x" + scissorH));
        }
    }

    /**
     * Uploads and binds the vertex stream; false when there is nothing to draw.
     *
     * <p>{@code baseVertex} is bgfx's equivalent of {@code glDrawElementsBaseVertex}'s
     * base vertex: it shifts every index by a fixed vertex count. bgfx has no
     * separate base-vertex argument, but {@code bgfx_set_vertex_buffer}'s third
     * parameter is the starting vertex of the stream, and bgfx adds it to each
     * index exactly as the GL base-vertex does.
     *
     * <p>This is not optional for the GUI: {@code GuiRenderer} packs every quad of
     * a batch into one vertex buffer and issues one {@code drawIndexed} per quad
     * with {@code baseVertex} selecting that quad's four vertices. Ignoring it
     * makes every quad draw the first four vertices of the batch — the title
     * wordmark comes out as one stretched quad instead of its letter art.
     */
    private boolean bindVertexBuffer(int baseVertex, int numVertices) {
        if (vertexBuffer == null) return false;
        vertexBuffer.uploadVertex(program.vbLayout());
        // A rejected allocation must skip the draw, not draw with whatever stream
        // is still bound. Before this guard a failed allocation left the previous
        // pipeline's vertex stream in place, and the index buffer then connected
        // unrelated vertices — which is what spastic polygons actually were.
        if (!vertexBuffer.uploaded || !vertexBuffer.hasHandle()) return false;
        if (vertexBuffer.arenaBacked()) {
            // Arena ranges are already positioned; the section's geometry starts
            // at the range, not at vertex 0 of the slab.
            return vertexBuffer.bindArenaVertex(baseVertex, numVertices, program.vbLayout());
        }
        return vertexBuffer.bindOwnedVertex(baseVertex, numVertices);
    }

    /** Uploads and binds the index range; false when there is no index buffer. */
    private boolean bindIndexBuffer(int firstIndex, int indexCount) {
        if (indexBuffer == null) return false;
        boolean index32 = indexType == VertexFormat.IndexType.INT;
        indexBuffer.uploadIndex(index32);
        if (!indexBuffer.uploaded || !indexBuffer.hasHandle()) return false;
        return indexBuffer.bindIndex(firstIndex, indexCount);
    }

    /**
     * Applies state, scissor, texture and uniform bindings, in that order, right
     * before a submit.
     *
     * <p>Ordering matters because bgfx snapshots all of it into the draw record at
     * {@code bgfx_submit}; calling {@code set_state} after binding a texture is
     * fine, but calling it after {@code submit} would apply to the next draw.
     */
    private void applyStateAndBindings() {
        long use = Boolean.getBoolean("thermite.forceState")
                ? 0x000000000000000fL   // WRITE_RGB|WRITE_A, no depth test, no cull
                : state;
        if (FLIP_ATLAS && isAtlasPass()) {
            // The Y reflection above reverses winding; without this the sprite
            // quads are all culled and the atlas stays empty. See FLIP_ATLAS.
            use &= ~(BgfxState.CULL_CW | BgfxState.CULL_CCW);
        }
        if (Boolean.getBoolean("thermite.noCull")) {
            // Disable face culling only, leaving depth test and writes intact.
            // forceState also drops depth, which confounds any winding test, so
            // this is the clean A/B for "is the missing-face bug culling?".
            use &= ~(BgfxState.CULL_CW | BgfxState.CULL_CCW);
        }
        if (Boolean.getBoolean("thermite.invertCull")) {
            // Tests vanilla's actual triangle winding against bgfx's. bgfx's Metal
            // backend defaults front-face winding to CLOCKWISE and maps
            // CULL_CW -> setCullMode(Front), CULL_CCW -> setCullMode(Back). Vanilla
            // (GL) is front=CCW + cull back, so the GL-equivalent is CULL_CW. This
            // flip exists purely so the mapping can be measured against a running
            // build instead of assumed; see the noCull flag for the definitive test.
            if ((use & BgfxState.CULL_CW) != 0) {
                use &= ~BgfxState.CULL_CW;
                use |= BgfxState.CULL_CCW;
            } else if ((use & BgfxState.CULL_CCW) != 0) {
                use &= ~BgfxState.CULL_CCW;
                use |= BgfxState.CULL_CW;
            }
        }
        BgfxNative.setState(use, 0);

        // The scissor is applied only when vanilla set one.
        //
        // Vanilla's coordinates are in framebuffer pixels with a BOTTOM-LEFT
        // origin, not the top-left origin the old comment here assumed. The GL
        // backend proves it: GlCommandEncoder takes RenderPass.getScissorY() and
        // feeds it straight to GlStateManager._scissorBox, i.e. glScissor, whose
        // origin is bottom-left. The producer agrees — GuiRenderer.enableScissor
        // computes y as `windowHeight - rect.bottom()*guiScale`. x/width/height
        // need no conversion (all already multiplied by the GUI scale there).
        //
        // bgfx_set_scissor is the opposite: "Position y from the top corner". So
        // passing vanilla's y through unchanged mirrors every clip vertically. On
        // the Select World list that puts the clip edge at the wrong height and
        // cuts the first entry's top off. Convert the bottom edge to the top edge:
        // the rect's top in bottom-origin coords is `y + height`, which becomes
        // `targetHeight - (y + height)` in top-origin coords.
        if (scissorX >= 0 && !Boolean.getBoolean("thermite.noScissor")) {
            int top = targetHeight - scissorY - scissorH;
            BgfxNative.setScissor(scissorX, top, scissorW, scissorH);
        }

        warnOnceDepthMissing();
        bindTextures();
        bindUniforms();
    }

    /** Pipelines already warned about for lacking a depth target. */
    private static final java.util.Set<String> depthWarned =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    /**
     * Warns once per pipeline that asks for a depth test but has no depth buffer.
     *
     * <p>Neither bgfx nor Metal errors on this. The state mask carries
     * {@code DEPTH_TEST_*} bits, the frame buffer simply has no depth attachment,
     * and the driver drops the comparison — so every fragment passes and world
     * geometry paints in submission order. That looks like a z-fighting bug in the
     * geometry rather than a missing attachment, so it is worth naming explicitly.
     *
     * <p>The backbuffer always has depth (bgfx owns it), so only offscreen passes
     * can be affected.
     */
    private void warnOnceDepthMissing() {
        if (depthAttachment != null || view == BgfxContext.VIEW_MAIN) return;
        long test = state & 0x00000000000000f0L; // DEPTH_TEST_* field
        if (test == 0L) return;                  // NO_DEPTH_TEST: nothing to lose
        String key = program.handle() + ":" + (state & ~0xf0L);
        if (depthWarned.add(key)) {
            LOG.warn("pipeline 0x{} is depth-tested but pass '{}' has no depth "
                            + "attachment; every fragment will pass",
                    Integer.toHexString(program.handle()), safeLabel(label));
        }
    }

    private void bindTextures() {
        for (var e : textures.entrySet()) {
            int stage = program.samplerStage(e.getKey());
            if (stage < 0) {
                if (tracing()) trace.add("SAMPLER-DROP name=" + e.getKey()
                        + " tex=" + labelOf(e.getValue()) + " (stage<0, not in program)");
                continue;
            }
            int sampler = program.samplerHandle(e.getKey());
            if (sampler == 0xffff) {
                if (tracing()) trace.add("SAMPLER-DROP name=" + e.getKey()
                        + " tex=" + labelOf(e.getValue()) + " (no sampler handle)");
                continue;
            }
            int handle = (e.getValue() instanceof BgfxTextureView v) ? v.textureHandle() : 0;
            if (handle == 0) {
                if (tracing()) trace.add("SAMPLER-DROP name=" + e.getKey()
                        + " tex=" + labelOf(e.getValue()) + " (texture handle 0)");
                continue;
            }
            GpuSampler s = samplers.get(e.getKey());
            int flags = samplerFlags(s);
            // The sampler argument is the bgfx Sampler-typed uniform handle whose
            // name matches the shader's texture argument; bgfx asserts it is valid.
            BgfxNative.setTexture(stage, sampler, handle, flags);
            if (tracing()) trace.add("SAMPLER-BIND name=" + e.getKey() + " stage=" + stage
                    + " sampler=0x" + Integer.toHexString(sampler)
                    + " handle=0x" + Integer.toHexString(handle)
                    + " flags=0x" + Integer.toHexString(flags)
                    + " tex=" + labelOf(e.getValue()));
        }
    }

    /**
     * Expands each deferred uniform block into its members and feeds them to bgfx.
     *
     * <p>The block bytes are per-block std140 (what vanilla's {@code Std140Builder}
     * produced), so each member is read at its {@code blockOffset} inside that
     * block. bgfx then places it at the Metal-reflected offset in {@code _mtl_u}.
     *
     * <p>{@code ProjMat} is special-cased. Vanilla builds a GL-convention
     * projection with NDC depth in {@code [-1, 1]}; bgfx's Metal backend reports
     * {@code homogeneousDepth=false}, i.e. depth {@code [0, 1]}. Vanilla passes its
     * projection as an ordinary user uniform rather than through bgfx's predefined
     * {@code u_proj}, so nothing applies the difference for us. See
     * {@link #adjustProjection} for the (depth-only) conversion.
     */
    private void bindUniforms() {
        for (var blockEntry : pendingUniformBlocks.entrySet()) {
            java.util.List<BgfxPipelineResolver.UniformSlot> members =
                    program.uniformBlocks().get(blockEntry.getKey());
            if (members == null) continue; // block not present in this program
            byte[] block = blockEntry.getValue();

            // Write in declaration (offset) order, not map order.
            //
            // Every bgfx_set_uniform call writes `vec4s * 16` bytes, and a scalar
            // member's vec4 count is 1 — so setting UPadding at offset 128 also
            // writes offsets 132..143, covering VPadding (132) and MipMapLevel
            // (136). That is harmless only if the later members are written
            // *afterwards*. `uniformBlocks` is built from a HashMap, so iteration
            // order is arbitrary: when a scalar is emitted before its predecessor
            // in the struct, the earlier write silently overwrites it with zeros.
            // For SpriteAnimationInfo that corrupts the sprite blit's UV padding,
            // which is exactly the "atlas renders black" symptom. Sorting by
            // blockOffset makes the clobbering order deterministic and correct:
            // each member's trailing overshoot is then rewritten by the members
            // that follow it.
            members = new java.util.ArrayList<>(members);
            members.sort(java.util.Comparator.comparingInt(
                    BgfxPipelineResolver.UniformSlot::blockOffset));

            for (BgfxPipelineResolver.UniformSlot m : members) {
                // An integer member has no handle: bgfx's Metal backend cannot
                // classify it and would assert. It is already zero in the constant
                // buffer, which is the best available value.
                if (m.unbindable()) continue;
                int off = m.blockOffset();
                int len = m.bytes();
                int vec4s = m.setUniformNum();
                // Clamp to what the source block actually contains rather than
                // skipping outright. A scalar member claims a 16-byte vec4 slot in
                // the destination, but its std140 source is only 4 bytes, so the
                // *last* members of a block sit close to the end and `off + 16`
                // overruns a block that does contain them. SpriteAnimationInfo is
                // exactly this shape: 140 bytes of payload, where UPadding@128,
                // VPadding@132 and MipMapLevel@136 are the tail. Skipping them left
                // the sprite blit's UV padding at zero.
                if (off >= block.length) continue;
                len = Math.min(len, block.length - off);
                if (len <= 0) continue;
                byte[] src = block;
                String memberName = slotName(m);
                boolean intAsVec4 = m.kind() == 4;
                if (Boolean.getBoolean("thermite.uniformDump")
                        && m.kind() == 4 && DEBUG_DUMPED.add(blockEntry.getKey() + "/" + memberName)) {
                    // One-shot: print the first few int32s of each integer member
                    // so the actual chunk origin / atlas size can be eyeballed. A
                    // chunk shader sampling the wrong TextureSize draws black, and a
                    // wrong ChunkPosition draws at the origin; both are invisible
                    // from the API, so read the bytes instead of guessing.
                    int dumpN = Math.min(len, 16) / 4;
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < dumpN; i++) {
                        int v = ((src[off + i * 4] & 0xff))
                              | ((src[off + i * 4 + 1] & 0xff) << 8)
                              | ((src[off + i * 4 + 2] & 0xff) << 16)
                              | ((src[off + i * 4 + 3] & 0xff) << 24);
                        if (i > 0) sb.append(", ");
                        sb.append(v);
                    }
                    System.out.printf("uniformDump %s.%s off=%d len=%d ints=[%s]%n",
                            blockEntry.getKey(), memberName, off, len, sb);
                }
                if (!Boolean.getBoolean("thermite.noProjFix")
                        && m.kind() == 1 && "ProjMat".equals(memberName)) {
                    // Only a mat4 (kind 1) is a candidate for the NDC conversion and
                    // only the projection needs it; requiring the name guards against
                    // touching ModelViewMat, which is also a mat4.
                    src = adjustProjection(block, off);
                    off = 0;
                    len = 64;
                } else if (FLIP_ATLAS && isAtlasPass()
                        && m.kind() == 1 && "ProjectionMatrix".equals(memberName)) {
                    // Flip the sprite-fill projection's Y. See FLIP_ATLAS.
                    src = negateYRow(block, off);
                    off = 0;
                    len = 64;
                }
                try (Arena arena = Arena.ofConfined()) {
                    // Zero-filled before the copy. bgfx uploads `vec4s * 16` bytes
                    // per set_uniform regardless of how many source bytes a member
                    // actually has, so the tail past `len` is read. Leaving it
                    // uninitialised writes heap garbage into the neighbouring
                    // members of _mtl_u — for SpriteAnimationInfo that is the
                    // padding/level tail immediately after UPadding.
                    MemorySegment seg = arena.allocate(Math.max(len, 64), 16);
                    seg.fill((byte) 0);
                    if (intAsVec4) {
                        // Read the std140 source block bytes as int32s and convert
                        // each to float32 *numerically* before writing into the
                        // Vec4 uniform slot. Vanilla's Globals.ChunkPosition is
                        // ivec3, so bytes 0..11 are the chunk origin (chunkX,
                        // chunkY, chunkZ) and 12..16 are std140 pad. Convert 4
                        // int32s unconditionally; the pad bytes either land on a
                        // zero int32 (-> 0.0f) or, for tail members like
                        // MenuBlurRadius and UseRgss, on the next member's int32
                        // which is rewritten a few entries later in this same
                        // loop.
                        //
                        // The shader-side declaration is a matching float type
                        // (ShaderCompiler.rewriteIntegerUniformMembers turns
                        // ivec3 -> float3 etc.), so the bytes are read back as the
                        // numeric value the shader arithmetic expects. A naive
                        // bit-cast (Float.intBitsToFloat) would produce the wrong
                        // value: int 16 bit-cast to float is 1.7e-44, not 16.0,
                        // which collapses every chunk back to the world origin.
                        // Use the platform float-to-int path via the std140
                        // little-endian bytes.
                        int n = Math.min(len, 16) / 4;
                        for (int i = 0; i < n; i++) {
                            int intBits = ((src[off + i * 4    ] & 0xff)      )
                                        | ((src[off + i * 4 + 1] & 0xff) <<  8)
                                        | ((src[off + i * 4 + 2] & 0xff) << 16)
                                        | ((src[off + i * 4 + 3] & 0xff) << 24);
                            // Numeric int->float conversion: Java's `(float) intValue`
                            // converts the integer *value* to the nearest float (not
                            // a bit-cast). int 16 becomes float 16.0; only very large
                            // ints lose precision (and the std140 values we handle
                            // here — chunk origin, camera origin, atlas dimensions,
                            // menu blur, RGSS flag — are all small enough).
                            float fv = (float) intBits;
                            if (Boolean.getBoolean("thermite.noRgss")
                                    && "UseRgss".equals(memberName)) {
                                // Diagnostic: vanilla passes UseRgss=1, which routes
                                // the chunk fragment shader through sampleRGSS. That
                                // path was unreachable before the integer-binding fix
                                // (UseRgss was unbound = 0 = sampleNearest), so a bug
                                // in the generated RGSS sampler would only surface now.
                                // Force it to 0 to fall back to sampleNearest and see
                                // whether the black chunks come back.
                                fv = 0f;
                            }
                            seg.set(java.lang.foreign.ValueLayout.JAVA_FLOAT,
                                    (long) i * 4, fv);
                        }
                    } else {
                        MemorySegment.copy(src, off, seg,
                                java.lang.foreign.ValueLayout.JAVA_BYTE, 0, len);
                    }
                    BgfxNative.setUniform(m.handle(), seg.address(), vec4s);
                }
            }
        }
    }

    /** The member name behind a slot, for the projection special case. */
    private String slotName(BgfxPipelineResolver.UniformSlot slot) {
        for (var e : program.uniformSlots().entrySet()) {
            if (e.getValue() == slot) return e.getKey();
        }
        return "";
    }

    /**
     * Converts a GL-convention 4x4 projection to bgfx/Metal NDC depth.
     *
     * <p>Vanilla's matrices are OpenGL-style: NDC depth in {@code [-1, 1]}. Metal
     * (and bgfx's Metal backend, which reports {@code homogeneousDepth=false}) uses
     * {@code [0, 1]}. The conversion is the standard {@code z' = 0.5*z + 0.5*w},
     * a row operation on the depth row. With the GUI's ortho this happens to land
     * at {@code z=1} either way, but for perspective world geometry left unadjusted
     * the near half would be clipped.
     *
     * <p>The Y axis is deliberately <em>not</em> touched. Both OpenGL and Metal map
     * clip-space {@code +Y} to the top of the framebuffer, and vanilla's GUI ortho
     * already maps screen-top to {@code +Y} (the same structure bgfx's own blitter
     * ortho produces via {@code mtxOrtho(0, W, H, 0, ...)}, which renders correctly
     * on Metal). Negating the Y row — as an earlier revision did — flips the image
     * vertically. The {@code originBottomLeft=false} capability describes bgfx's
     * own projection generation, not how user clip-space output is interpreted.
     *
     * <p>Vanilla stores column-major; the depth row is row 2, and in column-major
     * element {@code m[row][col]} lives at index {@code col*4+row}.
     *
     * @return 64 fresh bytes, the adjusted matrix
     */
    private static byte[] adjustProjection(byte[] block, int off) {
        float[] m = new float[16];
        java.nio.ByteBuffer.wrap(block, off, 64)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(m);
        // z remap: new_row2 = 0.5*row2 + 0.5*row3. Row 2 is the depth output and
        // row 3 is w. In column-major, row r of column col is at col*4+r.
        for (int col = 0; col < 4; col++) {
            m[col * 4 + 2] = 0.5f * m[col * 4 + 2] + 0.5f * m[col * 4 + 3];
        }
        byte[] out = new byte[64];
        java.nio.ByteBuffer.wrap(out).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .asFloatBuffer().put(m);
        return out;
    }

    /**
     * Negates the Y row of a 4x4 matrix. See {@link #FLIP_ATLAS}.
     *
     * <p>Deliberately a bare negation rather than a mirror about the viewport
     * centre: vanilla's sprite-fill projection is already centred, so negating its
     * Y row reflects in place. (A {@code row3 - row1} form looks more principled but
     * assumes a translation the ortho does not carry, and pushes the quads off the
     * target — that variant produced an empty atlas too.)
     *
     * <p>Column-major, as in {@link #adjustProjection}: row r of column col is at
     * index {@code col*4+r}.
     */
    private static byte[] negateYRow(byte[] block, int off) {
        float[] m = new float[16];
        java.nio.ByteBuffer.wrap(block, off, 64)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(m);
        for (int col = 0; col < 4; col++) {
            m[col * 4 + 1] = -m[col * 4 + 1];
        }
        byte[] out = new byte[64];
        java.nio.ByteBuffer.wrap(out).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .asFloatBuffer().put(m);
        return out;
    }

    private void submit() {
        // Bind this pass's target (offscreen texture frame buffer, or the
        // backbuffer) and size the view to the target's pixels. bgfx only binds a
        // view's framebuffer and rect when they are set; a view with no framebuffer
        // set submits into nothing (draws still count, nothing rasterises).
        // 0xffff selects the backbuffer.
        BgfxNative.setViewFrameBuffer(view, frameBufferHandle);
        BgfxNative.setViewRect(view, 0, 0, targetWidth, targetHeight);
        // BGFX_DISCARD_ALL is load-bearing: bgfx only clears its per-draw uniform
        // set (and bindings, streams) when the submit flags include
        // BGFX_DISCARD_STATE. Passing 0 leaves the sampler uniform that
        // setTexture() installs set across draws, and the next draw's
        // bgfx_set_texture for the same sampler trips "Uniform X was already set
        // for this draw call". Every field is re-bound per draw here, so discarding
        // all of it after the submit is exactly right.
        BgfxNative.submit(view, program.handle(), 0, DISCARD_ALL);
    }

    /** Packs a vanilla sampler into bgfx's {@code BGFX_SAMPLER_*} flag bits. */
    private static int samplerFlags(GpuSampler sampler) {
        if (!(sampler instanceof BgfxSampler s)) return 0;
        return s.bgfxFlags();
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void close() {
        if (closed) return;
        closed = true;

        // A clear with no draw still has to be executed: bgfx evaluates a view's
        // clear when the view runs at bgfx_frame, and skips a view that was never
        // touched. Touching it here is what guarantees the target is cleared even
        // on frames that issue no draw, so the two swapchain buffers cannot
        // alternate between stale images — and, for an offscreen target, so the
        // texture is cleared before the main pass samples it.
        int clearFlags = 0;
        int colour = 0;
        float depth = 1.0f;
        if (clearColor.isPresent()) {
            clearFlags |= BgfxNative.CLEAR_COLOR;
            colour = clearColor.getAsInt();
        }
        // A depth clear is only meaningful when the view actually has a depth
        // target. Requesting one on the backbuffer works because bgfx owns its
        // depth buffer; requesting one with no depth attachment at all would
        // silently do nothing, so it is dropped rather than misleading the caller.
        boolean hasDepth = view == BgfxContext.VIEW_MAIN || depthAttachment != null;
        if (clearDepth.isPresent() && hasDepth) {
            clearFlags |= BgfxNative.CLEAR_DEPTH;
            depth = (float) clearDepth.getAsDouble();
        }
        if (Boolean.getBoolean("thermite.forceClear") && view == BgfxContext.VIEW_MAIN) {
            // Diagnostic: paint the backbuffer opaque white to prove the
            // present/composite path works and to check the output range.
            BgfxNative.setViewFrameBuffer(view, frameBufferHandle);
            BgfxNative.setViewRect(view, 0, 0, targetWidth, targetHeight);
            BgfxNative.setViewClear(view,
                    BgfxNative.CLEAR_COLOR | BgfxNative.CLEAR_DEPTH,
                    rgbaOf(0xFFFFFFFF), 1.0f, 0);
        } else if (clearFlags != 0) {
            // Configure this view's own rect/framebuffer before setting its clear:
            // bgfx stores the clear per view, evaluated at frame time.
            BgfxNative.setViewFrameBuffer(view, frameBufferHandle);
            BgfxNative.setViewRect(view, 0, 0, targetWidth, targetHeight);
            // The backbuffer must be cleared to an OPAQUE colour. Vanilla clears
            // its Main/Color target to transparent (0x00000000) and fills it with
            // GUI draws that do not write alpha (isWriteAlpha is false for every
            // GUI/text pipeline), which is fine in GL: the default framebuffer is
            // opaque regardless of the alpha channel. The bgfx swapchain, however,
            // is an RGBA CAMetalLayer that macOS composites with its alpha, so a
            // frame whose alpha is 0 everywhere renders as solid black even though
            // the colour channels hold the image. Forcing alpha to 1 on the
            // backbuffer clear makes the presented surface opaque, matching GL.
            int bgfxColour = rgbaOf(colour);
            if (view == BgfxContext.VIEW_MAIN) {
                bgfxColour |= 0xff;
            }
            BgfxNative.setViewClear(view, clearFlags, bgfxColour, depth, 0);
        } else {
            BgfxNative.touch(view);
        }

        if (tracing()) {
            int tex = colorAttachment instanceof BgfxTextureView v ? v.textureHandle() : 0;
            LOG.info("TRACE pass '{}' -> '{}' tex=0x{} depth='{}' fb=0x{} view={} "
                            + "rect={}x{} submitted={} dropped={}",
                    safeLabel(label), labelOf(colorAttachment), Integer.toHexString(tex),
                    labelOf(depthAttachment), Integer.toHexString(frameBufferHandle), view,
                    targetWidth, targetHeight, drawsSubmitted, drawsDropped);
            for (String line : trace) LOG.info("TRACE   {}", line);
        }
    }

    /** Repacks vanilla ARGB to bgfx RGBA for {@code setViewClear}. */
    private static int rgbaOf(int argb) {
        int a = (argb >>> 24) & 0xff;
        int r = (argb >>> 16) & 0xff;
        int g = (argb >>> 8) & 0xff;
        int b = argb & 0xff;
        return (r << 24) | (g << 16) | (b << 8) | a;
    }

    public boolean isClosed() {
        return closed;
    }
}
