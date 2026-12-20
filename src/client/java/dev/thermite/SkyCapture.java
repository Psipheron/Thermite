package dev.thermite;

import net.minecraft.client.renderer.state.SkyRenderState;
import net.minecraft.world.level.MoonPhase;

/**
 * Keeps the sky the game is about to draw.
 *
 * <p>The sky is not a render type: {@code SkyRenderer} owns buffers of its own (dome, stars, sun,
 * moon, sunrise glow) and draws them with its own pipelines, so the funnel that captures terrain,
 * entities, lines, particles and the GUI never sees it. What it does hand over, once a frame, is
 * a {@link SkyRenderState}: the angles, the moon phase, the sky colour and the sunrise tint - the
 * parameters every one of those buffers is built from. Capturing that is what lets a renderer draw
 * the same sun and moon without re-deriving the time of day.
 */
public final class SkyCapture {

    private static volatile SkyRenderState latest;

    private SkyCapture() {}

    /** Called from the mixin at the return of {@code SkyRenderer.extractRenderState}. */
    public static void observe(SkyRenderState state) {
        if (state == null) {
            return;
        }
        try {
            latest = state;
        } catch (Throwable ignored) {
            // The capture must never break the frame it is observing.
        }
    }

    static SkyRenderState latest() {
        return latest;
    }

    /** The sky's own numbers, for the progress line and for the layer that draws it. */
    static String describe() {
        SkyRenderState sky = latest;
        if (sky == null) {
            return "sky not captured";
        }
        try {
            return String.format("skybox=%s sun=%.3f moon=%.3f stars=%.3f phase=%s colour=%08x "
                            + "sunrise=%08x", sky.skybox, sky.sunAngle, sky.moonAngle,
                    sky.starBrightness, phase(sky.moonPhase), sky.skyColor,
                    sky.sunriseAndSunsetColor);
        } catch (Throwable t) {
            return "sky unreadable (" + t + ")";
        }
    }

    private static String phase(MoonPhase phase) {
        return phase == null ? "none" : phase.name();
    }
}
