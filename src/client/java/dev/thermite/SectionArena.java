package dev.thermite;

import dev.thermite.sdl.SdlGpuBuffer;
import dev.thermite.sdl.SdlGpuDevice;
import dev.thermite.sdl.SdlGpuFrameUploads;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import static dev.thermite.sdl.SdlNative.SDL_GPU_BUFFERUSAGE_INDIRECT;
import static dev.thermite.sdl.SdlNative.SDL_GPU_BUFFERUSAGE_VERTEX;
import static dev.thermite.sdl.SdlNative.SIZEOF_GPU_INDEXED_INDIRECT_DRAW_COMMAND;

/**
 * Every visible section's vertices in one GPU buffer, drawn with one indirect call per layer.
 *
 * <p>This replaces the per-section vertex buffer. That cache was correct and cheap to fill - a
 * section's mesh is uploaded once and reused - but it made every frame pay one
 * {@code SDL_BindGPUVertexBuffers} and one {@code SDL_DrawGPUIndexedPrimitives} per visible
 * section: 600-800 of each at 12 chunks, measured at 0.33-0.70 ms a frame, 0.85 us per section,
 * and the largest single item left in this renderer's own frame time. Neither the driver call
 * nor the FFM crossing around it was the whole of it; there were simply hundreds of them.
 *
 * <p>One buffer, one shared quad index buffer, and a list of
 * {@code SDL_GPUIndexedIndirectDrawCommand} per layer makes it two binds and one call per layer.
 * Each section shares the index pattern from index 0 and differs only in
 * {@code vertex_offset}, which is what the indirect command carries - so the index buffer is not
 * per section either, and {@code first_index} is zero for all of them.
 *
 * <p>Allocation is by epoch: a new or rebuilt section is appended at the end of the buffer and
 * remembered against the mesh; when the accumulated waste fills the buffer, the epoch is bumped,
 * the map is cleared and the sections the frame needs are appended again. A section that stays
 * in view is uploaded once, not once per rebuild - the same property the per-section cache had,
 * without the per-section bind.
 */
final class SectionArena implements AutoCloseable {

    /** Size of one {@code SDL_GPUIndexedIndirectDrawCommand}. */
    static final int COMMAND_BYTES = (int) SIZEOF_GPU_INDEXED_INDIRECT_DRAW_COMMAND;

    /**
     * How much of the GPU the section geometry may take.
     *
     * <p>A 12-chunk view is 40-60 MB at the terrain pitch; a 28-chunk one is about 300 MB. The
     * bound is the same 512 MB the per-section cache used, and it is now a single allocation
     * that grows by doubling rather than 3,000 small ones.
     */
    private static final long BUDGET_BYTES = 512L * 1024 * 1024;

    /** Where one section's vertices live: byte offset, and the base vertex the draws use. */
    private record Region(int byteOffset, int vertexBase, int bytes) {}

    private final SdlGpuDevice device;
    private final Map<SectionMeshCapture.Captured, Region> regions = new IdentityHashMap<>();
    private final List<SdlGpuBuffer> retiring = new ArrayList<>();

    private SdlGpuBuffer vertices;
    private int capacity;
    private int used;
    /** Set when a section's pitch differs from the buffer's, so the frame's bases are not valid. */
    private int pitch = -1;

    private SdlGpuBuffer indirect;
    private int indirectCapacity;

    /**
     * Holes left by sections that left the view, as {offset, bytes}.
     *
     * <p>Without this the buffer is a bump allocator: every section that arrives takes new space
     * and the space of every section that leaves is never reused, so the arena fills, resets and
     * re-uploads everything the frame can see - measured at 56 epochs and one 27 ms frame in a run
     * that was otherwise 2-3 ms. A section that leaves the view frees its region and the next one
     * that arrives takes it.
     */
    private final java.util.List<int[]> free = new java.util.ArrayList<>();

    /** A bake scratch, grown to the largest section and reused. */
    private byte[] bake = new byte[0];

    private int uploads;
    private int resets;
    private long hits;
    private long misses;
    private long uploadedBytes;
    private boolean droppedLogged;

    SectionArena(SdlGpuDevice device) {
        this.device = device;
    }

    /** The buffer every layer's draws read from. */
    SdlGpuBuffer vertexBuffer() {
        return vertices;
    }

    /** The buffer holding the frame's indirect commands, one per drawn section. */
    SdlGpuBuffer indirectBuffer() {
        return indirect;
    }

    /**
     * Gives every drawn mesh a region, uploading the ones this arena does not already hold, and
     * rewrites the indirect command list to match.
     *
     * <p>The uploads are queued into {@code frame}, which is flushed before the frame's command
     * buffer is submitted - so a section that arrived this frame is uploaded and drawn in that
     * same frame, one submission, no mid-pass buffer creation.
     *
     * @return how many of {@code drawn} could be given a region; the rest do not fit and are not
     *         drawn. Everything is drawn unless the visible set exceeds {@link #BUDGET_BYTES}.
     */
    int upload(List<SectionMeshCapture.Captured> drawn, SdlGpuFrameUploads frame) throws Throwable {
        if (drawn.isEmpty()) {
            return 0;
        }
        if (pitch < 0) {
            pitch = drawn.get(0).layout().pitch();
        }
        sweep(drawn);
        long needed = 0;
        for (SectionMeshCapture.Captured mesh : drawn) {
            if (!regions.containsKey(mesh)) {
                needed += aligned(mesh.vertices().length);
            }
        }
        if (used + needed > capacity) {
            if (needed > capacity / 2) {
                // The whole visible set does not fit in what we have, so growing is the only
                // answer: a reset would just fill up again immediately.
                if (!grow(used + needed)) {
                    return appendWhatFits(drawn, frame);
                }
            } else {
                // There is room for the frame's sections in the buffer, just not after the dead
                // space the epoch has accumulated: start over and refill.
                reset();
            }
        } else if (capacity == 0) {
            grow(needed);
        }

        int placed = 0;
        int[] bases = new int[drawn.size()];
        java.util.Arrays.fill(bases, -1);
        int index = 0;
        for (SectionMeshCapture.Captured mesh : drawn) {
            int base = region(mesh, frame);
            if (base < 0) {
                break;   // out of room even after growing: draw what fits
            }
            bases[index++] = base;
            placed++;
        }
        writeCommands(drawn, bases, placed, frame);
        return placed;
    }

    /**
     * Frees the regions of sections this frame does not draw.
     *
     * <p>Keyed by the captured mesh, like the map itself: the game hands over a new object when it
     * rebuilds a section, so a rebuilt section's old region is freed here and its new one is
     * appended - which is also why a rebuilt section is uploaded rather than silently reused.
     */
    private void sweep(java.util.List<SectionMeshCapture.Captured> drawn) {
        if (regions.isEmpty()) {
            return;
        }
        java.util.Set<SectionMeshCapture.Captured> live =
                java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        live.addAll(drawn);
        var iterator = regions.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (!live.contains(entry.getKey())) {
                free.add(new int[] {entry.getValue().byteOffset(), entry.getValue().bytes()});
                iterator.remove();
            }
        }
        if (free.size() > 1) {
            free.sort((a, b) -> Integer.compare(a[0], b[0]));
        }
    }

    /** The base vertex for one mesh, taking a free hole or appending, if it is not there yet. */
    private int region(SectionMeshCapture.Captured mesh, SdlGpuFrameUploads frame) {
        Region existing = regions.get(mesh);
        if (existing != null) {
            hits++;
            return existing.vertexBase();
        }
        misses++;
        int bytes = mesh.vertices().length;
        if (mesh.layout().pitch() != pitch) {
            if (!droppedLogged) {
                droppedLogged = true;
                org.slf4j.LoggerFactory.getLogger("thermite").warn(
                        "Thermite: section arena - a section's vertex pitch {} differs from the "
                                + "arena's {}, so it cannot share the buffer and is not drawn",
                        mesh.layout().pitch(), pitch);
            }
            return -1;
        }
        int offset = takeFree(bytes);
        if (offset < 0) {
            offset = (used + pitch - 1) / pitch * pitch;
            if (offset + bytes > capacity) {
                return -1;
            }
            used = offset + bytes;
        }
        if (bake.length < bytes) {
            bake = new byte[Math.max(bytes, bake.length * 2)];
        }
        int baked = SectionMeshCapture.bakedInto(mesh, bake, 0);
        if (baked != bytes) {
            throw new IllegalStateException("section baked " + baked + " of " + bytes + " bytes");
        }
        frame.buffer(vertices, offset, bake, 0, bytes, "section vertices");
        int base = offset / pitch;
        regions.put(mesh, new Region(offset, base, bytes));
        uploads++;
        uploadedBytes += bytes;
        return base;
    }

    /** The frame's indirect commands: one per placed section, in draw order. */
    private void writeCommands(List<SectionMeshCapture.Captured> drawn, int[] bases, int placed,
                               SdlGpuFrameUploads frame) throws Throwable {
        int bytes = placed * COMMAND_BYTES;
        if (indirect == null || indirectCapacity < bytes) {
            int grown = Math.max(1 << 16, Integer.highestOneBit(Math.max(1, bytes)) * 2);
            SdlGpuBuffer fresh = device.createBuffer(SDL_GPU_BUFFERUSAGE_INDIRECT, grown);
            if (indirect != null) {
                retiring.add(indirect);
            }
            indirect = fresh;
            indirectCapacity = grown;
        }
        if (commands.length < bytes) {
            commands = new byte[Math.max(bytes, commands.length * 2)];
        }
        for (int i = 0; i < placed; i++) {
            SectionMeshCapture.Captured mesh = drawn.get(i);
            int at = i * COMMAND_BYTES;
            int indices = mesh.vertexCount() / 4 * 6;
            putInt(commands, at, indices);          // num_indices
            putInt(commands, at + 4, 1);            // num_instances
            putInt(commands, at + 8, 0);            // first_index: the shared quad pattern
            putInt(commands, at + 12, bases[i]);    // vertex_offset, in vertices
            putInt(commands, at + 16, 0);           // first_instance
        }
        frame.buffer(indirect, 0, commands, 0, bytes, "section draws");
    }

    private byte[] commands = new byte[0];

    private static void putInt(byte[] into, int at, int value) {
        into[at] = (byte) value;
        into[at + 1] = (byte) (value >>> 8);
        into[at + 2] = (byte) (value >>> 16);
        into[at + 3] = (byte) (value >>> 24);
    }

    /** A hole big enough for {@code bytes}, at a vertex-aligned offset, or -1. */
    private int takeFree(int bytes) {
        int wanted = aligned(bytes);
        for (int i = 0; i < free.size(); i++) {
            int[] hole = free.get(i);
            if (hole[1] >= wanted) {
                int offset = hole[0];
                int left = hole[1] - wanted;
                if (left >= pitch) {
                    free.set(i, new int[] {offset + wanted, left});
                } else {
                    free.remove(i);
                }
                return offset;
            }
        }
        return -1;
    }

    private int aligned(int bytes) {
        return (bytes + pitch - 1) / pitch * pitch;
    }

    /**
     * Grows the buffer, or reports that the bound will not allow it.
     *
     * <p>Growing retires the old buffer rather than closing it: copies queued this frame may
     * still refer to it, and nothing referring to it has been submitted yet.
     */
    private boolean grow(long needed) throws Throwable {
        long target = Math.max(needed, Math.max(capacity * 2L, 1L << 20));
        if (target > BUDGET_BYTES) {
            target = BUDGET_BYTES;
        }
        if (target < needed || target <= capacity) {
            return false;
        }
        SdlGpuBuffer fresh = device.createBuffer(SDL_GPU_BUFFERUSAGE_VERTEX, (int) target);
        if (vertices != null) {
            retiring.add(vertices);
        }
        vertices = fresh;
        capacity = (int) target;
        return true;
    }

    /** Bumps the epoch: everything the buffer holds becomes waste and the map starts empty. */
    private void reset() {
        regions.clear();
        free.clear();
        used = 0;
        resets++;
    }

    /** The tail of a frame that does not fit in the bound: place what fits, draw that. */
    private int appendWhatFits(List<SectionMeshCapture.Captured> drawn, SdlGpuFrameUploads frame)
            throws Throwable {
        int placed = 0;
        int[] bases = new int[drawn.size()];
        java.util.Arrays.fill(bases, -1);
        for (SectionMeshCapture.Captured mesh : drawn) {
            int base = region(mesh, frame);
            if (base < 0) {
                break;
            }
            bases[placed++] = base;
        }
        if (placed == 0) {
            return 0;
        }
        writeCommands(drawn, bases, placed, frame);
        return placed;
    }

    /**
     * Releases what the previous frame was still using, and drops the arena's own waste.
     *
     * <p>Called once a frame, before anything is queued: a buffer retired during frame N is
     * closed here in frame N+1, by which time the command buffer that read it has been
     * submitted and SDL defers its free.
     */
    void beginFrame() {
        for (SdlGpuBuffer old : retiring) {
            old.close();
        }
        retiring.clear();
    }

    /** Bytes the vertex buffer holds, for the progress line. */
    long bytes() {
        return capacity;
    }

    /** How many bytes this arena is currently using of that. */
    long usedBytes() {
        return used;
    }

    /** Sections uploaded since the process started. */
    int uploads() {
        return uploads;
    }

    /** What the arena is, for the progress line. */
    String describe() {
        return String.format(java.util.Locale.ROOT,
                "%d MiB of %d MiB, %d uploads (%d MiB) of %d misses, %d hits, %d epochs, "
                        + "%d holes",
                used / (1024 * 1024), capacity / (1024 * 1024), uploads,
                uploadedBytes / (1024 * 1024), misses, hits, resets + 1, free.size());
    }

    @Override
    public void close() {
        regions.clear();
        for (SdlGpuBuffer old : retiring) {
            old.close();
        }
        retiring.clear();
        if (vertices != null) {
            vertices.close();
            vertices = null;
        }
        if (indirect != null) {
            indirect.close();
            indirect = null;
        }
        capacity = 0;
        used = 0;
        indirectCapacity = 0;
    }
}
