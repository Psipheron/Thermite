package dev.thermite;

import dev.thermite.ParticleCapture;

/**
 * The particle state's quads, reachable from another mixin.
 *
 * <p>A mixin class is not a type the target class can be cast to - the attempt fails at
 * apply time with "unable to find corresponding type", because the cast is compiled into the
 * *other* class. An interface the mixin implements is.
 */
public interface ParticleQuads {

    void thermite$harvest(ParticleCapture.Sink sink) throws Throwable;
}
