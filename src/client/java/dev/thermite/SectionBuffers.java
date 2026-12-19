package dev.thermite;

import dev.thermite.sdl.SdlGpuBuffer;
import dev.thermite.sdl.SdlGpuDevice;
import dev.thermite.sdl.SdlGpuUpload;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

import static dev.thermite.sdl.SdlNative.SDL_GPU_BUFFERUSAGE_VERTEX;

/**
 * One vertex buffer per cached section mesh, filled once and reused by every frame.
 *
 * <p>This is what replaced the per-frame pack. A whole view is ~9.4 M vertices at a
 * 32-byte pitch — 300 MB rebuilt four times a second, on the CPU and on the GPU, for
 * geometry that does not change until the game re-uploads the section. A section's mesh
 * is origin-baked (the section's own position is added to its vertices) so the shader
 * needs one camera offset for the whole frame rather than a uniform per draw, which is
 * what the four-push limit forces.
 *
 * <p>The cache is keyed by the captured mesh itself: the game hands over a new
 * {@link SectionMeshCapture.Captured} whenever it rebuilds a section, so a changed
 * section is a new key and a new buffer, and a stale entry is only ever a missed
 * eviction. Eviction closes the oldest buffer through SDL's deferred free, which is safe
 * even if a submitted command buffer is still reading it.
 */
final class SectionBuffers implements AutoCloseable {

    /**
     * How much of the section geometry is allowed to live on the GPU.
     *
     * <p>A full 28-chunk view is ~300 MB, so this holds a whole view plus the sections
     * that were replaced while streaming, and drops the rest in least-recent use order.
     */
    private static final long BUDGET_BYTES = 512L * 1024 * 1024;

    private record Entry(SdlGpuBuffer buffer, int bytes) {}

    private final SdlGpuDevice device;
    private final Map<SectionMeshCapture.Captured, Entry> entries =
            new LinkedHashMap<>(1024, 0.75f, true);
    private long bytes;
    private int uploads;

    SectionBuffers(SdlGpuDevice device) {
        this.device = device;
    }

    /** The buffer holding this section's origin-baked vertices, created on first use. */
    SdlGpuBuffer buffer(SectionMeshCapture.Captured mesh) throws Throwable {
        Entry existing = entries.get(mesh);
        if (existing != null) {
            return existing.buffer();
        }
        byte[] vertices = new byte[mesh.vertices().length];
        int baked = SectionMeshCapture.bakedInto(mesh, vertices, 0);
        if (baked != vertices.length) {
            throw new IllegalStateException("section " + mesh.vertexCount()
                    + " baked " + baked + " of " + vertices.length + " bytes");
        }
        SdlGpuBuffer created = device.createBuffer(SDL_GPU_BUFFERUSAGE_VERTEX, vertices.length);
        try {
            SdlGpuUpload.bytes(device, created, vertices, "section vertices");
        } catch (Throwable t) {
            created.close();
            throw t;
        }
        entries.put(mesh, new Entry(created, vertices.length));
        bytes += vertices.length;
        uploads++;
        evict();
        return created;
    }

    /**
     * Drops every section this frame does not draw.
     *
     * <p>The budget alone is not enough: a section that has left the view keeps its buffer
     * until the budget forces the eldest out, and by then the cache is full of sections
     * behind the player — measured at 511 MiB with 11,239 uploads for 2,792 drawn
     * sections, i.e. each section re-uploaded about four times as it fell out of the back
     * of the cache and later came back into view. Keeping what is drawn is what makes the
     * cache a cache.
     */
    void retain(java.util.Collection<SectionMeshCapture.Captured> keep) {
        java.util.Set<SectionMeshCapture.Captured> alive =
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        alive.addAll(keep);
        Iterator<Map.Entry<SectionMeshCapture.Captured, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<SectionMeshCapture.Captured, Entry> entry = it.next();
            if (!alive.contains(entry.getKey())) {
                entry.getValue().buffer().close();
                bytes -= entry.getValue().bytes();
                it.remove();
            }
        }
    }

    private void evict() {
        while (bytes > BUDGET_BYTES && entries.size() > 1) {
            Iterator<Map.Entry<SectionMeshCapture.Captured, Entry>> eldest =
                    entries.entrySet().iterator();
            Map.Entry<SectionMeshCapture.Captured, Entry> entry = eldest.next();
            eldest.remove();
            entry.getValue().buffer().close();
            bytes -= entry.getValue().bytes();
        }
    }

    /** Bytes currently held on the GPU, for the progress line. */
    long bytes() {
        return bytes;
    }

    /** How many buffers have been created, so a rebuild that should reuse them shows up. */
    int uploads() {
        return uploads;
    }

    @Override
    public void close() {
        for (Entry entry : entries.values()) {
            entry.buffer().close();
        }
        entries.clear();
        bytes = 0;
    }
}
