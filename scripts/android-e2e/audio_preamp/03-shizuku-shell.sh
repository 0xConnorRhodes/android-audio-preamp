#!/usr/bin/env bash
# Fallback host: Shizuku server running as SHELL uid (exactly like the
# phone's wireless-debugging mode — no root). The app is forced onto the
# Shizuku host via EXTRA_FORCE_SHIZUKU and the effect must still attach.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"
PKG="${E2E_PKG:?}"
SZ=moe.shizuku.privileged.api

diag() { echo "[03] $*"; }

# --- 1. Install Shizuku if missing (universal apk, latest GitHub release).
if ! adb_e shell pm path "$SZ" >/dev/null 2>&1; then
    url=$(curl -sL https://api.github.com/repos/RikkaApps/Shizuku/releases/latest | python3 -c '
import json,sys
d=json.load(sys.stdin)
urls=[a["browser_download_url"] for a in d["assets"] if a["name"].endswith(".apk")]
print(next((u for u in urls if "universal" in u), urls[0]))') \
        || { echo "e2e: no shizuku release url" >&2; exit 1; }
    diag "installing shizuku: $url"
    curl -sL -o /tmp/shizuku.apk "$url" || { echo "e2e: shizuku download failed" >&2; exit 1; }
    adb_e install -r -g /tmp/shizuku.apk || { echo "e2e: shizuku install failed" >&2; exit 1; }
fi

# --- 2. (Re)start the Shizuku server as SHELL uid: kill any root instance,
# unroot adbd, then run the native starter as plain shell (wireless-debugging
# equivalent).
adb_e root >/dev/null 2>&1; sleep 2; adb_e wait-for-device >/dev/null 2>&1 || true
adb_e shell "pkill -f shizuku_server" >/dev/null 2>&1 || true
sleep 1
adb_e unroot >/dev/null 2>&1
sleep 3; adb_e wait-for-device >/dev/null 2>&1 || true
APKDIR=$(adb_e shell pm path "$SZ" </dev/null | head -1 | sed 's/package://' | tr -d '\r' | xargs dirname)
ABI=$(adb_e shell getprop ro.product.cpu.abi | tr -d '\r')
STARTER="$APKDIR/lib/$ABI/libshizuku.so"
diag "starter: $STARTER (adbd: $(adb_e shell id </dev/null | cut -d'(' -f2 | cut -d= -f2 | tr -d ' )\r'))"
adb_e shell "setsid $STARTER >/dev/null 2>&1 < /dev/null &" || true
sleep 8
adb_e shell "ps -A | grep -i shizuku" | tee "$E2E_OUT/shizuku-ps.txt"
grep -q "^root" "$E2E_OUT/shizuku-ps.txt" 2>/dev/null && \
    { echo "e2e: FAIL — shizuku_server is root, expected shell" >&2; exit 1; }

# --- 3. Drive the app: enable -> (request -> allow) -> force Shizuku host.
adb_e shell pm clear "$PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "Audio Preamp" 30
e2e_tap_text "preamp toggle"
sleep 4
e2e_dump > "$E2E_OUT/after-enable.xml"
# Force the Shizuku host first (kills the in-app engine); THEN the grant
# button appears (engine empty, Shizuku running without permission).
# start-foreground-service can't hit a non-exported service from shell — the
# exported activity forwards the flag.
adb_e shell "am start -n $PKG/.MainActivity --ez force_shizuku true" >/dev/null
sleep 4
e2e_dump > "$E2E_OUT/after-force.xml"
if e2e_text_on_screen "Grant Shizuku access"; then
    e2e_tap_text "Grant Shizuku access"
    sleep 3
    e2e_dump > "$E2E_OUT/grant-dialog.xml"
    for label in "Allow all the time" "ALLOW" "Allow"; do
        if e2e_text_on_screen "$label"; then e2e_tap_text "$label"; diag "tapped '$label'"; break; fi
    done
fi
e2e_wait_text "Shizuku)" 30   # "active X dB (…, uid 2000, Shizuku)"
e2e_screenshot 01-active-shelluid

# --- 4. Mechanism proof as shell uid.
adb_e shell dumpsys media.audio_flinger > "$E2E_OUT/audio_flinger.txt" 2>&1
if grep -qiE "dynamics|loudness" "$E2E_OUT/audio_flinger.txt"; then
    diag "effect present on the output mix via shell-uid Shizuku"
else
    echo "e2e: FAIL — no dynamics/loudness effect in dumpsys media.audio_flinger" >&2
    exit 1
fi
