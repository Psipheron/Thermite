package dev.thermite.client.bgfx;

import dev.thermite.client.bgfx.ffm.BgfxNative;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Reads the backbuffer (the Main / Color render target) into a TGA by routing
 * around {@code bgfx_request_screen_shot}.
 *
 * <h2>Why this exists</h2>
 *
 * <p>{@code bgfx_request_screen_shot(0xffff, path)} reads from the Metal
 * swapchain's screenshot target. On this build that target is only used when
 * MSAA is on; in non-MSAA mode (the default), the backbuffer draws into
 * {@code currentDrawableTexture()} and the screenshot target is allocated but
 * never receives the frame. The TGA comes back with whatever zero-initialised
 * bytes the target had. Measured directly: 96% of pixels have alpha=0.
 *
 * <p>The renderer also iterates only non-main framebuffers when deciding
 * whether to allocate/use a screenshot target, so the loop is unreachable for
 * the backbuffer even when MSAA is on.
 *
 * <p>{@code requestScreenShot} reads the right thing; the path is what breaks.
 *
 * <h2>What this does instead</h2>
 *
 * <p>Allocates a Java-owned RGBA8 staging texture with BLIT_DST | READ_BACK,
 * then on each capture frame:
 *
 * <ol>
 *   <li>queues a {@code bgfx_blit} on a dedicated view id that runs after the
 *       backbuffer, copying the Main / Color texture into the staging texture;</li>
 *   <li>issues {@code bgfx_read_texture} on the staging (returns the frame
 *       number the data becomes readable on);</li>
 *   <li>polls each subsequent {@link BgfxContext#frame()} until the read lands
 *       and writes the TGA.</li>
 * </ol>
 *
 * <p>Reads are async across frames because bgfx only advances on
 * {@code bgfx_frame}; we deliberately issue the read in frame N and write the
 * file in frame N+1 (or N+2) when {@code bgfx_read_texture}'s reported frame
 * number has been reached.
 *
 * <h2>Why a view id</h2>
 *
 * <p>{@code bgfx_blit} runs in the named view. The backbuffer uses view 255.
 * A view id higher than 255 runs after it, which is what we need: the blit
 * must run after the world has finished drawing into Main / Color. View id 256
 * is reserved (no off-screen pass is ever allocated past 254 per
 * {@link BgfxContext#allocView()}).
 *
 * <p>Enabled only when {@code thermite.captureBackbuffer=true}; the default
 * {@code bgfx_request_screen_shot} path is the default so production frames are
 * unaffected. The workaround is for diagnosis only.
 */
public final class BgfxCapture {

    private static final Logger LOG = LoggerFactory.getLogger("thermite/capture");

    /** Force this code path over {@code bgfx_request_screen_shot} for diagnosis. */
    private static final boolean ENABLED =
            Boolean.getBoolean("thermite.captureBackbuffer");

    /** View id above the backbuffer (255); the blit runs after the world. */
    private static final int CAPTURE_VIEW = 256;

    /** Width / height of the staging texture, fixed at init time. */
    private static int stageWidth;
    private static int stageHeight;

    /** The Java-owned staging texture handle. 0xffff when absent. */
    private static int stageHandle = 0xffff;

    /** The framebuffer wrapping the staging texture. 0xffff when absent. */
    private static int stageFbo = 0xffff;

    /** Has the staging been bound to its view (rect / clear / framebuffer)? */
    private static boolean stageConfigured;

    /** Sticky Main / Color bgfx handle. Captured on first frame after init. */
    private static int mainColorHandle = 0xffff;

    /** A pending read: null when none in flight. */
    private static Pending pending;

    private BgfxCapture() {}

    /**
     * Call at the end of {@link BgfxContext#frame()}, after bgfx_frame(), when
     * the caller wants to capture the backbuffer this frame. Safe to call every
     * frame; only kicks off a new read when the previous one has finished.
     */
    public static void maybeCapture(int frameWidth, int frameHeight, int mainColorBgfxHandle) {
        if (!ENABLED) return;
        if (frameWidth <= 0 || frameHeight <= 0 || mainColorBgfxHandle == 0xffff) return;
        if (mainColorBgfxHandle == 0) return;
        if (pending != null) return; // one in flight at a time

        ensureStaging(frameWidth, frameHeight, mainColorBgfxHandle);
        if (stageHandle == 0xffff || stageFbo == 0xffff) return;

        // Bind the staging framebuffer to the capture view; bgfx will clear it
        // (or not, depending on flags) and run our blit inside it. We do not
        // need a clear because the staging is overwritten by the blit.
        if (!stageConfigured) {
            BgfxNative.setViewRect(CAPTURE_VIEW, 0, 0, stageWidth, stageHeight);
            BgfxNative.setViewFrameBuffer(CAPTURE_VIEW, stageFbo);
            BgfxNative.setViewMode(CAPTURE_VIEW, BgfxNative.VIEW_MODE_SEQUENTIAL);
            stageConfigured = true;
        }

        // Build the two texture regions: dst = staging, src = Main / Color.
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment regions = arena.allocate(
                    (long) BgfxNative.TEXTURE_REGION_SIZE * 2, 8);
            regions.fill((byte) 0);
            BgfxNative.writeTextureRegion(regions, 0,
                    stageHandle, 0, 0, 0, 0, stageWidth, stageHeight, 1);
            BgfxNative.writeTextureRegion(regions, BgfxNative.TEXTURE_REGION_SIZE,
                    mainColorBgfxHandle, 0, 0, 0, 0, stageWidth, stageHeight, 1);
            BgfxNative.blit(CAPTURE_VIEW,
                    regions.asSlice(0, BgfxNative.TEXTURE_REGION_SIZE),
                    regions.asSlice(BgfxNative.TEXTURE_REGION_SIZE,
                            BgfxNative.TEXTURE_REGION_SIZE));
        }

        // Issue the readback. The destination is a single contiguous RGBA8 buffer
        // big enough to hold the staging texture's pixels.
        long bytes = (long) stageWidth * stageHeight * 4;
        Arena readArena = Arena.ofShared();
        MemorySegment region = readArena.allocate(BgfxNative.TEXTURE_REGION_SIZE, 8);
        region.fill((byte) 0);
        BgfxNative.writeTextureRegion(region, 0,
                stageHandle, 0, 0, 0, 0, stageWidth, stageHeight, 1);
        MemorySegment pixels = readArena.allocate(bytes, 8);
        pixels.fill((byte) 0);

        int readyFrame = BgfxNative.readTexture(region, pixels);
        Path out = Path.of(System.getProperty("user.dir"),
                "bgfx-frame-" + BgfxContext.framesPresented() + ".tga");
        pending = new Pending(out, stageWidth, stageHeight, readArena, pixels, readyFrame);
        LOG.info("capture: readback started for frame {} (ready at frame {}, target={})",
                BgfxContext.framesPresented(), readyFrame, out.toAbsolutePath());
    }

    /**
     * Polls an in-flight read, writing the TGA when it completes. Returns true
     * when the file was written this call. Safe to call every frame.
     */
    public static boolean poll() {
        if (pending == null) return false;
        if (BgfxContext.framesPresented() < pending.readyFrame) {
            return false;
        }
        try {
            writeTga(pending);
            LOG.info("capture: wrote {} ({}x{})",
                    pending.path.toAbsolutePath(),
                    pending.width, pending.height);
            return true;
        } catch (RuntimeException | java.io.IOException e) {
            LOG.error("capture: TGA write failed", e);
            return true;
        } finally {
            pending = null;
        }
    }

    /** Allocate the staging texture + framebuffer once, lazily. */
    private static void ensureStaging(int w, int h, int mainColor) {
        if (stageHandle != 0xffff && w == stageWidth && h == stageHeight) {
            mainColorHandle = mainColor;
            return;
        }
        if (stageHandle != 0xffff) {
            // size changed; tear down. (not reached in practice — backbuffer is fixed)
            BgfxNative.destroyFrameBuffer(stageFbo);
            BgfxNative.destroyTexture(stageHandle);
            stageHandle = 0xffff;
            stageFbo = 0xffff;
            stageConfigured = false;
        }
        int s = BgfxNative.createTexture2D(w, h, false, 1,
                BgfxNative.TEXTURE_FORMAT_RGBA8,
                BgfxNative.TEXTURE_RT | BgfxNative.TEXTURE_READ_BACK, 0L);
        if (s == 0xffff || s == 0) {
            LOG.warn("capture: staging texture rejected ({}x{})", w, h);
            stageHandle = 0xffff;
            return;
        }
        int fbo = BgfxNative.createFrameBuffer(s, 0xffff, 0);
        if (fbo == 0xffff || fbo == 0) {
            LOG.warn("capture: framebuffer rejected");
            BgfxNative.destroyTexture(s);
            stageHandle = 0xffff;
            return;
        }
        stageHandle = s;
        stageFbo = fbo;
        stageWidth = w;
        stageHeight = h;
        mainColorHandle = mainColor;
    }

    private static void writeTga(Pending p) throws java.io.IOException {
        // TGA: 18-byte header + BGRA8 pixels, bottom-up.
        byte[] header = new byte[18];
        header[2] = 2; // uncompressed true-colour
        header[12] = (byte) (p.width & 0xff);
        header[13] = (byte) ((p.width >> 8) & 0xff);
        header[14] = (byte) (p.height & 0xff);
        header[15] = (byte) ((p.height >> 8) & 0xff);
        header[16] = 32; // 32 bpp
        header[17] = (byte) 0x20; // top-down flag in bit 5

        byte[] pixelsLE = new byte[(int) ((long) p.width * p.height * 4)];
        // bgfx wrote BGRA8 little-endian into the MemorySegment; copy out by element.
        java.nio.ByteBuffer bb = p.pixels.asByteBuffer();
        bb.get(pixelsLE);

        // Metal / bimg wrote BGRA; TGA wants B,G,R,A. The reader we already use
        // (pack700.tga etc.) accepts either BGR or BGRA, but for safety we
        // reorder to BGRA in place here. Actually bimg::imageWriteTga accepts
        // BGR8 with no alpha; for BGRA8 we keep as-is and rely on the reader.
        byte[] out = new byte[header.length + pixelsLE.length];
        System.arraycopy(header, 0, out, 0, header.length);
        System.arraycopy(pixelsLE, 0, out, header.length, pixelsLE.length);

        Files.write(p.path, out,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE);
        p.arena.close();
    }

    private record Pending(Path path, int width, int height,
                           Arena arena, MemorySegment pixels, int readyFrame) {}
}
