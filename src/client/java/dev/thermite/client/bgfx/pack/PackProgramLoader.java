package dev.thermite.client.bgfx.pack;

import dev.thermite.client.bgfx.BgfxPipelineResolver;
import dev.thermite.client.bgfx.VertexLayoutBuilder;
import dev.thermite.client.bgfx.ffm.BgfxNative;
import dev.thermite.client.bgfx.shader.BgfxShaderBlob;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Loads a pack program: the two artifact stems for one entry, as a bgfx program.
 *
 * <h2>Keying</h2>
 *
 * <p>Vanilla artifacts are keyed on the pipeline's location, vertex/fragment
 * shader ids and defines ({@code BgfxPipelineResolver.cacheKey}). A pack has none
 * of those — its defines come from its own {@code #define} block and it is
 * addressed by file name — so the prewarm keys on
 * {@code <entry>.<v|f>[.flipy]|[]|v<CACHE_FORMAT>} instead
 * ({@code Prewarm.cacheFile}). This class reproduces that hash exactly; drift
 * between the two produces a silent miss for every pack program.
 */
public final class PackProgramLoader {

    private static final Logger LOG = LoggerFactory.getLogger("thermite/pack");

    /**
     * Must equal {@code Prewarm.CACHE_FORMAT}.
     *
     * <p>Part of the artifact stem hash, so the two values have to move together:
     * the prewarm writes {@code msl/<hash>.bin} derived from
     * {@code label|defines|v<CACHE_FORMAT>}, and this class recomputes the same hash
     * to find it. A mismatch is not an error — it is a miss for every pack program,
     * which renders as "the pack does nothing".
     */
    private static final int CACHE_FORMAT = 16;

    /**
     * The DRAWBUFFERS string for a pack entry, or null when none.
     *
     * <p>Reads the entry's {@code .drawbin} sidecar if one exists. The string is
     * the digit sequence from the pack's last {@code /* DRAWBUFFERS:N *\/} comment
     * after include flattening (see {@code Prewarm.resolvedDrawbuffers}); each
     * digit is the {@code colortex} number written at that output slot.
     *
     * <p>Returned verbatim so the caller can decode per-slot. The default — no
     * comment, no sidecar, vanilla-style "one attachment, slot 0 is colortex0" —
     * is the null case. A pack program that declares no DRAWBUFFERS comment writes
     * exactly one attachment, which is what every entry does on the default
     * profile.
     */
    public static String drawbuffersFor(String entry) {
        return loadDrawSidecar(artifactStem(entry, false, false));
    }

    /**
     * Loads a pack's {@code .drawbin} sidecar, or returns null if absent.
     *
     * <p>The sidecar is plain text (the digit string from
     * {@code Prewarm.resolvedDrawbuffers}), so this is a single UTF-8 read. An
     * empty file returns null rather than the empty string so the caller can treat
     * "no comment" and "empty sidecar" identically: both mean the default
     * single-attachment layout.
     */
    private static String loadDrawSidecar(String stem) {
        String path = PackPipelineMap.RESOURCE_ROOT + stem + ".bin.drawbin";
        try (InputStream in = PackProgramLoader.class.getResourceAsStream(path)) {
            if (in == null) return null;
            String s = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            return s.isEmpty() ? null : s;
        } catch (IOException e) {
            LOG.warn("could not read {}", path, e);
            return null;
        }
    }

    /**
     * The alpha-test reference value for a pack entry, or null when none.
     *
     * <p>Reads the entry's {@code .alphabin} sidecar if one exists. The sidecar
     * carries the float value bgfx's {@code BGFX_STATE_ALPHA_REF} state bit takes,
     * scaled to the 16-bit field at bits 8..23 of the 64-bit state mask. A null
     * return means the entry has no alpha-test configuration, which is the normal
     * case for everything that is not cutout-style.
     */
    public static Float alphaRefFor(String entry) {
        byte[] raw = loadAlphaSidecar(artifactStem(entry, false, false));
        if (raw == null) return null;
        // Match the prewarm's renderAlphaBin: 4 bytes of header (compare+pad),
        // then the f32 ref. The runtime multiplies by 255 to fit the uint16 field.
        if (raw.length < 8) return null;
        return java.nio.ByteBuffer.wrap(raw)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .getFloat(4);
    }

    /** Loads a pack's {@code .alphabin} sidecar, or returns null if absent. */
    private static byte[] loadAlphaSidecar(String stem) {
        String path = PackPipelineMap.RESOURCE_ROOT + stem + ".bin.alphabin";
        try (InputStream in = PackProgramLoader.class.getResourceAsStream(path)) {
            return in == null ? null : in.readAllBytes();
        } catch (IOException e) {
            LOG.warn("could not read {}", path, e);
            return null;
        }
    }

    private PackProgramLoader() {}

    /**
     * Resolves the artifact stem for one stage.
     *
     * <p>Mirrors {@code Prewarm.cacheFile}: {@code sha256(label + "|" + defines
     * + "|v" + CACHE_FORMAT)} truncated to 8 bytes, where {@code defines} renders
     * as a sorted list — empty for a pack.
     */
    static String artifactStem(String entry, boolean vertex, boolean flipY) {
        String label = entry + (vertex ? ".v" : ".f") + (flipY ? ".flipy" : "");
        return sha(label + "|[]|v" + CACHE_FORMAT);
    }

    /**
     * Creates a bgfx program for {@code entry}.
     *
     * @return a handle, or 0 when the artifacts are missing (already logged)
     */
    public static int create(String entry, boolean flipY) {
        String vsh = artifactStem(entry, true, flipY);
        String fsh = artifactStem(entry, false, false);

        byte[] vs = load(vsh);
        byte[] fs = load(fsh);
        if (vs == null || fs == null) {
            // Loud, and names both the stem and the root: "no program" otherwise
            // looks identical to a shader that bgfx rejected, and the two have
            // nothing in common.
            LOG.error("missing pack artifact for entry '{}' (v={} f={}); looked for {}{}.bin"
                            + " and {}{}.bin. Run `./gradlew prewarmPack -PpackDir=...`; the"
                            + " artifacts are staged into {} by processClientResources",
                    entry, vs == null, fs == null,
                    PackPipelineMap.RESOURCE_ROOT, vsh,
                    PackPipelineMap.RESOURCE_ROOT, fsh,
                    PackPipelineMap.RESOURCE_ROOT);
            return 0;
        }

        // The artifact is raw MSL text, NOT a bgfx blob. bgfx's create_shader
        // expects its own container (magic, chained hashes, uniform table, then
        // the payload), so passing the text straight in returns BGFX_INVALID_HANDLE
        // with no diagnostic of its own. The vanilla path wraps with the same
        // builder; a pack program needs it too.
        Map<String, Integer> samplerStages = readSamplerStages(entry);
        List<BgfxShaderBlob.Uniform> samplerTable = new ArrayList<>();
        for (var e : samplerStages.entrySet()) {
            samplerTable.add(BgfxShaderBlob.Uniform.sampler(e.getKey(), e.getValue()));
        }
        // hashOut(vertex) == hashIn(fragment), or Context::createProgram rejects
        // the link outright.
        int link = BgfxShaderBlob.hash("varyings");
        byte[] vshBlob = BgfxShaderBlob.build(true, 0, link, samplerTable, vs);
        byte[] fshBlob = BgfxShaderBlob.build(false, link, 0, samplerTable, fs);

        int hvs = BgfxNative.createShader(vshBlob);
        int hfs = BgfxNative.createShader(fshBlob);
        if (hvs == 0xffff) {
            LOG.error("bgfx rejected the vertex chunk for pack entry '{}' ({}.bin)", entry, vsh);
            return 0;
        }
        if (hfs == 0xffff) {
            // The vertex handle is deliberately leaked: bgfx has no destroyShader
            // binding here, and a program that never links is a startup-time
            // failure, so one orphaned handle costs nothing.
            LOG.error("bgfx rejected the fragment chunk for pack entry '{}' ({}.bin)", entry, fsh);
            return 0;
        }
        int program = BgfxNative.createProgram(hvs, hfs, true);
        if (program == 0xffff) {
            LOG.error("bgfx_create_program failed for pack entry '{}'", entry);
            return 0;
        }
        PackPipelineMap.noteActive(entry, vsh);
        LOG.info("pack program ready for '{}' (v={}.bin f={}.bin samplers={})",
                entry, vsh, fsh, samplerStages.keySet());
        return program;
    }

    /**
     * Reads a pack sidecar: pack member name to its bytes per draw, plus the
     * block offsets needed to fill them from vanilla's slices.
     *
     * <p>Uses the same binary layout the vanilla sidecar does
     * ({@code Prewarm#renderLayoutBin}), because the pack path runs through the
     * same {@code GlslPrep} merge — the block is just named differently.
     */
    public static Layout readLayout(String entry, boolean flipY) {
        byte[] raw = loadSidecar(artifactStem(entry, true, flipY));
        byte[] fragRaw = loadSidecar(artifactStem(entry, false, false));
        if (raw == null && fragRaw == null) return Layout.EMPTY;

        Map<String, Member> members = new LinkedHashMap<>();
        // Vertex first, then fragment, and the first stage to declare a member
        // wins. That is the same precedence the vanilla reader uses
        // (`BgfxPipelineResolver.readMembers`: skip a name already present), and
        // the offsets agree because both stages' members come from the same
        // merged `_mtl_u` block — the per-member offset is identical either way.
        //
        // putIfAbsent, not putAll: putAll would overwrite, letting the fragment
        // stage win and reversing the documented precedence.
        parseSidecar(raw).members().forEach(members::putIfAbsent);
        parseSidecar(fragRaw).members().forEach(members::putIfAbsent);
        return new Layout(members);
    }

    /** One sidecar member: std140 offset within its own block, and its size. */
    public record Member(String block, int blockOffset, int kind) {}

    /** Pack member name to its layout. */
    public record Layout(Map<String, Member> members) {
        static final Layout EMPTY = new Layout(Map.of());

        public boolean isEmpty() {
            return members.isEmpty();
        }
    }

    /**
     * The parsed contents of one {@code .layoutbin} sidecar.
     *
     * <p>Members and samplers live in the same file — members first, then a
     * sampler table — so they are read together. Splitting them into two parsers
     * was the original bug: the sampler half re-implemented the member walk with
     * a single arithmetic skip, got the field order wrong, and read a block name's
     * first two bytes as a length. That threw
     * {@code IllegalArgumentException: newPosition > limit} on the render thread
     * during chunk rendering, which is a hard client crash rather than a wrong
     * picture.
     */
    private record Sidecar(Map<String, Member> members, Map<String, Integer> samplers) {
        static final Sidecar EMPTY = new Sidecar(Map.of(), Map.of());
    }

    /**
     * Parses a sidecar, field by field in the writer's exact order.
     *
     * <p>Format (little-endian), from {@code Prewarm#renderLayoutBin}:
     *
     * <pre>
     *   u32 blockBytes
     *   u16 memberCount
     *   repeat: u16 nameLen, u8[] name, u8 kind, u16 blockOffset, u16 blockLen, u8[] block
     *   u16 samplerCount
     *   repeat: u16 nameLen, u8[] name, u8 stage
     * </pre>
     *
     * <p>Never throws. This runs on the render thread from {@code setPipeline}, so
     * a malformed or truncated artifact has to degrade to "no uniforms" — a wrong
     * frame — rather than propagate out of the render loop and kill the client.
     * Truncation is therefore handled by returning whatever parsed cleanly.
     */
    private static Sidecar parseSidecar(byte[] raw) {
        if (raw == null || raw.length < 6) return Sidecar.EMPTY;
        java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(raw)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        Map<String, Member> members = new LinkedHashMap<>();
        Map<String, Integer> samplers = new LinkedHashMap<>();
        try {
            b.getInt(); // block bytes, informational
            int count = b.getShort() & 0xffff;
            for (int i = 0; i < count; i++) {
                // Each field is read individually rather than skipped by a combined
                // arithmetic offset. A single `position(pos + n + 1 + 2 + 2)` is what
                // went wrong before: it consumed blockLen and then treated the block
                // name as a length, and the mistake is invisible because both stages
                // parse "without error" until the seek overruns the buffer.
                int nameLen = b.getShort() & 0xffff;
                byte[] name = new byte[nameLen];
                b.get(name);
                int kind = b.get() & 0xff;
                int blockOffset = b.getShort() & 0xffff;
                int blockLen = b.getShort() & 0xffff;
                b.position(b.position() + blockLen);
                members.putIfAbsent(new String(name, java.nio.charset.StandardCharsets.UTF_8),
                        new Member(null, blockOffset, kind));
            }
            if (b.remaining() < 2) return new Sidecar(members, samplers);
            int samplerCount = b.getShort() & 0xffff;
            for (int i = 0; i < samplerCount; i++) {
                int nameLen = b.getShort() & 0xffff;
                byte[] name = new byte[nameLen];
                b.get(name);
                samplers.put(new String(name, java.nio.charset.StandardCharsets.UTF_8),
                        b.get() & 0xff);
            }
            return new Sidecar(members, samplers);
        } catch (RuntimeException e) {
            // BufferUnderflow/IllegalArgument from a truncated or corrupt artifact.
            // Report once per distinct length so a broken build is visible in the
            // log, then draw with whatever parsed.
            if (BAD_SIDECAR.add(raw.length)) {
                LOG.error("malformed pack sidecar ({} bytes): parsed {} member(s), "
                                + "{} sampler(s) before the format stopped making sense; "
                                + "uniforms beyond that will stay zero. Re-run prewarmPack.",
                        raw.length, members.size(), samplers.size(), e);
            }
            return new Sidecar(members, samplers);
        }
    }

    /** Sidecar lengths already reported as malformed. */
    private static final java.util.Set<Integer> BAD_SIDECAR =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    /**
     * Wraps a created program handle with the metadata a draw needs.
     *
     * @param pipeline the pipeline this pack entry is substituting for. Its
     *                 {@code VertexFormat} is the vertex layout: the pack's own
     *                 shader declares attributes by name ({@code a_position},
     *                 {@code a_texcoord0}, …) and bgfx matches those against this
     *                 pipeline's format, so the layout that describes the stream
     *                 is the pipeline's, not the pack's.
     *
     *                 <p>It is not optional. The draw path uploads the vertex
     *                 buffer through {@code Program.vbLayout()} and computes the
     *                 vertex count as {@code bytes / stride}. Handing back
     *                 {@link VertexLayoutBuilder#empty()} (stride 0) makes that
     *                 division zero, the upload aborts with "has no whole
     *                 vertices", and every terrain draw is silently dropped —
     *                 water, which is not pack-mapped, keeps drawing, which is what
     *                 made this look like a shader fault.
     */
    public static BgfxPipelineResolver.Program build(int program, String entry,
                                                     RenderPipeline pipeline) {
        return build(program, entry, pipeline, false);
    }

    /**
     * As {@link #build(int, String, RenderPipeline)}, for a clip-Y-negated vertex
     * variant.
     *
     * <p>The flag has to be threaded through rather than assumed: this method reads
     * the same artifacts {@link #create} loaded, so a caller that created the
     * flipped program and a builder that checked the unflipped one would disagree
     * about which files exist. The two sidecars describe identical uniforms today —
     * the member table is derived from the same source and the sampler table from
     * the shared fragment stage — so the only observable difference is the
     * existence check, and that is exactly the failure it should report.
     *
     * @param flipY true when {@code program} was created from the flipped variant
     */
    public static BgfxPipelineResolver.Program build(int program, String entry,
                                                     RenderPipeline pipeline,
                                                     boolean flipY) {
        byte[] vsSource = load(artifactStem(entry, true, flipY));
        byte[] fsSource = load(artifactStem(entry, false, false));
        if (vsSource == null || fsSource == null) return BgfxPipelineResolver.emptyProgram();

        Layout layout = readLayout(entry, flipY);
        Map<String, Integer> samplerStages = readSamplerStages(entry);

        // The samplers must be declared identically on both stages or bgfx rejects
        // the link ("texture dimension mismatch"); the artifact already passed
        // through the same blob builder in the vanilla path, so this is the same
        // constraint, not a new one.
        List<BgfxShaderBlob.Uniform> samplerTable = new ArrayList<>();
        for (var e : samplerStages.entrySet()) {
            samplerTable.add(BgfxShaderBlob.Uniform.sampler(e.getKey(), e.getValue()));
        }

        Map<String, Integer> samplerHandles = new LinkedHashMap<>();
        for (String name : samplerStages.keySet()) {
            int h = BgfxNative.createUniform(name, BgfxShaderBlob.UNIFORM_TYPE_SAMPLER, 1);
            if (h != 0xffff) samplerHandles.put(name, h);
            else LOG.error("pack '{}': bgfx_create_uniform(Sampler) rejected '{}'", entry, name);
        }

        // One handle per member, typed by its sidecar kind. A member with no handle
        // is left in the constant buffer at zero, which is the same degradation the
        // vanilla path accepts for unbindable integers.
        Map<String, BgfxPipelineResolver.UniformSlot> slots = new LinkedHashMap<>();
        for (var e : layout.members().entrySet()) {
            Member m = e.getValue();
            // `count` must match UniformSlot.setUniformNum(), which returns 3 for a
            // mat3 (bgfx's commit loop iterates num/3 times, so a single mat3 has to
            // be passed as num == 3).
            //
            // It is load-bearing, not cosmetic. bgfx allocates the uniform's storage
            // as `alignUp(g_uniformTypeSize[type] * count, 16)` at create time but
            // memcpys `g_uniformTypeSize[type] * <num passed to set_uniform>` on
            // update. Creating with count 1 and setting with 3 writes 108 bytes into
            // a 48-byte allocation — a native heap overflow that corrupts the
            // surrounding uniform pool and surfaces much later as a SIGBUS inside
            // IOGPUMetalSuballocatorFree, with no diagnostic pointing here at all.
            int count = m.kind() == 2 ? 3 : 1;
            int handle = BgfxNative.createUniform(e.getKey(), bgfxType(m.kind()), count);
            if (handle == 0xffff) {
                LOG.error("pack '{}': bgfx_create_uniform rejected member '{}'", entry, e.getKey());
                continue;
            }
            // block is null here: a pack program has one block, and nothing binds
            // by block name. UniformSlot needs a non-null block for the vanilla
            // groupByBlock path, which a pack program never takes.
            slots.put(e.getKey(), new BgfxPipelineResolver.UniformSlot(
                    handle, m.kind(), m.blockOffset(), "PackUniforms", e.getKey()));
        }

        // The pipeline's own vertex layout, not an empty placeholder. The draw path
        // sizes the vertex stream with this (bytes / stride), so a zero stride drops
        // every draw.
        VertexLayoutBuilder.VbLayout vbLayout = VertexLayoutBuilder.describe(pipeline);

        return new BgfxPipelineResolver.Program(
                program, -1, slots, 0, vbLayout.names().isEmpty() ? List.of() : vbLayout.names(),
                vbLayout, samplerStages, samplerHandles, Map.of());
    }

    /**
     * Builds a pack program for an entry that has no vanilla pipeline behind it.
     *
     * <p>Same as {@link #build(int, String, RenderPipeline)} except for the vertex
     * layout. That overload describes the pipeline's own format, which a substituted
     * gbuffer stage must match because it draws vanilla's vertices. A composite pass
     * draws its <em>own</em> fullscreen triangle instead, so the layout has to be
     * stated here — and it has to be the one the prewarm compiled the shader for,
     * because bgfx resolves attribute offsets by accumulating the declared sizes in
     * order.
     *
     * <p>The two attributes are the whole contract: {@code a_position} (float3) at 0
     * and {@code a_texcoord0} (float2) at 12, stride 20. A pack composite vertex
     * stage uses both — {@code ftransform()} for the position and
     * {@code gl_MultiTexCoord0} for the screen UV — so a program built against any
     * other layout reads the UV out of the position's z.
     */
    public static BgfxPipelineResolver.Program buildFullscreen(int program, String entry) {
        byte[] vsSource = load(artifactStem(entry, true, false));
        byte[] fsSource = load(artifactStem(entry, false, false));
        if (vsSource == null || fsSource == null) return BgfxPipelineResolver.emptyProgram();

        Layout layout = readLayout(entry, false);
        Map<String, Integer> samplerStages = readSamplerStages(entry);

        Map<String, Integer> samplerHandles = new LinkedHashMap<>();
        for (String name : samplerStages.keySet()) {
            int h = BgfxNative.createUniform(name, BgfxShaderBlob.UNIFORM_TYPE_SAMPLER, 1);
            if (h != 0xffff) samplerHandles.put(name, h);
            else LOG.error("pack '{}': bgfx_create_uniform(Sampler) rejected '{}'", entry, name);
        }

        Map<String, BgfxPipelineResolver.UniformSlot> slots = new LinkedHashMap<>();
        for (var e : layout.members().entrySet()) {
            Member m = e.getValue();
            // 3 for a mat3: see the note in build() about the native heap overflow
            // that a count of 1 causes when setUniformNum() then writes 3 units.
            int count = m.kind() == 2 ? 3 : 1;
            int handle = BgfxNative.createUniform(e.getKey(), bgfxType(m.kind()), count);
            if (handle == 0xffff) {
                LOG.error("pack '{}': bgfx_create_uniform rejected member '{}'", entry, e.getKey());
                continue;
            }
            slots.put(e.getKey(), new BgfxPipelineResolver.UniformSlot(
                    handle, m.kind(), m.blockOffset(), "PackUniforms", e.getKey()));
        }

        // Position then texcoord, stride 20. Must match PackComposite.VERTICES.
        int[] attribs = {BgfxNative.ATTRIB_POSITION, BgfxNative.ATTRIB_TEXCOORD0};
        int[] counts = {3, 2};
        int[] types = {BgfxNative.ATTRIB_TYPE_FLOAT, BgfxNative.ATTRIB_TYPE_FLOAT};
        VertexLayoutBuilder.VbLayout vbLayout = new VertexLayoutBuilder.VbLayout(
                attribs, counts, types,
                new boolean[]{false, false}, new boolean[]{false, false},
                List.of("a_position", "a_texcoord0"),
                new int[]{0, 12}, new int[]{12, 8},
                new int[]{0, 12},
                20, 20);

        return new BgfxPipelineResolver.Program(
                program, -1, slots, 0, List.of("a_position", "a_texcoord0"),
                vbLayout, samplerStages, samplerHandles, Map.of());
    }

    private static int bgfxType(int kind) {
        return switch (kind) {
            case 1 -> BgfxShaderBlob.UNIFORM_TYPE_MAT4;
            case 2 -> BgfxShaderBlob.UNIFORM_TYPE_MAT3;
            default -> BgfxShaderBlob.UNIFORM_TYPE_VEC4;
        };
    }

    private static byte[] load(String stem) {
        String path = PackPipelineMap.RESOURCE_ROOT + stem + ".bin";
        try (InputStream in = PackPipelineMap.class.getResourceAsStream(path)) {
            return in == null ? null : in.readAllBytes();
        } catch (IOException e) {
            LOG.warn("could not read {}", path, e);
            return null;
        }
    }

    /**
     * Reads a {@code .layoutbin} sidecar.
     *
     * <p>Separate from {@link #load} because the prewarm writes the sidecar
     * <em>beside</em> the shader as {@code <stem>.bin.layoutbin}, not as
     * {@code <stem>.layoutbin}: the shader file name already carries {@code .bin},
     * and the sidecar appends to that. Passing a full file name through
     * {@code load} would ask for {@code <stem>.bin.layoutbin.bin}, which never
     * exists — every uniform would then stay zero and the geometry would draw
     * with an identity projection, which reads as "the pack shader is broken"
     * rather than "the sidecar was not found".
     */
    private static byte[] loadSidecar(String stem) {
        String path = PackPipelineMap.RESOURCE_ROOT + stem + ".bin.layoutbin";
        try (InputStream in = PackPipelineMap.class.getResourceAsStream(path)) {
            return in == null ? null : in.readAllBytes();
        } catch (IOException e) {
            LOG.warn("could not read {}", path, e);
            return null;
        }
    }

    private static String sha(String s) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Sampler name to texture stage, from the fragment sidecar's tail.
     *
     * <p>Delegates to {@link #parseSidecar} rather than walking the file again.
     * There is exactly one reader of this format now; the previous second copy
     * drifted from the writer and crashed the render thread.
     */
    public static Map<String, Integer> readSamplerStages(String entry) {
        return parseSidecar(loadSidecar(artifactStem(entry, false, false))).samplers();
    }

    /** Exposed for the startup log: which stems a flip variant would need. */
    public static String describe(String entry) {
        return entry + ": v=" + artifactStem(entry, true, false)
                + " f=" + artifactStem(entry, false, false)
                + " v.flipy=" + artifactStem(entry, true, true);
    }

    /**
     * True when this entry's shader artifacts are present.
     *
     * <p>Used by {@link PackPipelineMap#isAvailable()} as an opt-in probe. Checks
     * the two files {@link #create} would need, so "available" and "loadable"
     * cannot disagree: a probe that only looked for one stage would enable the
     * pack and then fail at the first draw.
     */
    static boolean exists(String entry) {
        String vsh = PackPipelineMap.RESOURCE_ROOT + artifactStem(entry, true, false) + ".bin";
        String fsh = PackPipelineMap.RESOURCE_ROOT + artifactStem(entry, false, false) + ".bin";
        return PackProgramLoader.class.getResource(vsh) != null
                && PackProgramLoader.class.getResource(fsh) != null;
    }

}
