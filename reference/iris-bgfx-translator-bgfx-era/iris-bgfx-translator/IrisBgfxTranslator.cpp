#include "IrisBgfxTranslator.h"

#include <algorithm>
#include <cctype>
#include <regex>
#include <sstream>
#include <stdexcept>
#include <unordered_map>

#include <glslang/Public/ShaderLang.h>
#include <glslang/Public/ResourceLimits.h>
#include <glslang/SPIRV/GlslangToSpv.h>
#include <spirv_cross/spirv_glsl.hpp>

namespace iris_bgfx {
namespace {

std::string replaceAll(std::string text, const std::regex& pattern,
                       const std::string& replacement) {
    return std::regex_replace(text, pattern, replacement);
}

std::string semanticFor(unsigned location) {
    static const char* names[] = {"POSITION", "TEXCOORD0", "COLOR0", "NORMAL",
                                  "TANGENT", "BINORMAL", "TEXCOORD1", "TEXCOORD2"};
    if (location < sizeof(names) / sizeof(names[0])) return names[location];
    return "TEXCOORD" + std::to_string(location - 1);
}

std::string bgfxType(const spirv_cross::SPIRType& type) {
    if (type.basetype == spirv_cross::SPIRType::Float) {
        if (type.columns > 1) return "mat" + std::to_string(type.columns);
        return "float" + std::to_string(type.vecsize);
    }
    if (type.basetype == spirv_cross::SPIRType::Int) return "int" + std::to_string(type.vecsize);
    if (type.basetype == spirv_cross::SPIRType::UInt) return "uint" + std::to_string(type.vecsize);
    if (type.basetype == spirv_cross::SPIRType::Boolean) return "bool";
    return "vec4";
}

std::string glslType(const spirv_cross::SPIRType& type) {
    return bgfxType(type);
}

std::string resourceName(const spirv_cross::CompilerGLSL& compiler,
                         const spirv_cross::Resource& resource) {
    const std::string name = compiler.get_name(resource.id);
    return name.empty() ? resource.name : name;
}

std::string stripGeneratedDeclarations(std::string body,
                                       const spirv_cross::CompilerGLSL& compiler,
                                       const spirv_cross::ShaderResources& resources) {
    // Cross-compiled declarations are represented by bgfx headers/macros instead.
    const std::regex versionLine(R"(^\s*#version[^\n]*\n?)", std::regex::icase | std::regex::multiline);
    body = std::regex_replace(body, versionLine, "");
    const std::regex layout(R"(layout\s*\([^)]*\)\s*)");
    body = std::regex_replace(body, layout, "");
    const std::regex interfaceLine(R"(^\s*(?:in|out)\s+[^;]+;\s*\n?)", std::regex::icase | std::regex::multiline);
    body = std::regex_replace(body, interfaceLine, "");

    for (const auto& image : resources.sampled_images) {
        const std::string name = resourceName(compiler, image);
        const std::regex declaration("^\\s*uniform\\s+\\w+\\s+" + name + R"(\s*;\s*\n?)",
                                     std::regex::multiline);
        body = std::regex_replace(body, declaration, "");
    }
    return body;
}

std::string rewriteMatrixConstructors(std::string body) {
    // A conservative rewrite for the common legacy form mat * vecN(...). More
    // complex expressions are left intact rather than being changed incorrectly.
    const std::regex multiply(R"(\b([A-Za-z_]\w*)\s*\*\s*(vec[234]\s*\([^;]*?\)))");
    return std::regex_replace(body, multiply, "mul($1, $2)");
}

} // namespace

PreprocessedShader IrisToGlsl450(const std::string& input, ShaderStage stage) {
    PreprocessedShader result;
    std::string body = input;

    const std::regex drawBuffer(R"(/\*\s*DRAWBUFFERS\s*:\s*([0-7]+)\s*\*/)", std::regex::icase);
    std::smatch drawMatch;
    if (std::regex_search(body, drawMatch, drawBuffer)) result.drawBuffers = drawMatch[1].str();
    body = std::regex_replace(body, drawBuffer, "");

    body = replaceAll(body, std::regex(R"(^\s*#\s*version\s+(120|130)(?:\s+.*)?$)",
                                      std::regex::multiline), "#version 450");
    // Keep an existing modern version directive; add one if the shader omitted it.
    if (!std::regex_search(body, std::regex(R"(^\s*#\s*version\b)", std::regex::multiline)))
        body = "#version 450\n" + body;

    // Legacy interface declarations need locations for Vulkan-capable SPIR-V.
    unsigned nextAttribute = 3;
    unsigned nextVarying = 0;
    const std::regex declaration(R"(\b(attribute|varying)\s+(\w+)\s+(\w+)\s*;)");
    std::string converted;
    std::sregex_iterator it(body.begin(), body.end(), declaration), end;
    std::size_t offset = 0;
    for (; it != end; ++it) {
        const auto& match = *it;
        converted.append(body, offset, static_cast<std::size_t>(match.position()) - offset);
        const bool attribute = match[1].str() == "attribute";
        const unsigned location = attribute ? nextAttribute++ : nextVarying++;
        const char* direction = attribute ? "in" : (stage == ShaderStage::Vertex ? "out" : "in");
        converted += "layout(location = " + std::to_string(location) + ") " + direction + " " +
                    match[2].str() + " " + match[3].str() + ";";
        offset = static_cast<std::size_t>(match.position() + match.length());
    }
    converted.append(body, offset, std::string::npos);
    body.swap(converted);

    std::string preamble = "\n// Iris/OptiFine compatibility declarations\n";
    if (stage == ShaderStage::Vertex) {
        preamble += "layout(location = 0) in vec4 _iris_Vertex;\n#define gl_Vertex _iris_Vertex\n";
        preamble += "layout(location = 1) in vec4 _iris_MultiTexCoord0;\n#define gl_MultiTexCoord0 _iris_MultiTexCoord0\n";
        preamble += "layout(location = 2) in vec4 _iris_Color;\n#define gl_Color _iris_Color\n";
    } else {
        preamble += "layout(location = 0) in vec4 _iris_Color;\n#define gl_Color _iris_Color\n";
        preamble += "layout(location = 0) out vec4 _iris_FragColor;\n#define gl_FragColor _iris_FragColor\n";
        preamble += "layout(location = 0) out vec4 _iris_FragData[8];\n#define gl_FragData _iris_FragData\n";
    }
    preamble += "uniform mat4 _iris_ModelViewProjectionMatrix;\n#define gl_ModelViewProjectionMatrix _iris_ModelViewProjectionMatrix\n";
    preamble += "uniform mat4 _iris_ModelViewMatrix;\n#define gl_ModelViewMatrix _iris_ModelViewMatrix\n";
    preamble += "uniform mat4 _iris_ProjectionMatrix;\n#define gl_ProjectionMatrix _iris_ProjectionMatrix\n";
    preamble += "#define texture2D texture\n#define textureCube texture\n";

    // Insert after #version, since GLSL requires the version directive first.
    const auto versionEnd = body.find('\n');
    if (body.rfind("#version", 0) == 0 && versionEnd != std::string::npos)
        result.source = body.substr(0, versionEnd + 1) + preamble + body.substr(versionEnd + 1);
    else
        result.source = "#version 450\n" + preamble + body;
    return result;
}

std::vector<std::uint32_t> GlslToSpirv(const std::string& source, ShaderStage stage,
                                       std::string* diagnostics) {
    static const bool initialized = glslang::InitializeProcess();
    if (!initialized) throw std::runtime_error("glslang::InitializeProcess failed");
    const EShLanguage language = stage == ShaderStage::Vertex ? EShLangVertex : EShLangFragment;
    glslang::TShader shader(language);
    const char* text = source.c_str();
    shader.setStrings(&text, 1);
    shader.setEnvInput(EShSourceGlsl, language, EShClientOpenGL, 450);
    shader.setEnvClient(EShClientOpenGL, EShTargetOpenGL_450);
    shader.setEnvTarget(EShTargetSpv, EShTargetSpv_1_0);
    const auto* resources = GetDefaultResources();
    const EShMessages messages = static_cast<EShMessages>(EShMsgSpvRules | EShMsgKeepUncalled);
    if (!shader.parse(resources, 450, ECoreProfile, false, false, messages)) {
        if (diagnostics) *diagnostics = std::string(shader.getInfoLog()) + shader.getInfoDebugLog();
        return {};
    }
    glslang::TProgram program;
    program.addShader(&shader);
    if (!program.link(messages)) {
        if (diagnostics) *diagnostics = std::string(program.getInfoLog()) + program.getInfoDebugLog();
        return {};
    }
    std::vector<std::uint32_t> spirv;
    glslang::SpvOptions options;
    options.generateDebugInfo = true;
    glslang::GlslangToSpv(*program.getIntermediate(language), spirv, &options);
    if (diagnostics) diagnostics->clear();
    return spirv;
}

TranslationResult SpirvToBgfxSc(const std::vector<std::uint32_t>& spirv, ShaderStage stage) {
    if (spirv.empty()) throw std::invalid_argument("SPIR-V module is empty");
    spirv_cross::CompilerGLSL compiler(spirv);
    auto options = compiler.get_common_options();
    options.version = 330;
    options.es = false;
    options.vulkan_semantics = false;
    compiler.set_common_options(options);
    const auto resources = compiler.get_shader_resources();

    TranslationResult result;
    std::ostringstream varyings;
    std::ostringstream inputs;
    std::ostringstream outputs;
    auto addInterface = [&](const spirv_cross::Resource& resource, bool isInput) {
        const unsigned location = compiler.has_decoration(resource.id, spv::DecorationLocation)
                                      ? compiler.get_decoration(resource.id, spv::DecorationLocation) : 0;
        const std::string name = resourceName(compiler, resource);
        const std::string type = glslType(compiler.get_type(resource.type_id));
        varyings << type << " " << name << " : " << semanticFor(location) << ";\n";
        (isInput ? inputs : outputs) << name << ", ";
    };
    for (const auto& input : resources.stage_inputs) addInterface(input, true);
    for (const auto& output : resources.stage_outputs) addInterface(output, false);
    auto trimList = [](std::ostringstream& stream) {
        std::string value = stream.str();
        if (value.size() >= 2) value.resize(value.size() - 2);
        return value;
    };

    std::ostringstream source;
    source << (stage == ShaderStage::Vertex ? "$input " : "$input ") << trimList(inputs) << "\n";
    source << "$output " << trimList(outputs) << "\n";
    source << "#include <bgfx_shader.sh>\n";

    for (const auto& image : resources.sampled_images) {
        const std::string name = resourceName(compiler, image);
        const unsigned binding = compiler.has_decoration(image.id, spv::DecorationBinding)
                                     ? compiler.get_decoration(image.id, spv::DecorationBinding) : 0;
        source << "SAMPLER2D(" << name << ", " << binding << ");\n";
    }
    for (const auto& uniform : resources.uniform_buffers) {
        const std::string name = resourceName(compiler, uniform);
        const auto& type = compiler.get_type(uniform.base_type_id);
        source << "uniform " << glslType(type) << " " << name << ";\n";
    }
    for (const auto& uniform : resources.gl_plain_uniforms) {
        const std::string name = resourceName(compiler, uniform);
        const auto& type = compiler.get_type(uniform.type_id);
        source << "uniform " << glslType(type) << " " << name << ";\n";
    }
    source << "\n";
    std::string body = compiler.compile();
    body = stripGeneratedDeclarations(std::move(body), compiler, resources);
    body = rewriteMatrixConstructors(std::move(body));
    source << body;
    result.shader.source = source.str();
    result.shader.varyingDefinition = varyings.str();
    return result;
}

TranslationResult Translate(const std::string& source, ShaderStage stage,
                            std::string* diagnostics) {
    const auto preprocessed = IrisToGlsl450(source, stage);
    auto spirv = GlslToSpirv(preprocessed.source, stage, diagnostics);
    if (spirv.empty()) return {};
    auto result = SpirvToBgfxSc(spirv, stage);
    result.drawBuffers = preprocessed.drawBuffers;
    return result;
}

} // namespace iris_bgfx
