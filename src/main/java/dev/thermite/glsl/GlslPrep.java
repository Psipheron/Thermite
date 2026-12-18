package dev.thermite.glsl;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns Minecraft's GLSL into GLSL that SDL_GPU's shader path accepts.
 *
 * <p>Minecraft's shaders are written for OpenGL and link by <em>name</em>: a
 * vertex stage declares {@code out vec4 vertexColor;} and its fragment stage
 * declares {@code in vec4 vertexColor;}, and GL matches them. Vulkan-style
 * SPIR-V — which is what {@link dev.thermite.sdl.SdlGpuShaderCompiler} produces
 * and SDL_shadercross consumes — links by <em>location</em>, and
 * SDL_shadercross additionally requires a descriptor set on every resource,
 * with SDL_GPU reserving the numbers. Both facts force a rewrite before
 * compilation, and this class is that rewrite.
 *
 * <p>What it does, in order:
 *
 * <ol>
 *   <li><b>Inlines {@code #moj_import}.</b> Vanilla pulls shared code out of
 *       {@code shaders/include/}; {@code rendertype_end_portal.vsh} imports the
 *       same file twice, so imports are guarded by canonical path, exactly as
 *       Minecraft's own loader is.</li>
 *   <li><b>Rewrites {@code #version} to 450 core.</b> Vanilla ships 330; the
 *       descriptor-set syntax needs 450, and every include carries its own
 *       {@code #version} line that has to go.</li>
 *   <li><b>Assigns locations to attributes and varyings.</b> Vertex ins get
 *       0..n-1 in declaration order, which is also the order of Minecraft's
 *       vertex format elements. Varyings get one location per <em>name</em>,
 *       shared between the pair, so the two stages cannot disagree.</li>
 *   <li><b>Assigns fragment outputs</b> 0..m-1, one per colour attachment.</li>
 *   <li><b>Binds resources where SDL_GPU wants them.</b> Uniform blocks go in
 *       set 1 at binding 0..n-1 (SDL_GPU's Metal backend turns binding N into
 *       MSL {@code buffer(N)}, which is what {@code pushVertexUniformData(N)}
 *       fills); samplers go in set 2 at binding 0..n-1 ({@code texture(N)} /
 *       {@code sampler(N)}, which {@code bindFragmentSamplers(N)} fills).</li>
 *   <li><b>Renames identifiers the other backends spell differently.</b> Two
 *       kinds: builtins that Vulkan GLSL spells differently ({@code gl_VertexID}
 *       is {@code gl_VertexIndex}; the GL name is a flat error there), and names
 *       Metal reserves ({@code terrain.fsh} declares a parameter called
 *       {@code sampler}, which SPIRV-Cross would emit into MSL as {@code sampler
 *       samplerSmplr}).</li>
 * </ol>
 *
 * <p>What it deliberately does not do: merge uniform blocks (vanilla already
 * has one to two std140 blocks per stage, and SDL_GPU supports multiple uniform
 * buffers), rewrite {@code texture2D} to {@code texture} (vanilla has used
 * {@code texture} since 1.17), or touch anything inside function bodies except
 * the reserved-identifier rename. The smaller the surface, the easier it is to
 * see what a failing shader actually failed on.
 */
public final class GlslPrep {

    /** GLSL version the output is written for. */
    public static final int OUTPUT_VERSION = 450;

    /** Descriptor set SDL_GPU reserves for uniform buffers (or 3). */
    public static final int UNIFORM_SET = 1;
    /** Descriptor set SDL_GPU reserves for textures and samplers (or 0). */
    public static final int SAMPLER_SET = 2;

    /** One stage's resource bindings, in binding order. */
    public record Stage(String source, List<String> uniformBlocks, List<String> samplers) {}

    /**
     * A prepared vertex/fragment pair.
     *
     * @param attributes vertex input names, index = attribute location
     * @param varyings   varying name to location, for both stages
     */
    public record Prepared(String vertex, String fragment,
                           List<String> attributes,
                           Map<String, Integer> varyings,
                           Stage vertexStage, Stage fragmentStage) {}

    private static final Pattern IMPORT = Pattern.compile(
            "(?m)^[ \\t]*#moj_import[ \\t]*[<\"](?:minecraft:)?([^>\"]+)[>\"][ \\t]*(?://.*)?$");
    private static final Pattern VERSION = Pattern.compile("(?m)^[ \\t]*#version\\b.*$");

    /** A file-scope, single-line {@code [qualifier] in|out type name;}. */
    private static final Pattern IO_DECL = Pattern.compile(
            "(?m)^([ \\t]*)((?:flat|smooth|noperspective)[ \\t]+)?"
                    + "(in|out)[ \\t]+([A-Za-z_][A-Za-z0-9_]*)[ \\t]+"
                    + "([A-Za-z_][A-Za-z0-9_]*)[ \\t]*;");

    private static final Pattern UNIFORM_BLOCK = Pattern.compile(
            "(?m)^([ \\t]*)layout[ \\t]*\\([ \\t]*std140[ \\t]*\\)[ \\t]*"
                    + "uniform[ \\t]+([A-Za-z_][A-Za-z0-9_]*)[ \\t]*\\{");

    private static final Pattern SAMPLER = Pattern.compile(
            "(?m)^([ \\t]*)uniform[ \\t]+"
                    + "((?:i|u)?sampler[A-Za-z0-9]*)[ \\t]+([A-Za-z_][A-Za-z0-9_]*)[ \\t]*;");

    /**
     * Identifiers Metal reserves. GLSL has no bare {@code sampler} type — only
     * {@code sampler2D} and friends — so a bare occurrence is always a variable
     * or parameter and can be renamed unconditionally. {@code \b} keeps
     * {@code sampler2D} out of it.
     */
    private static final Map<String, String> MSL_RESERVED = Map.of("sampler", "sampler_");

    /**
     * GLSL builtins whose Vulkan spelling differs. Vulkan GLSL has no
     * {@code gl_VertexID}; the same value is {@code gl_VertexIndex}. Vanilla
     * uses it in {@code rendertype_lines.vsh} and {@code rendertype_clouds.vsh},
     * where glslang rejects it outright under Vulkan semantics.
     */
    private static final Map<String, String> VULKAN_BUILTIN_RENAMES = Map.of(
            "gl_VertexID", "gl_VertexIndex",
            "gl_InstanceID", "gl_InstanceIndex");

    private GlslPrep() {}

    /**
     * Prepares a linked pair. Both stages are rewritten together because their
     * varying locations have to agree; there is no useful single-stage result.
     *
     * @param vertex      vertex shader source, with any {@code #version}
     * @param fragment    fragment shader source
     * @param includes    include body by path, keyed as written after
     *                    {@code minecraft:} (e.g. {@code fog.glsl})
     * @throws IllegalArgumentException if the file imports something absent from
     *                                  {@code includes}
     */
    public static Prepared prepare(String vertex, String fragment, Map<String, String> includes) {
        String v = inline(vertex, includes);
        String f = inline(fragment, includes);

        // Varyings are named by the vertex stage's outputs; a fragment input the
        // vertex stage does not declare is still given a location, because the
        // pair is invalid anyway and a silent failure is worse than a loud one.
        LinkedHashSet<String> varyingNames = new LinkedHashSet<>(declaredNames(v, "out"));
        varyingNames.addAll(declaredNames(f, "in"));
        Map<String, Integer> varyings = new LinkedHashMap<>();
        for (String name : varyingNames) {
            varyings.put(name, varyings.size());
        }

        List<String> attributes = declaredNames(v, "in");

        Stage vStage = rewriteStage(v, "in", indexOf(attributes), "out", varyings);
        Stage fStage = rewriteStage(f, "in", varyings, "out", indexOf(declaredNames(f, "out")));
        return new Prepared(vStage.source(), fStage.source(), List.copyOf(attributes),
                Map.copyOf(varyings), vStage, fStage);
    }

    /** {@code name -> 0..n-1}, in declaration order. */
    private static Map<String, Integer> indexOf(List<String> names) {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (String name : names) {
            out.put(name, out.size());
        }
        return out;
    }

    /** Recursively inlines {@code #moj_import}, once per canonical path. */
    private static String inline(String source, Map<String, String> includes) {
        return inline(source, includes, new LinkedHashSet<>());
    }

    private static String inline(String source, Map<String, String> includes, Set<String> imported) {
        Matcher m = IMPORT.matcher(source);
        StringBuilder sb = new StringBuilder(source.length());
        while (m.find()) {
            String path = m.group(1);
            String replacement = "";
            if (imported.add(path)) {
                String body = includes.get(path);
                if (body == null) {
                    throw new IllegalArgumentException(
                            "#moj_import <" + path + "> but no such include was supplied; "
                                    + "known: " + includes.keySet());
                }
                replacement = inline(body, includes, imported);
            }
            // An already-imported file contributes nothing; MC's loader is
            // idempotent and so is this.
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement + "\n"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** Names declared as {@code dir} at file scope, in source order, de-duplicated. */
    private static List<String> declaredNames(String source, String dir) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        Matcher m = IO_DECL.matcher(source);
        while (m.find()) {
            if (m.group(3).equals(dir)) {
                names.add(m.group(5));
            }
        }
        return new ArrayList<>(names);
    }

    /**
     * Applies locations to one direction of I/O, binds resources, strips
     * {@code #version}, renames reserved identifiers, and prefixes the output
     * version.
     */
    private static Stage rewriteStage(String source, String inDir, Map<String, Integer> inLocations,
                                      String outDir, Map<String, Integer> outLocations) {
        String body = assignLocations(source, inDir, inLocations);
        body = assignLocations(body, outDir, outLocations);

        List<String> blocks = new ArrayList<>();
        body = bindUniformBlocks(body, blocks);
        List<String> samplers = new ArrayList<>();
        body = bindSamplers(body, samplers);

        body = renameReservedIdentifiers(body);
        body = VERSION.matcher(body).replaceAll("");
        // Collapse the blank line left where #version used to be, then emit ours.
        body = body.stripLeading();
        return new Stage("#version " + OUTPUT_VERSION + " core\n" + body, List.copyOf(blocks),
                List.copyOf(samplers));
    }

    /** Adds {@code layout(location = N)} to declarations in one direction. */
    private static String assignLocations(String source, String dir, Map<String, Integer> locations) {
        Matcher m = IO_DECL.matcher(source);
        StringBuilder sb = new StringBuilder(source.length());
        while (m.find()) {
            if (!m.group(3).equals(dir)) {
                continue;
            }
            String name = m.group(5);
            Integer location = locations.get(name);
            if (location == null) {
                // Not something this pass knows about; leave it alone so the
                // compiler's own error names the real problem.
                continue;
            }
            String qualifier = m.group(2) == null ? "" : m.group(2).strip() + " ";
            m.appendReplacement(sb, Matcher.quoteReplacement(
                    m.group(1) + "layout(location = " + location + ") " + qualifier
                            + dir + " " + m.group(4) + " " + name + ";"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** Gives each uniform block a binding in {@link #UNIFORM_SET}, in source order. */
    private static String bindUniformBlocks(String source, List<String> blocksOut) {
        Matcher m = UNIFORM_BLOCK.matcher(source);
        StringBuilder sb = new StringBuilder(source.length());
        while (m.find()) {
            int binding = blocksOut.size();
            blocksOut.add(m.group(2));
            m.appendReplacement(sb, Matcher.quoteReplacement(
                    m.group(1) + "layout(std140, set = " + UNIFORM_SET + ", binding = " + binding
                            + ") uniform " + m.group(2) + " {"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** Gives each sampler a binding in {@link #SAMPLER_SET}, in source order. */
    private static String bindSamplers(String source, List<String> samplersOut) {
        Matcher m = SAMPLER.matcher(source);
        StringBuilder sb = new StringBuilder(source.length());
        while (m.find()) {
            int binding = samplersOut.size();
            samplersOut.add(m.group(3));
            m.appendReplacement(sb, Matcher.quoteReplacement(
                    m.group(1) + "layout(set = " + SAMPLER_SET + ", binding = " + binding
                            + ") uniform " + m.group(2) + " " + m.group(3) + ";"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String renameReservedIdentifiers(String source) {
        String out = source;
        for (Map.Entry<String, String> e : VULKAN_BUILTIN_RENAMES.entrySet()) {
            out = out.replaceAll("\\b" + Pattern.quote(e.getKey()) + "\\b", e.getValue());
        }
        for (Map.Entry<String, String> e : MSL_RESERVED.entrySet()) {
            out = out.replaceAll("\\b" + Pattern.quote(e.getKey()) + "\\b", e.getValue());
        }
        return out;
    }
}
