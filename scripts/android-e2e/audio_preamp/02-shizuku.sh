#!/usr/bin/env bash
# Full-mechanism check: install Shizuku on the emulator, start its server
# (root via adbd on emulator images, using the native starter shipped in the
# APK lib dir — Shizuku 13.6's "start by connecting to a computer" command),
# grant our app permission through the dialog, then verify via
# dumpsys media.audio_flinger that a loudness effect is attached to the
# global output mix, and that setGain round-trips into the status card.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"
PKG="${E2E_PKG:?}"
SZ=moe.shizuku.privileged.api

diag() { echo "[02] $*"; }

# --- 1. Install Shizuku (universal apk from the latest GitHub release).
if ! adb_e shell pm path "$SZ" >/dev/null 2>&1; then
    diag "downloading shizuku"
    url=$(curl -sL https://api.github.com/repos/RikkaApps/Shizuku/releases/latest | python3 -c '
import json,sys
d=json.load(sys.stdin)
urls=[a["browser_download_url"] for a in d["assets"] if a["name"].endswith(".apk")]
print(next((u for u in urls if "universal" in u), urls[0]))') \
        || { echo "e2e: no shizuku release url" >&2; exit 1; }
    diag "url: $url"
    curl -sL -o /tmp/shizuku.apk "$url" || { echo "e2e: shizuku download failed" >&2; exit 1; }
    ls -l /tmp/shizuku.apk
    adb_e install -r -g /tmp/shizuku.apk || { echo "e2e: shizuku install failed" >&2; exit 1; }
fi

# --- 2. Start the Shizuku server if it isn't up (adb root works on emulator
# images). Shizuku 13.x's documented computer start command is its native
# starter .so inside the installed APK's lib dir.
if ! adb_e shell "ps -A | grep -q shizuku_server"; then
    adb_e root >/dev/null 2>&1
    sleep 3
    adb_e wait-for-device >/dev/null 2>&1
    APKDIR=$(adb_e shell pm path "$SZ" </dev/null | head -1 | sed 's/package://' | tr -d '\r' | xargs dirname)
    ABI=$(adb_e shell getprop ro.product.cpu.abi | tr -d '\r')
    STARTER="$APKDIR/lib/$ABI/libshizuku.so"
    diag "starter: $STARTER"
    adb_e shell "ls $APKDIR/lib/$ABI/" | tee "$E2E_OUT/shizuku-libs.txt"
    adb_e shell "setsid $STARTER >/dev/null 2>&1 < /dev/null &" || true
    sleep 8
fi
adb_e shell "ps -A | grep -i shizuku" | tee "$E2E_OUT/shizuku-ps.txt"

# --- 3. Drive the app: enable -> (request -> allow) -> active.
adb_e shell pm clear "$PKG" >/dev/null          # deterministic state
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "Audio Preamp" 30
e2e_tap_text "preamp toggle"
sleep 4
e2e_dump > "$E2E_OUT/after-enable.xml"
if e2e_text_on_screen "Grant Shizuku access"; then
    e2e_tap_text "Grant Shizuku access"
    sleep 3
    # Shizuku's grant dialog (label varies by version/locale).
    e2e_dump > "$E2E_OUT/grant-dialog.xml"
    for label in "Allow all the time" "ALLOW" "Allow" "允许"; do
        if e2e_text_on_screen "$label"; then e2e_tap_text "$label"; diag "tapped '$label'"; break; fi
    done
fi
e2e_wait_text "active" 30
e2e_screenshot 01-active

# --- 4. setGain round-trip: center tap = -4.5 dB.
center="$(e2e_node_center "preamp gain")"
adb_e shell input tap $center
e2e_wait_text "active -4.5" 10
e2e_screenshot 02-gain-applied

# --- 5. Mechanism proof: the effect sits on the global output mix.
adb_e shell dumpsys media.audio_flinger > "$E2E_OUT/audio_flinger.txt" 2>&1
if grep -qi loudness "$E2E_OUT/audio_flinger.txt"; then
    diag "loudness effect present on the output mix"
else
    echo "e2e: FAIL — no loudness effect in dumpsys media.audio_flinger" >&2
    exit 1
fi
