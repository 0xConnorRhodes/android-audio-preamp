# Audio Preamp

Global preamp slider for **all** system media audio — same idea as the
volume-boost slider inside the audiobook player, but applied to every app
(YouTube, podcasts, games, …).

## Mechanism

A `LoudnessEnhancer` is attached to **audio session 0** (the global output
mix). Anything mixed into the main output thread gets the gain, positive or
negative. Android 10+ forbids normal app uids from inserting effects into
the output mix, so the effect is created inside a **Shizuku UserService**
(`PreampUserService`) that runs as shell/root uid — the same UserService
pattern meeting_recorder uses for `settings` commands.

Pieces:

- `PreampUserService` — runs under Shizuku, owns the `LoudnessEnhancer`.
- `PreampController` — binds the user service, re-binds on Shizuku restarts,
  exposes state to the UI.
- `PreampForegroundService` — specialUse FGS that anchors the process (if we
  die, Shizuku tears the user service and the effect down). Re-armed on boot
  by `PreampBootReceiver` when enabled.
- `MainActivity`/`PreampScreen` — Compose UI: enable switch, -24..+15 dB
  slider (0.5 dB steps), status card.

## Notes / limits

- Shizuku must be running (root or wireless-debugging mode).
- The effect lives at the output mix, so it also affects non-"media" streams
  that share the main output (ringtones, UI sounds) — the mixer path, not
  per-stream volume.
- Bluetooth: applied before A2DP encoding, so it works there too.
- Range: -24 dB .. +15 dB. 0 dB = bypass (effect still attached).
