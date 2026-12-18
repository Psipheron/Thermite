package dev.thermite.sdl;

/**
 * Turns Minecraft's quad meshes into triangle-list indices.
 *
 * <p>Vanilla compiles chunk sections in {@code QUADS} mode, four vertices per face,
 * and leaves {@code MeshData.indexBuffer} null for the opaque layers — the index
 * buffer is generated when the mesh is uploaded. SDL_GPU has no quad primitive, so
 * a backend has to do the same expansion.
 *
 * <p>The winding matters: with back-face culling on (the pipeline default), a quad
 * split the wrong way disappears instead of shading wrong, which is the kind of
 * failure a pixel check catches immediately and a vertex count does not.
 */
public final class SdlGpuQuadIndex {

    private SdlGpuQuadIndex() {}

    /**
     * Expands {@code vertexCount} vertices, taken four at a time, into triangle-list
     * indices: {@code 0,1,2, 0,2,3} per quad.
     *
     * @param vertexCount number of vertices; must be a multiple of four
     * @return six indices per quad
     * @throws IllegalArgumentException if {@code vertexCount} is not a multiple of
     *                                  four, or exceeds 65536 vertices (16-bit indices)
     */
    public static short[] expand(int vertexCount) {
        if (vertexCount <= 0 || vertexCount % 4 != 0) {
            throw new IllegalArgumentException(
                    "quad expansion needs a positive multiple of 4 vertices, got " + vertexCount);
        }
        if (vertexCount > 0xFFFF) {
            throw new IllegalArgumentException(
                    vertexCount + " vertices exceed 16-bit indices; Minecraft's sections stay "
                            + "well below this, so the renderer should not see it");
        }
        short[] indices = new short[vertexCount / 4 * 6];
        int out = 0;
        for (int v = 0; v < vertexCount; v += 4) {
            indices[out++] = (short) v;
            indices[out++] = (short) (v + 1);
            indices[out++] = (short) (v + 2);
            indices[out++] = (short) v;
            indices[out++] = (short) (v + 2);
            indices[out++] = (short) (v + 3);
        }
        return indices;
    }
}
