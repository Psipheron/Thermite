package dev.thermite;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexConsumer;

import dev.thermite.sdl.SdlGpuVertexFormat;

import net.minecraft.client.particle.SingleQuadParticle;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Copies the particles the game is about to draw, from the path they actually take.
 *
 * <p>Particles are not drawn through {@code RenderType.draw}: {@code ParticleEngine.extract}
 * fills a {@code QuadParticleRenderState} with a {@code float[]} and an {@code int[]} per
 * particle, and {@code ParticleFeatureRenderer} writes those into a ring buffer and draws
 * them through a {@code RenderPass}. There is no {@code MeshData} to copy and no render type
 * to match, which is why a capture hooked on the render-type funnel saw nothing at all.
 *
 * <p>What that state does have is {@code renderRotatedQuad}: given one particle's twelve
 * floats and its packed light and colour, it writes four vertices to a
 * {@code VertexConsumer}. This hands it a consumer that writes the particle layout, so the
 * quads are the game's own — the maths is called, not reimplemented.
 */
public final class ParticleCapture {

    /** Block format without Normal, which is what the particle shader samples. */
    static final SdlGpuVertexFormat.Layout LAYOUT = SdlGpuVertexFormat.Layout.of(
            new SdlGpuVertexFormat.Element("Position", SdlGpuVertexFormat.BufferType.FLOAT, 3),
            new SdlGpuVertexFormat.Element("UV0", SdlGpuVertexFormat.BufferType.FLOAT, 2),
            new SdlGpuVertexFormat.Element("Color", SdlGpuVertexFormat.BufferType.UBYTE, 4),
            new SdlGpuVertexFormat.Element("UV2", SdlGpuVertexFormat.BufferType.SHORT, 2));

    private ParticleCapture() {}

    /** One layer's particles, as the vertices the game would have drawn. */
    public record Layer(byte[] vertices, int vertexCount) {}

    /** What the harvest does with each layer it is handed. */
    public interface Sink {
        /** Returns where to write {@code particles} quads, or null to skip the layer. */
        QuadSink begin(SingleQuadParticle.Layer layer, int particles);

        void end(SingleQuadParticle.Layer layer, QuadSink sink, int particles) throws Throwable;
    }

    /**
     * Writes vertices, one after another, in {@link #LAYOUT}.
     *
     * <p>{@code renderRotatedQuad} calls {@code addVertex}, {@code setUv}, {@code setColor}
     * and {@code setLight} per vertex, in that order, so the cursor can advance on
     * {@code addVertex}. The two methods it never calls throw rather than writing zeros: a
     * future caller that needs them should say so, not draw a quad from stale state.
     */
    public static final class QuadSink implements VertexConsumer {

        private final Arena arena = Arena.ofConfined();
        private final MemorySegment data;
        private final int pitch;
        private int cursor;

        public QuadSink(int particles) {
            this.pitch = LAYOUT.pitch();
            this.data = arena.allocate((long) particles * 4 * pitch);
        }

        /** The vertices written so far, copied out of the confined arena. */
        public byte[] copy(int particles) {
            byte[] out = new byte[particles * 4 * pitch];
            for (int i = 0; i < out.length; i++) {
                out[i] = data.get(ValueLayout.JAVA_BYTE, i);
            }
            return out;
        }

        public void release() {
            arena.close();
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            data.set(ValueLayout.JAVA_FLOAT, cursor, x);
            data.set(ValueLayout.JAVA_FLOAT, cursor + 4L, y);
            data.set(ValueLayout.JAVA_FLOAT, cursor + 8L, z);
            cursor += pitch;
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            data.set(ValueLayout.JAVA_FLOAT, cursor - pitch + 12L, u);
            data.set(ValueLayout.JAVA_FLOAT, cursor - pitch + 16L, v);
            return this;
        }

        @Override
        public VertexConsumer setColor(int red, int green, int blue, int alpha) {
            long at = cursor - pitch + 20L;
            data.set(ValueLayout.JAVA_BYTE, at, (byte) red);
            data.set(ValueLayout.JAVA_BYTE, at + 1, (byte) green);
            data.set(ValueLayout.JAVA_BYTE, at + 2, (byte) blue);
            data.set(ValueLayout.JAVA_BYTE, at + 3, (byte) alpha);
            return this;
        }

        @Override
        public VertexConsumer setColor(int packed) {
            return setColor((packed >> 16) & 0xFF, (packed >> 8) & 0xFF, packed & 0xFF,
                    (packed >> 24) & 0xFF);
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            data.set(ValueLayout.JAVA_SHORT, cursor - pitch + 24L, (short) u);
            data.set(ValueLayout.JAVA_SHORT, cursor - pitch + 26L, (short) v);
            return this;
        }

        @Override
        public VertexConsumer setLight(int packedLight) {
            // Vanilla's own split: block light in the low half, sky light in the high half.
            return setUv2(packedLight & 0xFFFF, packedLight >> 16 & 0xFFFF);
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            throw new UnsupportedOperationException("particle quads have no overlay");
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            return this;
        }

        @Override
        public VertexConsumer setLineWidth(float width) {
            throw new UnsupportedOperationException("particle quads have no line width");
        }
    }

    /**
     * The camera's rotation at the moment the quads were built, as a 4x4 matrix.
     *
     * <p>Not the pass's model-view: during the particle pass that is the pass's own identity,
     * which says nothing about where the camera was pointing. The captured quads are written
     * in the camera frame of the moment they were built, so the draw has to undo exactly that
     * rotation and apply the current one - otherwise the particles behave as if they were
     * painted on the window and rotate twice as far as the world.
     */
    static float[] harvestRotation() {
        float[] matrix = new float[16];
        try {
            var camera = net.minecraft.client.Minecraft.getInstance().gameRenderer
                    .getMainCamera();
            var rotation = camera.rotation();
            var m = new org.joml.Matrix4f().rotation(rotation);
            m.get(matrix);
            // The camera's position rides in the translation slot: the rotation is what a
            // billboard needs, and the position is what says whether two layers were harvested
            // from the same place. Flames and block-break dust are both captured by this hook and
            // behave differently, so the difference has to be measured per layer.
            var at = camera.position();
            matrix[12] = (float) at.x;
            matrix[13] = (float) at.y;
            matrix[14] = (float) at.z;
        } catch (Throwable t) {
            return null;
        }
        return matrix;
    }
}
