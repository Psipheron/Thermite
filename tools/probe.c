/* Dumps sizeof + offsetof for every SDL_GPU struct the Java renderer
 * writes into, straight from the installed headers. */
#include <SDL3/SDL_gpu.h>
#include <SDL3/SDL_version.h>
#include <stdio.h>
#include <stddef.h>

/* SDL_shadercross is optional: the shader pipeline's structs are only worth
 * auditing when the vendored library (tools/build-shadercross.sh) is present. */
#if defined(__has_include)
#  if __has_include(<SDL3_shadercross/SDL_shadercross.h>)
#    include <SDL3_shadercross/SDL_shadercross.h>
#    define HAVE_SHADERCROSS 1
#  endif
#endif

#define SZ(t) printf("SIZE %-46s %zu\n", #t, sizeof(t))

/* Print one field offset, with the field type's size for cross-checking. */
#define OFF(t, f) printf("OFF  %-32s %-28s %3zu  (field size %2zu)\n", \
                         #t, #f, offsetof(t, f), sizeof(((t*)0)->f))

int main(void) {
    printf("=== SDL %d.%d.%d ===\n", SDL_MAJOR_VERSION, SDL_MINOR_VERSION, SDL_MICRO_VERSION);
    printf("--- sizeof ---\n");
    SZ(SDL_GPUViewport);
    SZ(SDL_GPUSamplerCreateInfo);
    SZ(SDL_GPUTextureCreateInfo);
    SZ(SDL_GPUStencilOpState);
    SZ(SDL_GPUDepthStencilState);
    SZ(SDL_GPURasterizerState);
    SZ(SDL_GPUMultisampleState);
    SZ(SDL_GPUColorTargetBlendState);
    SZ(SDL_GPUColorTargetDescription);
    SZ(SDL_GPUGraphicsPipelineTargetInfo);
    SZ(SDL_GPUVertexInputState);
    SZ(SDL_GPUGraphicsPipelineCreateInfo);
    SZ(SDL_GPUVertexBufferDescription);
    SZ(SDL_GPUVertexAttribute);
    SZ(SDL_GPUBufferCreateInfo);
    SZ(SDL_GPUTransferBufferCreateInfo);
    SZ(SDL_GPUBufferBinding);
    SZ(SDL_GPUIndexedIndirectDrawCommand);
    SZ(SDL_GPUTransferBufferLocation);
    SZ(SDL_GPUBufferRegion);
    SZ(SDL_GPUTextureCreateInfo);
    SZ(SDL_GPUDepthStencilTargetInfo);
    SZ(SDL_GPUTextureSamplerBinding);
    SZ(SDL_GPUTextureTransferInfo);
    SZ(SDL_GPUTextureRegion);
    SZ(SDL_GPUColorTargetInfo);
    SZ(SDL_GPUShaderCreateInfo);

    printf("\n--- SDL_GPUViewport (%zu) ---\n", sizeof(SDL_GPUViewport));
    OFF(SDL_GPUViewport, x); OFF(SDL_GPUViewport, y);
    OFF(SDL_GPUViewport, w); OFF(SDL_GPUViewport, h);
    OFF(SDL_GPUViewport, min_depth); OFF(SDL_GPUViewport, max_depth);

    printf("\n--- SDL_GPUSamplerCreateInfo (%zu) ---\n", sizeof(SDL_GPUSamplerCreateInfo));
    OFF(SDL_GPUSamplerCreateInfo, min_filter);
    OFF(SDL_GPUSamplerCreateInfo, mag_filter);
    OFF(SDL_GPUSamplerCreateInfo, mipmap_mode);
    OFF(SDL_GPUSamplerCreateInfo, address_mode_u);
    OFF(SDL_GPUSamplerCreateInfo, address_mode_v);
    OFF(SDL_GPUSamplerCreateInfo, address_mode_w);
    OFF(SDL_GPUSamplerCreateInfo, mip_lod_bias);
    OFF(SDL_GPUSamplerCreateInfo, max_anisotropy);
    OFF(SDL_GPUSamplerCreateInfo, compare_op);
    OFF(SDL_GPUSamplerCreateInfo, min_lod);
    OFF(SDL_GPUSamplerCreateInfo, max_lod);
    OFF(SDL_GPUSamplerCreateInfo, enable_anisotropy);
    OFF(SDL_GPUSamplerCreateInfo, enable_compare);
    OFF(SDL_GPUSamplerCreateInfo, padding1);
    OFF(SDL_GPUSamplerCreateInfo, padding2);
    OFF(SDL_GPUSamplerCreateInfo, props);

    printf("\n--- SDL_GPUTextureCreateInfo (%zu) ---\n", sizeof(SDL_GPUTextureCreateInfo));
    OFF(SDL_GPUTextureCreateInfo, type);
    OFF(SDL_GPUTextureCreateInfo, format);
    OFF(SDL_GPUTextureCreateInfo, usage);
    OFF(SDL_GPUTextureCreateInfo, width);
    OFF(SDL_GPUTextureCreateInfo, height);
    OFF(SDL_GPUTextureCreateInfo, layer_count_or_depth);
    OFF(SDL_GPUTextureCreateInfo, num_levels);
    OFF(SDL_GPUTextureCreateInfo, sample_count);
    OFF(SDL_GPUTextureCreateInfo, props);

    printf("\n--- SDL_GPUStencilOpState (%zu) ---\n", sizeof(SDL_GPUStencilOpState));
    OFF(SDL_GPUStencilOpState, fail_op);
    OFF(SDL_GPUStencilOpState, pass_op);
    OFF(SDL_GPUStencilOpState, depth_fail_op);
    OFF(SDL_GPUStencilOpState, compare_op);

    printf("\n--- SDL_GPUDepthStencilState (%zu) ---\n", sizeof(SDL_GPUDepthStencilState));
    OFF(SDL_GPUDepthStencilState, compare_op);
    OFF(SDL_GPUDepthStencilState, back_stencil_state);
    OFF(SDL_GPUDepthStencilState, front_stencil_state);
    OFF(SDL_GPUDepthStencilState, compare_mask);
    OFF(SDL_GPUDepthStencilState, write_mask);
    OFF(SDL_GPUDepthStencilState, enable_depth_test);
    OFF(SDL_GPUDepthStencilState, enable_depth_write);
    OFF(SDL_GPUDepthStencilState, enable_stencil_test);

    printf("\n--- SDL_GPURasterizerState (%zu) ---\n", sizeof(SDL_GPURasterizerState));
    OFF(SDL_GPURasterizerState, fill_mode);
    OFF(SDL_GPURasterizerState, cull_mode);
    OFF(SDL_GPURasterizerState, front_face);
    OFF(SDL_GPURasterizerState, depth_bias_constant_factor);
    OFF(SDL_GPURasterizerState, depth_bias_clamp);
    OFF(SDL_GPURasterizerState, depth_bias_slope_factor);
    OFF(SDL_GPURasterizerState, enable_depth_bias);
    OFF(SDL_GPURasterizerState, enable_depth_clip);

    printf("\n--- SDL_GPUMultisampleState (%zu) ---\n", sizeof(SDL_GPUMultisampleState));
    OFF(SDL_GPUMultisampleState, sample_count);
    OFF(SDL_GPUMultisampleState, sample_mask);
    OFF(SDL_GPUMultisampleState, enable_mask);
    OFF(SDL_GPUMultisampleState, enable_alpha_to_coverage);

    printf("\n--- SDL_GPUColorTargetBlendState (%zu) ---\n", sizeof(SDL_GPUColorTargetBlendState));
    OFF(SDL_GPUColorTargetBlendState, src_color_blendfactor);
    OFF(SDL_GPUColorTargetBlendState, dst_color_blendfactor);
    OFF(SDL_GPUColorTargetBlendState, color_blend_op);
    OFF(SDL_GPUColorTargetBlendState, src_alpha_blendfactor);
    OFF(SDL_GPUColorTargetBlendState, dst_alpha_blendfactor);
    OFF(SDL_GPUColorTargetBlendState, alpha_blend_op);
    OFF(SDL_GPUColorTargetBlendState, color_write_mask);
    OFF(SDL_GPUColorTargetBlendState, enable_blend);
    OFF(SDL_GPUColorTargetBlendState, enable_color_write_mask);

    printf("\n--- SDL_GPUColorTargetDescription (%zu) ---\n", sizeof(SDL_GPUColorTargetDescription));
    OFF(SDL_GPUColorTargetDescription, format);
    OFF(SDL_GPUColorTargetDescription, blend_state);

    printf("\n--- SDL_GPUGraphicsPipelineTargetInfo (%zu) ---\n", sizeof(SDL_GPUGraphicsPipelineTargetInfo));
    OFF(SDL_GPUGraphicsPipelineTargetInfo, color_target_descriptions);
    OFF(SDL_GPUGraphicsPipelineTargetInfo, num_color_targets);
    OFF(SDL_GPUGraphicsPipelineTargetInfo, depth_stencil_format);
    OFF(SDL_GPUGraphicsPipelineTargetInfo, has_depth_stencil_target);

    printf("\n--- SDL_GPUVertexInputState (%zu) ---\n", sizeof(SDL_GPUVertexInputState));
    OFF(SDL_GPUVertexInputState, vertex_buffer_descriptions);
    OFF(SDL_GPUVertexInputState, num_vertex_buffers);
    OFF(SDL_GPUVertexInputState, vertex_attributes);
    OFF(SDL_GPUVertexInputState, num_vertex_attributes);

    printf("\n--- SDL_GPUGraphicsPipelineCreateInfo (%zu) ---\n", sizeof(SDL_GPUGraphicsPipelineCreateInfo));
    OFF(SDL_GPUGraphicsPipelineCreateInfo, vertex_shader);
    OFF(SDL_GPUGraphicsPipelineCreateInfo, fragment_shader);
    OFF(SDL_GPUGraphicsPipelineCreateInfo, vertex_input_state);
    OFF(SDL_GPUGraphicsPipelineCreateInfo, primitive_type);
    OFF(SDL_GPUGraphicsPipelineCreateInfo, rasterizer_state);
    OFF(SDL_GPUGraphicsPipelineCreateInfo, multisample_state);
    OFF(SDL_GPUGraphicsPipelineCreateInfo, depth_stencil_state);
    OFF(SDL_GPUGraphicsPipelineCreateInfo, target_info);
    OFF(SDL_GPUGraphicsPipelineCreateInfo, props);

    printf("\n--- vertex buffers/attributes ---\n");
    OFF(SDL_GPUVertexBufferDescription, slot);
    OFF(SDL_GPUVertexBufferDescription, pitch);
    OFF(SDL_GPUVertexBufferDescription, input_rate);
    OFF(SDL_GPUVertexBufferDescription, instance_step_rate);
    OFF(SDL_GPUVertexAttribute, location);
    OFF(SDL_GPUVertexAttribute, buffer_slot);
    OFF(SDL_GPUVertexAttribute, format);
    OFF(SDL_GPUVertexAttribute, offset);

    printf("\n--- buffer create infos ---\n");
    OFF(SDL_GPUBufferCreateInfo, usage);
    OFF(SDL_GPUBufferCreateInfo, size);
    OFF(SDL_GPUBufferCreateInfo, props);
    OFF(SDL_GPUTransferBufferCreateInfo, usage);
    OFF(SDL_GPUTransferBufferCreateInfo, size);
    OFF(SDL_GPUTransferBufferCreateInfo, props);

    printf("\n--- buffers/bindings/regions ---\n");
    OFF(SDL_GPUBufferBinding, buffer);
    OFF(SDL_GPUBufferBinding, offset);

    printf("\n--- SDL_GPUIndexedIndirectDrawCommand (%zu) ---\n",
            sizeof(SDL_GPUIndexedIndirectDrawCommand));
    OFF(SDL_GPUIndexedIndirectDrawCommand, num_indices);
    OFF(SDL_GPUIndexedIndirectDrawCommand, num_instances);
    OFF(SDL_GPUIndexedIndirectDrawCommand, first_index);
    OFF(SDL_GPUIndexedIndirectDrawCommand, vertex_offset);
    OFF(SDL_GPUIndexedIndirectDrawCommand, first_instance);
    OFF(SDL_GPUTransferBufferLocation, transfer_buffer);
    OFF(SDL_GPUTransferBufferLocation, offset);
    OFF(SDL_GPUBufferRegion, buffer);
    OFF(SDL_GPUBufferRegion, offset);
    OFF(SDL_GPUBufferRegion, size);
    OFF(SDL_GPUTextureSamplerBinding, texture);
    OFF(SDL_GPUTextureSamplerBinding, sampler);
    OFF(SDL_GPUTextureTransferInfo, transfer_buffer);
    OFF(SDL_GPUTextureTransferInfo, offset);
    OFF(SDL_GPUTextureTransferInfo, pixels_per_row);
    OFF(SDL_GPUTextureTransferInfo, rows_per_layer);
    OFF(SDL_GPUTextureRegion, texture);
    OFF(SDL_GPUTextureRegion, mip_level);
    OFF(SDL_GPUTextureRegion, layer);
    OFF(SDL_GPUTextureRegion, x);
    OFF(SDL_GPUTextureRegion, y);
    OFF(SDL_GPUTextureRegion, z);
    OFF(SDL_GPUTextureRegion, w);
    OFF(SDL_GPUTextureRegion, h);
    OFF(SDL_GPUTextureRegion, d);

    printf("\n--- colour target / depth target ---\n");
    OFF(SDL_GPUColorTargetInfo, texture);
    OFF(SDL_GPUColorTargetInfo, mip_level);
    OFF(SDL_GPUColorTargetInfo, layer_or_depth_plane);
    OFF(SDL_GPUColorTargetInfo, clear_color);
    OFF(SDL_GPUColorTargetInfo, load_op);
    OFF(SDL_GPUColorTargetInfo, store_op);
    OFF(SDL_GPUColorTargetInfo, resolve_texture);
    OFF(SDL_GPUColorTargetInfo, resolve_mip_level);
    OFF(SDL_GPUColorTargetInfo, resolve_layer);
    OFF(SDL_GPUColorTargetInfo, cycle);
    OFF(SDL_GPUColorTargetInfo, cycle_resolve_texture);
    OFF(SDL_GPUColorTargetInfo, padding1);
    OFF(SDL_GPUColorTargetInfo, padding2);
    OFF(SDL_GPUDepthStencilTargetInfo, texture);
    OFF(SDL_GPUDepthStencilTargetInfo, clear_depth);
    OFF(SDL_GPUDepthStencilTargetInfo, load_op);
    OFF(SDL_GPUDepthStencilTargetInfo, store_op);
    OFF(SDL_GPUDepthStencilTargetInfo, stencil_load_op);
    OFF(SDL_GPUDepthStencilTargetInfo, stencil_store_op);
    OFF(SDL_GPUDepthStencilTargetInfo, cycle);
    OFF(SDL_GPUDepthStencilTargetInfo, clear_stencil);
    OFF(SDL_GPUDepthStencilTargetInfo, mip_level);
    OFF(SDL_GPUDepthStencilTargetInfo, layer);

    printf("\n--- SDL_GPUShaderCreateInfo (%zu) ---\n", sizeof(SDL_GPUShaderCreateInfo));
    OFF(SDL_GPUShaderCreateInfo, code_size);
    OFF(SDL_GPUShaderCreateInfo, code);
    OFF(SDL_GPUShaderCreateInfo, entrypoint);
    OFF(SDL_GPUShaderCreateInfo, format);
    OFF(SDL_GPUShaderCreateInfo, stage);
    OFF(SDL_GPUShaderCreateInfo, num_samplers);
    OFF(SDL_GPUShaderCreateInfo, num_storage_textures);
    OFF(SDL_GPUShaderCreateInfo, num_storage_buffers);
    OFF(SDL_GPUShaderCreateInfo, num_uniform_buffers);
    OFF(SDL_GPUShaderCreateInfo, props);

#ifdef HAVE_SHADERCROSS
    /* SdlShaderCross.java mirrors these four; see its class javadoc. */
    printf("\n--- SDL_shadercross %d.%d.%d ---\n",
           SDL_SHADERCROSS_MAJOR_VERSION, SDL_SHADERCROSS_MINOR_VERSION,
           SDL_SHADERCROSS_MICRO_VERSION);
    SZ(SDL_ShaderCross_SPIRV_Info);
    SZ(SDL_ShaderCross_IOVarMetadata);
    SZ(SDL_ShaderCross_GraphicsShaderResourceInfo);
    SZ(SDL_ShaderCross_GraphicsShaderMetadata);

    OFF(SDL_ShaderCross_SPIRV_Info, bytecode);
    OFF(SDL_ShaderCross_SPIRV_Info, bytecode_size);
    OFF(SDL_ShaderCross_SPIRV_Info, entrypoint);
    OFF(SDL_ShaderCross_SPIRV_Info, shader_stage);
    OFF(SDL_ShaderCross_SPIRV_Info, props);

    OFF(SDL_ShaderCross_IOVarMetadata, name);
    OFF(SDL_ShaderCross_IOVarMetadata, location);
    OFF(SDL_ShaderCross_IOVarMetadata, vector_type);
    OFF(SDL_ShaderCross_IOVarMetadata, vector_size);

    OFF(SDL_ShaderCross_GraphicsShaderResourceInfo, num_samplers);
    OFF(SDL_ShaderCross_GraphicsShaderResourceInfo, num_storage_textures);
    OFF(SDL_ShaderCross_GraphicsShaderResourceInfo, num_storage_buffers);
    OFF(SDL_ShaderCross_GraphicsShaderResourceInfo, num_uniform_buffers);

    OFF(SDL_ShaderCross_GraphicsShaderMetadata, resource_info);
    OFF(SDL_ShaderCross_GraphicsShaderMetadata, num_inputs);
    OFF(SDL_ShaderCross_GraphicsShaderMetadata, inputs);
    OFF(SDL_ShaderCross_GraphicsShaderMetadata, num_outputs);
    OFF(SDL_ShaderCross_GraphicsShaderMetadata, outputs);
#else
    printf("NOHDR SDL_shadercross\n");
#endif
    return 0;
}
