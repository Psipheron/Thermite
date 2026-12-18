package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Draws the {@link SdlGpuCubeScene} cube into whatever swapchain it is handed.
 *
 * <p>Owns the long-lived GPU resources — shaders, pipeline, mesh, checkerboard
 * texture, sampler — and nothing else. It has no opinion about the window, the
 * swapchain, or the loop: {@link #draw} takes a {@link SdlGpuSwapchain.Frame}
 * and records one render pass into it. That split is what lets the same scene
 * run against a standalone GLFW window, an SDL-owned window, or (later) the
 * Minecraft window, with the window layer being the only variable.
 *
 * <p>Construction order matters: shaders, then pipeline, then the resources the
 * pipeline references. {@link #close()} releases in reverse. GPU objects must
 * outlive every frame that references them, so a renderer must not be closed
 * while a frame using it is still in flight — in practice, close the swapchain
 * first.
 */
public final class SdlGpuCubeRenderer implements AutoCloseable {

    private final SdlGpuShader vertexShader;
    private final SdlGpuShader fragmentShader;
    private final SdlGpuGraphicsPipeline pipeline;
    private final SdlGpuMesh mesh;
    private final SdlGpuTexture checkerboard;
    private final SdlGpuSampler sampler;
    private boolean closed;

    private SdlGpuCubeRenderer(SdlGpuShader vertexShader,
                               SdlGpuShader fragmentShader,
                               SdlGpuGraphicsPipeline pipeline,
                               SdlGpuMesh mesh,
                               SdlGpuTexture checkerboard,
                               SdlGpuSampler sampler) {
        this.vertexShader = vertexShader;
        this.fragmentShader = fragmentShader;
        this.pipeline = pipeline;
        this.mesh = mesh;
        this.checkerboard = checkerboard;
        this.sampler = sampler;
    }

    /**
     * Builds every resource the cube needs against {@code colorFormat}, which
     * must match the swapchain's texture format — a mismatch makes Metal
     * reject the pipeline at draw time with no useful error.
     *
     * <p>Shaders are the hand-written MSL from {@link SdlGpuCubeScene}. For the
     * same cube driven by GLSL compiled at runtime, see
     * {@link #createFromShaders(SdlGpuDevice, int, SdlGpuShader, SdlGpuShader)}.
     *
     * <p>Failures at any step release whatever was already created, so a failed
     * call leaks nothing.
     */
    public static SdlGpuCubeRenderer create(SdlGpuDevice device, int colorFormat) throws Throwable {
        SdlGpuShader vs = device.createShader(
                SdlNative.SDL_GPU_SHADERFORMAT_MSL, SdlNative.SDL_GPU_SHADERSTAGE_VERTEX,
                SdlGpuCubeScene.VERTEX_MSL, "vsMain",
                /* numSamplers= */ 0,
                /* numUniformBuffers= */ 1);   // MVP at [[buffer(0)]]
        SdlGpuShader fs;
        try {
            fs = device.createShader(
                    SdlNative.SDL_GPU_SHADERFORMAT_MSL, SdlNative.SDL_GPU_SHADERSTAGE_FRAGMENT,
                    SdlGpuCubeScene.FRAGMENT_MSL, "fsMain",
                    /* numSamplers= */ 1,
                    /* numUniformBuffers= */ 0);   // sampler only, no uniforms
        } catch (Throwable t) {
            vs.close();
            throw t;
        }
        // createFromShaders adopts both shaders and closes them if it fails.
        return createFromShaders(device, colorFormat, vs, fs);
    }

    /**
     * Builds the rest of the cube's resources and adopts {@code vs}/{@code fs},
     * which must already be created for {@code colorFormat} — the shader
     * pipeline's output, for instance. <b>Ownership transfers</b>: the renderer
     * closes both shaders, so the caller must not.
     *
     * <p>Failures at any step release whatever was already created, including
     * the adopted shaders, so a failed call leaks nothing.
     */
    public static SdlGpuCubeRenderer createFromShaders(SdlGpuDevice device, int colorFormat,
                                                       SdlGpuShader vs, SdlGpuShader fs)
            throws Throwable {
        SdlGpuGraphicsPipeline pipe = null;
        SdlGpuMesh m = null;
        SdlGpuTexture tex = null;
        SdlGpuSampler samp = null;

        try {
            pipe = device.createGraphicsPipeline(
                    SdlNative.SDL_GPU_PRIMITIVETYPE_TRIANGLELIST,
                    colorFormat,
                    device.preferredDepthStencilFormat(),
                    SdlGpuCubeScene.vertexInputDescription(),
                    vs, fs);

            m = SdlGpuMesh.create(device,
                    SdlGpuCubeScene.VERTICES, SdlGpuCubeScene.INDICES, "cube");

            int size = SdlGpuCubeScene.CHECKERBOARD_SIZE;
            tex = device.createTexture(
                    SdlNative.SDL_GPU_TEXTURETYPE_2D,
                    SdlNative.SDL_GPU_TEXTUREFORMAT_R8G8B8A8_UNORM,
                    SdlNative.SDL_GPU_TEXTUREUSAGE_SAMPLER,
                    size, size,
                    /* layerCountOrDepth= */ 1,
                    /* numLevels=          */ 1,
                    SdlNative.SDL_GPU_SAMPLECOUNT_1);
            SdlGpuUpload.rgba8Texture(device, tex,
                    SdlGpuCubeScene.checkerboardRgba(), size, size, "checkerboard");

            // NEAREST filtering, CLAMP_TO_EDGE addressing: crisp texels, no wrap.
            samp = device.createSampler(
                    SdlNative.SDL_GPU_FILTER_NEAREST, SdlNative.SDL_GPU_FILTER_NEAREST,
                    SdlNative.SDL_GPU_SAMPLERMIPMAPMODE_NEAREST,
                    SdlNative.SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                    SdlNative.SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                    SdlNative.SDL_GPU_SAMPLERADDRESSMODE_CLAMP_TO_EDGE,
                    /* enableAnisotropy= */ false,
                    /* enableCompare=    */ false);
        } catch (Throwable t) {
            closeQuietly(samp);
            closeQuietly(tex);
            closeQuietly(m);
            closeQuietly(pipe);
            closeQuietly(fs);
            closeQuietly(vs);
            throw t;
        }
        return new SdlGpuCubeRenderer(vs, fs, pipe, m, tex, samp);
    }

    /** The number of triangles this renderer draws. Diagnostic only. */
    public int triangleCount() {
        return mesh.triangleCount();
    }

    /**
     * Records one frame: clear to the scene's sky blue, bind the pipeline and
     * full-size viewport, bind the checkerboard sampler, push the MVP for
     * {@code phase}, and draw the cube.
     *
     * <p>Does not submit — the caller owns the frame's lifetime, so it can add
     * its own passes or logging before the frame closes.
     *
     * @param frame a presentable frame (check {@code frame.presentable()})
     * @param phase rotation phase in {@code [0,1)}; one full turn per unit
     */
    public void draw(SdlGpuSwapchain.Frame frame, double phase) throws Throwable {
        if (closed) {
            throw new IllegalStateException("renderer is closed");
        }
        SdlGpuRenderPass pass = frame.beginRenderPass(
                SdlGpuCubeScene.CLEAR_R, SdlGpuCubeScene.CLEAR_G,
                SdlGpuCubeScene.CLEAR_B, SdlGpuCubeScene.CLEAR_A);
        boolean ended = false;
        try {
            drawIntoPass(pass, frame.width(), frame.height(), phase);
            pass.end();
            ended = true;
        } finally {
            if (!ended) {
                try {
                    pass.end();
                } catch (Throwable endErr) {
                    System.err.println("[SdlGpuCubeRenderer] pass.end on error path failed: " + endErr);
                }
            }
        }
    }

    /**
     * Draws the cube into an already-open render pass, for callers that manage
     * their own colour target — an offscreen texture, a secondary viewport, or
     * a test harness that reads the pixels back afterwards.
     *
     * <p>The pass must already have been begun with a colour target of the
     * format this renderer was created for. This method pushes the MVP, binds
     * the pipeline and sampler, and draws; it does <b>not</b> begin or end the
     * pass, so the caller retains control of the load/store ops.
     *
     * @param pass   an open render pass targeting a texture of this renderer's format
     * @param width  the target's width in pixels, for the viewport and aspect
     * @param height the target's height in pixels
     * @param phase  rotation phase in {@code [0,1)}
     */
    public void drawIntoPass(SdlGpuRenderPass pass, int width, int height, double phase)
            throws Throwable {
        if (closed) {
            throw new IllegalStateException("renderer is closed");
        }
        pushMvp(pass.commandBuffer(), width, height, phase);
        pass.bindGraphicsPipeline(pipeline.handle());
        pass.setViewport(0f, 0f, (float) width, (float) height, 0f, 1f);
        pass.bindFragmentSamplers(0,
                new SdlGpuRenderPass.TextureSamplerBinding(checkerboard, sampler));
        mesh.bind(pass);
        mesh.draw(pass);
    }

    /**
     * Pushes the MVP for {@code phase} to the vertex stage's uniform slot 0.
     * The uniform is consumed at submit time, so pushing before the pass
     * (as here) or inside it are both valid.
     */
    private static void pushMvp(SdlGpuCommandBuffer cmdbuf, int width, int height,
                                double phase) throws Throwable {
        float aspect = (float) width / (float) height;
        float[] mvp = SdlGpuCubeScene.mvp(aspect, phase);
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment dst = arena.allocate(16L * Float.BYTES);
            MemorySegment.copy(mvp, 0, dst, ValueLayout.JAVA_FLOAT, 0, 16);
            cmdbuf.pushVertexUniformData(0, dst, 16 * Float.BYTES);
        }
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (Exception e) {
            System.err.println("[SdlGpuCubeRenderer] cleanup failed: " + e);
        }
    }

    /** Releases in reverse creation order, so no dependency outlives its user. */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        closeQuietly(sampler);
        closeQuietly(checkerboard);
        closeQuietly(mesh);
        closeQuietly(pipeline);
        closeQuietly(fragmentShader);
        closeQuietly(vertexShader);
    }
}
