#include "IrisBgfxTranslator.h"

#include <filesystem>
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>

namespace fs = std::filesystem;

static std::string readFile(const fs::path& path) {
    std::ifstream input(path, std::ios::binary);
    if (!input) throw std::runtime_error("Cannot read " + path.string());
    return std::string(std::istreambuf_iterator<char>(input), {});
}

static void writeFile(const fs::path& path, const std::string& contents) {
    std::ofstream output(path, std::ios::binary);
    if (!output) throw std::runtime_error("Cannot write " + path.string());
    output << contents;
}

static std::string quote(const std::string& value) {
#ifdef _WIN32
    return "\"" + value + "\"";
#else
    std::string result = "'";
    for (char c : value) result += c == '\'' ? "'\\''" : std::string(1, c);
    return result + "'";
#endif
}

static int runShaderc(const std::string& shaderc, const std::string& include,
                      const fs::path& source, const fs::path& output,
                      const fs::path& varying, const std::string& type,
                      const std::string& profile, const std::string& platform,
                      const fs::path& log) {
    const std::string command = quote(shaderc) + " -f " + quote(source.string()) +
        " -o " + quote(output.string()) + " --type " + type + " -p " + profile +
        " --platform " + platform + " --varyingdef " + quote(varying.string()) +
        " -i " + quote(include) + " > " + quote(log.string()) + " 2>&1";
    std::cout << "\n$ " << command << "\n";
    const int status = std::system(command.c_str());
    const std::string outputLog = readFile(log);
    std::cout << outputLog;
    if (status != 0 || !fs::exists(output) || fs::file_size(output) == 0) {
        std::cerr << "shaderc failed (status " << status << ") for profile " << profile << "\n";
        return 1;
    }
    return 0;
}

int main(int argc, char** argv) {
    try {
        std::string shaderc, include;
        fs::path outputDir = "generated";
        for (int i = 1; i < argc; ++i) {
            const std::string arg = argv[i];
            if (arg == "--shaderc" && i + 1 < argc) shaderc = argv[++i];
            else if (arg == "--include" && i + 1 < argc) include = argv[++i];
            else if (arg == "--output-dir" && i + 1 < argc) outputDir = argv[++i];
            else throw std::runtime_error("Unknown or incomplete argument: " + arg);
        }
        if (shaderc.empty() || include.empty()) {
            std::cerr << "Usage: test_iris_translator --shaderc PATH --include BGFX_SRC_DIR "
                         "[--output-dir DIR]\n";
            return 2;
        }
        fs::create_directories(outputDir);
        const fs::path samples = fs::path(__FILE__).parent_path() / "samples";
        std::string diagnostics;
        const auto vertex = iris_bgfx::Translate(readFile(samples / "gbuffers_basic.vsh"),
                                                  iris_bgfx::ShaderStage::Vertex, &diagnostics);
        if (vertex.shader.source.empty()) throw std::runtime_error("Vertex compilation failed:\n" + diagnostics);
        const auto fragment = iris_bgfx::Translate(readFile(samples / "gbuffers_basic.fsh"),
                                                    iris_bgfx::ShaderStage::Fragment, &diagnostics);
        if (fragment.shader.source.empty()) throw std::runtime_error("Fragment compilation failed:\n" + diagnostics);

        // The pair should share one definition; fragment reflection names are the
        // canonical user varyings for this example and include the vertex fields.
        const std::string varying = fragment.shader.varyingDefinition.empty()
                                        ? vertex.shader.varyingDefinition
                                        : fragment.shader.varyingDefinition;
        const fs::path varyingPath = outputDir / "varying.def.sc";
        const fs::path vertexPath = outputDir / "vs_gbuffers_basic.sc";
        const fs::path fragmentPath = outputDir / "fs_gbuffers_basic.sc";
        writeFile(varyingPath, varying);
        writeFile(vertexPath, vertex.shader.source);
        writeFile(fragmentPath, fragment.shader.source);
        std::cout << "--- varying.def.sc ---\n" << readFile(varyingPath)
                  << "--- vs_gbuffers_basic.sc ---\n" << readFile(vertexPath)
                  << "--- fs_gbuffers_basic.sc ---\n" << readFile(fragmentPath)
                  << "DRAWBUFFERS: " << fragment.drawBuffers << "\n";

        int failed = 0;
        const std::vector<std::string> profiles = {"metal", "spirv"};
        for (const auto& profile : profiles) {
            const std::string platform = profile == "metal" ? "osx" : "linux";
            failed |= runShaderc(shaderc, include, vertexPath,
                outputDir / ("vs_gbuffers_basic_" + profile + ".bin"), varyingPath,
                "vertex", profile, platform, outputDir / ("vs_" + profile + ".log"));
            failed |= runShaderc(shaderc, include, fragmentPath,
                outputDir / ("fs_gbuffers_basic_" + profile + ".bin"), varyingPath,
                "fragment", profile, platform, outputDir / ("fs_" + profile + ".log"));
        }
#ifdef _WIN32
        failed |= runShaderc(shaderc, include, vertexPath,
            outputDir / "vs_gbuffers_basic_s_5_0.bin", varyingPath,
            "vertex", "s_5_0", "windows", outputDir / "vs_s_5_0.log");
        failed |= runShaderc(shaderc, include, fragmentPath,
            outputDir / "fs_gbuffers_basic_s_5_0.bin", varyingPath,
            "fragment", "s_5_0", "windows", outputDir / "fs_s_5_0.log");
#endif
        return failed ? 1 : 0;
    } catch (const std::exception& error) {
        std::cerr << error.what() << '\n';
        return 1;
    }
}
