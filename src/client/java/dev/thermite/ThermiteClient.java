package dev.thermite;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Client-side entrypoint.
 *
 * <p>Thermite aims to replace Minecraft's OpenGL rendering path with SDL_GPU,
 * which on macOS drives Metal directly. Getting there requires clearing a
 * sequence of independent obstacles, and each one fails in its own way. Rather
 * than discovering them one crash at a time, this entrypoint probes the whole
 * chain once at startup and logs where it gets to:
 *
 * <ol>
 *   <li>SDL3 can be found and loaded into the game's JVM at all.</li>
 *   <li>SDL3 reports a sane version (so we know we loaded a real SDL3 and not
 *       some other library that happened to be at the path).</li>
 *   <li>GLFW symbols resolve against the copy LWJGL already loaded, proving we
 *       are not looking at a second, empty GLFW instance.</li>
 *   <li>The game's window handle is reachable, and its {@code NSWindow*} can be
 *       extracted from it.</li>
 *   <li>SDL3 can initialise its video subsystem inside the game's process.</li>
 *   <li>SDL_GPU can create a Metal device.</li>
 *   <li>SDL3 agrees on the swapchain texture format for the game's window.</li>
 * </ol>
 *
 * <p>Steps 1–6 are read-only. Step 6 creates and immediately destroys a
 * {@code SDL_GPUDevice}; that holds no claim on the window, so it is safe.
 * Claiming the game's window — {@code SDL_ClaimWindowForGPUDevice} — is
 * deliberately <b>not</b> done here: it would attach a CAMetalLayer to the
 * content view that Minecraft's live OpenGL context draws into, which breaks
 * the game's own rendering.
 *
 * <p>What <em>can</em> be done safely is exercising the same path against a
 * window SDL owns, since that touches none of Minecraft's state. That is
 * {@link SdlGpuWindowDemo}, which runs only when
 * {@code -Dthermite.demoWindow=true} is passed.
 *
 * <p><b>Why the probe runs on {@code CLIENT_STARTED}.</b>
 * {@code onInitializeClient} runs before {@code Minecraft.getWindow()} has been
 * assigned, so probing there reported a false "window not reachable".
 * {@code CLIENT_STARTED} fires once the client has started and is about to
 * tick for the first time, which is the earliest point where the window
 * exists. Registering the listener here is cheap; the probe itself happens
 * later.
 *
 * <p>Every step is wrapped so a failure logs a specific message and the game
 * continues to start normally. Thermite must never prevent the player from
 * playing the unmodified game.
 */
public class ThermiteClient implements ClientModInitializer {

    public static final String MOD_ID = "thermite";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitializeClient() {
        ClientLifecycleEvents.CLIENT_STARTED.register(minecraft -> {
            LOGGER.info("Thermite: starting SDL_GPU capability probe");
            try {
                SdlGpuDiagnostics.Result result = SdlGpuDiagnostics.probe(minecraft);
                SdlGpuDiagnostics.log(result, LOGGER);
            } catch (Throwable t) {
                // A probe failure must never take the game down; the player is
                // here to play Minecraft, not to run our experiments.
                LOGGER.error("Thermite: capability probe failed unexpectedly", t);
            }

            // Opt-in, off by default: proves the full claim→render→present path
            // in this process, using a window SDL owns rather than the game's.
            if (SdlGpuWindowDemo.enabled()) {
                SdlGpuWindowDemo.run(LOGGER);
            } else {
                LOGGER.debug("Thermite: window demo disabled (pass -D{}=true to run it)",
                        SdlGpuWindowDemo.ENABLE_PROPERTY);
            }
        });
    }
}
