#!/usr/bin/env bash
# Perceived-volume check: play a tone through the media path, then measure
# the AudioFlinger mixer's signal power with the preamp at 0 / -0.5 / -6 dB.
#
# This is the assertion that catches a unit bug the UI cannot: the status
# line reads "active -6.0 dB" even when the effect is really applying
# -600 dB (the v16 regression — DP input gain got slider*100). Power must
# track the slider in ~dB steps; a 100x error shows up as a ~50 dB drop.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"
PKG="${E2E_PKG:?}"

vol_diag() { echo "[05-volume] $*"; }

# --- tone through the normal media path (AudioTrack -> AudioFlinger) -----
adb_e shell "pm clear $PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true

# 8 s 440 Hz sine at ~-3.3 dBFS (looped: gaps land in ~1 of 27 1s buckets;
# the median rejects them).
if ! adb_e shell "[ -f /data/local/tmp/tone.wav ]" ; then
    python3 -c "
import wave, math, struct
w = wave.open('/tmp/e2e_tone.wav', 'w')
w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
w.writeframes(b''.join(struct.pack('<h', int(22000*math.sin(2*math.pi*440*i/44100))) for i in range(44100*8)))
w.close()"
    adb_e push /tmp/e2e_tone.wav /data/local/tmp/tone.wav >/dev/null
fi
adb_e shell 'while true; do stagefright -a /data/local/tmp/tone.wav 2>/dev/null; done' &
TONE_JOB=$!
cleanup() { kill "$TONE_JOB" 2>/dev/null; adb_e shell pkill -f stagefright 2>/dev/null; }
trap cleanup EXIT
sleep 4

# --- power measurement ----------------------------------------------------
# Median of the newest 8 one-second buckets from the first live mixer
# thread's "Signal power history (resolution: 1000.0 ms)" block. Values are
# in dB, appended oldest->newest; timestamped lines only (skips the ASCII
# histogram that follows).
power_db() {
    adb_e shell dumpsys media.audio_flinger 2>/dev/null > "$E2E_OUT/af-$1.txt"
    python3 - "$E2E_OUT/af-$1.txt" <<'EOF'
import re, sys, statistics
txt = open(sys.argv[1], errors="replace").read()
best = None
for m in re.finditer(r"Signal power history \(resolution: 1000\.0 ms\):\n((?:\s*\d+-\d+ \d+:\d+:\d+\.\d+:.*\n)+)", txt):
    vals = [float(v) for v in re.findall(r"\[\s*(-?\d+\.?\d*)", m.group(1))]
    if vals and (best is None or len(vals) > len(best)):
        best = vals
if not best:
    sys.exit(1)
print(f"{statistics.median(best[-8:]):.1f}")
EOF
}

# --- baseline: preamp OFF --------------------------------------------------
# force_le: the AOSP emulator DynamicsProcessing sw impl accepts input gain
# without processing it (see PreampEngine.forceLoudnessEnhancer), so the
# measurable path on an AVD is the LoudnessEnhancer fallback. On real
# devices the DP path applies for real.
adb_e shell am start -n "$PKG/.MainActivity" --ez force_le true >/dev/null
e2e_wait_text "Audio Preamp" 30
e2e_wait_text "Off" 15
sleep 4
P_OFF="$(power_db off)" || { echo "e2e: FAIL — no signal power in audio_flinger dump" >&2; exit 1; }
vol_diag "preamp off: ${P_OFF} dB"
e2e_screenshot 01-off

# --- ON at -0.5 dB (the user's reported threshold) -------------------------
e2e_tap_text "preamp toggle"
e2e_wait_text "active" 20
e2e_tap_text "preamp minus"
e2e_wait_text "-0.5 dB" 10
sleep 4
P_05="$(power_db 05)" || { echo "e2e: FAIL — no power at -0.5 dB" >&2; exit 1; }
vol_diag "-0.5 dB setting: ${P_05} dB"
e2e_screenshot 02-minus-05

D05=$(python3 -c "print(f'{$P_OFF - $P_05:.1f}')")
ok05=$(python3 -c "print(1 if -1.5 <= $D05 <= 1.8 else 0)")
[ "$ok05" = "1" ] || {
    echo "e2e: FAIL — -0.5 dB setting changed power by ${D05} dB (expected ~0.5, window -1.5..1.8); off=$P_OFF got=$P_05" >&2
    exit 1
}

# --- -6.0 dB ----------------------------------------------------------------
for i in $(seq 11); do e2e_tap_text "preamp minus"; sleep 0.25; done
e2e_wait_text "-6.0 dB" 10
sleep 4
P_6="$(power_db 6)" || { echo "e2e: FAIL — no power at -6 dB" >&2; exit 1; }
vol_diag "-6.0 dB setting: ${P_6} dB"
e2e_screenshot 03-minus-6

D6=$(python3 -c "print(f'{$P_OFF - $P_6:.1f}')")
ok6=$(python3 -c "print(1 if 4.5 <= $D6 <= 7.5 else 0)")
[ "$ok6" = "1" ] || {
    echo "e2e: FAIL — -6.0 dB setting changed power by ${D6} dB (expected ~6, window 4.5..7.5); off=$P_OFF got=$P_6" >&2
    exit 1
}

# Effect really sits on the output mix (scenario 02's check, repeated here
# so this scenario stands alone as the mechanism + magnitude proof).
grep -qiE "dynamics|loudness" "$E2E_OUT/af-6.txt" || {
    echo "e2e: FAIL — no dynamics/loudness effect in audio_flinger dump" >&2
    exit 1
}

# Back to safe state.
e2e_tap_text "preamp toggle"
e2e_wait_text "Off" 15
e2e_screenshot 04-off-again
vol_diag "PASS — power deltas: -0.5 dB -> ${D05} dB, -6.0 dB -> ${D6} dB"
