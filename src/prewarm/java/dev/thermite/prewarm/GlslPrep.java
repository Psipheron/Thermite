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
     * A loose file-scope uniform: {@code uniform mat4 projectionMatrix;} and
     * friends, with an optional initialiser.
     *
     * <p>Deliberately excludes samplers, images, atomics and {@code bool}. None of
     * those may be a std140 block member (and {@code bool} is a different size in
     * std140 than in a plain uniform), so they stay where they are and keep their
     * own bindings.
     */
    private static final Pattern LOOSE_UNIFORM = Pattern.compile(
            "(?m)^[ \\t]*uniform[ \\t]+"
                    + "((?:lowp|mediump|highp)[ \\t]+)?"
                    + "([A-Za-z_][A-Za-z0-9_]*)[ \\t]+([A-Za-z_][A-Za-z0-9_]*)"
                    + "[ \\t]*(?:=[^;]+)?;");

    /**
     * True for a type that cannot be a std140 block member.
     *
     * <p>Samplers, images and atomics are opaque handles, not data. {@code bool} is
     * excluded too: its std140 layout differs from a plain uniform's, and the pack
     * only has three of them, so leaving them loose costs nothing.
     *
     * <p>Matched on the substring rather than a prefix: {@code usampler3D} begins
     * with {@code u}, and matching a leading {@code sampler} silently let it
     * through into the block.
     */
    private static boolean isBlockableUniformType(String type, String precision) {
        if (precision != null && !precision.isBlank()) return false;
        if (type.equals("bool") || type.equals("void")) return false;
        return !(type.contains("sampler") || type.contains("image") || type.contains("atomic"));
    }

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

    /**
     * Assigns an explicit {@code layout(location = N)} to inter-stage varyings,
     * keyed off a stable attribute of the varying's name.
     *
     * <p>This exists because of how the two linking models differ. Vanilla's GLSL
     * pairs varyings <em>by name</em>: a vertex shader may declare
     * {@code out float fAnimationProgress; out vec2 texCoord0;} in that order,
     * while its fragment shader declares only {@code in vec2 texCoord0;}. GL
     * matches them by identifier, so the fragment stage simply reads the vertex
     * stage's second output.
     *
     * <p>SPIR-V (and therefore Metal) links by <em>location</em>. glslang numbers
     * vertex outputs in declaration order and fragment inputs in declaration
     * order independently, so with the example above the vertex stage writes
     * {@code texCoord0} to {@code location 1} while the fragment stage reads
     * {@code location 0} — which holds a {@code float}. Metal rejects the pairing
     * outright ("Fragment input(s) 'user(locn0)' mismatching vertex shader output
     * type(s) or not written by vertex shader") and bgfx then skips every draw
     * using the program.
     *
     * <p>That is not a corner case: {@code animate_sprite_blit} is how vanilla
     * fills the GUI <em>and every sprite atlas</em>, so a rejected pairing leaves
     * the whole atlas black and every button, sprite and panorama drawn from it
     * renders black — while standalone textures uploaded directly still appear.
     *
     * <h2>Collisions</h2>
     *
     * <p>Naming the location from a hash of the identifier makes the assignment
     * independent of which varyings a given stage happens to declare, so any
     * vertex/fragment pair that agrees on names agrees on locations. But a hash
     * into a small space collides: over a shader pack, {@code texCoord} and
     * {@code glColor} both land on 14, and glslang rejects the program with
     * "overlapping use of location 14". This affected 19 of Complementary's 36
     * fragment stages.
     *
     * <p>Resolution is positional, and only between names actually present in
     * this one stage: an earlier name keeps its slot, a later one takes the next
     * free slot. Two stages that declare the same names in different orders would
     * therefore disagree — but that cannot happen for a linked pair, because the
     * fragment stage's inputs are a subset of the vertex stage's outputs and Iris
     * packs keep both in one file, in one order.
     *
     * <h2>Declarations this must not touch</h2>
     *
     * <p>Vertex-stage {@code in}s are attributes, whose locations bgfx derives
     * from the shader and pairs with its own {@code VertexLayout} offsets.
     * Reassigning them by name hash desynchronises that pairing and drops every
     * attribute, so they are left to glslang's {@code auto_map_locations}. The
     * same applies to fragment {@code out}s, which are attachments.
     *
     * <h2>Attributes in the fragment stage</h2>
     *
     * <p>The "own stage" rule above is not sufficient on its own, because a pack
     * hands this method <em>both</em> stages in one file: the transpiler injects
     * attribute declarations for the vertex stage but places them outside the
     * {@code #ifdef} branches, so the fragment stage's text carries them too
     * ({@code in vec2 a_texcoord0;}, {@code in vec4 mc_Entity;}, …). Those are
     * not varyings, but they match the fragment {@code in} pattern and so
     * consumed slots from the same probe map.
     *
     * <p>That pushed every real varying off the slot the vertex stage had chosen:
     * measured on Complementary's {@code gbuffers_terrain}, the vertex stage wrote
     * {@code lmCoord} at 4, {@code normal} at 7 and {@code glColorRaw} at 11,
     * while the fragment stage — after the five injected attributes took 4–7 and
     * 11 — read them at 8, 12 and 15. Metal rejects that pairing outright
     * ("Fragment input(s) `user(locn8),user(locn12),user(locn15)` mismatching
     * vertex shader output type(s) or not written by vertex shader"),
     * {@code newRenderPipelineStateWithDescriptor} returns nil, and bgfx drops
     * every draw that uses the program. The terrain simply does not appear.
     *
     * <p>So attribute-named inputs are excluded here in both stages, exactly as
     * the vertex stage already excluded them. With them gone the two stages
     * probe the same name sequence and agree again. Vanilla is unaffected: it
     * never declares an {@code a_}/{@code mc_}/{@code at_} input, so the test
     * never fires.
     */
    private static String assignVaryingLocations(String src, boolean vertexStage) {
        // Only the stage's *output side* carries inter-stage varyings: vertex
        // outputs feed the fragment stage, fragment inputs receive them. The other
        // direction is attributes (vertex in) or colour attachments (fragment out).
        String dir = vertexStage ? "out" : "in";
        Pattern p = Pattern.compile(
                "(?m)^(\\s*)((?:flat\\s+|smooth\\s+|noperspective\\s+)?(?:out|in)\\s+)"
                        + "(?!.*\\{)"
                        + "([A-Za-z_][A-Za-z0-9_]*(?:\\s*\\[\\s*\\d+\\s*\\])?)"
                        + "((?:\\s*,?\\s*[A-Za-z_][A-Za-z0-9_]*\\s*)*);");
        Matcher m = p.matcher(src);
        StringBuilder sb = new StringBuilder(src.length());
        Map<Integer, String> taken = new HashMap<>();
        while (m.find()) {
            // Leave the opposite direction alone (attributes / attachments).
            if (!m.group(2).strip().endsWith(dir)) {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group()));
                continue;
            }
            String indent = m.group(1);
            String qual = m.group(2);
            String type = m.group(3);
            String names = m.group(4).strip();

            // A single declaration statement may list several declarators —
            // `flat in vec3 upVec, sunVec, northVec, eastVec;` is common in packs.
            // Each needs its own location, and glslang will not accept a shared
            // `layout(...)` on a comma list, so the statement is split.
            List<String> parts = new ArrayList<>();
            for (String one : names.split(",")) {
                String name = one.strip();
                if (name.isEmpty()) continue;
                // Attribute-named inputs are not varyings, whichever stage they
                // appear in. The vertex stage already skipped them by direction;
                // the fragment stage cannot, because the transpiler's injected
                // attribute declarations sit outside the stage guards (see the
                // method note). Excluding them here keeps the probe sequence
                // identical across a linked pair, which is what makes the two
                // stages agree on a slot for every real varying.
                if (isAttributeName(name)) {
                    parts.add(indent + qual + type + " " + name + ";");
                    continue;
                }
                parts.add(indent + "layout(location = " + nextFreeSlot(name, taken) + ") "
                        + qual + type + " " + name + ";");
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(String.join("\n", parts)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * True for a name that denotes a vertex attribute rather than a varying.
     *
     * <p>The prefixes are the transpiler's own: {@code a_} covers bgfx's
     * attribute table ({@code a_position}, {@code a_color0}, {@code a_texcoordN}),
     * and {@code mc_}/{@code at_} are the OptiFine spellings the pack writes
     * ({@code mc_Entity}, {@code mc_midTexCoord}, {@code at_tangent}) before
     * {@code ShaderCompiler} renames them onto {@code a_} names.
     *
     * <p>A prefix test rather than a table of known names deliberately: a pack
     * may declare an attribute this code has not seen, and missing it would
     * reintroduce exactly the skew this guards against — silently, since the
     * shaders still compile and only the link fails.
     */
    private static boolean isAttributeName(String name) {
        return name.startsWith("a_") || name.startsWith("mc_") || name.startsWith("at_");
    }

    /**
     * The first slot at or after the name's hash that is not already occupied.
     *
     * <p>Wraps at 16, which is where vanilla's varyings already live: the
     * declaration order in {@code RenderPipelines} shaders tops out there, and a
     * stage with more distinct varyings than that does not exist in the corpus.
     */
    private static int nextFreeSlot(String name, Map<Integer, String> taken) {
        int slot = Math.floorMod(name.hashCode(), 16);
        for (int i = 0; i < 16; i++) {
            int candidate = (slot + i) % 16;
            String owner = taken.get(candidate);
            if (owner == null || owner.equals(name)) {
                taken.put(candidate, name);
                return candidate;
            }
        }
        // Every slot taken: fall back to the hash. The shader is already
        // unlinkable at that point and a silent rewrite would hide it.
        return slot;
    }

    public Result transform(String source, int glslVersion, boolean vertexStage) {
        String inlined = inline(source);

        // Collapse loose uniforms into one std140 block *before* the block merge,
        // so both paths produce exactly one uniform buffer. See the method note:
        // without this a pack shader emits one Metal constant buffer per uniform.
        String consolidated = consolidateLooseUniforms(inlined);

        // Strip the blocks, recording them in declaration order.
        List<Block> blocks = new ArrayList<>();
        String stripped = stripUniformBlocks(consolidated, blocks);

        if (blocks.isEmpty()) {
            // No uniform block, but varyings still need explicit locations or a
            // vertex/fragment pair that GL would link by name (the sprite blit
            // pipelines, for instance) is rejected by Metal.
            String withLocs = deconflictMslKeywords(assignVaryingLocations(stripped, vertexStage));
            return new Result("#version " + glslVersion + "\n" + withLocs, List.of(), 0, List.of());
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
        body = deconflictMslKeywords(assignVaryingLocations(body, vertexStage));

        String out = "#version " + glslVersion + "\n" + decl + body;
        return new Result(out, members, total, new ArrayList<>(renames.values()));
    }

    /**
     * Emits a variant of a vertex shader that negates clip-space {@code y}.
     *
     * <h2>Why this exists</h2>
     *
     * <p>Vanilla's fragment/vertex pairs assume OpenGL's framebuffer orientation:
     * a render target's storage row 0 is the <em>bottom</em> of clip space
     * ({@code y_ndc = -1}), so a texture sampled at {@code v = 0} returns what was
     * rasterised at {@code y_ndc = -1}. Sampling and rasterisation agree, so any
     * producer/consumer pair composes without either side knowing about it.
     *
     * <p>Metal (and therefore bgfx's Metal backend) puts {@code y_ndc = +1} at
     * storage row 0 — a top-left origin. Rasterisation and sampling still agree
     * with <em>each other</em>, which is why the error is invisible for anything
     * whose value is symmetric in {@code v}. It becomes visible when the two sides
     * are authored against different assumptions, and the lightmap is exactly
     * that case: {@code screenquad.vsh} emits {@code texCoord.y = 0} at
     * {@code y_ndc = -1} (written to row {@code H-1}), while
     * {@code terrain.vsh} samples sky light {@code s} at {@code v = (s+0.5)/16},
     * i.e. {@code v = 0} for sky 0. Row 0 under Metal holds the
     * {@code texCoord.y = 1} content, so sky 0 samples the <em>brightest</em> row
     * and sky 15 the darkest: daylight is unlit while the block-light axis
     * (horizontal {@code u}, unaffected by a vertical flip) still works. That is
     * precisely "torches light the world but the sun does not".
     *
     * <p>Negating clip-space {@code y} for passes that render into a sampled
     * texture restores GL's storage orientation, so {@code v = 0} reads what was
     * drawn at {@code y_ndc = -1}. Applying it to <em>every</em> offscreen draw
     * keeps producer and consumer consistent, which is why this is one rule
     * rather than a per-target special case.
     *
     * <h2>Why the vertex stage, and not the projection matrix</h2>
     *
     * <p>Negating a {@code ProjMat} row (the earlier {@code FLIP_ATLAS} approach)
     * only reaches shaders that multiply by a projection. {@code screenquad.vsh}
     * writes {@code gl_Position} from {@code gl_VertexID} with no matrix at all,
     * so no uniform can flip it — the change has to be in the shader itself.
     *
     * <p>Applied to GLSL before SPIR-V generation rather than to SPIRV-Cross
     * output, so the SPIR-V stays a faithful translation of its source and the
     * variant is distinguishable by cache key.
     *
     * <p>Implementing it as a wrapper avoids touching (or even correctly parsing)
     * the original entry point: the body is renamed and the wrapper runs after it.
     */
    static String flipClipY(String src) {
        return wrapClipPosition(src, true, false);
    }

    /**
     * Applies GL's viewport depth transform to a shadow-map writer's clip position.
     *
     * <h2>Why this cannot be done with a matrix</h2>
     *
     * <p>A pack's shadow depth maths is written against OpenGL's rasteriser, which
     * converts clip-space {@code z} to window depth {@code 0.5*z + 0.5} before the
     * depth test. Complementary's two halves depend on that conversion and do not
     * perform it themselves:
     *
     * <ul>
     *   <li>the writer ({@code program/shadow.glsl}) ends with
     *       {@code gl_Position.z = gl_Position.z * 0.2;}</li>
     *   <li>the reader ({@code GetShadowPos}) ends with
     *       {@code shadowPos.z *= 0.2; return shadowPos * 0.5 + float3(0.5);}</li>
     * </ul>
     *
     * <p>Substituting {@code z_win = 0.5*z + 0.5} on the write side makes both
     * equal {@code 0.1*z + 0.5}, so they agree — but only on GL. Metal performs no
     * such transform ({@code homogeneousDepth=false} describes its NDC range, not
     * a viewport behaviour), so the map is written at {@code 0.2*z} while the
     * lighting stages query {@code 0.1*z + 0.5}. The two are never equal:
     * {@code 0.2z < 0.1z + 0.5} for every {@code z < 5}, so <b>every</b> fragment
     * compares as "behind the stored depth" and the whole world is shadowed. That
     * is the measured symptom — one oversized shadow covering everything, which
     * dithers and shifts as the camera moves because it is a depth comparison
     * failing uniformly rather than any geometry being wrong.
     *
     * <p>A matrix cannot express the difference, because both sides read the
     * <em>same</em> {@code shadowProjection} uniform: any change made to it moves
     * the query along with the write. The transform has to be applied to the
     * writer's {@code gl_Position} alone, after the pack has computed it, which is
     * what this wrapper does. The camera path emulates the same conversion at the
     * matrix level ({@code BgfxRenderPass.adjustProjection}) because there the
     * vertex stage does not invert the projection afterwards; the shadow stage
     * does, so the matrix route is unavailable here.
     *
     * <p>Only {@code z} is touched. {@code x}/{@code y} are already correct:
     * Metal and GL agree that clip-space {@code [-1,1]} maps to the full viewport
     * there, and the pack's own {@code *0.5 + 0.5} on the read side is the
     * corresponding UV conversion, which it does perform itself.
     *
     * @param src the vertex stage, before preprocessor evaluation
     */
    static String flipShadowDepthRange(String src) {
        return wrapClipPosition(src, false, true);
    }

    /**
     * Applies every clip-position transform a stage needs, in one wrapper.
     *
     * <p>{@link #flipClipY} and {@link #flipShadowDepthRange} each append a wrapper
     * that renames the original {@code main}. Composing them by calling both would
     * rename the first wrapper along with the original and emit two functions
     * called {@code thermite_main}, so the pair has to be expressed as one wrapper
     * with two statements. That is what this does, and it is the entry point
     * {@code Prewarm} uses.
     *
     * <p>Both transforms are genuinely needed together on exactly one stage: a
     * pack's {@code shadow.vsh} is the shadow-map writer <em>and</em> renders into
     * a sampled texture, so it needs the depth range <em>and</em>, for the mirrored
     * variant, the clip-Y negation. See the two single-purpose methods for what
     * each one corrects.
     *
     * <p>Order matters. The Y negation commutes with the depth transform — they
     * touch different components — so either order is correct; the depth term is
     * written first to mirror the order the pack itself computes
     * ({@code gl_Position} then its own {@code z *= 0.2}).
     *
     * @param src         the vertex stage, before preprocessor evaluation
     * @param negateY     apply {@link #flipClipY}'s correction
     * @param viewportDepth apply {@link #flipShadowDepthRange}'s correction
     */
    static String wrapClipPosition(String src, boolean negateY, boolean viewportDepth) {
        if (!negateY && !viewportDepth) return src;
        // Idempotent, so a stage that already carries a wrapper is left alone
        // rather than being wrapped twice into an uncompilable double main.
        if (src.contains("void thermite_main()")) return src;

        // Rename *every* entry point, not just the first.
        //
        // A pack's program file is two shaders in one: `#ifdef FRAGMENT_SHADER`
        // around one `void main()` and `#ifdef VERTEX_SHADER` around another. This
        // runs before the preprocessor, so both are physically present even though
        // only one survives conditional compilation. `replaceFirst` renamed one and
        // left the other, and the appended wrapper then made it a second `main` —
        // "function already has a body", reported against a line that looks fine.
        //
        // Renaming all of them is safe: whichever survives gets the wrapper, and
        // the other is discarded with its branch.
        Matcher m = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*(?:void\\s*)?\\)").matcher(src);
        String body = m.replaceAll("void thermite_main()");

        StringBuilder wrapper = new StringBuilder("\nvoid main() {\n    thermite_main();\n");
        if (viewportDepth) {
            // 0.5*z + 0.5*w in clip space, i.e. the window-depth transform
            // expressed so it survives the perspective divide. Uses
            // gl_Position.w, which the shadow projection sets to 1 (it is
            // orthographic), but writing it in terms of w keeps this correct if
            // the pack ever uses a perspective shadow matrix.
            wrapper.append("    gl_Position.z = 0.5 * gl_Position.z + 0.5 * gl_Position.w;\n");
        }
        if (negateY) {
            // gl_Position is a vertex-stage builtin; negating y after the original
            // main has assigned it flips the whole draw without reordering anything.
            wrapper.append("    gl_Position.y = -gl_Position.y;\n");
        }
        wrapper.append("}\n");
        return body + wrapper;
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

    /**
     * Rewrites every loose file-scope uniform into a single {@code std140} block.
     *
     * <h2>Why this is not cosmetic</h2>
     *
     * <p>Vanilla declares uniforms in {@code layout(std140)} blocks, so SPIRV-Cross
     * emits one struct argument and bgfx sees a single {@code _mtl_u} buffer. A
     * shader pack instead declares loose uniforms — Complementary has ~97 of them,
     * one per scalar — and SPIRV-Cross turns each into its own argument:
     *
     * <pre>
     *   xlatMtlMain(main0_in in [[stage_in]],
     *               constant int&amp; worldDay [[buffer(5)]],
     *               constant float3&amp; cameraPosition [[buffer(7)]], ...)
     * </pre>
     *
     * <p>That does not compile. Metal caps a stage at 14 constant buffers
     * ("number of constant buffers exceeds maximum supported (14)"), and the
     * largest pack stage emits 39. Measured against Complementary r5.10.1:
     * <b>0 of 96 artifacts compiled</b> — 82 for the buffer count, 14 for a
     * buffer index above 30. Consolidating first takes those stages to a single
     * buffer argument and all 63 transpilable stages compile.
     *
     * <h2>Why the declaration is hoisted rather than left in place</h2>
     *
     * <p>Every declaration must be removed from its original position and the
     * merged block emitted once, unconditionally. Complementary proves why: it
     * declares {@code inIceCaves} as {@code uniform float} under
     * {@code #if MC_VERSION &gt;= 260400} and as a plain {@code float} otherwise.
     * Hoisting the uniform but leaving the other branch alone is a redefinition in
     * exactly one of the two configurations — and which one depends on a
     * preprocessor value, so it would appear only for some users.
     *
     * <p>So the shadowing declaration is removed too. That is safe because a
     * hoisted name is a uniform by definition: any other file-scope definition of
     * it is the pack's own fallback for a configuration it cannot compile under.
     *
     * <h2>Bindings</h2>
     *
     * <p>Members keep their names, so the runtime binds them exactly as it does
     * vanilla's: by name, through one uniform buffer. The sidecar records offsets,
     * which is what makes a per-draw {@code bgfx_set_uniform} land on the right
     * bytes.
     */
    private static String consolidateLooseUniforms(String src) {
        Matcher m = LOOSE_UNIFORM.matcher(src);
        Map<String, String> byName = new LinkedHashMap<>();
        while (m.find()) {
            String type = m.group(2);
            if (!isBlockableUniformType(type, m.group(1))) continue;
            byName.putIfAbsent(m.group(3), type);
        }
        if (byName.isEmpty()) return src;

        // Remove the declarations.
        StringBuilder out = new StringBuilder(src.length());
        m.reset();
        int last = 0;
        while (m.find()) {
            if (!isBlockableUniformType(m.group(2), m.group(1))) continue;
            out.append(src, last, m.start());
            last = m.end();
        }
        out.append(src, last, src.length());

        // Remove any other file-scope declaration that would shadow a hoisted name
        // (the pack switches a name between `uniform float x` and `float x = 0.0`
        // per #if branch; see the note above).
        String body = out.toString();
        for (String name : byName.keySet()) {
            body = body.replaceAll(
                    "(?m)^[ \\t]*(?:float|int|uint|bool|vec[234]|ivec[234]|uvec[234]|mat[234])"
                            + "[ \\t]+" + Pattern.quote(name) + "[ \\t]*(?:=[^;]+)?;[ \\t]*$", "");
        }

        StringBuilder block = new StringBuilder("layout(std140) uniform McUniforms {\n");
        for (Map.Entry<String, String> e : byName.entrySet()) {
            block.append("    ").append(e.getValue()).append(' ')
                    .append(e.getKey()).append(";\n");
        }
        block.append("};\n");

        // After the leading preprocessor lines, which is where a declaration may
        // legally go. Not at the very top: a pack opens with #version (already
        // stripped by PackSource) and sometimes #extension.
        int at = 0;
        for (String line : body.split("\n", -1)) {
            String t = line.strip();
            if (t.startsWith("#extension") || t.startsWith("#pragma")
                    || t.startsWith("#define") || t.isEmpty()) {
                at += line.length() + 1;
                continue;
            }
            break;
        }
        at = Math.min(at, body.length());
        return body.substring(0, at) + block + body.substring(at);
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
