package dev.thermite.prewarm;

import java.util.*;
import java.util.regex.*;

/**
 * Minecraft-flavoured GLSL preprocessing.
 *
 * <p>Three jobs:
 *
 * <ol>
 *   <li>Resolve {@code #moj_import <namespace:path>} with canonical-path include
 *       guards. Vanilla re-imports the same file twice
 *       ({@code rendertype_end_portal.vsh} pulls {@code projection.glsl} twice);
 *       MC's own loader is idempotent, so ours must be.
 *   <li>Drop the per-file {@code #version} that every include carries, and emit
 *       exactly one at the top.
 *   <li>Merge every {@code layout(std140) uniform Block { ... }} into a single
 *       block. bgfx binds exactly one uniform buffer per shader stage, so
 *       multiple blocks cannot be preserved as-is; they have to become one.
 * </ol>
 *
 * <p>The merge keeps vanilla's member names verbatim, because GLSL allows
 * unqualified access to block members: {@code terrain.fsh} writes
 * {@code ColorModulator}, never {@code DynamicTransforms.ColorModulator}. Only
 * names that actually collide across blocks are rewritten, and only those
 * references are touched.
 */
public final class GlslPrep {

    public record UniformMember(String block, String name, String type, int offset, int size) {}

    public record Result(String source, List<UniformMember> members, int blockSize,
                         List<String> renamed) {}

    private static final Pattern IMPORT =
            Pattern.compile("^\\s*#moj_import\\s*<\\s*(?:minecraft:)?([^>]+?)\\s*>\\s*$");
    private static final Pattern UNIFORM_BLOCK =
            Pattern.compile("layout\\s*\\(\\s*std140\\s*\\)\\s*uniform\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*\\{");
    /** Instance name after the closing brace: {@code } lightmapInfo;}. */
    private static final Pattern VERSION = Pattern.compile("^\\s*#version\\b.*$");
    private static final Pattern LINE_COMMENT = Pattern.compile("//.*");
    private static final Pattern IDENT = Pattern.compile("\\b[A-Za-z_][A-Za-z0-9_]*\\b");

    /**
     * Identifiers that are legal in GLSL but are types or address-space keywords
     * in Metal Shading Language.
     *
     * <p>{@code terrain.fsh} declares {@code sampleNearest(sampler2D sampler, ...)}
     * and the parameter name survives into SPIRV-Cross output, producing
     * {@code sampler samplerSmplr} which Metal rejects. GLSL has no bare
     * {@code sampler} type (only {@code sampler2D} and friends), so a bare
     * occurrence is always a variable and can be renamed unconditionally.
     */
    private static final Set<String> MSL_RESERVED = Set.of("sampler");

    private final Map<String, String> includes;
    private final Set<String> imported = new LinkedHashSet<>();

    public GlslPrep(Map<String, String> includes) {
        this.includes = Map.copyOf(includes);
    }

    public Result transform(String source, int glslVersion) {
        String inlined = inline(source);

        // Strip the blocks, recording them in declaration order.
        List<Block> blocks = new ArrayList<>();
        String stripped = stripUniformBlocks(inlined, blocks);

        if (blocks.isEmpty()) {
            return new Result("#version " + glslVersion + "\n" + stripped, List.of(), 0, List.of());
        }

        // Vanilla never accesses members qualified, so a member name must stay
        // bare unless two blocks reuse it with different meaning.
        Map<String, Integer> nameCount = new HashMap<>();
        for (Block b : blocks) {
            for (Member m : b.members) {
                nameCount.merge(m.name, 1, Integer::sum);
            }
        }

        Map<String, String> renames = new LinkedHashMap<>();
        List<UniformMember> members = new ArrayList<>();
        StringBuilder decl = new StringBuilder("layout(std140) uniform McUniforms {\n");
        int offset = 0;
        for (Block b : blocks) {
            for (Member m : b.members) {
                String finalName = m.name;
                if (nameCount.getOrDefault(m.name, 0) > 1) {
                    finalName = Character.toLowerCase(b.name.charAt(0)) + "_" + m.name;
                    renames.put(m.name, finalName);
                }
                offset = align(offset, std140Align(m.type));
                decl.append("    ").append(m.type).append(' ').append(finalName).append(";\n");
                members.add(new UniformMember(b.name, m.name, m.type, offset, std140Size(m.type)));
                offset += std140Size(m.type);
            }
        }
        decl.append("};\n");
        int total = align(offset, 16);

        // Blocks with an instance name are addressed as `instance.member`; in the
        // merged block there is no instance, so fold that qualification away.
        String body = stripped;
        for (Block b : blocks) {
            if (b.instance != null) {
                body = body.replaceAll(
                        "\\b" + Pattern.quote(b.instance) + "\\s*\\.\\s*", "");
            }
        }
        if (!renames.isEmpty()) {
            body = substitute(body, renames);
        }
        body = deconflictMslKeywords(body);

        String out = "#version " + glslVersion + "\n" + decl + body;
        return new Result(out, members, total, new ArrayList<>(renames.values()));
    }

    /**
     * Renames bare GLSL identifiers that collide with MSL keywords. Runs on the
     * GLSL side rather than post-processing SPIRV-Cross output so the SPIR-V stays
     * consistent with the source, and so the rename shows up in the cache key.
     */
    private static String deconflictMslKeywords(String src) {
        Matcher m = IDENT.matcher(src);
        StringBuilder sb = new StringBuilder(src.length());
        while (m.find()) {
            String id = m.group();
            if (!MSL_RESERVED.contains(id)) {
                m.appendReplacement(sb, Matcher.quoteReplacement(id));
                continue;
            }
            // GLSL constructor syntax `sampler2D(...)` must survive untouched;
            // only a bare identifier in a declarator position is a problem.
            int k = m.end();
            while (k < src.length() && Character.isWhitespace(src.charAt(k))) k++;
            boolean declaration = k >= src.length() || src.charAt(k) != '(';
            m.appendReplacement(sb, Matcher.quoteReplacement(declaration ? id + "_" : id));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * Single-pass identifier substitution. Doing this with one alternation rather
     * than a sequence of {@code replaceAll} calls avoids re-rewriting a name that
     * was already rewritten into something matching a later rule.
     */
    private static String substitute(String src, Map<String, String> renames) {
        Matcher m = IDENT.matcher(src);
        StringBuilder sb = new StringBuilder(src.length());
        while (m.find()) {
            String replacement = renames.get(m.group());
            m.appendReplacement(sb, Matcher.quoteReplacement(
                    replacement != null ? replacement : m.group()));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private record Member(String name, String type) {}

    private record Block(String name, String instance, List<Member> members, String signature) {}

    private String inline(String source) {
        StringBuilder sb = new StringBuilder(source.length());
        for (String line : source.split("\r?\n", -1)) {
            Matcher m = IMPORT.matcher(line);
            if (m.matches()) {
                String rel = m.group(1).replace('\\', '/');
                if (imported.add(rel)) {
                    String inc = includes.get(rel);
                    if (inc == null) {
                        throw new IllegalStateException("#moj_import not found: " + rel);
                    }
                    sb.append(inline(inc)).append('\n');
                }
                continue;
            }
            if (VERSION.matcher(line).matches()) {
                continue;
            }
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    /**
     * Removes every uniform block declaration. Identical redeclarations (vanilla
     * declares {@code Projection} twice in end_portal) collapse to one, matching
     * what a GLSL compiler would do.
     */
    private String stripUniformBlocks(String src, List<Block> blocks) {
        StringBuilder out = new StringBuilder(src.length());
        int i = 0;
        while (i < src.length()) {
            Matcher m = UNIFORM_BLOCK.matcher(src);
            if (!m.find(i)) {
                out.append(src, i, src.length());
                break;
            }
            out.append(src, i, m.start());

            int braceStart = m.end() - 1;
            int depth = 0;
            int j = braceStart;
            for (; j < src.length(); j++) {
                char c = src.charAt(j);
                if (c == '{') {
                    depth++;
                } else if (c == '}' && --depth == 0) {
                    break;
                }
            }
            List<Member> parsed = parseMembers(src.substring(braceStart + 1, j));

            // A block may carry an instance name (`} lightmapInfo;`). When it does,
            // members are only reachable as `lightmapInfo.X`, and the block name
            // itself is not a usable qualifier. Record the instance name and let
            // the rewrite fold those accesses into the merged block.
            int k = j + 1;
            while (k < src.length() && Character.isWhitespace(src.charAt(k))) k++;
            String instance = null;
            if (k < src.length() && src.charAt(k) != ';') {
                Matcher inst = Pattern.compile("([A-Za-z_][A-Za-z0-9_]*)\\s*;").matcher(src);
                if (inst.find(k) && inst.start() == k) {
                    instance = inst.group(1);
                    k = inst.end();
                }
            } else if (k < src.length()) {
                k++;
            }

            String signature = m.group(1) + (instance == null ? "" : " " + instance) + parsed;
            boolean duplicate = blocks.stream().anyMatch(b -> b.signature.equals(signature));
            if (!duplicate) {
                blocks.add(new Block(m.group(1), instance, parsed, signature));
            }

            i = k;
        }
        return out.toString();
    }

    private static List<Member> parseMembers(String body) {
        List<Member> members = new ArrayList<>();
        for (String stmt : body.split(";")) {
            String s = LINE_COMMENT.matcher(stmt).replaceAll("").trim();
            if (s.isEmpty()) continue;
            String[] parts = s.split("\\s+");
            if (parts.length < 2) continue;
            String type = parts[0];
            String name = parts[parts.length - 1].replaceAll("\\s*\\[.*]$", "");
            if (members.stream().anyMatch(e -> e.name.equals(name))) continue;
            members.add(new Member(name, type));
        }
        return members;
    }

    static int std140Align(String type) {
        return switch (type) {
            case "mat4", "mat3", "mat3x4", "vec4", "ivec4", "uvec4",
                 "vec3", "ivec3", "uvec3" -> 16;
            case "vec2", "ivec2", "uvec2" -> 8;
            default -> 4;
        };
    }

    static int std140Size(String type) {
        return switch (type) {
            case "mat4" -> 64;
            case "mat3", "mat3x4" -> 48;
            case "vec4", "ivec4", "uvec4" -> 16;
            case "vec3", "ivec3", "uvec3" -> 12;
            case "vec2", "ivec2", "uvec2" -> 8;
            default -> 4;
        };
    }

    private static int align(int v, int a) {
        return (v + a - 1) / a * a;
    }
}
