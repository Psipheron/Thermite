package dev.thermite.sdl;

import java.lang.foreign.MemorySegment;

import java.util.List;

/**
 * The shader pipeline: GLSL in, an {@link SdlGpuShader} the device accepts out.
 *
 * <p>Two stages, two libraries, in this order:
 *
 * <ol>
 *   <li>{@link SdlShaderc} compiles GLSL to SPIR-V (OpenGL 4.5 semantics,
 *       SPIR-V 1.0, auto-bound uniforms and attribute locations).</li>
 *   <li>{@link SdlShaderCross} reflects that SPIR-V and cross-compiles it to
 *       the device's shader language, returning an {@code SDL_GPUShader*}.</li>
 * </ol>
 *
 * <p>That split is not an implementation detail to hide: the first stage is
 * portable and backend-agnostic, the second is the one that knows about Metal
 * versus Vulkan versus D3D12. Everything a renderer does per shader — a
 * vanilla terrain program, an Iris pack's composite pass — goes through the
 * same two calls.
 *
 * <p><b>Why GLSL first, given the cube already has MSL.</b> The cube's
 * hand-written MSL proves the SDL_GPU boundary; it is not a shader pipeline.
 * Minecraft's shaders are GLSL, so the pipeline has to turn GLSL into whatever
 * the backend wants, and the only honest test of it is to take a GLSL shader,
 * run it through both libraries, and render pixels with the result. That is
 * what {@code SdlGpuGlslPipelineTest} does.
 *
 * <p><b>Threading.</b> Holds one shaderc compiler, which is not thread-safe.
 * One instance per thread; shaderc compilation is not the bottleneck at
 * startup, but it is not something to share either.
 */
public final class SdlGpuShaderCompiler implements AutoCloseable {

    /** Vertex stage. Numerically equal for shaderc and shadercross; asserted below. */
    public static final int STAGE_VERTEX = SdlShaderc.SHADERC_VERTEX_SHADER;
    /** Fragment stage. */
    public static final int STAGE_FRAGMENT = SdlShaderc.SHADERC_FRAGMENT_SHADER;

    static {
        // A single stage constant is only correct while the two libraries agree
        // on the numbering. If that ever changes, fail here rather than in a
        // shader compile with a confusing message.
        if (SdlShaderc.SHADERC_VERTEX_SHADER != SdlShaderCross.SHADERCROSS_SHADERSTAGE_VERTEX
                || SdlShaderc.SHADERC_FRAGMENT_SHADER
                != SdlShaderCross.SHADERCROSS_SHADERSTAGE_FRAGMENT) {
            throw new ExceptionInInitializerError(
                    "shaderc and shadercross disagree on shader stage numbering");
        }
    }

    /** A compiled-but-not-yet-created shader: SPIR-V plus what it declares. */
    /**
     * @param uniformBlocks surviving uniform block names, index = the slot to push
     * @param samplers      surviving sampler names, index = the slot to bind
     */
    public record Compiled(String label, int stage, byte[] spirv,
                           SdlShaderCross.Reflection reflection,
                           List<String> uniformBlocks, List<String> samplers) {

        /** Size of the SPIR-V module in bytes, for log lines. */
        public int spirvBytes() {
            return spirv.length;
        }
    }

    private final SdlShaderc.Compiler shaderc;
    private boolean closed;

    private SdlGpuShaderCompiler(SdlShaderc.Compiler shaderc) {
        this.shaderc = shaderc;
    }

    /**
     * Creates a compiler with the pipeline's compile settings.
     *
     * @throws IllegalStateException if shaderc or SDL_shadercross is missing;
     *         {@link NativeLibraries#shaderPipelineProblem()} names which
     */
    public static SdlGpuShaderCompiler create() throws Throwable {
        String problem = NativeLibraries.shaderPipelineProblem();
        if (problem != null) {
            throw new IllegalStateException("shader pipeline unavailable: " + problem);
        }
        return new SdlGpuShaderCompiler(SdlShaderc.createCompiler());
    }

    /**
     * Compiles GLSL to SPIR-V and reflects the result, without creating a
     * device shader. Useful to inspect what a shader declares, and to fail on
     * a reflection mismatch before touching the device.
     *
     * @param label      name for diagnostics; also what shaderc prefixed its
     *                   errors with, so use something recognisable
     * @param glsl       GLSL source text
     * @param stage      {@link #STAGE_VERTEX} or {@link #STAGE_FRAGMENT}
     * @param entryPoint GLSL entry point name, conventionally {@code "main"}
     */
    public Compiled compileGlsl(String label, String glsl, int stage, String entryPoint)
            throws Throwable {
        return compileGlsl(label, glsl, stage, entryPoint, java.util.Map.of());
    }

    /**
     * Compiles GLSL with preprocessor defines — vanilla compiles the same source
     * into different programs this way ({@code PORTAL_LAYERS} is 15 for the end
     * portal and 16 for the end gateway).
     *
     * @param defines macro name to value; null for a bare {@code #define NAME}
     */
    public Compiled compileGlsl(String label, String glsl, int stage, String entryPoint,
                                java.util.Map<String, String> defines) throws Throwable {
        if (closed) {
            throw new IllegalStateException("compiler is closed");
        }
        byte[] spirv = shaderc.compileToSpirv(label, glsl, stage, entryPoint, defines);
        // Renumber bindings so the ones that survive are 0..n-1. SDL_shadercross
        // maps bindings straight to Metal buffer/texture indices but counts only the
        // survivors, so a dropped block in the middle leaves a hole the Metal side
        // cannot bind. See SpirvBindings.
        SpirvBindings.Result compacted = SpirvBindings.compact(spirv);
        SdlShaderCross.Reflection reflection = SdlShaderCross.reflect(compacted.spirv());
        return new Compiled(label, stage, compacted.spirv(), reflection,
                compacted.uniformBlocks(), compacted.samplers());
    }

    /**
     * Creates the device shader for a compiled program. The returned
     * {@link SdlGpuShader} owns the {@code SDL_GPUShader*} and releases it on
     * close; it must outlive any pipeline built from it.
     */
    public SdlGpuShader createShader(SdlGpuDevice device, Compiled compiled) throws Throwable {
        var handle = SdlShaderCross.compileGraphicsShader(device, compiled.spirv(),
                "main", compiled.stage(), compiled.reflection());
        // props = 0: SDL_shadercross took its own copy of what it needed, and
        // SdlGpuShader only destroys a non-zero properties ID.
        return new SdlGpuShader(device, handle, 0);
    }

    /**
     * Creates the device shader, declaring {@code uniformBufferCount} uniform-buffer
     * slots. See
     * {@link SdlShaderCross#compileGraphicsShader(SdlGpuDevice, byte[], String, int, SdlShaderCross.Reflection, int)}
     * for why the shader's *declared* block count is the right value rather than the
     * number of buffers it reads.
     */
    public SdlGpuShader createShader(SdlGpuDevice device, Compiled compiled,
                                     int uniformBufferCount) throws Throwable {
        if (closed) {
            throw new IllegalStateException("compiler is closed");
        }
        if (device == null) throw new NullPointerException("device");
        if (compiled == null) throw new NullPointerException("compiled");
        MemorySegment handle = SdlShaderCross.compileGraphicsShader(device, compiled.spirv(),
                "main", compiled.stage(), compiled.reflection(), uniformBufferCount);
        // props = 0: SDL_shadercross took its own copy of what it needed, and
        // SdlGpuShader only destroys a non-zero properties ID.
        return new SdlGpuShader(device, handle, 0);
    }

    /** Convenience: compile and create in one call. */
    public SdlGpuShader compileShader(SdlGpuDevice device, String label, String glsl,
                                      int stage, String entryPoint) throws Throwable {
        return createShader(device, compileGlsl(label, glsl, stage, entryPoint));
    }

    /** Convenience: compile with defines and create in one call. */
    public SdlGpuShader compileShader(SdlGpuDevice device, String label, String glsl,
                                      int stage, String entryPoint,
                                      java.util.Map<String, String> defines) throws Throwable {
        return createShader(device, compileGlsl(label, glsl, stage, entryPoint, defines));
    }

    /**
     * Cross-compiles a compiled shader to MSL source for inspection. Separate
     * from the compile path because it costs a second SPIRV-Cross pass and only
     * exists to answer "what did it generate".
     */
    public static String transpileMsl(Compiled compiled) throws Throwable {
        return SdlShaderCross.transpileMsl(compiled.spirv(), "main", compiled.stage());
    }

    /** Releases the shaderc compiler. Idempotent. */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        shaderc.close();
    }

    /** Names a stage for log lines. */
    public static String stageName(int stage) {
        return stage == STAGE_VERTEX ? "vertex"
                : stage == STAGE_FRAGMENT ? "fragment"
                : "stage(" + stage + ")";
    }

    /** The vertex inputs a compiled vertex shader declares. */
    public static List<SdlShaderCross.InputVar> vertexInputs(Compiled compiled) {
        return compiled.reflection().inputs();
    }
}
