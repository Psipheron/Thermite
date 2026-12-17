package dev.thermite.sdl;

/**
 * A GPU-resident mesh: one vertex buffer, one 16-bit index buffer, and the
 * draw metadata needed to bind and draw it in a render pass.
 *
 * <p>Construction uploads the vertex and index arrays immediately, so a
 * {@code SdlGpuMesh} instance is always ready to draw. The vertex layout is
 * fixed at the classic "position + UV" shape the renderer uses — a
 * {@code float3} position at attribute location 0 (byte offset 0) and a
 * {@code float2} UV at location 1 (byte offset 12), with a 20-byte vertex
 * pitch, per-vertex stepping, one buffer slot. Any mesh built from that
 * layout can share a pipeline; geometry with a different layout needs its
 * own pipeline and would want a more general mesh type.
 *
 * <p>Closing the mesh releases both GPU buffers. A mesh must not be closed
 * while a submitted command buffer still references it — SDL_GPU tracks
 * internal references, but the Java wrapper's handle becomes invalid, so
 * close meshes only after the frames that use them have been submitted
 * (the smoke test holds all meshes in try-with-resources around the whole
 * render loop, which satisfies this).
 */
public final class SdlGpuMesh implements AutoCloseable {

    /** Bytes per vertex in the position+UV layout: 3 floats + 2 floats. */
    public static final int VERTEX_PITCH_BYTES = 5 * Float.BYTES;

    /** Attribute location of the {@code float3} position. */
    public static final int ATTRIB_POSITION = 0;

    /** Attribute location of the {@code float2} UV. */
    public static final int ATTRIB_UV = 1;

    private final SdlGpuBuffer vertexBuffer;
    private final SdlGpuBuffer indexBuffer;
    private final int indexCount;
    private boolean closed;

    private SdlGpuMesh(SdlGpuBuffer vertexBuffer, SdlGpuBuffer indexBuffer, int indexCount) {
        this.vertexBuffer = vertexBuffer;
        this.indexBuffer = indexBuffer;
        this.indexCount = indexCount;
    }

    /**
     * Creates a mesh and uploads its geometry in one go.
     *
     * @param device  the GPU device that will own the buffers
     * @param vertices interleaved {@code (x, y, z, u, v)} floats — the array
     *                 length must be a multiple of 5
     * @param indices  16-bit indices into {@code vertices}; the length must
     *                 be a multiple of 3 (triangle list)
     * @param label    debug label prefix for the upload command buffers
     */
    public static SdlGpuMesh create(SdlGpuDevice device,
                                    float[] vertices, short[] indices,
                                    String label) throws Throwable {
        if (vertices.length % 5 != 0) {
            throw new IllegalArgumentException(
                    "vertex array length must be a multiple of 5 (x,y,z,u,v); got "
                    + vertices.length);
        }
        if (indices.length % 3 != 0) {
            throw new IllegalArgumentException(
                    "index array length must be a multiple of 3 (triangle list); got "
                    + indices.length);
        }
        int vertexBytes = vertices.length * Float.BYTES;
        int indexBytes = indices.length * Short.BYTES;

        SdlGpuBuffer vb = device.createBuffer(SdlNative.SDL_GPU_BUFFERUSAGE_VERTEX, vertexBytes);
        SdlGpuBuffer ib;
        try {
            ib = device.createBuffer(SdlNative.SDL_GPU_BUFFERUSAGE_INDEX, indexBytes);
        } catch (Throwable t) {
            // Don't leak the vertex buffer if the index buffer allocation fails.
            vb.close();
            throw t;
        }

        try {
            SdlGpuUpload.floats(device, vb, vertices, label + "-vertices");
            SdlGpuUpload.shorts(device, ib, indices, label + "-indices");
        } catch (Throwable t) {
            ib.close();
            vb.close();
            throw t;
        }
        return new SdlGpuMesh(vb, ib, indices.length);
    }

    /**
     * Vertex-input description matching this mesh's layout, for building a
     * compatible {@link SdlGpuGraphicsPipeline}. Each call allocates fresh
     * records; cache the result if you build many pipelines.
     */
    public static SdlGpuGraphicsPipeline.VertexInputDescription vertexInputDescription() {
        return new SdlGpuGraphicsPipeline.VertexInputDescription(
                new SdlGpuGraphicsPipeline.VertexBufferDescription[] {
                        new SdlGpuGraphicsPipeline.VertexBufferDescription(
                                /* slot= */ 0,
                                /* pitch= */ VERTEX_PITCH_BYTES,
                                /* inputRate= */ SdlNative.SDL_GPU_VERTEXINPUTRATE_VERTEX,
                                /* instanceStepRate= */ 0),
                },
                new SdlGpuGraphicsPipeline.VertexAttribute[] {
                        new SdlGpuGraphicsPipeline.VertexAttribute(
                                /* location= */ ATTRIB_POSITION,
                                /* bufferSlot= */ 0,
                                /* format= */ SdlNative.SDL_GPU_VERTEXELEMENTFORMAT_FLOAT3,
                                /* offset= */ 0),
                        new SdlGpuGraphicsPipeline.VertexAttribute(
                                /* location= */ ATTRIB_UV,
                                /* bufferSlot= */ 0,
                                /* format= */ SdlNative.SDL_GPU_VERTEXELEMENTFORMAT_FLOAT2,
                                /* offset= */ 3 * Float.BYTES),
                });
    }

    public SdlGpuBuffer vertexBuffer() {
        return vertexBuffer;
    }

    public SdlGpuBuffer indexBuffer() {
        return indexBuffer;
    }

    /** Number of indices in the mesh — this is the count to pass to draw. */
    public int indexCount() {
        return indexCount;
    }

    /** Triangle count, i.e. {@code indexCount / 3}. */
    public int triangleCount() {
        return indexCount / 3;
    }

    /**
     * Binds this mesh's vertex buffer at slot 0 and its index buffer, ready
     * for a {@link #draw(SdlGpuRenderPass)}. Call after binding the
     * graphics pipeline.
     */
    public void bind(SdlGpuRenderPass pass) throws Throwable {
        pass.bindVertexBuffers(0, vertexBuffer);
        pass.bindIndexBuffer(indexBuffer, 0, SdlNative.SDL_GPU_INDEXELEMENTSIZE_16BIT);
    }

    /**
     * Issues the indexed draw for the whole mesh. Requires a preceding
     * {@link #bind(SdlGpuRenderPass)} and a bound pipeline.
     */
    public void draw(SdlGpuRenderPass pass) throws Throwable {
        pass.drawIndexedPrimitives(indexCount, 1, 0, 0, 0);
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            indexBuffer.close();
        } finally {
            vertexBuffer.close();
        }
    }
}
