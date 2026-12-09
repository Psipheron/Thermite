package dev.thermite.client.bgfx;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import dev.thermite.client.bgfx.ffm.BgfxNative;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * Translates a vanilla {@link VertexFormat} into the parallel arrays bgfx's
 * {@code bgfx_vertex_layout_add} takes.
 *
 * <h2>Why order is load-bearing</h2>
 *
 * <p>bgfx has no API for declaring an explicit byte offset per attribute: {@code
 * VertexLayout::add} assigns {@code offset = running stride} then advances the
 * stride. So the order in which attributes are added <em>is</em> the byte layout
 * of the vertex. Vanilla's {@code VertexFormatElement} list is already in byte
 * order, so adding in list order reproduces it.
 *
 * <h2>Why vanilla's layout and bgfx's layout can disagree</h2>
 *
 * <p>They are not always the same packing, and the difference is not cosmetic.
 * Two things drive it:
 *
 * <ol>
 *   <li><b>Element-size padding.</b> bgfx computes each attribute's contribution
 *       to the stride from its own table ({@code s_attribTypeSize}), which pads
 *       some element counts. {@code Int8x3} is 3 bytes in vanilla but 4 in bgfx;
 *       so is {@code Uint8x3}. Anything after such an element shifts.</li>
 *   <li><b>Skipped attributes.</b> {@code GENERIC} has no bgfx semantic, so it is
 *       dropped — and dropping it removes its 4 bytes from bgfx's stride.</li>
 * </ol>
 *
 * <p>Measured, vanilla 1.21.11 declares
 * {@code minecraft:pipeline/lines} as {@code Position(Float3) Color(UByte4)
 * Normal(Byte3) Generic(Float1)}: 23 bytes, with {@code GENERIC} at offset 19.
 * bgfx derives 20 (Normal padded to 4, Generic gone). Uploading vanilla's raw
 * bytes into a buffer bgfx thinks is 20-byte-strided made bgfx read
 * {@code a_normal} from 3 bytes too early and compute a vertex count that did not
 * divide the upload, which asserted ("Truncating dynamic vertex buffer update").
 *
 * <p>So this class carries <em>both</em> layouts: where each declared attribute
 * sits in vanilla's packed vertex, and where bgfx will look for it. When they
 * differ, {@link #needsRepack()} is true and {@link #repack} rewrites the vertex
 * data once per mesh build. When they agree — the common case, including every
 * terrain layer — the data is used as-is and no copy happens.
 */
public final class VertexLayoutBuilder {

    private static final Logger LOG = LoggerFactory.getLogger("thermite/layout");

    /**
     * A vertex layout in both packings.
     *
     * @param attribs    bgfx attribute semantics, in declaration order
     * @param counts     element counts, parallel to {@code attribs}
     * @param types      bgfx element types, parallel to {@code attribs}
     * @param normalized whether each attribute is normalized
     * @param asInt      whether each attribute is an integer attribute
     * @param names      shader member names, parallel to {@code attribs}
     * @param srcOffsets byte offset of each declared attribute in vanilla's vertex
     * @param srcSizes   byte size of each declared attribute in vanilla's vertex
     * @param dstOffsets byte offset bgfx will use, given declaration order
     * @param srcStride  vanilla's {@code VertexFormat#getVertexSize()}
     * @param dstStride  the stride bgfx derives from {@code attribs}
     */
    public record VbLayout(int[] attribs, int[] counts, int[] types, boolean[] normalized,
                           boolean[] asInt, List<String> names,
                           int[] srcOffsets, int[] srcSizes, int[] dstOffsets,
                           int srcStride, int dstStride) {

        /** The stride bgfx uses; ranges are allocated and uploaded in these units. */
        public int stride() { return dstStride; }

        /**
         * A key identifying bgfx's decoding of a vertex, i.e. everything that
         * decides where bgfx reads each attribute from.
         *
         * <p>The stride alone is <em>not</em> a sufficient key. bgfx derives an
         * attribute's offset by accumulating the sizes of the attributes declared
         * before it, so two layouts can share a stride while placing the same
         * attribute at different offsets. Vanilla 1.21.11 has exactly that:
         * {@code pipeline/gui_text} declares
         * {@code Position, Color, UV, UV2} and {@code pipeline/opaque_particle}
         * declares {@code Position, UV, Color, UV2} — both 28 bytes, but the color
         * sits at offset 24 in the first and 12 in the second.
         *
         * <p>A bgfx dynamic vertex buffer is created with one layout and every
         * vertex in it is decoded with that layout for the life of the handle, so
         * ranges from incompatible pipelines must not share one.
         */
        public String signature() {
            StringBuilder sb = new StringBuilder(96);
            sb.append(dstStride).append('|');
            for (int i = 0; i < attribs.length; i++) {
                sb.append(attribs[i]).append(':').append(counts[i]).append(':')
                        .append(types[i])
                        .append(normalized[i] ? 'n' : '-')
                        .append(asInt[i] ? 'i' : '-')
                        .append(';');
            }
            return sb.toString();
        }

        /**
         * True when vanilla's packing differs from bgfx's, so raw vertices cannot
         * be uploaded directly.
         *
         * <p>The stride test alone is not sufficient in principle (two layouts
         * could share a stride and differ in offsets), so the offsets are compared
         * too. With a matching stride and matching offsets the copy is a no-op and
         * is skipped.
         */
        public boolean needsRepack() {
            if (srcStride != dstStride) return true;
            for (int i = 0; i < srcOffsets.length; i++) {
                if (srcOffsets[i] != dstOffsets[i]) return true;
            }
            return false;
        }

        /**
         * Rewrites vanilla-packed vertices into bgfx's packing.
         *
         * <p>Per attribute the declared byte span is copied from its vanilla
         * offset to its bgfx offset. Bytes bgfx allocates but vanilla does not
         * supply (the padding behind {@code Int8x3}) are left zero, which is what
         * an unread tail would be anyway; an attribute vanilla supplies but bgfx
         * cannot express is dropped, so a skipped {@code GENERIC} simply
         * disappears.
         *
         * <p>Called once per mesh build, not per frame, and only for the handful
         * of pipelines whose packings disagree.
         */
        public byte[] repack(byte[] src) {
            if (!needsRepack()) return src;
            if (dstStride <= 0 || srcStride <= 0) return src;

            int vertices = src.length / srcStride;
            byte[] out = new byte[vertices * dstStride];
            int copyable = Math.min(srcOffsets.length, Math.min(dstOffsets.length,
                    Math.min(srcSizes.length, dstOffsets.length)));
            for (int v = 0; v < vertices; v++) {
                int from = v * srcStride;
                int to = v * dstStride;
                for (int i = 0; i < copyable; i++) {
                    // Never read past this attribute's own span: bgfx may reserve
                    // more bytes than vanilla packs (the Int8x3 padding), and
                    // copying into that padding would pull in the next field.
                    int n = Math.min(srcSizes[i], dstStride - dstOffsets[i]);
                    if (n <= 0) continue;
                    System.arraycopy(src, from + srcOffsets[i], out, to + dstOffsets[i], n);
                }
            }
            return out;
        }
    }

    private VertexLayoutBuilder() {}

    public static VbLayout describe(RenderPipeline pipeline) {
        VertexFormat format = pipeline.getVertexFormat();
        List<VertexFormatElement> elements = format.getElements();

        List<Integer> attribs = new ArrayList<>(elements.size());
        List<Integer> counts = new ArrayList<>(elements.size());
        List<Integer> types = new ArrayList<>(elements.size());
        List<Boolean> normalized = new ArrayList<>(elements.size());
        List<Boolean> asInt = new ArrayList<>(elements.size());
        List<String> names = new ArrayList<>(elements.size());
        List<Integer> srcOffsets = new ArrayList<>(elements.size());
        List<Integer> srcSizes = new ArrayList<>(elements.size());

        // Walk the elements in order, tracking the running vanilla offset. An
        // element we cannot express still advances that offset, because the bytes
        // it occupies are in the buffer whether or not bgfx reads them.
        int srcOffset = 0;
        for (VertexFormatElement e : elements) {
            int attrib = attribFor(e);
            int size = e.byteSize();
            if (attrib >= 0) {
                attribs.add(attrib);
                counts.add(e.count());
                types.add(bgfxType(e.type()));

                // Vanilla's own attribute setup splits in two, and the split is
                // not cosmetic. Its GL backend (fxp$a) sends POSITION/GENERIC/UV
                // through glVertexAttribIPointer when the element type is not
                // FLOAT — an *integer* attribute, never normalized — and only
                // NORMAL/COLOR through glVertexAttribPointer with normalized=true.
                //
                // The lightmap coordinate is the case that matters: the text
                // pipeline declares `in ivec2 UV2` fed from SHORT elements, and
                // normalizing it turns the values into 0..1 fractions. bgfx's
                // Metal backend then describes the attribute as
                // MTLVertexFormatShort2Normalized, which Metal refuses to bind to
                // an `int2` shader input ("Vertex attribute a_texcoord2 of type
                // int2 cannot be read using MTLAttributeFormatShort2Normalized") —
                // the pipeline never builds, so every button label silently
                // vanishes.
                boolean integerType = switch (e.type()) {
                    case UBYTE, BYTE, USHORT, SHORT, UINT, INT -> true;
                    default -> false;
                };
                boolean normalizable = e.usage() == VertexFormatElement.Usage.COLOR
                        || e.usage() == VertexFormatElement.Usage.NORMAL;
                normalized.add(normalizable && integerType);
                asInt.add(integerType && !normalizable);
                names.add(nameFor(attrib));
                srcOffsets.add(srcOffset);
                srcSizes.add(size);
            } else {
                LOG.debug("pipeline {} declares {} (offset {}, {} bytes) with no bgfx "
                                + "semantic; it is skipped and its bytes stay in the stream",
                        pipeline.getLocation(), e, srcOffset, size);
            }
            srcOffset += size;
        }

        // bgfx assigns offsets by accumulating each declared attribute's size from
        // its own table, which is the only way to know where it will actually look.
        int[] attribsArr = toIntArray(attribs);
        int[] countsArr = toIntArray(counts);
        int[] typesArr = toIntArray(types);
        int[] dstOffsetsArr = new int[attribsArr.length];
        int dst = 0;
        for (int i = 0; i < attribsArr.length; i++) {
            dstOffsetsArr[i] = dst;
            dst += bgfxAttribSize(typesArr[i], countsArr[i]);
        }

        if (LOG.isDebugEnabled() || Boolean.getBoolean("thermite.drawDebug")) {
            StringBuilder sb = new StringBuilder("layout ").append(pipeline.getLocation())
                    .append(" srcStride=").append(format.getVertexSize())
                    .append(" dstStride=").append(dst).append(" [");
            for (VertexFormatElement e : elements) {
                sb.append(e.usage()).append(e.index()).append(':').append(e.type())
                        .append('x').append(e.count()).append('=').append(e.byteSize()).append(' ');
            }
            sb.append(']');
            LOG.info(sb.toString());
        }

        int srcStride = format.getVertexSize();
        if (srcStride != dst) {
            LOG.info("pipeline {} needs vertex repacking: vanilla stride {}, bgfx stride {}",
                    pipeline.getLocation(), srcStride, dst);
        }

        return new VbLayout(attribsArr, countsArr, typesArr,
                toBoolArray(normalized), toBoolArray(asInt), names,
                toIntArray(srcOffsets), toIntArray(srcSizes), dstOffsetsArr,
                srcStride, dst);
    }

    /**
     * Bytes bgfx contributes to the stride for one attribute.
     *
     * <p>From {@code VertexLayout::add} in bgfx's {@code vertexlayout.cpp}:
     * {@code m_stride += s_attribTypeSize[renderer][type][num-1]}. The values below
     * are that table, and the padding is why they are not simply
     * {@code elementBytes * count} — {@code Int8} and {@code Uint8} reserve
     * {@code {1,2,4,4}} for counts 1..4, so a 3-element byte attribute occupies 4.
     *
     * <p>Both the GL/Metal and D3D/Vulkan tables agree on every type vanilla
     * actually uses, so this does not need the live renderer type; the two tables
     * differ only for {@code Int16x3}/{@code Halfx3} (6 vs 8), which vanilla never
     * declares at count 3.
     */
    private static int bgfxAttribSize(int type, int count) {
        int idx = Math.max(0, Math.min(3, count - 1));
        return switch (type) {
            case BgfxNative.ATTRIB_TYPE_INT8, BgfxNative.ATTRIB_TYPE_UINT8 ->
                    new int[]{1, 2, 4, 4}[idx];
            case BgfxNative.ATTRIB_TYPE_UINT10 ->
                    4;
            case BgfxNative.ATTRIB_TYPE_INT16, BgfxNative.ATTRIB_TYPE_UINT16,
                 BgfxNative.ATTRIB_TYPE_HALF ->
                    new int[]{2, 4, 6, 8}[idx];
            case BgfxNative.ATTRIB_TYPE_FLOAT, BgfxNative.ATTRIB_TYPE_INT32,
                 BgfxNative.ATTRIB_TYPE_UINT32 ->
                    new int[]{4, 8, 12, 16}[idx];
            default -> 0;
        };
    }

    /**
     * Maps {@code (usage, index)} onto bgfx's {@code Attrib} enum.
     *
     * <p>{@code COLOR0..3} and {@code TEXCOORD0..} are contiguous in bgfx, so the
     * index adds directly. {@code GENERIC} is vanilla's escape hatch for ad-hoc
     * per-vertex data and has no bgfx semantic; such a pipeline cannot be drawn
     * through this path and is reported rather than silently mis-bound.
     */
    private static int attribFor(VertexFormatElement e) {
        return switch (e.usage()) {
            case POSITION -> BgfxNative.ATTRIB_POSITION;
            case NORMAL -> BgfxNative.ATTRIB_NORMAL;
            // Tangent/bitangent are separate usages in newer versions; vanilla
            // 1.21.11 has no such element, so nothing to map.
            case COLOR -> switch (e.index()) {
                case 0 -> BgfxNative.ATTRIB_COLOR0;
                case 1 -> BgfxNative.ATTRIB_COLOR0 + 1;
                case 2 -> BgfxNative.ATTRIB_COLOR0 + 2;
                case 3 -> BgfxNative.ATTRIB_COLOR0 + 3;
                default -> -1;
            };
            case UV -> e.index() <= 13
                    ? BgfxNative.ATTRIB_TEXCOORD0 + e.index()
                    : -1;
            case GENERIC -> -1;
        };
    }

    private static int bgfxType(VertexFormatElement.Type type) {
        return switch (type) {
            case FLOAT -> BgfxNative.ATTRIB_TYPE_FLOAT;
            case UBYTE -> BgfxNative.ATTRIB_TYPE_UINT8;
            case BYTE -> BgfxNative.ATTRIB_TYPE_INT8;
            case USHORT -> BgfxNative.ATTRIB_TYPE_UINT16;
            case SHORT -> BgfxNative.ATTRIB_TYPE_INT16;
            case UINT -> BgfxNative.ATTRIB_TYPE_UINT32;
            case INT -> BgfxNative.ATTRIB_TYPE_INT32;
        };
    }

    /**
     * The name bgfx will match the shader member against. Kept in step with
     * {@code ShaderCompiler.ATTRIBUTE_NAMES}, which performs the other half of
     * this rename on the MSL side.
     */
    private static String nameFor(int attrib) {
        if (attrib == BgfxNative.ATTRIB_POSITION) return "a_position";
        if (attrib == BgfxNative.ATTRIB_NORMAL) return "a_normal";
        if (attrib >= BgfxNative.ATTRIB_COLOR0 && attrib <= BgfxNative.ATTRIB_COLOR0 + 3) {
            return "a_color" + (attrib - BgfxNative.ATTRIB_COLOR0);
        }
        if (attrib >= BgfxNative.ATTRIB_TEXCOORD0) {
            return "a_texcoord" + (attrib - BgfxNative.ATTRIB_TEXCOORD0);
        }
        return "a_unknown" + attrib;
    }

    private static int[] toIntArray(List<Integer> in) {
        int[] out = new int[in.size()];
        for (int i = 0; i < out.length; i++) out[i] = in.get(i);
        return out;
    }

    private static boolean[] toBoolArray(List<Boolean> in) {
        boolean[] out = new boolean[in.size()];
        for (int i = 0; i < out.length; i++) out[i] = in.get(i);
        return out;
    }
}
