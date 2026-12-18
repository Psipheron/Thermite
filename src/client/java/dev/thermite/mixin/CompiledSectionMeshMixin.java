package dev.thermite.mixin;

import com.mojang.blaze3d.vertex.MeshData;

import dev.thermite.SectionMeshCapture;

import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Observes the mesh Minecraft uploaded for a chunk section.
 *
 * <p>{@code uploadMeshLayer} is the one point where the game hands over the
 * geometry it compiled — vertex bytes, index bytes, format, counts — before the
 * buffers go to the GPU. Injecting at the head means the mesh is still alive and
 * readable; nothing is modified, and the mesh is not retained, so the game's own
 * rendering is untouched.
 */
@Mixin(CompiledSectionMesh.class)
abstract class CompiledSectionMeshMixin {

    @Inject(method = "uploadMeshLayer", at = @At("HEAD"))
    private void thermite$captureMesh(ChunkSectionLayer layer, MeshData mesh, long something,
                                      CallbackInfo ci) {
        SectionMeshCapture.inspect(String.valueOf(layer), mesh);
    }
}
