package dev.thermite.sdl;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import static dev.thermite.sdl.SdlNative.*;

/**
 * Measures what the offscreen render + readback path costs, so decisions about
 * it rest on numbers from this machine rather than on intuition.
 *
 * <p>The composite path (see {@link SdlGpuOffscreenTarget}) is the only way
 * SDL_GPU output can reach Minecraft's OpenGL frame today: SDL 3.4.14 has no API
 * to hand a native texture to another API, so the pixels come back through host
 * memory. Whether that is acceptable per frame depends on three costs, and this
 * benchmark reports them separately at three resolutions:
 *
 * <ul>
 *   <li><b>submit</b> — recording the passes and handing the command buffer to
 *       the driver. CPU-only, and the part a renderer must pay on the thread
 *       that draws.</li>
 *   <li><b>wait</b> — blocking on the fence and mapping the download buffer.
 *       This is the cost that stalls the render thread, and the one pipelining
 *       is meant to hide.</li>
 *   <li><b>copy</b> — moving the downloaded bytes into caller memory, the price
 *       of handing them to a GL uploader.</li>
 * </ul>
 *
 * <p>The last column is the point of the exercise: the same work with one frame
 * in flight, drained during the next frame. If that number is comfortably below
 * a 60 Hz frame budget, the composite path is viable as a per-frame diagnostic
 * and the GPU-sharing question becomes an optimisation rather than a blocker.
 *
 * <p>Run with {@code ./gradlew runOffscreenBenchmark}. Numbers are wall-clock
 * times measured around the calls, so they include any driver overhead; they
 * are not GPU timestamps.
 */
public final class SdlGpuOffscreenBenchmark {

    private static final int WARMUP_FRAMES = 10;
    private static final int MEASURED_FRAMES = 60;

    /** Width, height pairs to measure, smallest first. */
    private static final int[][] SIZES = {
            {320, 240},
            {1280, 720},
            {1920, 1080},
    };

    private SdlGpuOffscreenBenchmark() {}

    public static void main(String[] args) throws Throwable {
        // Same constraint as the readback test: the Metal driver is reached
        // through the video subsystem, but no window is ever created.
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
        int encoded = (int) SDL_GetVersion.invokeExact();
        int[] v = SdlNative.decodeVersion(encoded);
        System.out.println("[Benchmark] SDL " + v[0] + "." + v[1] + "." + v[2]
                + ", " + MEASURED_FRAMES + " measured frames after "
                + WARMUP_FRAMES + " warmup frames");
        try (SdlGpuDevice device = SdlGpuDevice.create()) {
            System.out.println("[Benchmark] driver=" + device.driver());
            System.out.printf("%-11s %9s %9s %9s %11s %12s%n",
                    "size", "submit", "wait+map", "copy", "sync total", "pipelined");
            for (int[] size : SIZES) {
                measure(device, size[0], size[1]);
            }
        }
    }

    private static void measure(SdlGpuDevice device, int width, int height) throws Throwable {
        try (SdlGpuOffscreenTarget target =
                     SdlGpuOffscreenTarget.create(device, width, height);
             SdlGpuCubeRenderer renderer = SdlGpuCubeRenderer.create(device, target.format());
             Arena arena = Arena.ofConfined()) {

            MemorySegment dst = arena.allocate(target.byteSize());
            SdlGpuRenderPass.SdlFColor clear = new SdlGpuRenderPass.SdlFColor(
                    SdlGpuCubeScene.CLEAR_R, SdlGpuCubeScene.CLEAR_G,
                    SdlGpuCubeScene.CLEAR_B, SdlGpuCubeScene.CLEAR_A);
            // A fixed phase, so each frame rasterizes the same amount of work.
            SdlGpuOffscreenTarget.SceneRenderer scene =
                    (pass, w, h) -> renderer.drawIntoPass(pass, w, h, 0.37);

            for (int i = 0; i < WARMUP_FRAMES; i++) {
                target.renderToRgba(clear, scene, dst);
            }

            // ── Synchronous: submit, wait, copy, every frame ──────────────
            long submitNs = 0;
            long waitNs = 0;
            long copyNs = 0;
            for (int i = 0; i < MEASURED_FRAMES; i++) {
                long t0 = System.nanoTime();
                SdlGpuOffscreenTarget.PendingFrame frame = target.submit(clear, scene);
                long t1 = System.nanoTime();

                long[] copy = new long[1];
                frame.readRgba((pixels, byteSize) -> {
                    long c0 = System.nanoTime();
                    MemorySegment.copy(pixels, 0, dst, 0, byteSize);
                    copy[0] += System.nanoTime() - c0;
                });
                long t2 = System.nanoTime();
                frame.close();

                submitNs += t1 - t0;
                waitNs += (t2 - t1) - copy[0];
                copyNs += copy[0];
            }
            double submitMs = msPerFrame(submitNs);
            double waitMs = msPerFrame(waitNs);
            double copyMs = msPerFrame(copyNs);

            // ── Pipelined: submit this frame, drain the previous one ───────
            // Two targets, because a target's download buffer is in flight
            // until its fence signals.
            double pipelinedMs;
            try (SdlGpuOffscreenTarget second =
                         SdlGpuOffscreenTarget.create(device, width, height)) {
                SdlGpuOffscreenTarget[] targets = {target, second};
                for (int i = 0; i < WARMUP_FRAMES; i++) {
                    SdlGpuOffscreenTarget cur = targets[i % 2];
                    try (SdlGpuOffscreenTarget.PendingFrame frame =
                                 cur.submit(clear, scene)) {
                        frame.readRgba((pixels, byteSize) -> { });
                    }
                }
                SdlGpuOffscreenTarget.PendingFrame inFlight = null;
                long t0 = System.nanoTime();
                for (int i = 0; i < MEASURED_FRAMES; i++) {
                    SdlGpuOffscreenTarget cur = targets[i % 2];
                    SdlGpuOffscreenTarget.PendingFrame frame = cur.submit(clear, scene);
                    if (inFlight != null) {
                        inFlight.readRgba((pixels, byteSize) -> { });
                        inFlight.close();
                    }
                    inFlight = frame;
                }
                if (inFlight != null) {
                    inFlight.readRgba((pixels, byteSize) -> { });
                    inFlight.close();
                }
                pipelinedMs = msPerFrame(System.nanoTime() - t0);
            }

            System.out.printf("%-11s %9.3f %9.3f %9.3f %11.3f %12.3f%n",
                    width + "x" + height, submitMs, waitMs, copyMs,
                    submitMs + waitMs + copyMs, pipelinedMs);
        }
    }

    private static double msPerFrame(long totalNs) {
        return totalNs / 1_000_000.0 / MEASURED_FRAMES;
    }
}
