package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Java wrapper around an SDL3 {@code SDL_GPUShader*}.
 *
 * <p>Construction is via {@link SdlGpuDevice#createShader(int, int, String, String)}
 * (no samplers) or {@link SdlGpuDevice#createShader(int, int, String, String, int)}
 * (with sampler count) — both build an {@code SDL_GPUShaderCreateInfo}
 * struct from the supplied MSL/SPIR-V/metallib source and entry point,
 * call {@code SDL_CreateGPUShader}, and wrap the resulting handle.
 *
 * <p>{@link #close()} releases the shader via {@code SDL_ReleaseGPUShader};
 * idempotent. Shaders must outlive the pipelines that reference them
 * (SDL3 holds a pointer to the underlying shader object for the pipeline's
 * lifetime), so the smoke test keeps shader scopes wider than pipeline
 * scopes via try-with-resources ordering.
 *
 * <p>Layout of {@code SDL_GPUShaderCreateInfo}. The C struct
 * ({@code SDL_gpu.h} around line 1070 in SDL3.4.14) is 56 bytes; the
 * Java side writes each field at its known byte offset using
 * {@link ValueLayout} accessors. The full offset table lives in
 * {@link SdlNative#SIZEOF_GPU_SHADER_CREATE_INFO}'s javadoc.
 */
public final class SdlGpuShader implements AutoCloseable {

    private final SdlGpuDevice device;
    private final MemorySegment handle;
    private final int props;
    private boolean closed;

    SdlGpuShader(SdlGpuDevice device, MemorySegment handle, int props) {
        this.device = device;
        this.handle = handle;
        this.props = props;
    }

    public SdlGpuDevice device() {
        return device;
    }

    public MemorySegment handle() {
        return handle;
    }

    /**
     * Releases the shader via {@code SDL_ReleaseGPUShader}. Idempotent.
     * The {@code SDL_PropertiesID} created at construction is freed here
     * too — it was only used to set the SDL_PROP_GPU_SHADER_CREATE_NAME
     * property for SDL3's debug logging.
     */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            SDL_ReleaseGPUShader.invokeExact(device.handle(), handle);
        } catch (Throwable t) {
            System.err.println("[SdlGpuShader] SDL_ReleaseGPUShader threw: " + t);
        }
        try {
            SDL_DestroyProperties.invokeExact(props);
        } catch (Throwable t) {
            System.err.println("[SdlGpuShader] SDL_DestroyProperties threw: " + t);
        }
    }

    // ─── Factory (package-private; only SdlGpuDevice constructs shaders) ──

    /**
     * Builds the {@code SDL_GPUShaderCreateInfo} struct on the Java side
     * and calls {@code SDL_CreateGPUShader}.
     *
     * <p>The source bytes must live in native memory for the duration of
     * the {@code SDL_CreateGPUShader} call (SDL3 reads them but copies
     * into its own storage). We allocate a confined arena and free it
     * before returning.
     *
     * @param device    the parent GPU device
     * @param format    one of {@link SdlNative#SDL_GPU_SHADERFORMAT_MSL},
     *                  {@link SdlNative#SDL_GPU_SHADERFORMAT_SPIRV}, or
     *                  {@link SdlNative#SDL_GPU_SHADERFORMAT_METALLIB}
     * @param stage     {@link SdlNative#SDL_GPU_SHADERSTAGE_VERTEX} or
     *                  {@link SdlNative#SDL_GPU_SHADERSTAGE_FRAGMENT}
     * @param source    shader source as a Java string. For MSL, the raw
     *                  source text; for SPIR-V, the binary word stream;
     *                  for metallib, the binary blob. The whole string is
     *                  passed verbatim as the {@code code} buffer.
     * @param entryPoint the shader's entry-point function name (e.g.
     *                  {@code "vsMain"} for a vertex shader)
     * @param numSamplers the number of samplers this shader declares
     *                  (must match the {@code [[texture(N)]]}/[[sampler(N)]]}
     *                  decorations in the source). Pass {@code 0} for
     *                  shaders that don't sample textures; pass {@code 1}
     *                  for the v9 textured-cube smoke test's fragment
     *                  shader. {@code SDL_GPUShaderCreateInfo.num_samplers}
     *                  is the upper bound the driver uses for argument
     *                  buffer sizing; under-declaring causes
     *                  {@code SDL_BindGPUFragmentSamplers} to fail at
     *                  slot indices ≥ numSamplers, over-declaring wastes
     *                  a small amount of memory.
     */
    static SdlGpuShader create(SdlGpuDevice device,
                               int format, int stage,
                               String source, String entryPoint,
                               int numSamplers) throws Throwable {
        return create(device, format, stage, source, entryPoint,
                numSamplers, /* numUniformBuffers= */ 1);
    }

    /**
     * Overload that also declares the number of uniform-buffer slots.
     *
     * <p>{@code num_uniform_buffers} is the highest {@code [[buffer(N)]]}
     * index the shader uses, plus one. SDL3 sizes the argument buffer from
     * it, so under-declaring makes
     * {@link SdlGpuCommandBuffer#pushVertexUniformData} at slot {@code N}
     * silently do nothing (or assert in debug mode); over-declaring wastes a
     * slot. Pass {@code 0} for shaders that read no uniform buffers.
     *
     * <p>Previously this was hardcoded to 1 for every shader, which happened
     * to suit both the cube's vertex shader (one MVP at {@code [[buffer(0)]]})
     * and its fragment shader (none) only because SDL3 tolerates the
     * over-declaration. It would have broken for a shader with two uniform
     * blocks.
     *
     * @param numUniformBuffers uniform-buffer slot count; must be {@code >= 0}
     */
    static SdlGpuShader create(SdlGpuDevice device,
                               int format, int stage,
                               String source, String entryPoint,
                               int numSamplers, int numUniformBuffers) throws Throwable {
        if (device == null) throw new NullPointerException("device");
        if (source == null) throw new NullPointerException("source");
        if (entryPoint == null) throw new NullPointerException("entryPoint");
        if (numSamplers < 0) {
            throw new IllegalArgumentException("numSamplers must be >= 0: " + numSamplers);
        }
        if (numUniformBuffers < 0) {
            throw new IllegalArgumentException(
                    "numUniformBuffers must be >= 0: " + numUniformBuffers);
        }

        int props = (int) SDL_CreateProperties.invokeExact();
        if (props == 0) {
            throw SdlNative.fail("SDL_CreateProperties", "shader");
        }
        // SDL_PROP_GPU_SHADER_CREATE_NAME shows up in debug-mode validation
        // logs and the Metal shader compile error output; setting it makes
        // those messages point back at the Java source.
        setStringProp(props, "SDL.gpu.shader.create.name", entryPoint);

        MemorySegment shaderHandle;
        try (Arena tmp = Arena.ofConfined()) {
            byte[] sourceBytes = source.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            // Allocate code + entrypoint + createinfo from one confined arena.
            MemorySegment codeSeg = tmp.allocateFrom(ValueLayout.JAVA_BYTE, sourceBytes);
            MemorySegment entrySeg = tmp.allocateFrom(entryPoint);
            MemorySegment info = tmp.allocate(SIZEOF_GPU_SHADER_CREATE_INFO);

            // Layout: see SIZEOF_GPU_SHADER_CREATE_INFO javadoc.
            info.set(ValueLayout.JAVA_LONG,  0,  (long) sourceBytes.length); // code_size
            info.set(ValueLayout.ADDRESS,   8,  codeSeg);                  // code
            info.set(ValueLayout.ADDRESS,  16,  entrySeg);                  // entrypoint
            info.set(ValueLayout.JAVA_INT,  24,  format);                   // format
            info.set(ValueLayout.JAVA_INT,  28,  stage);                    // stage
            info.set(ValueLayout.JAVA_INT,  32,  numSamplers);              // num_samplers
            info.set(ValueLayout.JAVA_INT,  36,  0);                        // num_storage_textures
            info.set(ValueLayout.JAVA_INT,  40,  0);                        // num_storage_buffers
            info.set(ValueLayout.JAVA_INT,  44,  numUniformBuffers);        // num_uniform_buffers
            info.set(ValueLayout.JAVA_INT,  48,  props);                    // props
            // 52..55 trailing padding — zero from allocate.

            shaderHandle = (MemorySegment) SDL_CreateGPUShader.invokeExact(device.handle(), info);
        }
        if (shaderHandle.equals(MemorySegment.NULL)) {
            // Release the properties ID we allocated above; otherwise a failed
            // shader creation leaks a native handle for the process lifetime.
            try {
                SDL_DestroyProperties.invokeExact(props);
            } catch (Throwable t) {
                System.err.println("[SdlGpuShader] SDL_DestroyProperties on failure path threw: " + t);
            }
            throw SdlNative.fail("SDL_CreateGPUShader",
                    "format=" + format + " stage=" + stage + " entry=" + entryPoint
                            + " numSamplers=" + numSamplers
                            + " numUniformBuffers=" + numUniformBuffers);
        }
        return new SdlGpuShader(device, shaderHandle, props);
    }
}
