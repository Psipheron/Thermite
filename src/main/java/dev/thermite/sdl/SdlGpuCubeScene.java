package dev.thermite.sdl;

/**
 * The rotating textured cube used by every Thermite test scene.
 *
 * <p>Pure data and shader source — no SDL types, no GPU handles. Keeping it
 * free of SDL means the geometry can be checked (projected, counted, unit
 * tested) without a device, and every backend that wants "a cube to prove the
 * pipeline works" shares one definition instead of drifting copies.
 *
 * <p>Used by both the standalone {@link SdlGpuSmokeTest} and the in-game
 * window demo, so a rendering difference between the two is a difference in
 * the window/swapchain layer — which is exactly what those tests are for.
 */
public final class SdlGpuCubeScene {

    private SdlGpuCubeScene() {}

    /** Clear colour: sky blue, chosen so the white/red checkerboard contrasts. */
    public static final float CLEAR_R = 0.4f;
    public static final float CLEAR_G = 0.6f;
    public static final float CLEAR_B = 0.9f;
    public static final float CLEAR_A = 1.0f;

    /** Edge length of the checkerboard texture, in texels. */
    public static final int CHECKERBOARD_SIZE = 8;

    /**
     * Twenty-four vertices: four per face, six faces. Each corner of a cube
     * belongs to three faces, and each face needs its own UV mapping, so the
     * corners cannot be shared. Layout per vertex is {@code (x, y, z, u, v)}.
     *
     * <p>UVs are face-aligned projections of the cube's local axes:
     * <ul>
     *   <li>+Z: {@code u=(x+1)/2, v=(y+1)/2}</li>
     *   <li>-Z: {@code u=(1-x)/2, v=(y+1)/2} (x mirrored)</li>
     *   <li>+X: {@code u=(1-z)/2, v=(y+1)/2} (z mirrored)</li>
     *   <li>-X: {@code u=(z+1)/2, v=(y+1)/2}</li>
     *   <li>+Y: {@code u=(x+1)/2, v=(z+1)/2}</li>
     *   <li>-Y: {@code u=(x+1)/2, v=(1-z)/2} (z mirrored)</li>
     * </ul>
     */
    public static final float[] VERTICES = {
            // +Z face (front) — BL, TL, TR, BR
            /*  0 */ -1f, -1f, +1f,  0f, 0f,
            /*  1 */ -1f, +1f, +1f,  0f, 1f,
            /*  2 */ +1f, +1f, +1f,  1f, 1f,
            /*  3 */ +1f, -1f, +1f,  1f, 0f,
            // -Z face (back) — BR, TR, TL, BL
            /*  4 */ +1f, -1f, -1f,  0f, 0f,
            /*  5 */ +1f, +1f, -1f,  0f, 1f,
            /*  6 */ -1f, +1f, -1f,  1f, 1f,
            /*  7 */ -1f, -1f, -1f,  1f, 0f,
            // +X face (right) — BL, TL, TR, BR
            /*  8 */ +1f, -1f, +1f,  0f, 0f,
            /*  9 */ +1f, +1f, +1f,  0f, 1f,
            /* 10 */ +1f, +1f, -1f,  1f, 1f,
            /* 11 */ +1f, -1f, -1f,  1f, 0f,
            // -X face (left) — BR, TR, TL, BL
            /* 12 */ -1f, -1f, -1f,  0f, 0f,
            /* 13 */ -1f, +1f, -1f,  0f, 1f,
            /* 14 */ -1f, +1f, +1f,  1f, 1f,
            /* 15 */ -1f, -1f, +1f,  1f, 0f,
            // +Y face (top) — BL, TL, TR, BR
            /* 16 */ -1f, +1f, +1f,  0f, 0f,
            /* 17 */ -1f, +1f, -1f,  0f, 1f,
            /* 18 */ +1f, +1f, -1f,  1f, 1f,
            /* 19 */ +1f, +1f, +1f,  1f, 0f,
            // -Y face (bottom) — BL, TL, TR, BR
            /* 20 */ -1f, -1f, -1f,  0f, 0f,
            /* 21 */ -1f, -1f, +1f,  0f, 1f,
            /* 22 */ +1f, -1f, +1f,  1f, 1f,
            /* 23 */ +1f, -1f, -1f,  1f, 0f,
    };

    /**
     * Twelve triangles, all wound CCW when viewed from outside the cube.
     * The CCW order on each face is BL → BR → TR → TL; winding them
     * BL → TL → TR instead (clockwise) points every normal into the cube,
     * and CULLMODE_BACK then discards every face — the cube appears
     * inside-out or vanishes entirely.
     */
    public static final short[] INDICES = {
            // +Z: BL,TL,TR,BR = 0,1,2,3
            0, 3, 2,   0, 2, 1,
            // -Z: BR,TR,TL,BL = 4,5,6,7
            4, 7, 6,   4, 6, 5,
            // +X: BL,TL,TR,BR = 8,9,10,11
            8, 11, 10,   8, 10, 9,
            // -X: BR,TR,TL,BL = 12,13,14,15
            12, 15, 14,   12, 14, 13,
            // +Y: BL,TL,TR,BR = 16,17,18,19
            16, 17, 18,   16, 18, 19,
            // -Y: BL,TL,TR,BR = 20,21,22,23
            20, 23, 22,   20, 22, 21,
    };

    /** The cube's eight distinct corners, for projection sanity checks. */
    public static final float[][] CORNERS = {
            {-1, -1, -1}, {-1, -1, +1}, {-1, +1, -1}, {-1, +1, +1},
            {+1, -1, -1}, {+1, -1, +1}, {+1, +1, -1}, {+1, +1, +1},
    };

    /**
     * Vertex shader: transform position by the pushed MVP, forward UV.
     *
     * <p>MSL puts {@code float4x4} in the {@code metal::} namespace, and
     * SDL_GPU feeds the source to MTLLibrary which requires the qualified
     * name. The same {@code VOut} struct must be declared identically in
     * both stages — SDL_GPU requires the fragment {@code [[stage_in]]}
     * type to match the vertex return type exactly.
     */
    public static final String VERTEX_MSL =
            "struct VIn { float3 pos [[attribute(0)]];\n"
          + "             float2 uv  [[attribute(1)]]; };\n"
          + "struct VOut { float4 pos [[position]];\n"
          + "              float2 uv; };\n"
          + "vertex VOut vsMain(VIn in [[stage_in]],\n"
          + "                   constant metal::float4x4& mvp [[buffer(0)]]) {\n"
          + "  VOut out;\n"
          + "  out.pos = mvp * float4(in.pos, 1);\n"
          + "  out.uv = in.uv;\n"
          + "  return out;\n"
          + "}\n";

    /** Fragment shader: sample the bound checkerboard at the forwarded UV. */
    public static final String FRAGMENT_MSL =
            "struct VOut { float4 pos [[position]];\n"
          + "              float2 uv; };\n"
          + "fragment float4 fsMain(VOut in [[stage_in]],\n"
          + "                      metal::texture2d<float> tex [[texture(0)]],\n"
          + "                      metal::sampler s [[sampler(0)]]) {\n"
          + "  return tex.sample(s, in.uv);\n"
          + "}\n";

    /**
     * GLSL twin of {@link #VERTEX_MSL}: the same transform, written in the
     * language Minecraft's shaders are written in.
     *
     * <p>Compiled at runtime by {@link SdlGpuShaderCompiler} — shaderc to
     * SPIR-V, SDL_shadercross to the device's shader language — so this text
     * never reaches SDL_GPU directly. Deliberately minimal GLSL 450: an
     * explicit {@code layout(location = N)} per attribute (which shaderc's
     * auto-mapping would otherwise be free to renumber) and the descriptor
     * sets SDL_GPU requires — set 1 for the uniform buffer, set 2 for the
     * sampler, which land at MSL {@code buffer(0)} and {@code texture(0)}
     * respectively. Vanilla Minecraft GLSL names neither, which is exactly why
     * a preparation pass will have to add them.
     *
     * <p>If this and {@link #VERTEX_MSL} ever disagree the two paths render
     * different pictures, which is why {@code SdlGpuGlslPipelineTest} renders
     * through both and compares the pixels.
     */
    public static final String VERTEX_GLSL =
            "#version 450 core\n"
          + "layout(location = 0) in vec3 a_position;\n"
          + "layout(location = 1) in vec2 a_uv;\n"
          + "layout(location = 0) out vec2 v_uv;\n"
          + "layout(set = 1, binding = 0) uniform Mvp { mat4 mvp; };\n"
          + "void main() {\n"
          + "  gl_Position = mvp * vec4(a_position, 1.0);\n"
          + "  v_uv = a_uv;\n"
          + "}\n";

    /** GLSL twin of {@link #FRAGMENT_MSL}: sample the checkerboard at the forwarded UV. */
    public static final String FRAGMENT_GLSL =
            "#version 450 core\n"
          + "layout(location = 0) in vec2 v_uv;\n"
          + "layout(location = 0) out vec4 fragColor;\n"
          + "layout(set = 2, binding = 0) uniform sampler2D u_texture;\n"
          + "void main() {\n"
          + "  fragColor = texture(u_texture, v_uv);\n"
          + "}\n";

    /** Vertex-input description matching {@link #VERTICES}. */
    public static SdlGpuGraphicsPipeline.VertexInputDescription vertexInputDescription() {
        return SdlGpuMesh.vertexInputDescription();
    }

    /**
     * Generates the white/red checkerboard as tightly-packed RGBA8. White
     * cells are fully opaque; red cells are a warm red so the pattern reads
     * clearly against the sky-blue clear.
     */
    public static byte[] checkerboardRgba() {
        final int size = CHECKERBOARD_SIZE;
        byte[] rgba = new byte[size * size * 4];
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                int i = (y * size + x) * 4;
                boolean white = ((x + y) & 1) == 0;
                rgba[i + 0] = white ? (byte) 0xFF : (byte) 0xE0; // R
                rgba[i + 1] = white ? (byte) 0xFF : (byte) 0x10; // G
                rgba[i + 2] = white ? (byte) 0xFF : (byte) 0x10; // B
                rgba[i + 3] = (byte) 0xFF;                       // A
            }
        }
        return rgba;
    }

    /**
     * Builds the MVP for a frame at {@code phase} in {@code [0,1)}: fixed
     * camera at z=4 looking at the origin, cube spinning about Y, one full
     * turn per unit of {@code phase}.
     */
    public static float[] mvp(float aspect, double phase) {
        return SdlGpuMatrix.multiply(
                SdlGpuMatrix.multiply(
                        SdlGpuMatrix.perspective((float) Math.toRadians(60.0), aspect, 0.1f, 100.0f),
                        SdlGpuMatrix.view(0f, 0f, 4f)),
                SdlGpuMatrix.rotationY((float) (phase * 2.0 * Math.PI)));
    }
}
