package dev.thermite.prewarm;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Enumerates every {@code RenderPipeline} constant in
 * {@code net.minecraft.client.renderer.RenderPipelines}.
 *
 * <p>This is the authoritative shader corpus. The 75 {@code .vsh}/{@code .fsh}
 * files in the client jar are <em>not</em> the compile unit: each pipeline adds
 * its own {@code shaderDefines}, so one asset can yield several distinct
 * programs. 1.21.11 ships 111 pipelines over 41 shader programs.
 *
 * <p>Entirely reflective by design. The prewarm tool compiles against nothing
 * from Minecraft, so it can be built and run in CI without a Loom-mapped
 * classpath; the game classes are supplied at runtime instead. It also means
 * Minecraft version bumps do not break the tool's build.
 */
public final class PipelineCensus {

    public static final String HOLDER = "net.minecraft.client.renderer.RenderPipelines";
    private static final String PIPELINE = "com.mojang.blaze3d.pipeline.RenderPipeline";

    public record Program(String name,
                          String vertexShader,
                          String fragmentShader,
                          List<String> defines,
                          List<String> samplers,
                          List<String> uniforms) {
        public String cacheKey() {
            return name + "|" + vertexShader + "|" + fragmentShader + "|" + String.join(",", defines);
        }
    }

    private PipelineCensus() {}

    public static List<Program> enumerate() throws ReflectiveOperationException {
        Class<?> holder = Class.forName(HOLDER);
        Class<?> pipelineType = Class.forName(PIPELINE);
        List<Program> out = new ArrayList<>();

        for (Field field : holder.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers())) continue;
            if (field.getType() != pipelineType) continue;
            field.setAccessible(true);
            Object value = field.get(null);
            if (value != null) {
                out.add(toProgram(field.getName(), value));
            }
        }
        out.sort(Comparator.comparing(Program::name));
        return out;
    }

    /**
     * Prints every pipeline with its shaders, defines, samplers and uniforms.
     *
     * <p>A build/ops aid, not part of the normal warm: the runtime needs to know
     * which pipelines exist and how their uniforms are named, and reflection is
     * the only way to get that without hardcoding a version-specific list.
     */
    public static void dump() throws ReflectiveOperationException {
        for (Program p : enumerate()) {
            System.out.println(p.name());
            System.out.println("  vsh=" + p.vertexShader() + "  fsh=" + p.fragmentShader());
            System.out.println("  defines=" + p.defines());
            System.out.println("  samplers=" + p.samplers());
            System.out.println("  uniforms=" + p.uniforms());
        }
    }

    private static Program toProgram(String name, Object pipeline) throws ReflectiveOperationException {
        return new Program(
                name,
                call(pipeline, "getVertexShader").toString(),
                call(pipeline, "getFragmentShader").toString(),
                new ArrayList<>(defines(call(pipeline, "getShaderDefines"))),
                new ArrayList<>(strings(call(pipeline, "getSamplers"))),
                new ArrayList<>(strings(call(pipeline, "getUniforms"))));
    }

    private static Object call(Object target, String method) throws ReflectiveOperationException {
        Method m = findMethod(target.getClass(), method);
        if (m == null) {
            throw new NoSuchMethodException(target.getClass().getName() + "." + method);
        }
        m.setAccessible(true);
        return m.invoke(target);
    }

    private static Method findMethod(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() == 0) return m;
            }
        }
        return null;
    }

    private static List<String> strings(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof Iterable<?> it) {
            for (Object o : it) out.add(String.valueOf(o));
        }
        return out;
    }

    /**
     * {@code ShaderDefines} is a record holding a name-&gt;value map and a set of
     * bare flags. Both become define entries; bare flags get the value {@code 1}.
     * Read structurally rather than by component name so the tool survives
     * vanilla renaming the record.
     */
    private static Set<String> defines(Object shaderDefines) throws IllegalAccessException {
        Set<String> out = new LinkedHashSet<>();
        if (shaderDefines == null) return out;

        for (Field f : shaderDefines.getClass().getDeclaredFields()) {
            if (f.isSynthetic() || Modifier.isStatic(f.getModifiers())) continue;
            f.setAccessible(true);
            Object v = f.get(shaderDefines);
            if (v instanceof java.util.Map<?, ?> map) {
                for (var e : map.entrySet()) {
                    out.add(e.getKey() + "=" + e.getValue());
                }
            } else if (v instanceof java.util.Set<?> set) {
                for (Object flag : set) {
                    out.add(flag + "=1");
                }
            }
        }
        return out;
    }
}
