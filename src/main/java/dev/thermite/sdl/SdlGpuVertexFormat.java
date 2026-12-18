package dev.thermite.sdl;

import java.util.ArrayList;
import java.util.List;

/**
 * A packed vertex layout, and its translation into SDL_GPU's vertex input state.
 *
 * <p>Minecraft's vertex data is packed: a {@code POSITION_COLOR_TEX} vertex is 24
 * bytes, not the 32 an unpacked position/uv/colour would take, because colours
 * are four {@code UBYTE}s and the UV is two floats. SDL_GPU wants that layout
 * spelled out element by element, <em>and</em> it wants each element bound to the
 * location the shader declares — two different things that happen to line up in
 * vanilla's shaders but are not the same fact. This class keeps them separate:
 * a {@link Layout} comes from the vertex data, and {@link Layout#toVertexInput}
 * takes the shader's attribute names and resolves locations from them.
 *
 * <p>Element types are the ones Minecraft's formats actually use. The SDL format
 * constants are sequential in {@code SDL_GPU_VERTEXELEMENTFORMAT_*} (INT 1..4,
 * UINT 5..8, FLOAT 9..12, BYTE 13.., …), which is why the numbers below are
 * arithmetic rather than a table.
 *
 * <p><b>What does not map:</b> Minecraft's {@code NORMAL} is three
 * {@code BYTE}s, and SDL_GPU has no 3-component byte format (only 2 and 4). Block
 * and entity formats therefore cannot be expressed verbatim; the normal either
 * has to be widened to four bytes or dropped and reconstructed. Nothing here does
 * that yet.
 */
public final class SdlGpuVertexFormat {

    /** The element types Minecraft's vertex formats use, with their SDL mapping. */
    public enum ElementType {
        /** {@code SDL_GPU_VERTEXELEMENTFORMAT_FLOAT..FLOAT4}, 1 to 4 components. */
        FLOAT(SdlNative.SDL_GPU_VERTEXELEMENTFORMAT_FLOAT, 4),
        /** {@code INT..INT4}. */
        INT(1, 4),
        /** {@code UINT..UINT4}. */
        UINT(5, 4),
        /** {@code BYTE2_NORM}/{@code BYTE4_NORM}; SDL has no 1- or 3-component byte form. */
        BYTE_NORM(SdlNative.SDL_GPU_VERTEXELEMENTFORMAT_BYTE2_NORM, 1),
        /** {@code UBYTE2_NORM}/{@code UBYTE4_NORM}; what Minecraft's 0..255 colours need. */
        UBYTE_NORM(SdlNative.SDL_GPU_VERTEXELEMENTFORMAT_UBYTE4_NORM - 1, 1),
        /** {@code SHORT2}/{@code SHORT4}. */
        SHORT(21, 2),
        /** {@code USHORT2}/{@code USHORT4}. */
        USHORT(23, 2),
        /** {@code SHORT2_NORM}/{@code SHORT4_NORM}; Minecraft's UV1/UV2 light coordinates. */
        SHORT_NORM(SdlNative.SDL_GPU_VERTEXELEMENTFORMAT_SHORT2_NORM, 2),
        /** {@code USHORT2_NORM}/{@code USHORT4_NORM}. */
        USHORT_NORM(SdlNative.SDL_GPU_VERTEXELEMENTFORMAT_USHORT2_NORM, 2);

        private final int firstFormatTwoComponents;
        private final int bytesPerComponent;

        ElementType(int firstFormatTwoComponents, int bytesPerComponent) {
            this.firstFormatTwoComponents = firstFormatTwoComponents;
            this.bytesPerComponent = bytesPerComponent;
        }

        /**
         * The {@code SDL_GPU_VERTEXELEMENTFORMAT_*} for this type at this width.
         *
         * @throws IllegalArgumentException if SDL has no such format
         */
        public int sdFormat(int components) {
            int format;
            switch (this) {
                case FLOAT, INT, UINT -> {
                    // These families also have 1-component forms, at the base value.
                    if (components < 1 || components > 4) {
                        throw new IllegalArgumentException(
                                this + " needs 1 to 4 components, not " + components);
                    }
                    format = firstFormatTwoComponents + components - 1;
                }
                default -> {
                    if (components != 2 && components != 4) {
                        throw new IllegalArgumentException(this + " needs 2 or 4 components, not "
                                + components + " (SDL has no " + components + "-component form)");
                    }
                    format = firstFormatTwoComponents + (components == 4 ? 1 : 0);
                }
            }
            return format;
        }

        public int bytesPerComponent() {
            return bytesPerComponent;
        }
    }

    /**
     * One attribute of a packed vertex.
     *
     * @param attribute shader attribute name, e.g. {@code "UV0"}
     * @param type      component type and normalisation
     * @param count     components
     */
    public record Element(String attribute, ElementType type, int count) {

        /** Bytes this element occupies in the buffer. */
        public int bytes() {
            return type.bytesPerComponent() * count;
        }
    }

    /**
     * A packed vertex layout: elements in buffer order, offsets packed without
     * alignment.
     */
    public record Layout(int pitch, List<Element> elements, List<Integer> offsets) {

        public Layout {
            elements = List.copyOf(elements);
            offsets = List.copyOf(offsets);
            if (elements.size() != offsets.size()) {
                throw new IllegalArgumentException("elements and offsets disagree");
            }
        }

        /**
         * Packs the given elements back to back.
         *
         * @throws IllegalArgumentException if an attribute name repeats, or if an
         *                                  element type has no matching SDL format
         */
        public static Layout of(Element... elements) {
            List<Element> list = new ArrayList<>();
            List<Integer> offsets = new ArrayList<>();
            int offset = 0;
            for (Element element : elements) {
                if (list.stream().anyMatch(e -> e.attribute().equals(element.attribute()))) {
                    throw new IllegalArgumentException(
                            "duplicate attribute " + element.attribute());
                }
                element.type().sdFormat(element.count());
                list.add(element);
                offsets.add(offset);
                offset += element.bytes();
            }
            return new Layout(offset, list, offsets);
        }

        /**
         * The same layout with trailing padding, which Minecraft's formats use to
         * keep vertices aligned (its block format ends with one pad byte).
         */
        public Layout withPadding(int bytes) {
            if (bytes < 0) {
                throw new IllegalArgumentException("padding cannot be negative");
            }
            return new Layout(pitch + bytes, elements, offsets);
        }

        /**
         * Builds the pipeline's vertex input state, resolving each element to the
         * location of the shader attribute with the same name.
         *
         * <p>Resolving by name rather than by position is deliberate: the shader's
         * declaration order decides locations (see
         * {@link dev.thermite.glsl.GlslPrep}), and the buffer's element order is a
         * separate decision. Vanilla's formats happen to agree, which is exactly
         * why a positional assumption would pass today and break later.
         *
         * @param shaderAttributes attribute names, index = location
         * @throws IllegalStateException if the shader declares no attribute with one
         *                               of these names
         */
        public SdlGpuGraphicsPipeline.VertexInputDescription toVertexInput(
                List<String> shaderAttributes) {
            SdlGpuGraphicsPipeline.VertexAttribute[] attributes =
                    new SdlGpuGraphicsPipeline.VertexAttribute[elements.size()];
            for (int i = 0; i < elements.size(); i++) {
                Element element = elements.get(i);
                int location = shaderAttributes.indexOf(element.attribute());
                if (location < 0) {
                    throw new IllegalStateException("vertex element " + element.attribute()
                            + " has no matching shader attribute; the shader declares "
                            + shaderAttributes);
                }
                attributes[i] = new SdlGpuGraphicsPipeline.VertexAttribute(
                        location, 0, element.type().sdFormat(element.count()), offsets.get(i));
            }
            return new SdlGpuGraphicsPipeline.VertexInputDescription(
                    new SdlGpuGraphicsPipeline.VertexBufferDescription[] {
                            new SdlGpuGraphicsPipeline.VertexBufferDescription(
                                    0, pitch, SdlNative.SDL_GPU_VERTEXINPUTRATE_VERTEX, 0)},
                    attributes);
        }

        /** Human-readable summary for log lines. */
        public String describe() {
            StringBuilder out = new StringBuilder("pitch ").append(pitch).append(": ");
            for (int i = 0; i < elements.size(); i++) {
                if (i > 0) {
                    out.append(", ");
                }
                Element e = elements.get(i);
                out.append(e.attribute()).append('@').append(offsets.get(i)).append('=');
                switch (e.type()) {
                    case FLOAT -> out.append("float");
                    case INT -> out.append("int");
                    case UINT -> out.append("uint");
                    case BYTE_NORM -> out.append("byte");
                    case UBYTE_NORM -> out.append("ubyte");
                    case SHORT -> out.append("short");
                    case USHORT -> out.append("ushort");
                    case SHORT_NORM -> out.append("shortN");
                    case USHORT_NORM -> out.append("ushortN");
                }
                out.append(e.count());
            }
            return out.toString();
        }
    }

    private SdlGpuVertexFormat() {}
}
