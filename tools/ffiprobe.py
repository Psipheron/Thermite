#!/usr/bin/env python3
"""Cross-checks the FFI struct layouts the Java renderer declares against the
installed SDL3 headers.

Two independent checks:

  1. SIZEOF_*        - Java's declared allocation size vs C's sizeof().
                       Under-allocation writes into neighbouring memory, so
                       every mismatch is treated as a defect; over-allocation
                       is reported as a warning only.

  2. Field offsets   - the offset each Java call site writes at, vs the C
                       offsetof for the field the comment says it is. This is
                       the check that catches "value lands in the wrong slot",
                       which is invisible to a sizeof comparison.

Usage:
    ffiprobe.py <probe-output.txt> <java-src>...

The probe output is produced by compile-time C (see tools/probe.c); this
script only parses it.
"""

import re
import sys
from pathlib import Path

# -- Expected Java-side layouts ----------------------------------------------
#
# SIZEOF constant -> C struct name. Derived by grepping SdlNative for the
# SIZEOF_GPU_* constants and matching each to the struct it describes.
SIZEOF_CHECKS = {
    "SIZEOF_GPU_COLOR_TARGET_INFO": "SDL_GPUColorTargetInfo",
    "SIZEOF_GPU_SHADER_CREATE_INFO": "SDL_GPUShaderCreateInfo",
    "SIZEOF_GPU_RASTERIZER_STATE": "SDL_GPURasterizerState",
    "SIZEOF_GPU_MULTISAMPLE_STATE": "SDL_GPUMultisampleState",
    "SIZEOF_GPU_DEPTH_STENCIL_STATE": "SDL_GPUDepthStencilState",
    "SIZEOF_GPU_STENCIL_OP_STATE": "SDL_GPUStencilOpState",
    "SIZEOF_GPU_COLOR_TARGET_BLEND_STATE": "SDL_GPUColorTargetBlendState",
    "SIZEOF_GPU_COLOR_TARGET_DESCRIPTION": "SDL_GPUColorTargetDescription",
    "SIZEOF_GPU_GRAPHICS_PIPELINE_TARGET_INFO": "SDL_GPUGraphicsPipelineTargetInfo",
    "SIZEOF_GPU_VERTEX_INPUT_STATE": "SDL_GPUVertexInputState",
    "SIZEOF_GPU_GRAPHICS_PIPELINE_CREATE_INFO": "SDL_GPUGraphicsPipelineCreateInfo",
    "SIZEOF_GPU_BUFFER_CREATE_INFO": "SDL_GPUBufferCreateInfo",
    "SIZEOF_GPU_TRANSFER_BUFFER_CREATE_INFO": "SDL_GPUTransferBufferCreateInfo",
    "SIZEOF_GPU_BUFFER_BINDING": "SDL_GPUBufferBinding",
    "SIZEOF_GPU_INDEXED_INDIRECT_DRAW_COMMAND": "SDL_GPUIndexedIndirectDrawCommand",
    "SIZEOF_GPU_TRANSFER_BUFFER_LOCATION": "SDL_GPUTransferBufferLocation",
    "SIZEOF_GPU_BUFFER_REGION": "SDL_GPUBufferRegion",
    "SIZEOF_GPU_VERTEX_BUFFER_DESCRIPTION": "SDL_GPUVertexBufferDescription",
    "SIZEOF_GPU_VERTEX_ATTRIBUTE": "SDL_GPUVertexAttribute",
    "SIZEOF_GPU_TEXTURE_CREATE_INFO": "SDL_GPUTextureCreateInfo",
    "SIZEOF_GPU_DEPTH_STENCIL_TARGET_INFO": "SDL_GPUDepthStencilTargetInfo",
    "SIZEOF_GPU_SAMPLER_CREATE_INFO": "SDL_GPUSamplerCreateInfo",
    "SIZEOF_GPU_TEXTURE_SAMPLER_BINDING": "SDL_GPUTextureSamplerBinding",
    "SIZEOF_GPU_TEXTURE_TRANSFER_INFO": "SDL_GPUTextureTransferInfo",
    "SIZEOF_GPU_TEXTURE_REGION": "SDL_GPUTextureRegion",
    "SIZEOF_GPU_VIEWPORT": "SDL_GPUViewport",
    # SDL_shadercross — only present when the vendored library is built; the
    # probe says so with a NOHDR line and these are then skipped, not failed.
    "SIZEOF_SHADERCROSS_SPIRV_INFO": "SDL_ShaderCross_SPIRV_Info",
    "SIZEOF_SHADERCROSS_IO_VAR_METADATA": "SDL_ShaderCross_IOVarMetadata",
    "SIZEOF_SHADERCROSS_RESOURCE_INFO": "SDL_ShaderCross_GraphicsShaderResourceInfo",
    "SIZEOF_SHADERCROSS_GRAPHICS_SHADER_METADATA": "SDL_ShaderCross_GraphicsShaderMetadata",
}


def parse_probe(path):
    """Returns ({struct: sizeof}, {struct: {field: offset}})."""
    sizes, by_struct = {}, {}
    for line in Path(path).read_text().splitlines():
        m = re.match(r"SIZE (\S+)\s+(\d+)", line)
        if m:
            sizes[m.group(1)] = int(m.group(2))
            continue
        m = re.match(r"OFF\s+(\S+)\s+(\S+)\s+(\d+)", line)
        if m:
            struct, field, off = m.group(1), m.group(2), int(m.group(3))
            by_struct.setdefault(struct, {})[field] = off
    return sizes, by_struct


def check_sizes(java_paths, c_sizes, have_shadercross=True):
    """Compares the SIZEOF_* constants in the Java bindings to C sizeof()."""
    declared = {}
    for path in java_paths:
        text = Path(path).read_text()
        for m in re.finditer(r"(SIZEOF_(?:GPU|SHADERCROSS)_\w+)\s*=\s*(\d+)L", text):
            declared[m.group(1)] = int(m.group(2))
    errors, warnings = [], []
    for const, struct in sorted(SIZEOF_CHECKS.items()):
        if const not in declared:
            errors.append(f"{const}: in SIZEOF_CHECKS but not found in SdlNative.java")
            continue
        java_size = declared[const]
        c_size = c_sizes.get(struct)
        if c_size is None:
            if not have_shadercross and struct in SHADERCROSS_STRUCTS:
                warnings.append(f"{const} -> {struct}: not checked "
                                f"(SDL_shadercross headers absent)")
            else:
                errors.append(f"{const} -> {struct}: struct missing from C probe output")
            continue
        if java_size < c_size:
            errors.append(
                f"{const} -> {struct}: Java allocates {java_size} but C needs {c_size} "
                f"(UNDER-ALLOCATION: writes past the end)")
        elif java_size > c_size:
            warnings.append(
                f"{const} -> {struct}: Java allocates {java_size}, C needs {c_size} "
                f"(over-allocation: harmless but wasteful)")
    for const in sorted(declared):
        if const not in SIZEOF_CHECKS:
            warnings.append(f"{const}: declared in the Java bindings but has no C probe entry")
    return errors, warnings


# -- Field-offset expectations -----------------------------------------------
#
# For structs where Java writes fields at hardcoded byte offsets. Key is the
# offset Java uses; value is the C field name that must live there. A
# mismatch means the value lands in the wrong slot.

EXPECTED_OFFSETS = {
    "SDL_GPUSamplerCreateInfo": {
        0: "min_filter", 4: "mag_filter", 8: "mipmap_mode",
        12: "address_mode_u", 16: "address_mode_v", 20: "address_mode_w",
        24: "mip_lod_bias", 28: "max_anisotropy", 32: "compare_op",
        36: "min_lod", 40: "max_lod", 44: "enable_anisotropy",
        45: "enable_compare", 48: "props",
    },
    "SDL_GPUTextureCreateInfo": {
        0: "type", 4: "format", 8: "usage", 12: "width", 16: "height",
        20: "layer_count_or_depth", 24: "num_levels", 28: "sample_count",
        32: "props",
    },
    "SDL_GPUViewport": {
        0: "x", 4: "y", 8: "w", 12: "h", 16: "min_depth", 20: "max_depth",
    },
    "SDL_GPUDepthStencilState": {
        0: "compare_op", 4: "back_stencil_state", 20: "front_stencil_state",
        36: "compare_mask", 37: "write_mask", 38: "enable_depth_test",
        39: "enable_depth_write", 40: "enable_stencil_test",
    },
    "SDL_GPUDepthStencilTargetInfo": {
        0: "texture", 8: "clear_depth", 12: "load_op", 16: "store_op",
        20: "stencil_load_op", 24: "stencil_store_op", 28: "cycle",
        29: "clear_stencil", 30: "mip_level", 31: "layer",
    },
    "SDL_GPUShaderCreateInfo": {
        0: "code_size", 8: "code", 16: "entrypoint", 24: "format",
        28: "stage", 32: "num_samplers", 36: "num_storage_textures",
        40: "num_storage_buffers", 44: "num_uniform_buffers", 48: "props",
    },
    "SDL_GPUTextureRegion": {
        0: "texture", 8: "mip_level", 12: "layer", 16: "x", 20: "y",
        24: "z", 28: "w", 32: "h", 36: "d",
    },
    "SDL_GPUTextureTransferInfo": {
        0: "transfer_buffer", 8: "offset", 12: "pixels_per_row",
        16: "rows_per_layer",
    },
    "SDL_GPUBufferBinding": {0: "buffer", 8: "offset"},
    "SDL_GPUBufferRegion": {0: "buffer", 8: "offset", 12: "size"},
    "SDL_GPUTransferBufferLocation": {0: "transfer_buffer", 8: "offset"},
    "SDL_GPUTextureSamplerBinding": {0: "texture", 8: "sampler"},
    "SDL_GPUColorTargetInfo": {
        0: "texture", 8: "mip_level", 12: "layer_or_depth_plane",
        16: "clear_color", 32: "load_op", 36: "store_op",
        40: "resolve_texture", 48: "resolve_mip_level", 52: "resolve_layer",
        56: "cycle", 57: "cycle_resolve_texture", 58: "padding1", 59: "padding2",
    },
    "SDL_GPUBufferCreateInfo": {0: "usage", 4: "size", 8: "props"},
    "SDL_GPUTransferBufferCreateInfo": {0: "usage", 4: "size", 8: "props"},
    "SDL_GPUVertexBufferDescription": {
        0: "slot", 4: "pitch", 8: "input_rate", 12: "instance_step_rate",
    },
    "SDL_GPUVertexAttribute": {
        0: "location", 4: "buffer_slot", 8: "format", 12: "offset",
    },
    # Written by SdlShaderCross.compileGraphicsShader / reflect.
    "SDL_ShaderCross_SPIRV_Info": {
        0: "bytecode", 8: "bytecode_size", 16: "entrypoint",
        24: "shader_stage", 28: "props",
    },
    "SDL_ShaderCross_IOVarMetadata": {
        0: "name", 8: "location", 12: "vector_type", 16: "vector_size",
    },
    "SDL_ShaderCross_GraphicsShaderResourceInfo": {
        0: "num_samplers", 4: "num_storage_textures",
        8: "num_storage_buffers", 12: "num_uniform_buffers",
    },
    "SDL_ShaderCross_GraphicsShaderMetadata": {
        0: "resource_info", 16: "num_inputs", 24: "inputs",
        32: "num_outputs", 40: "outputs",
    },
}

# Structs that only exist when SDL_shadercross is vendored; skipped (with a
# warning) when the probe reports no header, and checked when it does.
SHADERCROSS_STRUCTS = {
    "SDL_ShaderCross_SPIRV_Info",
    "SDL_ShaderCross_IOVarMetadata",
    "SDL_ShaderCross_GraphicsShaderResourceInfo",
    "SDL_ShaderCross_GraphicsShaderMetadata",
}


def check_offsets(c_by_struct, have_shadercross=True):
    errors = []
    checked = 0
    for struct, expected in EXPECTED_OFFSETS.items():
        actual = c_by_struct.get(struct)
        if actual is None:
            if not have_shadercross and struct in SHADERCROSS_STRUCTS:
                continue
            errors.append(f"{struct}: missing from C probe output")
            continue
        for offset, field in sorted(expected.items()):
            c_off = actual.get(field)
            if c_off is None:
                errors.append(f"{struct}.{field}: missing from C probe output")
            elif c_off != offset:
                errors.append(
                    f"{struct}.{field}: Java writes at offset {offset}, "
                    f"C says {c_off} (WRONG SLOT)")
            else:
                checked += 1
    return errors, checked


def main():
    if len(sys.argv) < 3:
        sys.exit(__doc__)
    probe_out, java_paths = sys.argv[1], sys.argv[2:]

    probe_text = Path(probe_out).read_text()
    have_shadercross = "NOHDR SDL_shadercross" not in probe_text
    c_sizes, c_by_struct = parse_probe(probe_out)
    print(f"Parsed {len(c_sizes)} structs and "
          f"{sum(len(v) for v in c_by_struct.values())} field offsets from C probe.")

    size_errors, size_warnings = check_sizes(java_paths, c_sizes, have_shadercross)
    offset_errors, offsets_checked = check_offsets(c_by_struct, have_shadercross)

    for w in size_warnings:
        print(f"WARN  {w}")
    for e in size_errors:
        print(f"ERROR {e}")
    for e in offset_errors:
        print(f"ERROR {e}")

    total_errors = len(size_errors) + len(offset_errors)
    if total_errors:
        print(f"\nFAIL: {total_errors} error(s), {len(size_warnings)} warning(s)")
        sys.exit(1)
    print(f"\nPASS: {len(SIZEOF_CHECKS)} sizeof + {offsets_checked} offset checks "
          f"match ({len(size_warnings)} warning(s))")


if __name__ == "__main__":
    main()
