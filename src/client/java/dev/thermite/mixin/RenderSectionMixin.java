package dev.thermite.mixin;

import com.mojang.blaze3d.vertex.MeshData;

import dev.thermite.SectionMeshCapture;

import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Reads the geometry of a compiled section, together with its position.
 *
 * <p>{@code RenderSection.upload} is where a freshly compiled mesh and the section
 * it belongs to are both in scope — which is what {@code ChunkSection.ChunkPosition}
 * needs. The mesh's own vertices are section-local (0..16), so the position has to
 * come from here; nothing in {@code MeshData} carries it.
 */
@Mixin(SectionRenderDispatcher.RenderSection.class)
abstract class RenderSectionMixin {

    @Inject(method = "upload", at = @At("HEAD"))
    private void thermite$captureUpload(Map<ChunkSectionLayer, MeshData> meshes,
                                        CompiledSectionMesh compiled,
                                        CallbackInfoReturnable<CompletableFuture<Void>> cir) {
        SectionRenderDispatcher.RenderSection section =
                (SectionRenderDispatcher.RenderSection) (Object) this;
        // Every layer, not just SOLID: the CUTOUT layer is the plants and leaves a
        // world is mostly seen through, and the first version of the window renderer
        // read only SOLID and drew a world with no grass in it.
        for (Map.Entry<ChunkSectionLayer, MeshData> entry : meshes.entrySet()) {
            SectionMeshCapture.inspect(section.getRenderOrigin(), entry.getKey().name(),
                    entry.getValue());
        }
    }
}
