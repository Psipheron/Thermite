package dev.thermite.client.bgfx;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import dev.thermite.client.bgfx.ffm.BgfxNative;
import dev.thermite.client.bgfx.shader.BgfxShaderBlob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Turns a vanilla {@link RenderPipeline} into a bgfx program plus the metadata
 * needed to bind it.
 *
 * <p>This is the join point the prewarm exists for. The prewarm compiles every
 * (asset, stage, defines) triple offline into bgfx-ready MSL, keyed by a hash of
 * exactly that triple. Here we recompute the same key from the live pipeline and
 * load the artifact from the classpath.
 *
 * <h2>Where the artifacts live</h2>
 *
 * <p>{@code build/prewarm/msl/*.bin} at build time; they are copied into the jar
 * under {@code /prewarm/msl/} by the build script. Until that copy exists this
 * class reports {@link #isAvailable()} false and every draw is skipped, which is
 * the honest failure mode: silently drawing nothing is worse than not drawing.
 */
public final class BgfxPipelineResolver {

    private static final Logger LOG = LoggerFactory.getLogger("thermite/pipeline");

    /** Cache-file directory inside the jar, matching the prewarm output layout. */
    private static final String RESOURCE_ROOT = "/prewarm/msl/";

    /**
     * Cache-format version baked into the runtime artifact key.
     *
     * <p>Must match {@code Prewarm.CACHE_FORMAT} — see {@code
     * PackProgramLoader.CACHE_FORMAT} for the same constant. Three copies of
     * this constant exist (Prewarm, PackProgramLoader, BgfxPipelineResolver)
     * because the prewarm source set is intentionally not on the client
     * classpath; the only way to keep them in lockstep today is a compile-time
     * unit test (see {@code CacheFormatDriftTest}).
     *
     * <p>If this drifts from {@code Prewarm.CACHE_FORMAT}, the runtime looks for
     * artifacts under a hash that never appears on disk — the manifests are
     * "not found", {@code BgfxPipelineResolver} silently produces zero
     * programs, and the world renders nothing with no error. Stale on-disk
     * artifacts from before the drift mask this for as long as they exist;
     * a clean rebuild surfaces it.
     */
    private static final int CACHE_FORMAT = 16;

    /**
     * Sidecar kind for a GLSL integer {@code _mtl_u} member (e.g. terrain's
     * {@code ivec3 ChunkPosition} or {@code int UseRgss}). The runtime
     * registers a bgfx Vec4 handle for the member, but the std140 source
     * bytes are int32s, so {@code BgfxRenderPass.bindUniforms} reinterprets
     * them as float32s before {@code bgfx_set_uniform}. The matching MSL
     * declaration is rewritten by
     * {@code ShaderCompiler.rewriteIntegerUniformMembers}, so the shader
     * reads back the same bits as float and existing arithmetic still
     * type-checks. Kind 3 is reserved/unused since v12.
     *
     * <p>Without this kind, the terrain vertex shader's
     * {@code float3(_mtl_u.ChunkPosition - _mtl_u.CameraBlockPos) +
     * _mtl_u.CameraOffset} would always evaluate to {@code (0,0,0)} and every
     * chunk would be drawn at the world origin — invisible behind the camera.
     */
    private static final int KIND_INT_AS_VEC4 = 4;

    /** A resolved program plus everything a draw needs to bind it. */
    public record Program(
            int handle,
            int layoutHandle,
            /**
             * {@code _mtl_u} member name to the slot the runtime needs to set it:
             * its bgfx uniform handle, bgfx type, and std140 offset inside the
             * block vanilla passes. See {@link #setUniformData}.
             */
            Map<String, UniformSlot> uniformSlots,
            /** Total merged-block size in bytes (informational). */
            int uniformBlockSize,
            /** Vertex attribute names in declaration order, for the layout. */
            List<String> attributes,
            /** The attribute arrays, kept so a vertex buffer can be uploaded. */
            VertexLayoutBuilder.VbLayout vbLayout,
            // Sampler name to the texture stage ({@code [[texture(N)]]}) it uses.
            Map<String, Integer> samplerStages,
            /**
             * Sampler name to the {@code bgfx_create_uniform} handle of type
             * {@code Sampler}. {@code bgfx_set_texture} requires a valid handle here
             * — it asserts {@code isValid(_sampler)} rather than accepting
             * {@code BGFX_INVALID_HANDLE} — and bgfx matches that handle against the
             * shader's reflected {@code texture2d} argument by name.
             */
            Map<String, Integer> samplerHandles,
            /**
             * Source block name to the members it contributed, in declaration
             * order. Vanilla binds uniform <em>blocks</em> by name
             * ({@code setUniform("Projection", ...)}) while the merged MSL only
             * has the members, so a block name has to expand to its members'
             * handles and offsets.
             */
            Map<String, List<UniformSlot>> uniformBlocks) {

        /** Texture stage for a sampler name, or -1 when the shader has none. */
        public int samplerStage(String name) {
            Integer s = samplerStages.get(name);
            return s == null ? -1 : s;
        }

        /** bgfx sampler uniform handle for a name, or 0xffff when absent. */
        public int samplerHandle(String name) {
            Integer h = samplerHandles.get(name);
            return h == null ? 0xffff : h;
        }
    }

    /**
     * Where a uniform lives and how to feed it to bgfx.
     *
     * <p>{@code handle} is the {@code bgfx_create_uniform} handle the Metal backend
     * keys its {@code _mtl_u} reflection on. {@code kind} is the <em>sidecar</em>
     * uniform kind (0 Vec4, 1 Mat4, 2 Mat3) used to size the byte copy and the
     * {@code bgfx_set_uniform} count. {@code blockOffset} is where the datum sits
     * inside the per-block std140 slice vanilla passes, <em>not</em> inside the
     * merged struct.
     *
     * <p>{@code name} is carried here rather than recovered by a reverse lookup at
     * bind time. The bind loop needs the member's name to special-case
     * {@code ProjMat} and {@code UseRgss}, and looking it up by scanning
     * {@code uniformSlots()} for the matching slot made each bound member O(n) in
     * the block's member count — quadratic, on a path that runs per member of
     * every block of every draw.
     */
    public record UniformSlot(int handle, int kind, int blockOffset, String block,
                              String name) {
        /**
         * Bytes to read from the vanilla block for this member.
         *
         * <p>{@code kind} is the <em>sidecar</em> encoding written by
         * {@code Prewarm#uniformKind}: {@code 0 = Vec4}, {@code 1 = Mat4},
         * {@code 2 = Mat3}, {@code 4 = integer-as-Vec4}. It is deliberately not bgfx's
         * {@code UniformType} numbering (where {@code Mat4 == 4}); the two disagree
         * and mixing them up silently truncates every matrix.
         *
         * <p>This is the std140 footprint inside the source block: a vec4 is one
         * 16-byte column, a mat4 is four of them (64), a mat3 is three (48), and an
         * integer vector is one 16-byte slot (12 bytes padded to 16). The runtime
         * always reads a full Vec4's worth — that is the std140 layout every
         * member occupies regardless of its declared width.
         */
        public int bytes() {
            return switch (kind) {
                case 1 -> 64; // Mat4
                case 2 -> 48; // Mat3 (three 16-byte columns in a std140 block)
                default -> 16; // Vec4 and integer-as-Vec4 (always a full vec4 slot)
            };
        }

        /** True for a member bgfx cannot take a handle for; it is never set. */
        public boolean unbindable() {
            return handle == 0;
        }

        /**
         * The {@code _num} argument for {@code bgfx_set_uniform}.
         *
         * <p>bgfx multiplies {@code g_uniformTypeSize[type]} by {@code _num} to
         * decide how many bytes to read from the pointer. For a mat4 that is
         * {@code 64 * 1}; for a vec4 {@code 16 * 1}. A mat3 is sized as 36 bytes
         * per unit and its commit loop iterates {@code _num / 3} times, so a single
         * mat3 must be passed as {@code _num == 3} (three columns) to be copied at
         * all. A mat3 DOES occur now ({@code u_normalMatrix} in every pack program),
         * so this is no longer hypothetical: the count passed to
         * {@code bgfx_create_uniform} must equal this value, or bgfx memcpys more
         * than it allocated. See {@code PackProgramLoader.build}.
         * Integer-as-Vec4 ({@code KIND_INT_AS_VEC4}) is also written as one vec4.
         */
        public int setUniformNum() {
            return kind == 2 ? 3 : 1;
        }
    }

    /** Shader cache key to resolved program; one program serves every pipeline sharing it. */
    private static final Map<String, Program> PROGRAMS = new ConcurrentHashMap<>();

    /**
     * {@code RenderPipeline} instance to the cache key computed from it.
     *
     * <p>Computing that key is not free: {@link #cacheKey(RenderPipeline)} reads
     * {@code ShaderDefines} reflectively, which clones the declaring class's whole
     * {@code Field[]} on every call, then sorts and joins. {@code resolve} is
     * called from {@code setPipeline}, which vanilla invokes per <em>draw</em> — so
     * the key was being rebuilt hundreds of times per frame even on a cache hit.
     * Measured with JFR over 49 s: 75% of all sampled allocation, 62.6 GB of a
     * 83.4 GB sample total, attributed to {@code BgfxPipelineResolver.cacheKey},
     * with the stack rooted at
     * {@code Class.getDeclaredFields -> Class.copyFields -> Field.copy}. That
     * allocation rate is what filled the heap and drove the run to
     * {@code OutOfMemoryError} in under three minutes.
     *
     * <p>Keyed by instance, not by value, and that is deliberate:
     * {@link RenderPipeline} does not override {@code equals}/{@code hashCode}, so
     * {@code WeakHashMap} is identity-keyed here while still letting a pipeline
     * that is ever dropped be collected. Vanilla's pipelines are static finals, so
     * in practice this map settles at the number of declared pipelines and stops
     * growing.
     */
    private static final Map<RenderPipeline, String[]> KEY_CACHE =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /**
     * Cache key for a pipeline, memoised per instance.
     *
     * <p>See {@link #KEY_CACHE} for why this exists. The two array slots hold the
     * unflipped and flipped keys, because {@code resolve} is called with both for
     * the same pipeline (a pipeline drawn to the backbuffer and the same one drawn
     * into a sampled target) and each would otherwise rebuild the string.
     */
    private static String cachedKey(RenderPipeline pipeline, boolean flipY) {
        int slot = flipY ? 1 : 0;
        String[] keys = KEY_CACHE.get(pipeline);
        if (keys != null) {
            String hit = keys[slot];
            if (hit != null) return hit;
        } else {
            keys = new String[2];
            KEY_CACHE.put(pipeline, keys);
        }
        String key = cacheKey(pipeline) + (flipY ? "|flipy" : "");
        keys[slot] = key;
        return key;
    }

    private static Boolean available;
    private static int failures;

    private BgfxPipelineResolver() {}

    /** True when prewarm artifacts are on the classpath. */
    public static synchronized boolean isAvailable() {
        if (available != null) return available;
        boolean ok;
        try (InputStream probe = BgfxPipelineResolver.class.getResourceAsStream(RESOURCE_ROOT)) {
            // A directory resource is not openable as a stream; success of the
            // lookup is the signal, not the stream contents.
            ok = probe != null;
        } catch (IOException e) {
            ok = false;
        }
        if (!ok) {
            LOG.warn("no prewarm artifacts at {} — draws will be skipped. "
                    + "Run `./gradlew prewarmShaders` and copy build/prewarm into resources.",
                    RESOURCE_ROOT);
        }
        available = ok;
        return ok;
    }

    /**
     * Resolves (and caches) the bgfx program for a pipeline.
     *
     * @return null when the artifacts are missing or the shader was rejected
     */
    public static Program resolve(RenderPipeline pipeline) {
        return resolve(pipeline, false);
    }

    /**
     * Resolves a program, optionally the clip-space-Y-negated vertex variant.
     *
     * <p>The flipped variant is what a pass renders with when its target is a
     * sampled texture: Metal puts {@code y_ndc = +1} at storage row 0 while
     * vanilla's shaders assume OpenGL's bottom-up layout, so a target's rows come
     * out inverted relative to what every vanilla sampler expects. Negating clip
     * Y at the vertex stage restores the orientation for the producer, which is
     * the only side we control — the consumers are vanilla's own shaders and
     * cannot be changed without forking the whole shader corpus. See
     * {@code GlslPrep#flipClipY}.
     *
     * <p>Both variants are separate artifacts and separate bgfx programs, so a
     * pipeline drawn to the backbuffer and to a render target does not thrash a
     * single cache slot. The unflipped program is unaffected, which keeps the
     * presented image identical.
     */
    public static Program resolve(RenderPipeline pipeline, boolean flipY) {
        if (!isAvailable()) return null;

        String key = cachedKey(pipeline, flipY);
        Program cached = PROGRAMS.get(key);
        if (cached != null) return cached.handle == 0 ? null : cached;

        Program program = build(pipeline, key, flipY);
        PROGRAMS.put(key, program);
        return program.handle == 0 ? null : program;
    }

    private static Program build(RenderPipeline pipeline, String key) {
        return build(pipeline, key, false);
    }

    private static Program build(RenderPipeline pipeline, String key, boolean flipY) {
        try {
            String vshKey = cacheKey(pipeline.getVertexShader().toString(),
                    pipeline.getShaderDefines(), true, flipY);
            String fshKey = cacheKey(pipeline.getFragmentShader().toString(),
                    pipeline.getShaderDefines(), false);

            byte[] vsSource = load(vshKey);
            byte[] fsSource = load(fshKey);
            if (vsSource == null || fsSource == null) {
                LOG.error("missing prewarm artifact for {} (vsh={} fsh={})"
                                + " — looked for {}{}.bin and {}{}.bin",
                        pipeline.getLocation(), vsSource == null, fsSource == null,
                        RESOURCE_ROOT, vshKey, RESOURCE_ROOT, fshKey);
                return empty();
            }

            // Texture unit for each declared sampler. Vanilla names them
            // `SamplerN` where N is the unit it binds to, and the prewarm's MSL
            // rewrite restores that N as the [[texture(N)]] stage (SPIRV-Cross
            // numbers stages per shader from 0, which collides across the vertex
            // and fragment stages). Use the same suffix here so the chunk's
            // regIndex agrees with the MSL — bgfx only uses it for the link-time
            // texture-dimension cross-check, but keeping them equal avoids a
            // future mismatch.
            List<BgfxShaderBlob.Uniform> samplerTable = new ArrayList<>();
            List<String> declared = pipeline.getSamplers();
            for (String name : declared) {
                samplerTable.add(BgfxShaderBlob.Uniform.sampler(name, samplerUnit(name)));
            }

            // (superseded note kept below)
            //
            // With an empty table every shader loads. Adding sampler entries —
            // on either stage — makes bgfx's Metal reflection fail and the
            // backend aborts with "Failed to create Vertex/Fragment shader",
            // even though the identical MSL compiles under xcrun. BlitShader
            // reached the same conclusion independently while building the
            // present blit, so this is a property of the bgfx build, not of the
            // generated shader.
            //
            // Consequence: bgfx never learns which sampler each stage declares, so
            // BgfxRenderPass cannot bind textures and textured UI does not draw.
            // See BgfxRenderPass#bindTexture.
            // The sampler table must be identical on BOTH stages. bgfx's
            // Context::createProgram cross-checks, for every sampler index present
            // in both stages, that the two stages report the same texture
            // dimension, and rejects the program otherwise. Declaring samplers on
            // one stage only leaves the other reporting nothing, so a program whose
            // shaders genuinely share a sampler can never link.
            // hashIn/hashOut must chain: bgfx rejects a program whose vertex
            // shader's hashOut != fragment shader's hashIn
            // (Context::createProgram: "Vertex shader output doesn't match
            // fragment shader input" -> BGFX_INVALID_HANDLE). With hashOut left 0
            // on both stages, *every* program is rejected, and the failure
            // surfaces one frame later as a deferred "Failed to create Vertex
            // shader" abort rather than as an invalid handle.
            int link = BgfxShaderBlob.hash("varyings");
            byte[] vsh = BgfxShaderBlob.build(true, 0, link, samplerTable, vsSource);
            byte[] fsh = BgfxShaderBlob.build(false, link, 0, samplerTable, fsSource);

            LOG.info("creating shaders for {} (vsh {}B, fsh {}B)",
                    pipeline.getLocation(), vsh.length, fsh.length);
            int vs = BgfxNative.createShader(vsh);
            LOG.info("  -> vs=0x{}", Integer.toHexString(vs));
            int fs = BgfxNative.createShader(fsh);
            LOG.info("  -> fs=0x{}", Integer.toHexString(fs));
            if (vs == 0xffff || fs == 0xffff) {
                LOG.error("bgfx rejected a stage for {} (vsh=0x{} fsh=0x{})",
                        pipeline.getLocation(), Integer.toHexString(vs), Integer.toHexString(fs));
                return empty();
            }

            LOG.info("  creating program...");
            int program = BgfxNative.createProgram(vs, fs, true);
            LOG.info("  -> program=0x{}", Integer.toHexString(program));
            if (program == 0xffff) {
                LOG.error("bgfx_create_program failed for {}", pipeline.getLocation());
                return empty();
            }

            // The vertex layout comes from the pipeline's declared VertexFormat,
            // not from the shader: the shader's attribute order is opaque without
            // reflection, and vanilla already knows the exact layout it uploads.
            VertexLayoutBuilder.VbLayout vb = VertexLayoutBuilder.describe(pipeline);
            int layout = BgfxNative.createVertexLayout(
                    vb.attribs(), vb.counts(), vb.types(), vb.normalized(), vb.asInt());

            UniformLayout uniforms = loadUniformLayout(vshKey, fshKey);
            LOG.info("built program {} for {} (layout={}, uniforms={}B, slots={}, samplers={}, stages={})",
                    program, pipeline.getLocation(), layout, uniforms.blockSize,
                    uniforms.slots().size(), uniforms.samplerHandles().keySet(),
                    uniforms.samplerStages());

            return new Program(program, layout, uniforms.slots(), uniforms.blockSize,
                    vb.names(), vb, uniforms.samplerStages(), uniforms.samplerHandles(),
                    groupByBlock(uniforms.slots()));
        } catch (RuntimeException e) {
            failures++;
            LOG.error("could not build program for {}", pipeline.getLocation(), e);
            return empty();
        }
    }

    /**
     * Texture unit for a vanilla sampler name ({@code SamplerN} -> N).
     *
     * <p>Falls back to 0 for a name without the suffix — there is no such name in
     * the vanilla corpus, so this only ever guards a future rename.
     */
    private static int samplerUnit(String name) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("Sampler(\\d+)$").matcher(name);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    /**
     * Groups merged-block members by the block they were declared in.
     *
     * <p>Sorted by {@code blockOffset} here, once per program, rather than per
     * draw. The bind loop must emit members in ascending offset order (a scalar's
     * {@code set_uniform} overshoots into the members that follow it, so the later
     * writes have to happen last), and doing that sort at bind time meant a fresh
     * {@code ArrayList} copy and a comparator sort for every block of every draw —
     * 686 draws a frame, each expanding several blocks.
     *
     * <p>The returned lists are shared, so they must be treated as immutable. Bind
     * only iterates them.
     */
    private static Map<String, List<UniformSlot>> groupByBlock(
            Map<String, UniformSlot> slots) {
        Map<String, List<UniformSlot>> out = new LinkedHashMap<>();
        for (Map.Entry<String, UniformSlot> e : slots.entrySet()) {
            out.computeIfAbsent(e.getValue().block(), k -> new ArrayList<>()).add(e.getValue());
        }
        for (List<UniformSlot> members : out.values()) {
            members.sort(java.util.Comparator.comparingInt(UniformSlot::blockOffset));
        }
        return out;
    }

    private static Program empty() {
        return new Program(0, -1, Map.of(), 0, List.of(), new VertexLayoutBuilder.VbLayout(
                new int[0], new int[0], new int[0], new boolean[0], new boolean[0],
                List.of(), new int[0], new int[0], new int[0], 0, 0),
                Map.of(), Map.of(), Map.of());
    }

    /**
     * A zero program, for callers that need a sentinel.
     *
     * <p>{@link #empty()} is private because resolving a missing artifact should
     * return null, not an empty Program, so a caller cannot silently draw with
     * nothing. The pack loader needs the value form only as a cache key for "this
     * entry failed to load", where identity is what matters.
     */
    public static Program emptyProgram() {
        return empty();
    }
    // ------------------------------------------------------------------ uniforms

    private record UniformLayout(Map<String, UniformSlot> slots, int blockSize,
                                 Map<String, Integer> samplerStages,
                                 Map<String, Integer> samplerHandles) {}

    /**
     * Reads the {@code .layoutbin} sidecar for a program's two stages and turns
     * each {@code _mtl_u} member into a live bgfx uniform handle.
     *
     * <p>Both stages' member tables are merged. A uniform block is not required to
     * be declared in both shaders — the lightmap declares an empty vertex block and
     * the whole {@code LightmapInfo} block on the fragment stage — so reading only
     * one stage silently yields fewer slots than the program needs. The sampler map
     * is likewise the <em>union</em> of both stages: a sampler is frequently
     * declared only in the fragment shader (every {@code core/*.fsh} that samples a
     * texture), so reading just the vertex sidecar would leave the runtime with no
     * {@code [[texture(N)]]} for the names vanilla binds.
     *
     * <p>Format is defined in {@code Prewarm#renderLayoutBin}: u32 block bytes,
     * u16 member count, then (nameLen, name, kind, blockOffset, blockLen, block)
     * per member, then u16 sampler count and (nameLen, name, stage) per sampler.
     *
     * <p>Creating the handles here is not optional. bgfx's Metal backend reflects
     * the {@code _mtl_u} struct and looks each member up by name in its uniform
     * registry; a name with no prior {@code bgfx_create_uniform} is skipped
     * ({@code processArguments}: "User defined uniform 'X' is not found, it won't
     * be set") and its bytes in the constant buffer stay whatever they were — i.e.
     * zero. Every member therefore gets a handle of the reflected type: a
     * {@code float4x4} is {@code Mat4}, everything else is {@code Vec4}. See
     * {@link #bgfxType(int)} for the sidecar-kind to bgfx-type mapping.
     * Samplers additionally get a {@code Sampler} handle, because
     * {@code bgfx_set_texture} asserts the sampler handle is valid and matches it
     * against the shader's texture argument by name.
     */
    private static UniformLayout loadUniformLayout(String vshKey, String fshKey) {
        // The prewarm writes the sidecar as "<hash>.bin.layoutbin" — it appends to
        // the shader's file name, which already carries ".bin". Looking for
        // "<hash>.layoutbin" silently finds nothing and every uniform stays zero,
        // which renders as invisible geometry rather than as an error.
        byte[] raw = loadFile(vshKey + ".bin.layoutbin");
        byte[] fragRaw = fshKey.equals(vshKey) ? raw : loadFile(fshKey + ".bin.layoutbin");
        if (raw == null && fragRaw == null) {
            LOG.warn("no uniform layout for {}; uniforms will not bind", vshKey);
            return new UniformLayout(Map.of(), 0, Map.of(), Map.of());
        }
        Map<String, UniformSlot> slots = new HashMap<>();
        Map<String, Integer> samplerStages = new LinkedHashMap<>();
        int blockBytes = 0;

        // Both stages must be scanned for `_mtl_u` members, not just the vertex
        // stage. A uniform block is not required to be declared in both shaders:
        // `minecraft:pipeline/lightmap` has an empty vertex `_mtl_u` and puts the
        // whole `LightmapInfo` block in the fragment stage. Reading only the
        // vertex sidecar gave that program `slots=0`, so AmbientLightFactor,
        // SkyFactor, BlockFactor and the light colours all arrived as zero and
        // the fragment collapsed to a flat ~0.03 grey. Terrain multiplies its
        // block texture by that lightmap sample, so every lit surface drew black
        // while the HUD (which samples no lightmap) stayed correct. The native
        // side already handles this: processArguments walks `_mtl_u` in each
        // stage independently and keeps a separate constant buffer per stage, so
        // a fragment-only member binds exactly like a vertex one — it just needed
        // a handle created here.
        if (raw != null) {
            java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(raw)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            blockBytes = Math.max(blockBytes, readMembers(b, slots, vshKey));
            readSamplerStages(b, samplerStages);
        }
        // The fragment stage contributes both the members and most of the
        // samplers: a sampler is frequently declared only in the fragment shader
        // (every core/*.fsh that samples a texture).
        if (fragRaw != null) {
            java.nio.ByteBuffer fb = java.nio.ByteBuffer.wrap(fragRaw)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            blockBytes = Math.max(blockBytes, readMembers(fb, slots, fshKey));
            readSamplerStages(fb, samplerStages);
        }

        Map<String, Integer> samplerHandles = new LinkedHashMap<>();
        for (String name : samplerStages.keySet()) {
            int h = BgfxNative.createUniform(name, BgfxShaderBlob.UNIFORM_TYPE_SAMPLER, 1);
            if (h != 0xffff) {
                samplerHandles.put(name, h);
            } else {
                LOG.error("bgfx_create_uniform(Sampler) rejected '{}' for {}", name, vshKey);
            }
        }
        return new UniformLayout(slots, blockBytes, samplerStages, samplerHandles);
    }

    /**
     * Reads one stage's {@code _mtl_u} member table into {@code slots}.
     *
     * <p>Parses the block-size/count header the caller has not consumed yet, then
     * one {@code (nameLen, name, kind, blockOffset, blockLen, block)} record per
     * member, leaving the buffer positioned at the sampler table. Members already
     * present (a block declared identically in both stages) are merged
     * {@code putIfAbsent}: the vertex copy wins, which is harmless because the two
     * copies describe the same std140 layout and produce the same handle.
     *
     * @return the stage's declared uniform block size in bytes, 0 when it has none
     */
    private static int readMembers(java.nio.ByteBuffer b, Map<String, UniformSlot> slots,
                                   String shaderKey) {
        int blockBytes = b.getInt();
        int count = b.getShort() & 0xffff;
        for (int i = 0; i < count; i++) {
            int nameLen = b.getShort() & 0xffff;
            byte[] nameBytes = new byte[nameLen];
            b.get(nameBytes);
            String name = new String(nameBytes, StandardCharsets.UTF_8);
            int kind = b.get() & 0xff;
            int blockOffset = b.getShort() & 0xffff;
            int blockLen = b.getShort() & 0xffff;
            byte[] blockNameBytes = new byte[blockLen];
            b.get(blockNameBytes);
            String block = new String(blockNameBytes, StandardCharsets.UTF_8);

            if (slots.containsKey(name)) continue;

            // Kind 4 (integer-as-Vec4) does get a Vec4 handle. The std140 source
            // bytes are int32s, but the MSL declares the slot as float (rewritten
            // by ShaderCompiler.rewriteIntegerUniformMembers), so bgfx reflects
            // it as Float/Float2/Float3/Float4 — depending on the post-rewrite
            // width — and the patched Metal backend's uniform loop registers it
            // as one vec4. bindUniforms reinterprets the int32 source bytes as
            // float32s before bgfx_set_uniform so the bits are read back as the
            // numeric value the shader expects (e.g. chunkX, chunkY, chunkZ).
            //
            // `count` must be 3 for a mat3, matching UniformSlot.setUniformNum().
            // bgfx sizes the uniform's storage as
            // `alignUp(g_uniformTypeSize[type] * count, 16)` at create time but
            // memcpys `g_uniformTypeSize[type] * <num passed to set_uniform>` on
            // update — and for a mat3 the commit loop requires num == 3 (it iterates
            // num/3 times, once per column). Creating with 1 and setting with 3
            // therefore writes 108 bytes into a 48-byte allocation: a native heap
            // overflow that corrupts the uniform pool and later surfaces as a SIGBUS
            // in IOGPUMetalSuballocatorFree, with nothing pointing at this line.
            // No vanilla shader has a mat3, so this never fired here; it is fixed
            // for symmetry with PackProgramLoader, where a pack's u_normalMatrix
            // does trip it.
            int uniformCount = kind == 2 ? 3 : 1;
            int handle = BgfxNative.createUniform(name, bgfxType(kind), uniformCount);
            if (handle == 0xffff) {
                LOG.error("bgfx_create_uniform rejected '{}' for {}", name, shaderKey);
                continue;
            }
            slots.put(name, new UniformSlot(handle, kind, blockOffset, block, name));
        }
        return blockBytes;
    }

    /** Reads the sampler table (the tail of a sidecar) into {@code out}. */
    private static void readSamplerStages(java.nio.ByteBuffer b, Map<String, Integer> out) {
        int samplerCount = b.getShort() & 0xffff;
        for (int i = 0; i < samplerCount; i++) {
            int nameLen = b.getShort() & 0xffff;
            byte[] nameBytes = new byte[nameLen];
            b.get(nameBytes);
            String name = new String(nameBytes, StandardCharsets.UTF_8);
            int stage = b.get() & 0xff;
            out.putIfAbsent(name, stage);
        }
    }

    /**
     * bgfx {@code UniformType} for a sidecar kind: 0 Vec4, 1 Mat4, 2 Mat3,
     * 4 integer-as-Vec4.
     *
     * <p>Kinds 0 and 4 both map to {@code Vec4}; the distinction lives in the
     * binding code, not the bgfx type tag. The patched Metal backend maps the
     * shader-side float types these slots now declare to {@code Vec4} as well,
     * so the tag agrees with the reflection regardless.
     */
    private static int bgfxType(int kind) {
        return switch (kind) {
            case 1 -> BgfxShaderBlob.UNIFORM_TYPE_MAT4;
            case 2 -> BgfxShaderBlob.UNIFORM_TYPE_MAT3;
            default -> BgfxShaderBlob.UNIFORM_TYPE_VEC4;
        };
    }

    // ------------------------------------------------------------------ cache keys

    /**
     * Reproduces {@code Prewarm#cacheFile} exactly.
     *
     * <p>The prewarm keys on the asset's file name (not its full id), the sorted
     * defines rendered as {@code key=value}, and the format version. Any drift
     * here produces a silent cache miss for every pipeline, so it is spelled out
     * in one place rather than inlined at each call site.
     */
    private static String cacheKey(RenderPipeline pipeline) {
        return pipeline.getLocation() + "|" + pipeline.getVertexShader() + "|"
                + pipeline.getFragmentShader() + "|" + defines(pipeline);
    }

    private static String cacheKey(String shaderId, Object shaderDefines, boolean vertex) {
        return cacheKey(shaderId, shaderDefines, vertex, false);
    }

    /**
     * Artifact file stem for one stage, mirroring {@code Prewarm#cacheFile}.
     *
     * <p>The flip suffix is appended to the <em>label</em> before hashing, because
     * the prewarm hashes {@code label|defines|version} and the flipped artifact's
     * label is {@code <name>.v.flipy}. Appending to the hash instead would compute
     * a key that exists in neither.
     */
    private static String cacheKey(String shaderId, Object shaderDefines, boolean vertex,
                                   boolean flipY) {
        String name = shaderId.substring(shaderId.lastIndexOf('/') + 1);
        List<String> d = definesOf(shaderDefines);
        String label = name
                + (d.isEmpty() ? "" : "_" + String.join("_", d))
                + (vertex ? ".v" : ".f")
                + (flipY ? ".flipy" : "");
        return sha(label + "|" + d + "|v" + CACHE_FORMAT);
    }

    private static String defines(RenderPipeline pipeline) {
        return String.join(",", definesOf(pipeline.getShaderDefines()));
    }

    /**
     * Mirrors {@code PipelineCensus#defines}: {@code ShaderDefines} is a record of
     * a name-&gt;value map and a set of bare flags, read structurally so a
     * vanilla rename does not break it. Both become {@code key=value} entries,
     * sorted to match the prewarm.
     */
    private static List<String> definesOf(Object shaderDefines) {
        if (shaderDefines == null) return List.of();
        Set<String> out = new java.util.LinkedHashSet<>();
        for (Field f : shaderDefines.getClass().getDeclaredFields()) {
            if (f.isSynthetic() || Modifier.isStatic(f.getModifiers())) continue;
            f.setAccessible(true);
            try {
                Object v = f.get(shaderDefines);
                if (v instanceof Map<?, ?> map) {
                    for (var e : map.entrySet()) out.add(e.getKey() + "=" + e.getValue());
                } else if (v instanceof Set<?> set) {
                    for (Object flag : set) out.add(flag + "=1");
                }
            } catch (IllegalAccessException e) {
                LOG.warn("could not read ShaderDefines field {}", f.getName(), e);
            }
        }
        List<String> sorted = new ArrayList<>(out);
        Collections.sort(sorted);
        return sorted;
    }

    private static String sha(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] load(String key) {
        return loadFile(key + ".bin");
    }

    private static byte[] loadFile(String file) {
        String path = RESOURCE_ROOT + file;
        try (InputStream in = BgfxPipelineResolver.class.getResourceAsStream(path)) {
            return in == null ? null : in.readAllBytes();
        } catch (IOException e) {
            LOG.warn("could not read {}", path, e);
            return null;
        }
    }

    public static int failureCount() {
        return failures;
    }
}
