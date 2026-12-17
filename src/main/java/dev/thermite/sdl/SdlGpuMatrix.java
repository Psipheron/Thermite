package dev.thermite.sdl;

/**
 * Column-major 4×4 matrix math for the SDL_GPU renderer.
 *
 * <p><b>Storage convention.</b> Every matrix is a {@code float[16]} in
 * column-major order, matching MSL's {@code float4x4} layout and SDL_GPU's
 * uniform-buffer expectations:
 *
 * <pre>
 * m[col * 4 + row] == M[row][col]
 * </pre>
 *
 * <p>So column 0 occupies {@code m[0..3]}, column 1 {@code m[4..7]}, and the
 * translation of an affine transform lives in the last <em>column</em> —
 * {@code m[12], m[13], m[14]} — not {@code m[3], m[7], m[11]}. Getting that
 * backwards silently moves the translation into the homogeneous W and
 * destroys the perspective divide; see {@link #view} for the details.
 *
 * <p><b>Composition order.</b> Metal post-multiplies a matrix onto a column
 * vector, so {@code out_clip = MVP * in_pos} means the right-most factor is
 * the model transform and the left-most is the projection. Compose as
 * {@code perspective × view × model}.
 *
 * <p>All builders allocate a fresh {@code float[16]} (caller-owned).
 * {@link #multiplyInto} writes into a caller-supplied array so per-frame
 * composition can avoid churn.
 */
public final class SdlGpuMatrix {

    private SdlGpuMatrix() {}

    // ── Builders ───────────────────────────────────────────────────────────

    /** The 4×4 identity matrix. */
    public static float[] identity() {
        float[] m = new float[16];
        m[0] = 1f;
        m[5] = 1f;
        m[10] = 1f;
        m[15] = 1f;
        return m;
    }

    /**
     * Right-handed perspective projection mapping to Metal's NDC depth
     * range {@code [0, 1]}.
     *
     * <pre>
     * P = [ f/aspect   0     0                    0                     ]
     *     [ 0          f     0                    0                     ]
     *     [ 0          0     far/(near-far)       near*far/(near-far)   ]
     *     [ 0          0    -1                    0                     ]
     *
     * where f = 1 / tan(fovy / 2)
     * </pre>
     *
     * @param fovyRad vertical field of view in radians
     * @param aspect  width / height of the viewport (must be non-zero)
     * @param near    near clip distance (must be &gt; 0)
     * @param far     far clip distance (must be &gt; near)
     */
    public static float[] perspective(float fovyRad, float aspect, float near, float far) {
        float f = (float) (1.0 / Math.tan(fovyRad * 0.5));
        float[] m = new float[16];
        m[0 * 4 + 0] = f / aspect;                     // P[0][0]
        m[1 * 4 + 1] = f;                              // P[1][1]
        m[2 * 4 + 2] = far / (near - far);             // P[2][2]
        m[2 * 4 + 3] = -1f;                            // P[3][2] perspective divide
        m[3 * 4 + 2] = (near * far) / (near - far);    // P[2][3] depth translation
        return m;
    }

    /**
     * View matrix for a camera at {@code (eyeX, eyeY, eyeZ)} looking at the
     * origin with up = +Y. Maps world space so the camera sits at the origin
     * looking down -Z, which is Metal's convention.
     *
     * <pre>
     * V = [ 1  0  0  -eyeX ]
     *     [ 0  1  0  -eyeY ]
     *     [ 0  0  1  -eyeZ ]
     *     [ 0  0  0   1    ]
     * </pre>
     *
     * <p>The translation is written to {@code m[12..14]} (last column).
     * Writing it to {@code m[3], m[7], m[11]} instead would make
     * {@code V * pos} produce {@code (x, y, z, z - eyeZ)} — the eye
     * offset lands in W instead of Z, which then combines with the
     * perspective matrix's {@code -1} entry to yield a negative
     * {@code clip.w} and sign-flipped NDC.
     */
    public static float[] view(float eyeX, float eyeY, float eyeZ) {
        float[] m = new float[16];
        m[0 * 4 + 0] = 1f;
        m[1 * 4 + 1] = 1f;
        m[2 * 4 + 2] = 1f;
        m[3 * 4 + 3] = 1f;
        m[3 * 4 + 0] = -eyeX;
        m[3 * 4 + 1] = -eyeY;
        m[3 * 4 + 2] = -eyeZ;
        return m;
    }

    /**
     * Translation matrix by {@code (x, y, z)}.
     *
     * <pre>
     * T = [ 1 0 0  x ]
     *     [ 0 1 0  y ]
     *     [ 0 0 1  z ]
     *     [ 0 0 0  1 ]
     * </pre>
     */
    public static float[] translation(float x, float y, float z) {
        float[] m = identity();
        m[3 * 4 + 0] = x;
        m[3 * 4 + 1] = y;
        m[3 * 4 + 2] = z;
        return m;
    }

    /**
     * Rotation around +Y by {@code thetaRad}, right-handed.
     *
     * <pre>
     * R = [ cos θ   0   sin θ   0 ]
     *     [ 0       1   0       0 ]
     *     [ -sin θ  0   cos θ   0 ]
     *     [ 0       0   0       1 ]
     * </pre>
     */
    public static float[] rotationY(float thetaRad) {
        float c = (float) Math.cos(thetaRad);
        float s = (float) Math.sin(thetaRad);
        float[] m = identity();
        m[0 * 4 + 0] = c;      // R[0][0] = m[0]
        m[0 * 4 + 2] = -s;     // R[2][0] = m[2]   (-sin on the bottom-left)
        m[2 * 4 + 0] = s;      // R[0][2] = m[8]   (+sin on the top-right)
        m[2 * 4 + 2] = c;      // R[2][2] = m[10]
        return m;
    }

    /**
     * Rotation around +X by {@code thetaRad}, right-handed.
     *
     * <pre>
     * R = [ 1   0       0       0 ]
     *     [ 0   cos θ  -sin θ    0 ]
     *     [ 0   sin θ   cos θ    0 ]
     *     [ 0   0       0        1 ]
     * </pre>
     */
    public static float[] rotationX(float thetaRad) {
        float c = (float) Math.cos(thetaRad);
        float s = (float) Math.sin(thetaRad);
        float[] m = identity();
        m[1 * 4 + 1] = c;      // R[1][1]
        m[2 * 4 + 1] = -s;     // R[1][2]
        m[1 * 4 + 2] = s;      // R[2][1]
        m[2 * 4 + 2] = c;      // R[2][2]
        return m;
    }

    /**
     * Rotation around +Z by {@code thetaRad}, right-handed.
     *
     * <pre>
     * R = [ cos θ  -sin θ   0   0 ]
     *     [ sin θ   cos θ   0   0 ]
     *     [ 0       0       1   0 ]
     *     [ 0       0       0   1 ]
     * </pre>
     */
    public static float[] rotationZ(float thetaRad) {
        float c = (float) Math.cos(thetaRad);
        float s = (float) Math.sin(thetaRad);
        float[] m = identity();
        m[0 * 4 + 0] = c;      // R[0][0]
        m[1 * 4 + 0] = -s;     // R[0][1]
        m[0 * 4 + 1] = s;      // R[1][0]
        m[1 * 4 + 1] = c;      // R[1][1]
        return m;
    }

    /** Uniform scale matrix. */
    public static float[] scale(float s) {
        return scale(s, s, s);
    }

    /** Non-uniform scale matrix. */
    public static float[] scale(float x, float y, float z) {
        float[] m = identity();
        m[0 * 4 + 0] = x;
        m[1 * 4 + 1] = y;
        m[2 * 4 + 2] = z;
        return m;
    }

    // ── Composition ────────────────────────────────────────────────────────

    /**
     * Column-major matrix product {@code a × b}, returning a fresh array.
     * Equivalent to {@code multiplyInto(a, b, new float[16])}.
     */
    public static float[] multiply(float[] a, float[] b) {
        float[] out = new float[16];
        multiplyInto(a, b, out);
        return out;
    }

    /**
     * Column-major matrix product {@code out = a × b}.
     *
     * <p>{@code out} must not alias either input. The per-element form is
     * {@code out[col][row] = sum over k of a[k][row] * b[col][k]}, which in
     * flat column-major storage is
     * {@code out[col*4 + row] = sum a[k*4 + row] * b[col*4 + k]}.
     */
    public static void multiplyInto(float[] a, float[] b, float[] out) {
        if (out == a || out == b) {
            throw new IllegalArgumentException("out must not alias an input");
        }
        for (int col = 0; col < 4; col++) {
            for (int row = 0; row < 4; row++) {
                float sum = 0f;
                for (int k = 0; k < 4; k++) {
                    sum += a[k * 4 + row] * b[col * 4 + k];
                }
                out[col * 4 + row] = sum;
            }
        }
    }

    // ── Vector transforms ──────────────────────────────────────────────────

    /**
     * Transforms the point {@code (x, y, z)} by {@code m}, treating it as a
     * homogeneous vector {@code (x, y, z, 1)}. Returns the four clip-space
     * components {@code {x, y, z, w}} — no perspective divide is performed,
     * so callers can inspect {@code w} for visibility tests.
     */
    public static float[] transformPoint(float[] m, float x, float y, float z) {
        float[] out = new float[4];
        for (int i = 0; i < 4; i++) {
            out[i] = m[0 * 4 + i] * x
                   + m[1 * 4 + i] * y
                   + m[2 * 4 + i] * z
                   + m[3 * 4 + i];
        }
        return out;
    }

    /**
     * Transforms {@code (x, y, z)} by {@code m} and performs the perspective
     * divide, returning NDC {@code {x, y, z}}. A point is inside the
     * viewport when x and y are in {@code [-1, 1]} and z is in {@code [0, 1]}
     * (Metal's depth convention).
     *
     * @throws ArithmeticException if {@code w} is zero — the point is on the
     *                             camera plane and has no projection
     */
    public static float[] transformPointToNdc(float[] m, float x, float y, float z) {
        float[] clip = transformPoint(m, x, y, z);
        if (clip[3] == 0f) {
            throw new ArithmeticException("point projects to w=0 (on the camera plane)");
        }
        float invW = 1f / clip[3];
        return new float[] {clip[0] * invW, clip[1] * invW, clip[2] * invW};
    }
}
