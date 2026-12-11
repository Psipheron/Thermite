package dev.thermite.client.bgfx.pack;

import dev.thermite.client.bgfx.BgfxContext;
import dev.thermite.client.bgfx.BgfxPipelineResolver;
import dev.thermite.client.bgfx.ffm.BgfxNative;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Map;

/**
 * Runs a pack's {@code deferred}/{@code composite} chain as fullscreen passes.
 *
 * <h2>Why a separate path from {@link dev.thermite.client.bgfx.BgfxRenderPass}</h2>
 *
 * <p>Every pack program that reaches vanilla does so by <em>replacing</em> a
 * pipeline: vanilla names a pipeline, {@link PackPipelineMap} names the pack entry,
 * and the draw arrives with vanilla's vertex buffers and uniform blocks. The
 * composite chain has no such counterpart. Vanilla records no pass that draws a
 * fullscreen triangle into an offscreen colour target, so there is nothing to
 * substitute into — the pass has to be issued by the renderer itself, with its own
 * vertex data and its own uniform block.
 *
 * <p>That is the whole reason this class exists rather than another entry in
 * {@code BY_LOCATION}.
 *
 * <h2>The draw</h2>
 *
 * <p>One triangle, three vertices, no vertex buffer contents that matter: the pack's
 * composite vertex stages build {@code gl_Position} from {@code ftransform()}, which
 * the transpiler turns into {@code u_modelViewProjection * vec4(a_position, 1.0)}.
 * So the attributes the layout must carry are the position and — because
 * {@code gbuffers_*}'s composite stages take {@code texCoord} from
 * {@code gl_MultiTexCoord0} — {@code a_texcoord0}. Both are supplied per vertex
 * below, and the positions are already in clip space, so
 * {@code u_modelViewProjection} is the identity (see
 * {@link PackUniformMap#postStage}).
 *
 * <p>A triangle rather than a quad: three vertices cover the screen with no seam,
 * and one fewer vertex than a quad means the rasteriser never has to merge a
 * diagonal.
 *
 * <h2>Samplers</h2>
 *
 * <p>A composite stage's inputs <em>are</em> the gbuffer attachments — that is the
 * whole point of the deferred chain. {@link PackGbuffer#samplerTarget} maps each
 * declared sampler name to the texture it should read, and this class binds it. A
 * name with no source binds the placeholder, so a stage reading a buffer this
 * renderer does not produce gets a defined zero rather than heap memory.
 */
public final class PackComposite {

    private static final Logger LOG = LoggerFactory.getLogger("thermite/pack");

    /**
     * {@code BGFX_STATE_WRITE_RGB | BGFX_STATE_WRITE_A}.
     *
     * <p>No depth test and no culling: this is a fullscreen post pass whose triangle
     * is already in clip space, so there is nothing to test against and nothing to
     * cull. Blending is off — the stage computes its final colour.
     */
    private static final long STATE_POST = 0x0000000000000007L;

    /** Clamp + point sampling: these are screen-sized buffers sampled at exact texels. */
    private static final int SAMPLER_CLAMP_POINT =
            0x00000002   // BGFX_SAMPLER_U_CLAMP
            | 0x00000008 // BGFX_SAMPLER_V_CLAMP
            | 0x00000040 // BGFX_SAMPLER_MIN_POINT
            | 0x00000010; // BGFX_SAMPLER_MAG_POINT

    /**
     * Vertex stride: {@code float3 a_position} + {@code float2 a_texcoord0}.
     *
     * <p>20 bytes, which is also what the prewarm assumed for a pack's fullscreen
     * vertex layout ({@code a_position} float3 at 0, {@code a_texcoord0} vec2 at 12).
     * bgfx matches attributes by <em>name</em> against the shader's reflection, and
     * derives offsets by accumulating the declared sizes in order — so the order
     * here has to be position then texcoord, or the texcoord reads the position's
     * third component.
     */
    private static final int VERTEX_STRIDE = 20;

    private static final byte[] VERTICES = buildVertices();

    private PackComposite() {}

    /** One bgfx dynamic vertex buffer, created on first use. */
    private static int vertexBuffer = BgfxNative.INVALID_HANDLE;

    private static boolean failed;

    /**
     * Builds the fullscreen triangle.
     *
     * <p>Positions are in clip space and oversized: {@code (-1,-1)}, {@code (3,-1)},
     * {@code (-1,3)}. A triangle that large covers the viewport exactly and puts the
     * diagonal outside it, so no seam or half-covered edge pixel appears along any
     * visible boundary. The UVs are chosen so that the covered region maps to
     * {@code [0,1]}: with that triangle, {@code uv = (position + 1) / 2}.
     */
    private static byte[] buildVertices() {
        float[][] corners = {
                {-1f, -1f, 0f, 0f, 0f},
                {3f, -1f, 0f, 2f, 0f},
                {-1f, 3f, 0f, 0f, 2f},
        };
        byte[] out = new byte[corners.length * VERTEX_STRIDE];
        int at = 0;
        for (float[] c : corners) {
            for (float v : c) {
                int bits = Float.floatToRawIntBits(v);
                out[at++] = (byte) bits;
                out[at++] = (byte) (bits >>> 8);
                out[at++] = (byte) (bits >>> 16);
                out[at++] = (byte) (bits >>> 24);
            }
        }
        return out;
    }

    private static int vertexBuffer() {
        if (vertexBuffer != BgfxNative.INVALID_HANDLE) return vertexBuffer;
        if (failed) return BgfxNative.INVALID_HANDLE;

        // Position (3 floats) then texcoord (2 floats). bgfx derives the second
        // attribute's offset from the first's size, so this order IS the layout.
        int[] attribs = {BgfxNative.ATTRIB_POSITION, BgfxNative.ATTRIB_TEXCOORD0};
        int[] counts = {3, 2};
        int[] types = {BgfxNative.ATTRIB_TYPE_FLOAT, BgfxNative.ATTRIB_TYPE_FLOAT};
        boolean[] normalized = {false, false};
        boolean[] asInt = {false, false};

        int h = BgfxNative.createDynamicVertexBuffer(VERTICES, attribs, counts, types,
                normalized, asInt, false);
        if (h == BgfxNative.INVALID_HANDLE) {
            LOG.error("pack composite: bgfx rejected the fullscreen vertex buffer");
            failed = true;
            return BgfxNative.INVALID_HANDLE;
        }
        vertexBuffer = h;
        return h;
    }

    /**
     * Runs {@code entry} as a fullscreen pass into {@code targetView}.
     *
     * @param entry      pack entry name, e.g. {@code "deferred1"}
     * @param targetView bgfx view to submit into; its framebuffer and rect must
     *                   already be configured by the caller
     * @param target     framebuffer the view renders into, for the caller's benefit
     * @return true when the pass was issued
     */
    public static boolean run(String entry, int targetView, int target,
                              int width, int height) {
        BgfxPipelineResolver.Program program = PackPipelineMap.programFor(entry);
        if (program == null || program.handle() == 0) return false;

        int vb = vertexBuffer();
        if (vb == BgfxNative.INVALID_HANDLE) return false;

        int stageCount = bindSamplers(program);
        bindUniforms(program);

        BgfxNative.setVertexCount(0); // clear any procedural count from an earlier draw
        BgfxNative.setDynamicVertexBuffer(0, vb, 0, 3);
        BgfxNative.setState(STATE_POST, 0);
        BgfxNative.submit(targetView, program.handle(), 0, 0xff);

        if (stageCount > 0) {
            LOG.debug("composite '{}' -> fb=0x{} view={} {}x{} samplers={}",
                    entry, Integer.toHexString(target), targetView, width, height, stageCount);
        }
        return true;
    }

    /**
     * Binds every sampler the program declares to its gbuffer source.
     *
     * <p>Returns the number bound, which is the caller's only signal that the pass
     * had any input at all — a composite stage with zero bound samplers renders a
     * constant colour, and that is worth being able to see in a log.
     */
    private static int bindSamplers(BgfxPipelineResolver.Program program) {
        int bound = 0;
        for (Map.Entry<String, Integer> e : program.samplerStages().entrySet()) {
            String name = e.getKey();
            int stage = e.getValue();
            int handle = program.samplerHandle(name);
            if (handle == 0xffff) continue;

            int texture = PackGbuffer.samplerTarget(name);
            if (texture == BgfxNative.INVALID_HANDLE) continue;

            BgfxNative.setTexture(stage, handle, texture, SAMPLER_CLAMP_POINT);
            bound++;
        }
        return bound;
    }

    /**
     * Sets the members a composite pass needs, from the same derivation the world
     * path uses.
     *
     * <p>{@link PackUniformMap#expand} is called with <em>no</em> vanilla blocks: a
     * composite pass has none. Every member it can still derive — the cached camera
     * rotation, the cached fog colour, the identity model-view-projection — comes
     * from that call, and the rest stay at their zero default.
     */
    private static void bindUniforms(BgfxPipelineResolver.Program program) {
        Map<String, byte[]> values = PackUniformMap.expand(Map.of(), Map.of());

        MemorySegment seg = scratch();
        for (Map.Entry<String, byte[]> e : values.entrySet()) {
            BgfxPipelineResolver.UniformSlot slot = program.uniformSlots().get(e.getKey());
            if (slot == null || slot.unbindable()) continue;

            byte[] bytes = e.getValue();
            int len = Math.min(bytes.length, SCRATCH_BYTES);
            seg.fill((byte) 0);
            MemorySegment.copy(bytes, 0, seg, ValueLayout.JAVA_BYTE, 0, len);
            BgfxNative.setUniform(slot.handle(), seg.address(), slot.setUniformNum());
        }
    }

    /** One scratch segment, reused: bgfx copies what it is handed before returning. */
    private static MemorySegment scratch() {
        MemorySegment s = SCRATCH;
        if (s == null) SCRATCH = s = Arena.ofAuto().allocate(SCRATCH_BYTES, 16);
        return s;
    }

    private static final int SCRATCH_BYTES = 112;
    private static MemorySegment SCRATCH;

    /** True when the triangle was created; a diagnostic for the pass runner. */
    public static boolean isReady() {
        return vertexBuffer() != BgfxNative.INVALID_HANDLE;
    }

    /** One entry in the chain: the program to run and where its outputs go. */
    private record Stage(String entry, int[] outputs) {}

    /**
     * The chain, in order.
     *
     * <p>Each stage's output list must match the number of colour attachments its
     * <em>compiled shader</em> writes, in slot order. That is not the same as its
     * {@code DRAWBUFFERS} text: {@code /*DRAWBUFFERS:05*}{@code /} sits inside an
     * {@code #if}, and the pack's own settings select the wider variant. Measured
     * from the prewarm artifacts with this pack's defaults
     * ({@code BLOCK_REFLECT_QUALITY 3}, {@code RP_MODE 1}), the fragment stages emit
     * {@code color(0)..color(2)} for {@code deferred1} and {@code color(0)..color(1)}
     * for the other two.
     *
     * <p>bgfx sizes its pipeline from the framebuffer's attachment count, so a
     * mismatch is not a partial write — the draw fails to start.
     *
     * <p>{@code deferred1} — the deferred lighting pass. Reads the gbuffer, and
     * writes colortex0 (lit scene), colortex5 (the volumetric light factor in
     * {@code .a}, which {@code gaux2} aliases) and colortex4 (the reflection
     * normal/fresnel term, {@code gaux1}'s slot in the legacy alias table).
     *
     * <p>{@code composite} — atmosphere and the light shaft. Reads colortex5's
     * {@code vlFactor}, writes colortex7 with colortex1 as the second target.
     *
     * <p>{@code composite1} — fog, reflections and the volumetric multiply. Writes
     * colortex0 plus colortex5 again.
     *
     * <p>{@code composite2..7} are deliberately absent. Each one reads a colortex
     * this renderer never writes (3 for bloom, 4 for the reflection target), so
     * running them would mix a defined zero into the image — worse than not running
     * them, because they write colortex0 and would replace a correct scene with a
     * washed-out one. {@code final} is absent for the same reason: it reads
     * colortex3, which is empty here.
     */
    private static final Stage[] CHAIN = {
            new Stage("deferred1", new int[]{0, 5, 4}),
            new Stage("composite", new int[]{7, 1}),
            new Stage("composite1", new int[]{0, 5}),
    };

    /**
     * Runs the whole chain, if the pack is present.
     *
     * <p>Called once per frame after the world has been drawn into the gbuffer and
     * before the overlay blits it to the backbuffer. Each stage gets its own view so
     * bgfx runs them in order; the last one writes colortex0, which is what the
     * present copy reads.
     *
     * <p>Each stage is a ping-pong step. {@link PackGbuffer#postFrameBuffer} targets
     * the generation the stage is <em>not</em> reading, and the outputs are advanced
     * afterwards, so a stage declared with an output it also samples — which
     * {@code deferred1} and {@code composite1} both are — never attaches the texture
     * its own samplers bind.
     *
     * @return true when at least one stage ran
     */
    public static boolean runChain() {
        if (!PackGbuffer.isReady()) return false;
        // Diagnostic switch for an A/B on the pack's own image: present the raw
        // gbuffer rather than the deferred/composite result. Kept as a property
        // because the difference is only visible by looking, and recompiling to
        // compare is slow enough that the comparison does not get made.
        if (Boolean.getBoolean("thermite.noChain")) return false;

        boolean any = false;
        for (Stage s : CHAIN) {
            if (PackPipelineMap.programFor(s.entry()) == null) continue;

            int fb = PackGbuffer.postFrameBuffer(s.outputs());
            if (fb == BgfxNative.INVALID_HANDLE) continue;

            int view = BgfxContext.allocView();
            BgfxNative.setViewFrameBuffer(view, fb);
            BgfxNative.setViewRect(view, 0, 0, PackGbuffer.width(), PackGbuffer.height());
            // Sequential, like every other pass: the chain's whole correctness is
            // its order, and bgfx's default view mode sorts by program id.
            BgfxNative.setViewMode(view, BgfxNative.VIEW_MODE_SEQUENTIAL);
            // No clear. deferred1 writes both of its attachments over the whole
            // screen, and the later stages do too, so a clear would only cost fill
            // rate. Flags of 0 is BGFX_CLEAR_NONE. A stage that somehow covered less
            // than the screen would show the previous frame's contents, which is
            // visible enough to diagnose.
            BgfxNative.setViewClear(view, 0, 0, 1.0f, 0);

            if (run(s.entry(), view, fb, PackGbuffer.width(), PackGbuffer.height())) {
                // Advance only on a submitted stage. A skipped one — artifacts
                // missing, program rejected — wrote nothing, so flipping for it would
                // make the next stage read an unwritten generation.
                for (int output : s.outputs()) PackGbuffer.flip(output);
                any = true;
            } else {
                BgfxNative.touch(view);
            }
        }
        return any;
    }

    /** Frees the vertex buffer. Only needed on shutdown or a device reset. */
    public static synchronized void destroy() {
        if (vertexBuffer != BgfxNative.INVALID_HANDLE) {
            BgfxNative.destroyDynamicVertexBuffer(vertexBuffer);
            vertexBuffer = BgfxNative.INVALID_HANDLE;
        }
        failed = false;
    }
}
