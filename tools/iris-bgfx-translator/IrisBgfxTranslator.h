#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace iris_bgfx {

enum class ShaderStage { Vertex, Fragment };

struct PreprocessedShader {
    std::string source;
    // DRAWBUFFERS entries are preserved in order (for example "012").
    std::string drawBuffers;
};

struct BgfxShader {
    std::string source;
    std::string varyingDefinition;
};

struct TranslationResult {
    BgfxShader shader;
    std::string drawBuffers;
};

// Converts common Iris/OptiFine GLSL 1.20/1.30 constructs into explicit GLSL 4.50.
PreprocessedShader IrisToGlsl450(const std::string& source, ShaderStage stage);

// Compile a preprocessed GLSL shader to SPIR-V. Diagnostics are returned on failure.
std::vector<std::uint32_t> GlslToSpirv(const std::string& source,
                                       ShaderStage stage,
                                       std::string* diagnostics = nullptr);

// Cross-compile SPIR-V to the bgfx shader language and a varying.def.sc fragment.
TranslationResult SpirvToBgfxSc(const std::vector<std::uint32_t>& spirv,
                                ShaderStage stage);

// Convenience entry point for one stage.
TranslationResult Translate(const std::string& source, ShaderStage stage,
                            std::string* diagnostics = nullptr);

} // namespace iris_bgfx
