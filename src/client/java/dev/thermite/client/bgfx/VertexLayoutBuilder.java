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
 * order, so adding in list order reproduces it exactly. Reordering here would
 * silently transpose the vertex data.
 *
 * <h2>Why the names matter too</h2>
 *
 * <p>bgfx pairs the shader's reflected attribute <em>name</em> with this layout's
 * semantic. The prewarm already renamed the MSL members to {@code a_position} /
 * {@code a_color0} / {@code a_texcoord0} so that pairing succeeds; if the
 * semantics here disagree with those names, the attribute is dropped.
 */
public final class VertexLayoutBuilder {

    private static final Logger LOG = LoggerFactory.getLogger("thermite/layout");

    /** Parallel arrays for {@link BgfxNative#createVertexLayout}. */
    public record VbLayout(int[] attribs, int[] counts, int[] types, boolean[] normalized,
                           boolean[] asInt, List<String> names) {}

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

        for (VertexFormatElement e : elements) {
            int attrib = attribFor(e);
            if (attrib < 0) {
                LOG.warn("pipeline {} has attribute {} with no bgfx equivalent; skipping",
                        pipeline.getLocation(), e);
                continue;
            }
            attribs.add(attrib);
            counts.add(e.count());
            types.add(bgfxType(e.type()));

            // Vanilla's own attribute setup splits in two, and the split is not
            // cosmetic. Its GL backend (fxp$a) sends POSITION/GENERIC/UV through
            // glVertexAttribIPointer when the element type is not FLOAT — an
            // *integer* attribute, never normalized — and only NORMAL/COLOR
            // through glVertexAttribPointer with normalized=true.
            //
            // The lightmap coordinate is the case that matters: the text pipeline
            // declares `in ivec2 UV2` fed from SHORT elements, and normalizing it
            // turns the values into 0..1 fractions. bgfx's Metal backend then
            // describes the attribute as MTLVertexFormatShort2Normalized, which
            // Metal refuses to bind to an `int2` shader input
            // ("Vertex attribute a_texcoord2 of type int2 cannot be read using
            // MTLAttributeFormatShort2Normalized") — the pipeline never builds, so
            // every button label silently vanishes.
            boolean integerType = switch (e.type()) {
                case UBYTE, BYTE, USHORT, SHORT, UINT, INT -> true;
                default -> false;
            };
            boolean normalizable = e.usage() == VertexFormatElement.Usage.COLOR
                    || e.usage() == VertexFormatElement.Usage.NORMAL;
            normalized.add(normalizable && integerType);
            asInt.add(integerType && !normalizable);
            names.add(nameFor(attrib));
        }

        if (LOG.isDebugEnabled() || Boolean.getBoolean("thermite.drawDebug")) {
            StringBuilder sb = new StringBuilder("layout ").append(pipeline.getLocation())
                    .append(" stride=").append(format.getVertexSize()).append(" [");
            for (VertexFormatElement e : elements) {
                sb.append(e.usage()).append(e.index()).append(':').append(e.type())
                        .append('x').append(e.count()).append('=').append(e.byteSize()).append(' ');
            }
            sb.append(']');
            LOG.info(sb.toString());
        }

        return new VbLayout(toIntArray(attribs), toIntArray(counts), toIntArray(types),
                toBoolArray(normalized), toBoolArray(asInt), names);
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
