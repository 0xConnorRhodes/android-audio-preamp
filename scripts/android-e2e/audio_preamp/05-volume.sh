#!/usr/bin/env bash
# Perceived-volume check, measured from the emulator's REAL audio output.
#
# The scenario drives the product preamp through the actual UI (toggle +
# steppers) while QEMU's wav audio backend captures everything the AVD
# plays. Each slider regime gets its own window of captured samples; the
# RMS must drop by the dialed amount: -6.0 dB at "-6", ~-0.5 dB at "-0.5".
# This is the assertion that catches a unit bug the UI cannot: v16 showed
# "active -6.0 dB" while really applying -600 dB (slider*100 — silence).
#
# REQUIREMENT: the emulator must be booted with the wav audio backend, e.g.
#   QEMU_AUDIO_DRV=wav QEMU_WAV_PATH=/tmp/emuaudio.wav \
#     emulator -avd forge-test-audio_preamp -no-window -no-boot-anim \
#       -gpu swiftshader_indirect -no-snapshot-save -port 5674 &
# (plain `-no-audio` AVDs have no audio path to measure; their AudioFlinger
# power history is also unreliable — it freezes regardless of stream volume).
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"
PKG="${E2E_PKG:?}"
WAV="${E2E_WAV:-/tmp/emuaudio.wav}"

vol_diag() { echo "[05-volume] $*"; }

[ -p "$WAV" ] || [ -f "$WAV" ] || {
    echo "e2e: FAIL — $WAV missing; boot the emulator with QEMU_AUDIO_DRV=wav (see header)" >&2
    exit 1
}

# RMS of the LAST <secs> of captured audio before byte offset <pos>
# (the wav is streaming: 44-byte header, stereo s16le 44.1 kHz = 176400 B/s).
rms_db() { # TAG POS SECS -> prints absolute dB-ish RMS value
    python3 - "$WAV" "$2" "$3" <<'EOF'
import struct, math, sys
path, pos, secs = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
win = secs * 176400
with open(path, "rb") as f:
    f.seek(44 + max(0, pos - 44 - win))
    d = f.read(win)
smp = struct.unpack(f"<{len(d)//2}h", d[: len(d)//2*2])
r = math.sqrt(sum(x*x for x in smp) / len(smp)) if smp else 0.0
print(r if r > 0 else 0.000001)
EOF
}

# --- start: tone playing, preamp OFF -----------------------------------------
adb_e shell "pm clear $PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb_e shell am start -n "$PKG/.MainActivity" --ez play_test_tone true >/dev/null
e2e_wait_text "Audio Preamp" 30
e2e_wait_text "Off" 15
sleep 16   # settle: wav lag + steady regime
L1=$(stat -c %s "$WAV")
R1=$(rms_db base "$L1" 4)
R1b=$(rms_db base "$L1" 4)
[ "$(python3 -c "print(1 if $R1 > 1 else 0)")" = "1" ] || {
    echo "e2e: FAIL — captured audio is silent while the tone should play (wav backend producing nothing?)" >&2
    exit 1
}
vol_diag "tone only: rms $R1 (re-read $R1b)"
e2e_screenshot 01-tone-only

# --- product preamp ON at -6.0 dB through the real UI -------------------------
e2e_tap_text "preamp toggle"
e2e_wait_text "active" 20
for i in $(seq 12); do e2e_tap_text "preamp minus"; sleep 0.2; done
e2e_wait_text "-6.0 dB" 10
sleep 3
adb_e shell uiautomator dump /data/local/tmp/u05.xml >/dev/null 2>&1
if adb_e shell cat /data/local/tmp/u05.xml 2>/dev/null | grep -q "NOT APPLIED"; then
    echo "e2e: FAIL — engine reports [NOT APPLIED]" >&2
    exit 1
fi
sleep 16
L2=$(stat -c %s "$WAV")
R2=$(rms_db six "$L2" 4)
D6=$(python3 -c "print(f'{20 * __import__(\"math\").log10($R1 / $R2):.2f}')")
vol_diag "-6.0 dB setting: rms $R2 (delta ${D6} dB)"
e2e_screenshot 02-minus-6
ok6=$(python3 -c "print(1 if 4 <= $D6 <= 8 else 0)")
[ "$ok6" = "1" ] || {
    echo "e2e: FAIL — -6.0 dB setting changed captured output by ${D6} dB (expected ~6, window 4..8)" >&2
    exit 1
}

# --- -0.5 dB: the user's fine-control threshold --------------------------------
for i in $(seq 11); do e2e_tap_text "preamp plus"; sleep 0.2; done
e2e_wait_text "-0.5 dB" 10
sleep 16
L3=$(stat -c %s "$WAV")
R3=$(rms_db half "$L3" 4)
D05=$(python3 -c "print(f'{20 * __import__(\"math\").log10($R1 / $R3):.2f}')")
vol_diag "-0.5 dB setting: rms $R3 (delta ${D05} dB)"
e2e_screenshot 03-minus-05
ok05=$(python3 -c "print(1 if -1.0 <= $D05 <= 2.0 else 0)")
[ "$ok05" = "1" ] || {
    echo "e2e: FAIL — -0.5 dB setting changed captured output by ${D05} dB (expected ~0.5, window -1.0..2.0)" >&2
    exit 1
}

# Effect chain must be on the output mix (mechanism check).
adb_e shell dumpsys media.audio_flinger 2>/dev/null > "$E2E_OUT/af-final.txt"
grep -qiE "dynamics|loudness" "$E2E_OUT/af-final.txt" || {
    echo "e2e: FAIL — no dynamics/loudness effect on the output mix" >&2
    exit 1
}

# Back to safe state.
e2e_tap_text "preamp toggle"
e2e_wait_text "Off" 15
adb_e shell am start -n "$PKG/.MainActivity" --ez stop_test_tone true >/dev/null
e2e_screenshot 04-off
vol_diag "PASS — captured-output deltas: -6.0 dB -> ${D6} dB, -0.5 dB -> ${D05} dB"
