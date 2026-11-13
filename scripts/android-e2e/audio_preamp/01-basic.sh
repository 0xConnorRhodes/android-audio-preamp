#!/usr/bin/env bash
# UI-only smoke test (no Shizuku on the emulator): slider, status card,
# enable/disable states.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"
PKG="${E2E_PKG:?}"

# Scenario 02 (Shizuku installed + server running) may share the emulator
# when iterating with --keep-emulator. Kill the server so "Shizuku is not
# running" actually holds (pkill needs adb root; on a fresh emulator there
# is no server and this is all a no-op).
adb_e shell wm size reset >/dev/null 2>&1 || true
adb_e shell wm density reset >/dev/null 2>&1 || true
adb_e root >/dev/null 2>&1 || true
sleep 2; adb_e wait-for-device >/dev/null 2>&1 || true
adb_e shell "pkill -f shizuku_server" >/dev/null 2>&1 || true

# Pre-grant runtime permission so no dialog covers the UI (targetSdk 33+).
# pm clear first: deterministic state regardless of previous runs (a reused
# --keep-emulator may still have the preamp enabled).
adb_e shell pm clear "$PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true

e2e_launch "$PKG/.MainActivity"
e2e_wait_text "Audio Preamp" 30
e2e_wait_text "Off" 30
e2e_screenshot 01-home

# System-bar overlap regression guard (v1 bug: toggle under the status bar).
e2e_assert_below_status_bar "preamp toggle"
e2e_assert_below_status_bar "preamp gain"

# Steppers: one 0.5 dB step per press.
e2e_tap_text "preamp minus"
e2e_wait_text "-0.5 dB" 10
e2e_tap_text "preamp plus"
e2e_wait_text "0.0 dB" 10

# Coarse jump via slider (screenshot only — exact snapped value is
# thumb-inset dependent, the steppers below own the deterministic assert).
center="$(e2e_node_center "preamp gain")"
adb_e shell input tap $center
sleep 1
e2e_screenshot 02-slider-mid

# Enable: with v3 the effect attaches in-app (no Shizuku needed) — the tap
# must flip the switch AND the engine must come up.
e2e_tap_text "preamp toggle"
[ "$(e2e_node_attr "preamp toggle" checked)" = "true" ] || {
    echo "e2e: FAIL — toggle tap did not flip the switch" >&2; exit 1; }
e2e_wait_text "active" 20
e2e_wait_text "in-app" 10
e2e_screenshot 03-enabled-inapp

# Folded phone AVD, then the Pixel 9 Pro Fold inner size, including a
# fold/unfold cycle. The enabled preamp screen must stay below the status bar.
e2e_posture_shots "04-posture" "$PKG/.MainActivity" "in-app"

# Disable again.
e2e_tap_text "preamp toggle"
e2e_wait_text "Off" 15
e2e_screenshot 05-disabled
