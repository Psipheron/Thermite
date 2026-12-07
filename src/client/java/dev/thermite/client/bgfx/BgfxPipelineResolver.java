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

    /** Must match {@code Prewarm.CACHE_FORMAT}; part of the artifact key. */
    private static final int CACHE_FORMAT = 13;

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
        int samplerStage(String name) {
            Integer s = samplerStages.get(name);
            return s == null ? -1 : s;
        }

        /** bgfx sampler uniform handle for a name, or 0xffff when absent. */
        int samplerHandle(String name) {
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
     */
    public record UniformSlot(int handle, int kind, int blockOffset, String block) {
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
        int bytes() {
            return switch (kind) {
                case 1 -> 64; // Mat4
                case 2 -> 48; // Mat3 (three 16-byte columns in a std140 block)
                default -> 16; // Vec4 and integer-as-Vec4 (always a full vec4 slot)
            };
        }

        /** True for a member bgfx cannot take a handle for; it is never set. */
        boolean unbindable() {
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
         * all. No mat3 appears in the current shader corpus, but the two must stay
         * in step with {@link #bytes()} or the upload reads past what we copied.
         * Integer-as-Vec4 ({@code KIND_INT_AS_VEC4}) is also written as one vec4.
         */
        int setUniformNum() {
            return kind == 2 ? 3 : 1;
        }
    }

    /** Shader cache key to resolved program; one program serves every pipeline sharing it. */
    private static final Map<String, Program> PROGRAMS = new ConcurrentHashMap<>();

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
        if (!isAvailable()) return null;

        String key = cacheKey(pipeline);
        Program cached = PROGRAMS.get(key);
        if (cached != null) return cached.handle == 0 ? null : cached;

        Program program = build(pipeline, key);
        PROGRAMS.put(key, program);
        return program.handle == 0 ? null : program;
    }

    private static Program build(RenderPipeline pipeline, String key) {
        try {
            String vshKey = cacheKey(pipeline.getVertexShader().toString(),
                    pipeline.getShaderDefines(), true);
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

    /** Groups merged-block members by the block they were declared in. */
    private static Map<String, List<UniformSlot>> groupByBlock(
            Map<String, UniformSlot> slots) {
        Map<String, List<UniformSlot>> out = new LinkedHashMap<>();
        for (Map.Entry<String, UniformSlot> e : slots.entrySet()) {
            out.computeIfAbsent(e.getValue().block(), k -> new ArrayList<>()).add(e.getValue());
        }
        return out;
    }

    private static Program empty() {
        return new Program(0, -1, Map.of(), 0, List.of(), new VertexLayoutBuilder.VbLayout(
                new int[0], new int[0], new int[0], new boolean[0], new boolean[0],
                List.of(), new int[0], new int[0], new int[0], 0, 0),
                Map.of(), Map.of(), Map.of());
    }
    // ------------------------------------------------------------------ uniforms

    private record UniformLayout(Map<String, UniformSlot> slots, int blockSize,
                                 Map<String, Integer> samplerStages,
                                 Map<String, Integer> samplerHandles) {}

    /**
     * Reads the {@code .layoutbin} sidecar for a program's two stages and turns
     * each {@code _mtl_u} member into a live bgfx uniform handle.
     *
     * <p>The uniform block members are read from the vertex shader's sidecar
     * (uniform blocks are declared on both stages with the same layout, so either
     * works). The sampler map is the <em>union</em> of both stages: a sampler is
     * frequently declared only in the fragment shader (every {@code core/*.fsh}
     * that samples a texture), so reading just the vertex sidecar would leave the
     * runtime with no {@code [[texture(N)]]} for the names vanilla binds.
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
        if (raw == null) {
            LOG.warn("no uniform layout for {}; uniforms will not bind", vshKey);
            return new UniformLayout(Map.of(), 0, Map.of(), Map.of());
        }
        java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int blockBytes = b.getInt();
        int count = b.getShort() & 0xffff;
        Map<String, UniformSlot> slots = new HashMap<>(count * 2);
        for (int i = 0; i < count; i++) {
            int nameLen = b.getShort() & 0xffff;
            byte[] nameBytes = new byte[nameLen];
            b.get(nameBytes);
            String name = new String(nameBytes, StandardCharsets.UTF_8);
            int kind = b.get() & 0xff;
            int blockOffset = b.getShort() & 0xffff;
            int blockLen = b.getShort() & 0xffff;
            byte[] blockBytes2 = new byte[blockLen];
            b.get(blockBytes2);
            String block = new String(blockBytes2, StandardCharsets.UTF_8);

            // Kind 4 (integer-as-Vec4) does get a Vec4 handle. The std140 source
            // bytes are int32s, but the MSL declares the slot as float (rewritten
            // by ShaderCompiler.rewriteIntegerUniformMembers), so bgfx reflects
            // it as Float/Float2/Float3/Float4 — depending on the post-rewrite
            // width — and the patched Metal backend's uniform loop registers it
            // as one vec4. bindUniforms reinterprets the int32 source bytes as
            // float32s before bgfx_set_uniform so the bits are read back as the
            // numeric value the shader expects (e.g. chunkX, chunkY, chunkZ).
            int handle = BgfxNative.createUniform(name, bgfxType(kind), 1);
            if (handle == 0xffff) {
                LOG.error("bgfx_create_uniform rejected '{}' for {}", name, vshKey);
                continue;
            }
            slots.put(name, new UniformSlot(handle, kind, blockOffset, block));
        }
        Map<String, Integer> samplerStages = new LinkedHashMap<>();
        readSamplerStages(b, samplerStages);
        // Merge the fragment stage's samplers, which is where most of them live.
        if (!fshKey.equals(vshKey)) {
            byte[] frag = loadFile(fshKey + ".bin.layoutbin");
            if (frag != null) {
                java.nio.ByteBuffer fb =
                        java.nio.ByteBuffer.wrap(frag).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                fb.getInt();
                int mcount = fb.getShort() & 0xffff;
                for (int i = 0; i < mcount; i++) {
                    int nl = fb.getShort() & 0xffff;
                    fb.position(fb.position() + nl);
                    fb.get();                       // kind
                    fb.getShort();                   // blockOffset
                    int bl = fb.getShort() & 0xffff;
                    fb.position(fb.position() + bl);
                }
                readSamplerStages(fb, samplerStages);
            }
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
        String name = shaderId.substring(shaderId.lastIndexOf('/') + 1);
        List<String> d = definesOf(shaderDefines);
        String label = name
                + (d.isEmpty() ? "" : "_" + String.join("_", d))
                + (vertex ? ".v" : ".f");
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
