package dev.thermite;

import java.nio.ByteBuffer;

/**
 * The cloud renderer's own inputs, taken while it builds them.
 *
 * <p>{@code CloudRenderer} draws clouds without a vertex buffer: {@code rendertype_clouds.vsh}
 * computes every vertex from {@code gl_VertexID} and reads three {@code int}s per quad from
 * {@code isamplerBuffer CloudFaces} - cell x, cell z, and a packed direction/flags word - then
 * places the quad from a {@code CloudInfo} block holding the colour, the offset and the cell
 * size. So drawing clouds needs exactly those two things, and both exist on the CPU for a
 * moment: the cells are filled into a {@link ByteBuffer} by {@code buildMesh}, and the block is
 * written through {@code Std140Builder}.
 *
 * <p>SDL_GPU has no buffer textures, so the cells are uploaded as a wide {@code R32_UINT} 2D
 * texture and the shader's linear {@code texelFetch} is rewritten to a two-dimensional one at
 * compile time. See {@code CloudLayer}.
 */
public final class CloudCapture {

    /** One quad is three ints: cell x, cell z, direction and flags. */
    public static final int INTS_PER_QUAD = 3;

    /** Width of the texture the cells are packed into; the shader is rewritten to match. */
    public static final int WIDTH = 1024;

    private static volatile byte[] cells;
    private static volatile int quadCount;
    private static volatile long nanos;

    private static volatile boolean inRender;
    private static volatile float[] info;
    private static volatile int infoIndex;

    private static volatile float colourR = 1f;
    private static volatile float colourG = 1f;
    private static volatile float colourB = 1f;
    private static volatile float colourA = 1f;
    private static volatile float offsetX;
    private static volatile float offsetY;
    private static volatile float offsetZ;
    private static volatile float cellSize = 8f;

    private CloudCapture() {}

    public static void begin() {
        inRender = true;
        info = new float[10];
        infoIndex = 0;
    }

    public static void end() {
        inRender = false;
    }

    public static boolean inRender() {
        return inRender;
    }

    /** {@code CloudInfo}'s first member is a {@code vec4}; everything after it is a float. */
    public static void putVec4(float x, float y, float z, float w) {
        if (!inRender) {
            return;
        }
        colourR = x;
        colourG = y;
        colourB = z;
        colourA = w;
    }

    public static void putVec3(float x, float y, float z) {
        if (!inRender || info == null) {
            return;
        }
        if (infoIndex == 0) {
            offsetX = x;
            offsetY = y;
            offsetZ = z;
        } else if (infoIndex == 1) {
            cellSize = x;
        }
        infoIndex++;
    }

    /** Copies the cells the mesh builder filled in, so they outlive its buffer. */
    public static void cells(ByteBuffer buffer, int quads) {
        try {
            if (buffer == null || quads <= 0) {
                return;
            }
            int bytes = quads * INTS_PER_QUAD * Integer.BYTES;
            if (bytes > buffer.capacity()) {
                return;
            }
            byte[] copy = new byte[bytes];
            ByteBuffer view = buffer.duplicate();
            view.position(0);
            view.get(copy);
            cells = copy;
            quadCount = quads;
            nanos = System.nanoTime();
        } catch (Throwable ignored) {
            // The capture must never break the frame it is observing.
        }
    }

    public static boolean ready() {
        return cells != null && quadCount > 0;
    }

    public static byte[] cells() {
        return cells;
    }

    public static int quadCount() {
        return quadCount;
    }

    public static float[] info() {
        return new float[] {colourR, colourG, colourB, colourA, offsetX, offsetY, offsetZ,
                cellSize};
    }

    public static String describe() {
        if (!ready()) {
            return "no clouds captured";
        }
        return String.format("%d quads, colour=(%.2f,%.2f,%.2f,%.2f) offset=(%.1f,%.1f,%.1f) "
                        + "cell=%.1f", quadCount, colourR, colourG, colourB, colourA, offsetX,
                offsetY, offsetZ, cellSize);
    }
}
