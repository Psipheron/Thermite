package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;

import static java.lang.foreign.ValueLayout.*;

/**
 * FFM bindings for SDL_shadercross — SPIR-V in, an {@code SDL_GPUShader*} out.
 *
 * <p>This is the back half of the shader pipeline: take the SPIR-V that
 * {@link SdlShaderc} produced, cross-compile it to whatever the device wants
 * (MSL on Metal), reflect what the shader declares, and hand back a shader
 * SDL_GPU owns. Doing it here rather than in {@link SdlGpuDevice} keeps the
 * device wrapper free of "which shader languages are available in this build"
 * questions.
 *
 * <p><b>Why a separate library.</b> SDL_shadercross is the SDL project's own
 * answer to exactly this problem, and it knows SDL_GPU's per-backend rules —
 * which MSL version to emit, how to lay out the interface for SDL's Metal
 * backend, which shader formats the device supports. Reimplementing that on
 * top of raw SPIRV-Cross would mean owning those rules forever. It also
 * reflects: {@code SDL_ShaderCross_ReflectGraphicsSPIRV} gives the vertex
 * inputs and resource counts that a pipeline has to agree with.
 *
 * <p><b>It does not take GLSL.</b> The header says it takes "SPIRV or HLSL as
 * the source"; GLSL to SPIR-V is shaderc's job ({@link SdlShaderc}), and
 * {@link SdlGpuShaderCompiler} is the class that runs both halves in order.
 *
 * <p><b>Struct layouts.</b> Four C structs cross the boundary here, all
 * mirrored by the {@code SIZEOF_SHADERCROSS_*} constants below and audited by
 * {@code tools/check-ffi.sh} against the vendored header:
 *
 * <pre>
 * SDL_ShaderCross_SPIRV_Info (32 bytes)      offset
 *   const Uint8 *bytecode                       0
 *   size_t bytecode_size                       8
 *   const char *entrypoint                    16
 *   SDL_ShaderCross_ShaderStage shader_stage  24
 *   SDL_PropertiesID props                    28
 *
 * SDL_ShaderCross_IOVarMetadata (24 bytes)
 *   char *name                                 0
 *   Uint32 location                            8
 *   SDL_ShaderCross_IOVarType vector_type     12
 *   Uint32 vector_size                        16   (pad to 24)
 *
 * SDL_ShaderCross_GraphicsShaderResourceInfo (16 bytes)
 *   Uint32 num_samplers                        0
 *   Uint32 num_storage_textures               4
 *   Uint32 num_storage_buffers                8
 *   Uint32 num_uniform_buffers               12
 *
 * SDL_ShaderCross_GraphicsShaderMetadata (48 bytes)
 *   SDL_ShaderCross_GraphicsShaderResourceInfo resource_info  0
 *   Uint32 num_inputs                        16
 *   SDL_ShaderCross_IOVarMetadata *inputs    24   (pad at 20)
 *   Uint32 num_outputs                       32
 *   SDL_ShaderCross_IOVarMetadata *outputs   40   (pad at 36)
 * </pre>
 *
 * <p>The reflection result is one allocation with the {@code inputs} array and
 * its strings inside it, which is why {@link #reflect(byte[])} copies what it
 * needs into Java records and frees the block with {@code SDL_free} before
 * returning.
 *
 * <p><b>Threading.</b> Every function here is documented as safe from any
 * thread. {@code SDL_ShaderCross_Init} is called once from this class's static
 * initialiser; {@code SDL_ShaderCross_Quit} is deliberately never called —
 * it only unloads d3dcompiler on Windows, and the process exit does the rest.
 */
public final class SdlShaderCross {

    private static final SymbolLookup SHADERCROSS = NativeLibraries.shaderCross();
    private static final Linker LINKER = Linker.nativeLinker();

    // ─── Struct layouts, audited by tools/check-ffi.sh ───────────────────────

    /** {@code sizeof(SDL_ShaderCross_SPIRV_Info)}. */
    public static final long SIZEOF_SHADERCROSS_SPIRV_INFO = 32L;
    /** {@code sizeof(SDL_ShaderCross_IOVarMetadata)}. */
    public static final long SIZEOF_SHADERCROSS_IO_VAR_METADATA = 24L;
    /** {@code sizeof(SDL_ShaderCross_GraphicsShaderResourceInfo)}. */
    public static final long SIZEOF_SHADERCROSS_RESOURCE_INFO = 16L;
    /** {@code sizeof(SDL_ShaderCross_GraphicsShaderMetadata)}. */
    public static final long SIZEOF_SHADERCROSS_GRAPHICS_SHADER_METADATA = 48L;

    // ─── Enumerations ────────────────────────────────────────────────────────

    /** {@code SDL_SHADERCROSS_SHADERSTAGE_VERTEX=0}. */
    public static final int SHADERCROSS_SHADERSTAGE_VERTEX = 0;
    /** {@code SDL_SHADERCROSS_SHADERSTAGE_FRAGMENT=1}. */
    public static final int SHADERCROSS_SHADERSTAGE_FRAGMENT = 1;

    /** {@code SDL_SHADERCROSS_IOVAR_TYPE_FLOAT32=10}. */
    public static final int SHADERCROSS_IOVAR_TYPE_FLOAT32 = 10;

    // ─── Downcalls ───────────────────────────────────────────────────────────

    private static final java.lang.invoke.MethodHandle SHADERCROSS_INIT = downcall(
            "SDL_ShaderCross_Init", FunctionDescriptor.of(JAVA_BOOLEAN));
    private static final java.lang.invoke.MethodHandle COMPILE_GRAPHICS_SHADER = downcall(
            "SDL_ShaderCross_CompileGraphicsShaderFromSPIRV",
            FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT));
    private static final java.lang.invoke.MethodHandle REFLECT_GRAPHICS = downcall(
            "SDL_ShaderCross_ReflectGraphicsSPIRV",
            FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_LONG, JAVA_INT));
    private static final java.lang.invoke.MethodHandle TRANSPILE_MSL = downcall(
            "SDL_ShaderCross_TranspileMSLFromSPIRV", FunctionDescriptor.of(ADDRESS, ADDRESS));

    /** {@code SDL_free(void *)} — the reflection block and MSL strings are SDL_malloc'd. */
    private static final java.lang.invoke.MethodHandle SDL_FREE = SdlNative.downcall(
            "SDL_free", FunctionDescriptor.ofVoid(ADDRESS), SdlNative.SDL);

    static {
        try {
            if (!(boolean) SHADERCROSS_INIT.invokeExact()) {
                throw new IllegalStateException(
                        "SDL_ShaderCross_Init failed: " + SdlNative.readError());
            }
        } catch (Throwable t) {
            throw new ExceptionInInitializerError(t);
        }
    }

    private SdlShaderCross() {}

    private static java.lang.invoke.MethodHandle downcall(String name, FunctionDescriptor desc) {
        return LINKER.downcallHandle(SHADERCROSS.find(name).orElseThrow(
                () -> new IllegalStateException("SDL_shadercross symbol not found: " + name)),
                desc);
    }

    /**
     * One vertex input as the shader declares it, e.g. {@code Position} at
     * location 0 as a three-component float. This is what a pipeline's vertex
     * attribute list has to agree with; a mismatch binds the wrong data to the
     * wrong location and produces silently wrong geometry.
     */
    public record InputVar(String name, int location, int vectorType, int vectorSize) {

        /** True when this input is {@code n} 32-bit floats. */
        public boolean isFloatVector(int components) {
            return vectorType == SHADERCROSS_IOVAR_TYPE_FLOAT32 && vectorSize == components;
        }
    }

    /** What a shader declares, as reflected from its SPIR-V. */
    public record Reflection(int numSamplers, int numStorageTextures,
                             int numStorageBuffers, int numUniformBuffers,
                             List<InputVar> inputs) {

        /** Human-readable summary for log lines. */
        public String describe() {
            StringBuilder sb = new StringBuilder();
            sb.append(numUniformBuffers).append(" uniform buffer(s), ")
                    .append(numSamplers).append(" sampler(s)");
            if (!inputs.isEmpty()) {
                sb.append(", inputs [");
                for (int i = 0; i < inputs.size(); i++) {
                    if (i > 0) sb.append(", ");
                    InputVar in = inputs.get(i);
                    sb.append(in.name()).append('@').append(in.location())
                            .append(" = ").append(in.vectorSize()).append(" component(s)")
                            .append(" type ").append(in.vectorType());
                }
                sb.append(']');
            }
            return sb.toString();
        }
    }

    /**
     * Reflects {@code spirv} — resource counts and vertex inputs — and frees
     * the C metadata block before returning.
     */
    public static Reflection reflect(byte[] spirv) throws Throwable {
        MemorySegment metadata;
        try (Arena arena = Arena.ofConfined()) {
            // SPIR-V is read as 32-bit words; hand spvc an aligned copy.
            MemorySegment bytecode = arena.allocate(spirv.length, 4);
            MemorySegment.copy(spirv, 0, bytecode, JAVA_BYTE, 0, spirv.length);
            metadata = (MemorySegment) REFLECT_GRAPHICS.invokeExact(
                    bytecode, (long) spirv.length, 0);
        }
        if (metadata.equals(MemorySegment.NULL)) {
            throw new IllegalStateException(
                    "SDL_ShaderCross_ReflectGraphicsSPIRV returned NULL: " + SdlNative.readError());
        }
        try {
            MemorySegment m = metadata.reinterpret(SIZEOF_SHADERCROSS_GRAPHICS_SHADER_METADATA);
            int numInputs = m.get(JAVA_INT, 16);
            MemorySegment inputsPtr = m.get(ADDRESS, 24);
            List<InputVar> inputs = new ArrayList<>(numInputs);
            if (numInputs > 0) {
                MemorySegment inputArray = inputsPtr.reinterpret(
                        (long) numInputs * SIZEOF_SHADERCROSS_IO_VAR_METADATA);
                for (int i = 0; i < numInputs; i++) {
                    long base = (long) i * SIZEOF_SHADERCROSS_IO_VAR_METADATA;
                    MemorySegment namePtr = inputArray.get(ADDRESS, base);
                    inputs.add(new InputVar(
                            SdlNative.readCString(namePtr, 256),
                            inputArray.get(JAVA_INT, base + 8),
                            inputArray.get(JAVA_INT, base + 12),
                            inputArray.get(JAVA_INT, base + 16)));
                }
            }
            return new Reflection(
                    m.get(JAVA_INT, 0),
                    m.get(JAVA_INT, 4),
                    m.get(JAVA_INT, 8),
                    m.get(JAVA_INT, 12),
                    List.copyOf(inputs));
        } finally {
            SDL_FREE.invokeExact(metadata);
        }
    }

    /**
     * Creates an {@code SDL_GPUShader} for {@code device} from SPIR-V.
     *
     * <p>The returned handle is owned by the caller and must be released with
     * {@code SDL_ReleaseGPUShader} — {@link SdlGpuShader} does that, which is
     * why {@link SdlGpuShaderCompiler} wraps rather than returns it.
     *
     * @param device     the device the shader will be used with; SDL_shadercross
     *                   picks the shader format from what that device supports
     * @param spirv      the SPIR-V module
     * @param entryPoint entry point name in the SPIR-V
     * @param stage      {@link #SHADERCROSS_SHADERSTAGE_VERTEX} or
     *                   {@link #SHADERCROSS_SHADERSTAGE_FRAGMENT}
     * @param reflection the matching {@link #reflect(byte[])} result, whose
     *                   resource counts the shader is created with
     */
    static MemorySegment compileGraphicsShader(SdlGpuDevice device, byte[] spirv,
                                               String entryPoint, int stage,
                                               Reflection reflection) throws Throwable {
        return compileGraphicsShader(device, spirv, entryPoint, stage, reflection,
                reflection.numUniformBuffers());
    }

    /**
     * Compiles with an explicit uniform-buffer count.
     *
     * <p>The count must cover the <em>highest binding index</em> the generated MSL
     * uses, which is not the number of buffers the shader reads: SPIRV-Cross drops
     * declarations a stage never reads but keeps the binding numbers of the ones it
     * does. {@code core/block}'s vertex stage declares {@code Fog} (binding 0),
     * {@code DynamicTransforms} (1) and {@code Projection} (2), reads only the last
     * two, and therefore produces MSL using {@code buffer(1)} and {@code buffer(2)}
     * while {@link Reflection#numUniformBuffers()} reports 2. Creating the shader
     * with 2 leaves the Metal backend binding slots 0 and 1 only, and the draw fails
     * with {@code missing Buffer binding at index 2}. Passing the declared block
     * count (3) binds all three slots; the unused one is harmless.
     *
     * @param uniformBufferCount slots to declare, at least
     *                           {@code reflection.numUniformBuffers()}
     */
    static MemorySegment compileGraphicsShader(SdlGpuDevice device, byte[] spirv,
                                               String entryPoint, int stage,
                                               Reflection reflection, int uniformBufferCount)
            throws Throwable {
        if (uniformBufferCount < reflection.numUniformBuffers()) {
            throw new IllegalArgumentException("uniformBufferCount " + uniformBufferCount
                    + " is below the shader's used count " + reflection.numUniformBuffers());
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment bytecode = arena.allocate(spirv.length, 4);
            MemorySegment.copy(spirv, 0, bytecode, JAVA_BYTE, 0, spirv.length);

            MemorySegment info = arena.allocate(SIZEOF_SHADERCROSS_SPIRV_INFO);
            info.set(ADDRESS, 0, bytecode);
            info.set(JAVA_LONG, 8, (long) spirv.length);
            info.set(ADDRESS, 16, arena.allocateFrom(entryPoint));
            info.set(JAVA_INT, 24, stage);
            info.set(JAVA_INT, 28, 0);   // props: none

            MemorySegment resourceInfo = arena.allocate(SIZEOF_SHADERCROSS_RESOURCE_INFO);
            resourceInfo.set(JAVA_INT, 0, reflection.numSamplers());
            resourceInfo.set(JAVA_INT, 4, reflection.numStorageTextures());
            resourceInfo.set(JAVA_INT, 8, reflection.numStorageBuffers());
            resourceInfo.set(JAVA_INT, 12, uniformBufferCount);

            MemorySegment shader = (MemorySegment) COMPILE_GRAPHICS_SHADER.invokeExact(
                    device.handle(), info, resourceInfo, 0);
            if (shader.equals(MemorySegment.NULL)) {
                throw new IllegalStateException(
                        "SDL_ShaderCross_CompileGraphicsShaderFromSPIRV returned NULL for "
                                + entryPoint + ": " + SdlNative.readError());
            }
            return shader;
        }
    }

    /**
     * Cross-compiles {@code spirv} to MSL source without creating a shader, for
     * diagnostics — "show me what the pipeline actually generated" is a
     * different question from "did it compile".
     */
    public static String transpileMsl(byte[] spirv, String entryPoint, int stage)
            throws Throwable {
        MemorySegment msl;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment bytecode = arena.allocate(spirv.length, 4);
            MemorySegment.copy(spirv, 0, bytecode, JAVA_BYTE, 0, spirv.length);
            MemorySegment info = arena.allocate(SIZEOF_SHADERCROSS_SPIRV_INFO);
            info.set(ADDRESS, 0, bytecode);
            info.set(JAVA_LONG, 8, (long) spirv.length);
            info.set(ADDRESS, 16, arena.allocateFrom(entryPoint));
            info.set(JAVA_INT, 24, stage);
            info.set(JAVA_INT, 28, 0);
            msl = (MemorySegment) TRANSPILE_MSL.invokeExact(info);
        }
        if (msl.equals(MemorySegment.NULL)) {
            throw new IllegalStateException(
                    "SDL_ShaderCross_TranspileMSLFromSPIRV returned NULL: " + SdlNative.readError());
        }
        try {
            return SdlNative.readCString(msl, 1 << 20);
        } finally {
            SDL_FREE.invokeExact(msl);
        }
    }

    /** True when the shader pipeline's native libraries are all loadable. */
    public static boolean available() {
        return NativeLibraries.shadercAvailable() && NativeLibraries.shaderCrossAvailable();
    }
}
