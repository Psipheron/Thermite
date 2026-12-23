package dev.thermite;

import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;

import dev.thermite.sdl.SdlGpuVertexFormat;
import dev.thermite.sdl.SdlShaderCross;

import java.util.ArrayList;
import java.util.List;

/**
 * Translates Minecraft's packed vertex formats into the backend's layout
 * description.
 *
 * <p>This is the only place that needs Minecraft's classes: the backend takes a
 * {@link SdlGpuVertexFormat.Layout} and knows nothing about
 * {@code VertexFormatElement}. The translation is small but load-bearing — it is
 * where "position {@code FLOAT}×3" becomes {@code SDL_GPU_VERTEXELEMENTFORMAT_
 * FLOAT3}, and where a format Minecraft can express but SDL cannot (a 3-byte
 * normal) has to be rejected rather than silently misread.
 *
 * <p><b>Normalisation.</b> Minecraft stores colours as four {@code UBYTE}s with the
 * meaning 0..255 → 0..1, and light coordinates as normalised {@code SHORT}s, so the
 * integer element types map to SDL's {@code _NORM} formats. A non-normalised
 * binding would turn a colour of 128 into 1.0 after clamping, which is a difference
 * the textured-program test measures; the same check has not been run against the
 * game's own buffers yet.
 */
final class MinecraftVertexFormats {

    private MinecraftVertexFormats() {}

    /**
     * Describes {@code format}'s vertices.
     *
     * @throws IllegalStateException if an element type has no SDL equivalent, or if
     *                               Minecraft's offsets are not the packed ones
     */
    static SdlGpuVertexFormat.Layout layout(VertexFormat format) {
        return layoutIgnoring(format);
    }

    /**
     * As {@link #layout(VertexFormat)}, omitting the named elements.
     *
     * <p>SDL has no three-component {@code BYTE} format, so a format carrying Minecraft's
     * packed normal cannot be described as it stands — and the line programs need exactly
     * that ({@code Position, Color, Normal}). Dropping the element rather than the batch
     * leaves the shader's {@code Normal} input unbound, which Metal reads as zero: the
     * lines shader uses it only to widen each line along its own normal, so a zero normal
     * draws a one-pixel line instead of a three-pixel one. The offsets and pitch stay the
     * game's own, so nothing has to be repacked.
     */
    static SdlGpuVertexFormat.Layout layoutIgnoring(VertexFormat format, String... skip) {
        List<SdlGpuVertexFormat.Element> elements = new ArrayList<>();
        List<Integer> offsets = new ArrayList<>();
        int expected = 0;
        for (VertexFormatElement element : format.getElements()) {
            int offset = format.getOffset(element);
            if (offset != expected) {
                throw new IllegalStateException("element " + format.getElementName(element)
                        + " sits at " + offset + ", but packed vertices put it at " + expected);
            }
            String name = format.getElementName(element);
            boolean omitted = false;
            for (String skipped : skip) {
                omitted |= skipped.equals(name);
            }
            if (!omitted) {
                elements.add(new SdlGpuVertexFormat.Element(name,
                        type(element.type()), element.count()));
                // The offset belongs to the element it describes. Adding it for a skipped
                // element too is what made the description fail its own sanity check — and
                // because the capture swallowed the exception, every held item, thrown item
                // and debug line was dropped without a word.
                offsets.add(offset);
            }
            expected += element.byteSize();
        }
        if (expected > format.getVertexSize()) {
            throw new IllegalStateException("elements total " + expected
                    + " bytes, more than the vertex size " + format.getVertexSize());
        }
        // Minecraft's formats can end with padding (its block format has one pad
        // byte), so the pitch is the format's own vertex size, not the sum of the
        // elements. The first version added the padding *on top of* that size and
        // reported a 33-byte pitch for a 32-byte vertex, which showed up as garbage
        // in every vertex after the first.
        return new SdlGpuVertexFormat.Layout(format.getVertexSize(), elements, offsets);
    }

    private static SdlGpuVertexFormat.BufferType type(VertexFormatElement.Type type) {
        return switch (type) {
            case FLOAT -> SdlGpuVertexFormat.BufferType.FLOAT;
            case UBYTE -> SdlGpuVertexFormat.BufferType.UBYTE;
            case BYTE -> SdlGpuVertexFormat.BufferType.BYTE;
            case SHORT -> SdlGpuVertexFormat.BufferType.SHORT;
            case USHORT -> SdlGpuVertexFormat.BufferType.USHORT;
            // No vanilla format uses these, and SDL's integer formats are not
            // normalised, so the meaning of Minecraft's values is an open question
            // rather than something to guess.
            case UINT, INT -> throw new IllegalStateException(
                    "Minecraft element type " + type + " has no established SDL mapping");
        };
    }

    /**
     * Checks the translation against the layout vanilla's {@code position_tex_color}
     * pipeline uses: position, UV0 and colour, 24 bytes.
     *
     * <p>Built with {@code VertexFormat.builder()} exactly as the game builds its
     * own, so this exercises the real classes rather than hard-coded numbers. It
     * returns a description rather than throwing: the client must never fail to
     * start because of a diagnostic.
     */
    static String selfCheck() {
        try {
            VertexFormat format = VertexFormat.builder()
                    .add("Position", VertexFormatElement.POSITION)
                    .add("UV0", VertexFormatElement.UV0)
                    .add("Color", VertexFormatElement.COLOR)
                    .build();
            SdlGpuVertexFormat.Layout layout = layout(format);
            // What the shader declares decides normalisation; position_tex_color
            // reads all three as floating-point vectors.
            int[] formats = layout.elements().stream()
                    .mapToInt(e -> e.type().sdFormat(e.count(), false))
                    .toArray();
            // Position FLOAT3 at 0, UV0 FLOAT2 at 12, Color UBYTE4_NORM at 20.
            boolean ok = layout.pitch() == 24
                    && layout.offsets().equals(List.of(0, 12, 20))
                    && java.util.Arrays.equals(formats, new int[] {11, 10, 20});
            return (ok ? "PASSED — " : "FAILED — ") + layout.describe()
                    + "; " + selfCheckSkipped();
        } catch (Throwable t) {
            return "FAILED — " + t;
        }
    }

    /**
     * The same check for a format with an element dropped: the lines' {@code Position,
     * Color, Normal, LineWidth}, whose 3-byte normal has no SDL format.
     *
     * <p>This is the case that was broken. Dropping the element but keeping its offset left
     * the description with more offsets than elements, so {@code Layout} refused it, so
     * {@code EntityCapture.observe} threw, so the batch was dropped — and because the catch in
     * that method was silent, a held item that never appeared looked like a renderer that
     * could not draw one. The retained elements must keep their own offsets: LineWidth stays
     * at 19, not at 16.
     */
    private static String selfCheckSkipped() {
        try {
            VertexFormat format = VertexFormat.builder()
                    .add("Position", VertexFormatElement.POSITION)
                    .add("Color", VertexFormatElement.COLOR)
                    .add("Normal", VertexFormatElement.NORMAL)
                    .add("LineWidth", VertexFormatElement.LINE_WIDTH)
                    .build();
            SdlGpuVertexFormat.Layout layout = layoutIgnoring(format, "Normal");
            boolean ok = layout.pitch() == 23
                    && layout.elements().size() == 3
                    && layout.offsets().equals(List.of(0, 12, 19))
                    && layout.elements().get(2).attribute().equals("LineWidth");
            return (ok ? "skipped PASSED — " : "skipped FAILED — ") + layout.describe();
        } catch (Throwable t) {
            return "skipped FAILED — " + t;
        }
    }
}
