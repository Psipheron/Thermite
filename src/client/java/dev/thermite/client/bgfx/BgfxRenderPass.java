package dev.thermite.client.bgfx;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.thermite.client.bgfx.ffm.BgfxNative;
import dev.thermite.client.bgfx.pack.PackGbuffer;
import dev.thermite.client.bgfx.pack.PackPipelineMap;
import dev.thermite.client.bgfx.pack.PackProgramLoader;
import dev.thermite.client.bgfx.pack.PackShadow;
import dev.thermite.client.bgfx.pack.PackShadowMatrices;
import dev.thermite.client.bgfx.pack.PackUniformMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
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
     * True when {@link #program} is a shader-pack program rather than a vanilla one.
     *
     * <p>Changes how uniforms are bound: vanilla's blocks are expanded into
     * same-named members, while a pack program needs them translated into its own
     * member names ({@link PackUniformMap}).
     */
    private boolean packOverridden;

    /**
     * The vanilla program for the same pipeline, kept only for its block offsets.
     *
     * <p>{@link PackUniformMap} has to read {@code ModelViewMat} out of the
     * {@code ChunkSection} block and {@code ProjMat} out of {@code Projection},
     * which means knowing each member's std140 offset <em>inside its own block</em>
     * — a number only the vanilla sidecar has. Reading it from the resolved vanilla
     * program is exact; assuming "first member, so offset 0" would be a guess that
     * breaks the moment the blocks are reordered.
     *
     * <p>Null when the vanilla program is unavailable, in which case the pack still
     * draws with identity matrices and the log says the matrices are missing.
     */
    private BgfxPipelineResolver.Program vanillaForPack;

    /**
     * The pack entry this pass's program was substituted for, or null.
     *
     * <p>Needed to decide whether the geometry casts a shadow: the entry name is
     * the one thing every draw in a substituted pass already carries, and the
     * pack's own naming separates the cases ({@code gbuffers_water} versus
     * {@code gbuffers_entities}). See {@link PackShadow#casts}.
     */
    private String packEntry;

    /**
     * Per-pack-entry view + framebuffer, allocated lazily on first sight of the
     * entry in this pass.
     *
     * <p>When {@code packGbufferTarget} is set the constructor picks one view
     * with the legacy union framebuffer ({@link #view}, {@link #frameBufferHandle}).
     * That works for entries whose slot-to-colortex mapping matches the union's
     * ({@code {0, 6, 4, 3, 8}}), but Complementary's water writes slot 1 into
     * colortex3 and the union puts slot 1 at colortex6 — water's translucent data
     * then lands in the wrong target and its consumer reads garbage.
     *
     * <p>For a pack-substituted draw we therefore switch to a per-entry view
     * whose framebuffer has the entry's own attachment set. Vanilla draws in the
     * same pass (an unmapped pipeline called between two pack draws, for
     * example) keep using the constructor's view — the union framebuffer is
     * correct for the single-attachment case that vanilla never opts out of.
     *
     * <p>Pair value is {@code int[2]}: {bgfxViewId, framebufferHandle}.
     *
     * <p>Cleared when the pack-gbuffer textures are recreated
     * ({@link PackGbuffer#destroy}); the per-entry framebuffers reference those
     * textures, so a stale entry here would point at freed Metal resources. New
     * framebuffers are cheap (one {@code bgfx_create_frame_buffer} per new entry)
     * so no attempt is made to rebuild incrementally.
     */
    private final java.util.Map<String, int[]> entryViewByEntry =
            new java.util.LinkedHashMap<>();

    /**
     * The pipeline most recently passed to {@link #setPipeline}.
     *
     * <p>Kept because a shadow draw needs the <em>same</em> pipeline the camera draw
     * came from: {@link PackProgramLoader#build} derives the vertex layout from it,
     * and the shadow program has to describe the stream that is actually bound.
     * Null before the first {@code setPipeline} of the pass, which
     * {@link #submitShadow} treats as "nothing to shadow yet".
     */
    private RenderPipeline currentPipeline;

    /**
     * True when this pass renders into a sampled texture rather than the
     * backbuffer.
     *
     * <p>Such a pass draws with the clip-space-Y-negated program variant, because
     * Metal's texture row 0 is the <em>top</em> of clip space while every vanilla
     * sampler expects row 0 to be the bottom (OpenGL's convention). See
     * {@link BgfxPipelineResolver#resolve(RenderPipeline, boolean)} and
     * {@code GlslPrep#flipClipY}.
     *
     * <p>The backbuffer is the exception and must stay unflipped: {@code y_ndc = +1}
     * is the top of the window in Metal, which is what vanilla's projections
     * already produce, so negating there would turn the presented image upside
     * down.
     */
    private final boolean flippedTarget;

    /**
     * True when this pass renders into {@code PackGbuffer} rather than the backbuffer.
     *
     * <p>Used only to report that the world drew this frame — see
     * {@link BgfxContext#noteWorldDraw()}. The presentation copy is conditional on
     * it, because a menu frame has an overlay but no world, and copying colortex0
     * then would show the last world the player saw.
     */
    private final boolean packGbufferTarget;

    /**
     * True when this pass's viewport is the render-scaled backbuffer.
     *
     * <p>Only such a pass has vanilla's framebuffer-pixel coordinates out of step with
     * its own viewport: vanilla measures the window, while this pass renders into the
     * smaller drawable. Every other target — the lightmap, the item atlas, any
     * offscreen texture — is created at whatever size vanilla asked for, so its
     * coordinates already match. See the scissor conversion in
     * {@link #applyStateAndBindings}.
     */
    private final boolean scalesWithRenderScale;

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

    /**
     * The primitive mode of the current pipeline, from {@code getVertexFormatMode()}.
     *
     * <p>Kept because {@code BgfxState} cannot act on it alone: bgfx has no quad or
     * triangle-fan topology, so a <em>non-indexed</em> draw in one of those modes has
     * to be converted into an index buffer before submission. See {@link #draw}.
     */
    private String pipelineMode;

    /** Scratch index buffer for expanded quad/fan draws; see {@link #draw}. */
    private int expandIndexHandle = BgfxNative.INVALID_HANDLE;
    private int expandIndexCapacity;

    /** Index lists reused across draws, to keep the per-draw path allocation-free. */
    private int[] expandedIndices = new int[256];

    /** The {@code name()} of a pipeline's vertex-format mode, or null. */
    private static String modeNameOf(RenderPipeline pipeline) {
        Object mode = pipeline.getVertexFormatMode();
        if (mode == null) return null;
        return mode instanceof Enum<?> e ? e.name() : String.valueOf(mode);
    }

    /** Draws submitted, and draws dropped for want of a program or a buffer. */
    private int drawsSubmitted;
    private int drawsDropped;

    /**
     * Optional per-section timing of the draw-submission path.
     *
     * <p>Enabled with {@code -Dthermite.drawProfile=true}. The point is to attribute
     * the render thread's submission window ({@code cpuSubmit} in bgfx's stats)
     * to a specific loop rather than to guess: a total that is dominated by
     * {@code bindUniforms} implies re-sending per-draw uniforms is the cost, while a
     * total dominated by {@code submit} implies the FFI boundary itself is.
     *
     * <p>{@code nanoTime} per call is itself measurable at ~25 ns, and this runs
     * thousands of times a frame, so the counters are only touched when the flag is
     * on. The numbers are therefore valid in absolute terms but should not be
     * compared against a run without the flag.
     */
    static final boolean DRAW_PROFILE = Boolean.getBoolean("thermite.drawProfile");

    static long profBindVertex, profBindIndex, profState, profUniforms, profSubmit, profShadow;
    static long profCalls;

    /** True when this pass sampled the item render target at least once. */
    private boolean sampledItemAtlas;

    /** Last frame this pass emitted its per-frame GUI summary; see {@link #close()}. */
    private static long lastGuiSummaryFrame = -1;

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
        //
        // The match is on "atlas" without the trailing slash. The item render target
        // is labelled "UI items atlas", not ".../atlas/...", and it is the target
        // whose contents are most fragile: ItemRenderer rasterises each icon into it
        // once and never redraws it, so any clear afterwards wipes those icons for
        // good. Matching only "atlas/" silently excluded it from the log entirely.
        if (DEBUG_TEXTURE_TRACE) {
            String target = labelOf(colorAttachment);
            if (target.contains("atlas")) {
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

        // Phase boundary. Vanilla records the HUD last and labels it "GUI ...", so
        // the first such pass is where the world ends. Everything before it is the
        // world, and with a pack active the world has to go into PackGbuffer: the
        // presented target is written once, by the copy issued at this boundary.
        //
        // Keyed on the label because the alternative — an allow-list of world
        // pipelines — is both large and version-specific, while "the GUI comes
        // after the world" is structural.
        boolean overlay = isMain && safeLabel(label).startsWith("GUI ");
        if (overlay) {
            BgfxContext.beginOverlayPhase();
        }

        // The opaque -> translucent boundary: copy the scene depth into depthtex1
        // before anything translucent writes its own depth into depthtex0.
        //
        // Vanilla records opaque terrain as "Section layers for opaque" and water
        // as "Section layers for translucent", in that order, so this is where
        // Iris takes its depth copy too. Keyed on the label because it is the only
        // structural signal for "translucents start here"; a pipeline allow-list
        // would have to name every translucent render type and would go stale.
        //
        // Ordering is by view id, not by this call: the copy allocates its view
        // here, which is above every opaque pass already recorded and below this
        // pass and everything after it.
        if (!overlay && PackGbuffer.isReady() && safeLabel(label).startsWith("Section layers for translucent")) {
            PackGbuffer.copyOpaqueDepth();
        }

        /**
         * True when this pass's colour output must go to the pack's gbuffer instead
         * of where vanilla asked for.
         *
         * <p>Three conditions, and all are needed. It must be a main-target pass
         * (vanilla's own render targets such as the lightmap keep their own
         * framebuffers), the pack world path must be live, and the frame must still
         * be in its world phase.
         *
         * <p>The phase test is {@link BgfxContext#isOverlayPhase()}, not this pass's
         * own {@code overlay} flag. Those differ for every pass vanilla records
         * between the two GUI passes — the menu blur's "Blit render target" copies —
         * which is exactly where the distinction matters. Those blits target
         * "Main / Color" and carry no "GUI " prefix, so a label test calls them
         * world passes and redirects them into the gbuffer, where they overwrite
         * colortex0 with a blurred copy of a target that has nothing in it yet.
         * Measured: a paused game presented a black world under the pause menu,
         * because the blur chain ran into the gbuffer before the present copy.
         *
         * <p>Redirecting a pass vanilla deliberately aimed at a texture would put
         * that texture's contents into the gbuffer and leave its sampler reading
         * nothing, so offscreen passes are excluded too.
         */
        boolean packGbufferTarget = !BgfxContext.isOverlayPhase()
                && isMain
                && BgfxContext.packWorldTarget()
                && PackGbuffer.isReady();
        this.packGbufferTarget = packGbufferTarget;

        boolean offscreen = !isMain
                && colorAttachment != null
                && colorAttachment.texture() instanceof BgfxTexture t
                && t.isRenderTarget();
        // A sampled target is drawn with the clip-space-Y-negated program variant;
        // see flippedTarget. The backbuffer is not, because there Metal's
        // y_ndc=+1-is-top already matches vanilla's projections.
        //
        // The item atlas can be excluded on its own with
        // -Dthermite.noFlipItemAtlas=true. This flips TWO things at once, which is
        // deliberate: the clip-space variant AND the scissor conversion, because
        // the scissor conversion is keyed off flippedTarget a few lines below.
        //
        // The reason is that the item atlas is the only target whose fill is
        // scissored per icon. Vanilla's item renderer allocates an icon rect in
        // top-down coordinates and hands the scissor a bottom-origin y computed as
        // `atlasHeight - allocY - size` (gpp.a / RenderSystem's
        // enableScissorForRenderTypeDraws). For an icon at allocY=0 in the 512x512
        // atlas that is y=448, and this class forwards it unchanged as a TOP-origin
        // y because the target is flipped. The icon is then written to storage rows
        // 448..511 — measured, exactly, in items-atlas-gen1.tga — while the GUI
        // samples v=0 from storage row 0. That is "icons missing": the sampling
        // reads empty atlas, and no filtering or wrap setting can change it.
        //
        // A readback cannot distinguish "the flip is wrong here" from "the scissor
        // is wrong here", because either alone moves the band. Treating the target
        // as unflipped makes the producer and the scissor agree on GL convention
        // (storage rows 0..63 for that same icon, right way up), so one run decides
        // it.
        boolean itemAtlas = isItemAtlasTarget();
        this.flippedTarget = offscreen && FLIP_CLIP_Y
                && !(itemAtlas && DEBUG_NO_FLIP_ITEM_ATLAS);
        // Every target that is backbuffer-sized is render-scaled: the presented target
        // itself and the pack's gbuffer, which is created at the drawable size. An
        // offscreen target (lightmap, item atlas, post chain) is created at whatever
        // size vanilla asked for, so its coordinates already agree with its viewport
        // and must not be touched. See the scissor conversion in
        // {@code applyStateAndBindings}.
        this.scalesWithRenderScale = !offscreen;
        if (packGbufferTarget) {
            this.view = BgfxContext.allocView();
            this.frameBufferHandle = PackGbuffer.frameBuffer();
            this.targetWidth = Math.max(1, PackGbuffer.width());
            this.targetHeight = Math.max(1, PackGbuffer.height());
        } else if (offscreen) {
            BgfxTexture t = (BgfxTexture) colorAttachment.texture();
            // Vanilla addresses a render target through a GpuTextureView that may
            // select a single mip level: SpriteLoader fills an atlas by rendering one
            // pass per mip, each into a view whose baseMipLevel is that level and
            // whose projection covers that level's (shrinking) dimensions. So the
            // colour attachment must bind the view's mip, and the viewport must match
            // the mip's size — not mip 0. Using mip 0 for both collapsed every level
            // into level 0 and drew each level's tiny sprites into a full-size
            // viewport, whose extreme minification reduced each texel to its
            // average colour.
            int baseMip = colorAttachment.baseMipLevel();
            // The depth attachment has to reach the frame buffer, not just the
            // clear: a pass that declares a depth target and does not get one is
            // rendered with no depth test at all, which for the world means every
            // triangle paints in submission order.
            this.frameBufferHandle = t.frameBuffer(depthHandle(), baseMip);
            // One view per pass, monotonic. NOT one view per target.
            //
            // An earlier revision shared a view between every pass drawing into one
            // render target, on the theory that bgfx evaluates a view's clear once and
            // a per-pass view would therefore re-clear a target that several passes in
            // a row fill (every "Immediate draw for X" while vanilla rasterises the
            // item atlas). That is wrong on two counts, both now measured:
            //
            //  * those passes declare NO clear (logged per pass as clearColor=none),
            //    so there is nothing for a second view to re-wipe; and
            //  * any key used to group passes by target is an identity of a recycled
            //    native handle. bgfx hands a freed frame-buffer or texture index to
            //    the next allocation, so unrelated targets are observed sharing one
            //    fb: measured in the items-trace run, the 1024x1024 item atlas was
            //    assigned fb=0x13 while "Post pass minecraft:blur/*" had been
            //    rendering into fb=0x13 at 1708x960 earlier in the same session.
            //    Grouping on that collapses two unrelated targets into one view, and
            //    their setViewRect calls then overwrite each other.
            //
            // Separate views avoid the whole problem: bgfx executes views in ascending
            // id, and passes are recorded in vanilla's order, so a monotonic counter
            // reproduces that order exactly with no keying at all. The budget is not a
            // constraint — a measured frame peaks at 8 offscreen views against 254
            // available (0..253), so the clamp never fires.
            this.view = BgfxContext.allocView();
            this.targetWidth = Math.max(1, colorAttachment.getWidth(0));
            this.targetHeight = Math.max(1, colorAttachment.getHeight(0));
            if (clearDepth.isPresent() && depthAttachment == null) {
                LOG.warn("pass '{}' asks for a depth clear but supplies no depth "
                        + "attachment; the clear will be ignored", label.get());
            }
        } else if (overlay && BgfxContext.packWorldTarget()) {
            // The overlay composites on top of the copy issued at the phase
            // boundary, so it must use the view that runs *after* it.
            this.view = BgfxContext.VIEW_MAIN;
            this.frameBufferHandle = BgfxNative.backbufferHandle();
            this.targetWidth = BgfxContext.backbufferWidth();
            this.targetHeight = BgfxContext.backbufferHeight();
        } else {
            this.view = BgfxContext.VIEW_MAIN;
            this.frameBufferHandle = BgfxNative.backbufferHandle();
            this.targetWidth = BgfxContext.backbufferWidth();
            this.targetHeight = BgfxContext.backbufferHeight();
        }

        // Diagnostic: record the routing decision per distinct pass label. Terrain
        // appearing in the sky and a hole where the ground should be is what a
        // clip-space-Y flip applied to the wrong pass looks like — the world is
        // mirrored about the screen centre. The decision is invisible from the API
        // (it depends on a texture label starting with "Main"), and a misroute
        // produces no error, only a wrong image, so log it once per label.
        // Include the view in the key. Two passes with the same label and target but a
        // different view are exactly the case that needs to be visible — it means the
        // target key (colour, depth, mip) differed between them, which for one atlas
        // is the bug. De-duplicating on (label, target) alone prints only the first
        // and hides the split.
        if (ROUTE_DUMPED.add(safeLabel(label) + "|" + labelOf(colorAttachment)
                + "|tex=" + Integer.toHexString(textureHandleOf(colorAttachment))
                + "|view=" + view)) {
            // The handles are hex-formatted here rather than printed raw next to a
            // literal "0x". The version of this line that read
            // ... "tex=0x{}" , someInt ... rendered the handle in DECIMAL behind an
            // "0x" prefix, so the item atlas announced itself as "tex=0x3034" while
            // its create line said "handle=0xbda". Those are the same texture
            // (3034 decimal == 0xBDA) and the mismatch sent this investigation
            // chasing a handle-recycling bug that did not exist.
            LOG.info("pass route '{}' -> target '{}' main={} offscreen={} flipped={} "
                            + "fb=0x{} view={} {}x{} tex=0x{} depth=0x{}",
                    safeLabel(label), labelOf(colorAttachment), isMain, offscreen,
                    this.flippedTarget, Integer.toHexString(frameBufferHandle), view,
                    targetWidth, targetHeight,
                    Integer.toHexString(textureHandleOf(colorAttachment)),
                    Integer.toHexString(textureHandleOf(depthAttachment)));
        }
    }

    /** Labels already reported by the routing diagnostic; see the constructor. */
    private static final java.util.Set<String> ROUTE_DUMPED =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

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

    /** True when this pass renders into the "UI items atlas" render target. */
    private boolean isItemAtlasTarget() {
        if (colorAttachment == null || colorAttachment.texture() == null) return false;
        try {
            String l = colorAttachment.texture().getLabel();
            return l != null && l.contains("items atlas");
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /**
     * True when this is one of the two GUI passes.
     *
     * <p>Vanilla records the HUD and every screen as "GUI before blur" and
     * "GUI after blur"; the item icons in an inventory come from the "after"
     * pass. Matched on the label prefix because that is all the API exposes.
     */
    private boolean isGuiPass() {
        String l = safeLabel(label);
        return l != null && l.startsWith("GUI ");
    }

    /** {@code label|hadDraws} keys already reported by the item-atlas pass trace. */
    private static final java.util.Set<String> ITEMS_PASS_REPORTED =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    /** {@code pass|stage|texture} keys already warned about for missing CLAMP. */
    private static final java.util.Set<String> SAMPLER_NO_CLAMP =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    /**
     * Item-atlas fill passes and draws submitted, this frame.
     *
     * <p>Two very different causes produce an atlas that stops gaining icons while
     * the GUI keeps sampling it: something CLEARS the target, or every icon is
     * re-drawn onto the same shelf so the later ones overwrite the earlier ones.
     * Counting the passes and draws that reach the target per frame separates them
     * — thousands of draws into one shelf is the overwrite case, a handful of
     * draws after a clear is the wipe case.
     *
     * <p>For the icon bug these counters ruled the write path out: passes and
     * draws were unchanged before and after the collapse, and no clear was ever
     * declared on the atlas. That is what redirected the hunt to the CPU-side
     * clear in {@code BgfxCommandEncoder}, which uploaded transparent black over
     * the whole texture once per icon slot.
     */
    static final java.util.concurrent.atomic.AtomicInteger ITEM_ATLAS_PASSES_THIS_FRAME =
            new java.util.concurrent.atomic.AtomicInteger();
    static final java.util.concurrent.atomic.AtomicInteger ITEM_ATLAS_DRAWS_THIS_FRAME =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * Item-atlas passes that declared a COLOUR clear this frame.
     *
     * <p>The third number that matters. Passes and draws say whether the target is
     * being filled; this says whether anything is wiping it first. A frame that
     * reports {@code clears=1} alongside a handful of passes is a frame that
     * erased every previously-filled icon and drew only what came after.
     *
     * <p>It read zero throughout the icon bug, which is the negative result that
     * mattered: no render pass ever cleared the atlas, so the wipe had to be
     * coming from somewhere other than the render-pass path.
     */
    static final java.util.concurrent.atomic.AtomicInteger ITEM_ATLAS_CLEARS_THIS_FRAME =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * First and last storage row targeted by an item-atlas scissor this frame.
     *
     * <p>Separates the two remaining explanations for the collapse. Distinct slots
     * written across the whole atlas with the content still ending up mostly
     * empty means something outside the fills erased it. Every fill landing inside
     * one 64-pixel band instead means the fills overwrite each other and the
     * earlier ones were never in different slots to begin with.
     */
    static final java.util.concurrent.atomic.AtomicInteger ITEM_ATLAS_MIN_ROW =
            new java.util.concurrent.atomic.AtomicInteger(Integer.MAX_VALUE);
    static final java.util.concurrent.atomic.AtomicInteger ITEM_ATLAS_MAX_ROW =
            new java.util.concurrent.atomic.AtomicInteger(-1);

    /** Distinct scissor top rows seen this frame; cleared by {@link BgfxContext#frame()}. */
    static final java.util.Set<Integer> ITEM_ATLAS_ROWS_THIS_FRAME =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    /** {@code label|target} keys already reported for a clear through a shared fb. */
    private static final java.util.Set<String> ITEM_ATLAS_SHARED_FB_LOGGED =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    /** Records one item-atlas scissor's storage row for the per-frame summary. */
    private static void recordItemAtlasRow(int top, int height) {
        ITEM_ATLAS_MIN_ROW.accumulateAndGet(top, Math::min);
        ITEM_ATLAS_MAX_ROW.accumulateAndGet(top + height, Math::max);
        if (ITEM_ATLAS_ROWS_THIS_FRAME.size() < 64) ITEM_ATLAS_ROWS_THIS_FRAME.add(top);
    }

    /**
     * How many item-atlas scissors have been logged; see the scissor trace.
     *
     * <p>An {@code AtomicInteger}, not a Set keyed on the rect: the interesting
     * sequence is the first few DIFFERENT rects, and the number of them is what
     * bounds the output. A set would have to be unbounded to cover every icon.
     */
    private static final java.util.concurrent.atomic.AtomicInteger ITEMS_SCISSOR_REPORTED =
            new java.util.concurrent.atomic.AtomicInteger();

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

    /**
     * Escape hatch for the clip-space Y flip: {@code -Dthermite.noFlipClipY=true}
     * renders offscreen passes with the unflipped program, restoring the previous
     * (Metal-orientation) target contents for A/B measurement.
     *
     * <p>This replaces the earlier {@code FLIP_ATLAS} switch, which negated the
     * sprite-fill projection matrix. That approach could not reach a shader that
     * builds {@code gl_Position} without a matrix ({@code screenquad.vsh}, which is
     * how the lightmap is generated), which is why the lightmap stayed inverted
     * while the atlases did not. See {@link #flippedTarget}.
     */
    private static final boolean FLIP_CLIP_Y = !Boolean.getBoolean("thermite.noFlipClipY");

    /**
     * Debug switches read once at class-init rather than on every draw.
     *
     * <p>{@code Boolean.getBoolean} is a {@code System.getProperty} lookup with a
     * string parse behind it, and every one of these was previously evaluated
     * inside {@link #applyStateAndBindings} or {@link #bindUniforms} — i.e. up to
     * 686 times a frame each, several per draw for the uniform ones. The values
     * are fixed for the process either way, so reading them once is equivalent.
     * These are diagnostics that exist to answer a question with a single run, so
     * none of them needs to be live-togglable.
     */
    private static final boolean DEBUG_FORCE_STATE = Boolean.getBoolean("thermite.forceState");
    private static final boolean DEBUG_NO_CULL = Boolean.getBoolean("thermite.noCull");
    private static final boolean DEBUG_INVERT_CULL = Boolean.getBoolean("thermite.invertCull");
    private static final boolean DEBUG_NO_SCISSOR = Boolean.getBoolean("thermite.noScissor");
    private static final boolean DEBUG_ITEMS_TRACE = Boolean.getBoolean("thermite.itemsTrace");
    private static final boolean DEBUG_ITEMS_DUMP =
            System.getProperty("thermite.itemsDump") != null;
    private static final boolean DEBUG_TEXTURE_TRACE = Boolean.getBoolean("thermite.textureTrace");
    private static final boolean DEBUG_UNIFORM_DUMP = Boolean.getBoolean("thermite.uniformDump");
    private static final boolean DEBUG_PACK_DUMP = Boolean.getBoolean("thermite.packDump");
    private static final boolean DEBUG_NO_PROJ_FIX = Boolean.getBoolean("thermite.noProjFix");
    private static final boolean DEBUG_NO_RGSS = Boolean.getBoolean("thermite.noRgss");

    /** {@code -Dthermite.noFlipItemAtlas=true} drops the flip for the item atlas only. */
    private static final boolean DEBUG_NO_FLIP_ITEM_ATLAS =
            Boolean.getBoolean("thermite.noFlipItemAtlas");

    /** Paints the backbuffer opaque white; see {@code close()}. */
    private static final boolean DEBUG_FORCE_CLEAR = Boolean.getBoolean("thermite.forceClear");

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

    /**
     * The bgfx texture handle behind a view, without allocating one; 0 when absent.
     *
     * <p>Uses {@link BgfxTexture#handleOrZero()} rather than {@code handle()}, which
     * allocates. A diagnostic must not create a texture as a side effect of
     * reporting on one.
     */
    private static int textureHandleOf(GpuTextureView view) {
        if (view == null) return 0;
        return view.texture() instanceof BgfxTexture t ? t.handleOrZero() : 0;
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
        this.pipelineMode = modeNameOf(pipeline);
        this.currentPipeline = pipeline;
        // A shader pack substitutes a program for some vanilla pipelines. Resolved
        // first so a mapped pipeline never pays for the vanilla lookup, and so a
        // pack artifact that failed to load falls through to vanilla rather than
        // dropping the draw: a broken pack should degrade, not blank the screen.
        BgfxPipelineResolver.Program pack = packProgram(pipeline);
        if (pack != null) {
            program = pack;
            packOverridden = true;
            state = BgfxState.of(pipeline);
            // A pack program may carry an alpha-test reference value that vanilla
            // never asks for. The pack's {@code alphaTest.<entry>=GREATER <value>}
            // line, when present, becomes a bgfx state bit so fragments whose alpha
            // falls below the value are discarded. Returns 0 for entries the pack did
            // not configure, so the state mask is byte-for-byte vanilla's in that case.
            state |= BgfxState.alphaRefBits(
                    packEntry == null ? null : PackProgramLoader.alphaRefFor(packEntry));
            // Per-entry view: when this pass is rendering into the pack gbuffer,
            // every distinct pack entry needs its own view whose framebuffer has
            // the entry's own attachment set (see {@link #entryViewByEntry}). The
            // entry's view is created lazily on first sight; subsequent draws in
            // the same entry reuse it. A pack entry whose framebuffer failed to
            // build still records its view id so the per-draw path is consistent
            // (every draw targets the same view, which just has no attachments).
            if (packGbufferTarget) {
                entryViewFor(packEntry);
            }
            return;
        }
        packOverridden = false;

        // Offscreen passes draw with the Y-negated vertex variant so the target's
        // rows come out in OpenGL order; see flippedTarget.
        program = BgfxPipelineResolver.resolve(pipeline, flippedTarget);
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
     * Allocates (lazily) and returns the bgfx view id for a pack entry, building
     * its dedicated framebuffer on first sight.
     *
     * <p>The constructor's {@link #view} carries the union framebuffer, which
     * works for vanilla draws but routes Complementary's water (slot 1 →
     * colortex3) into the union's colortex6. Per-entry views solve this by
     * giving each entry its own framebuffer with the right attachment set.
     * Vanilla draws in the same pass — any unmapped pipeline called between two
     * pack draws — keep using the constructor's view, where the union is
     * correct.
     *
     * <p>Why one view <em>per entry</em>, not a mid-pass framebuffer swap on the
     * constructor's view: bgfx's view state is persistent across submits and is
     * read by the renderer when the view executes at {@code bgfx_frame}, not at
     * the moment of {@code bgfx_submit}. A submit only names the view id; the
     * renderer looks up that view's framebuffer later, so any framebuffer state
     * set between submits is overwritten by the next set. Two entries with
     * different attachment sets, interleaved per-draw, need separate views —
     * one for each framebuffer binding — and submits into those views record
     * against the right view id.
     *
     * <p>{@code entry} null returns the constructor's view id unchanged — the
     * call site falls through to vanilla's path without an extra branch.
     *
     * <p>Lazy because per-entry framebuffers reference the gbuffer textures that
     * {@link PackGbuffer} destroys on resize or pack reload; rebuilding
     * incrementally would only matter if a frame's entry set changed mid-frame,
     * which it cannot.
     */
    private int entryViewFor(String entry) {
        if (entry == null) return view;
        int[] cached = entryViewByEntry.get(entry);
        if (cached != null) return cached[0];

        int entryView = BgfxContext.allocView();
        int entryFb = PackGbuffer.entryFrameBuffer(entry);
        if (entryFb == BgfxNative.INVALID_HANDLE) {
            // Malformed sidecar or unallocated colortex. Fall back to the union FB
            // on the constructor's view so the entry's draws still land in
            // colortex0..8 rather than being lost.
            LOG.warn("pack entry '{}' has no per-entry framebuffer; routing "
                            + "to the union gbuffer (slot 1 will land in colortex6)",
                    entry);
            entryView = view;
            entryFb = PackGbuffer.frameBuffer();
        } else {
            // Persistent per-view state. bgfx executes views in ascending id and
            // reads the framebuffer at that point; setting it here once means
            // every submit into this view id draws against this framebuffer.
            //
            // setViewClear is BGFX_CLEAR_NONE here: the entry's depth attachment
            // is shared with the union gbuffer (the union FB has depthtex0), and
            // only the constructor's view (the union pass) performs the actual
            // depth clear. A per-entry depth clear would clear it twice if more
            // than one entry touched depth, and stale colour would be cleared by
            // whichever entry runs first (often gbuffers_skybasic, which only
            // touches slot 0). The depthtex0 lifecycle is owned by the union
            // framebuffer; the per-entry colour attachments live in their own
            // framebuffer and are overwritten by the entry's own draws. Vanilla's
            // single-attachment passes (sky, celestial) carry no clear anyway.
            BgfxNative.setViewFrameBuffer(entryView, entryFb);
            BgfxNative.setViewRect(entryView, 0, 0, targetWidth, targetHeight);
            BgfxNative.setViewMode(entryView, BgfxNative.VIEW_MODE_SEQUENTIAL);
            // setViewClear with flags=0 is CLEAR_NONE: bgfx will not clear colour
            // or depth when this view runs. The depth attachment is shared with
            // the union gbuffer, and only the constructor's view performs the
            // depth clear (via claimGbufferClear); per-entry colour attachments
            // are overwritten by the entry's own draws anyway.
            BgfxNative.setViewClear(entryView, 0, 0, 1.0f, 0);
            LOG.info("pack entry framebuffer ready for '{}': DRAWBUFFERS={} "
                            + "-> view={} fb=0x{}",
                    entry,
                    PackProgramLoader.drawbuffersFor(entry),
                    entryView,
                    Integer.toHexString(entryFb));
        }
        entryViewByEntry.put(entry, new int[]{entryView, entryFb});
        return entryView;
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
        if (DEBUG_TEXTURE_TRACE && "SpriteAnimationInfo".equals(name)) {
            System.out.printf("uniform %s slice len=%d offset=%d%n", name, length, base);
        }
        if (length <= 0) return;
        if (base + length > buffer.staging.capacity()) {
            length = Math.max(0, buffer.staging.capacity() - base);
        }
        if (length <= 0) return;

        // Reuse the destination array when the block's size has not changed.
        //
        // This runs for every uniform block of every draw, so at ~686 draws a
        // frame with several blocks each it was allocating thousands of byte[]
        // per frame — the bulk of the sawtooth the heap shows. A block's length is
        // fixed by its program (the same pipeline re-sets the same block at the
        // same size every frame), so after the first frame the array is reused and
        // this becomes a memcpy into an existing buffer.
        //
        // The copy itself is still required: the bytes live in the staging
        // ByteBuffer, which vanilla may rewrite before the draw is submitted, so
        // the array cannot alias it.
        byte[] dst = pendingUniformBlocks.get(name);
        if (dst == null || dst.length != length) {
            dst = new byte[length];
            pendingUniformBlocks.put(name, dst);
        }

        // Absolute bulk get rather than duplicate() + position() + relative get().
        // duplicate() allocates a new ByteBuffer object on every call, which is a
        // second (smaller, but per-block-per-draw) source of garbage. The absolute
        // form writes straight into the array and leaves the source's position
        // untouched, which matters because the staging buffer is not ours to
        // rewind.
        buffer.staging.get(base, dst, 0, length);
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

        // The pass-level index buffer is only a DEFAULT. Each Draw may name its own,
        // and vanilla's GL backend prefers the draw's: it writes
        // `draw.c() != null ? draw.c() : passIndexBuffer` into setIndexBuffer before
        // every element. GUI item models rely on that — the item grid draws every
        // slot from its own small index buffer while the pass-level argument is null.
        //
        // Honouring only the pass-level buffer therefore dropped every item draw
        // (indexBuffer stayed null, bindIndexBuffer returned false) while chunk
        // sections kept working, because those DO pass one at pass level. That is
        // exactly the observed split: terrain and the blurred world fine, every
        // inventory/hand item gone at once, glint (a different pipeline) unaffected.
        BgfxBuffer passIndexBuffer = indexBuffer instanceof BgfxBuffer pb ? pb : null;
        VertexFormat.IndexType passIndexType = indexType;

        for (Draw<T> draw : draws) {
            if (draw.vertexBuffer() instanceof BgfxBuffer vb) {
                vertexBuffer = vb;
            }

            // Per-draw index buffer wins, matching the GL backend's fallback.
            if (draw.indexBuffer() instanceof BgfxBuffer db) {
                this.indexBuffer = db;
                this.indexType = draw.indexType() != null ? draw.indexType() : passIndexType;
            } else {
                this.indexBuffer = passIndexBuffer;
                this.indexType = passIndexType;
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
            // QUADS and TRIANGLE_FAN have no bgfx topology, so a bare vertex range in
            // one of those modes cannot be expressed: bgfx would read it as a
            // triangle list, keeping one triangle of a quad and the first triangle
            // of a fan. Both are converted into an index buffer here instead, which
            // states the real list triangles and leaves the bound stream untouched.
            //
            // Indexed draws never arrive here — vanilla builds their index buffer
            // with RenderSystem.getSequentialBuffer(mode), which already performs
            // this expansion. That is why chunk terrain was always correct and a
            // bare sky fan was not.
            if (program.vbLayout() != null && pipelineMode != null
                    && BgfxState.needsExpansion(pipelineMode)) {
                int n = bindExpandedIndexBuffer(firstVertex, vertexCount);
                if (n > 0) {
                    if (vertexBuffer.arenaBacked()) {
                        vertexBuffer.bindArenaVertex(firstVertex, vertexCount,
                                program.vbLayout());
                    } else {
                        vertexBuffer.bindOwnedVertex(firstVertex, vertexCount);
                    }
                    finishExpandedDraw(n, firstVertex, vertexCount);
                    return;
                }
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
        if (!DEBUG_TEXTURE_TRACE) return;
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
    private static final java.util.Map<String, Integer> DEBUG_DUMPED =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>());

    /** One-shot guard for {@code thermite.packDump}; keys are pack member names. */
    private static final java.util.Map<String, Integer> DEBUG_PACK_DUMPED =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>());

    /**
     * Pass/sampler pairs already reported as sampling the item atlas.
     *
     * <p>Static because the diagnostic is global: the interesting fact is whether
     * <em>any</em> draw samples that texture, and the GUI pass that does is
     * reconstructed every frame.
     */
    private static final java.util.Set<String> ITEMS_SAMPLED =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    /**
     * How many occurrences of each uniform to print under {@code thermite.uniformDump}.
     *
     * <p>More than one because the interesting question for {@code ChunkPosition} is
     * whether it <em>varies</em> between sections. A single dump proves only that the
     * member is bound at all; a terrain drawn at the wrong place can have a perfectly
     * plausible first value. Four is enough to spot a constant.
     */
    private static final int UNIFORM_DUMP_REPEATS = 4;

    private void flushDraw(int indexCount, int firstIndex, int baseVertex) {
        long t0 = DRAW_PROFILE ? System.nanoTime() : 0L;
        if (!bindVertexBuffer(baseVertex, VERTEX_COUNT_UNBOUNDED)) {
            drawsDropped++;
            if (tracing()) trace.add("drop indexed: no usable vertex stream idx=" + indexCount);
            return;
        }
        long t1 = DRAW_PROFILE ? System.nanoTime() : 0L;
        if (!bindIndexBuffer(firstIndex, indexCount)) {
            drawsDropped++;
            if (tracing()) trace.add("drop indexed: no usable index buffer idx=" + indexCount);
            return;
        }
        long t2 = DRAW_PROFILE ? System.nanoTime() : 0L;
        applyStateAndBindings();
        long t3 = DRAW_PROFILE ? System.nanoTime() : 0L;
        submit();
        long t4 = DRAW_PROFILE ? System.nanoTime() : 0L;
        submitShadow(indexCount, firstIndex, baseVertex);
        if (DRAW_PROFILE) {
            long t5 = System.nanoTime();
            profBindVertex += t1 - t0;
            profBindIndex += t2 - t1;
            profState += t3 - t2;
            profSubmit += t4 - t3;
            profShadow += t5 - t4;
            profCalls++;
        }
        drawsSubmitted++;
        if (tracing()) {
            StringBuilder tex = new StringBuilder();
            for (var e : textures.entrySet()) {
                if (tex.length() > 0) tex.append(", ");
                tex.append(e.getKey()).append('=').append(labelOf(e.getValue()));
            }
            int submitView = submitView();
            trace.add("drawIndexed idx=" + indexCount + " first=" + firstIndex
                    + " base=" + baseVertex + " prog=" + program.handle()
                    + " tex={" + tex + "}"
                    + " blocks=" + pendingUniformBlocks.keySet()
                    + " state=0x" + Long.toHexString(state)
                    + " view=" + submitView + " fb=0x"
                    + Integer.toHexString(submitView == view
                            ? frameBufferHandle
                            : (entryViewByEntry.containsKey(packEntry)
                                    ? entryViewByEntry.get(packEntry)[1]
                                    : frameBufferHandle))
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
     * Uploads the expanded triangles for a quad or fan draw and binds them.
     *
     * <p>Only reached for non-indexed draws in a mode bgfx has no topology for; see
     * {@link BgfxState#needsExpansion}. The indices are 0-relative to the draw's
     * first vertex, because the vertex stream is bound at that vertex and bgfx adds
     * the stream start to every index.
     *
     * <p>One scratch buffer per pass, grown on demand: the alternative is a
     * device buffer per draw, and the sky submits these per frame. 16-bit indices
     * are always sufficient here — the expansion covers one draw's vertex range, and
     * vanilla never exceeds 65535 vertices in a single quad or fan.
     *
     * @return the number of indices to draw, or 0 when the vertex count cannot form
     *         a triangle (in which case the caller draws unexpanded, as before)
     */
    private int bindExpandedIndexBuffer(int firstVertex, int vertexCount) {
        int[] indices = BgfxState.expandTopology(pipelineMode, vertexCount);
        if (indices == null) return 0;
        if (indices.length > expandedIndices.length) {
            expandedIndices = new int[Math.max(indices.length, expandedIndices.length * 2)];
        }
        System.arraycopy(indices, 0, expandedIndices, 0, indices.length);

        byte[] bytes = new byte[indices.length * 2];
        for (int i = 0; i < indices.length; i++) {
            int v = indices[i] & 0xffff;
            bytes[i * 2] = (byte) v;
            bytes[i * 2 + 1] = (byte) (v >>> 8);
        }

        if (expandIndexHandle == BgfxNative.INVALID_HANDLE || expandIndexCapacity < bytes.length) {
            if (expandIndexHandle != BgfxNative.INVALID_HANDLE) {
                BgfxNative.destroyDynamicIndexBuffer(expandIndexHandle);
                expandIndexHandle = BgfxNative.INVALID_HANDLE;
            }
            int size = Math.max(bytes.length, 512);
            byte[] zeroed = new byte[size];
            int handle = BgfxNative.createDynamicIndexBuffer(zeroed, false, true);
            if (handle == BgfxNative.INVALID_HANDLE) {
                // Cannot express the geometry; the caller falls back to the
                // unexpanded draw, which is the pre-existing behaviour.
                return 0;
            }
            expandIndexHandle = handle;
            expandIndexCapacity = size;
        }
        BgfxNative.updateDynamicIndexBuffer(expandIndexHandle, 0, bytes);
        BgfxNative.setDynamicIndexBuffer(expandIndexHandle, 0, indices.length);
        return indices.length;
    }

    /** Applies state and submits an expanded quad/fan draw, then traces it. */
    private void finishExpandedDraw(int indexCount, int firstVertex, int vertexCount) {
        applyStateAndBindings();
        submit();
        // Deliberately no shadow draw. Reaching here means a NON-indexed draw in
        // QUADS or TRIANGLE_FAN, which in vanilla's world pass is the sky, the
        // celestial bodies and the clouds — none of which casts, and none of which
        // is in {@link PackShadow#CASTERS}. The geometry also lives in a scratch
        // index buffer bound through {@code setDynamicIndexBuffer} rather than the
        // {@link #indexBuffer} field that {@link #submitShadow} re-binds, so there
        // is nothing here for it to submit even if an entry did cast.
        drawsSubmitted++;
        if (tracing()) {
            trace.add("drawExpanded mode=" + pipelineMode + " idx=" + indexCount
                    + " first=" + firstVertex + " count=" + vertexCount
                    + " prog=" + program.handle()
                    + " view=" + view + " fb=0x" + Integer.toHexString(frameBufferHandle));
        }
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
        long use = DEBUG_FORCE_STATE
                ? 0x000000000000000fL   // WRITE_RGB|WRITE_A, no depth test, no cull
                : state;
        if (flippedTarget) {
            // Negating clip-space Y mirrors the draw, which reverses the winding
            // of every triangle. Swap the cull mode so the faces vanilla intended
            // to be front-facing stay front-facing. Disabling culling instead
            // would "work" for full-cover quads but would also draw the inside of
            // every world surface into a post-effect target, so the mapping is
            // swapped rather than dropped.
            boolean cw = (use & BgfxState.CULL_CW) != 0;
            boolean ccw = (use & BgfxState.CULL_CCW) != 0;
            if (cw || ccw) {
                use &= ~(BgfxState.CULL_CW | BgfxState.CULL_CCW);
                if (cw) use |= BgfxState.CULL_CCW;
                if (ccw) use |= BgfxState.CULL_CW;
            }
        }
        if (DEBUG_NO_CULL) {
            // Disable face culling only, leaving depth test and writes intact.
            // forceState also drops depth, which confounds any winding test, so
            // this is the clean A/B for "is the missing-face bug culling?".
            use &= ~(BgfxState.CULL_CW | BgfxState.CULL_CCW);
        }
        if (DEBUG_INVERT_CULL) {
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
        //
        // A flipped target needs no conversion. Vanilla measures its scissor from
        // the bottom of the target, and flipping clip Y moved the content that
        // vanilla calls row 0 to storage row 0 — which is the top in bgfx's
        // coordinates. So vanilla's y is already a top-origin offset there, and
        // applying the mirror would put the clip at the wrong end.
        if (scissorX >= 0 && !DEBUG_NO_SCISSOR) {
            // Vanilla measures in the window's framebuffer pixels; the viewport this
            // draw goes into is the (possibly smaller) render-scaled drawable. At 100%
            // these are the same number and the arithmetic below is a no-op; at any
            // other scale an unscaled scissor would clip the wrong rectangle — the
            // visible symptom is GUI icons and text cut off toward one corner, with
            // the offset growing toward the far edge.
            //
            // The scale is derived from the pass's own target rather than read from the
            // config, so a pass that legitimately renders at native size (an offscreen
            // target that is not the backbuffer) is unaffected.
            int sx = scissorX;
            int sy = scissorY;
            int sw = scissorW;
            int sh = scissorH;
            int nativeW = BgfxContext.nativeWidth();
            int nativeH = BgfxContext.nativeHeight();
            if (scalesWithRenderScale && nativeW > 0 && targetWidth != nativeW) {
                sx = scaleCoord(scissorX, targetWidth, nativeW);
                sy = scaleCoord(scissorY, targetHeight, nativeH);
                // Width/height are measured as a span, so they scale by the same ratio
                // but must round to at least one pixel: a 1-pixel scissor that rounds
                // to zero becomes an empty or full-target clip, both wrong.
                sw = Math.max(1, scaleCoord(scissorW, targetWidth, nativeW));
                sh = Math.max(1, scaleCoord(scissorH, targetHeight, nativeH));
            }
            int top = flippedTarget ? sy : targetHeight - sy - sh;
            // Diagnostic for the item-atlas fill. Vanilla's scissor is always
            // bottom-left origin (it is passed to glScissor), and the item renderer
            // additionally pre-converts its top-down allocation rect by calling
            // y' = atlasHeight - allocY - allocSize. So for that one target the value
            // arriving here is already a bottom-origin coordinate, and this branch
            // forwards it as a TOP-origin one. Logged with the target height so the
            // resulting storage band can be compared against a readback of the atlas:
            // a mismatch between where the scissor lands and where the atlas metadata
            // says the icon is, is invisible in the image and is the whole bug.
            if (DEBUG_ITEMS_TRACE && isItemAtlasTarget()) {
                recordItemAtlasRow(top, sh);
                if (ITEMS_SCISSOR_REPORTED.incrementAndGet() <= 4) {
                    LOG.info("item-atlas scissor raw=({},{} {}x{}) flipped={} targetH={} "
                                    + "-> topOriginY={} storageRows=[{},{})",
                            sx, sy, sw, sh, flippedTarget,
                            targetHeight, top, top, top + sh);
                }
            }
            BgfxNative.setScissor(sx, top, sw, sh);
        }

        warnOnceDepthMissing();
        bindTextures();
        bindUnboundPackSamplers();
        warnCelestialWithoutTex();
        bindUniforms();
    }

    /** Celestial passes already warned about having no texture bound. */
    private static final java.util.Set<String> CELESTIAL_NO_TEX_WARNED =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    /**
     * Warns when {@code gbuffers_skytextured} runs with its {@code tex} unbound.
     *
     * <p>That program has no other way to tell the sun and moon apart. Thermite
     * defines neither {@code IS_IRIS} nor {@code IS_ANGELICA}, so the
     * {@code renderStage} branch is compiled out and the fallback runs:
     *
     * <pre>
     *   vec2 tSize = textureSize(tex, 0);
     *   bool tSizeCheck = abs(tSize.y - 264.0) &lt; 248.5;   // 16..512
     *   bool isSun  = tSizeCheck &amp;&amp; sunSideCheck;
     *   bool isMoon = tSizeCheck &amp;&amp; !sunSideCheck;
     * </pre>
     *
     * <p>An unbound sampler reads as zero, so {@code tSize} is {@code (0,0)},
     * {@code tSizeCheck} is false, and both quads fall through to the
     * {@code Custom Sky} branch — the sun and moon draw as a second sky rather
     * than as a disc. The image is still "sky", so nothing looks broken; what is
     * missing is the sun.
     *
     * <p>This is a warning rather than an assertion because it cannot fail at
     * startup: whether {@code Sampler0} is bound is a property of the draw, and
     * vanilla's celestial pass does supply it. The interesting case is the one
     * where it stops being supplied — a vanilla version that renames the sampler,
     * or a {@link PackPipelineMap#SAMPLER_ALIAS} entry that stops matching.
     * Reported once per pass so a per-frame warning cannot bury the log.
     *
     * <p>Deliberately does <b>not</b> bind a fallback texture. Any stand-in would
     * have the wrong height, would classify as sky just the same, and would look
     * like the bind had been handled.
     */
    private void warnCelestialWithoutTex() {
        if (!packOverridden || !"gbuffers_skytextured".equals(packEntry)) return;
        // `Sampler0` is what vanilla binds and `tex` is the pack's name for it;
        // bindTextures accepts either, so both are checked here.
        if (textures.containsKey("Sampler0") || textures.containsKey("tex")) return;
        if (CELESTIAL_NO_TEX_WARNED.add(safeLabel(label))) {
            LOG.warn("pass '{}' substitutes gbuffers_skytextured but binds no texture "
                            + "for its `tex` sampler; it cannot tell sun from moon by texture "
                            + "height and will draw both as sky. Expected a Sampler0 bind on "
                            + "pipeline minecraft:pipeline/celestial.",
                    safeLabel(label));
        }
    }

    /**
     * The texture to bind for a pack {@code shadow*} sampler, or 0 when there is
     * no map this frame.
     *
     * <p>The four names split in two, and the split is the whole reason the map is
     * an MRT rather than depth-only:
     *
     * <ul>
     *   <li>{@code shadowtex0}/{@code shadowtex1} are the <b>depth</b> attachment,
     *       sampled with a comparison. {@code shadowtex1} is the same texture as
     *       {@code shadowtex0} here: the two differ in Iris only because translucent
     *       geometry is drawn into the second one, and no translucent geometry is
     *       submitted to the shadow pass yet. That makes them equal for the opaque
     *       case, which is the case this pass covers, and it is a strict improvement
     *       on reading a 1x1 placeholder.</li>
     *   <li>{@code shadowcolor0}/{@code shadowcolor1} are the two <b>colour</b>
     *       attachments, sampled as ordinary texels. Binding the depth texture to
     *       one of these — or the reverse — is silent: the shader's declared
     *       texture type would not match the resource, and Metal validates that
     *       when bgfx builds the pipeline.</li>
     * </ul>
     */
    private static int shadowSamplerTarget(String name) {
        return switch (name) {
            case "shadowtex0", "shadowtex1" -> PackShadow.depthTexture();
            case "shadowcolor0" -> PackShadow.colourTexture(0);
            case "shadowcolor1" -> PackShadow.colourTexture(1);
            // A future entry this renderer has not been taught about: refuse the
            // bind rather than guess which attachment it meant.
            default -> 0;
        };
    }

    /**
     * The bind flags for a pack {@code shadow*} sampler.
     *
     * <p>Only the depth attachments get {@code COMPARE_LEQUAL}: they are read with
     * {@code shadow2D}, which is a sampler-comparison op on Metal and requires the
     * bound texture to be a {@code depth2d<float>} bound with a comparison sampler.
     * Without the flag the same call returns a raw depth, and {@code GetShadow}
     * scales the sun by a number unrelated to occlusion — an error that renders
     * rather than failing.
     *
     * <p>The colour attachments must NOT get it. They are read with
     * {@code texture2D}, and a comparison sampler there is a pipeline mismatch.
     *
     * <p>Clamp on both: the map is sampled with explicit sun-space coordinates that
     * run slightly past the edge for a fragment at the boundary of the shadow
     * volume, and wrapping would fold the opposite edge's occluder onto it.
     */
    private static int shadowSamplerFlags(String name) {
        // BGFX_SAMPLER_U_CLAMP | BGFX_SAMPLER_V_CLAMP
        int clamp = (int) (0x00000002L | 0x00000008L);
        return switch (name) {
            case "shadowtex0", "shadowtex1" ->
                // BGFX_SAMPLER_COMPARE_LEQUAL. 0x00020000, not 0x00010000: that
                // lower bit is COMPARE_LESS, which is a different function and
                // would make the comparison strict ("is the fragment nearer than
                // the stored depth" rather than "no farther"), so a surface lying
                // exactly on its own depth would shadow itself. See
                // BgfxTexture.SAMPLER_COMPARE_LEQUAL, which states the value once
                // for the fallback path; it is private there, so it is repeated.
                    clamp | 0x00020000;
            case "shadowcolor0", "shadowcolor1" -> clamp;
            default -> clamp;
        };
    }

    /**
     * Binds a stand-in texture into every pack sampler the pass left unbound.
     *
     * <p>Vanilla supplies textures only under its own names ({@code Sampler0}, the
     * lightmap), so every pack sampler outside that set arrives here unbound. Two
     * families matter and they need different stand-ins:
     *
     * <ul>
     *   <li><b>{@code shadow*}</b> — {@link PackShadow} renders a real map, so these
     *       resolve to its attachments when the map exists this frame. What the
     *       fallback is for is the case where it does not: {@code -Dthermite.noShadows},
     *       a failed creation, or a pass that runs before {@code beginFrame}. An
     *       invalid bind then reads 0, and Complementary treats 0 as "fully
     *       shadowed": {@code GetShadow} returns
     *       {@code (shadowcol * (1 - shadow0)) + shadow0}, i.e. 0, and the whole
     *       direct-sun term is multiplied by it. What makes that a recognisable
     *       symptom rather than uniform darkness is the distance guard around it —
     *       the pack samples the shadow map only while
     *       {@code shadowLength = shadowDistance * 0.9167 - lViewPos > 0}, which
     *       with {@code shadowDistance = 192} stops at 176 blocks. Hence "about 12
     *       chunks around me is dark, past that it is sunny". A 1x1 depth texture
     *       holding 1.0 makes every comparison read "not shadowed", leaving
     *       {@code shadowMult} at 1.0: not a shadow implementation, the absence of
     *       one made explicit — and the right answer for a frame with no map,
     *       which is still better than reading unbound memory.</li>
     *   <li><b>{@code colortex*}, {@code depthtex*}, {@code gaux*}</b> — the
     *       deferred chain's buffers. {@link PackGbuffer} owns the ones this
     *       renderer actually produces; anything else it cannot source resolves to
     *       a cleared 1x1 placeholder, because a defined zero is a term that
     *       switches off whereas uninitialised memory is noise. The water surface
     *       is the case that made this concrete: it samples {@code depthtex1} on
     *       every fragment, and an unbound read there dithers over exactly the
     *       water area.</li>
     * </ul>
     *
     * <p>Deliberately does not invent values for anything else. {@code noisetex},
     * for instance, is only read behind pack features that are off by default, so
     * leaving it unbound costs nothing — binding an arbitrary texture to it would
     * be a guess that shows up as textured noise the moment such a feature is on.
     */
    private void bindUnboundPackSamplers() {
        if (!packOverridden) return;
        if (program.samplerStages().isEmpty()) return;

        for (var e : program.samplerStages().entrySet()) {
            String name = e.getKey();

            // Already bound by the pass under either its pack name or vanilla's.
            if (textures.containsKey(name)) continue;
            if (textures.containsKey(PackPipelineMap.vanillaSamplerName(name))) continue;

            int sampler = program.samplerHandle(name);
            if (sampler == 0xffff || sampler == 0) continue;

            if (name.startsWith("shadow")) {
                // The map this renderer actually fills, when there is one. The
                // depth attachments are sampled with a comparison
                // ({@code shadow2D}), so the bind flags must include
                // COMPARE_LEQUAL — and they REPLACE the texture's creation flags
                // rather than merging, which is why they are stated here rather
                // than taken from the texture.
                int handle = shadowSamplerTarget(name);
                int flags = shadowSamplerFlags(name);
                // Both 0 and INVALID_HANDLE mean "no map": the accessors in
                // {@link PackShadow} answer 0 before a frame has begun, and
                // {@link PackShadowMap} answers 0xffff for a handle it cannot
                // source. Testing only for 0 would pass 0xffff to bgfx as a
                // texture handle.
                if (handle == 0 || handle == BgfxNative.INVALID_HANDLE) {
                    // No map this frame: fall back to the 1x1 "fully lit"
                    // texture, which makes the absence explicit rather than
                    // reading unbound memory as "fully shadowed". See the class
                    // note above.
                    handle = BgfxTexture.shadowFallbackHandle();
                    flags = BgfxTexture.shadowFallbackSamplerFlags();
                }
                if (handle == 0) continue;
                BgfxNative.setTexture(e.getValue(), sampler, handle, flags);
                if (tracing()) {
                    trace.add("SHADOW-BIND " + name + " stage=" + e.getValue()
                            + " tex=0x" + Integer.toHexString(handle)
                            + " flags=0x" + Integer.toHexString(flags));
                }
                continue;
            }

            int handle = PackGbuffer.samplerTarget(name);
            if (handle == BgfxNative.INVALID_HANDLE) continue;

            // Clamp only: these are screen-sized buffers and the pack samples them
            // with screen coordinates, so wrap would read the opposite edge. No
            // point/mip flags — none of them has a mip chain.
            BgfxNative.setTexture(e.getValue(), sampler, handle,
                    (int) (0x00000002L | 0x00000008L));
            if (tracing()) {
                trace.add("GBUFFER-FALLBACK " + name + " stage=" + e.getValue()
                        + " tex=0x" + Integer.toHexString(handle));
            }
        }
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
            // A pack program declares its own sampler names (tex, noisetex, ...)
            // while bindTexture always arrives with vanilla's (Sampler0, Sampler2).
            // Without the translation the name is not in the pack's sampler table,
            // stage stays -1, and every pack texture bind is dropped.
            String lookup = packOverridden
                    ? PackPipelineMap.packSamplerName(e.getKey())
                    : e.getKey();
            int stage = program.samplerStage(lookup);
            if (stage < 0) {
                if (tracing()) trace.add("SAMPLER-DROP name=" + e.getKey()
                        + " tex=" + labelOf(e.getValue()) + " (stage<0, not in program)");
                continue;
            }
            int sampler = program.samplerHandle(lookup);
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
            BgfxTexture tex = e.getValue().texture() instanceof BgfxTexture bt ? bt : null;
            int flags = samplerFlags(s, tex);
            if (tex != null && BgfxTexture.itemsAtlasHandle != 0
                    && tex.handleOrZero() == BgfxTexture.itemsAtlasHandle) {
                sampledItemAtlas = true;
            }
            // A bind whose flags lack CLAMP is wrapping, so any UV exactly on a
            // tile edge reads texels from the opposite side of the texture. For a
            // sprite atlas whose padding is transparent that is a dark fringe at the
            // tile corners, which is a reported symptom not explained by anything
            // else. Reported once per (pass, stage, texture) so it cannot flood.
            if ((flags & 0x0000000a) != 0x0000000a
                    && SAMPLER_NO_CLAMP.add(safeLabel(label) + "|" + e.getKey()
                            + "|" + labelOf(e.getValue()))) {
                LOG.warn("sampler without CLAMP: pass '{}' stage={} tex='{}' "
                                + "sampler={} flags=0x{}",
                        safeLabel(label), stage, labelOf(e.getValue()),
                        s == null ? "null" : s.getClass().getSimpleName(),
                        Integer.toHexString(flags));
            }
            // Diagnostic: which texture does a pass actually sample when we expect
            // it to be drawing item icons? Two distinct textures are involved and
            // mixing them up sends the investigation to the wrong one: the sprite
            // atlas the item *textures* are stitched into
            // (minecraft:textures/atlas/items.png) and the render target the item
            // *models* are rasterised into ("UI items atlas"). An icon that appears
            // for a frame and is then covered is a sequencing question, so what
            // matters is which of these the GUI pass binds and in what order.
            // The key includes the bound HANDLE, not just the label. Keying on the
            // label alone reports only the first atlas generation ever sampled: the
            // 512->1024 resize keeps the label "UI items atlas" while changing the
            // underlying handle, so the post-resize sampling — the one that would
            // reveal icons vanishing — was silently suppressed as a duplicate.
            if (DEBUG_ITEMS_DUMP
                    && ITEMS_SAMPLED.add(safeLabel(label) + "|" + e.getKey()
                            + "|" + labelOf(e.getValue())
                            + "|" + Integer.toHexString(handle))) {
                String texLabel = labelOf(e.getValue());
                if (handle == BgfxTexture.itemsAtlasHandle
                        || (texLabel != null && texLabel.toLowerCase().contains("item"))) {
                    // The sampler state, not just its name: "icons missing / blurry
                    // with a black halo at the corners" is a filtering or wrap bug,
                    // and neither is visible from the texture handle. Linear + repeat
                    // at a tile edge pulls in texels from the opposite side of the
                    // atlas, which is exactly a dark fringe on the corners; linear
                    // minification across the transparent padding is the blur.
                    // The bound handle and the CURRENT atlas handle are both printed:
                    // "the GUI samples something called UI items atlas" is not the
                    // same fact as "the GUI samples the atlas that is live now".
                    // After a resize those differ if a stale view is still in flight,
                    // and that is invisible from the label alone.
                    // The sampled texture's own dimensions are printed because the
                    // item atlas is destroyed and recreated at a LARGER size when the
                    // icon set grows (512 -> 1024 on first opening the creative
                    // inventory). A GUI pass that keeps a size derived from the
                    // previous generation — or samples the new 1024 texture using
                    // UVs laid out for 512 — draws icons into the wrong place while
                    // the texture itself looks perfectly populated in a readback.
                    // "Flashes once then vanishes on first open" is the shape of that
                    // resize, so the dimensions are the fact that separates it from a
                    // drawing or sampling failure.
                    LOG.info("SAMPLES '{}': pass '{}' view={} fb=0x{} sampler={} stage={} "
                                    + "flags=0x{} min={} mag={} lod={} aniso={} "
                                    + "handle=0x{} texWH={}x{} currentAtlas=0x{} "
                                    + "currentWH={}x{} same={}",
                            texLabel, safeLabel(label), view,
                            Integer.toHexString(frameBufferHandle), e.getKey(), stage,
                            Integer.toHexString(flags),
                            s == null ? "null" : s.getMinFilter(),
                            s == null ? "null" : s.getMagFilter(),
                            s == null ? "null" : s.getMaxLod(),
                            s == null ? -1 : s.getMaxAnisotropy(),
                            Integer.toHexString(handle),
                            tex == null ? -1 : tex.getWidth(0),
                            tex == null ? -1 : tex.getHeight(0),
                            Integer.toHexString(BgfxTexture.itemsAtlasHandle),
                            BgfxTexture.itemsAtlasWidth, BgfxTexture.itemsAtlasHeight,
                            handle == BgfxTexture.itemsAtlasHandle);
                }
            }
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
        if (packOverridden) {
            bindPackUniforms();
            return;
        }
        // One reusable native scratch segment for the whole draw path.
        //
        // bgfx's setUniform copies the bytes it is handed
        // (UniformBuffer::writeUniform -> write -> bx::memCopy), so the source is
        // only read during the call and a single buffer can be reused for every
        // member of every block of every draw.
        //
        // This used to open an Arena.ofConfined per draw and bump-allocate a
        // fresh segment per member. Even with that arena hoisted out of the member
        // loop, opening and closing a confined arena is not free: it registers
        // with the VM's arena bookkeeping and creates a resource scope. At 686
        // draws a frame, each expanding several uniform blocks, that was on the
        // order of thousands of arena lifecycles per frame for a 64-byte copy.
        // The per-draw Arena was a real improvement over a per-member Arena, but
        // it was still paying setup cost per draw for scratch space that never
        // changes size.
        //
        // Arena.ofAuto is used rather than a shared arena on purpose: this buffer
        // outlives individual calls and must not be tied to any one thread or
        // try-with-resources block, and it is a single allocation for the life of
        // the process.
        MemorySegment seg = uniformScratch();
        for (var blockEntry : pendingUniformBlocks.entrySet()) {
            java.util.List<BgfxPipelineResolver.UniformSlot> members =
                    program.uniformBlocks().get(blockEntry.getKey());
            if (members == null) continue; // block not present in this program
            byte[] block = blockEntry.getValue();

            // Already sorted by blockOffset, once, when the program was built.
            //
            // Every bgfx_set_uniform call writes `vec4s * 16` bytes, and a
            // scalar member's vec4 count is 1 — so setting UPadding at offset
            // 128 also writes offsets 132..143, covering VPadding (132) and
            // MipMapLevel (136). That is harmless only if the later members are
            // written *afterwards*. Emitting in ascending offset order makes each
            // member's trailing overshoot get rewritten by the members that
            // follow it, which is exactly what SpriteAnimationInfo's padding needs.
            // The sort lives in BgfxPipelineResolver.groupByBlock; doing it here
            // meant a fresh ArrayList and a comparator sort per block per draw.
            for (BgfxPipelineResolver.UniformSlot m : members) {
                    // An integer member has no handle: bgfx's Metal backend cannot
                    // classify it and would assert. It is already zero in the
                    // constant buffer, which is the best available value.
                    if (m.unbindable()) continue;
                    int off = m.blockOffset();
                    int len = m.bytes();
                    int vec4s = m.setUniformNum();
                    // Clamp to what the source block actually contains rather than
                    // skipping outright. A scalar member claims a 16-byte vec4 slot
                    // in the destination, but its std140 source is only 4 bytes, so
                    // the *last* members of a block sit close to the end and
                    // `off + 16` overruns a block that does contain them.
                    // SpriteAnimationInfo is exactly this shape: 140 bytes of
                    // payload, where UPadding@128, VPadding@132 and MipMapLevel@136
                    // are the tail. Skipping them left the sprite blit's UV padding
                    // at zero.
                    if (off >= block.length) continue;
                    len = Math.min(len, block.length - off);
                    if (len <= 0) continue;
                    byte[] src = block;
                    String memberName = m.name();
                    boolean intAsVec4 = m.kind() == 4;
                    if (DEBUG_UNIFORM_DUMP) {
                        int seen = DEBUG_DUMPED.merge(blockEntry.getKey() + "/" + memberName,
                                1, Integer::sum);
                        if (seen <= UNIFORM_DUMP_REPEATS) {
                        // Several occurrences, not one: the interesting question for
                        // ChunkPosition is whether it *varies* between sections. A
                        // single dump proves only that the member is bound at all,
                        // and terrain drawn at the wrong place can have a perfectly
                        // plausible first value. Also prints the actual chunk origin,
                        // atlas size, and — for LightmapInfo — the SkyFactor /
                        // BlockFactor floats. A chunk shader sampling the wrong
                        // TextureSize draws black and a wrong ChunkPosition draws at
                        // the origin; both are invisible from the API, so read the
                        // bytes instead of guessing.
                        int dumpN = Math.min(len, 16) / 4;
                        StringBuilder sb = new StringBuilder();
                        for (int i = 0; i < dumpN; i++) {
                            int bits = ((src[off + i * 4] & 0xff))
                                  | ((src[off + i * 4 + 1] & 0xff) << 8)
                                  | ((src[off + i * 4 + 2] & 0xff) << 16)
                                  | ((src[off + i * 4 + 3] & 0xff) << 24);
                            if (i > 0) sb.append(", ");
                            if (intAsVec4) {
                                sb.append(bits);
                            } else {
                                sb.append(String.format("%.4f", Float.intBitsToFloat(bits)));
                            }
                        }
                        System.out.printf("uniformDump %s.%s off=%d len=%d vals=[%s]%n",
                                blockEntry.getKey(), memberName, off, len, sb);
                        }
                    }
                    if (!DEBUG_NO_PROJ_FIX
                            && m.kind() == 1 && "ProjMat".equals(memberName)) {
                        // Only a mat4 (kind 1) is a candidate for the NDC conversion
                        // and only the projection needs it; requiring the name
                        // guards against touching ModelViewMat, which is also a
                        // mat4.
                        len = adjustProjection(block, off, projectionBytes);
                        src = projectionBytes;
                        off = 0;
                    }
                    // The Y orientation is handled in the vertex shader (see
                    // flippedTarget), not by rewriting a projection matrix here. A
                    // matrix is only reached by shaders that multiply by one, and
                    // the lightmap is generated by screenquad.vsh, which builds
                    // gl_Position from gl_VertexID and multiplies by nothing.

                    // Zero-filled before the copy. bgfx uploads `vec4s * 16` bytes
                    // per set_uniform regardless of how many source bytes a member
                    // actually has, so the tail past `len` is read. Leaving it
                    // uninitialised writes heap garbage into the neighbouring
                    // members of _mtl_u — for SpriteAnimationInfo that is the
                    // padding/level tail immediately after UPadding.
                    //
                    // The segment is reused for every member of every draw, so it
                    // has to be re-zeroed each time: `len` shrinks and grows between
                    // members, and a shorter member would otherwise inherit the
                    // previous member's tail.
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
                        // which is rewritten a few entries later in this same loop.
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
                            if (DEBUG_NO_RGSS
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

    /**
     * The scratch segment {@link #bindUniforms} copies each uniform datum into.
     *
     * <p>One allocation for the life of the process, because bgfx copies whatever
     * it is handed before returning ({@code UniformBuffer::writeUniform ->
     * bx::memCopy}). Reuse is therefore safe, and it removes an arena lifecycle and
     * an allocation from a path that runs per uniform member of every draw.
     *
     * <p>Sized for the largest possible read, not the largest possible datum. A
     * mat4 is 64 bytes, but a mat3 is passed with {@code _num == 3} and bgfx sizes
     * it at 36 bytes per unit — so the actual read is 108 bytes. The old
     * per-member {@code max(len, 64)} allocation was 64 bytes in that case too,
     * which would have over-read; no mat3 exists in the current shader corpus, so
     * it never fired. 112 covers it with room for the 16-byte alignment.
     *
     * <p>{@code Arena.ofAuto} rather than {@code ofConfined}: the segment is not
     * owned by any one call or thread scope, and auto arenas allow access from any
     * thread while still being reclaimed when the segment becomes unreachable.
     */
    private static MemorySegment uniformScratch() {
        MemorySegment segment = UNIFORM_SCRATCH;
        if (segment == null) {
            UNIFORM_SCRATCH = segment =
                    Arena.ofAuto().allocate(UNIFORM_SCRATCH_BYTES, 16);
        }
        return segment;
    }

    /** Bytes reserved for one uniform datum; sized for a mat3's 108-byte read. */
    private static final int UNIFORM_SCRATCH_BYTES = 112;

    /** Lazily created by {@link #uniformScratch()}. */
    private static MemorySegment UNIFORM_SCRATCH;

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
     * <h2>Why this writes into a shared buffer</h2>
     *
     * <p>This runs once per draw for any pipeline with a {@code ProjMat} member, so
     * it is on the hot path. The previous version allocated a {@code float[16]}, a
     * wrapping {@code ByteBuffer}, a {@code FloatBuffer}, and a fresh {@code byte[64]}
     * per call, and called {@code BgfxNative.homogeneousDepth()} — which is a
     * native {@code bgfx_get_caps} downcall plus a {@code MemorySegment.ofAddress}
     * — to decide which branch to take.
     *
     * <p>Now the depth convention is resolved once, and the result is written into
     * a caller-supplied scratch buffer, so a steady-state draw allocates nothing.
     *
     * @param out receives the 64 adjusted bytes; must be at least 64 long
     * @return the number of bytes to upload (64, or {@code block.length - off}
     *         when the source is itself short)
     */
    private static int adjustProjection(byte[] block, int off, byte[] out) {
        // Only rescale when the backend actually wants [0,1].
        //
        // The conversion used to be unconditional, which was a guess: the whole
        // point of exposing BgfxNative.homogeneousDepth() is to make it a fact.
        // Applying the remap on a backend that already reports [-1,1] would shove
        // the near half of the depth range out of the clip volume and clip distant
        // terrain — sky-blue holes in far hills.
        if (HOMOGENEOUS_DEPTH) {
            // Backend wants GL's [-1,1] convention, so pass the matrix through
            // unchanged. Copy only into `out` when the source is a different array,
            // and report the real length so the caller uploads the right byte count.
            int n = Math.min(64, block.length - off);
            if (block != out) System.arraycopy(block, off, out, 0, n);
            return n;
        }
        // z remap: new_row2 = 0.5*row2 + 0.5*row3. Row 2 is the depth output and
        // row 3 is w. In column-major, row r of column col is at col*4+r.
        //
        // Read and write the depth row column-by-column rather than materialising
        // all 16 floats. Only four elements change, and the untouched columns can
        // be copied straight through.
        //
        // The bytes are read and written through little-endian bit ops rather than
        // a wrapping ByteBuffer: ByteBuffer.wrap allocates a new object (plus its
        // view state) on every call, and this is a per-draw path.
        if (block != out) System.arraycopy(block, off, out, 0, 64);
        for (int col = 0; col < 4; col++) {
            int depthAt = col * 16 + 8;   // col*4 floats * 4 bytes, row 2
            int wAt = col * 16 + 12;      // col*4 floats * 4 bytes, row 3
            float depth = Float.intBitsToFloat(readIntLE(out, depthAt));
            float w = Float.intBitsToFloat(readIntLE(out, wAt));
            writeIntLE(out, depthAt, Float.floatToRawIntBits(0.5f * depth + 0.5f * w));
        }
        return 64;
    }

    /** Little-endian int32 read; matches vanilla's std140 byte order on all hosts. */
    private static int readIntLE(byte[] a, int i) {
        return (a[i] & 0xff)
                | ((a[i + 1] & 0xff) << 8)
                | ((a[i + 2] & 0xff) << 16)
                | ((a[i + 3] & 0xff) << 24);
    }

    /** Little-endian int32 write; the inverse of {@link #readIntLE}. */
    private static void writeIntLE(byte[] a, int i, int v) {
        a[i] = (byte) v;
        a[i + 1] = (byte) (v >>> 8);
        a[i + 2] = (byte) (v >>> 16);
        a[i + 3] = (byte) (v >>> 24);
    }

    /**
     * True when the backend reports GL-style {@code [-1,1]} clip depth.
     *
     * <p>Cached because {@link BgfxNative#homogeneousDepth()} is a native
     * {@code bgfx_get_caps} call plus a segment reinterpret, and the answer cannot
     * change once the backend is initialised. Reading it per draw, for every
     * {@code ProjMat}, was a downcall on the hot path for a constant.
     */
    private static final boolean HOMOGENEOUS_DEPTH = BgfxNative.homogeneousDepth();

    /** Scratch for {@link #adjustProjection}; one per pass, reused every draw. */
    private final byte[] projectionBytes = new byte[64];

    /**
     * Binds a pack program's uniforms, translated from the blocks vanilla supplied.
     *
     * <p>Vanilla's blocks are keyed by <em>its</em> names ({@code Projection},
     * {@code ChunkSection}), and the pack's members by entirely different ones
     * ({@code gbufferModelView}, {@code u_projection}), so nothing matches by name.
     * {@link PackUniformMap} states the correspondence explicitly; this method
     * feeds the result to bgfx.
     *
     * <p>A member with no value is left alone. It is already zero in the constant
     * buffer, which for lighting is the "unlit" answer — wrong, but a picture
     * rather than a black screen.
     */
    private void bindPackUniforms() {
        if (program.handle() == 0) return;
        bindPackUniforms(program, null);
    }

    /**
     * Binds a pack program's uniforms, translated from the blocks vanilla supplied.
     *
     * <p>Vanilla's blocks are keyed by <em>its</em> names ({@code Projection},
     * {@code ChunkSection}), and the pack's members by entirely different ones
     * ({@code gbufferModelView}, {@code u_projection}), so nothing matches by name.
     * {@link PackUniformMap} states the correspondence explicitly; this method
     * feeds the result to bgfx.
     *
     * <p>A member with no value is left alone. It is already zero in the constant
     * buffer, which for lighting is the "unlit" answer — wrong, but a picture
     * rather than a black screen.
     *
     * @param prog   the program whose uniform slots to fill; {@code program} for
     *               the camera draw, the shadow program for a shadow draw
     * @param shadow non-null only for a shadow draw, in which case the projection
     *               becomes {@code shadowProjection * shadowModelView}; see
     *               {@link PackUniformMap#expandForShadow}
     */
    private void bindPackUniforms(BgfxPipelineResolver.Program prog,
                                  PackShadowMatrices.Set shadow) {
        if (prog.handle() == 0) return;

        // Vanilla's per-block member offsets. Only available when the vanilla
        // program resolved; without it the matrices cannot be located and the pack
        // draws with the identity fallbacks, which is logged once.
        Map<String, Map<String, Integer>> offsets = new LinkedHashMap<>();
        if (vanillaForPack != null) {
            for (var e : vanillaForPack.uniformBlocks().entrySet()) {
                Map<String, Integer> at = new LinkedHashMap<>();
                for (BgfxPipelineResolver.UniformSlot s : e.getValue()) {
                    at.put(s.name(), s.blockOffset());
                }
                offsets.put(e.getKey(), at);
            }
        } else if (PACK_NO_VANILLA_LOGGED.add(prog.handle())) {
            LOG.warn("pack program 0x{} has no vanilla counterpart for this pipeline, so "
                            + "ModelViewMat/ProjMat cannot be located; drawing with identity "
                            + "matrices and expecting geometry at the origin",
                    Integer.toHexString(prog.handle()));
        }

        Map<String, byte[]> values = shadow == null
                ? PackUniformMap.expand(pendingUniformBlocks, offsets)
                : PackUniformMap.expandForShadow(pendingUniformBlocks, offsets, shadow);
        if (tracing()) {
            trace.add("PACKBLOCKS " + pendingUniformBlocks.keySet()
                    + " expanded=" + values.keySet()
                    + " slots=" + prog.uniformSlots().keySet());
        }
        MemorySegment seg = uniformScratch();
        for (var e : values.entrySet()) {
            BgfxPipelineResolver.UniformSlot slot = prog.uniformSlots().get(e.getKey());
            if (slot == null || slot.unbindable()) {
                if (tracing()) trace.add("PACKSKIP " + e.getKey()
                        + (slot == null ? " (no slot)" : " (unbindable)"));
                continue;
            }
            byte[] bytes = e.getValue();

            // The projection needs the same GL->Metal depth conversion the vanilla
            // path applies (see adjustProjection). Skipping it does not fail
            // loudly: the pack vertex stage computes
            // `gl_Position = u_projection * gbufferModelView * position`, so a
            // [-1,1] matrix on a backend expecting [0,1] maps the near half of the
            // depth range outside the clip volume. Vertices are still submitted
            // (530 draws, 0 dropped in a measured frame) and particles/entities,
            // which are not pack-mapped, render normally — but terrain comes out
            // clipped and interleaved, which is the "straggly" look.
            //
            // Keyed on the member name, not on "is it the first mat4": the block
            // also carries u_thermiteModelView, u_textureMatrix0/1 and the gbuffer
            // matrices, and rescaling any of those would be a silent geometry bug.
            //
            // u_modelViewProjection is included because it embeds ProjMat:
            // ftransform() is `ProjMat * ModelViewMat`, and the same depth remap
            // applies to the product. Rescaling only u_projection would leave any
            // ftransform()-based stage — the world stages that declare it as well
            // as the fullscreen ones — writing GL depth into a [0,1] target, which
            // is the identical clipping failure through a different member.
            //
            // EXCEPT on a shadow draw. {@link PackShadowMatrices#build} is already
            // given `zeroToOne` and emits [0,1] depth itself, so the projection and
            // the product built from it are native to this backend already.
            // Remapping them again is a double conversion — z'' = 0.5*z' + 0.5 with
            // z' already in [0,1] — which squashes the whole shadow volume into the
            // far half of the depth range. The fragment side compares against the
            // *un*-remapped `shadowProjection`, so every receiver whose true depth
            // is below the squash reads as occluded: a shadow over the entire
            // scene, deepest where the terrain is nearest the light. Measured
            // exactly that: "a massive shadow and nothing else".
            boolean shadowOwnsDepth = shadow != null;
            if (!DEBUG_NO_PROJ_FIX
                    && !shadowOwnsDepth
                    && ("u_projection".equals(e.getKey())
                        || "u_modelViewProjection".equals(e.getKey()))) {
                // Into a per-pass scratch array, not a fresh allocation: this runs
                // once per draw. `len` below is already clamped to the source
                // length, so a short projection (no such case today; the pack
                // uniform is always a full mat4) uploads correctly.
                int n = adjustProjection(bytes, 0, projectionBytes);
                bytes = projectionBytes;
                if (n == 0) continue;
            }

            int len = Math.min(bytes.length, UNIFORM_SCRATCH_BYTES);
            seg.fill((byte) 0);
            MemorySegment.copy(bytes, 0, seg, ValueLayout.JAVA_BYTE, 0, len);
            BgfxNative.setUniform(slot.handle(), seg.address(), slot.setUniformNum());

            if (DEBUG_PACK_DUMP) {
                int seen = DEBUG_PACK_DUMPED.merge(e.getKey(), 1, Integer::sum);
                if (seen <= UNIFORM_DUMP_REPEATS) {
                    StringBuilder sb = new StringBuilder();
                    int dumpN = Math.min(len, 16) / 4;
                    for (int i = 0; i < dumpN; i++) {
                        int bits = ((bytes[i * 4    ] & 0xff))
                                  | ((bytes[i * 4 + 1] & 0xff) << 8)
                                  | ((bytes[i * 4 + 2] & 0xff) << 16)
                                  | ((bytes[i * 4 + 3] & 0xff) << 24);
                        if (i > 0) sb.append(", ");
                        sb.append(String.format("%.4f", Float.intBitsToFloat(bits)));
                    }
                    System.out.printf("packDump %s handle=0x%s num=%d vals=[%s]%n",
                            e.getKey(),
                            Integer.toHexString(slot.handle()),
                            slot.setUniformNum(),
                            sb);
                }
            }
            if (tracing()) {
                trace.add("PACKBIND " + e.getKey() + " handle=0x"
                        + Integer.toHexString(slot.handle()) + " num=" + slot.setUniformNum()
                        + " len=" + len + " vals=" + floatsOf(bytes, len));
            }
        }

        // Every member the pack declares, minus what was bound, is a name that
        // either has no program slot or has no value. Both are silent today: the
        // draw proceeds with zeros in _mtl_u and nothing in the log says so.
        if (tracing()) {
            StringBuilder missing = new StringBuilder();
            for (String slotName : prog.uniformSlots().keySet()) {
                if (values.containsKey(slotName)) continue;
                if (missing.length() > 0) missing.append(' ');
                missing.append(slotName);
            }
            if (missing.length() > 0) {
                trace.add("PACKUNBOUND " + missing);
            }
        }
    }

    /** The first few floats of a uniform payload, for tracing. */
    private static String floatsOf(byte[] b, int len) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(16, len / 4);
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(' ');
            sb.append(Float.intBitsToFloat(readIntLE(b, i * 4)));
        }
        return sb.toString();
    }

    /** Pack programs already warned about having no vanilla counterpart. */
    private static final java.util.Set<Integer> PACK_NO_VANILLA_LOGGED =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    /**
     * The pack program for {@code pipeline}, or null to use vanilla.
     *
     * <p>Also captures {@link #vanillaForPack}: the pack's uniform members can only
     * be filled from vanilla's blocks by knowing their std140 offsets, and the
     * cheap way to get those is to resolve the vanilla program anyway. That costs
     * one cached lookup per pass, not per draw, so the trade is worth it — the
     * alternative is duplicating the offset table for every vanilla pipeline.
     *
     * @return null when the pipeline is unmapped, the pack is absent, or the
     *         artifact failed to load. All three mean "draw it the vanilla way",
     *         which is a working frame rather than a dropped draw.
     */
    private BgfxPipelineResolver.Program packProgram(RenderPipeline pipeline) {
        String entry = PackPipelineMap.entryFor(String.valueOf(pipeline.getLocation()));
        // Cleared before the early return, not left to the last substituted
        // pipeline. This is read per draw by {@link #submitShadow}, and a pass
        // routinely mixes mapped and unmapped pipelines (a chunk section, then a
        // vanilla entity pipeline). Leaving the previous entry in place would let
        // an unmapped draw claim to be a caster and submit its geometry into the
        // shadow map under a stale entry name.
        packEntry = entry;
        if (entry == null) return null;

        BgfxPipelineResolver.Program pack = PACK_PROGRAMS.get(entry);
        if (pack == null) {
            int handle = PackProgramLoader.create(entry, false);
            if (handle == 0) {
                // Load failed; it has already logged why. Cache the miss so the
                // failure is reported once rather than every pass of every frame.
                PACK_PROGRAMS.put(entry, PackMISS);
                return null;
            }
            pack = PackProgramLoader.build(handle, entry, pipeline);
            PACK_PROGRAMS.put(entry, pack);
            LOG.info("substituting pack program '{}' for pipeline {}", entry,
                    pipeline.getLocation());
        }
        if (pack == PackMISS) return null;

        vanillaForPack = BgfxPipelineResolver.resolve(pipeline, flippedTarget);
        return pack;
    }

    /**
     * Successfully built pack programs, keyed by entry name.
     *
     * <p>Static and shared across passes: a pack program is a device object, not a
     * per-pass one, and terrain is requested by every chunk section. The sentinel
     * {@link #PackMISS} records a load that failed.
     */
    private static final java.util.Map<String, BgfxPipelineResolver.Program> PACK_PROGRAMS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Marks an entry whose artifact could not be loaded. */
    private static final BgfxPipelineResolver.Program PackMISS =
            BgfxPipelineResolver.emptyProgram();

    private void submit() {
        // Only the submit itself is per-draw.
        //
        // This used to re-send setViewFrameBuffer, setViewRect and setViewMode
        // before every single draw. All three are persistent per-view state that
        // bgfx evaluates when it executes the view at bgfx_frame, not when they are
        // called — and all three are fixed for the life of this pass (view,
        // frameBufferHandle, targetWidth/Height are final). close() sets them once,
        // before the frame ends, which is the only place they need to be set.
        //
        // At 686 draws a frame that was 2058 redundant foreign calls per frame for
        // state that never changed between them. bgfx snapshots the per-draw state
        // (programs, uniforms, vertex/index buffers, scissor) into the draw record
        // at submit, but the view's framebuffer/rect/mode are read when the view
        // runs — so nothing is lost by hoisting them.
        //
        // Per-entry views are configured exactly the same way: their framebuffer,
        // rect, mode and clear are set once in {@link #entryViewFor} on first sight
        // of the entry. {@link #submitView} picks the right view id for each draw
        // (the constructor's view for vanilla draws in a pack-gbuffer pass, the
        // entry's own view for pack-substituted draws).
        //
        // BGFX_DISCARD_ALL is load-bearing: bgfx only clears its per-draw uniform
        // set (and bindings, streams) when the submit flags include
        // BGFX_DISCARD_STATE. Passing 0 leaves the sampler uniform that
        // setTexture() installs set across draws, and the next draw's
        // bgfx_set_texture for the same sampler trips "Uniform X was already set
        // for this draw call". Every field is re-bound per draw here, so discarding
        // all of it after the submit is exactly right.
        int submitView = submitView();
        BgfxNative.submit(submitView, program.handle(), 0, DISCARD_ALL);

        // A draw actually reached the pack's colour target, so this frame has a
        // world image to present. Recorded here rather than in the constructor
        // because a pass can be created and end up submitting nothing (a pipeline
        // that failed to resolve, an empty section), and a present of colortex0 on
        // such a frame would show the previous frame's world.
        if (packGbufferTarget) {
            BgfxContext.noteWorldDraw();
        }
    }

    /**
     * The bgfx view id a draw should be submitted against.
     *
     * <p>For pack-substituted draws in a pack-gbuffer pass this is the entry's own
     * view id (allocated in {@link #entryViewFor}), so the renderer reads that
     * view's framebuffer binding — its own per-entry attachment set — when the
     * view runs. Vanilla draws in the same pass, and draws in any non-pack pass,
     * return the constructor's view unchanged, where the union framebuffer is
     * what they want.
     */
    private int submitView() {
        if (packOverridden && packEntry != null) {
            int[] entryView = entryViewByEntry.get(packEntry);
            if (entryView != null) return entryView[0];
        }
        return view;
    }

    // ---------------------------------------------------------------- shadow pass

    /**
     * The {@code shadow} program for one caster pipeline, or null when unavailable.
     *
     * <p>Keyed on the pipeline rather than on the entry, because the vertex layout
     * is the pipeline's: {@link PackProgramLoader#build} describes the stream with
     * {@code pipeline.getVertexFormat()}, and the draw path sizes the upload as
     * {@code bytes / stride}. Terrain and entities produce <em>different</em>
     * formats, so a single cached program would compute the wrong vertex count for
     * whichever family did not build it — silently drawing a fraction of the
     * geometry, or reading past the end of the buffer.
     *
     * <p>The pack's own attribute names ({@code a_position}, {@code a_texcoord0},
     * {@code a_color0}, …) resolve against that layout, so one artifact serves both
     * as long as each is built against its own pipeline. A handful of programs for
     * a frame's worth of casters.
     *
     * <p>Loaded with the clip-Y-negated vertex variant ({@code flipY = true}). The
     * map is a sampled render target, so it needs the same GL storage orientation
     * every other offscreen pass gets: Metal writes clip {@code y=+1} to storage
     * row 0, while the pack's shadow sampler derives {@code v} bottom-up
     * ({@code GetShadowPos} ends with {@code shadowPos * 0.5 + 0.5}). Without the
     * negation the map is stored mirrored and a shadow appears above the geometry
     * casting it. {@link #shadowState} swaps the cull bits to match, since the
     * negation reverses every triangle's winding.
     */
    private static BgfxPipelineResolver.Program shadowProgram(RenderPipeline pipeline) {
        String key = String.valueOf(pipeline.getLocation());
        BgfxPipelineResolver.Program cached = SHADOW_PROGRAMS.get(key);
        if (cached != null) return cached.handle() == 0 ? null : cached;

        int handle = PackProgramLoader.create("shadow", true);
        if (handle == 0) {
            // Reported by the loader. Latch the miss so this is a null check next
            // time rather than a resource lookup per draw.
            SHADOW_PROGRAMS.put(key, PackMISS);
            return null;
        }
        BgfxPipelineResolver.Program built = PackProgramLoader.build(
                handle, "shadow", pipeline, true);
        SHADOW_PROGRAMS.put(key, built.handle() == 0 ? PackMISS : built);
        if (built.handle() != 0) {
            LOG.info("pack shadow program ready for {}; its draws are also submitted "
                    + "into the shadow view", key);
        }
        return built.handle() == 0 ? null : built;
    }

    /** Shadow programs, keyed by the caster pipeline's location; see {@link #shadowProgram}. */
    private static final java.util.Map<String, BgfxPipelineResolver.Program> SHADOW_PROGRAMS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The fixed-function state a shadow draw is submitted with.
     *
     * <p>Not {@link BgfxState#of}, which encodes the caster's blend function: a
     * shadow draw writes occlusion into an MRT of two colour targets and a depth
     * buffer, so blending there would composite successive casters into
     * {@code shadowcolor0} instead of overwriting it. Depth and colour writes are
     * both on — {@code shadow}'s fragment stage emits the two colour targets that
     * {@code SampleShadow} multiplies in, so a colour write is not optional.
     *
     * <p>The cull bits start from the caster's (the shadow view draws with the
     * caster's own vertex stream, so its winding is what the cull mode was chosen
     * for) and are then <b>swapped</b>, because the shadow program is the
     * clip-Y-negated variant. Negating clip Y mirrors the draw and reverses every
     * triangle's winding, so the swap is what keeps the faces vanilla calls
     * front-facing front-facing. Disabling culling instead would "work" for the
     * depth comparison but would draw the inside of every surface into the map,
     * which is the shadow of a hollow shell. This is the same swap
     * {@code applyStateAndBindings} performs for {@code flippedTarget}, and for the
     * same reason.
     *
     * <p>Why the shadow writer needs the flip at all: the map is a sampled render
     * target whose consumer derives its own {@code v} in GL's bottom-up convention
     * ({@code GetShadowPos} ends with {@code shadowPos * 0.5 + 0.5}), while Metal
     * puts clip {@code y=+1} at storage row 0. Without the flip the map is stored
     * vertically mirrored relative to what the lighting stages query, so a shadow
     * lands above the geometry that should cast it. See {@link #shadowProgram}.
     */
    private static long shadowState(long casterState) {
        long cull = casterState & (BgfxState.CULL_CW | BgfxState.CULL_CCW);
        long swapped = 0;
        if ((cull & BgfxState.CULL_CW) != 0) swapped |= BgfxState.CULL_CCW;
        if ((cull & BgfxState.CULL_CCW) != 0) swapped |= BgfxState.CULL_CW;
        return BgfxState.WRITE_RGB | BgfxState.WRITE_A | BgfxState.WRITE_Z
                | BgfxState.DEPTH_TEST_LEQUAL
                | swapped;
    }

    /**
     * Submits the current indexed geometry a second time into the shadow view.
     *
     * <p>Called right after the camera submit, because bgfx records a draw into the
     * view named at {@code bgfx_submit} and discards all per-draw state afterwards.
     * The vertex and index streams are therefore re-bound here rather than reused:
     * {@code DISCARD_ALL} cleared them with everything else.
     * <p>Indexed only. Every caster vanilla draws — terrain, entities, block models,
     * the held item — arrives through {@code drawIndexed} or
     * {@code drawMultipleIndexed}, both of which route through {@link #flushDraw}.
     * The non-indexed path is the sky, the celestial bodies, the clouds and the
     * procedural GUI/atlas blits, none of which is in {@link PackShadow#CASTERS};
     * a vertex-range overload would be unreachable code.
     *
     * <p>The shadow view runs first in the frame (it is allocated before any world
     * pass), so the map is complete by the time the gbuffer passes sample it — with
     * no draw recording or replay. See {@link PackShadow}.
     *
     * @param count      index count
     * @param first      first index
     * @param baseVertex base vertex for the index range
     */
    private void submitShadow(int count, int first, int baseVertex) {
        if (!packGbufferTarget) return;
        // Requires the pack to have actually substituted this pipeline. A mapped
        // entry whose artifact failed to load still sets {@code packEntry}, but the
        // camera draw then went out through vanilla's program — and a shadow draw is
        // a pack-shader draw: its uniforms are expanded from vanilla's blocks by
        // {@link PackUniformMap}, which needs the offsets of the program this
        // pipeline really resolved to. Without this guard that would be the previous
        // pipeline's table. Losing the shadow is the right failure.
        if (!packOverridden) return;
        if (packEntry == null || !PackShadow.casts(packEntry)) return;
        if (PackShadow.view() < 0) return;

        BgfxPipelineResolver.Program shadow = shadowProgram(currentPipeline);
        if (shadow == null) return;

        // Re-bind the stream: submit() discarded the binding along with the rest of
        // the per-draw state.
        if (!bindVertexBuffer(baseVertex, VERTEX_COUNT_UNBOUNDED)) return;
        if (!bindIndexBuffer(first, count)) return;

        // Occlusion state: writes both colour targets and depth, tests LEQUAL
        // against the map being built. The cull bits are derived from the caster's
        // but swapped, because the shadow program is the clip-Y-negated variant;
        // see {@link #shadowState} for why both halves of that matter.
        BgfxNative.setState(shadowState(state), 0);

        // The shadow program's samplers. `tex` is the block atlas, which the caster
        // bound as Sampler0 and bindTextures maps onto it. `gaux4` (colortex5) and
        // `noisetex` are left unbound: in `shadow`'s fragment stage they are read
        // only by paths gated on features that are off by default, so an unbound
        // read costs nothing there — the same trade the gbuffer path already makes.
        bindShadowTextures(shadow);

        bindPackUniforms(shadow, PackShadow.matrices());
        BgfxNative.submit(PackShadow.view(), shadow.handle(), 0, DISCARD_ALL);
        PackShadow.noteDraw();
    }

    /** Binds the samplers {@code shadow} shares with the pass that is casting. */
    private void bindShadowTextures(BgfxPipelineResolver.Program shadow) {
        // Only the atlas is shared, and only under vanilla's Sampler0 name. Looked
        // up through the same alias table the camera path uses so the two cannot
        // disagree about which pack sampler means "the block atlas".
        GpuTextureView atlas = textures.get("Sampler0");
        if (atlas == null) return;
        int stage = shadow.samplerStage("tex");
        if (stage < 0) return;
        int sampler = shadow.samplerHandle("tex");
        if (sampler == 0xffff) return;
        int handle = (atlas instanceof BgfxTextureView v) ? v.textureHandle() : 0;
        if (handle == 0) return;
        BgfxTexture tex = atlas.texture() instanceof BgfxTexture bt ? bt : null;
        BgfxNative.setTexture(stage, sampler, handle,
                samplerFlags(samplers.get("Sampler0"), tex));
    }

    /**
     * Packs a vanilla sampler into bgfx's {@code BGFX_SAMPLER_*} flag bits.
     *
     * <p>A null sampler is NOT "use the defaults", and returning 0 for it is a
     * rendering bug. bgfx's all-zero sampler means {@code U/V = repeat} and
     * {@code min/mag/mip = linear}, and {@code bgfx_set_texture}'s flags REPLACE the
     * flags the texture was created with rather than merging with them
     * ({@code Binding::setTexture} in bgfx_p.h copies {@code _flags} straight into
     * the bind). So passing 0 silently overrides the clamp/point flags the texture
     * was created with.
     *
     * <p>Vanilla relies on the opposite, and it is not a mistake on its part: in GL
     * the filtering and wrap mode are properties of the TEXTURE OBJECT, set once at
     * creation ({@code glTexParameteri}), so a draw that binds a texture without
     * naming a sampler still samples it with the texture's own state. Vanilla's GL
     * backend even drops the binding entirely for a null sampler. bgfx has no
     * texture-object sampler state, so the equivalent of "the texture's own state"
     * is the texture's creation flags — which for our atlases are CLAMP + POINT.
     *
     * <p>Falling back to zero instead is visible as exactly what a linear+repeat
     * sample of a sprite atlas produces: a blurrier icon (linear minification pulls
     * in the transparent padding around each tile) and a dark fringe on the tile
     * corners (repeat wrap reaches across to the opposite edge of the atlas, which
     * is transparent black there).
     */
    private static int samplerFlags(GpuSampler sampler, BgfxTexture texture) {
        if (sampler instanceof BgfxSampler s) return s.bgfxFlags();
        // No sampler named: reproduce the texture's own creation state.
        return texture == null ? 0 : texture.samplerFlags();
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void close() {
        if (closed) return;
        closed = true;

        // A pass is per-frame, so its expansion scratch buffer is not reusable and
        // would leak one device index buffer per pass per frame if left behind.
        if (expandIndexHandle != BgfxNative.INVALID_HANDLE) {
            BgfxNative.destroyDynamicIndexBuffer(expandIndexHandle);
            expandIndexHandle = BgfxNative.INVALID_HANDLE;
            expandIndexCapacity = 0;
        }

        // Tally what reached the item atlas this frame; reported by BgfxContext once
        // per frame. See ITEM_ATLAS_PASSES_THIS_FRAME for why this is the number
        // that matters.
        if (isItemAtlasTarget()) {
            ITEM_ATLAS_PASSES_THIS_FRAME.incrementAndGet();
            ITEM_ATLAS_DRAWS_THIS_FRAME.addAndGet(drawsSubmitted);
        }

        // bgfx's per-view clear, rect and framebuffer are persistent state, not
        // per-frame: View::reset() — the only thing that writes BGFX_CLEAR_NONE —
        // is called once from bgfx_init and never again, and bgfx_set_view_clear
        // mutates m_view[id] in place without marking the view used. Our offscreen
        // view ids come from a counter that restarts every frame, so an id is
        // routinely reused by a different pass next frame still carrying the
        // previous occupant's clear and framebuffer.
        //
        // So every pass states all three explicitly rather than trusting a
        // default, and a pass with no draws is touched so its clear still runs:
        // bgfx skips a view that was never marked used, and a clear that never
        // runs is a target left holding the previous frame's contents.
        int clearFlags = 0;
        int colour = 0;
        float depth = 1.0f;
        // With a pack, the world's own clear belongs to the gbuffer, and only the
        // first world pass of the frame that actually declares one should perform
        // it. A per-pass re-clear would wipe what the previous world pass (sky,
        // then terrain, then entities) had already drawn into the same target.
        //
        // The claim is taken only when there is a clear to perform. Taking it
        // eagerly — on the first pack-targeted pass regardless — would let a
        // clear-less pass (vanilla records several: celestial, clouds, entities)
        // consume the claim and leave the sky's real clear unapplied, so the
        // gbuffer would begin the frame holding the previous frame's contents.
        boolean packTarget = frameBufferHandle == PackGbuffer.frameBuffer()
                && PackGbuffer.isReady();
        boolean hasDepth = view == BgfxContext.VIEW_MAIN || depthAttachment != null
                || packTarget;
        boolean wantsClear = clearColor.isPresent()
                || (clearDepth.isPresent() && hasDepth);
        // Only a pass that actually has something to clear takes the claim; see
        // above.
        boolean ownsClear = !(packTarget && wantsClear) || BgfxContext.claimGbufferClear();
        if (clearColor.isPresent() && ownsClear) {
            clearFlags |= BgfxNative.CLEAR_COLOR;
            colour = clearColor.getAsInt();
        }
        if (clearDepth.isPresent() && hasDepth && ownsClear) {
            clearFlags |= BgfxNative.CLEAR_DEPTH;
            depth = (float) clearDepth.getAsDouble();
        }
        // Configure this view's rect and framebuffer unconditionally, before the
        // clear: bgfx stores all three per view and evaluates them at frame time.
        // These are also the ONLY places they are set now — submit() used to re-send
        // them before every draw, which was 2058 redundant foreign calls a frame for
        // state that is fixed for the life of the pass.
        BgfxNative.setViewFrameBuffer(view, frameBufferHandle);
        BgfxNative.setViewRect(view, 0, 0, targetWidth, targetHeight);
        // Preserve submission order within the view. Every vanilla render pass
        // (sky, celestial, stars, opaque terrain, translucent water, entities) is
        // multiplexed into the same bgfx view, and bgfx's default view mode sorts
        // the whole view's draws by program id rather than submission order. That
        // reorders the frame relative to vanilla's own sequencing: the sky's
        // celestial quads draw after the terrain that should occlude them (so the
        // sun shows through blocks and below the horizon), and water (a lower
        // program id than cutout terrain) draws before the terrain it should blend
        // over. Sequential mode makes bgfx honour the submit order, which is exactly
        // the order vanilla recorded the passes in. Set here, once per view, before
        // the frame is ended — bgfx reads it when it executes the view.
        BgfxNative.setViewMode(view, BgfxNative.VIEW_MODE_SEQUENTIAL);

        boolean main = view == BgfxContext.VIEW_MAIN;
        // With a pack, the overlay must never clear the presented target. The
        // world image is copied onto it at the phase boundary (VIEW_PRESENT, an
        // id below VIEW_MAIN), so a colour clear here — this view runs last —
        // would erase the world and leave only the GUI. The presented target is
        // written exactly once per frame, by that copy.
        boolean packOverlay = main && BgfxContext.packWorldTarget();
        if (packOverlay) {
            clearFlags &= ~BgfxNative.CLEAR_COLOR;
        }
        if (DEBUG_FORCE_CLEAR && main) {
            // Diagnostic: paint the backbuffer opaque white to prove the
            // present/composite path works and to check the output range.
            BgfxNative.setViewClear(view,
                    BgfxNative.CLEAR_COLOR | BgfxNative.CLEAR_DEPTH,
                    rgbaOf(0xFFFFFFFF), 1.0f, 0);
        } else if (clearFlags != 0 || !main || packOverlay) {
            // packOverlay is included even when the colour clear has just been
            // stripped and nothing else remains: VIEW_MAIN's clear is persistent
            // state, so a view armed with a colour clear in an earlier frame would
            // still fire here. Clearing to NONE has to be stated, not implied.
            //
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
            if (main) {
                bgfxColour |= 0xff;
            }
            // Written even when this pass declares no clear. clearFlags is 0 then,
            // i.e. BGFX_CLEAR_NONE, which is exactly what a clear-less pass wants —
            // but it has to be stated, because the view id may still be armed with
            // another pass's clear from an earlier frame (see the note above). Left
            // armed, that clear fires at view start and wipes this target; for the
            // item atlas's clear-less fill passes that erases the icons they had
            // just rasterised, one frame later.
            //
            // Only for offscreen views, which get a fresh id from the per-frame
            // counter and therefore inherit a foreign clear. VIEW_MAIN is a fixed
            // id shared by every main-target pass in the frame (the world pass
            // sets the sky/depth clear, the GUI pass that follows declares none),
            // so its clear is a frame-level decision and must not be overwritten
            // by a later clear-less pass — that would cancel the world's clear.
            BgfxNative.setViewClear(view, clearFlags, bgfxColour, depth, 0);
            // Count the clears that land on the item atlas. This is the only
            // place one can be requested, so the count is authoritative. A single
            // clearing pass makes the whole target's contents depend on whether it
            // executes before or after the fills, and views run in ascending id
            // order — a clear at a higher id runs LAST and erases every icon drawn
            // by the lower-id fill passes of the same frame.
            if ((clearFlags & BgfxNative.CLEAR_COLOR) != 0 && isItemAtlasTarget()) {
                ITEM_ATLAS_CLEARS_THIS_FRAME.incrementAndGet();
            }
            // A pass that is NOT aimed at the item atlas but binds the same bgfx
            // frame buffer still clears the atlas: the frame buffer decides where
            // pixels land, not the label on the colour view. bgfx recycles
            // frame-buffer indices on destroy, so two live textures can in
            // principle hold the same index. Without this check a wipe through
            // that window would be completely invisible: the clear is attributed
            // to the other target and the item atlas simply loses its contents
            // between two readbacks.
            //
            // This check was briefly believed to have fired for real, but it never
            // did. The "no atlas frame buffer" sentinel was 0xffff, which is the
            // handle every backbuffer-targeting pass carries, so every main-target
            // pass compared equal and this branch reported a shared-frame-buffer
            // wipe on all of them. See BgfxTexture.NO_FRAMEBUFFER. The actual
            // wipe was a per-slot clear applied to the whole texture, and it came
            // from ItemRenderer through CommandEncoder, not from a stray pass.
            if ((clearFlags & BgfxNative.CLEAR_COLOR) != 0
                    && !isItemAtlasTarget()
                    && frameBufferHandle == BgfxTexture.itemsAtlasFramebuffer) {
                ITEM_ATLAS_CLEARS_THIS_FRAME.incrementAndGet();
                // Once per (label, target) so a per-frame clear cannot flood.
                if (ITEM_ATLAS_SHARED_FB_LOGGED.add(
                        safeLabel(label) + "|" + labelOf(colorAttachment))) {
                    LOG.info("ITEM-ATLAS WIPED VIA SHARED FB (clear): pass '{}' frame={} "
                                    + "view={} fb=0x{} target='{}' clear=0x{} -- this frame "
                                    + "buffer is the item atlas's, so this clear erases "
                                    + "every icon",
                            safeLabel(label), BgfxContext.framesPresented(), view,
                            Integer.toHexString(frameBufferHandle), labelOf(colorAttachment),
                            clearFlags);
                }
            }
        }

        // Same collision, reached by DRAWS rather than by a clear.
        //
        // Kept as a guard, not as an explanation: this branch never fired for the
        // icon bug. The atlas losing its contents without any clear being declared
        // is a real failure mode — a foreign pass renders over the target and every
        // draw still reports success — so it is worth detecting. It is not what
        // happened here. See the note above: the sentinel was the backbuffer's
        // handle, so these lines were false positives, and the wipe was a
        // per-slot clear applied to the whole atlas.
        if (!isItemAtlasTarget()
                && drawsSubmitted > 0
                && frameBufferHandle == BgfxTexture.itemsAtlasFramebuffer
                && ITEM_ATLAS_SHARED_FB_LOGGED.add(
                        "draw|" + safeLabel(label) + "|" + labelOf(colorAttachment))) {
            LOG.info("ITEM-ATLAS OVERDRAWN VIA SHARED FB: pass '{}' frame={} view={} "
                            + "fb=0x{} target='{}' draws={} {}x{} -- this frame buffer is the "
                            + "item atlas's, so these draws paint over every icon",
                    safeLabel(label), BgfxContext.framesPresented(), view,
                    Integer.toHexString(frameBufferHandle), labelOf(colorAttachment),
                    drawsSubmitted, targetWidth, targetHeight);
        }

        // A view with no draws is skipped at bgfx_frame, so its clear would never
        // run. Touch it to guarantee the clear lands — for the backbuffer this
        // stops the two swapchain images alternating between stale frames, and for
        // an offscreen target it clears the texture before the main pass samples
        // it. Skipped when draws exist: the submits already marked the view used,
        // and touching would discard the pending encoder state for nothing.
        if (drawsSubmitted == 0) {
            BgfxNative.touch(view);
        }

        // Always-on, once per pass label: how many draws actually reached the item
        // render target. This is the one number that separates "the atlas is never
        // filled" from "it is filled and then lost", which look identical on screen
        // (no icons) but need opposite fixes. Cheap: one line per distinct label.
        if (DEBUG_ITEMS_TRACE && isItemAtlasTarget()) {
            // Keyed on the texture handle as well as the label. The atlas is
            // destroyed and recreated at a larger size, keeping the label, so a
            // label-only key reported the 512x512 generation and then silently
            // suppressed the 1024x1024 one — the generation where icons vanish.
            int targetTex = textureHandleOf(colorAttachment);
            String key = safeLabel(label) + "|tex=" + Integer.toHexString(targetTex)
                    + "|submitted=" + (drawsSubmitted > 0);
            if (ITEMS_PASS_REPORTED.add(key)) {
                // tex= is the texture the icons are written INTO; the sampler trace
                // in bindTextures prints handle=, the texture they are read FROM.
                // Those must be equal, and fb= cannot show it: a frame buffer handle
                // and a texture handle are different namespaces, and bgfx recycles
                // both indexes independently.
                LOG.info("item-atlas pass '{}' frame={} view={} fb=0x{} tex=0x{} {}x{} "
                                + "submitted={} dropped={} clear=0x{}",
                        safeLabel(label), BgfxContext.framesPresented(), view,
                        Integer.toHexString(frameBufferHandle),
                        Integer.toHexString(targetTex), targetWidth, targetHeight,
                        drawsSubmitted, drawsDropped, clearFlags);
            }
        }

        // Periodic per-frame summary of the GUI pass, when tracing.
        //
        // "The icons appear on the first frame and are gone afterwards" has two
        // indistinguishable causes from a screenshot: the GUI stops EMITTING the
        // item quads, or it emits them and they sample empty atlas. The draw count
        // and the sampled texture set separate those, and they are only visible
        // per frame — a once-per-label log shows the first frame, which is exactly
        // the frame that still works.
        if (DEBUG_ITEMS_TRACE && view == BgfxContext.VIEW_MAIN
                && isGuiPass()) {
            long f = BgfxContext.framesPresented();
            if (f != lastGuiSummaryFrame) {
                lastGuiSummaryFrame = f;
                LOG.info("gui pass '{}' frame={} draws={} dropped={} itemsAtlasSampled={}",
                        safeLabel(label), f, drawsSubmitted, drawsDropped,
                        sampledItemAtlas);
            }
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

    /**
     * Converts one coordinate from native framebuffer pixels to drawable pixels.
     *
     * <p>Rounding is deliberately round-half-up rather than truncating. Truncation
     * biases every rect toward the origin, so a scissor's far edge lands one pixel
     * short at each scaling step and the cumulative error is visible as a thin strip
     * of the neighbouring content along the bottom/right of a clipped region.
     *
     * @param value      coordinate in native pixels
     * @param targetSize the drawable dimension this pass renders into
     * @param nativeSize the window's dimension in pixels
     */
    private static int scaleCoord(int value, int targetSize, int nativeSize) {
        if (nativeSize <= 0) return value;
        // Rounded division without going through double: (v * t + n/2) / n.
        return (value * targetSize + nativeSize / 2) / nativeSize;
    }

    public boolean isClosed() {
        return closed;
    }
}
