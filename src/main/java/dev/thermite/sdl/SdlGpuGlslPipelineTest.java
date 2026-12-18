package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Proves the shader pipeline end to end: GLSL source in, rendered pixels out.
 *
 * <p>The chain under test is the one a real renderer will use for every
 * program: {@link SdlShaderc} compiles the GLSL to SPIR-V, {@link SdlShaderCross}
 * reflects it and cross-compiles to the device's shader language, and the
 * resulting {@code SDL_GPUShader} draws the same cube that the hand-written MSL
 * in {@link SdlGpuCubeScene} draws.
 *
 * <p><b>Why it compares against the MSL path rather than just "it compiled".</b>
 * A shader that compiles but binds the wrong attributes, or loses the uniform,
 * produces a blank or mangled frame and no error. So the test renders the cube
 * twice — once through GLSL→SPIR-V→MSL, once through the checked-in MSL — and
 * requires both to produce the same set of colours. That is the assertion that
 * can fail for the reason under test, and it also pins the two paths together:
 * if someone edits one shader and not the other, this fails.
 *
 * <p>It also checks the reflection, because a mismatch there is the failure
 * mode that produces geometry in the wrong place with no error at all:
 *
 * <ul>
 *   <li>vertex: one uniform buffer (the MVP), no samplers, and exactly the
 *       inputs {@link SdlGpuMesh} supplies — a {@code float3} at location 0 and
 *       a {@code float2} at location 1;</li>
 *   <li>fragment: one sampler, no uniform buffers.</li>
 * </ul>
 *
 * <p>The generated MSL is written to {@code build/shadercross/} — the pipeline's
 * output is worth being able to read, and no error message replaces looking at
 * it.
 *
 * <p>Run with {@code ./gradlew runGlslPipeline}. Exit code 0 on success, 1 with a
 * specific message on failure.
 */
public final class SdlGpuGlslPipelineTest {

    private static final int WIDTH = 320;
    private static final int HEIGHT = 240;

    /** Same phase for both renders, so the two images are comparable. */
    private static final double PHASE = 0.0;

    private static final Path OUTPUT_DIR = Path.of("build", "shadercross");

    private SdlGpuGlslPipelineTest() {}

    public static void main(String[] args) throws Throwable {
        if (!(boolean) SDL_Init.invokeExact(SDL_INIT_VIDEO)) {
            throw SdlNative.fail("SDL_Init",
                    "VIDEO=0x" + Integer.toHexString(SDL_INIT_VIDEO));
        }
        try {
            run();
        } finally {
            SDL_Quit.invokeExact();
        }
    }

    private static void run() throws Throwable {
        String problem = NativeLibraries.shaderPipelineProblem();
        if (problem != null) {
            throw new IllegalStateException("shader pipeline unavailable: " + problem);
        }
        int encoded = (int) SDL_GetVersion.invokeExact();
        int[] v = SdlNative.decodeVersion(encoded);
        System.out.println("[Glsl] SDL " + v[0] + "." + v[1] + "." + v[2]);

        try (SdlGpuDevice device = SdlGpuDevice.create();
             SdlGpuOffscreenTarget target = SdlGpuOffscreenTarget.create(device, WIDTH, HEIGHT);
             SdlGpuShaderCompiler compiler = SdlGpuShaderCompiler.create()) {
            System.out.println("[Glsl] driver=" + device.driver()
                    + " targetFormat=" + SdlGpuOffscreenTarget.formatName(target.format()));

            SdlGpuShaderCompiler.Compiled vertex = compiler.compileGlsl(
                    "cube.vert.glsl", SdlGpuCubeScene.VERTEX_GLSL,
                    SdlGpuShaderCompiler.STAGE_VERTEX, "main");
            SdlGpuShaderCompiler.Compiled fragment = compiler.compileGlsl(
                    "cube.frag.glsl", SdlGpuCubeScene.FRAGMENT_GLSL,
                    SdlGpuShaderCompiler.STAGE_FRAGMENT, "main");
            System.out.println("[Glsl] vertex: " + vertex.spirvBytes() + " bytes SPIR-V, "
                    + vertex.reflection().describe());
            System.out.println("[Glsl] fragment: " + fragment.spirvBytes() + " bytes SPIR-V, "
                    + fragment.reflection().describe());

            checkReflection(vertex, fragment);
            dumpMsl(compiler, vertex, fragment);

            int[] viaGlsl = render(device, target, compiler, vertex, fragment);
            int[] viaMsl = renderWithCheckedInMsl(device, target);
            compareColours(viaGlsl, viaMsl);
        }
    }

    /**
     * Fails when the reflected interface does not match what the mesh actually
     * binds — the mismatch that draws wrong geometry without an error.
     */
    private static void checkReflection(SdlGpuShaderCompiler.Compiled vertex,
                                        SdlGpuShaderCompiler.Compiled fragment) {
        SdlShaderCross.Reflection vs = vertex.reflection();
        if (vs.numUniformBuffers() != 1) {
            throw new IllegalStateException(
                    "vertex shader declares " + vs.numUniformBuffers()
                            + " uniform buffer(s), the MVP push needs exactly 1");
        }
        if (vs.numSamplers() != 0) {
            throw new IllegalStateException("vertex shader declares " + vs.numSamplers()
                    + " sampler(s), expected 0");
        }
        if (vs.inputs().size() != 2) {
            throw new IllegalStateException("vertex shader declares " + vs.inputs().size()
                    + " input(s), SdlGpuMesh supplies 2 (position, uv): " + vs.describe());
        }
        SdlShaderCross.InputVar position = vs.inputs().get(0);
        SdlShaderCross.InputVar uv = vs.inputs().get(1);
        if (position.location() != SdlGpuMesh.ATTRIB_POSITION || !position.isFloatVector(3)) {
            throw new IllegalStateException("input 0 is not a float3 at location "
                    + SdlGpuMesh.ATTRIB_POSITION + ": " + position);
        }
        if (uv.location() != SdlGpuMesh.ATTRIB_UV || !uv.isFloatVector(2)) {
            throw new IllegalStateException("input 1 is not a float2 at location "
                    + SdlGpuMesh.ATTRIB_UV + ": " + uv);
        }

        SdlShaderCross.Reflection fs = fragment.reflection();
        if (fs.numSamplers() != 1) {
            throw new IllegalStateException("fragment shader declares " + fs.numSamplers()
                    + " sampler(s), the checkerboard needs 1");
        }
        if (fs.numUniformBuffers() != 0) {
            throw new IllegalStateException("fragment shader declares "
                    + fs.numUniformBuffers() + " uniform buffer(s), expected 0");
        }
    }

    /** Writes the cross-compiled MSL next to the build output, for reading. */
    private static void dumpMsl(SdlGpuShaderCompiler compiler,
                                SdlGpuShaderCompiler.Compiled vertex,
                                SdlGpuShaderCompiler.Compiled fragment) throws Throwable {
        try {
            Files.createDirectories(OUTPUT_DIR);
            Path vert = OUTPUT_DIR.resolve("cube.vert.metal");
            Path frag = OUTPUT_DIR.resolve("cube.frag.metal");
            Files.writeString(vert, SdlGpuShaderCompiler.transpileMsl(vertex),
                    StandardCharsets.UTF_8);
            Files.writeString(frag, SdlGpuShaderCompiler.transpileMsl(fragment),
                    StandardCharsets.UTF_8);
            System.out.println("[Glsl] generated MSL written to " + vert + " and " + frag
                    + " (" + Files.size(vert) + " + " + Files.size(frag) + " bytes)");
        } catch (java.io.IOException e) {
            // Not being able to write the dump does not invalidate the render
            // check, so report it and carry on.
            System.err.println("[Glsl] could not write the MSL dump: " + e);
        }
    }

    /** Renders the cube through GLSL→SPIR-V→MSL shaders and returns the colours seen. */
    private static int[] render(SdlGpuDevice device, SdlGpuOffscreenTarget target,
                                SdlGpuShaderCompiler compiler,
                                SdlGpuShaderCompiler.Compiled vertex,
                                SdlGpuShaderCompiler.Compiled fragment) throws Throwable {
        // createShader adopts nothing: the renderer adopts the shaders, so the
        // scopes nest correctly (renderer first, then the shaders it holds).
        SdlGpuShader vs = compiler.createShader(device, vertex);
        SdlGpuShader fs;
        try {
            fs = compiler.createShader(device, fragment);
        } catch (Throwable t) {
            vs.close();
            throw t;
        }
        int[] colours;
        try (SdlGpuCubeRenderer renderer =
                     SdlGpuCubeRenderer.createFromShaders(device, target.format(), vs, fs);
             Arena arena = Arena.ofConfined()) {
            MemorySegment pixels = arena.allocate(target.byteSize());
            target.renderToRgba(clearColour(),
                    (pass, w, h) -> renderer.drawIntoPass(pass, w, h, PHASE), pixels);
            colours = SdlGpuPixels.distinctRgb(pixels, target.byteSize(), 4096);
        }
        System.out.println("[Glsl] GLSL -> SPIR-V -> MSL render: " + colours.length
                + " colours (" + SdlGpuPixels.describe(colours, 6) + ")");
        return colours;
    }

    /** Renders the same cube through the checked-in MSL and returns the colours seen. */
    private static int[] renderWithCheckedInMsl(SdlGpuDevice device,
                                                SdlGpuOffscreenTarget target) throws Throwable {
        int[] colours;
        try (SdlGpuCubeRenderer renderer = SdlGpuCubeRenderer.create(device, target.format());
             Arena arena = Arena.ofConfined()) {
            MemorySegment pixels = arena.allocate(target.byteSize());
            target.renderToRgba(clearColour(),
                    (pass, w, h) -> renderer.drawIntoPass(pass, w, h, PHASE), pixels);
            colours = SdlGpuPixels.distinctRgb(pixels, target.byteSize(), 4096);
        }
        System.out.println("[Glsl] hand-written MSL render:     " + colours.length
                + " colours (" + SdlGpuPixels.describe(colours, 6) + ")");
        return colours;
    }

    private static SdlGpuRenderPass.SdlFColor clearColour() {
        return new SdlGpuRenderPass.SdlFColor(
                SdlGpuCubeScene.CLEAR_R, SdlGpuCubeScene.CLEAR_G,
                SdlGpuCubeScene.CLEAR_B, SdlGpuCubeScene.CLEAR_A);
    }

    /**
     * The two paths must agree on which colours are on screen. Edges may differ
     * by a pixel — different compilers, same pipeline — so this compares the set
     * of colours, not a per-pixel diff.
     */
    private static void compareColours(int[] viaGlsl, int[] viaMsl) {
        int[] a = viaGlsl.clone();
        int[] b = viaMsl.clone();
        Arrays.sort(a);
        Arrays.sort(b);
        if (!Arrays.equals(a, b)) {
            throw new IllegalStateException(
                    "GLSL and MSL paths drew different colours: GLSL "
                            + SdlGpuPixels.describe(a, 8) + " vs MSL "
                            + SdlGpuPixels.describe(b, 8));
        }
        if (a.length < 3) {
            throw new IllegalStateException("both paths drew only " + a.length
                    + " colour(s) (" + SdlGpuPixels.describe(a, 6)
                    + "); the cube should produce sky, white and red");
        }
        System.out.println("[Glsl] PASSED — GLSL -> SPIR-V -> MSL renders the same "
                + a.length + " colours as the checked-in MSL ("
                + SdlGpuPixels.describe(a, 6) + ")");
    }
}
