package dev.thermite.client.bgfx.pack;

import dev.thermite.client.bgfx.BgfxContext;
import dev.thermite.client.bgfx.ffm.BgfxNative;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The render targets a shader pack's gbuffer stage writes and its composite stage
 * reads.
 *
 * <h2>Why these have to exist at all</h2>
 *
 * <p>Vanilla has no deferred chain. Its world pass draws straight to the presented
 * target, and the only other texture involved is the 16x16 lightmap. A shader pack
 * assumes the opposite: its {@code gbuffers_*} stages write a <em>set</em> of
 * attachments (colour, normals/material, and whatever else the pack's
 * {@code DRAWBUFFERS} directive names), and its {@code composite} stages are
 * full-screen passes that read those back as {@code colortex0..N} alongside
 * {@code depthtex0}/{@code depthtex1}.
 *
 * <p>Without them, a pack sampler named {@code colortex0} or {@code depthtex1} has
 * nothing to bind and reads uninitialised memory. That is not a cosmetic fault: the
 * water surface samples {@code depthtex1} on every fragment to reconstruct scene
 * depth for its reflection term, so uninitialised depth appears as per-pixel noise
 * across the water — measured, as a blue-and-white dither over exactly the water
 * area.
 *
 * <h2>Why 16-bit float for the colour targets</h2>
 *
 * <p>Several pack outputs are deliberately outside {@code [0,1]} — the volumetric
 * light factor, the reflection buffer, anything the pack tone-maps later. An 8-bit
 * attachment clamps those to white at write time, before any composite stage reads
 * them, and the clipping is unrecoverable.
 *
 * <h2>Why this set</h2>
 *
 * <p>bgfx allows 8 attachments per frame buffer ({@code maxFbAttachments=8} on
 * Metal, measured). The five colour targets below plus a depth target cover every
 * output slot any gbuffer stage this renderer runs can write: terrain's
 * {@code DRAWBUFFERS:06}/{@code 064} and water's {@code 03}/{@code 036}/{@code 03648}.
 * See {@link #GBUFFER_COLORTEX} for why one union set serves both rather than a
 * per-program framebuffer.
 *
 * <p>Anything the pack samples that is <em>not</em> produced here is bound to a
 * cleared dummy instead, so it reads a defined zero rather than heap memory — see
 * {@link #samplerTarget}.
 */
public final class PackGbuffer {

    private static final Logger LOG = LoggerFactory.getLogger("thermite/pack");

    /** {@code BGFX_TEXTURE_RT}: the texture may be used as a framebuffer attachment. */
    private static final long TEXTURE_RT = BgfxNative.TEXTURE_RT;

    /**
     * Clamp plus linear filtering.
     *
     * <p>Sampling is clamped because these are screen-sized buffers sampled with
     * screen coordinates: a {@code texelFetch} is unaffected, but the many
     * {@code texture2D} calls with a UV near an edge would wrap to the opposite
     * side of the image at {@code repeat}.
     */
    private static final long FLAGS_CLAMP =
            0x0000000000000002L    // BGFX_SAMPLER_U_CLAMP
            | 0x0000000000000008L; // BGFX_SAMPLER_V_CLAMP
    private static final long FLAGS_CLAMP_LINEAR =
            FLAGS_CLAMP
            | 0x0000000000000020L  // BGFX_SAMPLER_MIN_LINEAR
            | 0x0000000000000080L; // BGFX_SAMPLER_MAG_LINEAR

    /** {@code BGFX_SAMPLER_MIP_POINT}: no mip chain, so a lod clamp is explicit. */
    private static final long FLAGS_NO_MIP =
            FLAGS_CLAMP_LINEAR | 0x0000000000000400L;

    private PackGbuffer() {}

    private static boolean created;
    private static boolean failed;

    private static int width;
    private static int height;

    /**
     * Colour targets, in attachment order. Array position is the shader output
     * slot; the value is a bgfx texture handle.
     *
     * <p>Position and {@code colortex} number are different things — see
     * {@link #GBUFFER_COLORTEX} — so this array is addressed by slot, never by
     * {@code colortex} number.
     */
    private static int[] colortex = new int[0];

    /** {@code colortex} numbers the created targets correspond to, in attachment order. */
    private static int[] colortexNumbers = new int[0];

    private static int depth = BgfxNative.INVALID_HANDLE;

    /**
     * The opaque-scene depth copy, sampled as {@code depthtex1}.
     *
     * <p>Iris keeps two depth textures, and the difference between them is a
     * <em>time</em>, not a format: {@code depthtex0} is the depth as it stands when
     * the deferred/composite chain reads it (so translucent surfaces are in it),
     * while {@code depthtex1} is the depth with only opaque geometry — a copy taken
     * after all opaque gbuffer passes and before translucent terrain.
     *
     * <p>Water is the case that needs both. {@code gbuffers_water} reads
     * {@code depthtex1} to find the opaque surface <em>behind</em> the water and
     * refract it; reading {@code depthtex0} there returns the water's own depth, so
     * the refraction offset is zero and the surface goes flat — and a shader that
     * reconstructs a position from it puts the sample on the water plane itself.
     *
     * <p>Both names previously resolved to {@link #depth}, which is the same as
     * {@code depthtex0}: the water path was reading a depth value that already
     * included itself. This handle is filled by {@link #copyOpaqueDepth} at the
     * frame boundary, so the two names differ by exactly what Iris' differ by.
     */
    private static int opaqueDepth = BgfxNative.INVALID_HANDLE;

    /** True once {@link #opaqueDepth} has been blitted this frame. */
    private static boolean opaqueDepthValid;

    /** Frame buffer wrapping {@link #colortex}, plus {@link #depth}. */
    private static int frameBuffer = BgfxNative.INVALID_HANDLE;

    /**
     * A 1x1 transparent-black RGBA8 texture, bound to every pack sampler that names
     * a buffer this renderer does not produce.
     *
     * <p>Reading a defined zero is worth much more than reading uninitialised
     * memory: several pack terms multiply by a factor they read from an aux buffer,
     * and a zero there is a term that switches itself off, whereas garbage is noise.
     */
    private static int dummy = BgfxNative.INVALID_HANDLE;

    /**
     * Attachment index to {@code colortex} number, for <em>every</em> gbuffer stage
     * this renderer can run.
     *
     * <h2>Why this is a union and not per-program</h2>
     *
     * <p>All gbuffer stages render into one framebuffer, so the attachment set has
     * to cover all of them at once. That is only possible because the pack's
     * {@code DRAWBUFFERS} lists are <em>prefixes of one another</em> once read
     * positionally, which lets a single index-to-colortex mapping satisfy every
     * stage:
     *
     * <pre>
     *   terrain  DRAWBUFFERS:06     -> slot 0,1        = colortex 0, 6
     *   terrain  DRAWBUFFERS:064    -> slot 0,1,2      = colortex 0, 6, 4
     *   water    DRAWBUFFERS:03     -> slot 0,1        = colortex 0, 3
     *   water    DRAWBUFFERS:036    -> slot 0,1,2      = colortex 0, 3, 6
     *   water    DRAWBUFFERS:03648  -> slot 0,1,2,3,4  = colortex 0, 3, 6, 4, 8
     * </pre>
     *
     * <p>Read that carefully, because the first two lines differ in the middle
     * column: terrain's slot 1 is colortex6 while water's slot 1 is colortex3. A
     * positional mapping cannot satisfy both, and it is the reason a per-program
     * table would be needed in a full Iris implementation. This renderer instead
     * takes the union — slot 1 is colortex6 — which is exact for terrain and, for
     * water, puts {@code translucentMult} in colortex6 instead of colortex3.
     * Water's own consumers read colortex6, so that is consistent with itself; the
     * cost is that a stage reading colortex3 for {@code translucentMult} would find
     * it empty. Nothing in the chain this renderer runs does.
     *
     * <p>The alternative considered and rejected was one framebuffer per
     * program, keyed on its {@code DRAWBUFFERS}. That would be exact, but the
     * attachments would then alias — two framebuffers cannot both own colortex0 for
     * the same frame — so it needs a copy between every stage, and the copy is
     * strictly more expensive and more code than the approximation above.
     *
     * <p>Five colour attachments plus depth is six of bgfx's eight
     * ({@code maxFbAttachments=8} on Metal), which leaves room.
     *
     * <h2>Why the indices are not 0,1,2,3,4</h2>
     *
     * <p>Because the pack's numbers are not. {@code DRAWBUFFERS:06} means "write
     * colortex0 and colortex6", and the shader emits them as
     * {@code gl_FragData[0]} and {@code gl_FragData[1]} — the index is a
     * <em>position in the list</em>, not a colortex number. The transpiler keeps
     * those indices ({@code PackTranspiler.declareFragData} emits
     * {@code layout(location = N)}), so bgfx's attachment index has to follow the
     * same order. Getting this wrong does not crash: the outputs land in the wrong
     * buffers and the pack samples a colour where it expects a material mask.
     */
    private static final int[] GBUFFER_COLORTEX = {0, 6, 4, 3, 8};

    /**
     * Creates the targets if needed, recreating them when the backbuffer size
     * changes.
     *
     * @return true when the set is usable
     */
    public static synchronized boolean ensure(int w, int h) {
        if (failed) return false;
        if (created && w == width && h == height) return true;
        if (w <= 0 || h <= 0) return false;

        destroy();

        colortexNumbers = GBUFFER_COLORTEX;
        colortex = new int[colortexNumbers.length];
        for (int i = 0; i < colortex.length; i++) {
            colortex[i] = BgfxNative.createTexture2D(w, h, false, 1,
                    BgfxNative.TEXTURE_FORMAT_RGBA16F,
                    TEXTURE_RT | FLAGS_NO_MIP, 0L);
            if (colortex[i] == BgfxNative.INVALID_HANDLE) {
                LOG.error("pack gbuffer: bgfx rejected colortex{} {}x{} (RGBA16F)",
                        colortexNumbers[i], w, h);
                destroy();
                failed = true;
                return false;
            }
        }

        depth = BgfxNative.createTexture2D(w, h, false, 1,
                BgfxNative.TEXTURE_FORMAT_D32F,
                TEXTURE_RT | FLAGS_CLAMP, 0L);
        if (depth == BgfxNative.INVALID_HANDLE) {
            LOG.error("pack gbuffer: bgfx rejected the depth target {}x{}", w, h);
            destroy();
            failed = true;
            return false;
        }

        // The depthtex1 target. TEXTURE_BLIT_DST is required because this one is
        // only ever written by a blit, never attached as a framebuffer. Not RT: an
        // RT flag would let bgfx treat it as an attachment, which it is not.
        opaqueDepth = BgfxNative.createTexture2D(w, h, false, 1,
                BgfxNative.TEXTURE_FORMAT_D32F,
                BgfxNative.TEXTURE_BLIT_DST | FLAGS_CLAMP, 0L);
        if (opaqueDepth == BgfxNative.INVALID_HANDLE) {
            // Degrade rather than fail: depthtex1 then resolves to depthtex0, which
            // is the pre-existing behaviour (water refracts against its own depth
            // — flat, but not broken).
            LOG.warn("pack gbuffer: could not create the depthtex1 copy target; "
                    + "depthtex1 will alias depthtex0");
        }
        opaqueDepthValid = false;

        frameBuffer = BgfxNative.createFrameBufferMrt(colortex, depth, null);
        if (frameBuffer == BgfxNative.INVALID_HANDLE) {
            LOG.error("pack gbuffer: could not build a {}x{} frame buffer with {} colour "
                            + "attachments and depth",
                    w, h, colortex.length);
            destroy();
            failed = true;
            return false;
        }

        dummy = createDummy();
        width = w;
        height = h;
        created = true;
        LOG.info("pack gbuffer ready: {}x{} colortex{} fb=0x{} depth=0x{} dummy=0x{}",
                w, h, java.util.Arrays.toString(colortexNumbers),
                Integer.toHexString(frameBuffer), Integer.toHexString(depth),
                Integer.toHexString(dummy));
        return true;
    }

    /**
     * A 1x1 cleared RGBA8 texture for pack samplers with no real source.
     *
     * <p>RGBA8 rather than 16F because nothing samples it for precision, and a
     * single texel with clamp wrap returns the same value for every coordinate —
     * which is what makes "absent" behave like a constant zero rather than like a
     * broken sample.
     */
    private static int createDummy() {
        try (java.lang.foreign.Arena arena = java.lang.foreign.Arena.ofConfined()) {
            java.lang.foreign.MemorySegment px = arena.allocate(4);
            px.fill((byte) 0);
            int h = BgfxNative.createTexture2DWithPixels(1, 1,
                    BgfxNative.TEXTURE_FORMAT_RGBA8, FLAGS_CLAMP, px, 4);
            if (h == BgfxNative.INVALID_HANDLE) {
                LOG.warn("pack gbuffer: could not create the placeholder texture; "
                        + "unsupported pack samplers will stay unbound");
                return BgfxNative.INVALID_HANDLE;
            }
            return h;
        }
    }

    public static boolean isReady() {
        return created && frameBuffer != BgfxNative.INVALID_HANDLE;
    }

    /** The frame buffer the pack's gbuffer stage should render into. */
    public static int frameBuffer() {
        return frameBuffer;
    }

    /**
     * The framebuffer the named entry's draws should land in, or
     * {@code INVALID_HANDLE} when none can be built.
     *
     * <h2>Why per-entry, not the union</h2>
     *
     * <p>{@link #frameBuffer} covers every output slot any gbuffer stage could
     * write, with attachment order {@code {0, 6, 4, 3, 8}}. That works when every
     * stage happens to agree on which {@code colortex} number sits at which slot,
     * but Complementary's stages do not — terrain's slot 1 is colortex6 while
     * water's slot 1 is colortex3. Routing water through the union framebuffer
     * silently rewrites its slot 1 into terrain's colortex6 target, and the pack's
     * own colortex3 consumer then reads the previous frame's value (or zero, on
     * the first frame after a resize). The visible result is missing translucent
     * data on water and hand; the cause is a positional attachment map that
     * cannot serve both.
     *
     * <p>This method builds one framebuffer per entry, with attachments at exactly
     * the colortex numbers the entry's DRAWBUFFERS comment names, in slot order.
     * The same texture handles back the same colortex numbers, so the attachments
     * alias across entries (colortex0 is shared), but each entry's <em>slot
     * index</em> is its own — slot 1 means "the entry's second attachment",
     * regardless of which colortex that is.
     *
     * <h2>Why the cache is static</h2>
     *
     * <p>A framebuffer is a device object, so the same entry queried twice
     * returns the same handle. The map is cleared by {@link #destroy} when the
     * backbuffer resizes: the textures it references are recreated at that point,
     * and the framebuffer built against the old handles is invalid. A new build
     * is cheap (one {@code bgfx_create_frame_buffer} call) so no attempt is made
     * to invalidate surgically.
     *
     * <h2>Failure modes</h2>
     *
     * <ul>
     *   <li>{@code entry} has no {@code .drawbin} sidecar — returns the legacy
     *       union framebuffer, which is correct for the common "one attachment"
     *       case (slot 0 is colortex0).</li>
     *   <li>sidecar names a {@code colortex} number this renderer does not
     *       allocate (e.g. colortex 9) — returns {@code INVALID_HANDLE} so the
     *       caller falls through to its no-op path and the draw is skipped rather
     *       than pointed at an unbound texture.</li>
     *   <li>sidecar is empty — treated identically to absent: defaults to a
     *       single-attach framebuffer.</li>
     * </ul>
     */
    public static int entryFrameBuffer(String entry) {
        if (!created) return BgfxNative.INVALID_HANDLE;
        if (entry == null) return frameBuffer;

        // Cache hit. Keyed on the entry alone: a single entry always wants the
        // same attachment set, and the cache lifetime equals the texture lifetime
        // (both cleared in destroy()).
        int[] cached = entryFrameBuffers.get(entry);
        if (cached != null) return cached[0];

        String draw = PackProgramLoader.drawbuffersFor(entry);
        if (draw == null || draw.isEmpty()) {
            // No DRAWBUFFERS comment in the entry: assume a single attachment at
            // slot 0. The pack author's typical "write once" entry looks like
            // this, and the union framebuffer is exact for it.
            return frameBuffer;
        }

        // Decode the digit string into one attachment per slot. Each digit is a
        // colortex number; the position in the string is the slot index. A
        // duplicate number ("0364" never does this, but a future pack might) is
        // allowed by GLSL and rejected by Metal — checked here so the failure is
        // loud rather than a runtime abort.
        int slots = draw.length();
        int[] targets = new int[slots];
        java.util.Set<Integer> seen = new java.util.HashSet<>(slots);
        for (int i = 0; i < slots; i++) {
            int n = draw.charAt(i) - '0';
            if (n < 0 || n > 9 || !seen.add(n)) {
                LOG.error("pack entry '{}' has malformed DRAWBUFFERS: '{}' "
                                + "(slot {} -> colortex{}, duplicate or non-digit)",
                        entry, draw, i, n);
                return BgfxNative.INVALID_HANDLE;
            }
            int tex = textureForColortex(n);
            if (tex == BgfxNative.INVALID_HANDLE) {
                // colortex not allocated. Likely a pack program that writes a
                // number this renderer never grew (e.g. colortex9), or one that
                // the loader couldn't resolve.
                LOG.error("pack entry '{}' DRAWBUFFERS: '{}' references colortex{}, "
                                + "which is not allocated; the entry's draws will be skipped",
                        entry, draw, n);
                return BgfxNative.INVALID_HANDLE;
            }
            targets[i] = tex;
        }

        int fb = BgfxNative.createFrameBufferMrt(targets, depth, null);
        if (fb == BgfxNative.INVALID_HANDLE) {
            LOG.error("pack entry '{}' DRAWBUFFERS: '{}' could not be built into a "
                            + "{}x{} framebuffer with {} attachments",
                    entry, draw, width, height, slots);
            return BgfxNative.INVALID_HANDLE;
        }
        entryFrameBuffers.put(entry, new int[]{fb});
        LOG.info("pack entry framebuffer ready for '{}': DRAWBUFFERS={} -> fb=0x{}",
                entry, draw, Integer.toHexString(fb));
        return fb;
    }

    /**
     * Per-entry framebuffers keyed on entry name, with the same lifetime as the
     * textures they reference.
     *
     * <p>Linked so a startup log walks them in the order they were first drawn;
     * the order is not significant for correctness.
     */
    private static final java.util.Map<String, int[]> entryFrameBuffers =
            new java.util.LinkedHashMap<>();

    public static int depthTexture() {
        return depth;
    }

    public static int width() {
        return width;
    }

    public static int height() {
        return height;
    }

    /**
     * The {@code colortex} number holding the lit scene colour — what the frame
     * should look like before any overlay.
     *
     * <p>{@code gbuffers_terrain} writes its final {@code color} to
     * {@code gl_FragData[0]}, and the pack's {@code DRAWBUFFERS:06} puts that in
     * {@code colortex0}. So attachment 0 is the finished world image, and it is what
     * gets copied to the presented target before the GUI draws on top.
     */
    private static final int SCENE_COLOR_INDEX = 0;

    /**
     * The texture holding the lit scene colour; {@code INVALID_HANDLE} when absent.
     *
     * <p>Resolved through {@link #postTexture}, not {@link #textureForColortex}: the
     * chain writes colortex0 by ping-ponging, so after {@code composite1} the frame's
     * finished image is in whichever generation that stage wrote, not necessarily in
     * the gbuffer's own attachment. Reading generation 0 here would present the
     * pre-lighting buffer — which looks like the chain did nothing at all.
     */
    public static int sceneColorTexture() {
        return postTexture(SCENE_COLOR_INDEX);
    }

    /**
     * The texture for a {@code colortex} number, or {@code INVALID_HANDLE}.
     *
     * <p>Looks up by <em>number</em>, not by attachment slot, so a caller that
     * wants "colortex3" gets colortex3 whatever order the attachments were created
     * in. The composite stages address their inputs this way.
     */
    public static int textureForColortex(int n) {
        for (int i = 0; i < colortexNumbers.length; i++) {
            if (colortexNumbers[i] == n) return colortex[i];
        }
        return BgfxNative.INVALID_HANDLE;
    }

    /**
     * Every {@code colortex} number this gbuffer produces, in attachment order.
     *
     * <p>Used by the composite runner to decide which of a stage's samplers have a
     * real source, and which fall through to the placeholder.
     */
    public static int[] colortexNumbers() {
        return colortexNumbers.clone();
    }

    /**
     * Colours the post chain needs that the gbuffer does not write.
     *
     * <p>{@code deferred1} writes {@code DRAWBUFFERS:05} — colortex0 plus colortex5
     * — and {@code composite} writes {@code DRAWBUFFERS:7}. Neither 5 nor 7 is a
     * gbuffer output, so they are created separately, at the same size and format,
     * and used as single-target post buffers.
     *
     * <p>They are not added to {@link #GBUFFER_COLORTEX} because that array is the
     * <em>attachment order</em> the gbuffer shaders index into. Appending to it
     * would shift nothing (the pack's indices are 0..4) but would make the gbuffer
     * framebuffer carry attachments no gbuffer stage writes, and the total would go
     * past bgfx's eight.
     */
    private static final int[] POST_COLORTEX = {5, 7};

    /**
     * Post-chain targets, keyed by {@code colortex} number, each holding two
     * generations.
     *
     * <h2>Why two</h2>
     *
     * <p>A composite stage reads and writes the same {@code colortex}. {@code
     * deferred1} is declared {@code DRAWBUFFERS:05} and its first statement is
     * {@code texelFetch(colortex0, ...)} — it is a lighting pass over the opaque
     * scene, writing the lit result back into the buffer it read. {@code
     * composite1} does the same. Attaching the sampled texture as a render target
     * in the same draw is a feedback loop: Metal's behaviour is undefined (in
     * practice the attachment wins and every fetch reads an undefined value), and
     * GL forbids it outright.
     *
     * <p>Iris solves this by ping-ponging: {@code BufferFlipper} tracks which
     * buffers are "flipped", a pass reads the non-flipped variant and writes the
     * flipped one, and the flag toggles afterwards. That is reproduced here —
     * {@link #postReadIndex} is the flip state, {@link #postTexture} is the read
     * variant, {@link #postWriteTexture} is the other.
     *
     * <p>Generation 0 of a number the gbuffer writes <em>is</em> the gbuffer's own
     * attachment: the world draws into it before the chain runs, so there is
     * nothing to copy. Generation 1 is allocated on demand. A number the gbuffer
     * does not write (5, 7) gets both generations allocated.
     */
    private static final java.util.Map<Integer, int[]> postTextures = new java.util.LinkedHashMap<>();

    /**
     * Which generation each {post,gbuffer} target is currently being read from.
     *
     * <p>Zero for a fresh frame. {@link #postWriteTexture} returns the
     * <em>other</em> one, and {@link #flip} advances it after a stage has written.
     * Reset at the end of {@link #runChain}-equivalent work so every frame's first
     * stage reads what the gbuffer wrote into generation 0.
     */
    private static final java.util.Map<Integer, Integer> postReadIndex = new java.util.LinkedHashMap<>();

    /**
     * One generation of a post-chain {@code colortex}, creating it on first use.
     *
     * @param generation 0 or 1
     * @return a bgfx texture handle, or {@code INVALID_HANDLE}
     */
    private static int postGeneration(int colortexNumber, int generation) {
        if (!created) return BgfxNative.INVALID_HANDLE;

        int[] pair = postTextures.get(colortexNumber);
        if (pair == null) {
            pair = new int[]{BgfxNative.INVALID_HANDLE, BgfxNative.INVALID_HANDLE};
            postTextures.put(colortexNumber, pair);
        }
        if (pair[generation] != BgfxNative.INVALID_HANDLE) return pair[generation];

        // Generation 0 of a gbuffer output is the gbuffer's own attachment. It
        // already holds the world by the time the chain runs, so alias it rather
        // than allocating a second copy and a blit.
        if (generation == 0) {
            int own = textureForColortex(colortexNumber);
            if (own != BgfxNative.INVALID_HANDLE) {
                pair[0] = own;
                return own;
            }
        }

        int t = BgfxNative.createTexture2D(width, height, false, 1,
                BgfxNative.TEXTURE_FORMAT_RGBA16F, TEXTURE_RT | FLAGS_NO_MIP, 0L);
        if (t == BgfxNative.INVALID_HANDLE) {
            LOG.error("pack gbuffer: bgfx rejected colortex{} generation {} ({}x{})",
                    colortexNumber, generation, width, height);
            return BgfxNative.INVALID_HANDLE;
        }
        pair[generation] = t;
        return t;
    }

    /** The variant of a {@code colortex} a stage should <em>read</em>. */
    public static int postTexture(int colortexNumber) {
        return postGeneration(colortexNumber, readIndexOf(colortexNumber));
    }

    /**
     * The variant of a {@code colortex} a stage should <em>write</em>.
     *
     * <p>Never the one {@link #postTexture} returns, which is the whole point: a
     * stage declared with an output it also samples would otherwise be reading and
     * writing one texture.
     */
    public static int postWriteTexture(int colortexNumber) {
        return postGeneration(colortexNumber, readIndexOf(colortexNumber) ^ 1);
    }

    private static int readIndexOf(int colortexNumber) {
        Integer i = postReadIndex.get(colortexNumber);
        return i == null ? 0 : (i & 1);
    }

    /**
     * Advances a {@code colortex} to the generation just written.
     *
     * <p>Called by the chain runner after a stage's view has been submitted, for
     * each of that stage's outputs.
     */
    public static void flip(int colortexNumber) {
        postReadIndex.put(colortexNumber, readIndexOf(colortexNumber) ^ 1);
    }

    /**
     * Returns every target to generation 0.
     *
     * <p>Run at the end of each frame: the gbuffer always draws into generation 0,
     * so the next frame's first composite stage has to read it. Leaving the flip
     * state where the last stage left it makes the second frame read a stale
     * generation — measured as the whole image lagging one frame behind.
     */
    public static void resetFlips() {
        postReadIndex.clear();
    }

    /**
     * Framebuffers keyed by their attachment list, for the post chain.
     *
     * <p>A composite stage writes one or two targets, and bgfx needs a framebuffer
     * whose attachments match those output slots <em>in order</em>. Cached because
     * the same lists recur every frame and a framebuffer is a device object.
     *
     * <p>The key carries each attachment's <em>generation</em>, not just its
     * number: colortex0 appears as an output twice per frame (deferred1 and
     * composite1), once per generation, so keying on the number alone would hand
     * the second stage the first stage's framebuffer and write into the wrong
     * variant.
     */
    private static final java.util.Map<String, int[]> postFrameBuffers = new java.util.LinkedHashMap<>();

    /**
     * A framebuffer writing to the given {@code colortex} numbers, in slot order.
     *
     * <p>Uses {@link #postWriteTexture}, i.e. the generation not being read, so the
     * caller's samplers and this target never alias.
     *
     * <p>No depth attachment: these are fullscreen post passes that neither test nor
     * write depth. Attaching one would need a second depth texture (the scene's is
     * still being read as {@code depthtex0}), and it is not needed.
     *
     * @return a bgfx framebuffer handle, or {@code INVALID_HANDLE}
     */
    public static int postFrameBuffer(int... colortexNumbers) {
        if (!created || colortexNumbers.length == 0) return BgfxNative.INVALID_HANDLE;

        StringBuilder key = new StringBuilder();
        int[] targets = new int[colortexNumbers.length];
        for (int i = 0; i < colortexNumbers.length; i++) {
            int n = colortexNumbers[i];
            int gen = readIndexOf(n) ^ 1;
            key.append(n).append(':').append(gen).append(',');

            int t = postGeneration(n, gen);
            if (t == BgfxNative.INVALID_HANDLE) return BgfxNative.INVALID_HANDLE;
            targets[i] = t;
        }
        String k = key.toString();

        int[] cached = postFrameBuffers.get(k);
        if (cached != null) return cached[0];

        int fb = BgfxNative.createFrameBufferMrt(targets, BgfxNative.INVALID_HANDLE, null);
        if (fb == BgfxNative.INVALID_HANDLE) {
            LOG.error("pack gbuffer: could not build a post framebuffer for colortex{}",
                    java.util.Arrays.toString(colortexNumbers));
            return BgfxNative.INVALID_HANDLE;
        }
        postFrameBuffers.put(k, new int[]{fb});
        return fb;
    }

    /**
     * The texture a pack sampler name should bind to, or {@code INVALID_HANDLE} when
     * there is no honest answer.
     *
     * <p>{@code depthtex0} and {@code depthtex1} are both the scene depth: vanilla
     * has one depth buffer, not the two Iris exposes (which differ only when
     * translucents have been drawn into the second). Pointing both at the same
     * texture is therefore correct for the opaque case and no worse than an
     * unbound read for the translucent one.
     *
     * <p>Any {@code colortex<n>} that was created resolves to it. Any other
     * {@code colortex} resolves to {@link #dummy}, and so does every {@code gaux*}
     * except {@code gaux2}, which aliases colortex5 (what {@code deferred1} writes).
     * The rest of the {@code gaux} family is produced by gbuffer passes this
     * renderer does not run, and a cleared dummy keeps the terms that read them at a
     * defined value.
     *
     * @return a bgfx texture handle, or {@code INVALID_HANDLE}
     */
    public static int samplerTarget(String packSamplerName) {
        if (!created) return BgfxNative.INVALID_HANDLE;

        // depthtex0 is the live scene depth. depthtex1 is the *opaque* copy, which
        // differs once translucent geometry has drawn into depthtex0 — see
        // #opaqueDepth. Falling back to depth only when the copy target could not
        // be allocated keeps this correct where it can be and merely flat where it
        // cannot, rather than unbound everywhere.
        if ("depthtex0".equals(packSamplerName)) {
            return depth;
        }
        if ("depthtex1".equals(packSamplerName)) {
            if (opaqueDepthValid && opaqueDepth != BgfxNative.INVALID_HANDLE) {
                return opaqueDepth;
            }
            return depth;
        }
        if (packSamplerName.startsWith("colortex")) {
            int n = parseIndex(packSamplerName, "colortex");
            // Always through postTexture, never textureForColortex: that one ignores
            // the ping-pong state, so a stage after the one that wrote this buffer
            // would read the generation before it. deferred1 writes colortex0 and
            // composite1 reads it — resolving the read directly to the gbuffer's
            // attachment would hand composite1 the unlit scene.
            for (int i = 0; i < colortexNumbers.length; i++) {
                if (colortexNumbers[i] == n) return postTexture(n);
            }
            // colortex5/7 are post targets rather than gbuffer outputs. Resolving
            // through postTexture both creates them on demand and keeps a single
            // answer for "where does colortex5 live".
            for (int p : POST_COLORTEX) {
                if (p == n) return postTexture(p);
            }
            return dummy;
        }
        if (packSamplerName.startsWith("gaux")) {
            // gaux2 is an alias for colortex5. The pack's shaders read it directly
            // (gbuffers_water's cloudLinearDepth, for instance), and colortex5 is
            // what deferred1 writes — so once that stage runs, gaux2 must resolve to
            // the same texture or the alias reads a constant zero.
            int n = parseIndex(packSamplerName, "gaux");
            if (n == 2) return postTexture(5);
            return dummy;
        }
        return BgfxNative.INVALID_HANDLE;
    }

    /** Parses the numeric suffix of a {@code colortex12}-style name, or -1. */
    private static int parseIndex(String name, String prefix) {
        try {
            return Integer.parseInt(name.substring(prefix.length()));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Copies {@code depthtex0} into {@code depthtex1}, marking the opaque depth as
     * final for this frame.
     *
     * <p>Called once per frame at the boundary between opaque and translucent
     * geometry — see {@link #opaqueDepth}. The copy is issued into a fresh view so
     * it lands after every opaque draw (lower view ids) and before the translucent
     * pass that reads it (a higher id); bgfx orders blits before draws within a
     * view, but nothing orders across views except the id.
     *
     * <p>Idempotent per frame: the second and later calls are no-ops, so a frame
     * with several translucent passes still copies only the opaque depth.
     *
     * @return true when a copy was issued
     */
    public static boolean copyOpaqueDepth() {
        if (!created || opaqueDepthValid) return false;
        opaqueDepthValid = true;

        if (opaqueDepth == BgfxNative.INVALID_HANDLE || depth == BgfxNative.INVALID_HANDLE) {
            return false;
        }

        int view = BgfxContext.allocView();
        BgfxNative.setViewRect(view, 0, 0, width, height);
        // No framebuffer, no clear: this view exists only to carry a blit.
        BgfxNative.setViewClear(view, 0, 0, 1.0f, 0);
        BgfxNative.setViewMode(view, BgfxNative.VIEW_MODE_SEQUENTIAL);

        try (java.lang.foreign.Arena arena = java.lang.foreign.Arena.ofConfined()) {
            java.lang.foreign.MemorySegment regions = arena.allocate(
                    (long) BgfxNative.TEXTURE_REGION_SIZE * 2, 8);
            regions.fill((byte) 0);
            BgfxNative.writeTextureRegion(regions, 0,
                    opaqueDepth, 0, 0, 0, 0, width, height, 1);
            BgfxNative.writeTextureRegion(regions, BgfxNative.TEXTURE_REGION_SIZE,
                    depth, 0, 0, 0, 0, width, height, 1);
            BgfxNative.blit(view, regions.asSlice(0, BgfxNative.TEXTURE_REGION_SIZE),
                    regions.asSlice(BgfxNative.TEXTURE_REGION_SIZE,
                            BgfxNative.TEXTURE_REGION_SIZE));
        }
        if (Boolean.getBoolean("thermite.depthTrace")) {
            LOG.info("depthtex1 copy issued: depth=0x{} -> opaque=0x{} view={} {}x{}",
                    Integer.toHexString(depth), Integer.toHexString(opaqueDepth),
                    view, width, height);
        }
        return true;
    }

    /** Clears the per-frame "opaque depth copied" flag; called at frame start. */
    public static void resetOpaqueDepth() {
        opaqueDepthValid = false;
    }

    /** True when this frame's {@link #opaqueDepth} holds the opaque scene depth. */
    public static boolean opaqueDepthValid() {
        return opaqueDepthValid && opaqueDepth != BgfxNative.INVALID_HANDLE;
    }

    /** Releases every target. Safe to call repeatedly and from the render thread. */
    public static synchronized void destroy() {
        if (frameBuffer != BgfxNative.INVALID_HANDLE) {
            BgfxNative.destroyFrameBuffer(frameBuffer);
            frameBuffer = BgfxNative.INVALID_HANDLE;
        }

        // Per-entry framebuffers reference the textures freed below. Destroy them
        // first or the new entryFrameBuffer() call after a resize would hand out
        // a stale handle.
        for (int[] fb : entryFrameBuffers.values()) {
            if (fb[0] != BgfxNative.INVALID_HANDLE) BgfxNative.destroyFrameBuffer(fb[0]);
        }
        entryFrameBuffers.clear();

        // Generation 0 of a gbuffer output is the gbuffer's own attachment, not a
        // separate allocation — see postGeneration. Destroying it twice hands Metal
        // a handle it has already freed and double-frees the resource, which
        // survives the Java side and surfaces as a crash inside the allocator. So
        // the gbuffer's handles are collected first and the post loop skips them.
        java.util.Set<Integer> owned = new java.util.HashSet<>();
        for (int t : colortex) {
            if (t != BgfxNative.INVALID_HANDLE) owned.add(t);
        }
        for (int t : colortex) {
            if (t != BgfxNative.INVALID_HANDLE) BgfxNative.destroyTexture(t);
        }
        colortex = new int[0];
        colortexNumbers = new int[0];

        if (depth != BgfxNative.INVALID_HANDLE) {
            BgfxNative.destroyTexture(depth);
            depth = BgfxNative.INVALID_HANDLE;
        }
        if (opaqueDepth != BgfxNative.INVALID_HANDLE) {
            BgfxNative.destroyTexture(opaqueDepth);
            opaqueDepth = BgfxNative.INVALID_HANDLE;
        }
        opaqueDepthValid = false;
        if (dummy != BgfxNative.INVALID_HANDLE) {
            BgfxNative.destroyTexture(dummy);
            dummy = BgfxNative.INVALID_HANDLE;
        }

        // Post targets and their framebuffers are sized to the viewport, so a
        // resize has to release them or the next frame would render post passes at
        // the old dimensions into half the new window.
        for (int[] fb : postFrameBuffers.values()) {
            if (fb[0] != BgfxNative.INVALID_HANDLE) BgfxNative.destroyFrameBuffer(fb[0]);
        }
        postFrameBuffers.clear();
        for (int[] pair : postTextures.values()) {
            for (int t : pair) {
                if (t != BgfxNative.INVALID_HANDLE && !owned.contains(t)) {
                    BgfxNative.destroyTexture(t);
                }
            }
        }
        postTextures.clear();
        postReadIndex.clear();
        created = false;
        width = 0;
        height = 0;
    }

    /** Clears the "creation failed" latch, so a resize can retry. */
    public static synchronized void resetFailure() {
        failed = false;
    }

    /** Diagnostics: the created attachment set, for the periodic log. */
    public static String describe() {
        if (!created) return "none";
        return width + "x" + height
                + " colortex" + java.util.Arrays.toString(colortexNumbers)
                + " fb=0x" + Integer.toHexString(frameBuffer)
                + " depth=0x" + Integer.toHexString(depth);
    }

    /** The current backbuffer size, for a caller that only wants to check. */
    public static int backbufferWidth() {
        return BgfxContext.backbufferWidth();
    }
}
