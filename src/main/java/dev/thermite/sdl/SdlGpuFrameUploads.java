package dev.thermite.sdl;

import java.lang.foreign.MemorySegment;

import static dev.thermite.sdl.SdlNative.SDL_GPU_TRANSFERBUFFERUSAGE_UPLOAD;

/**
 * One frame's worth of CPU → GPU buffer copies, staged together and submitted once.
 *
 * <p>Every {@link SdlGpuUpload} call opens its own command buffer and submits it, because
 * SDL_GPU has no way to write GPU memory from the CPU: the data has to go through a transfer
 * buffer and a copy pass. A frame draws a dozen small dynamic pieces - the sky fill's colour,
 * the sun and moon quads, the entity batches, the hand, every GUI mesh - and paying a
 * submission per piece was most of this renderer's own frame time: measured on a 12-chunk run,
 * of a 1.6-1.9 ms hook the entity layer alone took 0.37 ms to draw 24 vertices, and the sky
 * layer 0.23 ms to draw two quads.
 *
 * <p>So the copies are queued here instead: the data is copied into one CPU-side arena as it
 * arrives, and {@link #flush} maps one transfer buffer once, writes the arena with a single
 * bulk copy, and encodes every copy into one copy pass of one command buffer.
 *
 * <p>Submission order is what makes this safe. Copies only take effect for the command buffers
 * submitted after them, so a frame flushes the batch after its render pass has been recorded and
 * before that pass is submitted; the target buffers are persistent, so nothing is released while
 * a pending copy still refers to it.
 *
 * <p>The arena is reused across frames, so a steady frame allocates nothing here. It grows to
 * the largest frame seen and stays there.
 */
public final class SdlGpuFrameUploads implements AutoCloseable {

    /** Enough for a frame of small dynamic geometry; grows when a frame needs more. */
    private static final int INITIAL_ARENA_BYTES = 1 << 16;

    private static final int INITIAL_COPIES = 16;

    /**
     * How many transfer buffers the ring holds.
     *
     * <p>Four is two more than the frames that can be in flight, so the buffer a flush takes has
     * finished with the GPU by the time it comes round again. A single buffer would have to be
     * waited for; a fresh buffer every frame asks the driver for staging memory and gives it back
     * every frame, which is a driver allocation inside the render loop - the thing the ring
     * exists to stop.
     */
    private static final int RING = 4;

    private final SdlGpuDevice device;

    /** The staged bytes of every queued copy, back to back, reused from frame to frame. */
    private byte[] arena = new byte[INITIAL_ARENA_BYTES];
    private int used;

    private int count;
    private SdlGpuBuffer[] targets = new SdlGpuBuffer[INITIAL_COPIES];
    private int[] targetOffsets = new int[INITIAL_COPIES];
    private int[] arenaOffsets = new int[INITIAL_COPIES];
    private int[] lengths = new int[INITIAL_COPIES];

    /** The persistent ring, allocated on first use and grown to the largest flush since. */
    private final SdlGpuTransferBuffer[] ring = new SdlGpuTransferBuffer[RING];
    private int ringBytes;
    private int ringNext;

    /** What the last flush cost, and how many copies it carried, for the progress line. */
    private long lastFlushNanos;
    private int lastCopies;
    private int lastBytes;
    private long flushes;

    public SdlGpuFrameUploads(SdlGpuDevice device) {
        this.device = device;
    }

    /** Queues the whole of {@code data} into {@code target} at offset 0. */
    public void buffer(SdlGpuBuffer target, byte[] data, String label) {
        buffer(target, 0, data, 0, data.length, label);
    }

    /**
     * Queues {@code length} bytes of {@code data} from {@code offset} into {@code target} at
     * {@code targetOffset}.
     *
     * <p>The label is kept for the line only: the whole batch shares one command buffer, so a
     * debug label per copy would cost more than the copy.
     */
    public void buffer(SdlGpuBuffer target, int targetOffset,
                       byte[] data, int offset, int length, String label) {
        if (length <= 0) {
            return;
        }
        ensureArena(used + length);
        System.arraycopy(data, offset, arena, used, length);
        enqueue(target, targetOffset, used, length);
        used += length;
    }

    private void enqueue(SdlGpuBuffer target, int targetOffset, int arenaOffset, int length) {
        if (count == targets.length) {
            growCopies();
        }
        targets[count] = target;
        targetOffsets[count] = targetOffset;
        arenaOffsets[count] = arenaOffset;
        lengths[count] = length;
        count++;
    }

    /** Queues 16-bit indices, the form a chunk mesh's index buffer takes. */
    public void shorts(SdlGpuBuffer target, int targetOffset, short[] data, int count,
                       String label) {
        if (count <= 0) {
            return;
        }
        int bytes = count * Short.BYTES;
        ensureArena(used + bytes);
        for (int i = 0; i < count; i++) {
            arena[used + i * 2] = (byte) data[i];
            arena[used + i * 2 + 1] = (byte) (data[i] >>> 8);
        }
        enqueue(target, targetOffset, used, bytes);
        used += bytes;
    }

    /** Whether anything is queued; a flush with nothing queued submits nothing. */
    public boolean isEmpty() {
        return count == 0;
    }

    /**
     * Submits every queued copy as one command buffer and clears the queue.
     *
     * <p>Must be called before the command buffer that reads these buffers is submitted, and
     * after the reads have been recorded: recording order does not matter, submission order
     * does.
     */
    public void flush(String label) throws Throwable {
        if (count == 0) {
            return;
        }
        long started = System.nanoTime();
        int copies = count;
        int bytes = used;
        SdlGpuTransferBuffer staging = staging(used);
        try {
            // cycle = true: this buffer's previous contents are not wanted, which is what lets
            // SDL rename its storage instead of waiting for the GPU to finish with it.
            MemorySegment mapped = staging.map(true);
            try {
                // One bulk copy rather than a write per queued segment: the segments are already
                // adjacent in the arena, and this is the same memcpy the single upload used.
                MemorySegment.copy(MemorySegment.ofArray(arena), 0, mapped, 0, used);
            } finally {
                staging.unmap();
            }
            SdlGpuCommandBuffer cmdbuf = device.acquireCommandBuffer();
            SdlGpuCopyPass copy = cmdbuf.beginCopyPass();
            try {
                for (int i = 0; i < copies; i++) {
                    copy.uploadToBuffer(staging, arenaOffsets[i], targets[i], targetOffsets[i],
                            lengths[i]);
                }
            } catch (Throwable t) {
                // Never leave a pass open: a pass left open blocks every later submission.
                try {
                    copy.end();
                } catch (Throwable ignored) {
                    // Unwinding already; the original failure is the one to report.
                }
                throw t;
            }
            copy.end();
            cmdbuf.insertDebugLabel(label);
            cmdbuf.submit();
        } finally {
            lastFlushNanos = System.nanoTime() - started;
            lastCopies = copies;
            lastBytes = bytes;
            flushes++;
            clear();
        }
    }

    /** How the last batch went: copies, bytes and the time to encode and submit it. */
    public String describe() {
        if (flushes == 0) {
            return "uploads none yet";
        }
        return String.format(java.util.Locale.ROOT,
                "uploads %d copies in %s ms (%.1f kB)",
                lastCopies, millis(lastFlushNanos), lastBytes / 1024.0);
    }

    /**
     * The ring's next transfer buffer, at least {@code bytes} long.
     *
     * <p>The whole ring is replaced when a flush needs more than it holds: a buffer that is too
     * small cannot be split, and the frames that need the bigger one are the ones that will keep
     * needing it.
     */
    private SdlGpuTransferBuffer staging(int bytes) throws Throwable {
        if (ringBytes < bytes) {
            for (int i = 0; i < RING; i++) {
                if (ring[i] != null) {
                    ring[i].close();
                    ring[i] = null;
                }
            }
            ringBytes = Math.max(bytes, ringBytes * 2);
            return staging(bytes);
        }
        int slot = ringNext++ % RING;
        if (ring[slot] == null) {
            ring[slot] = device.createTransferBuffer(SDL_GPU_TRANSFERBUFFERUSAGE_UPLOAD, ringBytes);
        }
        return ring[slot];
    }

    private static String millis(long nanos) {
        return String.format(java.util.Locale.ROOT, "%.2f", nanos / 1_000_000.0);
    }

    private void clear() {
        // The references are dropped so a queued copy cannot keep a released buffer alive.
        java.util.Arrays.fill(targets, 0, count, null);
        used = 0;
        count = 0;
    }

    private void ensureArena(int bytes) {
        if (bytes <= arena.length) {
            return;
        }
        int grown = arena.length;
        while (grown < bytes) {
            grown *= 2;
        }
        arena = java.util.Arrays.copyOf(arena, grown);
    }

    private void growCopies() {
        int grown = targets.length * 2;
        targets = java.util.Arrays.copyOf(targets, grown);
        targetOffsets = java.util.Arrays.copyOf(targetOffsets, grown);
        arenaOffsets = java.util.Arrays.copyOf(arenaOffsets, grown);
        lengths = java.util.Arrays.copyOf(lengths, grown);
    }

    @Override
    public void close() {
        clear();
        for (int i = 0; i < RING; i++) {
            if (ring[i] != null) {
                ring[i].close();
                ring[i] = null;
            }
        }
        ringBytes = 0;
    }
}
