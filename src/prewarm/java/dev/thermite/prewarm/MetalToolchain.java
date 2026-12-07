package dev.thermite.prewarm;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;

/**
 * Wraps Apple's Metal compiler.
 *
 * <p>Needed because bgfx's Metal backend does:
 * <pre>
 *   if (shaderSize &gt;= 4 &amp;&amp; !memcmp(code, "MTLB", 4)) newLibraryWithData(...)
 *   else                                                newLibraryWithSource(...)
 * </pre>
 * MSL source text therefore pays a full Metal compile at every client start,
 * which is precisely the cost the prewarm exists to avoid. Emitting {@code MTLB}
 * (a compiled metallib) moves that work to the build host.
 *
 * <p>Build-host only. Requires Xcode command-line tools; not shipped at runtime.
 */
public final class MetalToolchain {

    public record Artifact(byte[] metallib, long millis) {}

    private final Path workDir;

    public MetalToolchain(Path workDir) throws IOException {
        this.workDir = workDir;
        Files.createDirectories(workDir);
    }

    public static boolean isAvailable() {
        return run(List.of("xcrun", "-sdk", "macosx", "metal", "--version"), null)
                .exitCode == 0;
    }

    /**
     * @param label   used for the intermediate file names; must be filesystem-safe
     * @param msl     MSL source, entry point already renamed to xlatMtlMain
     * @param profile e.g. {@code macos-metal2.1}
     */
    public Artifact compile(String label, String msl, String profile) throws IOException {
        String safe = label.replaceAll("[^A-Za-z0-9_.-]", "_");
        Path metal = workDir.resolve(safe + ".metal");
        Path air = workDir.resolve(safe + ".air");
        Path lib = workDir.resolve(safe + ".metallib");
        Files.writeString(metal, msl, StandardCharsets.UTF_8);

        long t0 = System.nanoTime();
        Proc r = run(List.of("xcrun", "-sdk", "macosx", "metal",
                "-std=" + profile, "-c", metal.toString(), "-o", air.toString()), null);
        if (r.exitCode != 0) {
            throw new IOException("metal compile failed for " + label + ":\n" + r.stderr);
        }

        r = run(List.of("xcrun", "-sdk", "macosx", "metallib",
                air.toString(), "-o", lib.toString()), null);
        if (r.exitCode != 0) {
            throw new IOException("metallib link failed for " + label + ":\n" + r.stderr);
        }
        long millis = (System.nanoTime() - t0) / 1_000_000;
        byte[] bytes = Files.readAllBytes(lib);

        Files.deleteIfExists(metal);
        Files.deleteIfExists(air);
        Files.deleteIfExists(lib);
        return new Artifact(bytes, millis);
    }

    private record Proc(int exitCode, String stdout, String stderr) {}

    /**
     * Compiles MSL to an object file and throws it away, reporting only failure.
     *
     * <p>Exists so the prewarm can fail the build instead of shipping a shader
     * that bgfx will abort on. bgfx calls {@code newLibraryWithSource} from its
     * own render thread and treats failure as fatal
     * ({@code BGFX_FATAL(InvalidShader, "Failed to create %s shader.")}), so a
     * bad shader is a process abort with no Java stack and no shader name.
     * Compiling here costs a few milliseconds per stage and attributes the error
     * to a label and a line number.
     *
     * @return null when the source compiles, otherwise the compiler's diagnostic
     */
    public static String validateSource(String msl) {
        return validateSource(msl, "macos-metal2.1");
    }

    static String validateSource(String msl, String profile) {
        List<String> cmd = List.of("xcrun", "-sdk", "macosx", "metal",
                "-std=" + profile, "-x", "metal", "-c", "-o", "-", "-");
        Proc r = runWithInput(cmd, msl);
        // A missing toolchain is not a shader problem; say so distinctly rather
        // than reporting every shader as broken. Two wordings occur in the wild:
        // "unable to find utility \"metal\"" when xcrun has no such tool, and
        // "cannot execute tool 'metal' due to missing Metal Toolchain" when the
        // SDK ships xcrun but not the Metal compiler component.
        if (r.exitCode != 0
                && (r.stderr.contains("unable to find utility")
                || r.stderr.contains("missing Metal Toolchain"))) {
            return null;
        }
        return r.exitCode == 0 ? null : r.stderr.strip();
    }

    private static Proc runWithInput(List<String> cmd, String stdin) {
        try {
            ProcessBuilder pb = new ProcessBuilder(new ArrayList<>(cmd));
            Process p = pb.start();
            // Feed stdin on a separate thread and consume stdout/stderr
            // concurrently. Writing all of stdin first can block once the child's
            // stdout pipe fills (the Metal driver emits diagnostics), and closing
            // the write stream while the child is still reading raises "Stream
            // closed" out of the write itself. Threading all three pipes removes
            // both deadlocks.
            Thread writer = new Thread(() -> {
                try (var in = p.getOutputStream()) {
                    in.write(stdin.getBytes(StandardCharsets.UTF_8));
                } catch (IOException ignored) {
                    // The child may exit before reading all input; that is reported
                    // through the exit code and stderr, not here.
                }
            });
            writer.setDaemon(true);
            writer.start();

            byte[] out = p.getInputStream().readAllBytes();
            byte[] err = p.getErrorStream().readAllBytes();
            int code = p.waitFor();
            writer.join(1000);
            return new Proc(code, new String(out, StandardCharsets.UTF_8),
                    new String(err, StandardCharsets.UTF_8));
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return new Proc(-1, "", e.getMessage());
        }
    }

    private static Proc run(List<String> cmd, Path cwd) {
        try {
            ProcessBuilder pb = new ProcessBuilder(new ArrayList<>(cmd));
            if (cwd != null) pb.directory(cwd.toFile());
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            return new Proc(p.waitFor(), out, err);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return new Proc(-1, "", e.getMessage());
        }
    }
}
