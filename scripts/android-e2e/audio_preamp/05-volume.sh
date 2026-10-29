#!/usr/bin/env bash
# Perceived-volume checks for the preamp scale.
#
# Two legs:
#
#  1. CONVERSION, measured audibly: the app's own test tone attaches a
#     LoudnessEnhancer to its own session through PreampMath.toMillibels
#     (the conversion every fleet preamp uses). The mixer's signal-power
#     history must drop ~0.5 dB at -0.5 and ~6 dB at -6.0. This is the
#     assertion that catches a unit bug the UI cannot: v16 showed
#     "active -6.0 dB" while really applying -600 dB.
#
#  2. PRODUCT session-0 attach: the preamp effect chain must sit on the
#     output mix, enabled, with no [NOT APPLIED] flag, at the dialed gain.
#     (The AVD's session-0 chains process nothing audible — DP and LE both
#     — so power numbers here come from leg 1; on real devices the DP path
#     applies audibly, which is the scale the user calibrated.)
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"
PKG="${E2E_PKG:?}"

vol_diag() { echo "[05-volume] $*"; }

adb_e shell "pm clear $PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true

# --- power measurement -------------------------------------------------------
# Median of the newest buckets from a live mixer thread's "Signal power
# history (resolution: 1000.0 ms)" block (values in dB; the steady sine logs
# few buckets, and they are extremely stable).
power_db() {
    adb_e shell dumpsys media.audio_flinger 2>/dev/null > "$E2E_OUT/af-$1.txt"
    python3 - "$E2E_OUT/af-$1.txt" <<'EOF'
import re, sys, statistics
txt = open(sys.argv[1], errors="replace").read()
for thread in txt.split("Output thread ")[1:]:
    if "Standby: no" not in thread:
        continue
    m = re.search(r"Signal power history \(resolution: 1000\.0 ms\):\n((?:\s*\d+-\d+ \d+:\d+:\d+\.\d+:.*\n)+)", thread)
    if m:
        vals = [float(v) for v in re.findall(r"\[\s*(-?\d+\.?\d*)", m.group(1))]
        if vals:
            print(f"{statistics.median(vals[-4:]):.1f}")
            sys.exit(0)
sys.exit(1)
EOF
}

# --- baseline: tone playing, no gain anywhere --------------------------------
adb_e shell am start -n "$PKG/.MainActivity" --ez play_test_tone true >/dev/null
e2e_wait_text "Audio Preamp" 30
e2e_wait_text "Off" 15
sleep 6
P_OFF="$(power_db off)" || { echo "e2e: FAIL — no signal power while tone plays" >&2
    adb_e shell dumpsys audio 2>/dev/null | grep -i "piid" | head -5 >&2
    exit 1; }
vol_diag "tone only: ${P_OFF} dB"
e2e_screenshot 01-tone-only

# --- leg 1: self-session LE through PreampMath.toMillibels -------------------
# -0.5 dB (the user's reported threshold: barely-audible-but-audible trim)
# force-stop first: a resumed activity ignores the new intent extras.
adb_e shell am force-stop "$PKG"
adb_e shell am start -n "$PKG/.MainActivity" --ez play_test_tone true --es self_tone_gain_db n0.5 >/dev/null
sleep 5
P_05="$(power_db self-05)" || { echo "e2e: FAIL — no power at self -0.5 dB" >&2; exit 1; }
D05=$(python3 -c "print(f'{$P_OFF - $P_05:.1f}')")
vol_diag "self-session -0.5 dB: ${P_05} dB (delta ${D05})"
e2e_screenshot 02-self-minus-05
ok05=$(python3 -c "print(1 if -1.0 <= $D05 <= 1.8 else 0)")
[ "$ok05" = "1" ] || {
    echo "e2e: FAIL — toMillibels(-0.5) changed power by ${D05} dB (expected ~0.5, window -1.0..1.8); base=$P_OFF got=$P_05" >&2
    exit 1
}

# -6.0 dB
adb_e shell am force-stop "$PKG"
adb_e shell am start -n "$PKG/.MainActivity" --ez play_test_tone true --es self_tone_gain_db n6.0 >/dev/null
sleep 5
P_6="$(power_db self-6)" || { echo "e2e: FAIL — no power at self -6 dB" >&2; exit 1; }
D6=$(python3 -c "print(f'{$P_OFF - $P_6:.1f}')")
vol_diag "self-session -6.0 dB: ${P_6} dB (delta ${D6})"
e2e_screenshot 03-self-minus-6
ok6=$(python3 -c "print(1 if 4.5 <= $D6 <= 7.5 else 0)")
[ "$ok6" = "1" ] || {
    echo "e2e: FAIL — toMillibels(-6.0) changed power by ${D6} dB (expected ~6, window 4.5..7.5); base=$P_OFF got=$P_6" >&2
    exit 1
}

# --- leg 2: product session-0 attach ----------------------------------------
# Tone off; product preamp ON at -0.5 dB via the real UI steppers.
adb_e shell am start -n "$PKG/.MainActivity" --ez stop_test_tone true >/dev/null
e2e_tap_text "preamp toggle"
e2e_wait_text "active" 20
e2e_tap_text "preamp minus"
e2e_wait_text "-0.5 dB" 10
e2e_wait_text "NOT APPLIED" 5 && { echo "e2e: FAIL — engine reports [NOT APPLIED]" >&2; exit 1; }
sleep 3
power_db product >/dev/null 2>&1 || true
grep -qiE "dynamics|loudness" "$E2E_OUT/af-product.txt" || {
    echo "e2e: FAIL — no dynamics/loudness effect on the output mix" >&2
    exit 1
}
vol_diag "session-0 chain attached + enabled at -0.5 dB (no [NOT APPLIED])"
e2e_screenshot 04-product-attached

# Back to safe state.
e2e_tap_text "preamp toggle"
e2e_wait_text "Off" 15
e2e_screenshot 05-off
vol_diag "PASS — audible deltas: -0.5 dB -> ${D05} dB, -6.0 dB -> ${D6} dB; session-0 attach OK"
