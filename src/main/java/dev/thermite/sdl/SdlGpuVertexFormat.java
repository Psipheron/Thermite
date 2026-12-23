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

    /**
     * How a component is stored in the buffer. Normalisation is <em>not</em> a
     * property of this: the same {@code SHORT} pair is normalised when the shader
     * declares {@code vec2} and left alone when it declares {@code ivec2}, and the
     * difference decides what the shader sees. That is decided in
     * {@link Layout#toVertexInput}, from the shader's reflection.
     */
    public enum BufferType {
        FLOAT(4),
        INT(4),
        UINT(4),
        BYTE(1),
        UBYTE(1),
        SHORT(2),
        USHORT(2);

        private final int bytesPerComponent;

        BufferType(int bytesPerComponent) {
            this.bytesPerComponent = bytesPerComponent;
        }

        public int bytesPerComponent() {
            return bytesPerComponent;
        }

        /**
         * The {@code SDL_GPU_VERTEXELEMENTFORMAT_*} for this type, this width, and
         * whether the consuming shader input is an integer type.
         *
         * @throws IllegalArgumentException if SDL has no such format
         */
        public int sdFormat(int components, boolean integerInput) {
            int format;
            switch (this) {
                case FLOAT -> {
                    // Floats are never normalised; SDL has 1- to 4-component forms.
                    requireComponents(components, 1, 4);
                    return SdlNative.SDL_GPU_VERTEXELEMENTFORMAT_FLOAT + components - 1;
                }
                case INT -> {
                    requireComponents(components, 1, 4);
                    return 1 + components - 1;
                }
                case UINT -> {
                    requireComponents(components, 1, 4);
                    return 5 + components - 1;
                }
                case BYTE -> format = integerInput
                        ? SdlNative.SDL_GPU_VERTEXELEMENTFORMAT_BYTE2
                        : SdlNative.SDL_GPU_VERTEXELEMENTFORMAT_BYTE2_NORM;
                case UBYTE -> format = integerInput
                        ? SdlNative.SDL_GPU_VERTEXELEMENTFORMAT_UBYTE2
                        : SdlNative.SDL_GPU_VERTEXELEMENTFORMAT_UBYTE2_NORM;
                case SHORT -> format = integerInput
                        ? SdlNative.SDL_GPU_VERTEXELEMENTFORMAT_SHORT2
                        : SdlNative.SDL_GPU_VERTEXELEMENTFORMAT_SHORT2_NORM;
                case USHORT -> format = integerInput
                        ? SdlNative.SDL_GPU_VERTEXELEMENTFORMAT_USHORT2
                        : SdlNative.SDL_GPU_VERTEXELEMENTFORMAT_USHORT2_NORM;
                default -> throw new IllegalStateException("unhandled type " + this);
            }
            // The 2- and 4-component pairs are adjacent; there is no 1- or
            // 3-component form for the byte and short families.
            requireComponents(components, 2, 4);
            if (components == 3) {
                // Minecraft's NORMAL is three bytes. SDL has no 3-component byte format, so the
                // four-component one is bound instead and the shader's vec3 takes its xyz. The
                // extra byte is inside the vertex either way: in the entity formats the normal is
                // the last element with a pad byte after it, and in the lines format the next
                // byte belongs to a float LineWidth, whose lowest byte is 0x00 for every whole
                // value vanilla writes. Dropping the element instead is what made every held
                // item, thrown item and debug line refuse its pipeline — the item and line
                // shaders both declare Normal, and NO_CARDINAL_LIGHTING does not remove it from
                // their reflection.
                return format + 1;
            }
            return format + (components == 4 ? 1 : 0);
        }

        private void requireComponents(int components, int min, int max) {
            if (components < min || components > max) {
                throw new IllegalArgumentException(
                        this + " needs " + min + " to " + max + " components, not " + components);
            }
        }
    }

    /**
     * One attribute of a packed vertex.
     *
     * @param attribute shader attribute name, e.g. {@code "UV0"}
     * @param type      how the components are stored
     * @param count     components
     */
    public record Element(String attribute, BufferType type, int count) {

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
         * <p>Element types are not validated here: whether an element needs an SDL
         * format depends on whether the shader consumes it, and an element the
         * shader drops (Minecraft's 3-byte normal in {@code core/block}) may have
         * no SDL equivalent at all. {@link #toVertexInput} validates the ones it
         * binds.
         *
         * @throws IllegalArgumentException if an attribute name repeats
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
         * Builds the pipeline's vertex input state from the shader's reflection.
         *
         * <p>Each element is matched to the shader input of the same name, which
         * gives its location and — the part that matters — whether the shader reads
         * it as a float or an integer vector. A {@code SHORT} pair feeding
         * {@code ivec2 UV2} must be bound un-normalised; the same bytes feeding
         * {@code vec2} must be normalised.
         *
         * <p>Elements the shader does not consume are skipped: their bytes still
         * occupy the pitch (Minecraft's block format carries a 3-byte normal that
         * {@code core/block} declares but never reads, and SDL has no 3-component
         * byte format at all).
         *
         * @param inputs shader inputs, from {@code SdlShaderCross.reflect}
         * @throws IllegalStateException if an element is unbound and the shader
         *                               input it would feed cannot be found, or if
         *                               the shader consumes an element the layout
         *                               does not supply
         */
        public SdlGpuGraphicsPipeline.VertexInputDescription toVertexInput(
                List<SdlShaderCross.InputVar> inputs) {
            List<SdlGpuGraphicsPipeline.VertexAttribute> attributes = new ArrayList<>();
            for (int i = 0; i < elements.size(); i++) {
                Element element = elements.get(i);
                SdlShaderCross.InputVar input = inputs.stream()
                        .filter(candidate -> candidate.name().equals(element.attribute()))
                        .findFirst()
                        .orElse(null);
                if (input == null) {
                    // Unused by the shader: the bytes stay in the vertex, the
                    // pipeline does not describe them.
                    continue;
                }
                if (input.vectorSize() != element.count()) {
                    throw new IllegalStateException("shader input " + input.name() + " takes "
                            + input.vectorSize() + " components but the vertex element supplies "
                            + element.count());
                }
                // The shader's own type decides normalisation: `vec4 Color` wants
                // a normalised UBYTE4, `ivec2 UV2` wants plain SHORT2.
                boolean integerInput = input.vectorType() != SdlShaderCross.SHADERCROSS_IOVAR_TYPE_FLOAT32;
                attributes.add(new SdlGpuGraphicsPipeline.VertexAttribute(
                        input.location(), 0,
                        element.type().sdFormat(element.count(), integerInput),
                        offsets.get(i)));
            }
            for (SdlShaderCross.InputVar input : inputs) {
                boolean supplied = elements.stream()
                        .anyMatch(e -> e.attribute().equals(input.name()));
                if (!supplied) {
                    throw new IllegalStateException("shader input " + input.name()
                            + " has no vertex element; the layout supplies "
                            + elements.stream().map(Element::attribute).toList());
                }
            }
            return new SdlGpuGraphicsPipeline.VertexInputDescription(
                    new SdlGpuGraphicsPipeline.VertexBufferDescription[] {
                            new SdlGpuGraphicsPipeline.VertexBufferDescription(
                                    0, pitch, SdlNative.SDL_GPU_VERTEXINPUTRATE_VERTEX, 0)},
                    attributes.toArray(new SdlGpuGraphicsPipeline.VertexAttribute[0]));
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
                    case BYTE -> out.append("byte");
                    case UBYTE -> out.append("ubyte");
                    case SHORT -> out.append("short");
                    case USHORT -> out.append("ushort");
                }
                out.append(e.count());
            }
            return out.toString();
        }
    }

    private SdlGpuVertexFormat() {}
}
