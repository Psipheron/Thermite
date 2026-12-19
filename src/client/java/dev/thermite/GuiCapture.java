package dev.thermite;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.MeshData;

import dev.thermite.sdl.SdlGpuVertexFormat;

import net.minecraft.client.gui.render.TextureSetup;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Keeps the GUI meshes the game recorded this frame, so the SDL window can draw
 * them itself.
 *
 * <p>The HUD does not go through {@code RenderType.draw} (claim 20). It goes through
 * {@code GuiRenderer}: render state is turned into meshes, and each mesh is built from
 * a {@code BufferBuilder} and filed as a {@code Draw} with its own pipeline, textures,
 * scissor and index buffer. Two hooks meet at that point:
 * {@link dev.thermite.mixin.GuiRendererMixin} arms this class at the head of
 * {@code recordMesh}, where the pipeline, texture setup and scissor are all in hand,
 * and {@link dev.thermite.mixin.BufferBuilderMixin} copies the mesh at the return of
 * {@code BufferBuilder.build()}, which {@code recordMesh} calls immediately. The
 * geometry is therefore read from the builder the game is about to consume — not
 * reconstructed afterwards from a GPU buffer that cannot be read back cheaply.
 *
 * <p>The texture is the {@code TextureSetup}'s {@code Sampler0} view's texture. It is
 * identified by identity because that is what the draw uses: the item atlas is
 * re-rendered when the GUI scale changes, so its identifier would not be enough.
 *
 * <p>Armed only inside {@code recordMesh}, so a build anywhere else — a section mesh, an
 * entity, the weather — is not mistaken for part of the HUD.
 */
public final class GuiCapture {

    /** Same switch as the renderer this feeds. */
    static final String ENABLE_PROPERTY = WholeViewWindow.ENABLE_PROPERTY;

    /** The whole HUD is a few hundred vertices; anything this large is not GUI. */
    private static final int MAX_BYTES = 4 * 1024 * 1024;

    /**
     * A bound on the frame being recorded, for the case where no boundary arrives: if
     * {@code GuiRenderer.render} stopped returning normally the list would otherwise grow
     * for as long as the game keeps recording. The entity queue grew unbounded in exactly
     * that situation and took the heap with it (see the status doc), so this one is
     * bounded from the start.
     */
    private static final int MAX_CURRENT = 256;

    /**
     * One recorded mesh.
     *
     * @param pipeline   the game's own pipeline: shaders, vertex format, blend state
     * @param texture    the {@code Sampler0} texture, or {@code null} when the mesh has
     *                   none
     * @param vertices   packed vertices in the pipeline's own format
     * @param indexCount indices in the mesh; the game always indexes GUI quads
     * @param indices    the mesh's indices, or {@code null} if it had none
     * @param indices32  whether {@code indices} are 32-bit rather than 16-bit
     * @param layout     the vertex layout the format describes
     * @param mode       the primitive mode the mesh was built in ({@code QUADS})
     * @param nanos      when it was captured, so a stale mesh can be dropped
     */
    public record Batch(RenderPipeline pipeline, GpuTexture texture, byte[] vertices,
                        int vertexCount, byte[] indices, boolean indices32, int indexCount,
                        SdlGpuVertexFormat.Layout layout, String mode, long nanos) {}

    /** Meshes recorded since the last frame boundary, i.e. this GUI frame's. */
    private static final List<Batch> CURRENT = Collections.synchronizedList(new ArrayList<>());

    /**
     * The last complete GUI frame. A GUI frame is recorded inside
     * {@code GuiRenderer.render}, so the boundary at the end of that method is what
     * separates one frame's meshes from the next — not our own frame rate. The first
     * version took everything recorded since the previous present, and because the game
     * records GUI frames faster than this renderer presents them, the first presented
     * frame drew the HUD twenty times over itself.
     */
    private static volatile List<Batch> COMPLETE = List.of();

    /** GUI frames completed since the last {@link #take()}, i.e. HUD frames coalesced. */
    private static volatile int coalesced;

    /** The mesh being built, or null when no GUI mesh is being recorded. */
    private static final ThreadLocal<Armed> ARMED = new ThreadLocal<>();

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger("thermite");

    /** How many GUI frames have been completed since the caller last took one. */
    private static volatile int pendingFrames;

    private GuiCapture() {}

    static boolean enabled() {
        return Boolean.parseBoolean(System.getProperty(ENABLE_PROPERTY, "false"));
    }

    /** The state {@code recordMesh} had in hand when it started building its mesh. */
    private record Armed(RenderPipeline pipeline, GpuTexture texture, long nanos) {}

    /**
     * Called from the mixin at the head of {@code GuiRenderer.recordMesh}: remembers
     * what the mesh about to be built will be drawn with.
     */
    public static void arm(RenderPipeline pipeline, TextureSetup textures) {
        if (!enabled() || pipeline == null) {
            return;
        }
        try {
            GpuTextureView view = textures == null ? null : textures.texure0();
            ARMED.set(new Armed(pipeline, view == null ? null : view.texture(),
                    System.nanoTime()));
        } catch (Throwable ignored) {
            // The capture must never break the frame it is observing.
        }
    }

    /**
     * Called from the mixin at the return of {@code BufferBuilder.build()}: copies the
     * mesh if a GUI mesh was being recorded. Consumes nothing — the game's own
     * {@code recordMesh} keeps the {@link MeshData} and uploads it as usual.
     */
    public static void built(MeshData mesh) {
        Armed armed = ARMED.get();
        if (armed == null) {
            return;
        }
        ARMED.remove();
        if (mesh == null) {
            return;
        }
        try {
            ByteBuffer buffer = mesh.vertexBuffer();
            if (buffer == null || buffer.remaining() <= 0 || buffer.remaining() > MAX_BYTES) {
                return;
            }
            byte[] vertices = new byte[buffer.remaining()];
            buffer.duplicate().get(vertices);

            byte[] indices = null;
            boolean indices32 = false;
            ByteBuffer indexBuffer = mesh.indexBuffer();
            if (indexBuffer != null && indexBuffer.remaining() > 0) {
                indices = new byte[indexBuffer.remaining()];
                indexBuffer.duplicate().get(indices);
                indices32 = String.valueOf(mesh.drawState().indexType()).contains("INT");
            }
            var format = mesh.drawState().format();
            if (CURRENT.size() >= MAX_CURRENT) {
                CURRENT.clear();
            }
            CURRENT.add(new Batch(armed.pipeline(), armed.texture(), vertices,
                    mesh.drawState().vertexCount(), indices, indices32,
                    mesh.drawState().indexCount(),
                    MinecraftVertexFormats.layout(format),
                    String.valueOf(mesh.drawState().mode()), armed.nanos()));
        } catch (Throwable t) {
            if (REPORTED.add(String.valueOf(t))) {
                LOG.warn("Thermite: GUI mesh capture failed — {}", String.valueOf(t));
            }
        }
    }

    private static final java.util.Set<String> REPORTED =
            Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    /**
     * Called from the mixin at the return of {@code GuiRenderer.render}: the GUI frame
     * that just finished becomes the one this renderer draws.
     */
    public static void frameBoundary() {
        if (!enabled()) {
            return;
        }
        synchronized (CURRENT) {
            if (!CURRENT.isEmpty()) {
                COMPLETE = List.copyOf(CURRENT);
                CURRENT.clear();
                pendingFrames++;
            }
        }
    }

    /**
     * The last complete GUI frame. Drawn again if the game has not recorded a newer one
     * — a paused game keeps its HUD rather than losing it — and {@link #coalesced()} is
     * how many GUI frames this one stands for.
     */
    static List<Batch> take() {
        List<Batch> batches = COMPLETE;
        coalesced = Math.max(1, pendingFrames);
        pendingFrames = 0;
        return batches;
    }

    /** GUI frames the last {@link #take()} skipped over, because the game outpaced us. */
    static int coalesced() {
        return coalesced;
    }
}
