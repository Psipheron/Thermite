package dev.thermite;

import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexFormat;

import dev.thermite.sdl.SdlGpuVertexFormat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reads the geometry Minecraft compiled for a chunk section, once, and checks the
 * vertex-format bridge against it.
 *
 * <p>Everything before this point drew data this repository wrote. This takes a real
 * {@code MeshData} — the bytes the game's section compiler produced — and asks
 * {@link MinecraftVertexFormats} to describe it, which is the only way to know the
 * bridge's element types, offsets and pitch match the game rather than a
 * reconstruction of it.
 *
 * <p>It reports, and does not throw: the mixin runs on a worker thread inside the
 * game's chunk pipeline, where an exception would take the client down.
 */
public final class SectionMeshCapture {

    private static final AtomicBoolean DONE = new AtomicBoolean();

    /**
     * The first solid mesh's data, copied out of the game's buffers so a later test
     * can draw it. Null until a section is compiled.
     */
    public record Captured(byte[] vertices, int vertexCount, int indexCount,
                           String mode, String indexType, SdlGpuVertexFormat.Layout layout,
                           String formatName) {}

    private static volatile Captured captured;

    /** The mesh captured so far, or null. */
    public static Captured captured() {
        return captured;
    }

    private SectionMeshCapture() {}

    /**
     * Called once per compiled mesh; the first SOLID one is the sample. Vanilla
     * builds sections in {@code QUADS} mode and leaves {@code MeshData.indexBuffer}
     * null for the opaque layers — indices are generated at upload time — so the
     * capture reports both cases rather than requiring one.
     */
    public static void inspect(String layer, MeshData mesh) {
        if (mesh == null) {
            return;
        }
        if (!layer.equals("SOLID") || !DONE.compareAndSet(false, true)) {
            return;
        }
        try {
            VertexFormat format = mesh.drawState().format();
            SdlGpuVertexFormat.Layout layout = MinecraftVertexFormats.layout(format);
            System.out.println("[Section] layer=" + layer
                    + " format=" + layout.describe()
                    + " vertexBytes=" + mesh.vertexBuffer().remaining()
                    + " indexBytes=" + (mesh.indexBuffer() == null ? "none"
                            : mesh.indexBuffer().remaining())
                    + " vertices=" + mesh.drawState().vertexCount()
                    + " indices=" + mesh.drawState().indexCount()
                    + " mode=" + mesh.drawState().mode()
                    + " indexType=" + mesh.drawState().indexType()
                    + " pipelineFormat=" + format);
            System.out.println("[Section] vertex size " + format.getVertexSize()
                    + " vs bridge pitch " + layout.pitch()
                    + ", mesh holds " + (mesh.vertexBuffer().remaining()
                            / Math.max(1, format.getVertexSize())) + " vertices");

            if (captured == null) {
                byte[] bytes = new byte[mesh.vertexBuffer().remaining()];
                mesh.vertexBuffer().duplicate().get(bytes);
                captured = new Captured(bytes, mesh.drawState().vertexCount(),
                        mesh.drawState().indexCount(), String.valueOf(mesh.drawState().mode()),
                        String.valueOf(mesh.drawState().indexType()), layout,
                        String.valueOf(format));
            }

            // Decode the first two vertices through the bridge's own offsets, so a
            // wrong offset shows up as an implausible number rather than as silence.
            ByteBuffer vertices = mesh.vertexBuffer().duplicate().order(ByteOrder.LITTLE_ENDIAN);
            for (int v = 0; v < Math.min(2, mesh.vertexBuffer().remaining()
                    / Math.max(1, format.getVertexSize())); v++) {
                StringBuilder out = new StringBuilder("[Section] vertex " + v + ":");
                for (int e = 0; e < layout.elements().size(); e++) {
                    SdlGpuVertexFormat.Element element = layout.elements().get(e);
                    int base = v * layout.pitch() + layout.offsets().get(e);
                    out.append(' ').append(element.attribute()).append('=');
                    switch (element.type()) {
                        case FLOAT -> {
                            for (int c = 0; c < element.count(); c++) {
                                if (c > 0) out.append(',');
                                out.append(String.format("%.3f",
                                        vertices.getFloat(base + c * Float.BYTES)));
                            }
                        }
                        case UBYTE -> {
                            for (int c = 0; c < element.count(); c++) {
                                out.append(c > 0 ? "," : "")
                                        .append(vertices.get(base + c) & 0xFF);
                            }
                        }
                        case BYTE -> {
                            for (int c = 0; c < element.count(); c++) {
                                out.append(c > 0 ? "," : "").append(vertices.get(base + c));
                            }
                        }
                        case SHORT, USHORT -> {
                            for (int c = 0; c < element.count(); c++) {
                                out.append(c > 0 ? "," : "")
                                        .append(vertices.getShort(base + c * Short.BYTES));
                            }
                        }
                        case INT, UINT -> {
                            for (int c = 0; c < element.count(); c++) {
                                out.append(c > 0 ? "," : "")
                                        .append(vertices.getInt(base + c * Integer.BYTES));
                            }
                        }
                    }
                }
                System.out.println(out);
            }
        } catch (Throwable t) {
            System.out.println("[Section] capture failed: " + t);
        }
    }
}
