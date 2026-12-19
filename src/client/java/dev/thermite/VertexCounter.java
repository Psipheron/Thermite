package dev.thermite;

/**
 * A vertex count read from a buffer that does not publish one.
 *
 * <p>{@code BufferBuilder} keeps its vertex count in a private field and only hands
 * the geometry over through {@link com.mojang.blaze3d.vertex.BufferBuilder#build()},
 * which consumes the builder. A probe that wants the count before the caller builds
 * the mesh — {@link GuiCensus} does, at the head of {@code GuiRenderer.recordMesh} —
 * therefore cannot call {@code build()} itself: the second call returns
 * {@code null} and the mesh never reaches the frame.
 *
 * <p>{@link dev.thermite.mixin.BufferBuilderMixin} implements this, so a builder can
 * be cast to it. The interface is the mod's, not Minecraft's, so nothing else in the
 * game changes.
 */
public interface VertexCounter {

    /** Vertices written into this builder so far. */
    int vertexCount();
}
