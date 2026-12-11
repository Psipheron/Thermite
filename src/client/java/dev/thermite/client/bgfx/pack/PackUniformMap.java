package dev.thermite.client.bgfx.pack;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Translates the uniform blocks vanilla supplies into the members a pack program
 * reads.
 *
 * <h2>The problem</h2>
 *
 * <p>Vanilla hands the render pass named std140 blocks — {@code setUniform("Projection",
 * slice)}, {@code setUniform("DynamicTransforms", slice)} — and the pass expands
 * each into its members by the sidecar's offsets. A pack program has one merged
 * block with entirely different member names ({@code gbufferModelView},
 * {@code sunVec}, …), so vanilla's blocks match nothing and every member would
 * stay zero.
 *
 * <h2>The geometry path</h2>
 *
 * <p>Complementary's terrain vertex stage computes:
 *
 * <pre>
 *   position    = gbufferModelViewInverse * u_thermiteModelView * gl_Vertex;
 *   gl_Position = u_projection * gbufferModelView * position;
 * </pre>
 *
 * <p>{@code u_projection} is vanilla's {@code Projection.ProjMat} and
 * {@code u_thermiteModelView} is {@code ChunkSection.ModelViewMat} <em>with the
 * chunk translation folded in</em> (see {@link #modelViewFor}). The gbuffer pair
 * is the same camera rotation and its transpose (see
 * {@link #GBUFFER_MODEL_VIEW}), so the product reduces exactly to vanilla's own
 * {@code ProjMat * ModelViewMat * vec4(Position + chunkOffset, 1.0)} — while
 * {@code position} also carries the player-relative world position the fragment
 * stage needs.
 */
public final class PackUniformMap {

    /** A matrix the pack reads, and where vanilla's copy of it lives. */
    private record Mat4(String packMember, String vanillaBlock, String vanillaMember) {}

    /**
     * Matrices that can be filled from a block vanilla already supplies.
     *
     * <p>{@code u_projection} is the same number the pack's own
     * {@code gl_ProjectionMatrix} resolves to, because the transpiler maps both
     * spellings onto that uniform. Pointing it at vanilla's {@code ProjMat} is
     * therefore exact, not approximate.
     *
     * <p>{@code u_thermiteModelView} is <b>not</b> a straight copy, which is why it
     * is handled separately in {@link #expand}. See {@link #modelViewFor}.
     *
     * <p>The pack member is {@code u_thermiteModelView}, not {@code u_modelView},
     * because the latter is a <em>bgfx predefined</em> name: {@code bgfx_create_uniform}
     * returns an invalid handle for it. See {@code PackTranspiler}'s "Why the names
     * are not the obvious ones". This string must match what the transpiler emits
     * or the member is never bound.
     */
    private static final Mat4[] FROM_VANILLA = {
            new Mat4("u_projection", "Projection", "ProjMat"),
    };

    /**
     * The pack uniform the chunk translation is folded into.
     *
     * <p>Iris builds {@code gl_ModelViewMatrix} for terrain as the camera model-view
     * <em>times the chunk origin</em>, so a pack's
     * {@code gbufferModelViewInverse * gl_ModelViewMatrix * gl_Vertex} lands the
     * section in the world. Vanilla does the equivalent addition explicitly in its
     * own terrain vertex shader:
     *
     * <pre>
     *   pos = Position + (ChunkPosition - CameraBlockPos) + CameraOffset;
     *   gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);
     * </pre>
     *
     * <p>Binding {@code ChunkSection.ModelViewMat} unchanged therefore draws every
     * section <em>at the camera</em>: all chunk geometry piles up in one place while
     * entities and particles, which do not read {@code ChunkSection}, render
     * correctly. That split — only terrain wrong — is the signature, and it is what
     * "terrain renders straggly" turned out to be.
     *
     * <p>So the translation is multiplied in here: {@code ModelViewMat *
     * translate(ChunkPosition - CameraBlockPos + CameraOffset)}. That is the same
     * product Iris' {@code gl_ModelViewMatrix} carries.
     */
    private static final String PACK_MODEL_VIEW = "u_thermiteModelView";

    /**
     * The normal matrix, which the pack uses as {@code normalize(M * a_normal)}.
     *
     * <p>It is a {@code mat3} block member (sidecar kind 2) that nothing bound, so
     * it stayed zero and the vertex stage computed {@code normalize(vec3(0))} —
     * NaN. NaN does not fail loudly: it survives the varying interpolation and
     * poisons the lighting term, and <em>which</em> fragments end up dark depends
     * on the face's normal direction and the view angle. That is exactly the
     * reported shape — dark patches that appear at some angles, on some faces, in
     * some chunks — rather than a uniformly wrong image.
     *
     * <p>The value is the inverse-transpose of the upper-left 3x3 of the matrix the
     * normals are transformed by, which is the definition of a normal matrix; the
     * 3x3 inverse is written out rather than pulled from a library because it is
     * only ever 3x3 here.
     */
    private static final String NORMAL_MATRIX = "u_normalMatrix";

    /** The block holding the per-section origin. */
    private static final String CHUNK_SECTION_BLOCK = "ChunkSection";
    private static final String CHUNK_POSITION = "ChunkPosition";
    /** The block holding the camera's block origin and sub-block offset. */
    private static final String GLOBALS_BLOCK = "Globals";
    private static final String CAMERA_BLOCK_POS = "CameraBlockPos";
    private static final String CAMERA_OFFSET = "CameraOffset";

    /**
     * The block holding the fog colour, and the member inside it.
     *
     * <p>Used as the source for {@code skyColor}, because it is the only sky-ish
     * colour a terrain draw actually receives. See {@link #derived}.
     */
    private static final String FOG_BLOCK = "Fog";
    private static final String FOG_COLOUR = "FogColor";

    /**
     * The viewport size, which the pack divides screen coordinates by.
     *
     * <p>This is the cause of terrain that goes black only in certain places and
     * changes as the camera moves. Complementary computes, in the fragment stage:
     *
     * <pre>
     *   float3 screenPos = float3(gl_FragCoord.xy
     *                             / float2(_mtl_u.viewWidth, _mtl_u.viewHeight), ...);
     *   float3 viewPos   = ScreenToView(screenPos, ...);
     *   float  lViewPos  = length(viewPos);
     *   float3 nViewPos  = normalize(viewPos);
     * </pre>
     *
     * <p>With {@code viewWidth}/{@code viewHeight} unbound they are 0, so that
     * division is {@code x/0} = Inf — or NaN at {@code gl_FragCoord == 0}, which is
     * why the first column and row of a 0-based corner is where a perfectly
     * straight band would start. Everything downstream ({@code viewPos},
     * {@code lViewPos}, {@code nViewPos}, and through them the whole lighting term:
     * {@code DoLighting}, shadow bias, fog) is then Inf/NaN, and <em>where</em> the
     * result lands dark depends on {@code gl_FragCoord}, i.e. on screen position —
     * which is exactly why the pattern shifted as the camera moved.
     *
     * <p>Vanilla has both numbers in {@code Globals.ScreenSize} (a {@code vec2}).
     * The pack wants them as two separate floats named differently, so they are
     * unpacked here rather than aliased.
     */
    private static final String SCREEN_SIZE = "ScreenSize";
    private static final String PACK_VIEW_WIDTH = "viewWidth";
    private static final String PACK_VIEW_HEIGHT = "viewHeight";

    /**
     * {@code gbufferProjectionInverse}, which {@code ScreenToView} inverts with.
     *
     * <p>The fragment stage rebuilds the view-space position of every fragment:
     *
     * <pre>
     *   float4 iProjDiag = float4(P[0].x, P[1].y, P[2].zw);
     *   float3 p3        = pos * 2.0 - 1.0;
     *   float4 viewPos   = iProjDiag * p3.xyzz + P[3];
     *   return viewPos.xyz / viewPos.w;
     * </pre>
     *
     * <p>With {@code gbufferProjectionInverse} left at its zero default every one of
     * those terms is zero, so the return is {@code 0/0} = NaN. That NaN becomes
     * {@code viewPos}, {@code lViewPos} and {@code nViewPos}, and from there the
     * whole {@code DoLighting} term — which is why the surface went black, and why
     * it was per-pixel: {@code pos} is derived from {@code gl_FragCoord}.
     *
     * <p>It is computed rather than read because vanilla has no inverse-projection
     * member; only {@code Projection.ProjMat} exists, and the pack needs its
     * inverse.
     */
    private static final String PROJECTION_INVERSE = "gbufferProjectionInverse";

    /**
     * The two gbuffer matrices, as separate members because they are not equal.
     *
     * <p>These were previously both forced to the identity, on the theory that they
     * only ever appear as {@code gbufferModelViewInverse * M * v} followed by
     * {@code gbufferModelView}, so an equal pair cancels. That reasoning holds for
     * {@code gl_Position} — but it is <b>wrong</b> for {@code vertexPos}, which the
     * vertex stage exports on its own and the fragment stage reads as a
     * player-relative world position:
     *
     * <pre>
     *   position      = gbufferModelViewInverse * u_thermiteModelView * gl_Vertex;
     *   vertexPos     = position.xyz;            // fragment: playerPos
     *   gl_Position   = u_projection * gbufferModelView * position;
     * </pre>
     *
     * <p>With both at identity, {@code vertexPos} is {@code R * (v + t)} — a
     * <em>view-space</em> position, rotated by the camera — while the fragment stage
     * treats it as world space and computes {@code worldPos = playerPos +
     * cameraPosition}. Every world-space lookup (block grid, AO, shadow, cloud
     * shadow) is then rotated away from where the geometry actually is. That is
     * shading, not geometry, which is why the picture still had a terrain silhouette
     * while its lighting was wrong.
     *
     * <p>Vanilla's {@code ModelViewMat} is a pure rotation {@code R} — the camera
     * position is applied to the vertex data, not the matrix (see
     * {@link #modelViewFor}). So the pair Iris supplies is:
     *
     * <pre>
     *   gbufferModelView        = R
     *   gbufferModelViewInverse = R^T   (= R^-1, since R is orthonormal)
     * </pre>
     *
     * <p>This leaves {@code gl_Position} bit-identical:
     * {@code R^T * R * T(t) = T(t)}, so {@code position = v + t} and
     * {@code gl_Position = R * (v + t)} — exactly vanilla's own
     * {@code ProjMat * ModelViewMat * vec4(pos, 1.0)} — while {@code vertexPos} now
     * carries the player-relative world position the fragment stage assumes.
     */
    private static final String GBUFFER_MODEL_VIEW = "gbufferModelView";
    private static final String GBUFFER_MODEL_VIEW_INVERSE = "gbufferModelViewInverse";

    /**
     * The texture matrices, as <em>separate scalar uniforms</em> rather than a
     * {@code mat4[]}.
     *
     * <p>Every pack UV is {@code u_textureMatrix[N] * gl_MultiTexCoordN}, so this
     * is the difference between terrain showing its texture and sampling a single
     * texel everywhere (which looks flat-black and never discards, so cutout
     * foliage stays opaque).
     *
     * <p>Why individual names and not an array: bgfx's Metal backend fills exactly
     * one constant buffer, the struct argument named {@code _mtl_u} at
     * {@code [[buffer(0)]]} ({@code processArguments} in {@code renderer_mtl.cpp};
     * it asserts that index). SPIRV-Cross hoists a uniform <em>array</em> out of the
     * block into its own argument — the pack artifacts carry
     * {@code constant spvUnsafeArray<float4x4, 2>& u_textureMatrix [[buffer(1)]]}
     * — and buffer 1 is where bgfx binds the vertex stream, so nothing this
     * renderer can call will ever write it. Declaring them as plain
     * {@code mat4}s keeps them inside {@code McUniforms}, inside {@code _mtl_u},
     * and therefore reachable by {@code bgfx_set_uniform}. See
     * {@code PackTranspiler}, which emits these names.
     *
     * <p>Identity is the correct value for <b>unit 0</b>, not a fallback. OptiFine's
     * texture matrices default to identity and a pack only sets a translation for
     * animated textures, so identity reproduces "no animation" exactly.
     *
     * <p><b>Unit 1 is not identity</b>: see {@link #LIGHTMAP_SCALE}.
     */
    private static final String TEXTURE_MATRIX_0 = "u_textureMatrix0";

    /**
     * The scale {@code u_textureMatrix1} applies, and why it is not identity.
     *
     * <p>{@code gl_TextureMatrix[1]} is the <em>lightmap</em> unit, applied to
     * {@code gl_MultiTexCoord1} — the vertex's {@code UV2} attribute. UV2 is
     * <b>not</b> normalised: vanilla packs the light levels as {@code light * 16},
     * so the range is {@code 0..240}, and vanilla's own terrain vertex stage
     * recovers a texture coordinate by dividing:
     *
     * <pre>
     *   minecraft_sample_lightmap: clamp((uv / 256.0) + 0.5 / 16.0, ...)
     * </pre>
     *
     * <p>Complementary does the same division through the matrix, because that is
     * where OptiFine/Iris put it. Its terrain vertex stage is:
     *
     * <pre>
     *   vec2 lmCoord = (gl_TextureMatrix[1] * gl_MultiTexCoord1).xy;
     *   return clamp((lmCoord - 0.03125) * 1.06667, 0.0, 1.0);
     * </pre>
     *
     * <p>The {@code -0.03125} is {@code -0.5/16} and the {@code 1.06667} is
     * {@code 16/15}, i.e. exactly the pair that turns {@code (light + 0.5) / 16}
     * into {@code light / 15}. That only holds if {@code lmCoord} already arrived
     * divided by 256.
     *
     * <p>With identity bound instead, the pack receives the raw {@code 0..240}: the
     * darkest possible light (0) arrives as 8, and
     * {@code (8 - 0.03125) * 1.06667 = 8.5} — clamped to <b>1.0</b>. So every
     * fragment reads full block light <em>and</em> full sky light no matter what
     * the level actually is. The visible result is that torches and daylight both
     * sit at maximum and the sun and sky barely change the picture — light levels
     * stop being information at all.
     *
     * <p>Bliss corroborates the convention from the other side: it ignores the
     * matrix and divides by hand ({@code gl_MultiTexCoord1.xy / 240.0}), which is
     * only necessary if nothing upstream has normalised the attribute.
     *
     * <p>Only the scale is set. A translation would place the sample at the texel
     * centre, but the pack's own {@code -0.5/16} already accounts for that, so
     * adding one here would cancel it and shift every light level by half a step.
     */
    private static final String TEXTURE_MATRIX_1 = "u_textureMatrix1";
    private static final float LIGHTMAP_SCALE = 1.0f / 256.0f;

    /**
     * This frame's camera rotation, cached from the last world draw.
     *
     * <p>The fullscreen post stages ({@code deferred1}, {@code composite}) are
     * recorded as their own passes and receive none of the per-chunk blocks, so
     * {@code gbufferModelView} and its inverse have no local source there. They are
     * still required: every screen-space reconstruction multiplies by them.
     * Capturing them from the terrain path is exact — it is the same camera, same
     * frame — and costs one assignment per world draw.
     *
     * <p>Identity until the first world draw of the process, which is the same
     * degradation terrain had before those members were supplied at all.
     */
    private static byte[] frameModelView;

    /**
     * This frame's fog/sky colour, cached from the last draw that received a
     * {@code Fog} block.
     *
     * <p>Same reason as {@link #frameModelView}: the fullscreen post stages are
     * handed no {@code Fog} block, but {@code skyColor} is what the pack derives its
     * entire ambient term from ({@code pow(skyColor, 0.75) * 0.85}). Left at zero
     * the deferred stage would light every surface with zero ambient, which is
     * exactly the black-world failure already diagnosed on the terrain path.
     *
     * <p>Null until the first draw that supplies fog; members are then left unbound
     * rather than written as zero.
     */
    private static byte[] frameFogColor;

    /**
     * Members that are constant for a frame and that a fullscreen stage needs.
     *
     * <p>A composite stage is handed <em>no</em> vanilla blocks at all, so every
     * member derived from {@code Globals} or {@code Projection} is missing there.
     * Several of them are load-bearing in exactly that position:
     *
     * <ul>
     *   <li>{@code viewWidth}/{@code viewHeight} — the deferred stage divides
     *       {@code gl_FragCoord} by these; zero is the documented Inf/NaN path.</li>
     *   <li>{@code cameraPosition} and its int/fract split — the lighting stage
     *       reconstructs a world position from depth and adds this to it. Zero puts
     *       every shadow lookup, AO sample and block-grid read at the origin.</li>
     *   <li>{@code near}/{@code far} — the linear-depth reconstruction divides by
     *       their difference.</li>
     * </ul>
     *
     * <p>All of them are the same numbers the world draw saw, in the same frame, so
     * caching is exact rather than an approximation. Captured only when the draw
     * actually supplied a {@code Globals} block, so a draw that cannot produce them
     * never overwrites the cache with nothing.
     */
    private static final java.util.Set<String> FRAME_CONSTANT = java.util.Set.of(
            "viewWidth", "viewHeight", "near", "far", "aspectRatio",
            "cameraPosition", "cameraPositionInt", "cameraPositionFract",
            "atlasSize", "sunAngle", "screenBrightness", "skyColor", "fogColor",
            // Light positions are view-space and derived from the cached
            // gbufferModelView, so they are as frame-constant as the rest. A
            // composite/composite1 stage is handed no blocks at all, and the
            // god-ray raymarch there uses shadowLightPosition — without this it
            // would be unbound and the march would start from (0,0,0).
            "sunPosition", "moonPosition", "shadowLightPosition");

    /** {@link #FRAME_CONSTANT} members as the last world draw produced them. */
    private static final Map<String, byte[]> frameConstant = new LinkedHashMap<>();

    /**
     * This frame's day phase, or NaN when there is no level; see
     * {@link #sunAngleFromLevel}.
     *
     * <p>Exposed for the shadow pass, which runs at the frame boundary — before any
     * world draw has derived {@link #FRAME_CONSTANT} — and still needs the sun angle
     * to orient the light. One implementation so the shadow matrices and the
     * {@code sunAngle} uniform can never disagree about what time it is.
     */
    public static float sunAngle() {
        return sunAngleFromLevel();
    }

    /**
     * This frame's camera world position as {@code {x, y, z}}, or the origin when
     * nothing has been derived yet.
     *
     * <p>Read from the same {@link #FRAME_CONSTANT} cache the fullscreen stages use,
     * for the same reason as {@link #sunAngle}: the shadow pass allocates its view
     * before the first world draw, so it cannot read a {@code Globals} block of its
     * own. The first frame of a process returns the origin, which puts the shadow
     * grid snap at {@code (0,0,0)} for one frame — a texel-shifted map, not a
     * broken one.
     */
    public static float[] cameraPosition() {
        byte[] cached = frameConstant.get("cameraPosition");
        if (cached == null || cached.length < 12) return new float[]{0.0f, 0.0f, 0.0f};
        return new float[]{
                readFloatLE(cached, 0), readFloatLE(cached, 4), readFloatLE(cached, 8)};
    }

    private PackUniformMap() {}

    /**
     * Pack member name to the bytes to bind, given the blocks vanilla supplied
     * for this draw.
     *
     * @param supplied block name to its raw std140 bytes, as the pass received them
     * @param blockOffsets per-block member name to std140 offset within that block
     * @return pack member name to the bytes {@code bgfx_set_uniform} should receive
     */
    public static Map<String, byte[]> expand(
            Map<String, byte[]> supplied,
            Map<String, Map<String, Integer>> blockOffsets) {
        return expand(supplied, blockOffsets, null);
    }

    /**
     * As {@link #expand(Map, Map)}, but for a draw into the shadow map.
     *
     * <p>A shadow draw differs from the same geometry's camera draw in exactly two
     * ways, and both matter:
     *
     * <ul>
     *   <li>{@code u_modelViewProjection} is {@code shadowProjection *
     *       shadowModelView}, not the camera product. The shadow vertex stage
     *       reconstructs world space with the two inverses and then projects with
     *       the two forward matrices, so feeding it the camera matrices makes every
     *       reconstructed position nonsense — see {@link PackShadowMatrices}.</li>
     *   <li>The four {@code shadow*} matrices have no vanilla source at all, so
     *       they are supplied from {@code shadow}.</li>
     * </ul>
     *
     * <p>Everything else — the chunk translation, the texture matrices, the
     * lightmap scale — is identical, which is why this is a parameter rather than a
     * second copy of {@code expand}.
     *
     * <p><b>Only</b> the shadow draw itself may pass a non-null {@code shadow}.
     * Every other draw still needs the four {@code shadow*} members bound as data —
     * the lighting stages turn a world position into a shadow-map coordinate with
     * them — and those are supplied from {@link PackShadow#matrices()} inside
     * {@code expand}. Forcing them here as well would make every world draw project
     * into the sun's ortho box instead of the camera's frustum.
     */
    public static Map<String, byte[]> expandForShadow(
            Map<String, byte[]> supplied,
            Map<String, Map<String, Integer>> blockOffsets,
            PackShadowMatrices.Set shadow) {
        return expand(supplied, blockOffsets, shadow);
    }

    private static Map<String, byte[]> expand(
            Map<String, byte[]> supplied,
            Map<String, Map<String, Integer>> blockOffsets,
            PackShadowMatrices.Set shadow) {

        Map<String, byte[]> out = new LinkedHashMap<>();

        // A fullscreen post stage: no blocks at all. Seed from the frame-constant
        // members the last world draw derived, so the stage sees the same viewport,
        // camera position and depth range terrain did. See FRAME_CONSTANT.
        if (supplied.isEmpty()) out.putAll(frameConstant);

        for (Mat4 m : FROM_VANILLA) {
            byte[] block = supplied.get(m.vanillaBlock());
            if (block == null) continue;
            Map<String, Integer> offsets = blockOffsets.get(m.vanillaBlock());
            if (offsets == null) continue;
            Integer at = offsets.get(m.vanillaMember());
            if (at == null || at + 64 > block.length) continue;
            byte[] mat = new byte[64];
            System.arraycopy(block, at, mat, 0, 64);
            out.put(m.packMember(), mat);
        }

        // Both are derived from the same ModelViewMat: u_thermiteModelView needs the
        // translation folded in for the position path, while u_normalMatrix must
        // exclude it because a normal is a direction.
        byte[] modelView = modelViewFor(supplied, blockOffsets);
        byte[] normalMatrix = normalMatrixFor(supplied, blockOffsets);
        if (modelView != null) out.put(PACK_MODEL_VIEW, modelView);
        if (normalMatrix != null) out.put(NORMAL_MATRIX, normalMatrix);

        // The viewport size, unpacked from Globals.ScreenSize. Without it the
        // fragment stage divides by zero; see SCREEN_SIZE. The pack declares these
        // as two scalars (sidecar kind 0), so each is one vec4 slot containing the
        // float in its first component.
        screenSize(supplied, blockOffsets, out);

        // The inverse projection, which ScreenToView uses to rebuild the view-space
        // position of every fragment. See PROJECTION_INVERSE.
        projectionInverse(supplied, blockOffsets, out);

        // Members the pack reads that vanilla does not name, but that are exactly
        // derivable from blocks it does supply. See {@link #derived}.
        derived(supplied, blockOffsets, out);

        // The gbuffer pair, both derived from ModelViewMat's rotation. These must
        // NOT be left equal, and must not be identity: see GBUFFER_MODEL_VIEW.
        gbufferModelView(supplied, blockOffsets, out);

        // Unit 0 is identity; unit 1 is the lightmap scale. They are plain `mat4`
        // block members (see the TEXTURE_MATRIX_* notes), so they are bound by name
        // exactly like any other pack member — no bracket-element form is involved.
        out.put(TEXTURE_MATRIX_0, identity4x4());
        out.put(TEXTURE_MATRIX_1, lightmapScale4x4());

        // The four shadow matrices. Vanilla has no shadow mapping, so these have no
        // source block at all — they are synthesised per frame (see
        // PackShadowMatrices) and are needed by both the shadow draw itself and
        // every deferred stage that samples the map.
        //
        // The explicit `shadow` parameter is the shadow draw's own projection; the
        // frame's set is used for the *data* every other draw needs. Falling back to
        // PackShadow.matrices() rather than skipping the members is what lets a
        // world stage build a shadow-map coordinate at all: GetShadowPos multiplies
        // by shadowModelView and shadowProjection, and zero matrices put every
        // lookup at the texture origin.
        PackShadowMatrices.Set shadowData = shadow != null ? shadow : PackShadow.matrices();
        if (shadowData != null) {
            out.put("shadowModelView", shadowData.modelView());
            out.put("shadowModelViewInverse", shadowData.modelViewInverse());
            out.put("shadowProjection", shadowData.projection());
            out.put("shadowProjectionInverse", shadowData.projectionInverse());
        }

        // Members the transpiler injects that no block names: see {@link #postStage}.
        // Filled for every draw, since some are needed by world stages too.
        postStage(supplied, blockOffsets, out, shadow);

        // Remember the frame-constant members for the fullscreen stages, which are
        // handed no blocks at all. Only a draw that actually supplied a Globals block
        // can produce them, so only such a draw updates the cache — otherwise the
        // GUI passes would clear it. See FRAME_CONSTANT.
        if (supplied.containsKey(GLOBALS_BLOCK)) {
            for (String name : FRAME_CONSTANT) {
                byte[] v = out.get(name);
                if (v != null) frameConstant.put(name, v);
            }
        }
        return out;
    }

    /**
     * The members the transpiler injects that no block vanilla supplies names for.
     *
     * <p>Called for <em>every</em> draw, not only fullscreen ones — the name is
     * historical (this was first written for the deferred chain), and the members
     * below are needed by world stages too. See {@link #modelViewProjection}.
     *
     * <h2>What is <em>not</em> here, and why</h2>
     *
     * <p>Measured from the prewarm artifacts: {@code deferred1}'s fragment stage
     * reads 99 block members, of which <b>94 are the same names terrain reads</b>.
     * The rest are the transpiler's own injected spellings, listed below. Duplicating
     * the other 94 here would be two copies of the same derivation drifting apart.
     *
     * <h2>Why the shared path also covers a fullscreen draw</h2>
     *
     * <p>A fullscreen pass receives no {@code ChunkSection} block, which used to
     * leave every {@code ModelViewMat}-derived member unbound — including
     * {@code gbufferModelView}, whose zero value collapses every screen-space
     * reconstruction to the origin. That gap is closed inside
     * {@link #gbufferModelView} (camera rotation cached from the world draw) and
     * {@link #derived} (fog colour cached likewise), so {@code skyColor},
     * {@code fogColor} and the gbuffer pair are present there without anything
     * being repeated in this method.
     *
     * <h2>Fog</h2>
     *
     * <p>{@code u_fogColor}, {@code u_fogDensity}, {@code u_fogStart} and
     * {@code u_fogScale} are what the {@code gl_Fog} struct became. The transpiler
     * emits them because the pack mentions {@code gl_Fog} in paths that are live
     * ({@code mainFog.glsl}'s lava fog, {@code deferred1}'s vertex stage), and SPIRV
     * reflection reports them even where a branch is compiled out — they are in the
     * block layout, so they have to be given values.
     *
     * <p>Three of the four are <b>derived</b>, not read: vanilla's {@code Fog} block
     * has no {@code FogStart}, {@code FogScale} or {@code FogDensity} member at all
     * (its layout is {@code FogColor} plus six range floats). Iris synthesises the
     * struct from {@code FogEnvironmentalStart/End}, and that is reproduced here —
     * see the body.
     */
    private static void postStage(Map<String, byte[]> supplied,
                                  Map<String, Map<String, Integer>> blockOffsets,
                                  Map<String, byte[]> out,
                                  PackShadowMatrices.Set shadow) {
        // u_modelViewProjection, which is what ftransform() expands to:
        //
        //   gl_Position = u_modelViewProjection * vec4(a_position, 1.0);
        //
        // Not identity in general: 26 pack stages declare it and many are ordinary
        // world stages — gbuffers_entities, gbuffers_hand, gbuffers_textured,
        // gbuffers_block and shadow all list it. The value therefore comes from
        // whichever model-view this draw has; see {@link #modelViewProjection}.
        modelViewProjection(supplied, blockOffsets, out, shadow);

        // The gl_Fog members, from vanilla's Fog block. Absent when the pass gets no
        // Fog block, which leaves them zero — the same degradation as before.
        byte[] fog = supplied.get(FOG_BLOCK);
        Map<String, Integer> fogAt = blockOffsets.get(FOG_BLOCK);
        if (fog == null || fogAt == null) return;

        Integer colourAt = fogAt.get(FOG_COLOUR);
        if (colourAt != null && colourAt + 16 <= fog.length) {
            // u_fogColor is a vec4 (the transpiler declares it that way), unlike the
            // pack's own vec3 fogColor, so the whole padded std140 vec4 is copied.
            byte[] colour = new byte[16];
            System.arraycopy(fog, colourAt, colour, 0, 16);
            out.put("u_fogColor", colour);
        }

        // Density/start/scale, which Iris derives from the same block rather than
        // reading directly. Its definition of the gl_Fog struct is:
        //
        //   iris_FogParameters(iris_FogColor, iris_FogDensity, iris_FogStart,
        //                      iris_FogEnd, 1.0 / (iris_FogEnd - iris_FogStart))
        //     start   = FogEnvironmentalStart
        //     scale   = 1 / (FogEnvironmentalEnd - FogEnvironmentalStart)
        //     density = 0
        //
        // (CommonTransformer.java, "must be defined and valid in all shader passes,
        // including composite passes"). Vanilla's Fog block has no member named
        // FogStart/FogScale/FogDensity at all — see fog.glsl's own layout — so a
        // lookup by those names finds nothing and this is the only correct source.
        Integer envStart = fogAt.get("FogEnvironmentalStart");
        Integer envEnd = fogAt.get("FogEnvironmentalEnd");
        if (envStart != null && envEnd != null
                && envStart + 4 <= fog.length && envEnd + 4 <= fog.length) {
            float start = readFloatLE(fog, envStart);
            float end = readFloatLE(fog, envEnd);
            out.put("u_fogStart", scalar(start));
            // Guarded: two equal ends would divide by zero, and a stage that
            // multiplies by an infinite scale writes an infinite fog factor,
            // which propagates as NaN through the rest of the colour.
            float span = end - start;
            out.put("u_fogScale", scalar(span != 0.0f ? 1.0f / span : 0.0f));
        }
        // Iris hardcodes density to 0; write it rather than leaving whatever the
        // constant buffer held from a previous program.
        out.put("u_fogDensity", scalar(0.0f));
    }

    /**
     * {@code u_modelViewProjection}, which is what {@code ftransform()} became.
     *
     * <p>Built as {@code ProjMat * ModelViewMat}, matching the fixed-function
     * pipeline {@code ftransform()} reproduces. The model-view is taken from
     * whichever block this draw supplies — {@code ChunkSection} for terrain,
     * {@code DynamicTransforms} for everything else — and the projection from
     * {@code Projection}.
     *
     * <p>When the draw has <b>no</b> model-view it is a fullscreen post stage, and
     * the value is the identity. That is what {@link PackComposite}'s vertices
     * assume: they are supplied already in clip space ({@code -1..3}), so a position
     * needs no transform to land where it belongs. Iris arrives at the same effect a
     * different way — {@code CompositeTransformer} sets {@code gl_ModelViewMatrix}
     * to the identity and {@code gl_ProjectionMatrix} to a fixed quad matrix that
     * maps {@code [0,1]} onto {@code [-1,1]}, whose product is a scale-and-bias;
     * here the bias is folded into the vertex data instead, so the matrix is a plain
     * identity.
     *
     * <p>This must be written, not left unbound. An unbound member holds zero, and a
     * zero matrix projects every vertex to the origin — the triangle collapses to
     * nothing and the pass emits an empty image rather than a wrong one. That was
     * inert while no composite pass existed; it is not any more.
     *
     * <p>For a shadow draw the product is the shadow pair instead. The branch is
     * first because a shadow draw carries a {@code ChunkSection} block like any
     * other terrain draw, so there is nothing in the block set that distinguishes
     * it — only the caller knows which view it is recording into.
     */
    private static void modelViewProjection(Map<String, byte[]> supplied,
                                            Map<String, Map<String, Integer>> blockOffsets,
                                            Map<String, byte[]> out,
                                            PackShadowMatrices.Set shadow) {
        // A shadow draw projects with the shadow pair, never the camera pair: the
        // pack's shadow vertex stage undoes the camera transform explicitly and
        // then applies its own. Checked first because a shadow draw *does* carry a
        // ChunkSection block, so the branches below would otherwise silently build
        // the camera product.
        if (shadow != null) {
            out.put("u_modelViewProjection", shadow.modelViewProjection());
            return;
        }

        byte[] view = modelViewRaw(supplied, blockOffsets);
        if (view == null) {
            // Fullscreen post stage: positions are already in clip space.
            out.put("u_modelViewProjection", identity4x4());
            return;
        }

        byte[] projBlock = supplied.get("Projection");
        Map<String, Integer> projAt = blockOffsets.get("Projection");
        if (projBlock == null || projAt == null) {
            out.put("u_modelViewProjection", view);
            return;
        }
        Integer at = projAt.get("ProjMat");
        if (at == null || at + 64 > projBlock.length) {
            out.put("u_modelViewProjection", view);
            return;
        }

        byte[] proj = new byte[64];
        System.arraycopy(projBlock, at, proj, 0, 64);
        out.put("u_modelViewProjection", multiply4x4(proj, view));
    }

    /**
     * This draw's model-view, from whichever block supplies one.
     *
     * <p>{@code ChunkSection.ModelViewMat} for terrain, {@code
     * DynamicTransforms.ModelViewMat} for everything else — the same split vanilla
     * itself makes, since a chunk draw carries its own section origin while an
     * entity or particle draw carries a model transform.
     *
     * <p>Deliberately <em>not</em> {@link #modelViewFor}: that one folds the chunk
     * translation in, which is right for the pack's own {@code
     * gbufferModelViewInverse * u_thermiteModelView * v} path but wrong here.
     * {@code ftransform()} is the vanilla fixed-function product, and vanilla's
     * chunk vertex stage applies the offset to the <em>vertex</em> rather than the
     * matrix when it wants a world position. Adding it here would double it.
     */
    private static byte[] modelViewRaw(Map<String, byte[]> supplied,
                                       Map<String, Map<String, Integer>> blockOffsets) {
        for (String[] pair : new String[][]{
                {CHUNK_SECTION_BLOCK, "ModelViewMat"},
                {"DynamicTransforms", "ModelViewMat"}}) {
            byte[] block = supplied.get(pair[0]);
            Map<String, Integer> at = blockOffsets.get(pair[0]);
            if (block == null || at == null) continue;
            Integer off = at.get(pair[1]);
            if (off == null || off + 64 > block.length) continue;
            byte[] mv = new byte[64];
            System.arraycopy(block, off, mv, 0, 64);
            return mv;
        }
        return null;
    }

    /**
     * {@code a * b} for column-major 4x4 matrices, i.e. the matrix whose columns are
     * {@code a} applied to each column of {@code b}.
     *
     * <p>Written out for the same reason as {@link #invert4x4}: it is the only
     * multiply in the renderer. Column-major indexing is {@code m[col * 4 + row]},
     * and {@code out[c][r] = sum_k a[k][r] * b[c][k]}.
     */
    private static byte[] multiply4x4(byte[] a, byte[] b) {
        byte[] out = new byte[64];
        for (int col = 0; col < 4; col++) {
            for (int row = 0; row < 4; row++) {
                float sum = 0.0f;
                for (int k = 0; k < 4; k++) {
                    sum += readFloatLE(a, k * 16 + row * 4) * readFloatLE(b, col * 16 + k * 4);
                }
                writeFloat(out, col * 16 + row * 4, sum);
            }
        }
        return out;
    }

    /**
     * A std140 {@code mat4} that scales UV2 into the lightmap's texture coordinate
     * space. See {@link #LIGHTMAP_SCALE}.
     *
     * <p>Only the x and y diagonal is scaled. The z and w diagonals stay 1 so that
     * {@code mat4 * vec4(uv, 0.0, 1.0)} leaves the homogeneous component alone — the
     * transpiler widens {@code gl_MultiTexCoord1} with {@code w = 1}, and a zero
     * there would turn the product's w into 0 and make any later division by it
     * undefined.
     */
    private static byte[] lightmapScale4x4() {
        byte[] b = identity4x4();
        writeFloat(b, 0, LIGHTMAP_SCALE);   // column 0, row 0 -> x scale
        writeFloat(b, 20, LIGHTMAP_SCALE);  // column 1, row 1 -> y scale
        return b;
    }

    /**
     * {@link #GBUFFER_MODEL_VIEW} and its inverse, both taken from
     * {@code ModelViewMat}'s rotation.
     *
     * <p>The rotation is copied into a fresh mat4 with an <em>explicitly zero</em>
     * translation column, because {@code ModelViewMat} is a 4x4 that happens to
     * carry no translation today — relying on that would break the moment vanilla
     * folds something in. The inverse is the transpose, which is exact for a
     * rotation and much cheaper than a general inverse.
     *
     * <p>Column-major: element (row, col) is at col*16 + row*4, so transposing is a
     * swap of the 3x3 block across the diagonal.
     */
    private static void gbufferModelView(Map<String, byte[]> supplied,
                                         Map<String, Map<String, Integer>> blockOffsets,
                                         Map<String, byte[]> out) {
        byte[] chunk = supplied.get(CHUNK_SECTION_BLOCK);
        Map<String, Integer> chunkAt = blockOffsets.get(CHUNK_SECTION_BLOCK);
        Integer mvAt = chunkAt == null ? null : chunkAt.get("ModelViewMat");
        if (chunk == null || chunkAt == null || mvAt == null || mvAt + 64 > chunk.length) {
            // No chunk draw: this is a fullscreen stage. Reuse the rotation the
            // last world draw cached — same camera, same frame. Without this the
            // members would be left at their zero default here, and a zero
            // gbufferModelView collapses every screen-space reconstruction in a
            // post stage to the origin.
            cachedModelView(out);
            return;
        }

        byte[] view = identity4x4();
        byte[] inverse = identity4x4();
        // Write only the 3x3 block; the identity's translation column (all zeros
        // for a rotation) and w=1 are already the wanted values.
        for (int col = 0; col < 3; col++) {
            for (int row = 0; row < 3; row++) {
                float v = readFloatLE(chunk, mvAt + col * 16 + row * 4);
                writeFloat(view, col * 16 + row * 4, v);
                // Transpose: the same value at the swapped position.
                writeFloat(inverse, row * 16 + col * 4, v);
            }
        }
        out.put(GBUFFER_MODEL_VIEW, view);
        out.put(GBUFFER_MODEL_VIEW_INVERSE, inverse);

        // Remember this frame's camera rotation. The fullscreen post stages run
        // after the world and are handed no ChunkSection block at all, so without
        // this cache they would bind gbufferModelView as zero and every
        // screen-space reconstruction in them would collapse. See {@link #postStage}.
        frameModelView = view;
    }

    /**
     * Supplies {@link #GBUFFER_MODEL_VIEW} and its inverse from the cache, for a
     * draw that is not a chunk draw.
     *
     * <p>The inverse is the transpose, recomputed rather than cached: it is nine
     * float swaps and keeping a second buffer in sync is a failure mode with no
     * upside. When nothing has been cached yet (a post stage before the first world
     * draw — only the first frame of a process) the members are left unbound
     * rather than written as zero, because a zero matrix is worse than an absent
     * one: absent keeps the previous value, zero actively collapses every
     * reconstruction.
     */
    private static void cachedModelView(Map<String, byte[]> out) {
        byte[] view = frameModelView;
        if (view == null) return;
        byte[] inverse = identity4x4();
        for (int col = 0; col < 3; col++) {
            for (int row = 0; row < 3; row++) {
                writeFloat(inverse, row * 16 + col * 4, readFloatLE(view, col * 16 + row * 4));
            }
        }
        out.put(GBUFFER_MODEL_VIEW, view);
        out.put(GBUFFER_MODEL_VIEW_INVERSE, inverse);
    }

    /**
     * {@code u_thermiteModelView}, i.e. vanilla's {@code ModelViewMat} with the
     * chunk translation folded in.
     *
     * <p>Iris gives terrain a {@code gl_ModelViewMatrix} that already carries the
     * section's world origin, so a pack's {@code gbufferModelViewInverse *
     * gl_ModelViewMatrix * gl_Vertex} reaches the right place. Vanilla instead keeps
     * {@code ModelViewMat} camera-only and does the addition in its own shader
     * ({@code pos = Position + (ChunkPosition - CameraBlockPos) + CameraOffset}).
     *
     * <p>Copying {@code ModelViewMat} unchanged therefore places <em>every</em>
     * section at the camera origin: all chunk geometry piles into one spot while
     * entities and particles — which never read {@code ChunkSection} — draw
     * correctly. That split is the signature of this bug.
     *
     * <p>The product is {@code ModelViewMat * T(t)} with
     * {@code t = ChunkPosition - CameraBlockPos + CameraOffset}, which satisfies
     * {@code (M*T) v = M (v + t)} — exactly the offset vanilla applies per vertex.
     * The translation is read from the raw std140 blocks vanilla supplied, so the
     * integer members are int32s and only the offset is float.
     *
     * <p>Returns null when this draw is not a chunk draw (no {@code ChunkSection}
     * block, so it has no {@code ModelViewMat} to adjust). A caller that gets null
     * simply leaves the member unbound, which is the same degradation every other
     * unsupplied member gets.
     */
    private static byte[] modelViewFor(Map<String, byte[]> supplied,
                                       Map<String, Map<String, Integer>> blockOffsets) {
        byte[] chunk = supplied.get(CHUNK_SECTION_BLOCK);
        Map<String, Integer> chunkAt = blockOffsets.get(CHUNK_SECTION_BLOCK);
        if (chunk == null || chunkAt == null) return null;
        Integer mvAt = chunkAt.get("ModelViewMat");
        if (mvAt == null || mvAt + 64 > chunk.length) return null;

        float tx = 0.0f, ty = 0.0f, tz = 0.0f;

        // ChunkPosition - CameraBlockPos: both ivec3, so the subtraction is on
        // integers and only the result is widened to float.
        Integer cpAt = chunkAt.get(CHUNK_POSITION);
        byte[] globals = supplied.get(GLOBALS_BLOCK);
        Map<String, Integer> globalsAt = blockOffsets.get(GLOBALS_BLOCK);
        if (cpAt != null && globals != null && globalsAt != null) {
            Integer cbpAt = globalsAt.get(CAMERA_BLOCK_POS);
            if (cbpAt != null && cpAt + 12 <= chunk.length && cbpAt + 12 <= globals.length) {
                tx = readIntLE(chunk, cpAt) - readIntLE(globals, cbpAt);
                ty = readIntLE(chunk, cpAt + 4) - readIntLE(globals, cbpAt + 4);
                tz = readIntLE(chunk, cpAt + 8) - readIntLE(globals, cbpAt + 8);
            }
            // CameraOffset is the camera's fractional position inside its block, so
            // it is added unsplit rather than rounded.
            Integer coAt = globalsAt.get(CAMERA_OFFSET);
            if (coAt != null && coAt + 12 <= globals.length) {
                tx += readFloatLE(globals, coAt);
                ty += readFloatLE(globals, coAt + 4);
                tz += readFloatLE(globals, coAt + 8);
            }
        }

        byte[] out = new byte[64];
        System.arraycopy(chunk, mvAt, out, 0, 64);

        // Column 3 of M*T: the translation column becomes M * (tx, ty, tz, 1).
        //
        // Everything here is a BYTE offset. Column-major means element (row, col)
        // lives at float index col*4+row, i.e. byte offset col*16 + row*4 — so the
        // multiplier for column c is c*16, not c. Reading or writing at `12 + row*4`
        // (as if these were float indices) corrupts columns 0 and 1 instead of
        // replacing column 3.
        for (int row = 0; row < 4; row++) {
            float v = readFloatLE(out, row * 4) * tx
                    + readFloatLE(out, 16 + row * 4) * ty
                    + readFloatLE(out, 32 + row * 4) * tz
                    + readFloatLE(out, 48 + row * 4);
            writeFloat(out, 48 + row * 4, v);
        }
        return out;
    }

    /**
     * The inverse-transpose of {@code ModelViewMat}'s upper-left 3x3, as the packed
     * {@code mat3} wire format {@code bgfx_set_uniform} expects.
     *
     * <p>The translation is deliberately excluded: a normal is a direction, so the
     * camera's position must not affect it. Only the rotation/scale block matters,
     * which is why this reads the 3x3 and not the whole mat4.
     *
     * <p>Returns null when the draw is not a chunk draw, same as
     * {@link #modelViewFor}. A null simply leaves the member at its zero default,
     * which is the pre-existing behaviour; this method exists to stop that from
     * being the <em>only</em> behaviour.
     */
    private static byte[] normalMatrixFor(Map<String, byte[]> supplied,
                                          Map<String, Map<String, Integer>> blockOffsets) {
        byte[] chunk = supplied.get(CHUNK_SECTION_BLOCK);
        Map<String, Integer> chunkAt = blockOffsets.get(CHUNK_SECTION_BLOCK);
        if (chunk == null || chunkAt == null) return null;
        Integer mvAt = chunkAt.get("ModelViewMat");
        if (mvAt == null || mvAt + 64 > chunk.length) return null;

        // Upper-left 3x3, column-major: element (row, col) is at col*16 + row*4.
        float[] m = new float[9];
        for (int col = 0; col < 3; col++) {
            for (int row = 0; row < 3; row++) {
                m[col * 3 + row] = readFloatLE(chunk, mvAt + col * 16 + row * 4);
            }
        }

        // Cofactor matrix, which is also (det * inverse)^T — i.e. exactly the
        // inverse-transpose scaled by det. Dividing by the determinant afterwards
        // would only rescale, and the caller normalises the result, so the scale is
        // dropped rather than computed: that also avoids producing Inf/NaN when the
        // matrix is singular, which a zero-filled matrix would be.
        //
        // Column-major indexing, matching how m[] was filled: element (row, col)
        // lives at m[col * 3 + row]. Writing these entries out in ROW-major order
        // (the obvious reading of the textbook formulas) silently produces the
        // transpose of the cofactor matrix instead — and since C^T is the adjugate,
        // that is `det * inverse`, not `inverse^T`.
        //
        // That mistake is invisible on the diagonal, which is why it survived: for
        // an orthonormal camera rotation the result still looked like a rotation.
        // But it is the wrong one. Measured, the pack received
        // `u_normalMatrix == R^T` where the shader needs `R`, so
        // `normalize(u_normalMatrix * a_normal)` produced a view-space normal
        // rotated the wrong way. Lighting was correct only at the single camera
        // orientation where R == I, and drifted as the camera turned — the reported
        // "lighting changes with view angle".
        float c00 = m[4] * m[8] - m[7] * m[5];
        float c10 = m[6] * m[5] - m[3] * m[8];
        float c20 = m[3] * m[7] - m[6] * m[4];
        float c01 = m[7] * m[2] - m[1] * m[8];
        float c11 = m[0] * m[8] - m[6] * m[2];
        float c21 = m[6] * m[1] - m[0] * m[7];
        float c02 = m[1] * m[5] - m[4] * m[2];
        float c12 = m[3] * m[2] - m[0] * m[5];
        float c22 = m[0] * m[4] - m[3] * m[1];

        // If the cofactor matrix is all zeros the source is singular and any value
        // would be meaningless. Fall back to identity so `normalize(M * n)` yields
        // the vertex normal itself — wrong orientation, but not NaN.
        if (c00 == 0f && c01 == 0f && c02 == 0f
                && c10 == 0f && c11 == 0f && c12 == 0f
                && c20 == 0f && c21 == 0f && c22 == 0f) {
            return identity3x3();
        }

        // NINE contiguous floats, not std140.
        //
        // This is the wire format `bgfx_set_uniform` expects, not the block layout:
        // `g_uniformTypeSize[Mat3]` is `3*3*sizeof(float)` = 36 and
        // `RendererContextI::updateUniform` does a single `memCopy` of that size.
        // std140 would put 16-byte padding after each 3-float column, so handing it
        // 48 bytes would have bgfx copy the first column plus padding, two thirds of
        // it garbage.
        //
        // Order is column-major (m00 m10 m20, m01 m11 m21, m02 m12 m22), matching
        // how bgfx's Metal commit reads it: it walks `value += 9` per matrix and
        // fills columns 0..2 from consecutive triples.
        //
        // The `c<row><col>` names above already follow that order — c00 c10 c20 is
        // element (0,0), (1,0), (2,0), i.e. column 0 — so they are emitted in the
        // order they are named. Reordering these to match a row-major reading of
        // the formulas is what would transpose the matrix.
        byte[] out = new byte[36];
        writeFloat(out, 0, c00);
        writeFloat(out, 4, c10);
        writeFloat(out, 8, c20);
        writeFloat(out, 12, c01);
        writeFloat(out, 16, c11);
        writeFloat(out, 20, c21);
        writeFloat(out, 24, c02);
        writeFloat(out, 28, c12);
        writeFloat(out, 32, c22);
        return out;
    }

    /**
     * A 3x3 identity in the same nine-contiguous-float wire format as
     * {@link #normalMatrixFor}.
     *
     * <p>Not the std140 block layout: see that method for why the two differ.
     */
    private static byte[] identity3x3() {
        byte[] b = new byte[36];
        writeFloat(b, 0, 1.0f);
        writeFloat(b, 16, 1.0f);
        writeFloat(b, 32, 1.0f);
        return b;
    }

    /**
     * Unpacks {@code Globals.ScreenSize} into the pack's {@code viewWidth} and
     * {@code viewHeight}.
     *
     * <p>Both are scalar uniforms on the pack side (sidecar kind 0), so each is
     * uploaded as a single vec4 slot with the value in the first component; the
     * remaining three stay zero. Writing only 16 bytes per member is correct —
     * {@code setUniformNum()} is 1 for a kind-0 member.
     *
     * <p>Skipped entirely when the source block or member is absent, which leaves
     * the members at whatever they already were. That keeps the previous
     * behaviour for any draw that supplies no {@code Globals} block (the GUI
     * passes), rather than writing a spurious 0.
     */
    private static void screenSize(Map<String, byte[]> supplied,
                                   Map<String, Map<String, Integer>> blockOffsets,
                                   Map<String, byte[]> out) {
        byte[] globals = supplied.get(GLOBALS_BLOCK);
        Map<String, Integer> globalsAt = blockOffsets.get(GLOBALS_BLOCK);
        if (globals == null || globalsAt == null) return;
        Integer at = globalsAt.get(SCREEN_SIZE);
        if (at == null || at + 8 > globals.length) return;

        float width = readFloatLE(globals, at);
        float height = readFloatLE(globals, at + 4);
        if (width <= 0.0f || height <= 0.0f) return;

        out.put(PACK_VIEW_WIDTH, scalar(width));
        out.put(PACK_VIEW_HEIGHT, scalar(height));
    }

    /**
     * Computes {@link #PROJECTION_INVERSE} from vanilla's {@code Projection.ProjMat}.
     *
     * <p>Vanilla does not provide an inverse projection, so it is inverted here. The
     * pack's {@code ScreenToView} uses the result on every fragment, and a zero
     * matrix turns that into {@code 0/0} — see {@link #PROJECTION_INVERSE}.
     *
     * <p>Uses the standard cofactor expansion. A singular projection (determinant
     * zero) has no inverse; rather than writing a zero matrix — which is exactly
     * the state this method exists to avoid — it is left unbound, so the caller
     * keeps whatever was there. That is a visibly wrong depth but not a NaN.
     */
    private static void projectionInverse(Map<String, byte[]> supplied,
                                         Map<String, Map<String, Integer>> blockOffsets,
                                         Map<String, byte[]> out) {
        byte[] projBlock = supplied.get("Projection");
        Map<String, Integer> projAt = blockOffsets.get("Projection");
        if (projBlock == null || projAt == null) return;
        Integer at = projAt.get("ProjMat");
        if (at == null || at + 64 > projBlock.length) return;

        // Column-major float array, matching the std140 layout.
        float[] m = new float[16];
        for (int i = 0; i < 16; i++) m[i] = readFloatLE(projBlock, at + i * 4);

        float[] inv = invert4x4(m);
        if (inv == null) return;

        byte[] bin = new byte[64];
        for (int i = 0; i < 16; i++) writeFloat(bin, i * 4, inv[i]);
        out.put(PROJECTION_INVERSE, bin);
    }

    /**
     * Inverts a column-major 4x4, or returns null when it is singular.
     *
     * <p>Written out rather than pulled from a library: this is the only matrix
     * inversion in the renderer, and the alternative is a new dependency for
     * sixteen floats.
     */
    private static float[] invert4x4(float[] m) {
        float a00 = m[0], a01 = m[1], a02 = m[2], a03 = m[3];
        float a10 = m[4], a11 = m[5], a12 = m[6], a13 = m[7];
        float a20 = m[8], a21 = m[9], a22 = m[10], a23 = m[11];
        float a30 = m[12], a31 = m[13], a32 = m[14], a33 = m[15];

        float b00 = a00 * a11 - a01 * a10;
        float b01 = a00 * a12 - a02 * a10;
        float b02 = a00 * a13 - a03 * a10;
        float b03 = a01 * a12 - a02 * a11;
        float b04 = a01 * a13 - a03 * a11;
        float b05 = a02 * a13 - a03 * a12;
        float b06 = a20 * a31 - a21 * a30;
        float b07 = a20 * a32 - a22 * a30;
        float b08 = a20 * a33 - a23 * a30;
        float b09 = a21 * a32 - a22 * a31;
        float b10 = a21 * a33 - a23 * a31;
        float b11 = a22 * a33 - a23 * a32;

        float det = b00 * b11 - b01 * b10 + b02 * b09 + b03 * b08 - b04 * b07 + b05 * b06;
        if (det == 0.0f || !Float.isFinite(det)) return null;
        float d = 1.0f / det;

        return new float[]{
                (a11 * b11 - a12 * b10 + a13 * b09) * d,
                (a02 * b10 - a01 * b11 - a03 * b09) * d,
                (a31 * b05 - a32 * b04 + a33 * b03) * d,
                (a22 * b04 - a21 * b05 - a23 * b03) * d,
                (a12 * b08 - a10 * b11 - a13 * b07) * d,
                (a00 * b11 - a02 * b08 + a03 * b07) * d,
                (a32 * b02 - a30 * b05 - a33 * b01) * d,
                (a20 * b05 - a22 * b02 + a23 * b01) * d,
                (a10 * b10 - a11 * b08 + a13 * b06) * d,
                (a01 * b08 - a00 * b10 - a03 * b06) * d,
                (a30 * b04 - a31 * b02 + a33 * b00) * d,
                (a21 * b02 - a20 * b04 - a23 * b00) * d,
                (a11 * b07 - a10 * b09 - a12 * b06) * d,
                (a00 * b09 - a01 * b07 + a02 * b06) * d,
                (a31 * b01 - a30 * b03 - a32 * b00) * d,
                (a20 * b03 - a21 * b01 + a22 * b00) * d,
        };
    }

    /**
     * Members the pack reads that vanilla has no member for, but that follow
     * <em>exactly</em> from blocks vanilla does supply.
     *
     * <p>Distinct from {@link #gbufferModelView}: those two are exact too, but they
     * describe the camera's <em>orientation</em> rather than a position, and are
     * filled from {@code ModelViewMat} instead of from {@code Globals}. Everything
     * here is a real number with a right answer, so leaving it zero is a silent
     * arithmetic error rather than a neutral choice.
     *
     * <p>These were chosen by binding them one at a time and looking, which is why
     * the set is small: each entry below is one the pack's terrain stages read
     * directly. Members that are read but have no derivation from these blocks
     * ({@code eyeBrightness}, the time counters) are deliberately absent — binding a
     * guess is worse than binding nothing, because a wrong camera position sends
     * every world-space lighting lookup somewhere plausible instead of nowhere. The
     * shadow matrices are not in this category: they are synthesised per frame in
     * {@link #expand}, not derived from a block.
     */
    private static void derived(Map<String, byte[]> supplied,
                                Map<String, Map<String, Integer>> blockOffsets,
                                Map<String, byte[]> out) {
        byte[] globals = supplied.get(GLOBALS_BLOCK);
        Map<String, Integer> globalsAt = blockOffsets.get(GLOBALS_BLOCK);
        byte[] chunk = supplied.get(CHUNK_SECTION_BLOCK);
        Map<String, Integer> chunkAt = blockOffsets.get(CHUNK_SECTION_BLOCK);

        // cameraPosition = CameraBlockPos + CameraOffset.
        //
        // The single most load-bearing member here. The pack works in world space:
        // `worldPos = playerPos + cameraPosition`, then floor/fract on it for the
        // block grid, AO sampling and shadow lookup. With it zero, worldPos is the
        // camera-relative position, so every one of those lands `cameraPosition`
        // blocks away from where the geometry actually is. That does not fail
        // loudly — it returns a plausible darker or lighter colour, which is why
        // the symptom is "wrong shading" rather than "nothing drawn".
        //
        // CameraBlockPos is an ivec3 (int32s) and CameraOffset a vec3, matching
        // vanilla's own `ChunkPosition - CameraBlockPos + CameraOffset`.
        if (globals != null && globalsAt != null) {
            Integer cbpAt = globalsAt.get(CAMERA_BLOCK_POS);
            Integer coAt = globalsAt.get(CAMERA_OFFSET);
            if (cbpAt != null && coAt != null
                    && cbpAt + 12 <= globals.length && coAt + 12 <= globals.length) {
                float cx = readIntLE(globals, cbpAt) + readFloatLE(globals, coAt);
                float cy = readIntLE(globals, cbpAt + 4) + readFloatLE(globals, coAt + 4);
                float cz = readIntLE(globals, cbpAt + 8) + readFloatLE(globals, coAt + 8);
                byte[] camPos = new byte[16];
                writeFloat(camPos, 0, cx);
                writeFloat(camPos, 4, cy);
                writeFloat(camPos, 8, cz);
                out.put("cameraPosition", camPos);

                // The pack derives these two from cameraPosition itself in the
                // vertex stage, but they are also read as uniforms elsewhere, so
                // they are supplied with the same split rather than left zero.
                // floor/fract matches the pack's own `int3(floor(...))` /
                // `fract(...)` definitions exactly, including for negatives.
                byte[] camInt = new byte[16];
                writeFloat(camInt, 0, (float) Math.floor(cx));
                writeFloat(camInt, 4, (float) Math.floor(cy));
                writeFloat(camInt, 8, (float) Math.floor(cz));
                out.put("cameraPositionInt", camInt);

                byte[] camFract = new byte[16];
                writeFloat(camFract, 0, cx - (float) Math.floor(cx));
                writeFloat(camFract, 4, cy - (float) Math.floor(cy));
                writeFloat(camFract, 8, cz - (float) Math.floor(cz));
                out.put("cameraPositionFract", camFract);
            }
        }

        // atlasSize, from ChunkSection.TextureSize.
        //
        // The pack multiplies it by the texel distance to the tile border to work
        // out a block's texture resolution, which gates the pixelation and the
        // PBR/roughness paths. TextureSize is vanilla's per-section atlas tile size
        // (ivec2 in the block), and the pack declares atlasSize as ivec2, so the
        // integers are converted numerically rather than bit-cast.
        if (chunk != null && chunkAt != null) {
            Integer tsAt = chunkAt.get("TextureSize");
            if (tsAt != null && tsAt + 8 <= chunk.length) {
                byte[] atlas = new byte[16];
                writeFloat(atlas, 0, (float) readIntLE(chunk, tsAt));
                writeFloat(atlas, 4, (float) readIntLE(chunk, tsAt + 4));
                out.put("atlasSize", atlas);
            }
        }

        // near/far, from the projection.
        //
        // Recovered the same way a perspective matrix encodes them: proj[2][2] and
        // proj[3][2] (column-major: indices 10 and 14) together give
        // near = m32 / (m22 - 1), far = m32 / (m22 + 1). Reading them back rather
        // than assuming 0.05/512 keeps this correct if vanilla changes its frustum,
        // and there is no vanilla block member that states them directly.
        byte[] projBlock = supplied.get("Projection");
        Map<String, Integer> projAt = blockOffsets.get("Projection");
        if (projBlock != null && projAt != null) {
            Integer at = projAt.get("ProjMat");
            if (at != null && at + 64 <= projBlock.length) {
                float m22 = readFloatLE(projBlock, at + 10 * 4);
                float m32 = readFloatLE(projBlock, at + 14 * 4);
                if (m22 != 1.0f && m22 != -1.0f) {
                    float near = m32 / (m22 - 1.0f);
                    float far = m32 / (m22 + 1.0f);
                    if (near > 0.0f && far > near) {
                        out.put("near", scalar(near));
                        out.put("far", scalar(far));
                    }
                }
            }
        }

        // aspectRatio, which the pack uses for its circular sun/moon geometry and
        // for screen-space radius conversions. It is just the viewport's aspect, and
        // viewWidth/viewHeight are already read from Globals.ScreenSize above, so
        // this reuses the same source rather than carrying a second path to it.
        if (globals != null && globalsAt != null) {
            Integer at = globalsAt.get(SCREEN_SIZE);
            if (at != null && at + 8 <= globals.length) {
                float width = readFloatLE(globals, at);
                float height = readFloatLE(globals, at + 4);
                if (width > 0.0f && height > 0.0f) {
                    out.put("aspectRatio", scalar(width / height));
                }
            }
        }

        // sunAngle, the pack's day/night driver, which has NO source in any block
        // vanilla supplies.
        //
        // This is the single most consequential member in this method. The pack
        // turns it into `timeAngle` and then `noonFactor = sqrt(max(sin(2*pi*t),0))`,
        // and `noonFactor` multiplies the whole direct-sun term. Left at its zero
        // default the pack evaluates its own formula at sunAngle = 0:
        //
        //   tAmin = fract(0 - 0.0333) = 0.967   ->   timeAngle ~ 0.968
        //   sin(0.968 * 2*pi) = -0.196          ->   max(..., 0) = 0
        //
        // i.e. noonFactor = 0 and the pack believes it is permanently midnight. That
        // is the measured reason terrain was dark: not a NaNs or a bad matrix, but a
        // correct shader fed a time it read as night. At sunAngle = 0.25 (vanilla
        // noon) the same formula gives timeAngle = 0.25 and noonFactor = 1.0.
        //
        // Vanilla has no time-of-day in a uniform block: Globals.GameTime is a
        // monotonic tick counter, not a wrapped day, so it cannot be divided down.
        // The value therefore comes from the level itself.
        float sunAngle = sunAngleFromLevel();
        if (!Float.isNaN(sunAngle)) {
            out.put("sunAngle", scalar(sunAngle));
            // The light positions, which Iris declares as `uniform vec3` and every
            // pack that reads them expects in *view* space.
            //
            // Two details decide whether these are usable, and both are easy to get
            // wrong in a way that produces a plausible-looking but useless value:
            //
            //  1. `w = 0`. gbufferModelView carries the camera rotation only; the
            //     translation lives in gbufferModelViewInverse. Multiplying
            //     `vec4(dir * 100.0, 0.0)` therefore rotates the direction and
            //     leaves it a direction. With `w = 1` the vector would pick up the
            //     view-space origin and the god-ray raymarch would start at the
            //     camera's own position instead of at the sun.
            //  2. The direction has to come from the same angle the pack uses.
            //     Complementary's GetSunVector() is
            //     `normalize(gbufferModelView * vec4(-sin(a), cos(a)*ROT, 0) * 2000)`
            //     with `a = fract(timeAngle - 0.25) * 2pi`; using a different
            //     convention (vanilla's own celestial angle, say) puts the sun
            //     somewhere the shader's sun disc is not.
            //
            // Bliss declares sunPosition/shadowLightPosition and divides by its
            // norm, so a zero vector there is a NaN, not a harmless default. Derived
            // from sunAngle rather than read from a block because vanilla has no
            // block member holding it.
            double ang = -(double) sunAngle * 2.0 * Math.PI;
            float dx = (float) -Math.sin(ang);
            float dy = (float) Math.cos(ang);
            float dz = 0.0f;

            // Rotate the world direction into view space by the cached model-view.
            // Its upper-left 3x3 is a rotation (no scale), so the transpose is the
            // world->view transform and no inverse is needed.
            float vx = dx, vy = dy, vz = dz;
            byte[] mv = frameModelView;
            if (mv != null && mv.length >= 48) {
                // Column-major: row i of the 3x3 is (mv[i], mv[16+i], mv[32+i]).
                vx = readFloatLE(mv, 0) * dx + readFloatLE(mv, 16) * dy + readFloatLE(mv, 32) * dz;
                vy = readFloatLE(mv, 4) * dx + readFloatLE(mv, 20) * dy + readFloatLE(mv, 36) * dz;
                vz = readFloatLE(mv, 8) * dx + readFloatLE(mv, 24) * dy + readFloatLE(mv, 40) * dz;
            }
            // 100 is Iris's own magnitude; the shaders normalise, but a length of 0
            // would still be a division by zero, so the scale is not cosmetic.
            out.put("sunPosition", vec3Scaled(vx, vy, vz, 100.0f));
            out.put("moonPosition", vec3Scaled(-vx, -vy, -vz, 100.0f));
            // shadowLightPosition is the sun by day and the moon by night, which is
            // the same switch the pack makes with `sunAngle < 0.5`.
            boolean day = sunAngle < 0.5f;
            out.put("shadowLightPosition", day
                    ? vec3Scaled(vx, vy, vz, 100.0f)
                    : vec3Scaled(-vx, -vy, -vz, 100.0f));
        }

        // skyColor and fogColor, both from vanilla's Fog.FogColor.
        //
        // This is the one source that actually reaches a terrain draw. The
        // alternatives were tried and are not available here:
        //  * the backbuffer clear — the world pass declares NO clear (vanilla
        //    clears via RenderSystem separately), so nothing publishes a colour;
        //  * LightmapInfo.SkyLightColor — terrain draws do not receive that block
        //    (it belongs to the lightmap generation pipeline).
        //
        // Fog.FogColor, by contrast, is in every terrain pipeline's uniform block
        // precisely because terrain fogs, and vanilla builds it from the biome's
        // sky/fog colour. It is therefore the sky the world is seen against.
        //
        // The pack derives its ENTIRE ambient term from skyColor:
        //   noonClearAmbientColor = pow(skyColor, 0.75) * 0.85
        // Unbound, `pow(0, 0.75)` is exactly 0, so ambient is identically zero and
        // every surface the sun does not directly light renders black — while
        // torches keep working, because block light comes from the lightmap and not
        // from this. That split is the reported symptom.
        //
        // fogColor is set from the same value: the pack uses it only for underwater
        // and nether tinting, so an approximate sky-coloured value is better than
        // the black it otherwise gets, and it must not be left to drift.
        byte[] fog = supplied.get(FOG_BLOCK);
        Map<String, Integer> fogAt = blockOffsets.get(FOG_BLOCK);
        if (fog != null && fogAt != null) {
            Integer at = fogAt.get(FOG_COLOUR);
            if (at != null && at + 12 <= fog.length) {
                byte[] colour = new byte[16];
                // Read r/g/b only: std140 pads vec3 to 16 bytes, and the pack
                // declares these as vec3, so the fourth component is not read.
                System.arraycopy(fog, at, colour, 0, 12);
                // Remembered for the fullscreen stages, which get no Fog block at
                // all but also derive their entire ambient term from this colour.
                frameFogColor = colour;
                out.put("skyColor", colour);
                out.put("fogColor", colour);
            }
        } else if (frameFogColor != null) {
            // A fullscreen stage: no Fog block, so reuse the world draw's colour.
            // Same camera and same frame, so it is the same sky. Leaving these
            // unbound would zero the pack's whole ambient term — the exact failure
            // this member was first introduced to fix.
            out.put("skyColor", frameFogColor);
            out.put("fogColor", frameFogColor);
        }

        // screenBrightness, which the pack turns into `vsBrightness`:
        //
        //   vsBrightness = clamp(screenBrightness, 0.0, 1.0)
        //
        // and then uses to lift the night ambient and the minimum light floor:
        //
        //   nightClearAmbientColor = vec3(0.081, 0.108, 0.153)
        //                          * (1.55 + vsBrightness * 0.77)
        //
        // Unbound it is 0, i.e. the darkest possible night, which is why the world
        // went fully black at night rather than dimly blue. It is vanilla's gamma
        // option normalised to 0..1; vanilla's own default gamma sits at 0.5.
        Float brightness = screenBrightness();
        if (brightness != null) {
            out.put("screenBrightness", scalar(brightness));
        }
    }

    /**
     * Vanilla's brightness option as {@code [0,1]}, or null when unavailable.
     *
     * <p>Vanilla stores gamma in {@code [0,1]} already (its slider is a percentage
     * of the same range), so this is a read rather than a conversion. Iris passes
     * the identical number as {@code screenBrightness}.
     */
    private static Float screenBrightness() {
        try {
            var client = net.minecraft.client.Minecraft.getInstance();
            if (client == null) return null;
            return client.options.gamma().get().floatValue();
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
    }

    /**
     * The current day phase in {@code [0,1)}, or NaN when there is no level.
     *
     * <p>Read rather than inferred because it is live state that changes every tick.
     * Iris computes the same number as {@code worldTime / 24000}, where
     * {@code worldTime} is the wrapped day time, so the clock is reduced modulo one
     * Minecraft day ({@value #TICKS_PER_DAY} ticks) before dividing.
     *
     * <p>Everything here is guarded: this runs on the render thread once per draw,
     * and a missing level (the main menu, or a headless run) must leave the member
     * unbound rather than throw inside the uniform bind path.
     */
    private static float sunAngleFromLevel() {
        try {
            var client = net.minecraft.client.Minecraft.getInstance();
            if (client == null) return Float.NaN;
            var level = client.level;
            if (level == null) return Float.NaN;
            long time = level.getDayTime();
            // Floor-mod: a negative clock must not produce a negative angle.
            long phase = time % TICKS_PER_DAY;
            if (phase < 0) phase += TICKS_PER_DAY;
            return phase / (float) TICKS_PER_DAY;
        } catch (RuntimeException | LinkageError e) {
            // Client classes are absent under the prewarm/test classpath.
            return Float.NaN;
        }
    }

    /** One Minecraft day, in ticks. `worldTime / 24000` is Iris' own definition. */
    private static final long TICKS_PER_DAY = 24000L;

    /** One float in a 16-byte vec4 slot, the padding left zero. */
    private static byte[] scalar(float v) {
        byte[] b = new byte[16];
        writeFloat(b, 0, v);
        return b;
    }

    /** A vec3 scaled by {@code s}, in a std140-style 16-byte slot. */
    private static byte[] vec3Scaled(float x, float y, float z, float s) {
        byte[] b = new byte[16];
        writeFloat(b, 0, x * s);
        writeFloat(b, 4, y * s);
        writeFloat(b, 8, z * s);
        return b;
    }

    /** Little-endian int32 read from a std140 block. */
    private static int readIntLE(byte[] a, int i) {
        return (a[i] & 0xff)
                | ((a[i + 1] & 0xff) << 8)
                | ((a[i + 2] & 0xff) << 16)
                | ((a[i + 3] & 0xff) << 24);
    }

    /** Little-endian float32 read from a std140 block. */
    private static float readFloatLE(byte[] a, int i) {
        return Float.intBitsToFloat(readIntLE(a, i));
    }

    /**
     * A std140 {@code mat4} holding the identity.
     *
     * <p>Column-major, which is what std140 and GLSL matrices are: the diagonal is
     * at 0, 20, 40, 60 in little-endian float32.
     */
    static byte[] identity4x4() {
        byte[] b = new byte[64];
        for (int i = 0; i < 4; i++) writeFloat(b, i * 16 + i * 4, 1.0f);
        return b;
    }

    private static void writeFloat(byte[] b, int off, float v) {
        int bits = Float.floatToRawIntBits(v);
        b[off] = (byte) bits;
        b[off + 1] = (byte) (bits >>> 8);
        b[off + 2] = (byte) (bits >>> 16);
        b[off + 3] = (byte) (bits >>> 24);
    }
}
