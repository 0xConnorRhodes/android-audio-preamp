#!/usr/bin/env bash
# Mechanism check with NO Shizuku and NO root: the effect must attach to
# the global output mix from the app's own process (DynamicsProcessing,
# fallback LoudnessEnhancer). This is the exact path a non-rooted phone
# without Shizuku relies on.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"
PKG="${E2E_PKG:?}"

diag() { echo "[02] $*"; }

# No Shizuku server (01 killed it; be defensive — kill needs root adb).
adb_e root >/dev/null 2>&1 || true
sleep 2; adb_e wait-for-device >/dev/null 2>&1 || true
adb_e shell "pkill -f shizuku_server" >/dev/null 2>&1 || true

adb_e shell pm clear "$PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "Audio Preamp" 30
e2e_tap_text "preamp toggle"
e2e_wait_text "active" 30
e2e_wait_text "in-app" 10
e2e_screenshot 01-active-inapp

# Gain round-trip through the in-app engine: center tap = -17.5 dB.
center="$(e2e_node_center "preamp gain")"
adb_e shell input tap $center
e2e_wait_text "active -17.5" 10
e2e_screenshot 02-gain-applied

# Mechanism proof: the effect sits on the global output mix.
adb_e shell dumpsys media.audio_flinger > "$E2E_OUT/audio_flinger.txt" 2>&1
if grep -qiE "dynamics|loudness" "$E2E_OUT/audio_flinger.txt"; then
    diag "effect present on the output mix (no Shizuku, no root)"
else
    echo "e2e: FAIL — no dynamics/loudness effect in dumpsys media.audio_flinger" >&2
    exit 1
fi
