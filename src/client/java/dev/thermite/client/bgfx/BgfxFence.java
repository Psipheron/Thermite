package dev.thermite.client.bgfx;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.buffers.GpuFence;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * A CPU-side fence.
 *
 * <p>bgfx has no fence object; {@code bgfx_frame} is implicitly synchronous with
 * respect to resource lifetime at the API level, and the only real
 * synchronisation primitive is {@code bgfx_get_caps}/{@code bgfx_frame}
 * completion. Once command buffers map onto bgfx views this should be backed by
 * {@code bgfx_frame(discard)} sequencing rather than the timer below.
 */
final class BgfxFence implements GpuFence {

    private final long createdAt = System.nanoTime();
    private volatile boolean closed;

    @Override
    public boolean awaitCompletion(long timeoutNanos) {
        if (closed) return true;
        // Placeholder: no GPU work is queued yet, so the fence is always complete.
        // A short spin keeps callers honest about not depending on immediacy.
        long deadline = System.nanoTime() + timeoutNanos;
        while (System.nanoTime() < deadline) {
            if (System.nanoTime() > createdAt) return true;
            Thread.onSpinWait();
        }
        return true;
    }

    @Override
    public void close() {
        closed = true;
    }
}
