package dev.thermite.sdl;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;

import static java.lang.foreign.ValueLayout.*;

/**
 * FFM bindings for shaderc's C API — GLSL source in, SPIR-V bytes out.
 *
 * <p>shaderc is the front half of the shader pipeline. {@link SdlShaderCross}
 * takes over from SPIR-V: cross-compilation to the backend's shader language,
 * reflection, and creation of the {@code SDL_GPUShader}. Splitting the work
 * that way follows the libraries: shaderc is a compiler front end with no
 * knowledge of SDL, and SDL_shadercross explicitly takes "SPIRV or HLSL as the
 * source", not GLSL.
 *
 * <p><b>Handles are opaque pointers.</b> {@code shaderc_compiler_t},
 * {@code shaderc_compile_options_t} and {@code shaderc_compilation_result_t}
 * are C pointers to C++ objects; there are no struct layouts to mirror here,
 * which is why this class has no {@code SIZEOF_*} constants and no entry in
 * {@code tools/ffiprobe.py}. The structs worth auditing are on the
 * shadercross side.
 *
 * <p><b>Compile settings, and why they are Vulkan's.</b> SDL_shadercross
 * requires every resource in the SPIR-V to carry a <em>descriptor set</em>
 * decoration, and SDL_GPU reserves the sets: uniform buffers must be in set 1
 * (or 3), textures and samplers in set 2 (or 0). OpenGL semantics emit no
 * descriptor sets at all — every resource lands in set 0 — so the first
 * cross-compile to MSL fails with "Descriptor set index for graphics uniform
 * buffer must be 1 or 3!". Hence Vulkan 1.0 semantics, and hence GLSL that
 * spells its bindings out:
 *
 * <pre>
 *   layout(set = 1, binding = 0) uniform Mvp { mat4 mvp; };   // MSL buffer(0)
 *   layout(set = 2, binding = 0) uniform sampler2D u_texture; // MSL texture(0)/sampler(0)
 * </pre>
 *
 * <p>SPIR-V 1.0 rather than newer, because that is what Vulkan 1.0 accepts.
 * Auto-bound uniforms and auto-mapped attribute locations stay on: they do no
 * harm where the source is explicit, and they keep vanilla GLSL (which has
 * neither) compilable once a preparation pass has added the sets.
 *
 * <p>The bgfx-era prewarm pipeline reached the opposite conclusion — OpenGL
 * semantics — for the opposite reason: bgfx's Metal backend does its own
 * binding remapping and does not need descriptor sets. That code is still the
 * right reference for GLSL normalisation, not for these options.
 *
 * <p><b>Threading.</b> shaderc's compiler and options objects carry mutable
 * state. {@link #createCompiler()} returns an independent compiler, so one per
 * thread is the rule; the result objects it hands back are not shared.
 */
public final class SdlShaderc {

    /** shaderc symbol lookup. Throws at class-init if the library is missing. */
    private static final SymbolLookup SHADERC = NativeLibraries.shaderc();

    private static final java.lang.foreign.Linker LINKER =
            java.lang.foreign.Linker.nativeLinker();

    // ─── Enumerations (shaderc.h / env.h / status.h) ─────────────────────────

    /** {@code shaderc_vertex_shader=0}. */
    public static final int SHADERC_VERTEX_SHADER = 0;
    /** {@code shaderc_fragment_shader=1}. */
    public static final int SHADERC_FRAGMENT_SHADER = 1;

    /**
     * {@code shaderc_target_env_vulkan=0} — SPIR-V under Vulkan semantics.
     * Required for descriptor sets; see this class's javadoc.
     */
    public static final int SHADERC_TARGET_ENV_VULKAN = 0;
    /** {@code shaderc_env_version_vulkan_1_0=1<<22}. */
    public static final int SHADERC_ENV_VERSION_VULKAN_1_0 = 1 << 22;
    /** {@code shaderc_spirv_version_1_0=0x010000}. */
    public static final int SHADERC_SPIRV_VERSION_1_0 = 0x010000;
    /** {@code shaderc_optimization_level_zero=0}. */
    public static final int SHADERC_OPTIMIZATION_LEVEL_ZERO = 0;
    /** {@code shaderc_compilation_status_success=0}. */
    public static final int SHADERC_COMPILATION_STATUS_SUCCESS = 0;

    // ─── Downcalls ───────────────────────────────────────────────────────────

    private static final java.lang.invoke.MethodHandle COMPILER_INITIALIZE = downcall(
            "shaderc_compiler_initialize", FunctionDescriptor.of(ADDRESS));
    private static final java.lang.invoke.MethodHandle COMPILER_RELEASE = downcall(
            "shaderc_compiler_release", FunctionDescriptor.ofVoid(ADDRESS));

    private static final java.lang.invoke.MethodHandle OPTIONS_INITIALIZE = downcall(
            "shaderc_compile_options_initialize", FunctionDescriptor.of(ADDRESS));
    private static final java.lang.invoke.MethodHandle OPTIONS_CLONE = downcall(
            "shaderc_compile_options_clone", FunctionDescriptor.of(ADDRESS, ADDRESS));
    private static final java.lang.invoke.MethodHandle OPTIONS_ADD_MACRO_DEFINITION = downcall(
            "shaderc_compile_options_add_macro_definition",
            FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG));
    private static final java.lang.invoke.MethodHandle OPTIONS_RELEASE = downcall(
            "shaderc_compile_options_release", FunctionDescriptor.ofVoid(ADDRESS));
    private static final java.lang.invoke.MethodHandle OPTIONS_SET_TARGET_ENV = downcall(
            "shaderc_compile_options_set_target_env",
            FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, JAVA_INT));
    private static final java.lang.invoke.MethodHandle OPTIONS_SET_TARGET_SPIRV = downcall(
            "shaderc_compile_options_set_target_spirv",
            FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT));
    private static final java.lang.invoke.MethodHandle OPTIONS_SET_AUTO_BIND_UNIFORMS = downcall(
            "shaderc_compile_options_set_auto_bind_uniforms",
            FunctionDescriptor.ofVoid(ADDRESS, JAVA_BOOLEAN));
    private static final java.lang.invoke.MethodHandle OPTIONS_SET_AUTO_MAP_LOCATIONS = downcall(
            "shaderc_compile_options_set_auto_map_locations",
            FunctionDescriptor.ofVoid(ADDRESS, JAVA_BOOLEAN));
    private static final java.lang.invoke.MethodHandle OPTIONS_SET_OPTIMIZATION_LEVEL = downcall(
            "shaderc_compile_options_set_optimization_level",
            FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT));

    private static final java.lang.invoke.MethodHandle COMPILE_INTO_SPV = downcall(
            "shaderc_compile_into_spv",
            FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, JAVA_INT,
                    ADDRESS, ADDRESS, ADDRESS));
    private static final java.lang.invoke.MethodHandle RESULT_GET_STATUS = downcall(
            "shaderc_result_get_compilation_status", FunctionDescriptor.of(JAVA_INT, ADDRESS));
    private static final java.lang.invoke.MethodHandle RESULT_GET_ERROR_MESSAGE = downcall(
            "shaderc_result_get_error_message", FunctionDescriptor.of(ADDRESS, ADDRESS));
    private static final java.lang.invoke.MethodHandle RESULT_GET_LENGTH = downcall(
            "shaderc_result_get_length", FunctionDescriptor.of(JAVA_LONG, ADDRESS));
    private static final java.lang.invoke.MethodHandle RESULT_GET_BYTES = downcall(
            "shaderc_result_get_bytes", FunctionDescriptor.of(ADDRESS, ADDRESS));
    private static final java.lang.invoke.MethodHandle RESULT_RELEASE = downcall(
            "shaderc_result_release", FunctionDescriptor.ofVoid(ADDRESS));

    private SdlShaderc() {}

    private static java.lang.invoke.MethodHandle downcall(String name, FunctionDescriptor desc) {
        return LINKER.downcallHandle(SHADERC.find(name).orElseThrow(
                () -> new IllegalStateException("shaderc symbol not found: " + name)), desc);
    }

    /**
     * A shaderc compiler with Thermite's compile options baked in.
     *
     * <p>Not thread-safe; create one per thread. Close it when the thread is
     * done — the underlying C++ compiler object is not garbage collected.
     */
    public static final class Compiler implements AutoCloseable {

        private final MemorySegment compiler;
        private final MemorySegment options;
        private boolean closed;

        private Compiler(MemorySegment compiler, MemorySegment options) {
            this.compiler = compiler;
            this.options = options;
        }

        /**
         * Compiles GLSL {@code source} to SPIR-V bytes.
         *
         * @param label      name used in shaderc's diagnostics (a file name, in
         *                   effect); also what error messages are prefixed with
         * @param source     GLSL source text
         * @param stage      {@link SdlShaderc#SHADERC_VERTEX_SHADER} or
         *                   {@link SdlShaderc#SHADERC_FRAGMENT_SHADER}
         * @param entryPoint GLSL entry point name, conventionally {@code "main"}
         * @param defines    macro name to value (null for a bare {@code #define});
         *                   vanilla needs these — {@code PORTAL_LAYERS} selects
         *                   how many layers the end portal shader unrolls, and
         *                   the same source is compiled with 15 and with 16
         * @return the SPIR-V module, as bytes
         * @throws IllegalStateException if the source does not compile; the
         *         message is shaderc's, which is why it is worth passing a
         *         recognisable {@code label}
         */
        public byte[] compileToSpirv(String label, String source, int stage, String entryPoint,
                                     java.util.Map<String, String> defines) throws Throwable {
            if (closed) {
                throw new IllegalStateException("compiler is closed");
            }
            // Per-compile options only when defines are involved: the base
            // options are shared, and shaderc's clone copies them wholesale.
            MemorySegment compileOptions = options;
            boolean cloned = false;
            try (java.lang.foreign.Arena arena = java.lang.foreign.Arena.ofConfined()) {
                if (!defines.isEmpty()) {
                    compileOptions = (MemorySegment) OPTIONS_CLONE.invokeExact(options);
                    if (compileOptions.equals(MemorySegment.NULL)) {
                        throw new IllegalStateException(
                                "shaderc_compile_options_clone returned NULL");
                    }
                    cloned = true;
                    for (java.util.Map.Entry<String, String> define : defines.entrySet()) {
                        MemorySegment name = arena.allocateFrom(define.getKey());
                        MemorySegment value = define.getValue() == null
                                ? MemorySegment.NULL
                                : arena.allocateFrom(define.getValue());
                        OPTIONS_ADD_MACRO_DEFINITION.invokeExact(compileOptions,
                                name, (long) define.getKey().length(),
                                value, define.getValue() == null ? 0L
                                        : (long) define.getValue().length());
                    }
                }
                MemorySegment src = arena.allocateFrom(source);
                MemorySegment labelSeg = arena.allocateFrom(label);
                MemorySegment entry = arena.allocateFrom(entryPoint);
                MemorySegment result = (MemorySegment) COMPILE_INTO_SPV.invokeExact(
                        compiler, src, (long) source.length(), stage, labelSeg, entry,
                        compileOptions);
                if (result.equals(MemorySegment.NULL)) {
                    // shaderc returns NULL only when it could not even start;
                    // the SDL3 last-error string is not involved, so there is
                    // nothing more specific to report.
                    throw new IllegalStateException(label + ": shaderc_compile_into_spv "
                            + "returned NULL");
                }
                try {
                    int status = (int) RESULT_GET_STATUS.invokeExact(result);
                    if (status != SHADERC_COMPILATION_STATUS_SUCCESS) {
                        MemorySegment message = (MemorySegment) RESULT_GET_ERROR_MESSAGE
                                .invokeExact(result);
                        throw new IllegalStateException(label + ": "
                                + SdlNative.readCString(message, 4096));
                    }
                    long length = (long) RESULT_GET_LENGTH.invokeExact(result);
                    MemorySegment bytes = (MemorySegment) RESULT_GET_BYTES.invokeExact(result);
                    // The result owns the bytes; copy them out before releasing.
                    return bytes.reinterpret(length).toArray(ValueLayout.JAVA_BYTE);
                } finally {
                    RESULT_RELEASE.invokeExact(result);
                }
            } finally {
                if (cloned) {
                    OPTIONS_RELEASE.invokeExact(compileOptions);
                }
            }
        }

        /** Releases the compiler and its options. Idempotent. */
        @Override
        public void close() {
            if (closed) return;
            closed = true;
            try {
                OPTIONS_RELEASE.invokeExact(options);
                COMPILER_RELEASE.invokeExact(compiler);
            } catch (Throwable t) {
                System.err.println("[SdlShaderc] releasing compiler failed: " + t);
            }
        }
    }

    /**
     * Creates a compiler configured for this project: Vulkan 1.0 semantics
     * (for descriptor sets), SPIR-V 1.0, automatic uniform bindings and
     * attribute locations.
     */
    public static Compiler createCompiler() throws Throwable {
        MemorySegment compiler = (MemorySegment) COMPILER_INITIALIZE.invokeExact();
        if (compiler.equals(MemorySegment.NULL)) {
            throw new IllegalStateException("shaderc_compiler_initialize returned NULL");
        }
        MemorySegment options = MemorySegment.NULL;
        try {
            options = (MemorySegment) OPTIONS_INITIALIZE.invokeExact();
            if (options.equals(MemorySegment.NULL)) {
                throw new IllegalStateException("shaderc_compile_options_initialize returned NULL");
            }
            OPTIONS_SET_TARGET_ENV.invokeExact(options,
                    SHADERC_TARGET_ENV_VULKAN, SHADERC_ENV_VERSION_VULKAN_1_0);
            OPTIONS_SET_TARGET_SPIRV.invokeExact(options, SHADERC_SPIRV_VERSION_1_0);
            // Vanilla GLSL declares no explicit bindings or locations.
            OPTIONS_SET_AUTO_BIND_UNIFORMS.invokeExact(options, true);
            OPTIONS_SET_AUTO_MAP_LOCATIONS.invokeExact(options, true);
            OPTIONS_SET_OPTIMIZATION_LEVEL.invokeExact(options, SHADERC_OPTIMIZATION_LEVEL_ZERO);
            return new Compiler(compiler, options);
        } catch (Throwable t) {
            // Do not leak the half-built compiler if the options setup failed.
            try {
                if (!options.equals(MemorySegment.NULL)) {
                    OPTIONS_RELEASE.invokeExact(options);
                }
                COMPILER_RELEASE.invokeExact(compiler);
            } catch (Throwable ignore) {
                // The original failure is the one worth propagating.
            }
            throw t;
        }
    }
}
