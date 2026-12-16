# Frame hitches: what is measured, and what is not yet explained

The client shows occasional freezes that feel like 1–2 seconds. This records what
they actually are, so the next investigation starts from measurements instead of
re-deriving them — and so a previous wrong conclusion is not repeated.

## The instrument

`BgfxContext.frame()` reports any frame longer than `thermite.hitchMs`
(default 250 ms, `-PhitchMs=N`, 0 disables):

```
HITCH frame 16107: cpuFrame=945.9ms cpuSubmit=32.1ms (3% of frame)
  numDraw=366 drawCallsPeak=8083 | gcSinceLastHitch=0ms/0Collections (NOT a JVM pause)
```

Three numbers matter, and they are not interchangeable:

- `cpuFrame` — wall time between two `bgfx_frame` calls: the whole frame.
- `cpuSubmit` — the window from the first `bgfx_submit` to the last, on the render
  thread. **This is the only part the draw path controls.**
- `gcSinceLastHitch` — JVM collection time accumulated since the previous hitch,
  read from `GarbageCollectorMXBean` rather than from a log file, so there is no
  timestamp matching and no dependency on `-PgcLog`.

The verdict string in the line is derived from those and is a classification, not
an inference: `JVM PAUSED for most of it` means GC time was at least 60% of
`cpuFrame`.

## What the measurements say

Over a 90 s session at 1280x720 (75% render scale, vsync off, no shader pack),
12 hitches above 250 ms, excluding the first frame of world load:

- **12 of 12 had `cpuSubmit` under 20% of `cpuFrame`.** Not one was dominated by
  draw submission.
- 3 were dominated by GC (e.g. 758 ms frame, 581 ms of GC).
- 4 had some GC but not most of it.
- 5 had **no GC at all** — including a 946 ms frame with 32 ms of submission and
  366 draws, and a 1296 ms frame with 12 ms of submission and 2 draws.

So the freeze is **not** per-draw cost (the draw path measures ~2 µs/draw and the
submit window is single-digit to low-tens of ms even when the frame is a second),
and it is **not** only GC.

**Read the `window=` field before drawing any conclusion.** A later run with that
field present showed the 10x frame-rate cliff was the window losing focus (see
below), which also means any hitch recorded while `iconified=true` is measuring a
hidden app rather than the stall being chased. In the run that produced the
numbers above the field did not exist yet, so it is not known how many of those 12
happened while the window was hidden. Re-running is the way to settle it.

The remaining, genuinely open case is a hitch with a large `cpuFrame`, a small
`cpuSubmit`, no GC delta, and `visible=true focused=true`. Candidates not yet
excluded:

- The integrated server's tick, chunk meshing, or terrain upload happening on the
  game thread in the same frame.
- The window server blocking on `nextDrawable`, which would land in `bgfx_frame`
  and therefore in `cpuFrame` but not `cpuSubmit`.
- The OS descheduling the JVM (this host has 8 GB of RAM and 5.6 GB of swap in use;
  a page-in fault storm is consistent with a sub-second stall with no GC).

The next measurement should be to bracket the game thread around its own tick, so
the same 946 ms frame can say how much of it was the game thread and how much was
the render thread waiting.

## Two conclusions that were wrong, and why

Recorded because both were stated confidently before being measured.

1. **"The stalls are GC."** Correlated a 1154.854 ms GC pause against a window's
   `worst cpuSubmit=1177.41ms` and concluded the freeze was a stop-the-world pause.
   The correlation was real, but the window covered four seconds and 48 pauses, so
   it could not attribute a specific frame. The hitch probe later found frames of
   similar size with zero GC in them. GC is *a* cause (3 of 12), not *the* cause.

2. **"The stalls are draw submission."** Used `cpuSubmit ≈ cpuFrame` on the worst
   frame as evidence. That frame turned out to be the first frame after world load
   (1549 ms, 0 draws, submit 0.0 ms) — where the equality is trivially true because
   both are zero. On real frames submission is a small fraction.

The lesson both share: a window aggregate cannot attribute a single frame, and
`cpuSubmit ≈ cpuFrame` is meaningless when both are ~0.

## The frame rate cliff is the window losing focus, and it is measured

The hitch line prints `window=visible=.. focused=.. iconified=..` because that was
the leading hypothesis for a frame rate that collapses by 10x and stays there.
It is now confirmed, not inferred:

```
HITCH frame 195  cpuFrame=186.4ms  window=visible=false focused=false iconified=true
HITCH frame 529  cpuFrame=177.2ms  window=visible=true  focused=true  iconified=false
```

and the frame-rate intervals agree with the window state frame for frame:

```
13:44:25 -> 13:44:42   17.6 fps   (iconified: unfocused, hidden)
13:44:42 -> 13:44:51   33.3 fps   (iconified)
13:44:51 -> 13:45:05   21.4 fps   (iconified)
13:45:05 -> 13:45:10   60.0 fps   (visible, focused — and 60.0 every interval after)
```

A hidden or unfocused window presents at ~20-30 fps; a visible, focused one at 60.
The 300 fps -> 27 fps cliff in the earlier session is the same thing: the window
lost focus or was occluded, macOS throttled `CAMetalLayer` presentation, and the
CPU blocked in `bgfx_frame` with `waitSubmit` consuming the frame while both the
submit window and the GPU sat idle. Nothing in the renderer changed, and the draw
count did not move.

This matters before any performance work: **a measurement taken while the client
window does not have focus is measuring the compositor, not the renderer.** The
~300 fps figure is the real one for this scene; the ~27 fps window was the window
being hidden.

It also means the hitches recorded while `iconified=true` are suspect. Time the
app spends hidden is not the stall being chased, and the `window=` field is what
lets that be filtered out rather than counted. The 946 ms hitch at frame 16107 in
the earlier session — the one with no GC and only 32 ms of submit — could not be
classified because that run predates the field; re-running with it available is the
way to settle that case, not more reasoning about it.

## Heap sizing on this host

`-PmemDiag` defaults to `-Xmx3G`, not 6G. On an 8 GB machine already holding
5.6 GB of swap, a 6G cap lets G1 grow the heap to 3 GB and pushes the process past
physical RAM; young collections then page-fault and get slower, not faster.
Measured with 6G: `Pause Young (Mixed) 606M->316M(668M) 1154.854ms`. The 2G cap was
the opposite failure (evacuation failures, 670 ms worst pause). Override with
`-PmemDiagHeap=` only on a host whose RAM justifies it.

## Reproducing

```
./gradlew runClient -PquickPlay="New World" -PgcLog
grep HITCH run/logs/latest.log
```

Lower the threshold with `-PhitchMs=100` to see sub-100 ms stutter; expect the log
to fill. 33 ms produced 87 lines in 90 s, which is noise.

## Per-upload timing is wired, but a focused run is pending

The "candidate" the open-question list mentions — per-section direct-buffer churn
in `BgfxCommandEncoder.writeToBuffer` → `BgfxBuffer.prepareWrite` →
`ByteBuffer.allocateDirect(size)` per chunk section, with the staging copy dropped
immediately afterwards — is now instrumented:

- `BgfxCommandEncoder.writeToBuffer` records the wall time of one upload
  (`BgfxContext.recordSectionUpload(nanos, bytes)`) inside a `try`/`finally`, so
  even a throw from `prepareWrite` is attributed.
- `BgfxContext` accumulates `sectionUploadNanosTotal`, `sectionUploadCount` and
  `sectionUploadBytesTotal`, and emits them through `regionBreakdown()` when the
  hitch line is assembled:
  `uploads=count=N bytes=N totalTime=...ms avg=...ms`.
- Gated on `-Dthermite.timing=true` (Gradle: `-Ptiming`). Off by default because
  the call site runs once per chunk section per frame.

The hitch probe can therefore settle the "per-section upload cost" hypothesis
on the next focused run, but **the instrument is wired and the run that
exercises it has not happened yet.** Previous runs went `iconified=true` within
seconds of focus loss (the window loses focus because the client is launched from
a terminal and the terminal takes focus), so any measured value would have been
a compositor pause rather than per-upload cost. The next run must be focused —
otherwise the `uploads=` numbers land in the same hidden-window territory the
frame-rate-cliff section explains above.

What to look for on a focused run: if a hitch's `uploads=` total is comparable
to the hitch's `cpuFrame`, that is the named cause. If `uploads=` is small but
`regions=[beforeUploads=..., afterUploads=..., submit=...]` together account
for `cpuFrame`, the time is in the level-renderer split itself, not the upload
buffer. If both are small, the time is outside `renderLevel` entirely — the
game thread — and the bracket point needs to move.
