package dev.thermite.client.sodium;

import net.caffeinemc.mods.sodium.client.gl.device.DrawCommandList;
import net.caffeinemc.mods.sodium.client.gl.device.MultiDrawBatch;
import net.caffeinemc.mods.sodium.client.gl.tessellation.GlIndexType;

/**
 * A {@code DrawCommandList} that submits nothing.
 *
 * <h2>Status: stub</h2>
 *
 * <p>This is where Sodium's batched chunk geometry becomes
 * {@code glMultiDrawElementsBaseVertex}. The bgfx equivalent exists and is the
 * intended target: build a {@code bgfx_transient_index_buffer} /
 * {@code bgfx_transient_vertex_buffer} pair for the batch and call
 * {@code bgfx_submit} once per {@code MultiDrawBatch}, or
 * {@code bgfx_submit_indirect} with a packed indirect buffer. Neither is wired up.
 *
 * <p>{@link MultiDrawBatch} is the one Sodium type that maps cleanly onto bgfx
 * without translation: it is already three parallel {@code long} arrays
 * ({@code pElementPointer}, {@code pElementCount}, {@code pBaseVertex}) filled by
 * Sodium and handed over wholesale, which is exactly the layout
 * {@code bgfx_submit_indirect} consumes. So the eventual implementation is a
 * pointer copy, not a per-draw loop.
 */
final class SodiumDrawCommandList implements DrawCommandList {

    @Override
    public void multiDrawElementsBaseVertex(MultiDrawBatch batch, GlIndexType indexType) {
        // Intended: bgfx_submit_indirect over batch.pElementPointer/Count/BaseVertex.
        // Dropped for now; see the class comment.
    }

    @Override
    public void endTessellating() {
    }

    @Override
    public void flush() {
    }

    @Override
    public void close() {
    }
}
