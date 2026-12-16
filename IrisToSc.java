import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/**
 * Java 21 single-file prototype: Iris GLSL -> bgfx .sc transpiler.
 *
 * Run directly without compiling:
 *   java IrisToSc.java <shader_pack_root> <shader_file.vsh|.fsh> <out_dir>
 *
 * Pipeline:
 *   1. Iris Pre-Pass: Extracts DRAWBUFFERS/RENDERTARGETS metadata, resolves root-relative
 *      #include "/lib/..." directives, and normalizes #version for glslang.
 *   2. Macro Expansion: Runs `glslangValidator -E` to expand complex macros & #ifs.
 *   3. bgfx .sc Rewriter: Emits .sc and varying.def.sc.
 */
public class IrisToSc {

    record Varying(String type, String name, String semantic) {}

    record PrepassResult(
        String expandedSource,
        String drawBuffers,
        String renderTargets,
        Set<Path> includedFiles
    ) {}

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("Usage: java IrisToSc.java <packRootDir> <shaderFile> <outDir>");
            System.exit(1);
        }

        Path packRoot = Path.of(args[0]).toAbsolutePath().normalize();
        Path shaderFile = Path.of(args[1]).toAbsolutePath().normalize();
        Path outDir = Path.of(args[2]).toAbsolutePath().normalize();
        Files.createDirectories(outDir);

        String fileName = shaderFile.getFileName().toString();
        boolean isVertex = fileName.endsWith(".vsh") || fileName.endsWith(".vert");
        String stageFlag = isVertex ? "vert" : "frag";

        // Step 1: Iris Pre-Pass (Metadata extraction + recursive #include resolution)
        PrepassResult prepass = runIrisPrepass(packRoot, shaderFile);

        // Step 2: Preprocess with glslangValidator -E
        String preprocessedGlsl = runGlslangPreprocess(prepass.expandedSource(), stageFlag);

        // Step 3: Rewrite to bgfx .sc + varying.def.sc
        rewriteToBgfxSc(preprocessedGlsl, prepass, isVertex, fileName, outDir);
    }

    static PrepassResult runIrisPrepass(Path packRoot, Path entryFile) throws IOException {
        Set<Path> visited = new LinkedHashSet<>();
        List<String> drawBuffersList = new ArrayList<>();
        List<String> renderTargetsList = new ArrayList<>();

        String resolved = resolveIncludesRecursive(
            packRoot, entryFile, visited, drawBuffersList, renderTargetsList
        );

        String drawBuffers = drawBuffersList.isEmpty() ? "" : drawBuffersList.getLast();
        String renderTargets = renderTargetsList.isEmpty() ? "" : renderTargetsList.getLast();
        return new PrepassResult(resolved, drawBuffers, renderTargets, visited);
    }

    private static String resolveIncludesRecursive(
        Path packRoot,
        Path currentFile,
        Set<Path> visited,
        List<String> drawBuffersList,
        List<String> renderTargetsList
    ) throws IOException {
        Path normalized = currentFile.toAbsolutePath().normalize();
        if (!visited.add(normalized)) {
            return "// [IrisToSc] Skipped duplicate include: " + packRoot.relativize(normalized) + "\n";
        }

        List<String> lines = Files.readAllLines(normalized);
        StringBuilder out = new StringBuilder();

        Pattern includePattern = Pattern.compile("^\\s*#include\\s+\"([^\"]+)\"");
        Pattern drawBuffersPattern = Pattern.compile("/\\*\\s*DRAWBUFFERS:([0-9A-Za-z]+)\\s*\\*/");
        Pattern renderTargetsPattern = Pattern.compile("/\\*\\s*RENDERTARGETS:([0-9,\\s]+)\\s*\\*/");
        Pattern versionPattern = Pattern.compile("^\\s*#version\\s+(\\d+)(?:\\s+(\\w+))?");

        for (String line : lines) {
            Matcher dbMatch = drawBuffersPattern.matcher(line);
            if (dbMatch.find()) {
                drawBuffersList.add(dbMatch.group(1));
            }

            Matcher rtMatch = renderTargetsPattern.matcher(line);
            if (rtMatch.find()) {
                renderTargetsList.add(rtMatch.group(1).replaceAll("\\s+", ""));
            }

            // Bump legacy #version 120/130 to 330 compatibility so glslang accepts legacy + modern constructs
            Matcher verMatch = versionPattern.matcher(line);
            if (verMatch.find()) {
                int ver = Integer.parseInt(verMatch.group(1));
                if (ver < 330) {
                    out.append("#version 330 compatibility\n");
                    continue;
                }
            }

            Matcher incMatch = includePattern.matcher(line);
            if (incMatch.find()) {
                String rawPath = incMatch.group(1);
                Path target = rawPath.startsWith("/")
                    ? packRoot.resolve(rawPath.substring(1))
                    : normalized.getParent().resolve(rawPath);

                if (Files.exists(target)) {
                    out.append("// --- begin include: ").append(rawPath).append(" ---\n");
                    out.append(resolveIncludesRecursive(
                        packRoot, target, visited, drawBuffersList, renderTargetsList
                    ));
                    out.append("// --- end include: ").append(rawPath).append(" ---\n");
                } else {
                    out.append("// [IrisToSc WARNING] Missing include: ").append(rawPath).append("\n");
                }
                continue;
            }

            out.append(line).append("\n");
        }

        return out.toString();
    }

    static String runGlslangPreprocess(String source, String stageFlag)
        throws IOException, InterruptedException {
        Path tempDir = Files.createTempDirectory("iristosc_");
        Path tempInput = tempDir.resolve("shader." + stageFlag);
        Files.writeString(tempInput, source);

        try {
            ProcessBuilder pb = new ProcessBuilder(
                "glslangValidator",
                "-E",
                "-S", stageFlag,
                tempInput.toString()
            );
            pb.redirectErrorStream(false);
            Process process = pb.start();

            String stdout = new String(process.getInputStream().readAllBytes());
            String stderr = new String(process.getErrorStream().readAllBytes());
            int exitCode = process.waitFor();

            if (exitCode != 0) {
                throw new RuntimeException(
                    "glslangValidator -E failed (exit " + exitCode + "):\n" + stderr
                );
            }
            return stdout;
        } finally {
            Files.deleteIfExists(tempInput);
            Files.deleteIfExists(tempDir);
        }
    }

    static void rewriteToBgfxSc(
        String glsl,
        PrepassResult prepass,
        boolean isVertex,
        String origFileName,
        Path outDir
    ) throws IOException {
        List<Varying> inputs = new ArrayList<>();
        List<Varying> outputs = new ArrayList<>();
        List<String> samplerDecls = new ArrayList<>();
        List<String> bodyLines = new ArrayList<>();

        int samplerSlot = 0;
        int texcoordIdx = 0;

        Pattern ioPattern = Pattern.compile(
            "^\\s*(?:layout\\s*\\([^)]*\\)\\s*)?(attribute|varying|in|out)\\s+(\\w+)\\s+(\\w+)\\s*;"
        );
        Pattern samplerPattern = Pattern.compile(
            "^\\s*(?:layout\\s*\\([^)]*\\)\\s*)?uniform\\s+(sampler2D|sampler2DShadow|sampler3D|samplerCube)\\s+(\\w+)\\s*;"
        );

        for (String line : glsl.lines().toList()) {
            String trimmed = line.trim();

            // Strip preprocessor line markers & version directives emitted by glslang -E
            if (trimmed.startsWith("#line") || trimmed.startsWith("#version") || trimmed.startsWith("#extension")) {
                continue;
            }

            Matcher ioMatch = ioPattern.matcher(trimmed);
            if (ioMatch.find()) {
                String qualifier = ioMatch.group(1);
                String type = ioMatch.group(2);
                String name = ioMatch.group(3);

                boolean isIn = qualifier.equals("attribute") || qualifier.equals("in");
                if (!isVertex && !isIn) {
                    // Fragment shader 'out vec4 fragColor;' -> map to gl_FragColor or gl_FragData[0]
                    bodyLines.add("// Mapped fragment output '" + name + "' to gl_FragColor");
                    continue;
                }

                String prefix = (isVertex && isIn) ? "a_" : "v_";
                String mappedName = name.startsWith(prefix) ? name : prefix + name;
                String semantic = inferSemantic(name, isVertex && isIn, texcoordIdx++);

                Varying v = new Varying(type, mappedName, semantic);
                if (isIn) {
                    inputs.add(v);
                } else {
                    outputs.add(v);
                }
                continue;
            }

            Matcher sampMatch = samplerPattern.matcher(trimmed);
            if (sampMatch.find()) {
                String samplerType = sampMatch.group(1);
                String samplerName = sampMatch.group(2);
                String macro = switch (samplerType) {
                    case "sampler2DShadow" -> "SAMPLER2DSHADOW";
                    case "sampler3D" -> "SAMPLER3D";
                    case "samplerCube" -> "SAMPLERCUBE";
                    default -> "SAMPLER2D";
                };
                samplerDecls.add(macro + "(" + samplerName + ", " + samplerSlot + ");");
                samplerSlot++;
                continue;
            }

            bodyLines.add(line);
        }

        // Ensure default Iris vertex inputs if legacy gl_Vertex / gl_MultiTexCoord0 are referenced
        String rawBody = String.join("\n", bodyLines);
        if (isVertex) {
            if (rawBody.contains("gl_Vertex") && inputs.stream().noneMatch(v -> v.name().equals("a_position"))) {
                inputs.addFirst(new Varying("vec3", "a_position", "POSITION"));
            }
            if (rawBody.contains("gl_MultiTexCoord0") && inputs.stream().noneMatch(v -> v.name().equals("a_texcoord0"))) {
                inputs.add(new Varying("vec2", "a_texcoord0", "TEXCOORD0"));
            }
            if (rawBody.contains("gl_Color") && inputs.stream().noneMatch(v -> v.name().equals("a_color0"))) {
                inputs.add(new Varying("vec4", "a_color0", "COLOR0"));
            }
        }

        String rewrittenBody = rewriteBuiltinsAndCalls(rawBody, inputs, outputs);

        // Assemble .sc output
        StringBuilder sc = new StringBuilder();
        if (!prepass.drawBuffers().isEmpty()) {
            sc.append("// Iris DRAWBUFFERS: ").append(prepass.drawBuffers()).append("\n");
        }
        if (!prepass.renderTargets().isEmpty()) {
            sc.append("// Iris RENDERTARGETS: ").append(prepass.renderTargets()).append("\n");
        }
        if (!inputs.isEmpty()) {
            sc.append("$input ").append(String.join(", ", inputs.stream().map(Varying::name).toList())).append("\n");
        }
        if (!outputs.isEmpty()) {
            sc.append("$output ").append(String.join(", ", outputs.stream().map(Varying::name).toList())).append("\n");
        }
        sc.append("#include <bgfx_shader.sh>\n\n");

        for (String s : samplerDecls) {
            sc.append(s).append("\n");
        }
        if (!samplerDecls.isEmpty()) {
            sc.append("\n");
        }
        sc.append(rewrittenBody.strip()).append("\n");

        // Assemble varying.def.sc
        StringBuilder varyingDef = new StringBuilder();
        for (Varying v : inputs) {
            varyingDef.append(v.type()).append(" ").append(v.name()).append(" : ").append(v.semantic()).append(";\n");
        }
        for (Varying v : outputs) {
            varyingDef.append(v.type()).append(" ").append(v.name()).append(" : ").append(v.semantic()).append(";\n");
        }

        String stem = origFileName.replaceFirst("\\.[^.]+$", "");
        String prefix = isVertex ? "vs_" : "fs_";
        Path scOut = outDir.resolve(prefix + stem + ".sc");
        Path varyingOut = outDir.resolve("varying.def.sc");

        Files.writeString(scOut, sc.toString());
        Files.writeString(varyingOut, varyingDef.toString());

        System.out.println("Generated: " + scOut);
        System.out.println("Generated: " + varyingOut);
    }

    private static String rewriteBuiltinsAndCalls(
        String body,
        List<Varying> inputs,
        List<Varying> outputs
    ) {
        String out = body;

        // Rename declared varyings/attributes to their a_/v_ bgfx names
        List<Varying> allVaryings = new ArrayList<>();
        allVaryings.addAll(inputs);
        allVaryings.addAll(outputs);
        for (Varying v : allVaryings) {
            String orig = v.name().substring(2);
            if (!orig.isEmpty()) {
                out = out.replaceAll("\\b" + Pattern.quote(orig) + "\\b", v.name());
            }
        }

        // Legacy OpenGL / Iris built-ins -> bgfx equivalents
        out = out.replaceAll("\\bgl_Vertex\\b", "vec4(a_position, 1.0)");
        out = out.replaceAll("\\bgl_MultiTexCoord0\\b", "vec4(a_texcoord0, 0.0, 1.0)");
        out = out.replaceAll("\\bgl_Color\\b", "a_color0");
        out = out.replaceAll("\\bgl_ModelViewProjectionMatrix\\b", "u_modelViewProj");
        out = out.replaceAll("\\bgl_ModelViewMatrix\\b", "u_modelView");
        out = out.replaceAll("\\bgl_ProjectionMatrix\\b", "u_proj");
        out = out.replaceAll("\\bftransform\\s*\\(\\s*\\)", "mul(u_modelViewProj, vec4(a_position, 1.0))");

        // Modern GLSL texture() -> bgfx texture2D()
        out = out.replaceAll("\\btexture\\s*\\(", "texture2D(");
        out = out.replaceAll("\\btextureLod\\s*\\(", "texture2DLod(");

        return out;
    }

    private static String inferSemantic(String name, boolean isVertexIn, int index) {
        String lower = name.toLowerCase();
        if (isVertexIn) {
            if (lower.contains("pos") || lower.contains("vertex")) return "POSITION";
            if (lower.contains("norm")) return "NORMAL";
            if (lower.contains("tan")) return "TANGENT";
            if (lower.contains("col")) return "COLOR0";
        }
        return "TEXCOORD" + index;
    }
}
