package dev.thermite.prewarm;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.util.spvc.Spvc;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * GLSL -> SPIR-V (shaderc) -> target source (SPIRV-Cross).
 *
 * <p>Not thread-safe; one instance per thread. Both shaderc's compiler and
 * SPVC's context carry mutable state and must not be shared.
 *
 * <p>Target choice is deliberate: we compile with OpenGL/4.5 semantics at
 * SPIR-V 1.0. Targeting Vulkan directly fails on vanilla source because
 * terrain.fsh declares a parameter named {@code sampler}, which glslang treats
 * as reserved under Vulkan; and Vulkan/1.1 + SPIR-V 1.3 trips shaderc's own
 * "Invalid SPIR-V binary version" optimizer check. OpenGL semantics accepts
 * both, and SPIRV-Cross consumes the resulting 1.0 module without complaint.
 */
public final class ShaderCompiler implements AutoCloseable {

    public enum Backend { MSL, HLSL, GLSL }

    public static final String MSL_ENTRY_POINT = "xlatMtlMain";

    /**
     * bgfx's Metal backend requires each stage's {@code [[buffer(0)]]} argument to
     * be named this, and to be a struct. From {@code renderer_mtl.cpp}:
     * {@code #define SHADER_UNIFORM_NAME "_mtl_u"}.
     */
    public static final String UNIFORM_BLOCK_NAME = "_mtl_u";

    public record Output(byte[] spirv, String source, long glslNanos, long crossNanos) {}

    private final long compiler;
    private final long baseOptions;

    public ShaderCompiler() {
        this.compiler = Shaderc.shaderc_compiler_initialize();
        this.baseOptions = Shaderc.shaderc_compile_options_initialize();
        Shaderc.shaderc_compile_options_set_target_env(baseOptions,
                Shaderc.shaderc_target_env_opengl, Shaderc.shaderc_env_version_opengl_4_5);
        Shaderc.shaderc_compile_options_set_target_spirv(baseOptions,
                Shaderc.shaderc_spirv_version_1_0);
        // Vanilla GLSL has no explicit bindings or attribute locations.
        Shaderc.shaderc_compile_options_set_auto_bind_uniforms(baseOptions, true);
        Shaderc.shaderc_compile_options_set_auto_map_locations(baseOptions, true);
    }

    /**
     * @param defines pipeline shader defines, e.g. {@code List.of("ALPHA_CUTOUT")}
     */
    public Output compile(String label, String glsl, boolean vertex,
                          List<String> defines, Backend backend, int mslVersion) {
        long t0 = System.nanoTime();
        long options = Shaderc.shaderc_compile_options_clone(baseOptions);
        try {
            for (String def : defines) {
                int eq = def.indexOf('=');
                if (eq < 0) {
                    Shaderc.shaderc_compile_options_add_macro_definition(options, def, "1");
                } else {
                    Shaderc.shaderc_compile_options_add_macro_definition(
                            options, def.substring(0, eq), def.substring(eq + 1));
                }
            }
            long result = Shaderc.shaderc_compile_into_spv(compiler, glsl,
                    vertex ? Shaderc.shaderc_vertex_shader : Shaderc.shaderc_fragment_shader,
                    label, "main", options);
            try {
                int status = Shaderc.shaderc_result_get_compilation_status(result);
                if (status != Shaderc.shaderc_compilation_status_success) {
                    throw new IllegalStateException(
                            label + ": " + Shaderc.shaderc_result_get_error_message(result));
                }
                ByteBuffer spv = Shaderc.shaderc_result_get_bytes(result);
                byte[] spirv = new byte[spv.remaining()];
                spv.duplicate().get(spirv);
                long t1 = System.nanoTime();

                String target = cross(label, spirv, backend, mslVersion);
                long t2 = System.nanoTime();
                return new Output(spirv, target, t1 - t0, t2 - t1);
            } finally {
                Shaderc.shaderc_result_release(result);
            }
        } finally {
            Shaderc.shaderc_compile_options_release(options);
        }
    }

    private static String cross(String label, byte[] spirv, Backend backend, int mslVersion) {
        PointerBuffer pCtx = MemoryUtil.memAllocPointer(1);
        PointerBuffer pIr = MemoryUtil.memAllocPointer(1);
        PointerBuffer pComp = MemoryUtil.memAllocPointer(1);
        PointerBuffer pOpts = MemoryUtil.memAllocPointer(1);
        PointerBuffer pSrc = MemoryUtil.memAllocPointer(1);
        try {
            int rc = Spvc.spvc_context_create(pCtx);
            check(rc, label, "context_create");
            long ctx = pCtx.get(0);
            try {
                IntBuffer words = MemoryUtil.memAllocInt(spirv.length / 4);
                ByteBuffer wrapped = ByteBuffer.wrap(spirv);
                words.put(wrapped.asIntBuffer()).flip();

                rc = Spvc.spvc_context_parse_spirv(ctx, words, spirv.length / 4, pIr);
                check(rc, label, "parse_spirv");

                rc = Spvc.spvc_context_create_compiler(ctx, backendId(backend),
                        pIr.get(0), Spvc.SPVC_CAPTURE_MODE_TAKE_OWNERSHIP, pComp);
                check(rc, label, "create_compiler");
                long comp = pComp.get(0);

                rc = Spvc.spvc_compiler_create_compiler_options(comp, pOpts);
                check(rc, label, "create_compiler_options");
                long opts = pOpts.get(0);

                if (backend == Backend.MSL) {
                    Spvc.spvc_compiler_options_set_uint(opts,
                            Spvc.SPVC_COMPILER_OPTION_MSL_VERSION, mslVersion);
                    Spvc.spvc_compiler_options_set_uint(opts,
                            Spvc.SPVC_COMPILER_OPTION_MSL_PLATFORM, Spvc.SPVC_MSL_PLATFORM_MACOS);
                }
                Spvc.spvc_compiler_install_compiler_options(comp, opts);

                rc = Spvc.spvc_compiler_compile(comp, pSrc);
                check(rc, label, "compiler_compile");

                String source = MemoryUtil.memUTF8(pSrc.get(0));
                return backend == Backend.MSL ? adaptToBgfx(source) : source;
            } finally {
                Spvc.spvc_context_destroy(ctx);
            }
        } finally {
            MemoryUtil.memFree(pCtx);
            MemoryUtil.memFree(pIr);
            MemoryUtil.memFree(pComp);
            MemoryUtil.memFree(pOpts);
            MemoryUtil.memFree(pSrc);
        }
    }

    /**
     * Rewrites SPIRV-Cross's output into the shape bgfx's Metal backend requires.
     *
     * <p>Three things have to change, and none of them can be expressed through
     * SPIRV-Cross options in a way that survives every shader:
     *
     * <ul>
     *   <li><b>Entry point</b> — bgfx looks up {@code xlatMtlMain}
     *       unconditionally (renderer_mtl.cpp), and SPIRV-Cross emits
     *       {@code main0}.</li>
     *   <li><b>Uniform block name</b> — bgfx reflects each stage's argument list
     *       and asserts the buffer at slot 0 is named {@code _mtl_u}
     *       ({@code SHADER_UNIFORM_NAME}) and is a struct. Our merged block is
     *       named after whatever GlslPrep chose, so it must be renamed.</li>
     *   <li><b>Attribute names</b> — bgfx builds its vertex descriptor by name
     *       against {@code s_attribName} ({@code a_position}, {@code a_color0},
     *       {@code a_texcoord0}, ...). SPIRV-Cross emits the GLSL identifiers
     *       ({@code Position}, {@code Color}, {@code UV0}). A name bgfx does not
     *       recognise is silently dropped from the descriptor, so the vertex
     *       stream is never bound.</li>
     * </ul>
     *
     * <p>These are pure textual edits on generated code, which is why they live
     * here rather than as a second SPIRV-Cross pass: the SPIR-V is already
     * correct, and re-running the cross would cost more than it buys.
     */
    private static String adaptToBgfx(String msl) {
        String out = renameEntryPoint(msl);
        out = renameUniformBlock(out);
        out = rewriteIntegerUniformMembers(out);
        out = renameVertexAttributes(out);
        out = repairConstParameters(out);
        out = renumberTextureStages(out);
        return out;
    }

    /** A function parameter written by its body. */
    private static final java.util.regex.Pattern WRITE_TO = java.util.regex.Pattern.compile(
            "(?<![.\\w])%s\\s*(?:\\[[^\\]]*\\]|\\.\\w+)*\\s*(?:[*/+\\-]?=(?!=)|\\+\\+|--)");

    private static boolean writesTo(String src, String name) {
        return java.util.regex.Pattern
                .compile(String.format(WRITE_TO.pattern(), java.util.regex.Pattern.quote(name)))
                .matcher(src).find();
    }

    /**
     * Repairs two SPIRV-Cross emission bugs that Metal rejects and glslang never
     * sees, because both only exist in the cross-compiled output.
     *
     * <h2>1. A {@code const} by-value parameter that the body writes</h2>
     *
     * <p>For an inlined GLSL function that takes a scalar and modifies it,
     * SPIRV-Cross emits
     * {@code void f(..., const float emission, ...)} and then
     * {@code emission *= 1.0 - ...} in the body. Metal reports
     * <em>"cannot assign to variable with const-qualified type"</em>. Dropping the
     * {@code const} is the whole fix: nothing depends on the qualifier for a
     * by-value parameter.
     *
     * <h2>2. A {@code thread T&amp;} parameter that receives a {@code stage_in} member</h2>
     *
     * <p>A pack's {@code gl_MultiTexCoord1} becomes a vertex input, which
     * SPIRV-Cross passes to helpers as
     * {@code GetLightMapCoordinates(thread float4&amp; a_texcoord1)} called as
     * {@code GetLightMapCoordinates(in.a_texcoord1)}. A {@code stage_in} struct is
     * {@code const}, so a {@code thread} reference cannot bind to its member —
     * <em>"no matching function for call"</em>, on all 16 of Complementary's vertex
     * stages. The parameter is never written, so taking it by value removes the
     * address space and the reference together.
     *
     * <p>Both rules are restricted to parameters that are genuinely never written
     * (rule 1) or never written (rule 2), so a real out-parameter is left alone.
     */
    private static String repairConstParameters(String msl) {
        java.util.Set<String> written = new java.util.LinkedHashSet<>();

        // Rule 1: by-value `const T name` in a signature.
        java.util.regex.Matcher decl = java.util.regex.Pattern
                .compile("(?<!&)(?:^|,)\\s*const\\s+([A-Za-z][A-Za-z0-9_]*)\\s+"
                        + "([A-Za-z_][A-Za-z0-9_]*)")
                .matcher(msl);
        String out = msl;
        while (decl.find()) {
            String name = decl.group(2);
            if (!writesTo(out, name)) continue;
            written.add(name);
            out = out.replaceAll("(?<![&\\w])const\\s+([A-Za-z][A-Za-z0-9_]*)\\s+"
                    + java.util.regex.Pattern.quote(name) + "\\b", "$1 " + name);
        }

        // Rule 2: `thread T& name` where nothing writes it. Skip names rule 1
        // already un-consted, or this puts the const straight back.
        java.util.regex.Matcher ref = java.util.regex.Pattern
                .compile("thread\\s+(?:const\\s+)?([A-Za-z0-9_<>, ]+?)\\s*&\\s*"
                        + "([A-Za-z_][A-Za-z0-9_]*)")
                .matcher(out);
        java.util.Set<String> byValue = new java.util.LinkedHashSet<>();
        while (ref.find()) {
            String name = ref.group(2);
            // `operator` is not a parameter; guard against the spvUnsafeArray
            // member declaration matching the pattern.
            if (name.equals("operator") || written.contains(name)) continue;
            if (writesTo(out, name)) continue;
            byValue.add(name);
        }
        for (String name : byValue) {
            out = out.replaceAll("thread\\s+(?:const\\s+)?([A-Za-z0-9_<>, ]+?)\\s*&\\s*"
                            + java.util.regex.Pattern.quote(name) + "\\b",
                    "const $1 " + name);
        }
        return out;
    }

    /**
     * Rewrites {@code int}/{@code int2}/{@code int3}/{@code int4} and
     * {@code uint}/{@code uvecN} member declarations of {@code _mtl_u} to their
     * float equivalents.
     *
     * <p>bgfx's Metal backend only registers a {@code _mtl_u} member whose
     * type is one of the cases handled in {@code renderer_mtl.cpp}'s uniform
     * loop (Float4, Float4x4, Float3x3 originally — extended here by a Thermite
     * patch to also cover Float/Float2/Float3 and the integer vectors). An
     * {@code int3 CameraBlockPos} or {@code int2 TextureSize} is therefore not
     * connected to a bgfx uniform, the handle we registered at program build
     * time is never resolved by name, and the shader reads zero for the slot.
     * The visible effect is the world rendering at the origin: terrain's vertex
     * shader is {@code in.a_position + float3(ChunkPosition - CameraBlockPos) +
     * CameraOffset}, and both integer terms collapse to zero without these
     * bindings, so every section is drawn at the world origin behind the
     * camera. {@code float2(_mtl_u.TextureSize)} reads zero on the fragment
     * side as well, so sampling has the wrong mip rect.
     *
     * <p>The fix has two parts. (1) The bgfx dylib is patched to register any
     * single-/short-vector float (Float/Float2/Float3) as one vec4, and to map
     * integer vectors to {@code UniformType::Vec4} in {@code convertMtlType}
     * rather than to {@code UniformType::Sampler}. (2) The runtime reads the
     * std140 block bytes as int32s and reinterprets them as float32s before
     * {@code bgfx_set_uniform} (see {@code BgfxRenderPass.bindUniforms}). This
     * transform is the third leg: it converts the integer declarations in the
     * shader to float so the shader reads the bits back as float and the
     * existing {@code float3}/{@code float2} casts and arithmetic still type
     * check.
     *
     * <p>Restricted to the {@code _mtl_u} struct body so that integer locals,
     * vertex attribute slots ({@code int2 a_texcoord2}) and procedural geometry
     * counter variables ({@code int i;} in loops) are not touched. The
     * declaration pattern SPIRV-Cross emits is unambiguous: a single line of
     * the form {@code \s*<type> <name>;} inside the struct body, with the type
     * being one of the integer types. Whitespace and trailing semicolon are
     * preserved exactly.
     */
    private static String rewriteIntegerUniformMembers(String msl) {
        java.util.regex.Pattern struct = java.util.regex.Pattern.compile(
                "struct\\s+" + UNIFORM_BLOCK_NAME + "\\s*\\{(.*?)\\};",
                java.util.regex.Pattern.DOTALL);
        java.util.regex.Matcher sm = struct.matcher(msl);
        StringBuffer sb = new StringBuffer();
        while (sm.find()) {
            String body = sm.group(1);
            // Each declaration is on its own line. SPIRV-Cross never folds a
            // struct member declaration onto a line with another statement.
            String rewritten = body.replaceAll(
                    "(?m)^(\\s*)(int|uint)([234]?)\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*;",
                    "$1float$3 $4;");
            sm.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(
                    "struct " + UNIFORM_BLOCK_NAME + " {" + rewritten + "};"));
        }
        sm.appendTail(sb);
        return sb.toString();
    }

    /**
     * Renumbers {@code [[texture(N)]]} / {@code [[sampler(N)]]} from the sampler's
     * name suffix.
     *
     * <p>SPIRV-Cross assigns texture indices per stage, in declaration order,
     * starting at 0. That is wrong for bgfx, which keeps a single binding slot per
     * index shared across the vertex and fragment stages. Vanilla's samplers are
     * named {@code SamplerN}, where N is the texture unit it binds
     * ({@code bindTexture("Sampler2", ...)} targets unit 2). A pipeline that
     * samples two different textures on different units — {@code gui_text} reads
     * the lightmap ({@code Sampler2}) in the vertex stage and the font atlas
     * ({@code Sampler0}) in the fragment stage — gets both renumbered to 0, so they
     * collide: the second bind overwrites the first in slot 0, the font atlas is
     * never bound, and text samples the (bright, uniform) lightmap. The symptom is
     * solid blocky glyphs.
     *
     * <p>Restoring the name's numeric suffix as the index gives each sampler the
     * unit vanilla actually binds it to. A name without a {@code SamplerN} form
     * (there are none in the vanilla corpus) is left untouched.
     */
    private static String renumberTextureStages(String msl) {
        // `texture2d<float> Sampler2 [[texture(0)]]` -> `[[texture(2)]]`
        java.util.regex.Matcher tex = java.util.regex.Pattern.compile(
                        "\\b(\\w*?Sampler(\\d+))\\s*\\[\\[texture\\((\\d+)\\)\\]\\]")
                .matcher(msl);
        StringBuilder out = new StringBuilder();
        while (tex.find()) {
            tex.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(
                    tex.group(1) + " [[texture(" + tex.group(2) + ")]]"));
        }
        tex.appendTail(out);
        // `sampler Sampler2Smplr [[sampler(0)]]` -> `[[sampler(2)]]`
        java.util.regex.Matcher smp = java.util.regex.Pattern.compile(
                        "\\b(\\w*?Sampler(\\d+)\\w*)\\s*\\[\\[sampler\\((\\d+)\\)\\]\\]")
                .matcher(out.toString());
        StringBuilder out2 = new StringBuilder();
        while (smp.find()) {
            smp.appendReplacement(out2, java.util.regex.Matcher.quoteReplacement(
                    smp.group(1) + " [[sampler(" + smp.group(2) + ")]]"));
        }
        smp.appendTail(out2);
        return out2.toString();
    }

    /** bgfx looks up {@code xlatMtlMain}; SPIRV-Cross emits {@code main0}. */
    private static String renameEntryPoint(String msl) {
        return msl.replaceAll("(?m)^(vertex|fragment)\\s+([A-Za-z_][A-Za-z0-9_<>]*(?:\\s*\\*)?)\\s+main0\\s*\\(",
                "$1 $2 " + MSL_ENTRY_POINT + "(");
    }

    /**
     * bgfx asserts the stage's {@code [[buffer(0)]]} argument is named
     * {@code _mtl_u} and is a struct.
     *
     * <p>Two separate identifiers have to change, and doing only the first is
     * silent:
     *
     * <ul>
     *   <li>The <b>struct type</b>, which SPIRV-Cross names after the SPIR-V
     *       block ({@code McUniforms}).</li>
     *   <li>The <b>parameter name</b>, which SPIRV-Cross invents as a numbered
     *       temporary ({@code _20}, {@code _22}, ...). Metal argument-buffer
     *       reflection reports the <em>parameter</em> name, and bgfx compares that
     *       against {@code SHADER_UNIFORM_NAME} to find the uniform buffer
     *       ({@code renderer_mtl.cpp}, {@code processArguments}: {@code if (0 ==
     *       bx::strCmp(arg->name(), SHADER_UNIFORM_NAME))}). Renaming only the
     *       type leaves the argument called {@code _20}, so bgfx never recognises
     *       it: {@code m_vshConstantBufferSize} stays 0, no {@code set*UniformBuffer}
     *       is issued, and every user uniform reads as zero. The draw is still
     *       submitted and counted — positions collapse to a degenerate clip-space
     *       point — so the failure looks like "nothing renders" with no error.
     *       </li>
     * </ul>
     *
     * <p>The parameter rename keys off the type name, which the first substitution
     * has just made unique, so it only matches the uniform-buffer argument.
     *
     * <p>SPIRV-Cross does not emit the block type only on the entry point: any
     * helper function that reads the uniform block takes its own
     * {@code constant _mtl_u& <temp>} parameter (e.g. {@code end_portal_layer}).
     * Renaming only the entry parameter produces MSL that does not compile — the
     * helper's body still reads {@code _mtl_u.X} (because a global
     * {@code <temp>.} substitution rewrote it if the temp name happens to recur)
     * while its parameter is still called {@code <temp>}. So every block
     * parameter is renamed to {@code _mtl_u}, and every {@code <temp>.} reference
     * for each captured temp is rewritten to match.
     */
    private static String renameUniformBlock(String msl) {
        String renamed = msl
                .replaceAll("\\bstruct\\s+McUniforms\\b", "struct " + UNIFORM_BLOCK_NAME)
                .replaceAll("\\bconstant\\s+McUniforms\\b", "constant " + UNIFORM_BLOCK_NAME);

        java.util.regex.Pattern param = java.util.regex.Pattern.compile(
                "\\bconstant\\s+" + java.util.regex.Pattern.quote(UNIFORM_BLOCK_NAME)
                        + "\\s*&\\s*([A-Za-z_][A-Za-z0-9_]*)");
        // Collect the temp names first: rewriting declarations while iterating the
        // matcher would invalidate match offsets.
        java.util.Set<String> temps = new java.util.LinkedHashSet<>();
        java.util.regex.Matcher m = param.matcher(renamed);
        while (m.find()) temps.add(m.group(1));

        String out = renamed;
        for (String temp : temps) {
            if (temp.equals(UNIFORM_BLOCK_NAME)) continue;
            // Declaration: `constant _mtl_u& _152` -> `constant _mtl_u& _mtl_u`.
            out = out.replaceAll(
                    "\\bconstant\\s+" + java.util.regex.Pattern.quote(UNIFORM_BLOCK_NAME)
                            + "\\s*&\\s*" + java.util.regex.Pattern.quote(temp) + "\\b",
                    "constant " + UNIFORM_BLOCK_NAME + "& " + UNIFORM_BLOCK_NAME);
            // Every remaining reference: `_152.GameTime` (member read) and
            // `end_portal_layer(param, _152)` (the temp passed as an argument) both
            // have to become `_mtl_u`. Anchoring on the dot alone misses the call
            // site, producing "use of undeclared identifier '_152'". The temp is
            // `_` + digits, which cannot collide with anything else in generated
            // MSL, so a bare whole-word rewrite is safe.
            out = out.replaceAll("\\b" + java.util.regex.Pattern.quote(temp) + "\\b",
                    UNIFORM_BLOCK_NAME);
        }
        return out;
    }

    /**
     * Maps GLSL attribute identifiers onto bgfx's reflection table.
     *
     * <p>bgfx builds its Metal vertex descriptor by comparing each reflected
     * argument name against {@code s_attribName} ({@code a_position},
     * {@code a_color0}, {@code a_normal}, {@code a_texcoord0..13}). A name it
     * does not recognise is dropped from the descriptor without a word, so the
     * stream is never bound and the draw reads zeros. Vanilla writes
     * {@code Position} / {@code Color} / {@code UV0}, so those must be mapped.
     *
     * <p>Both sites must be renamed, and it is easy to do only the first:
     * SPIRV-Cross emits a member declaration ({@code float3 Position
     * [[attribute(0)]];}) <em>and</em> reads it in the function body
     * ({@code in.Position}). Renaming only the declaration produces MSL that
     * does not compile, and because bgfx compiles shaders on its own render
     * thread the failure surfaces as a {@code BGFX FATAL: Failed to create
     * Vertex shader} abort rather than as a rejected handle.
     *
     * <p>The access rewrite is anchored to the {@code .} so it cannot touch an
     * unrelated identifier that happens to share the name; a struct member name
     * after a dot is unambiguous in generated MSL.
     */
    private static String renameVertexAttributes(String msl) {
        String out = msl;
        for (var e : ATTRIBUTE_NAMES.entrySet()) {
            // e.g. `float4 Color [[attribute(1)]];` -> `float4 a_color0 [[attribute(1)]];`
            out = out.replaceAll(
                    "(?m)^(\\s*[A-Za-z_][A-Za-z0-9_]*\\s+)" + e.getKey()
                            + "(\\s*\\[\\[attribute\\(\\d+\\)\\]\\])",
                    "$1" + e.getValue() + "$2");
            // e.g. `in.Color` -> `in.a_color0`
            out = out.replaceAll("\\.\\b" + e.getKey() + "\\b",
                    "." + e.getValue());
        }
        return out;
    }

    /**
     * GLSL attribute identifier to bgfx attribute name. Ordered so that the
     * {@code UV1}/{@code UV2} entries cannot shadow {@code UV0} through a prefix
     * match — the regex anchors on a whole word via the surrounding group.
     */
    private static final java.util.Map<String, String> ATTRIBUTE_NAMES = java.util.Map.ofEntries(
            // Vanilla's names.
            java.util.Map.entry("Position", "a_position"),
            java.util.Map.entry("Normal", "a_normal"),
            java.util.Map.entry("Color", "a_color0"),
            java.util.Map.entry("UV0", "a_texcoord0"),
            java.util.Map.entry("UV1", "a_texcoord1"),
            java.util.Map.entry("UV2", "a_texcoord2"),
            // OptiFine/Iris names. bgfx matches a vertex input by *string* against
            // its own s_attribName table and takes the location from
            // attributeIndex(), so an input called `mc_Entity` is never bound: the
            // lookup fails, the stream is never attached, and every draw reads
            // zeros. These are the names Iris patches vanilla's shaders with, and
            // they have to land on bgfx names before the shader leaves this class.
            //
            // Slots chosen to collide with nothing the pack otherwise uses:
            // gl_Vertex/Color/MultiTexCoord0-1/Normal already claim
            // a_position/a_color0/a_texcoord0-1/a_normal, so the three OptiFine
            // extras take the next free ones. at_tangent is a vec4 and so is
            // mc_Entity under Iris's patch, which is why an extended block id fits.
            java.util.Map.entry("mc_Entity", "a_tangent"),
            java.util.Map.entry("mc_midTexCoord", "a_texcoord4"),
            java.util.Map.entry("at_tangent", "a_texcoord5"));

    private static int backendId(Backend backend) {
        return switch (backend) {
            case MSL -> Spvc.SPVC_BACKEND_MSL;
            case HLSL -> Spvc.SPVC_BACKEND_HLSL;
            case GLSL -> Spvc.SPVC_BACKEND_GLSL;
        };
    }

    private static void check(int rc, String label, String what) {
        if (rc != 0) {
            throw new IllegalStateException(label + ": " + what + " failed (rc=" + rc + ")");
        }
    }

    @Override
    public void close() {
        Shaderc.shaderc_compile_options_release(baseOptions);
        Shaderc.shaderc_compiler_release(compiler);
    }
}
