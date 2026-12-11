# Audio Preamp (Android)

The Audio Preamp Android app (applicationId `com.connor.audiopreamp`):
a global preamp for all system media audio. A `DynamicsProcessing`
effect (LoudnessEnhancer fallback) is attached to audio session 0,
hosted in-app, or in a Shizuku-spawned UserService on ROMs that block
unprivileged attach.

## Rules that matter here

- No credential, token, or server address is baked into the app in
  any build variant. Machine-local build values go through the
  machine-local config (template: `local.properties.example`); the
  build fails without it and never falls back to placeholder values.
- Logging is local-only: `Telemetry` writes a JSONL events file and
  the crash record into app-private storage, only while the user's
  Logging toggle is on (default off; the toggle gates every write,
  including the crash record). Nothing is ever sent anywhere. Do not
  add a network path to it.
- applicationId and the signing key are the app's install identity:
  never change either. Releases must be signed with the deployed
  app's key (wired through the machine-local config's
  `preamp.debugKeystore`) and carry a versionCode above the highest
  published one; the release tooling gates both.
- Commits carry Connor Rhodes <connor@rhodes.contact> as author and
  committer, whoever produces the change, agent or human. A commit
  message describes what changed, in functional terms: no naming a
  product or property the work was modeled on, no agent attribution,
  no co-author trailers, subject at most 72 characters.
- Pushes are gated: the pre-push hook runs this repo's
  `scripts/bin/run-checks`, which delegates to the central check
  suite at ~/code/home (fail closed when that checkout is missing or
  stale, offline included). Do not bypass it. Force pushes and any
  history rewrite are refused without an explicit lease
  (`HISTORY_REWRITE_LEASE=<old tip>`); a deliberate rewrite follows
  the documented recovery procedure (docs/public-single-stage.md in
  the central home repo).
