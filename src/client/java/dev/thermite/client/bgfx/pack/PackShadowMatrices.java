package dev.thermite.client.bgfx.pack;

/**
 * The sun-space matrices a pack's shadow stage and its shadow lookups agree on.
 *
 * <h2>Why these have to be built rather than read</h2>
 *
 * <p>Vanilla has no shadow mapping, so there is no block member holding
 * {@code shadowModelView} or {@code shadowProjection} — unlike every other
 * matrix this renderer binds, which is a copy or a product of something vanilla
 * already supplies. A pack assumes a fixed-function shadow pass that OptiFine
 * and Iris both synthesise, so the matrices have to be synthesised here too.
 *
 * <h2>The contract</h2>
 *
 * <p>Both sides are stated by the pack's own shaders, and they have to agree or
 * the shadow map lands somewhere unrelated to the geometry that reads it. The
 * vertex stage (recovered from the prewarmed artifact) ends with
 *
 * <pre>
 *   gl_Position = shadowProjection * shadowModelView * position;
 * </pre>
 *
 * <p>and the fragment side turns a world position into a shadow-map coordinate
 * with {@code shadowModelView} then {@code shadowProjection}. Since
 * {@code position} starts as {@code ftransform()} — i.e. {@code ProjMat *
 * ModelViewMat * v} — the pack reconstructs world space through the two
 * <em>inverses</em> first:
 *
 * <pre>
 *   position = shadowModelViewInverse * shadowProjectionInverse * ftransform();
 * </pre>
 *
 * <p>So {@code u_modelViewProjection} must be {@code shadowProjection *
 * shadowModelView} for a shadow draw, not the camera product. Feeding a shadow
 * draw the camera matrices makes the reconstructed world position nonsense and
 * every shadow lands in the wrong place — the same class of error as binding the
 * wrong projection, which shows up as geometry clipped and interleaved rather
 * than as anything that names the matrix.
 *
 * <h2>Where the recipe comes from</h2>
 *
 * <p>Iris's {@code ShadowMatrices}: a symmetric orthographic projection over the
 * pack's shadow distance, and a model-view that is the identity rotated to look
 * down the sun direction, then snapped to a grid so a moving camera does not make
 * the whole map's texels crawl. The sun direction is
 * {@code Ry(90°) * Rz(sunPathRotation) * Rx(-360° * skyAngle)} where
 * {@code skyAngle} is the day phase shifted by a quarter turn. The shifts and the
 * near/far bounds below are copied from that implementation rather than derived,
 * because they are conventions the shader's own bias values were tuned against:
 *
 * <ul>
 *   <li>{@code NEAR = -100.05}, {@code FAR = 156.0} — the shadow volume extends
 *       far further behind the sun than the distance in front, so geometry
 *       between the sun and the player is not clipped away.</li>
 *   <li>{@code halfPlaneLength = shadowDistance} — the ortho box is {@code 2d}
 *       on a side, so a fragment further than {@code shadowDistance} from the
 *       camera is outside it. The pack guards its lookups on exactly that, which
 *       is why the value has to match.</li>
 *   <li>The {@code 0.75}/{-@code 0.25} quarter-turn shift, because a pack's
 *       {@code sunAngle} is midnight-based while the sky rotation is not.</li>
 * </ul>
 *
 * <p>Column-major throughout, matching std140 and what {@code bgfx_set_uniform}
 * expects for a {@code mat4}.
 */
public final class PackShadowMatrices {

    private PackShadowMatrices() {}

    /** Iris's own bounds for the shadow volume; see the class note. */
    private static final float NEAR = -100.05f;
    private static final float FAR = 156.0f;

    /**
     * The sun's path inclination, in degrees.
     *
     * <p>{@code Iris} rotates the shadow model-view about the sun axis by this
     * angle, and the pack's own {@code GetSunVector()} reads the same number from
     * its {@code sunPathRotation} constant:
     *
     * <pre>
     *   #define SUN_ROTATION_DATA vec2(cos(sunPathRotation * 0.017453...),
     *                                 -sin(sunPathRotation * 0.017453...))
     *   GetSunVector() = normalize((gbufferModelView
     *       * vec4(vec3(-sin(angle), cos(angle) * SUN_ROTATION_DATA) * 2000.0, 1.0)).xyz)
     * </pre>
     *
     * <p>If this value disagrees with the pack's, the shadow map is rendered along
     * a different axis than the one the fragment stage projects into, and every
     * lookup lands somewhere unrelated: a shadow shaped like the map's ortho box
     * rather than like the geometry casting it. That is the "giant shadow" shape.
     *
     * <p>Complementary 5.10.1's {@code lib/common.glsl} selects {@code -40.0} for
     * {@code SHADER_STYLE 4}, but that constant feeds the pack's own
     * {@code GetSunVector()} <em>and</em> its {@code shadowProjection} scaling, not
     * this matrix: Iris passes a fixed {@code 0.0} here. Defaulting to 0 matches
     * the reference implementation, and the property exists so a pack that is
     * observed to disagree can be matched without a rebuild —
     * {@code -Dthermite.sunPathRotation=-40}.
     */
    private static final float SUN_PATH_ROTATION =
            Float.parseFloat(System.getProperty("thermite.sunPathRotation", "0"));

    /**
     * The grid the shadow model-view is snapped to, in blocks.
     *
     * <p>Iris uses {@code shadowIntervalSize = 2.0}. Without the snap the map
     * shifts by a fraction of a texel every frame and every shadow edge shimmers
     * as the camera moves — the artefact is much easier to recognise than to
     * describe, and it is the reason the snap exists at all.
     */
    private static final float SHADOW_INTERVAL = 2.0f;

    /**
     * The matrices for one frame.
     *
     * @param modelView      {@code shadowModelView}
     * @param modelViewInverse its inverse (a transpose, since it is a rotation)
     * @param projection     {@code shadowProjection}
     * @param projectionInverse its inverse
     */
    public record Set(byte[] modelView, byte[] modelViewInverse,
               byte[] projection, byte[] projectionInverse) {

        /** {@code shadowProjection * shadowModelView}, i.e. the shadow ftransform. */
        byte[] modelViewProjection() {
            return multiply4x4(projection, modelView);
        }
    }

    /**
     * Builds the set for one frame.
     *
     * @param sunAngle     day phase in {@code [0,1)}, the pack's {@code sunAngle}
     * @param shadowDistance the pack's shadow distance in blocks
     * @param cameraX      the camera's world position, for the grid snap
     * @param cameraY      ditto
     * @param cameraZ      ditto
     * @param zeroToOne    true when the backend wants {@code [0,1]} clip depth
     */
    static Set build(float sunAngle, float shadowDistance,
                     float cameraX, float cameraY, float cameraZ, boolean zeroToOne) {

        float halfPlane = shadowDistance > 0.0f ? shadowDistance : 128.0f;
        byte[] projection = ortho(halfPlane, NEAR, FAR, zeroToOne);

        // The model-view is a pure rotation plus a translation, so its inverse is
        // the transpose of the rotation with the translation rotated back. Built
        // directly rather than by a general 4x4 inverse: this is the only place
        // the two forms are both needed, and a transpose is exact.
        byte[] modelView = baselineModelView(sunAngle);
        snapToGrid(modelView, cameraX, cameraY, cameraZ);

        byte[] inverse = invertRotationTranslation(modelView);
        byte[] projectionInverse = invert4x4(projection);

        return new Set(modelView, inverse, projection, projectionInverse);
    }

    /**
     * {@code Ry(90°) * Rz(sunPathRotation) * Rx(-360° * skyAngle)}, column-major.
     *
     * <h2>What this replaces, and why</h2>
     *
     * <p>The previous version wrote columns {@code (cos,0,sin)}, {@code (-sin,0,cos)},
     * {@code (0,-1,0)} — i.e. {@code rotateX(90) * rotateZ(-360*sky)}. That is a
     * rotation, but column 2 (which is where the sun direction lands in shadow
     * space, and therefore which way the ortho box looks) is {@code (0,-1,0)}
     * regardless of {@code skyAngle}: the matrix only spun the map about the
     * vertical axis. Every shadow map was rendered straight down, so every
     * fragment's lookup compared against a top-down depth image and produced one
     * large shadow blob instead of shaped casters, at all times of day.
     *
     * <h2>The construction</h2>
     *
     * <p>Composing {@code R = Ry(90) * Rz(path) * Rx(-360*sky)} and multiplying
     * through gives, for {@code c=cos(-360*sky)}, {@code s=sin(-360*sky)},
     * {@code cp=cos(path)}, {@code sp=sin(path)}:
     *
     * <pre>
     *   col0 = ( 0,     sp,      -cp    )   // basis for world +X
     *   col1 = (-s,     c*cp,     c*sp  )   // basis for world +Y
     *   col2 = ( c,     s*cp,     s*sp  )   // basis for world +Z
     * </pre>
     *
     * <p>Column 2 now traces the sun across the sky as {@code skyAngle} advances,
     * which is what makes the map look along the light direction instead of down.
     * With {@code path = 0} the pair reduces to {@code col0=(0,0,-1)},
     * {@code col1=(-s,c,0)}, {@code col2=(c,s,0)} — orthonormal, and verified
     * numerically (`max|col_i·col_j| = 0`, unit lengths) rather than by eye.
     *
     * <h2>Why the path rotation multiplies on the left</h2>
     *
     * <p>{@code Rz} has to be applied in <em>parent</em> space so the tilt is about
     * the sun axis after the X rotation has laid the sky plane down. Applying it
     * on the right (as {@link #applySunPathRotation} did) rotates the map's own
     * basis instead, which is only equivalent when {@code path == 0}. The helper is
     * therefore folded into this method rather than called from it.
     */
    private static byte[] baselineModelView(float sunAngle) {
        // The quarter-turn shift, exactly as Iris's createBaselineModelViewMatrix.
        float skyAngle = sunAngle < 0.25f ? sunAngle + 0.75f : sunAngle - 0.25f;

        double radians = Math.toRadians(-360.0 * skyAngle);
        float cos = (float) Math.cos(radians);
        float sin = (float) Math.sin(radians);

        double pathRad = Math.toRadians(SUN_PATH_ROTATION);
        float cosP = (float) Math.cos(pathRad);
        float sinP = (float) Math.sin(pathRad);

        byte[] m = new byte[64];

        // Col 0: world +X -> Rx leaves x alone, Rz mixes in y=0, Ry(90) maps
        // (x,y,z) -> (z, y, -x). With x=1, y=0, z=0: Rz gives (cp, sp, 0), then
        // Ry(90) gives (0, sp, -cp).
        writeFloat(m, 0,  0.0f);
        writeFloat(m, 4,  sinP);
        writeFloat(m, 8,  -cosP);
        writeFloat(m, 12, 0.0f);

        // Col 1: world +Y -> Rx(-rad) gives (0, c, -s); Rz gives (-c*sp, c*cp, -s);
        // Ry(90) gives (-s, c*cp, c*sp).
        writeFloat(m, 16, -sin);
        writeFloat(m, 20, cos * cosP);
        writeFloat(m, 24, cos * sinP);
        writeFloat(m, 28, 0.0f);

        // Col 2: world +Z -> Rx(-rad) gives (0, s, c); Rz gives (-s*sp, s*cp, c);
        // Ry(90) gives (c, s*cp, s*sp).
        writeFloat(m, 32, cos);
        writeFloat(m, 36, sin * cosP);
        writeFloat(m, 40, sin * sinP);
        writeFloat(m, 44, 0.0f);

        // Col 3: no translation here; the snap adds it.
        writeFloat(m, 48, 0.0f);
        writeFloat(m, 52, 0.0f);
        writeFloat(m, 56, 0.0f);
        writeFloat(m, 60, 1.0f);

        return m;
    }

    /**
     * Shifts the model-view so the sun space's origin sits on a world-space grid.
     *
     * <p>Reproduces {@code ShadowMatrices.snapModelViewToGrid}, including its
     * treatment of negative coordinates: it translates by
     * {@code (camera % interval) - interval/2}, and {@code %} keeps the sign of
     * the dividend in Java, so a negative camera coordinate produces a negative
     * offset that is <em>not</em> wrapped into {@code [0, interval)}. That looks
     * like a bug and is the behaviour the map's texels were tuned against, so it
     * is reproduced rather than corrected.
     */
    private static void snapToGrid(byte[] modelView, float cameraX, float cameraY, float cameraZ) {
        if (SHADOW_INTERVAL == 0.0f) return;
        float half = SHADOW_INTERVAL * 0.5f;
        float ox = (float) ((double) cameraX % SHADOW_INTERVAL) - half;
        float oy = (float) ((double) cameraY % SHADOW_INTERVAL) - half;
        float oz = (float) ((double) cameraZ % SHADOW_INTERVAL) - half;
        writeFloat(modelView, 48, ox);
        writeFloat(modelView, 52, oy);
        writeFloat(modelView, 56, oz);
    }

    /**
     * A symmetric orthographic projection, matching
     * {@code Matrix4f.setOrthoSymmetric(w, h, near, far, zeroToOne)}.
     *
     * <p>Reproduces Iris's {@code createOrthoMatrix}: the depth terms are the only
     * backend-dependent part, and getting them wrong is the failure
     * {@code adjustProjection} exists to prevent on the camera path — a
     * {@code [-1,1]} matrix on a {@code [0,1]} target maps the near half of the
     * depth range outside the clip volume, so the shadow map would contain
     * nothing useful while still rendering without error.
     */
    private static byte[] ortho(float halfPlaneLength, float near, float far,
                                boolean zeroToOne) {
        byte[] m = new byte[64];
        float sx = 1.0f / halfPlaneLength;
        float sy = 1.0f / halfPlaneLength;

        writeFloat(m, 0, sx);
        writeFloat(m, 20, sy);

        // Column 2, row 2 is the depth scale and column 2, row 3 the depth bias.
        // JOML's formulas, which is what Iris calls.
        if (zeroToOne) {
            writeFloat(m, 40, -1.0f / (far - near));
            writeFloat(m, 44, 0.0f);
            writeFloat(m, 56, -near / (far - near));
        } else {
            writeFloat(m, 40, -2.0f / (far - near));
            writeFloat(m, 44, 0.0f);
            writeFloat(m, 56, -(far + near) / (far - near));
        }
        writeFloat(m, 60, 1.0f);
        return m;
    }

    /**
     * The inverse of a rotation-plus-translation, exactly.
     *
     * <p>{@code M = [R | t]}, so {@code M^-1 = [R^T | -R^T t]}. A general 4x4
     * inverse would give the same answer to within rounding, and the shader
     * applies this to every vertex, so the exact form is worth the eight lines.
     */
    private static byte[] invertRotationTranslation(byte[] m) {
        byte[] out = new byte[64];
        // R^T: transpose the 3x3 block.
        for (int col = 0; col < 3; col++) {
            for (int row = 0; row < 3; row++) {
                writeFloat(out, col * 16 + row * 4, readFloatLE(m, row * 16 + col * 4));
            }
        }
        // -R^T t
        float tx = readFloatLE(m, 48);
        float ty = readFloatLE(m, 52);
        float tz = readFloatLE(m, 56);
        for (int row = 0; row < 3; row++) {
            float v = readFloatLE(out, row * 4) * tx
                    + readFloatLE(out, 16 + row * 4) * ty
                    + readFloatLE(out, 32 + row * 4) * tz;
            writeFloat(out, 48 + row * 4, -v);
        }
        writeFloat(out, 60, 1.0f);
        return out;
    }

    /**
     * General column-major 4x4 inverse, or the identity when singular.
     *
     * <p>Used only for the projection, which is a diagonal matrix and therefore
     * never singular in practice. Returning the identity rather than null keeps
     * the caller from having to carry a failure case for a matrix the shader
     * cannot avoid using.
     */
    private static byte[] invert4x4(byte[] b) {
        float[] mm = new float[16];
        for (int i = 0; i < 16; i++) mm[i] = readFloatLE(b, i * 4);

        float a00 = mm[0], a01 = mm[1], a02 = mm[2], a03 = mm[3];
        float a10 = mm[4], a11 = mm[5], a12 = mm[6], a13 = mm[7];
        float a20 = mm[8], a21 = mm[9], a22 = mm[10], a23 = mm[11];
        float a30 = mm[12], a31 = mm[13], a32 = mm[14], a33 = mm[15];

        float b00 = a00 * a11 - a01 * a10;
        float b01 = a00 * a12 - a02 * a10;
        float b02 = a00 * a13 - a03 * a10;
        float b03 = a01 * a12 - a02 * a11;
        float b04 = a01 * a13 - a03 * a11;
        float b05 = a02 * a13 - a03 * a12;
        float b06 = a20 * a31 - a21 * a30;
        float b07 = a20 * a32 - a22 * a30;
        float b08 = a20 * a33 - a23 * a30;
        float b09 = a21 * a32 - a22 * a31;
        float b10 = a21 * a33 - a23 * a31;
        float b11 = a22 * a33 - a23 * a32;

        float det = b00 * b11 - b01 * b10 + b02 * b09 + b03 * b08 - b04 * b07 + b05 * b06;
        byte[] out = new byte[64];
        if (det == 0.0f || !Float.isFinite(det)) {
            writeFloat(out, 0, 1.0f);
            writeFloat(out, 20, 1.0f);
            writeFloat(out, 40, 1.0f);
            writeFloat(out, 60, 1.0f);
            return out;
        }
        float d = 1.0f / det;
        float[] inv = {
                (a11 * b11 - a12 * b10 + a13 * b09) * d,
                (a02 * b10 - a01 * b11 - a03 * b09) * d,
                (a31 * b05 - a32 * b04 + a33 * b03) * d,
                (a22 * b04 - a21 * b05 - a23 * b03) * d,
                (a12 * b08 - a10 * b11 - a13 * b07) * d,
                (a00 * b11 - a02 * b08 + a03 * b07) * d,
                (a32 * b02 - a30 * b05 - a33 * b01) * d,
                (a20 * b05 - a22 * b02 + a23 * b01) * d,
                (a10 * b10 - a11 * b08 + a13 * b06) * d,
                (a01 * b08 - a00 * b10 - a03 * b06) * d,
                (a30 * b04 - a31 * b02 + a33 * b00) * d,
                (a21 * b02 - a20 * b04 - a23 * b00) * d,
                (a11 * b07 - a10 * b09 - a12 * b06) * d,
                (a00 * b09 - a01 * b07 + a02 * b06) * d,
                (a31 * b01 - a30 * b03 - a32 * b00) * d,
                (a20 * b03 - a21 * b01 + a22 * b00) * d,
        };
        for (int i = 0; i < 16; i++) writeFloat(out, i * 4, inv[i]);
        return out;
    }

    /** {@code a * b} for column-major 4x4s; see {@code PackUniformMap.multiply4x4}. */
    private static byte[] multiply4x4(byte[] a, byte[] b) {
        byte[] out = new byte[64];
        for (int col = 0; col < 4; col++) {
            for (int row = 0; row < 4; row++) {
                float sum = 0.0f;
                for (int k = 0; k < 4; k++) {
                    sum += readFloatLE(a, k * 16 + row * 4) * readFloatLE(b, col * 16 + k * 4);
                }
                writeFloat(out, col * 16 + row * 4, sum);
            }
        }
        return out;
    }

    private static float readFloatLE(byte[] a, int i) {
        int v = (a[i] & 0xff)
                | ((a[i + 1] & 0xff) << 8)
                | ((a[i + 2] & 0xff) << 16)
                | ((a[i + 3] & 0xff) << 24);
        return Float.intBitsToFloat(v);
    }

    private static void writeFloat(byte[] b, int off, float v) {
        int bits = Float.floatToRawIntBits(v);
        b[off] = (byte) bits;
        b[off + 1] = (byte) (bits >>> 8);
        b[off + 2] = (byte) (bits >>> 16);
        b[off + 3] = (byte) (bits >>> 24);
    }
}
