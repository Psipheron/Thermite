package dev.thermite.client.bgfx;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexFormat;

import java.util.Collection;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.function.Supplier;

/**
 * A single render pass.
 *
 * <p>Maps onto one bgfx view plus a set of state/draw calls. The pass is
 * "submitted" on {@link #close()}, which is where the bgfx view would be
 * configured — but there is nothing to configure until a shader program exists,
 * so the pass currently only records what was asked for.
 *
 * <p>Skeleton status: tracks pipeline/texture/uniform bindings so the translation
 * logic can be written and unit-tested, and stubs every draw.
 */
public final class BgfxRenderPass implements RenderPass {

    private final BgfxDevice device;
    private final Supplier<String> label;
    private final GpuTextureView colorAttachment;
    private final OptionalInt clearColor;
    private final GpuTextureView depthAttachment;
    private final OptionalDouble clearDepth;

    private boolean closed;

    BgfxRenderPass(BgfxDevice device, Supplier<String> label,
                   GpuTextureView colorAttachment, OptionalInt clearColor,
                   GpuTextureView depthAttachment, OptionalDouble clearDepth) {
        this.device = device;
        this.label = label;
        this.colorAttachment = colorAttachment;
        this.clearColor = clearColor;
        this.depthAttachment = depthAttachment;
        this.clearDepth = clearDepth;
    }

    // ---------------------------------------------------------------- debug

    @Override
    public void pushDebugGroup(Supplier<String> label) {
        // bgfx: bgfx_set_marker(name) when BGFX_CONFIG_DEBUG_ANNOTATION is on.
    }

    @Override
    public void popDebugGroup() {
    }

    // ---------------------------------------------------------------- state

    @Override
    public void setPipeline(RenderPipeline pipeline) {
        // TODO: look up / compile the bgfx program for this pipeline. This is the
        // join point with the prewarm: the cache key here is exactly
        // (vertexShader, fragmentShader, shaderDefines).
    }

    @Override
    public void bindTexture(String name, GpuTextureView view, GpuSampler sampler) {
        // TODO: bgfx_set_texture(stage, sampler, handle, flags). The binding name
        // is a string in MC but bgfx wants a stage index, so a name->stage map
        // has to come out of shader reflection.
    }

    @Override
    public void setUniform(String name, GpuBuffer buffer) {
        // TODO: bgfx_set_uniform(handle, data, count) with a UniformHandle created
        // from the name. Note bgfx's uniform model has no UBOs, so this is where
        // the merged-uniform-block design from the prewarm pays off or hurts.
    }

    @Override
    public void setUniform(String name, GpuBufferSlice slice) {
        // As above, restricted to the slice range.
    }

    @Override
    public void enableScissor(int x, int y, int width, int height) {
        dev.thermite.client.bgfx.ffm.BgfxNative.setScissor(x, y, width, height);
    }

    @Override
    public void disableScissor() {
        // bgfx has no explicit disable; setting the scissor to the full view is
        // the idiom. Needs the view size, which the pass does not track yet.
    }

    // ---------------------------------------------------------------- geometry

    @Override
    public void setVertexBuffer(int slot, GpuBuffer buffer) {
        // TODO: bgfx_set_vertex_buffer(slot, handle, offset, count).
    }

    @Override
    public void setIndexBuffer(GpuBuffer buffer, VertexFormat.IndexType type) {
        // TODO: bgfx_set_index_buffer(handle, offset, count) with 16/32-bit width.
    }

    @Override
    public void drawIndexed(int indexCount, int instanceCount, int firstIndex, int baseVertex) {
        // TODO: bgfx_submit(view, program, depth, flags) after binding state.
    }

    @Override
    public <T> void drawMultipleIndexed(Collection<Draw<T>> draws,
                                        GpuBuffer indexBuffer,
                                        VertexFormat.IndexType indexType,
                                        Collection<String> uniforms,
                                        T uniformOwner) {
        // This is the vanilla multi-draw path, and the natural hook for Sodium:
        // it carries an explicit list of (vertexBuffer, firstIndex, indexCount),
        // which packs directly into bgfx's 32-byte indirect record.
        for (Draw<T> draw : draws) {
            drawIndexed(draw.indexCount(), 1, draw.firstIndex(), 0);
        }
    }

    @Override
    public void draw(int vertexCount, int instanceCount) {
        // TODO as drawIndexed, non-indexed.
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        // TODO: submit the bgfx view. Until the program/shader container exists,
        // there is nothing to submit.
    }

    public boolean isClosed() {
        return closed;
    }
}
