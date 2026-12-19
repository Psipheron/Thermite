package dev.thermite;

import net.minecraft.client.Camera;

import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * The camera and matrices the game used for a world frame, copied out of
 * {@code LevelRenderer.renderLevel}'s arguments.
 *
 * <p>These are the values vanilla itself renders the world with, not a
 * reconstruction: the view matrix, the projection, and the camera position that
 * {@code ChunkSection} and {@code Globals} are filled from. Recomputing them from
 * the camera's yaw and pitch invites sign and handedness mistakes that look
 * plausible; reading them cannot get the convention wrong.
 *
 * <p>The mixin runs at the head of {@code LevelRenderer.renderLevel} on the render
 * thread, so a test that runs from a client tick reads the state of the last frame
 * the game drew.
 */
public final class FrameState {

    /**
     * One frame's worth of the state a section draw depends on.
     *
     * <p>{@code skyColour} is {@code renderLevel}'s own fog colour, which for the
     * overworld is the sky colour the frame was rendered under. A renderer with no
     * sky pass of its own clears to this; it is also the colour the frame's fog
     * fades geometry towards, so the two agree.
     */
    public record Frame(float[] view, float[] projection, float[] cullingProjection,
                 double cameraX, double cameraY, double cameraZ,
                 float yaw, float pitch, int windowWidth, int windowHeight,
                 float[] skyColour, String identified, java.util.List<Origin> visible) {}

    /** A section's origin in world blocks, which is what {@code ChunkPosition} takes. */
    public record Origin(int x, int y, int z) {}

    private static volatile Frame frame;

    private FrameState() {}

    public static Frame latest() {
        return frame;
    }

    /**
     * Called from the mixin. Which of the three matrices is which is decided from
     * their structure, not from the argument order: the view matrix is a pure
     * rotation (bottom row {@code 0,0,0,1}, orthonormal 3x3), a projection has a
     * bottom row of about {@code 0,0,-1,0}.
     *
     * <p>{@code RenderSystem.getModelViewMatrix()} is <em>not</em> a usable witness
     * here: {@code renderLevel} pushes the view onto the model-view stack after its
     * head, so at capture time the stack still holds the previous contents. That was
     * the first guess, and it would have silently returned the wrong matrix while
     * looking like a cross-check.
     */
    public static void capture(Camera camera, Matrix4f a, Matrix4f b, Matrix4f c,
                        int windowWidth, int windowHeight, float[] skyColour) {
        Matrix4f[] args = {a, b, c};
        Matrix4f view = null;
        float[] projection = null;
        float[] culling = null;
        StringBuilder notes = new StringBuilder();
        for (int i = 0; i < args.length; i++) {
            if (args[i] == null) {
                notes.append("arg").append(i).append("=null;");
                continue;
            }
            float[] m = toFloats(args[i]);
            if (isRotation(m)) {
                if (view == null) {
                    view = args[i];
                    notes.append("arg").append(i).append("=view(rotation);");
                } else {
                    notes.append("arg").append(i).append("=rotation(second);");
                }
            } else if (isProjection(m)) {
                if (projection == null) {
                    projection = m;
                    notes.append("arg").append(i).append("=projection;");
                } else if (culling == null) {
                    culling = m;
                    notes.append("arg").append(i).append("=cullingProjection;");
                }
            } else {
                notes.append("arg").append(i).append("=unclassified;");
            }
        }
        if (projection != null && windowHeight > 0) {
            // A symmetric perspective projection has m00/m11 = height/width.
            float aspect = projection[0] / projection[5];
            float expected = (float) windowHeight / windowWidth;
            notes.append("projection aspect ").append(String.format("%.4f", aspect))
                    .append(" vs window ").append(String.format("%.4f", expected));
            if (Math.abs(aspect - expected) > 1e-3f) {
                notes.append(" (differs: nausea/bob transform?);");
            } else {
                notes.append(";");
            }
        }
        Vector3f eye = camera == null ? null : new Vector3f((float) camera.position().x,
                (float) camera.position().y, (float) camera.position().z);
        java.util.List<Origin> visible = frame == null
                ? java.util.List.of() : frame.visible();
        frame = new Frame(view == null ? null : toFloats(view), projection, culling,
                eye == null ? 0 : eye.x, eye == null ? 0 : eye.y, eye == null ? 0 : eye.z,
                camera == null ? 0 : camera.yRot(), camera == null ? 0 : camera.xRot(),
                windowWidth, windowHeight, skyColour, notes.toString(), visible);
    }

    /**
     * Called from the mixin on {@code LevelRenderer.prepareChunkRenders}, with the
     * sections the game culled in for <em>this</em> frame. {@code renderLevel} runs
     * the cull itself, so its own entry point sees the previous frame's list; this
     * one runs where the list is read.
     */
    public static void captureVisible(java.util.List<Origin> origins) {
        Frame current = frame;
        if (current == null) {
            return;
        }
        frame = new Frame(current.view(), current.projection(), current.cullingProjection(),
                current.cameraX(), current.cameraY(), current.cameraZ(), current.yaw(),
                current.pitch(), current.windowWidth(), current.windowHeight(),
                current.skyColour(), current.identified(), java.util.List.copyOf(origins));
    }

    /** A rotation: last row {@code 0,0,0,1} and an orthonormal 3x3 block. */
    private static boolean isRotation(float[] m) {
        if (Math.abs(m[3]) > 1e-3f || Math.abs(m[7]) > 1e-3f
                || Math.abs(m[11]) > 1e-3f || Math.abs(m[15] - 1f) > 1e-3f) {
            return false;
        }
        for (int col = 0; col < 3; col++) {
            float x = m[col * 4];
            float y = m[col * 4 + 1];
            float z = m[col * 4 + 2];
            if (Math.abs(Math.sqrt(x * x + y * y + z * z) - 1f) > 1e-2f) {
                return false;
            }
        }
        return true;
    }

    /** A projection: the bottom row of the clip transform, {@code ~0,0,-1,0}. */
    private static boolean isProjection(float[] m) {
        return Math.abs(m[15]) < 0.05f && m[11] < -0.9f
                && Math.abs(m[3]) < 0.05f && Math.abs(m[7]) < 0.05f;
    }

    private static float[] toFloats(Matrix4f matrix) {
        float[] out = new float[16];
        // JOML fills column-major (m00, m01, m02, m03, m10, …), which is what GLSL's
        // mat4 constructor and std140 both expect — no transpose on the way out.
        matrix.get(out);
        return out;
    }
}
