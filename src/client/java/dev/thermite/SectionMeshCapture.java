package dev.thermite;

import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexFormat;

import dev.thermite.sdl.SdlGpuVertexFormat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reads the geometry Minecraft compiled for a chunk section, once, and checks the
 * vertex-format bridge against it.
 *
 * <p>Everything before this point drew data this repository wrote. This takes a real
 * {@code MeshData} — the bytes the game's section compiler produced — and asks
 * {@link MinecraftVertexFormats} to describe it, which is the only way to know the
 * bridge's element types, offsets and pitch match the game rather than a
 * reconstruction of it.
 *
 * <p>It reports, and does not throw: the mixin runs on a worker thread inside the
 * game's chunk pipeline, where an exception would take the client down.
 */
public final class SectionMeshCapture {

    private static final AtomicBoolean DONE = new AtomicBoolean();

    /**
     * A section's mesh, copied out of the game's buffer so a later test can draw it.
     *
     * @param originX/Y/Z the section's origin in world block coordinates, which is
     *                    what {@code ChunkSection.ChunkPosition} takes
     */
    public record Captured(byte[] vertices, int vertexCount, int indexCount,
                           String mode, String indexType, SdlGpuVertexFormat.Layout layout,
                           String formatName, int originX, int originY, int originZ) {

        public String origin() {
            return "(" + originX + "," + originY + "," + originZ + ")";
        }
    }

    /** How many sections the single-section test keeps to choose from. */
    private static final int MAX_CAPTURED = 40;

    /**
     * Keeps every section's mesh, keyed by origin and layer, so a whole-view draw
     * can look up the geometry for each section the game culls in.
     *
     * <p>Bounded by bytes rather than by count: a section mesh is tens of kilobytes
     * and a render distance of 8 can hold well over a thousand of them, so a count
     * cap either wastes memory on a small world or silently drops sections in a big
     * one. The oldest entries go first, and sections rebuild often enough that
     * evicting one only costs a redraw — but a render distance of 28 chunks holds
     * hundreds of megabytes of meshes across three layers, and at 96 MiB a moving
     * camera pushed sections out faster than they were rebuilt, which showed up as
     * holes in the world ("209 sections with no mesh" in a progress line).
     */
    private static final long MESH_BUDGET_BYTES = budget();

    /** How many meshes eviction has dropped, so the cost of the bound is visible. */
    private static long evictions;

    /**
     * Bumped every time a mesh is stored, i.e. every time the game rebuilt a section.
     *
     * <p>This is the difference between "the camera moved and a different set of sections is
     * visible" - which the geometry rebuild is allowed to lag behind, because repacking two
     * million vertices per frame is what it exists to avoid - and "a block was placed, so a
     * section's mesh is different". The second has to be drawn at once: the player is looking at
     * the block they just put down, and the server already believes it is there.
     */
    private static long generation;

    /** How many times a section mesh has been stored since the process started. */
    public static long generation() {
        synchronized (MESHES) {
            return generation;
        }
    }

    /**
     * How much of the heap the mesh copies may take: a quarter of it, at most 256 MiB and at
     * least 64 MiB, or {@code -Dthermite.sectionMeshCacheMiB}.
     *
     * <p>A fixed budget was wrong in both directions: at 96 MiB it evicted sections in a large
     * view, and at 512 MiB it left no room for the frame that reads it — a 7-million-vertex frame
     * is another 224 MB of packed vertices, and the client died of {@code OutOfMemoryError} after
     * twenty minutes. The ceiling is now a quarter of the heap but no more than a quarter of the
     * 1 GiB a client is usually given, because a render distance of 28 chunks saturates 512 MiB
     * of mesh copies and turns a cache into a resident set: 6,019 meshes and 512 MiB measured, in
     * a 2 GiB heap, for a frame that is already four times the size it needs to be.
     */
    private static long budget() {
        long configured = Long.getLong("thermite.sectionMeshCacheMiB", -1L);
        if (configured > 0) {
            return configured * 1024 * 1024;
        }
        long quarter = Runtime.getRuntime().maxMemory() / 8;
        return Math.min(256L * 1024 * 1024, Math.max(64L * 1024 * 1024, quarter));
    }

    private record Key(int x, int y, int z, String layer) {}

    private static final java.util.List<Captured> CAPTURED =
            java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    private static final java.util.LinkedHashMap<Key, Captured> MESHES =
            new java.util.LinkedHashMap<>(1024, 0.75f, true);
    private static long meshBytes;

    /** Every section captured so far, oldest first. */
    public static java.util.List<Captured> captured() {
        synchronized (CAPTURED) {
            return java.util.List.copyOf(CAPTURED);
        }
    }

    /** The mesh the game uploaded for this section and layer, or null. */
    public static Captured mesh(int x, int y, int z, String layer) {
        synchronized (MESHES) {
            return MESHES.get(new Key(x, y, z, layer));
        }
    }

    /**
     * Writes the mesh with its section origin added to every vertex position into
     * {@code destination} at {@code offset}, and returns the bytes written.
     *
     * <p>{@code terrain.vsh} adds {@code (ChunkPosition - CameraBlockPos) +
     * CameraOffset} per draw, which needs a uniform push per section — and SDL_GPU
     * applies only four pushes per slot in a pass. Baking the origin in leaves the
     * camera offset as one value for the whole frame: a single push for every
     * section in the view.
     *
     * <p>Baking straight into the caller's buffer rather than returning a copy is
     * what keeps a big frame from needing the geometry twice: a 7-million-vertex
     * view is 224 MB, and a per-mesh copy on top of the packed result was enough to
     * exhaust the client's heap ("OutOfMemoryError: Java heap space" after twenty
     * minutes of flying, with the mesh store also holding half a gigabyte).
     */
    public static int bakedInto(Captured captured, byte[] destination, int offset) {
        long started = System.nanoTime();
        try {
            return bake(captured, destination, offset);
        } finally {
            bakedNanos += System.nanoTime() - started;
        }
    }

    /**
     * Nanoseconds spent baking since the last caller asked, and zero it.
     *
     * <p>Every visible section's vertices go through a copy and three float adds each, every
     * frame. That is the frame's largest single Java-side cost at render distance 12 and it is
     * the one the progress line has to be able to name.
     */
    public static long takeBakedNanos() {
        long nanos = bakedNanos;
        bakedNanos = 0;
        return nanos;
    }

    private static long bakedNanos;

    private static int bake(Captured captured, byte[] destination, int offset) {
        byte[] source = captured.vertices();
        System.arraycopy(source, 0, destination, offset, source.length);
        int positionOffset = captured.layout().offsets().get(0);
        int stride = captured.layout().pitch() / Float.BYTES;
        java.nio.FloatBuffer floats = ByteBuffer.wrap(destination, offset, source.length)
                .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        for (int v = 0; v < captured.vertexCount(); v++) {
            int base = v * stride + positionOffset / Float.BYTES;
            floats.put(base, floats.get(base) + captured.originX());
            floats.put(base + 1, floats.get(base + 1) + captured.originY());
            floats.put(base + 2, floats.get(base + 2) + captured.originZ());
        }
        return source.length;
    }

    /** How many sections' meshes are held, and how many bytes they take. */
    public static int held() {
        synchronized (MESHES) {
            return MESHES.size();
        }
    }

    public static long heldBytes() {
        synchronized (MESHES) {
            return meshBytes;
        }
    }

    /** How many meshes the bound has evicted since the process started, and the bound itself. */
    public static String describeBound() {
        synchronized (MESHES) {
            return evictions + " evicted, " + (MESH_BUDGET_BYTES / (1024 * 1024)) + " MiB bound";
        }
    }

    private static void store(int x, int y, int z, String layer, Captured captured) {
        synchronized (MESHES) {
            Key key = new Key(x, y, z, layer);
            Captured previous = MESHES.put(key, captured);
            generation++;
            if (previous != null) {
                meshBytes -= previous.vertices().length;
            }
            meshBytes += captured.vertices().length;
            var iterator = MESHES.entrySet().iterator();
            while (meshBytes > MESH_BUDGET_BYTES && iterator.hasNext()) {
                var entry = iterator.next();
                meshBytes -= entry.getValue().vertices().length;
                iterator.remove();
                evictions++;
            }
        }
    }

    private SectionMeshCapture() {}

    /**
     * Called once per compiled mesh; the first SOLID one is the sample. Vanilla
     * builds sections in {@code QUADS} mode and leaves {@code MeshData.indexBuffer}
     * null for the opaque layers — indices are generated at upload time — so the
     * capture reports both cases rather than requiring one.
     *
     * <p>Every layer is stored, keyed by layer as well as origin: {@code SOLID} is
     * the terrain, {@code CUTOUT} is the plants and leaves that alpha-test against
     * the atlas, and {@code TRANSLUCENT} is water and glass. A renderer that only
     * read {@code SOLID} drew a world with no grass in it.
     */
    public static void inspect(net.minecraft.core.BlockPos origin, String layer, MeshData mesh) {
        if (mesh == null || origin == null) {
            return;
        }
        boolean solid = layer.equals("SOLID");
        boolean firstReport = solid && DONE.compareAndSet(false, true);
        try {
            VertexFormat format = mesh.drawState().format();
            SdlGpuVertexFormat.Layout layout = MinecraftVertexFormats.layout(format);
            byte[] bytes = new byte[mesh.vertexBuffer().remaining()];
            mesh.vertexBuffer().duplicate().get(bytes);
            Captured captured = new Captured(bytes, mesh.drawState().vertexCount(),
                    mesh.drawState().indexCount(), String.valueOf(mesh.drawState().mode()),
                    String.valueOf(mesh.drawState().indexType()), layout,
                    String.valueOf(format), origin.getX(), origin.getY(), origin.getZ());
            store(origin.getX(), origin.getY(), origin.getZ(), layer, captured);
            // The small list is for choosing a sample; it wants distinct positions so
            // one rebuilt section cannot fill it. The store above always keeps the
            // newest mesh for every position. Only SOLID goes in it: the tests that
            // pick a sample project the mesh's own vertices, and a CUTOUT mesh has
            // no solid volume to check against.
            if (solid) synchronized (CAPTURED) {
                if (CAPTURED.size() < MAX_CAPTURED && !CAPTURED.contains(captured)) {
                    boolean seen = false;
                    for (Captured known : CAPTURED) {
                        if (known.originX() == origin.getX() && known.originY() == origin.getY()
                                && known.originZ() == origin.getZ()) {
                            seen = true;
                            break;
                        }
                    }
                    if (!seen) {
                        CAPTURED.add(captured);
                    }
                }
            }
            if (!firstReport) {
                return;
            }
            System.out.println("[Section] layer=" + layer + " origin=" + origin
                    + " format=" + layout.describe()
                    + " vertexBytes=" + mesh.vertexBuffer().remaining()
                    + " indexBytes=" + (mesh.indexBuffer() == null ? "none"
                            : mesh.indexBuffer().remaining())
                    + " vertices=" + mesh.drawState().vertexCount()
                    + " indices=" + mesh.drawState().indexCount()
                    + " mode=" + mesh.drawState().mode()
                    + " indexType=" + mesh.drawState().indexType()
                    + " pipelineFormat=" + format);
            System.out.println("[Section] vertex size " + format.getVertexSize()
                    + " vs bridge pitch " + layout.pitch()
                    + ", mesh holds " + (mesh.vertexBuffer().remaining()
                            / Math.max(1, format.getVertexSize())) + " vertices");

            // Decode the first two vertices through the bridge's own offsets, so a
            // wrong offset shows up as an implausible number rather than as silence.
            ByteBuffer vertices = mesh.vertexBuffer().duplicate().order(ByteOrder.LITTLE_ENDIAN);
            for (int v = 0; v < Math.min(2, mesh.vertexBuffer().remaining()
                    / Math.max(1, format.getVertexSize())); v++) {
                StringBuilder out = new StringBuilder("[Section] vertex " + v + ":");
                for (int e = 0; e < layout.elements().size(); e++) {
                    SdlGpuVertexFormat.Element element = layout.elements().get(e);
                    int base = v * layout.pitch() + layout.offsets().get(e);
                    out.append(' ').append(element.attribute()).append('=');
                    switch (element.type()) {
                        case FLOAT -> {
                            for (int c = 0; c < element.count(); c++) {
                                if (c > 0) out.append(',');
                                out.append(String.format("%.3f",
                                        vertices.getFloat(base + c * Float.BYTES)));
                            }
                        }
                        case UBYTE -> {
                            for (int c = 0; c < element.count(); c++) {
                                out.append(c > 0 ? "," : "")
                                        .append(vertices.get(base + c) & 0xFF);
                            }
                        }
                        case BYTE -> {
                            for (int c = 0; c < element.count(); c++) {
                                out.append(c > 0 ? "," : "").append(vertices.get(base + c));
                            }
                        }
                        case SHORT, USHORT -> {
                            for (int c = 0; c < element.count(); c++) {
                                out.append(c > 0 ? "," : "")
                                        .append(vertices.getShort(base + c * Short.BYTES));
                            }
                        }
                        case INT, UINT -> {
                            for (int c = 0; c < element.count(); c++) {
                                out.append(c > 0 ? "," : "")
                                        .append(vertices.getInt(base + c * Integer.BYTES));
                            }
                        }
                    }
                }
                System.out.println(out);
            }
        } catch (Throwable t) {
            System.out.println("[Section] capture failed: " + t);
        }
    }
}
