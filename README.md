# Audio Preamp

Global preamp slider for **all** system media audio — same idea as the
volume-boost slider inside the audiobook player, but applied to every app
(YouTube, podcasts, games, …).

## Mechanism

A `DynamicsProcessing` effect (LoudnessEnhancer fallback) is attached to
**audio session 0** (the global output mix). Anything mixed into the main
output thread gets the gain, positive or negative.

Host chain — first that can insert a session-0 effect wins:

1. **In-app** — the effect lives in the app's own process. No Shizuku, no
   root; verified working on AOSP (this is the normal path).
2. **Shizuku UserService** — effect created in a Shizuku-spawned process
   (shell uid) for ROMs that block unprivileged attach.

Pieces:

- `PreampEngine` — DynamicsProcessing-first effect on session 0.
- `PreampUserService` — Shizuku-side host for the same engine.
- `PreampController` — picks the host, re-binds on Shizuku restarts,
  exposes state to the UI.
- `PreampForegroundService` — specialUse FGS that anchors the process (if we
  die, the effect goes away). Re-armed on boot by `PreampBootReceiver` when
  enabled.
- `MainActivity`/`PreampScreen` — Compose UI: enable switch, -24..+15 dB
  slider (0.5 dB steps), status card naming engine + host, surfacing
  errors from both hosts.

## Notes / limits

- On most ROMs no Shizuku is needed at all (in-app attach); the Shizuku
  fallback exists for ROMs that block it.
- The effect lives at the output mix, so it also affects non-"media" streams
  that share the main output (ringtones, UI sounds) — the mixer path, not
  per-stream volume.
- Range: -24 dB .. +15 dB. 0 dB = bypass (effect still attached).
