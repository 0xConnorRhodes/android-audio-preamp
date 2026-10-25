#!/usr/bin/env bash
# Ear-safety check: with the preamp ATTENUATING, every death path of the app
# must pause media instead of letting it jump to full volume.
#
#  A. in-app dispatchMediaKeyEvent pause (crash handler / disable paths)
#  B. SIGKILL of the main process (in-app kill intent) -> the shell-uid
#     Shizuku watchdog pauses
#
# Observed via TestSessionActivity — a real ACTIVE MediaSession running in
# the separate :testsession process, which survives the main process death.
#
# adbd RULE: never switch adb root/unroot AFTER starting the shell-uid
# shizuku_server — restarting adbd kills its orphaned children (the server).
# Do all root work first, unroot, then start the server.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"
PKG="${E2E_PKG:?}"
SZ=moe.shizuku.privileged.api

diag() { echo "[04] $*"; }

# --- 1. Install Shizuku if missing.
if ! adb_e shell pm path "$SZ" >/dev/null 2>&1; then
    url=$(curl -sL https://api.github.com/repos/RikkaApps/Shizuku/releases/latest | python3 -c '
import json,sys
d=json.load(sys.stdin)
urls=[a["browser_download_url"] for a in d["assets"] if a["name"].endswith(".apk")]
print(next((u for u in urls if "universal" in u), urls[0]))') \
        || { echo "e2e: no shizuku release url" >&2; exit 1; }
    curl -sL -o /tmp/shizuku.apk "$url" && adb_e install -r -g /tmp/shizuku.apk >/dev/null
fi

# --- 2. Clean state (root only to reap any leftover server, then unroot:
# NEVER switch adbd mode after the shell server starts — adbd restart kills
# its orphaned children).
adb_e root >/dev/null 2>&1; sleep 2; adb_e wait-for-device >/dev/null 2>&1 || true
adb_e shell "pkill -f shizuku_server" >/dev/null 2>&1 || true
sleep 1
adb_e unroot >/dev/null 2>&1; sleep 3; adb_e wait-for-device >/dev/null 2>&1 || true
adb_e shell pm clear "$PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true

# --- 3. Shizuku server as SHELL uid (watchdog host), then the surviving
# test session in the separate :testsession process.
APKDIR=$(adb_e shell pm path "$SZ" </dev/null | head -1 | sed 's/package://' | tr -d '\r' | xargs dirname)
ABI=$(adb_e shell getprop ro.product.cpu.abi | tr -d '\r')
adb_e shell "setsid $APKDIR/lib/$ABI/libshizuku.so >/dev/null 2>&1 < /dev/null &" || true
sleep 8
adb_e shell "ps -A | grep shizuku_server" | tee "$E2E_OUT/shizuku-ps.txt"
adb_e shell am start -n "$PKG/.TestSessionActivity" >/dev/null
e2e_wait_text "session-state: playing" 30

# --- 4. Enable at -0.5 dB; the Grant button shows while attenuating without
# permission; grant -> watchdog arms.
adb_e shell am start -n "$PKG/.MainActivity" >/dev/null
e2e_wait_text "Audio Preamp" 30
e2e_tap_text "preamp toggle"
sleep 4
e2e_tap_text "preamp minus"
e2e_wait_text "active -0.5" 20
if e2e_text_on_screen "Grant Shizuku access"; then
    e2e_tap_text "Grant Shizuku access"; sleep 3
    for label in "Allow all the time" "ALLOW" "Allow"; do
        if e2e_text_on_screen "$label"; then e2e_tap_text "$label"; break; fi
    done
fi
e2e_wait_text "watchdog" 30   # status card must show the watchdog armed
e2e_screenshot 01-armed

# --- 5. Path A: in-app dispatchMediaKeyEvent pause.
adb_e shell am start -n "$PKG/.MainActivity" --ez safety_test_pause true >/dev/null
sleep 2
adb_e shell am start -n "$PKG/.TestSessionActivity" >/dev/null
e2e_wait_text "session-state: paused" 20
diag "A: in-app pause reached the session"

# resume via shell media key
adb_e shell input keyevent 126
e2e_wait_text "session-state: playing" 20

# --- 6. Path B: SIGKILL the main process (in-app kill intent); the
# shell-uid watchdog must pause the session. Timing is reported: death ->
# pause is the loud-gap window.
adb_e logcat -c
T0=$(date +%s%3N)
adb_e shell am start -n "$PKG/.MainActivity" --ez safety_test_kill true >/dev/null
sleep 4
# The kill races AMS's pending activity start — explicitly bring the
# surviving test session back to front to read its state.
adb_e shell am start -n "$PKG/.TestSessionActivity" >/dev/null
e2e_wait_text "session-state: paused" 20
T1=$(date +%s%3N)
diag "kill -> paused text: $((T1 - T0))ms"
adb_e shell logcat -d > "$E2E_OUT/logcat.txt" 2>&1
grep -q "PreampWatchdog" "$E2E_OUT/logcat.txt" && diag "watchdog fired (logcat)" || \
    echo "[04] WARN: pause observed but no PreampWatchdog logline"
e2e_screenshot 02-paused-after-kill
diag "B: watchdog paused media after SIGKILL"
