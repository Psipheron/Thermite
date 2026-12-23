package dev.thermite;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.resources.Identifier;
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
 * <p>And what can be done without either window is to keep SDL_GPU off the
 * window entirely: {@link SdlGpuCompositeDemo} renders offscreen and composites
 * the pixels into the game's own GL frame through the GUI layer, which is the
 * path this project is now on. It runs only when
 * {@code -Dthermite.composite=true} is passed, and it checks its own result by
 * reading the game's framebuffer back.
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
            if (SectionDrawTest.enabled()) {
                net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents.END_CLIENT_TICK
                        .register(client -> SectionDrawTest.tick(LOGGER));
            }

            // Cheap and pure Java: translates the game's own vertex format
            // description into the backend's layout, and says whether the result is
            // the one the textured-program test draws with.
            LOGGER.info("Thermite: vertex format bridge {}", MinecraftVertexFormats.selfCheck());

            // The two decisions the cloud pass makes away from the frame: what counts as a
            // rebuild, and where a cell coordinate lands once the grid origin is a
            // translation in the model-view rather than part of the vertex.
            LOGGER.info("Thermite: cloud mesh {}", CloudLayer.selfCheck());

            // Opt-in, off by default: proves the full claim→render→present path
            // in this process, using a window SDL owns rather than the game's.
            if (SdlGpuWindowDemo.enabled()) {
                SdlGpuWindowDemo.run(LOGGER);
            } else {
                LOGGER.debug("Thermite: window demo disabled (pass -D{}=true to run it)",
                        SdlGpuWindowDemo.ENABLE_PROPERTY);
            }
        });

        // Opt-in, off by default: draws the whole world with SDL_GPU and puts the
        // result over the game's frame. Registered as a HUD element *first*, so it
        // draws before the vanilla HUD: the world is ours, the HUD stays the game's.
        if (WholeViewRenderer.enabled()) {
            WholeViewRenderer renderer = WholeViewRenderer.arm(LOGGER);
            HudElementRegistry.addLast(
                    Identifier.fromNamespaceAndPath(MOD_ID, "sdl_world"),
                    (graphics, tickCounter) -> renderer.renderHud(graphics));
            ClientTickEvents.END_CLIENT_TICK.register(client -> renderer.onClientTick());
        } else {
            LOGGER.debug("Thermite: whole view disabled (pass -D{}=true to run it)",
                    WholeViewRenderer.ENABLE_PROPERTY);
        }

        // Opt-in, off by default: counts what every other renderer in the frame
        // draws — entities, particles, weather, text, the GUI — and with which
        // shaders, so the work of drawing them can be ordered by evidence.
        if (RenderTypeCensus.enabled()) {
            ClientTickEvents.END_CLIENT_TICK.register(client -> RenderTypeCensus.report(LOGGER));
        } else {
            LOGGER.debug("Thermite: render type census disabled (pass -D{}=true to run it)",
                    RenderTypeCensus.ENABLE_PROPERTY);
        }

        // Opt-in, off by default: counts what the GUI draws and with which shaders.
        // RenderTypeCensus never sees it — the HUD does not go through
        // RenderType.draw — so its funnel is GuiRenderer.recordMesh.
        if (GuiCensus.enabled()) {
            ClientTickEvents.END_CLIENT_TICK.register(client -> GuiCensus.report(LOGGER));
        } else {
            LOGGER.debug("Thermite: GUI census disabled (pass -D{}=true to run it)",
                    GuiCensus.ENABLE_PROPERTY);
        }

        // Opt-in, off by default: draws the world with SDL_GPU into a window SDL
        // owns and claims, and presents it through that window's swapchain.
        // This is the first path that needs neither Minecraft's window nor its
        // GL context to put Metal's pixels on screen.
        if (WholeViewWindow.enabled()) {
            WholeViewWindow renderer = WholeViewWindow.arm(LOGGER);
            ClientTickEvents.END_CLIENT_TICK.register(client -> renderer.onClientTick());
        } else {
            LOGGER.debug("Thermite: SDL window view disabled (pass -D{}=true to run it)",
                    WholeViewWindow.ENABLE_PROPERTY);
        }

        // Opt-in, off by default: renders the cube into an offscreen Metal
        // texture and composites the pixels into the game's own GL frame.
        // Registered as a HUD element because the HUD is the one point in the
        // frame where a mod is handed Minecraft's draw system with the GL
        // context current, and because it starts only once a world is loaded.
        if (SdlGpuCompositeDemo.enabled()) {
            SdlGpuCompositeDemo demo = SdlGpuCompositeDemo.arm(LOGGER);
            HudElementRegistry.addLast(
                    Identifier.fromNamespaceAndPath(MOD_ID, "sdl_composite"),
                    (graphics, tickCounter) -> demo.renderHud(graphics));
            // The tick hook exists for one reason: a client tick runs before
            // the frame's render, so the main render target still holds the
            // previous frame — the only point at which a mod can read back a
            // frame that includes its own HUD drawing.
            ClientTickEvents.END_CLIENT_TICK.register(client -> demo.onClientTick());
        } else {
            LOGGER.debug("Thermite: composite demo disabled (pass -D{}=true to run it)",
                    SdlGpuCompositeDemo.ENABLE_PROPERTY);
        }
    }
}
