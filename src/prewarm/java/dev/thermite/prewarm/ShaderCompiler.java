package dev.thermite.prewarm;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.util.spvc.Spvc;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * GLSL -> SPIR-V (shaderc) -> target source (SPIRV-Cross).
 *
 * <p>Not thread-safe; one instance per thread. Both shaderc's compiler and
 * SPVC's context carry mutable state and must not be shared.
 *
 * <p>Target choice is deliberate: we compile with OpenGL/4.5 semantics at
 * SPIR-V 1.0. Targeting Vulkan directly fails on vanilla source because
 * terrain.fsh declares a parameter named {@code sampler}, which glslang treats
 * as reserved under Vulkan; and Vulkan/1.1 + SPIR-V 1.3 trips shaderc's own
 * "Invalid SPIR-V binary version" optimizer check. OpenGL semantics accepts
 * both, and SPIRV-Cross consumes the resulting 1.0 module without complaint.
 */
public final class ShaderCompiler implements AutoCloseable {

    public enum Backend { MSL, HLSL, GLSL }

    public static final String MSL_ENTRY_POINT = "xlatMtlMain";

    public record Output(byte[] spirv, String source, long glslNanos, long crossNanos) {}

    private final long compiler;
    private final long baseOptions;

    public ShaderCompiler() {
        this.compiler = Shaderc.shaderc_compiler_initialize();
        this.baseOptions = Shaderc.shaderc_compile_options_initialize();
        Shaderc.shaderc_compile_options_set_target_env(baseOptions,
                Shaderc.shaderc_target_env_opengl, Shaderc.shaderc_env_version_opengl_4_5);
        Shaderc.shaderc_compile_options_set_target_spirv(baseOptions,
                Shaderc.shaderc_spirv_version_1_0);
        // Vanilla GLSL has no explicit bindings or attribute locations.
        Shaderc.shaderc_compile_options_set_auto_bind_uniforms(baseOptions, true);
        Shaderc.shaderc_compile_options_set_auto_map_locations(baseOptions, true);
    }

    /**
     * @param defines pipeline shader defines, e.g. {@code List.of("ALPHA_CUTOUT")}
     */
    public Output compile(String label, String glsl, boolean vertex,
                          List<String> defines, Backend backend, int mslVersion) {
        long t0 = System.nanoTime();
        long options = Shaderc.shaderc_compile_options_clone(baseOptions);
        try {
            for (String def : defines) {
                int eq = def.indexOf('=');
                if (eq < 0) {
                    Shaderc.shaderc_compile_options_add_macro_definition(options, def, "1");
                } else {
                    Shaderc.shaderc_compile_options_add_macro_definition(
                            options, def.substring(0, eq), def.substring(eq + 1));
                }
            }
            long result = Shaderc.shaderc_compile_into_spv(compiler, glsl,
                    vertex ? Shaderc.shaderc_vertex_shader : Shaderc.shaderc_fragment_shader,
                    label, "main", options);
            try {
                int status = Shaderc.shaderc_result_get_compilation_status(result);
                if (status != Shaderc.shaderc_compilation_status_success) {
                    throw new IllegalStateException(
                            label + ": " + Shaderc.shaderc_result_get_error_message(result));
                }
                ByteBuffer spv = Shaderc.shaderc_result_get_bytes(result);
                byte[] spirv = new byte[spv.remaining()];
                spv.duplicate().get(spirv);
                long t1 = System.nanoTime();

                String target = cross(label, spirv, backend, mslVersion);
                long t2 = System.nanoTime();
                return new Output(spirv, target, t1 - t0, t2 - t1);
            } finally {
                Shaderc.shaderc_result_release(result);
            }
        } finally {
            Shaderc.shaderc_compile_options_release(options);
        }
    }

    private static String cross(String label, byte[] spirv, Backend backend, int mslVersion) {
        PointerBuffer pCtx = MemoryUtil.memAllocPointer(1);
        PointerBuffer pIr = MemoryUtil.memAllocPointer(1);
        PointerBuffer pComp = MemoryUtil.memAllocPointer(1);
        PointerBuffer pOpts = MemoryUtil.memAllocPointer(1);
        PointerBuffer pSrc = MemoryUtil.memAllocPointer(1);
        try {
            int rc = Spvc.spvc_context_create(pCtx);
            check(rc, label, "context_create");
            long ctx = pCtx.get(0);
            try {
                IntBuffer words = MemoryUtil.memAllocInt(spirv.length / 4);
                ByteBuffer wrapped = ByteBuffer.wrap(spirv);
                words.put(wrapped.asIntBuffer()).flip();

                rc = Spvc.spvc_context_parse_spirv(ctx, words, spirv.length / 4, pIr);
                check(rc, label, "parse_spirv");

                rc = Spvc.spvc_context_create_compiler(ctx, backendId(backend),
                        pIr.get(0), Spvc.SPVC_CAPTURE_MODE_TAKE_OWNERSHIP, pComp);
                check(rc, label, "create_compiler");
                long comp = pComp.get(0);

                rc = Spvc.spvc_compiler_create_compiler_options(comp, pOpts);
                check(rc, label, "create_compiler_options");
                long opts = pOpts.get(0);

                if (backend == Backend.MSL) {
                    Spvc.spvc_compiler_options_set_uint(opts,
                            Spvc.SPVC_COMPILER_OPTION_MSL_VERSION, mslVersion);
                    Spvc.spvc_compiler_options_set_uint(opts,
                            Spvc.SPVC_COMPILER_OPTION_MSL_PLATFORM, Spvc.SPVC_MSL_PLATFORM_MACOS);
                }
                Spvc.spvc_compiler_install_compiler_options(comp, opts);

                rc = Spvc.spvc_compiler_compile(comp, pSrc);
                check(rc, label, "compiler_compile");

                String source = MemoryUtil.memUTF8(pSrc.get(0));
                return backend == Backend.MSL ? renameEntryPoint(source) : source;
            } finally {
                Spvc.spvc_context_destroy(ctx);
            }
        } finally {
            MemoryUtil.memFree(pCtx);
            MemoryUtil.memFree(pIr);
            MemoryUtil.memFree(pComp);
            MemoryUtil.memFree(pOpts);
            MemoryUtil.memFree(pSrc);
        }
    }

    /**
     * bgfx looks up {@code xlatMtlMain} unconditionally when building a Metal
     * program, and SPIRV-Cross emits {@code main0}. Renaming the definition here
     * keeps the SPIR-V untouched and avoids a round-trip through
     * spvc_compiler_rename_entry_point, which would require re-running the cross.
     */
    private static String renameEntryPoint(String msl) {
        return msl.replaceAll("(?m)^(vertex|fragment)\\s+([A-Za-z_][A-Za-z0-9_<>]*(?:\\s*\\*)?)\\s+main0\\s*\\(",
                "$1 $2 " + MSL_ENTRY_POINT + "(");
    }

    private static int backendId(Backend backend) {
        return switch (backend) {
            case MSL -> Spvc.SPVC_BACKEND_MSL;
            case HLSL -> Spvc.SPVC_BACKEND_HLSL;
            case GLSL -> Spvc.SPVC_BACKEND_GLSL;
        };
    }

    private static void check(int rc, String label, String what) {
        if (rc != 0) {
            throw new IllegalStateException(label + ": " + what + " failed (rc=" + rc + ")");
        }
    }

    @Override
    public void close() {
        Shaderc.shaderc_compile_options_release(baseOptions);
        Shaderc.shaderc_compiler_release(compiler);
    }
}
