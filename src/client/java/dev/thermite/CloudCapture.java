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
 * <p>SDL_GPU has no buffer textures, so the cells are unpacked into a vertex buffer - four
 * vertices per quad, each carrying the quad's three bytes and its corner - and the shader's
 * prologue is rewritten to read them as attributes. See {@code CloudLayer}.
 */
public final class CloudCapture {

    /**
     * One quad is three bytes: cell x, cell z, and the packed direction and flags.
     *
     * <p>Bytes, not ints - {@code CloudRenderer.encodeFace} puts three single bytes per quad,
     * and the shader reads them as three consecutive texels. The distinction is not academic:
     * uploading them as 32-bit ints makes quad {@code i}'s "cell x" out of the four bytes of
     * quads {@code i} to {@code i + 1}, and the frame shows one enormous square instead of
     * cloud cells.
     */
    public static final int BYTES_PER_QUAD = 3;

    private static final java.util.Set<Integer> REPORTED = new java.util.HashSet<>();

    private static volatile byte[] cells;
    private static volatile int quadCount;
    private static volatile long nanos;

    private static volatile boolean inRender;
    private static volatile int infoIndex;

    /**
     * The block's ten floats as std140 lays them out: CloudColor (four), then CloudOffset
     * (three), then CellSize (three). All three components of each vec3 are kept: vanilla's
     * cell is {@code (12, 4, 12)} - wider and deeper than it is tall - so a block filled from
     * one component would draw clouds eight blocks thick.
     */
    private static volatile float[] info = {1f, 1f, 1f, 1f, 0f, 0f, 0f, 12f, 12f, 12f};

    private CloudCapture() {}

    public static void begin() {
        inRender = true;
        infoIndex = 0;
    }

    public static void end() {
        inRender = false;
    }

    public static boolean inRender() {
        return inRender;
    }

    /** {@code CloudInfo}'s first member is the colour {@code vec4}. */
    public static void putVec4(float x, float y, float z, float w) {
        if (!inRender) {
            return;
        }
        float[] block = info;
        block[0] = x;
        block[1] = y;
        block[2] = z;
        block[3] = w;
    }

    /** Then the offset and the cell size, in that order; each keeps all three components. */
    public static void putVec3(float x, float y, float z) {
        if (!inRender) {
            return;
        }
        float[] block = info;
        int at = infoIndex == 0 ? 4 : infoIndex == 1 ? 7 : -1;
        if (at < 0) {
            return;
        }
        block[at] = x;
        block[at + 1] = y;
        block[at + 2] = z;
        infoIndex++;
    }

    /** Copies the cells the mesh builder filled in, so they outlive its buffer. */
    public static void cells(ByteBuffer buffer, int quads) {
        try {
            if (buffer == null || quads <= 0) {
                return;
            }
            int bytes = quads * BYTES_PER_QUAD;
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
            if (REPORTED.add(quads) && REPORTED.size() <= 4) {
                describeCells(copy, quads);
            }
        } catch (Throwable ignored) {
            // The capture must never break the frame it is observing.
        }
    }

    /**
     * What the first quads of a mesh look like, so a cloud frame that is wrong can be blamed on
     * the data or on the drawing rather than on both at once. A direction outside 0..5 is not a
     * cloud face at all - the shader indexes a 24-entry table with it - and a cell coordinate
     * outside the mesh's few dozen cells is not a cell near the camera. The bytes are signed, so
     * they are read as {@code byte} and not masked: reading them as 0..255 turns a cell at -6
     * into 507 and makes a correct mesh look like a broken one.
     */
    private static void describeCells(byte[] copy, int quads) {
        try {
            int[] directions = new int[8];
            int minX = Integer.MAX_VALUE;
            int maxX = Integer.MIN_VALUE;
            int minZ = Integer.MAX_VALUE;
            int maxZ = Integer.MIN_VALUE;
            for (int i = 0; i < quads; i++) {
                int cellX = copy[i * BYTES_PER_QUAD];
                int cellZ = copy[i * BYTES_PER_QUAD + 1];
                int flags = copy[i * BYTES_PER_QUAD + 2];
                directions[flags & 7]++;
                int x = (cellX << 1) | ((flags & 0x80) >> 7);
                int z = (cellZ << 1) | ((flags & 0x40) >> 6);
                minX = Math.min(minX, x);
                maxX = Math.max(maxX, x);
                minZ = Math.min(minZ, z);
                maxZ = Math.max(maxZ, z);
            }
            StringBuilder first = new StringBuilder();
            for (int i = 0; i < Math.min(9, copy.length); i++) {
                first.append(i > 0 ? " " : "").append(copy[i] & 0xff);
            }
            StringBuilder histogram = new StringBuilder();
            for (int i = 0; i < directions.length; i++) {
                histogram.append(i > 0 ? " " : "").append(i).append('=').append(directions[i]);
            }
            org.slf4j.LoggerFactory.getLogger("thermite").info(
                    "Thermite: cloud cells — {} quads, first bytes [{}], directions {}, cellX "
                            + "{}..{}, cellZ {}..{}", quads, first, histogram, minX, maxX, minZ,
                    maxZ);
        } catch (Throwable ignored) {
            // The capture must never break the frame it is observing.
        }
    }

    /**
     * The first few quads as vanilla's own vertex shader would place them: same three bytes,
     * same 24-entry corner table, same {@code faceVertex * CellSize + cell * CellSize +
     * CloudOffset}. This is the geometry the game's own window draws, on the CPU, so a frame
     * from here can be compared against it instead of eyeballed against nothing.
     *
     * <p>Positions are camera-relative, before the rotation - the model-view is the camera's.
     *
     * @return one line, or why there is nothing to report
     */
    public static String geometryReport() {
        byte[] data = cells;
        if (data == null || quadCount <= 0) {
            return "no cells";
        }
        float[] block = info;
        float sizeX = block[7];
        float sizeY = block[8];
        float sizeZ = block[9];
        float[] offset = {block[4], block[5], block[6]};
        StringBuilder out = new StringBuilder();
        int shown = Math.min(4, quadCount);
        for (int quad = 0; quad < shown; quad++) {
            int cellX = data[quad * BYTES_PER_QUAD];
            int cellZ = data[quad * BYTES_PER_QUAD + 1];
            int flags = data[quad * BYTES_PER_QUAD + 2];
            int direction = flags & 7;
            boolean inside = (flags & 16) == 16;
            int x = (cellX << 1) | ((flags & 0x80) >> 7);
            int z = (cellZ << 1) | ((flags & 0x40) >> 6);
            out.append(quad == 0 ? "" : "; ").append("q").append(quad)
                    .append(" cell=(").append(x).append(',').append(z).append(") dir=")
                    .append(direction).append(inside ? " inside" : "");
            for (int v = 0; v < 4; v++) {
                int corner = direction * 4 + (inside ? 3 - v : v);
                float[] c = CORNERS[corner];
                out.append(v == 0 ? " ->" : " ")
                        .append(String.format("(%.0f,%.0f,%.0f)",
                                c[0] * sizeX + x * sizeX + offset[0],
                                c[1] * sizeY + offset[1],
                                c[2] * sizeZ + z * sizeZ + offset[2]));
            }
            if (direction > 5) {
                out.append(" OUT OF RANGE");
            }
        }
        return out.toString();
    }

    /** {@code rendertype_clouds.vsh}'s {@code vertices[]}: six faces of four unit corners. */
    private static final float[][] CORNERS = {
            {1, 0, 0}, {1, 0, 1}, {0, 0, 1}, {0, 0, 0},     // bottom
            {0, 1, 0}, {0, 1, 1}, {1, 1, 1}, {1, 1, 0},     // top
            {0, 0, 0}, {0, 1, 0}, {1, 1, 0}, {1, 0, 0},     // north
            {1, 0, 1}, {1, 1, 1}, {0, 1, 1}, {0, 0, 1},     // south
            {0, 0, 1}, {0, 1, 1}, {0, 1, 0}, {0, 0, 0},     // west
            {1, 0, 0}, {1, 1, 0}, {1, 1, 1}, {1, 0, 1},     // east
    };

    public static boolean ready() {
        return cells != null && quadCount > 0;
    }

    public static byte[] cells() {
        return cells;
    }

    public static int quadCount() {
        return quadCount;
    }

    /** The block's ten floats, in std140 order; a copy, so a write cannot tear a read. */
    public static float[] info() {
        return info.clone();
    }

    /** The same ten floats, spelled out - for the progress line and the log. */
    public static String describe() {
        if (!ready()) {
            return "no clouds captured";
        }
        float[] block = info;
        return String.format("%d quads, colour=(%.2f,%.2f,%.2f,%.2f) offset=(%.1f,%.1f,%.1f) "
                        + "cell=(%.1f,%.1f,%.1f)", quadCount, block[0], block[1], block[2],
                block[3], block[4], block[5], block[6], block[7], block[8], block[9]);
    }
}
