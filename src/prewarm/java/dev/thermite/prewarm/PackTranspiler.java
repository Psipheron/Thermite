package dev.thermite.prewarm;

/**
 * OptiFine/Iris GLSL to the GLSL 450 that the rest of the pipeline accepts.
 *
 * <h2>Why the seam exists before the implementation</h2>
 *
 * <p>This is the expensive part of pack support — an AST rewrite of the
 * compatibility-profile builtins. Defining the contract now lets the rest of the
 * pipeline be built, exercised and measured against a real pack without waiting
 * for it, which matters because the risky question is not "can GLSL be
 * rewritten" but "does a pack's artifact load and bind in bgfx at all".
 *
 * <p>Two implementations, in increasing order of completeness:
 *
 * <ul>
 *   <li>{@link Identity} — the stub. Texture-function renames and
 *       {@code gl_FragData} only; every built-in is left in place so the compiler
 *       names it. Useful as a baseline: it compiles 23 of Complementary's 72
 *       stages, and anything it fails on is unambiguously something a real rewrite
 *       has to handle.</li>
 *   <li>{@link Standard} — the working rewrite. Every compatibility-profile
 *       built-in becomes a declared uniform or attribute.</li>
 * </ul>
 *
 * <p>Keeping both is deliberate: {@code Identity} is the control. If a stage
 * compiles under {@code Identity} but not under {@code Standard}, the rewrite is
 * at fault, and that is a much narrower question to answer than "why does this
 * shader not compile".
 *
 * <h2>Contract</h2>
 *
 * <p>Input is a fully flattened source: includes already inlined by
 * {@link PackSource}. Output must be valid GLSL 450 that
 * {@link GlslPrep} accepts — that is, no {@code gl_}-prefixed identifiers (they
 * are reserved), exactly one {@code #version}, and every attachment declared as a
 * numbered {@code layout(location = N) out}.
 *
 * <p>Implementations must be stateless and safe to call from several threads:
 * prewarm compiles on a pool.
 */
public interface PackTranspiler {

    /**
     * @param flattened a pack source with includes resolved and no surviving
     *                  {@code #version}
     * @param vertex    the stage, which decides how {@code gl_Position},
     *                  {@code gl_FragData} and friends are rewritten
     * @return GLSL 450, without a {@code #version} line — {@link GlslPrep} writes it
     */
    String transpile(String flattened, boolean vertex);

    /** Named for log lines and sidecar provenance. */
    String name();

    /**
     * The full rewrite: every compatibility-profile construct replaced by a real
     * declaration.
     *
     * <h2>What it emits and why each is a uniform or an attribute</h2>
     *
     * <p>Nothing may keep a {@code gl_} prefix — glslang rejects the reserved
     * prefix outright — so each built-in becomes an ordinary identifier that the
     * runtime binds:
     *
     * <ul>
     *   <li><b>{@code gl_TextureMatrix[N]}</b> → {@code u_textureMatrixN}, one
     *       {@code uniform mat4} per index actually used. Deliberately not a
     *       {@code uniform mat4[]}: an array is hoisted out of {@code _mtl_u} by
     *       SPIRV-Cross into a Metal buffer slot bgfx never fills, so it would be
     *       unreachable. See the note at the emission site.</li>
     *   <li><b>{@code gl_MultiTexCoordN}</b> → {@code a_texcoordN}, a vertex
     *       attribute. Named with the {@code a_} prefix bgfx's {@code s_attribName}
     *       table expects, so its vertex descriptor picks it up.</li>
     *   <li><b>{@code gl_Vertex}</b> → {@code a_position}, an attribute. Always
     *       {@code vec4} in the compatibility profile, and every use in the pack is
     *       arithmetic where a {@code vec4} is valid.</li>
     *   <li><b>{@code gl_Color}</b> → {@code a_color0}, an attribute.</li>
     *   <li><b>{@code gl_Normal}</b> → {@code a_normal}, an attribute.</li>
     *   <li><b>{@code gl_ModelViewMatrix} / {@code gl_ProjectionMatrix} /
     *       {@code gl_ModelViewProjectionMatrix} / {@code gl_NormalMatrix}</b> →
     *       {@code u_thermiteModelView}, {@code u_projection},
     *       {@code u_modelViewProjection}, {@code u_normalMatrix}. Plain
     *       {@code mat4}/{@code mat3} uniforms the runtime binds.</li>
     * </ul>
     *
     * <h2>Why the names are not the obvious ones</h2>
     *
     * <p>bgfx owns a fixed set of <em>predefined</em> uniform names — {@code u_view},
     * {@code u_proj}, {@code u_model}, {@code u_modelView}, {@code u_viewProj} and
     * ten more ({@code s_predefinedName} in {@code bgfx.cpp}). Passing any of them
     * to {@code bgfx_create_uniform} returns {@code BGFX_INVALID_HANDLE}, because
     * bgfx fills those itself via {@code bgfx_set_view_transform}. A shader built
     * around {@code bgfx::setViewTransform} would therefore get a free model-view
     * matrix.
     *
     * <p>This renderer does not call {@code setViewTransform} — it binds vanilla's
     * matrices as user uniforms — so it cannot use the predefined slots, and
     * {@code u_modelView} is exactly the name that silently fails. It is
     * {@code u_thermiteModelView} for that reason: the {@code u_thermite} prefix
     * keeps every name we emit outside bgfx's reserved set. A name collision here
     * is invisible until the draw, where it presents as the member keeping its
     * zero value and the geometry collapsing to the origin.
     *
     * <h2>What it emits, continued</h2>
     *
     * <ul>
     *   <li><b>{@code gl_Fog.X}</b> → {@code u_fogX} and
     *       {@code gl_FogFragCoord} → {@code u_fogFragCoord}, all scalars or a
     *       {@code vec4}. The whole struct is declared because a shader may read
     *       any member.</li>
     *   <li><b>{@code ftransform()}</b> → {@code (u_modelViewProjection * a_position)},
     *       which is its definition.</li>
     *   <li><b>{@code attribute}</b> → {@code in}, <b>{@code varying}</b> →
     *       {@code out} in vertex and {@code in} in fragment.</li>
     * </ul>
     *
     * <h2>Ordering</h2>
     *
     * <p>Rewrites run longest-first. {@code gl_ModelViewProjectionMatrix} must be
     * replaced before {@code gl_ModelViewMatrix}, or the shorter one matches inside
     * the longer and produces {@code u_modelViewProjection}; likewise
     * {@code gl_FogFragCoord} before {@code gl_Fog}. This is the kind of mistake
     * that produces a plausible-looking shader that is wrong, so the ordering is
     * asserted by a test.
     */
    final class Standard implements PackTranspiler {

        @Override
        public String transpile(String flattened, boolean vertex) {
            StringBuilder decls = new StringBuilder();

            // The contract says the input carries no #version, and PackSource
            // strips them. Dropping any survivor here costs one regex and removes
            // a whole failure class: GlslPrep prepends "#version 450", so a stray
            // one lands mid-file, where it is not a diagnostic about versions but
            // a bare syntax error far from the cause.
            String out = flattened.replaceAll("(?m)^\\s*#version[^\\n]*\\n?", "");

            // Texture matrices: rename, and declare one plain `mat4` per index used.
            //
            // Per index rather than a `uniform mat4 u_textureMatrix[N]` array, and
            // that is load-bearing. bgfx's Metal backend fills exactly one constant
            // buffer — the struct argument named `_mtl_u` at [[buffer(0)]], asserted
            // in renderer_mtl.cpp's processArguments — while SPIRV-Cross hoists a
            // uniform *array* into its own argument. The array form landed at
            // [[buffer(1)]], which is where bgfx binds the vertex stream, so the
            // value could never be written no matter what handle we created: every
            // UV came out (0,0), terrain sampled one texel and looked flat-black,
            // and cutout foliage never discarded. Scalar mat4s stay inside
            // McUniforms, inside _mtl_u, and are reachable by bgfx_set_uniform.
            //
            // Each index gets its own declaration and its own replacement, keyed on
            // the concrete index, so `[1]` cannot be handled by a rule for `[0]`.
            if (out.contains("gl_TextureMatrix")) {
                java.util.TreeSet<Integer> indices = new java.util.TreeSet<>();
                java.util.regex.Matcher tm = java.util.regex.Pattern
                        .compile("\\bgl_TextureMatrix\\s*\\[\\s*(\\d+)\\s*\\]").matcher(out);
                while (tm.find()) indices.add(Integer.parseInt(tm.group(1)));
                for (int i : indices) {
                    decls.append("uniform mat4 u_textureMatrix").append(i).append(";\n");
                    out = out.replaceAll("\\bgl_TextureMatrix\\s*\\[\\s*" + i + "\\s*\\]",
                            "u_textureMatrix" + i);
                }
                // Any surviving bracket form is an index this pass could not
                // evaluate (a loop variable, say). Neither pack uses one, and
                // leaving it would break the no-`gl_`-identifier contract, so make
                // it a plain rename and let the compiler reject an undeclared name
                // rather than silently emit something wrong.
                out = out.replaceAll("\\bgl_TextureMatrix\\b", "u_textureMatrix");
            }

            // Vertex attributes. `a_` names so bgfx's descriptor lookup finds them.
            //
            // Note the index is part of the *name* here — `gl_MultiTexCoord0`, not
            // `gl_MultiTexCoord[0]` — so a bracket-index scan does not apply. Using
            // one left the construct untouched and made this the single largest
            // source of compile errors.
            // The declared width must equal the width of the stream bgfx binds to
            // that name, or the program fails to create: bgfx takes the Metal
            // vertex format from the *pipeline's* VertexFormat, not from the
            // shader, and Metal refuses to read a float2 stream into a float4
            // input. Vanilla's terrain layout supplies float2 at a_texcoord0.
            //
            // Every use site therefore gets an explicit widening rather than a
            // bare reference. GLSL does *not* promote `mat4 * vec2` — that is a
            // type error, not an implicit w=1 — so `gl_TextureMatrix0 *
            // gl_MultiTexCoord0` has to become `u_textureMatrix0 *
            // vec4(a_texcoord0, 0.0, 1.0)`. `.t` is an alias for `.y` in GLSL
            // (not `.w`), so the comparison uses are already correct against a
            // vec2 and widening them costs nothing.
            if (out.contains("gl_MultiTexCoord")) {
                java.util.TreeSet<Integer> coords = new java.util.TreeSet<>();
                java.util.regex.Matcher cm = java.util.regex.Pattern
                        .compile("\\bgl_MultiTexCoord(\\d+)\\b").matcher(out);
                while (cm.find()) coords.add(Integer.parseInt(cm.group(1)));
                for (int i : coords) {
                    if (i == 1) {
                        // gl_MultiTexCoord1 is the lightmap coordinate. Vanilla
                        // passes it as int2 at a_texcoord2 (its own terrain shader
                        // declares `int2 a_texcoord2 [[attribute(3)]]` and feeds it
                        // to `UV2`), and the pack reads it only through
                        // `gl_TextureMatrix1 * gl_MultiTexCoord1`, so an integer
                        // stream is what actually holds the value. Converting to
                        // float here is what the compatibility profile did anyway.
                        // `flat` is required, not stylistic: GLSL forbids
                        // interpolation of an integer varying, and glslang rejects
                        // a bare `in ivec2` in a fragment stage with "must be
                        // qualified as flat in". Vertex-stage inputs cannot carry
                        // an interpolation qualifier at all, so it is only added
                        // on the fragment side.
                        decls.append(vertex ? "in ivec2 a_texcoord2;\n"
                                : "flat in ivec2 a_texcoord2;\n");
                        out = out.replaceAll("\\bgl_MultiTexCoord1\\b",
                                "vec4(vec2(a_texcoord2), 0.0, 1.0)");
                    } else {
                        decls.append("in vec2 a_texcoord").append(i).append(";\n");
                        out = out.replaceAll("\\bgl_MultiTexCoord" + i + "\\b",
                                "vec4(a_texcoord" + i + ", 0.0, 1.0)");
                    }
                }
            }
            // The attribute is vec3 because that is what the stream holds — vanilla
            // supplies three floats and its own terrain shader declares
            // `float3 a_position [[attribute(0)]]`. bgfx derives the vertex format
            // from the declared type, so a vec4 input would bind a float4 format to
            // a 3-float stream, read the next vertex's x as this one's w, and
            // collapse the geometry through the w divide.
            //
            // But gl_Vertex is a vec4 in the compatibility profile, and the pack
            // relies on that in places: `vec4 position = matrix * gl_ModelViewMatrix
            // * gl_Vertex;` needs a vec4 operand or glslang rejects the multiply.
            // So the substitution restores w explicitly rather than using the bare
            // attribute. `vec4(a_position, 1.0)` is valid everywhere gl_Vertex is
            // used — as a matrix operand, as `.xyz`, and in an assignment — so no
            // call site needs to be distinguished.
            if (out.contains("gl_Vertex")) {
                decls.append("in vec3 a_position;\n");
                out = out.replaceAll("\\bgl_Vertex\\b(?![A-Za-z0-9_])", "vec4(a_position, 1.0)");
            }
            out = replaceWithDecl(out, decls, "gl_Color", "a_color0", "in vec4 a_color0;");
            out = replaceWithDecl(out, decls, "gl_Normal", "a_normal", "in vec3 a_normal;");

            // Matrices. Longest name first: gl_ModelViewProjectionMatrix contains
            // gl_ModelViewMatrix as a prefix, so the shorter one must not match
            // inside it.
            out = replaceWithDecl(out, decls, "gl_ModelViewProjectionMatrix",
                    "u_modelViewProjection", "uniform mat4 u_modelViewProjection;");
            out = replaceWithDecl(out, decls, "gl_NormalMatrix",
                    "u_normalMatrix", "uniform mat3 u_normalMatrix;");
            out = replaceWithDecl(out, decls, "gl_ModelViewMatrix",
                    "u_thermiteModelView", "uniform mat4 u_thermiteModelView;");
            out = replaceWithDecl(out, decls, "gl_ProjectionMatrix",
                    "u_projection", "uniform mat4 u_projection;");

            // Fog. gl_FogFragCoord before gl_Fog, or the struct prefix wins.
            out = replaceWithDecl(out, decls, "gl_FogFragCoord",
                    "u_fogFragCoord", "uniform float u_fogFragCoord;");
            if (out.contains("gl_Fog.")) {
                decls.append("uniform vec4 u_fogColor;\n")
                        .append("uniform float u_fogDensity;\n")
                        .append("uniform float u_fogStart;\n")
                        .append("uniform float u_fogScale;\n");
                out = out.replaceAll("\\bgl_Fog\\.color\\b", "u_fogColor")
                        .replaceAll("\\bgl_Fog\\.density\\b", "u_fogDensity")
                        .replaceAll("\\bgl_Fog\\.start\\b", "u_fogStart")
                        .replaceAll("\\bgl_Fog\\.scale\\b", "u_fogScale")
                        // Any member not covered above is left for the compiler to
                        // name, rather than silently rewritten to a wrong uniform.
                        .replaceAll("\\bgl_Fog\\b", "u_fog");
            }

            // MC 1.17+ core uniforms. Iris injects these into every pack shader;
            // this pack uses them in exactly one place (`gbuffers_basic`'s
            // GBUFFERS_LINE branch) and declares none of them, so without this the
            // line pipeline fails with four undeclared identifiers.
            //
            // They are not a compatibility-profile concept at all — they are the
            // modern vanilla vertex contract — so they map onto the same attribute
            // names gl_Vertex/gl_Normal already use. That is what the lines
            // pipeline actually carries: `Position(Float3) Color(UByte4)
            // Normal(Byte3) Generic(Float1)`, so a_position and a_normal are both
            // present and correctly wide. The two matrices become the same mat4
            // uniforms gl_ProjectionMatrix and gl_ModelViewMatrix already produce,
            // so a shader that mentions both spellings still declares each once.
            out = replaceWithDecl(out, decls, "vaPosition", "a_position", "in vec3 a_position;");
            out = replaceWithDecl(out, decls, "vaNormal", "a_normal", "in vec3 a_normal;");
            out = replaceWithDecl(out, decls, "projectionMatrix",
                    "u_projection", "uniform mat4 u_projection;");
            out = replaceWithDecl(out, decls, "modelViewMatrix",
                    "u_thermiteModelView", "uniform mat4 u_thermiteModelView;");

            // ftransform() is the definition of the fixed-function vertex path.
            //
            // The product needs a vec4 operand: a_position is vec3 (see the gl_Vertex
            // note above), and `mat4 * vec3` is a type error. `vec4(a_position, 1.0)`
            // is also what gl_Vertex expands to, so the two paths agree.
            if (out.contains("ftransform")) {
                decls.append("uniform mat4 u_modelViewProjection;\n");
                out = out.replaceAll("\\bftransform\\s*\\(\\s*\\)",
                        "(u_modelViewProjection * vec4(a_position, 1.0))");
                // ftransform implies a position attribute even if gl_Vertex was
                // never written.
                if (!decls.toString().contains("in vec3 a_position;")) {
                    decls.append("in vec3 a_position;\n");
                }
            }

            // Legacy declaration keywords.
            //
            // The optional interpolation qualifier is part of the match, not a
            // separate rule: the compatibility profile allows `flat varying vec3 x`
            // and Bliss uses that form 185 times. An anchored `^\s*varying` missed
            // every one of them, so they reached glslang unchanged and failed with
            // "no longer supported in core profile" — 74 stages' worth of failures
            // that looked like a shader-pack problem rather than a regex gap.
            //
            // The qualifier is carried through unchanged, which is correct on both
            // sides: `flat varying` becomes `flat out` in the vertex stage (an
            // integer output must be flat) and `flat in` in the fragment stage.
            String interp = "((?:flat|smooth|noperspective)\\s+)?";
            out = out.replaceAll("(?m)^(\\s*)" + interp + "attribute\\s+", "$1$2in ");
            out = out.replaceAll("(?m)^(\\s*)" + interp + "varying\\s+",
                    vertex ? "$1$2out " : "$1$2in ");

            // OptiFine's shadow sampling.
            //
            // `shadow2D(s, vec3)` is not GLSL — it is an OptiFine builtin returning a
            // `vec4` whose `.x` is the comparison result and `.z` is the depth. The
            // pack relies on both: `.x` reads the shadow factor, `.z` reads the depth
            // back, and two call sites use the whole vec4.
            //
            // The type of `s` decides what the right GLSL is, and that type is not
            // knowable here: `lib/uniforms.glsl` declares `shadowtex0` as
            // `sampler2D` under `#ifdef COMPOSITE1` and `sampler2DShadow` otherwise,
            // so the same name changes type per program. Rather than guess, emit
            // both overloads and let the compiler's overload resolution pick —
            // it has the declaration, which is exactly the information this pass
            // does not.
            if (out.contains("shadow2D")) {
                decls.append("""
                        vec4 thermite_shadow2D(sampler2DShadow s, vec3 c) {
                            return vec4(texture(s, c), 0.0, c.z, 1.0);
                        }
                        vec4 thermite_shadow2D(sampler2D s, vec3 c) {
                            return texture(s, c.xy);
                        }
                        """);
                out = out.replaceAll("\\bshadow2DLod\\s*\\(", "thermite_shadow2DLod(")
                        .replaceAll("\\bshadow2D\\s*\\(", "thermite_shadow2D(");
                if (out.contains("thermite_shadow2DLod(")) {
                    decls.append("""
                            vec4 thermite_shadow2DLod(sampler2DShadow s, vec3 c, float l) {
                                return vec4(textureLod(s, c, l), 0.0, c.z, 1.0);
                            }
                            """);
                }
            }

            // Texture function renames, longest first.
            //
            // texelFetch2D and the *ARB suffix forms are OptiFine-isms, not GLSL:
            // Bliss uses texelFetch2D 151 times and texture2DGradARB 7 times, and
            // neither name exists in core GLSL, so every call fails with "no
            // matching overloaded function found". They are straight renames onto
            // the core spellings, which take the same arguments.
            //
            // `texture2DGradARB(s, uv, dPdx, dPdy)` -> `textureGrad(s, uv, dPdx,
            // dPdy)`, and `texelFetch2D(s, ivec2, int)` -> `texelFetch(...)`.
            // The ARB forms must come before the plain ones, or `texture2DGradARB(`
            // is partly matched by a `texture2D` rule and becomes the nonsense
            // `textureGradARB(`.
            out = out.replaceAll("\\btexture2DGradARB\\s*\\(", "textureGrad(")
                    .replaceAll("\\btexture2DLodARB\\s*\\(", "textureLod(")
                    .replaceAll("\\btextureCubeGradARB\\s*\\(", "textureGrad(")
                    .replaceAll("\\btexelFetch2D\\s*\\(", "texelFetch(")
                    .replaceAll("\\btexture2DLod\\s*\\(", "textureLod(")
                    .replaceAll("\\btexture2DGrad\\s*\\(", "textureGrad(")
                    .replaceAll("\\btexture2DProj\\s*\\(", "textureProj(")
                    .replaceAll("\\btexture2D\\s*\\(", "texture(")
                    .replaceAll("\\btextureCubeLod\\s*\\(", "textureLod(")
                    .replaceAll("\\btextureCube\\s*\\(", "texture(");

            if (!vertex) {
                out = declareFragData(out, decls);
            }

            // Insert the declarations after any leading comment / preprocessor
            // block, which is where a real GLSL declaration may legally go.
            String declarations = decls.toString();
            if (!declarations.isEmpty()) {
                int at = insertPoint(out);
                out = out.substring(0, at) + declarations + out.substring(at);
            }
            return out;
        }

        /**
         * Replaces {@code from} with {@code to} and appends its declaration, but
         * only if the identifier is actually present — a shader that never uses
         * {@code gl_Normal} must not grow an unused attribute, because bgfx builds
         * its vertex layout from what is declared and an extra stream costs a
         * binding slot.
         */
        private static String replaceWithDecl(String src, StringBuilder decls,
                                              String from, String to, String declaration) {
            if (!src.contains(from)) return src;
            if (!decls.toString().contains(declaration)) decls.append(declaration).append('\n');
            return src.replaceAll("\\b" + java.util.regex.Pattern.quote(from) + "\\b", to);
        }

        private static String declareFragData(String src, StringBuilder decls) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("gl_FragData\\s*\\[\\s*(\\d+)\\s*\\]").matcher(src);
            java.util.TreeSet<Integer> indices = new java.util.TreeSet<>();
            while (m.find()) indices.add(Integer.parseInt(m.group(1)));
            String out = m.reset().replaceAll("fragData$1");
            for (int i : indices) {
                decls.append("layout(location = ").append(i).append(") out vec4 fragData")
                        .append(i).append(";\n");
            }
            if (out.contains("gl_FragColor")) {
                if (indices.isEmpty()) {
                    decls.append("layout(location = 0) out vec4 fragData0;\n");
                }
                out = out.replaceAll("\\bgl_FragColor\\b", "fragData0");
            }
            return out;
        }

        /**
         * Index just past the last leading comment or preprocessor line.
         *
         * <p>Tracks block-comment state: a pack's banner is a multi-line comment, so
         * checking only the first line's prefix puts the declarations inside it,
         * where they are invisible and every reference is an undeclared identifier.
         */
        private static int insertPoint(String src) {
            int pos = 0;
            boolean inBlockComment = false;
            for (String line : src.split("\n", -1)) {
                String t = line.strip();
                if (inBlockComment) {
                    pos += line.length() + 1;
                    if (t.contains("*/")) inBlockComment = false;
                    continue;
                }
                if (t.startsWith("/*")) {
                    pos += line.length() + 1;
                    if (!t.contains("*/")) inBlockComment = true;
                    continue;
                }
                if (t.isEmpty() || t.startsWith("//") || t.startsWith("#extension")
                        || t.startsWith("#pragma") || t.startsWith("#version")
                        || t.startsWith("#define") || t.startsWith("#ifdef")
                        || t.startsWith("#ifndef") || t.startsWith("#if")) {
                    pos += line.length() + 1;
                    continue;
                }
                break;
            }
            return Math.min(pos, src.length());
        }

        @Override
        public String name() {
            return "standard";
        }
    }

    /**
     * The minimum viable implementation: the rewrites that are unambiguous
     * without knowing the surrounding declaration.
     *
     * <h2>What it does</h2>
     *
     * <ul>
     *   <li>{@code texture2D} → {@code texture}, {@code texture2DLod} →
     *       {@code textureLod}, {@code shadow2D} → {@code texture}. The first two
     *       are pure renames.</li>
     *   <li>{@code gl_FragData[N]} → a numbered {@code out}, with the declaration
     *       inserted. {@code DRAWBUFFERS} is ignored here; the indices actually
     *       written are the ones that must exist.</li>
     * </ul>
     *
     * <h2>What it deliberately does not do, and why each is a real gap</h2>
     *
     * <ul>
     *   <li><b>{@code gl_Vertex}, {@code gl_Color}, {@code gl_MultiTexCoord0},
     *       {@code gl_ModelViewMatrix}, {@code gl_ProjectionMatrix},
     *       {@code gl_TextureMatrix}, {@code gl_Normal}, {@code gl_Fog.*},
     *       {@code gl_FogFragCoord}, {@code ftransform()}</b> — each needs a
     *       declaration whose type depends on use. {@code gl_Vertex} is a
     *       {@code vec4}; a naive substitution of {@code vec4(a_position, 1.0)}
     *       inside a {@code mat4 * vec4} works, but the same substitution inside
     *       {@code float x = gl_Vertex;} silently changes meaning. These are left
     *       untouched so the compiler names them.</li>
     *   <li><b>{@code shadow2D(...).z}</b> — the one rewrite that is actively
     *       wrong to do textually. In OptiFine {@code shadow2D} returns a
     *       {@code vec4} whose {@code .z} is the depth and {@code .x} the
     *       comparison result; a plain {@code texture()} against a
     *       {@code sampler2DShadow} returns a {@code float}, so {@code .z} is
     *       invalid, and against a {@code sampler2D} a {@code vec3} coordinate is
     *       invalid. Resolving it needs the call site. It is left alone
     *       on purpose.</li>
     * </ul>
     *
     * <p>Leaving these in place means a program that uses them fails to compile
     * with the builtin named in the error, instead of producing a plausible
     * artifact that renders wrongly. That is the correct failure mode for a stub.
     */
    final class Identity implements PackTranspiler {

        @Override
        public String transpile(String flattened, boolean vertex) {
            String out = flattened
                    // Longest first: `texture2DLod(` must not be partly matched by
                    // a `texture2D(` rule.
                    .replaceAll("\\btexture2DLod\\s*\\(", "textureLod(")
                    .replaceAll("\\btexture2DGrad\\s*\\(", "textureGrad(")
                    .replaceAll("\\btexture2DProj\\s*\\(", "textureProj(")
                    .replaceAll("\\btexture2D\\s*\\(", "texture(")
                    .replaceAll("\\btextureCubeLod\\s*\\(", "textureLod(")
                    .replaceAll("\\btextureCube\\s*\\(", "texture(")
                    // OptiFine shadows: see the class note. Renamed to `texture`
                    // only so the diagnostic mentions a real function; the call
                    // still fails, which is intended.
                    .replaceAll("\\bshadow2DLod\\s*\\(", "textureLod(")
                    .replaceAll("\\bshadow2D\\s*\\(", "texture(");

            if (!vertex) {
                out = declareFragData(out);
                out = out.replaceAll("\\bgl_FragColor\\b", "fragData0");
            }
            return out;
        }

        /**
         * Hoists {@code gl_FragData[N]} to {@code fragDataN} and declares each
         * index it finds.
         *
         * <p>Declared indices come from the writes, not from
         * {@code DRAWBUFFERS}. That is the safer direction for a stub: a shader
         * that writes {@code gl_FragData[1]} into an attachment that was never
         * declared fails to compile, whereas declaring an attachment nothing
         * writes is merely an unused output.
         */
        private static String declareFragData(String src) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("gl_FragData\\s*\\[\\s*(\\d+)\\s*\\]")
                    .matcher(src);
            java.util.TreeSet<Integer> indices = new java.util.TreeSet<>();
            while (m.find()) {
                indices.add(Integer.parseInt(m.group(1)));
            }
            String rewritten = m.reset().replaceAll("fragData$1");
            if (indices.isEmpty()) return rewritten;

            StringBuilder decl = new StringBuilder();
            for (int i : indices) {
                decl.append("layout(location = ").append(i).append(") out vec4 fragData")
                        .append(i).append(";\n");
            }
            // After any leading `#extension` directives, before the first
            // declaration. Appending at the end would put the declaration after
            // `main`, which is a syntax error.
            int insert = insertPoint(rewritten);
            return rewritten.substring(0, insert) + decl + rewritten.substring(insert);
        }

        /**
         * Index just past the last leading comment / preprocessor line.
         *
         * <p>Tracks block-comment state. A first attempt here skipped any line
         * beginning {@code /*} and then stopped at the next line, which for a pack
         * is the ASCII-art banner inside a multi-line comment — so the emitted
         * declarations landed <em>inside</em> that comment and every write to them
         * was an undeclared identifier. Line-prefix checks alone cannot see that.
         */
        private static int insertPoint(String src) {
            int pos = 0;
            boolean inBlockComment = false;
            for (String line : src.split("\n", -1)) {
                String t = line.strip();
                if (inBlockComment) {
                    pos += line.length() + 1;
                    if (t.contains("*/")) inBlockComment = false;
                    continue;
                }
                if (t.startsWith("/*")) {
                    pos += line.length() + 1;
                    // `/* ... */` closed on the same line does not open a block.
                    if (!t.contains("*/")) inBlockComment = true;
                    continue;
                }
                if (t.isEmpty() || t.startsWith("//")
                        || t.startsWith("#extension") || t.startsWith("#pragma")
                        || t.startsWith("#version")) {
                    pos += line.length() + 1;
                    continue;
                }
                break;
            }
            return Math.min(pos, src.length());
        }

        @Override
        public String name() {
            return "identity";
        }
    }
}
