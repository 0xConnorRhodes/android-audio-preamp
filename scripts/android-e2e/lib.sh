#!/usr/bin/env bash
# Shared helpers for android-e2e scenario scripts (scripts/android-e2e/<app>/*.sh).
#
# The android-e2e harness sets ANDROID_SERIAL and E2E_OUT before running a
# scenario; source this file from your scenario to get the helpers:
#
#   . "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"
#
# Deterministic checks only — the dump (uiautomator XML) owns "is X on
# screen"; screenshots + the optional --vision pass own "does it look right".
set -euo pipefail

: "${ANDROID_SERIAL:?must be set by android-e2e}"
: "${E2E_OUT:?must be set by android-e2e}"
E2E_PKG="${E2E_PKG:-}"

adb_e() { adb -s "$ANDROID_SERIAL" "$@"; }

# Raw UI XML on stdout. Dumps to a file on the device first: uiautomator's
# "dumped to:" status line would otherwise pollute /dev/tty output.
# The old file is removed BEFORE dumping and the result retried: a focused
# text field's blinking cursor (and other periodic accessibility events) can
# keep uiautomator from reaching an idle state — on such a failure the old
# file would be cat'd back as seemingly-fresh stale XML (the source of
# phantom "node not found" / "still on screen" failures).
# The dump lands in /data/local/tmp, not /sdcard: dumping to /sdcard
# intermittently produced truncated trees (folders missing from large
# listings) and the file itself shows up in DocumentsUI folder listings.
e2e_dump() {
    local out i
    for i in 1 2 3; do
        adb_e shell "rm -f /data/local/tmp/e2e_dump.xml" >/dev/null 2>&1
        if out=$(adb_e shell "uiautomator dump /data/local/tmp/e2e_dump.xml >/dev/null 2>&1; [ -f /data/local/tmp/e2e_dump.xml ] && cat /data/local/tmp/e2e_dump.xml"); then
            if [ -n "$out" ]; then
                printf '%s' "$out"
                return 0
            fi
        fi
        sleep 0.5
    done
    echo "e2e: uiautomator dump failed" >&2
    return 1
}

# Substring match against every text/content-desc attribute value on screen.
# Attribute values containing a literal double quote (e.g. the search empty
# state 'No notes match "zzquiz".') are emitted by uiautomator with SINGLE
# quotes — match both quoting styles.
e2e_text_on_screen() { # SUBSTRING
    e2e_dump | grep -oE "(text|content-desc)=(\"[^\"]*\"|'[^']*')" |
        sed -E "s/^[^=]+=//; s/^\"//; s/\"\$//; s/^'//; s/'\$//" |
        grep -qF -- "$1"
}

# Wait until a node whose text or content-desc contains SUBSTRING shows up.
e2e_wait_text() { # SUBSTRING [TIMEOUT_S]
    local text="$1" timeout="${2:-20}" waited=0
    while true; do
        if e2e_text_on_screen "$text"; then return 0; fi
        if [ "$waited" -ge "$timeout" ]; then
            echo "e2e: timed out after ${timeout}s waiting for text: $text" >&2
            e2e_dump | head -c 4000 >&2 || true
            return 1
        fi
        sleep 1
        waited=$((waited + 1))
    done
}

e2e_assert_text() { # SUBSTRING — immediate check, no polling
    e2e_text_on_screen "$1" || {
        echo "e2e: assertion failed, text not on screen: $1" >&2
        return 1
    }
}

# Poll until SUBSTRING is GONE (recomposition lag right after a
# navigation/mutation makes an immediate assert flaky), then it must
# really be absent.
e2e_wait_gone() { # SUBSTRING [TIMEOUT_S]
    local text="$1" timeout="${2:-10}" waited=0
    while true; do
        if ! e2e_text_on_screen "$text"; then return 0; fi
        if [ "$waited" -ge "$timeout" ]; then
            echo "e2e: timed out after ${timeout}s waiting for text to clear: $text" >&2
            e2e_dump | head -c 4000 >&2 || true
            return 1
        fi
        sleep 1
        waited=$((waited + 1))
    done
}

# Center of the node with text/content-desc == TARGET, printed as "x y".
e2e_node_center() { # TARGET
    e2e_dump | E2E_TARGET="$1" python3 -c '
import os, re, sys
xml = sys.stdin.read()
target = os.environ["E2E_TARGET"]
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    tm = re.search(r"text=\"([^\"]*)\"", tag)
    dm = re.search(r"content-desc=\"([^\"]*)\"", tag)
    if target not in (tm and tm.group(1), dm and dm.group(1)):
        continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm:
        continue
    x1, y1, x2, y2 = map(int, bm.groups())
    print((x1 + x2) // 2, (y1 + y2) // 2)
    break
else:
    sys.exit(f"node not found: {target}")
'
}

# Display size as "W H" from wm size, read fresh on every call. When a
# wm-size override is active the raw output carries BOTH the physical and
# override lines; stripping non-digits glues them together ("1080x23402076")
# and callers' arithmetic blows up — so parse per-line and prefer the
# OVERRIDE (the effective display), falling back to physical.
e2e_disp_size() {
    local s
    s=$(adb_e shell wm size 2>/dev/null | tr -d '\r' | sed -nE 's/.*(Override|Physical) size: ([0-9]+x[0-9]+).*/\2/p' | tail -1)
    echo "${s%%x*} ${s#*x}"
}

# Type the fixture feed URL into the add-feed dialog and subscribe.
# Pooled-AVD IMEs drop characters under host load (v88 learning): verify
# the field contents from the dump, clear + retype on truncation, and give
# up loudly after three attempts.
e2e_subscribe_feed_url() { # URL
    local url="$1" i
    for i in 1 2 3; do
        adb_e shell "input text '$url'"
        sleep 1
        if e2e_dump | grep -q "text=\"$url\""; then
            e2e_tap_text "Subscribe"
            return 0
        fi
        # truncated: cursor sits at the typed end — wipe the field and retry
        adb_e shell input keyevent 123   # MOVE_END
        for _ in $(seq 1 40); do adb_e shell input keyevent 67; done  # DEL
    done
    echo "e2e: FAIL — IME kept dropping characters typing $url" >&2
    exit 1
}

# Posture-adaptive player gestures. The phone-fixed coordinates these
# replace (y=2250 on a 1080x2340 display) MISS on the unfolded fold
# (2076x2152 — the start y is past the bottom edge, so Android cancels the
# gesture and the queue sheet never opens). y = h-140 clears the gesture
# pill on every posture; fractions track the original phone proportions.
e2e_swipe_player_up() { # swipe up on the player's lower strip → queue sheet
    local w h; read -r w h <<< "$(e2e_disp_size)"
    adb_e shell input swipe $((w / 2)) $((h - 140)) $((w / 2)) $((h * 30 / 100)) 300
}
e2e_swipe_player_up_short() { # ~300px upward swipe (sheet commit threshold)
    local w h; read -r w h <<< "$(e2e_disp_size)"
    adb_e shell input swipe $((w / 2)) $((h - 140)) $((w / 2)) $((h - 440)) 250
}
e2e_swipe_player_down() { # swipe down on the player cover → collapse to list
    local w h; read -r w h <<< "$(e2e_disp_size)"
    adb_e shell input swipe $((w / 2)) $((h * 38 / 100)) $((w / 2)) $((h - 140)) 300
}
e2e_swipe_player_left() { # horizontal swipe on the lower strip (no-op check)
    local w h; read -r w h <<< "$(e2e_disp_size)"
    adb_e shell input swipe $((w * 79 / 100)) $((h - 140)) $((w * 14 / 100)) $((h - 140)) 250
}

# Center of the Nth node (1-based) whose text/content-desc contains TARGET —
# for titles that legitimately appear twice (queue sheet: the NOW PLAYING
# card shows the current episode's title AND it can sit in UP NEXT).
e2e_node_center_nth() { # TARGET N
    e2e_dump | E2E_TARGET="$1" E2E_N="$2" python3 -c '
import os, re, sys
xml = sys.stdin.read()
target = os.environ["E2E_TARGET"]
nth = int(os.environ["E2E_N"])
seen = 0
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    tm = re.search(r"text=\"([^\"]*)\"", tag)
    dm = re.search(r"content-desc=\"([^\"]*)\"", tag)
    if target not in (tm and tm.group(1), dm and dm.group(1)):
        continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm:
        continue
    seen += 1
    if seen < nth:
        continue
    x1, y1, x2, y2 = map(int, bm.groups())
    print((x1 + x2) // 2, (y1 + y2) // 2)
    sys.exit(0)
sys.exit(f"node not found: {target} #{nth}")
'
}

# Bounds of the node with text/content-desc == TARGET, printed as "x1 y1 x2 y2".
e2e_node_bounds() { # TARGET
    e2e_dump | E2E_TARGET="$1" python3 -c '
import os, re, sys
xml = sys.stdin.read()
target = os.environ["E2E_TARGET"]
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    tm = re.search(r"text=\"([^\"]*)\"", tag)
    dm = re.search(r"content-desc=\"([^\"]*)\"", tag)
    if target not in (tm and tm.group(1), dm and dm.group(1)):
        continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm:
        continue
    print(" ".join(bm.groups()))
    break
else:
    sys.exit(f"node not found: {target}")
'
}

# Center of the first node with text/content-desc == TARGET whose bounds
# contain the y Y, printed as "x y": for a control that repeats on every
# row (a Play icon on each queue row) when another node with the same
# label can be on screen elsewhere (the mini player's own Play button).
# e2e_node_center would return whichever comes first in the dump.
e2e_node_center_at_y() { # TARGET Y
    e2e_dump | E2E_TARGET="$1" E2E_Y="$2" python3 -c '
import os, re, sys
xml = sys.stdin.read()
target = os.environ["E2E_TARGET"]
y = int(os.environ["E2E_Y"])
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    tm = re.search(r"text=\"([^\"]*)\"", tag)
    dm = re.search(r"content-desc=\"([^\"]*)\"", tag)
    if target not in (tm and tm.group(1), dm and dm.group(1)):
        continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm:
        continue
    x1, y1, x2, y2 = map(int, bm.groups())
    if y1 <= y <= y2:
        print((x1 + x2) // 2, (y1 + y2) // 2)
        break
else:
    sys.exit(f"node not found at y={y}: {target}")
'
}

# Like e2e_node_bounds, but the node's text/content-desc only has to
# CONTAIN TARGET (a long row title the caller knows a distinctive
# substring of; e2e_node_bounds is an exact match despite its doc).
# Promoted from notes/agenda-tab-swipe.sh's row_bounds.
e2e_node_bounds_substring() { # TARGET -> "x1 y1 x2 y2"
    e2e_dump | E2E_TARGET="$1" python3 -c '
import os, re, sys
xml = sys.stdin.read()
target = os.environ["E2E_TARGET"]
found = None
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    tm = re.search(r"text=\"([^\"]*)\"", tag)
    dm = re.search(r"content-desc=\"([^\"]*)\"", tag)
    if not any(target in v for v in (tm and tm.group(1), dm and dm.group(1)) if v):
        continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm:
        continue
    found = " ".join(bm.groups())
    break
if found is None:
    sys.exit(f"node not found (substring): {target}")
print(found)
'
}

# Status bar height in px from the WindowManager insets source ("" if unknown).
e2e_status_bar_height() {
    adb_e shell dumpsys window 2>/dev/null \
        | grep -m1 -oE 'type=statusBars frame=\[0,0\]\[[0-9]+,[0-9]+\]' \
        | sed -E 's/.*\[0,0\]\[[0-9]+,([0-9]+)\]/\1/' | tr -d '\r'
}

# Deterministic "not hidden by system bars" check. uiautomator dumps a node
# even when the status bar covers it (the audio_preamp v1 bug: the enable
# switch sat at y=66 == the emulator's status bar bottom, and only dumb luck
# kept the center-tap on the reachable half — taller status bars with camera
# cutouts swallow the whole switch).
e2e_assert_below_status_bar() { # TARGET
    local target="$1" sb x1 y1 x2 y2
    sb="$(e2e_status_bar_height)"; sb="${sb:-0}"
    read -r x1 y1 x2 y2 <<< "$(e2e_node_bounds "$target")"
    if [ "$sb" -gt 0 ] && [ "$y1" -lt "$sb" ]; then
        echo "e2e: FAIL — '$target' top y=$y1 is under the status bar (h=$sb)" >&2
        return 1
    fi
}

# Deterministic "fully on screen, no scrolling" check (gardening 2026-11-26,
# generalizing the notes schedule-deadline v105 Insert assert). Performs NO
# scrolling: it reads the node's bounds from one dump and the display size,
# and fails unless the whole rect is inside the viewport (0<=x1, 0<=y1,
# x2<=W, y2<=H, non-empty). The failure message carries the control's
# VISIBLE height (the part of its height inside the viewport, so a clipped
# control reads e.g. 49px of its full height) and the screen size. Use it
# on an overlay's primary/last control (a sheet's bottom row, a dialog's
# Save) instead of an outcome tap: an injected tap lands on a partly
# clipped button and passes while a finger cannot reach it.
e2e_assert_fully_visible() { # TARGET
    local target="$1" bounds x1 y1 x2 y2 w h vis_h vis_w
    bounds="$(e2e_node_bounds "$target")"
    read -r w h <<< "$(e2e_disp_size)"
    # No bounds in the dump means the control is not laid out on screen at
    # all (below a sheet fold it never enters the tree): that is a fail,
    # never a pass — empty arithmetic would otherwise slip through.
    if ! [[ "$bounds" =~ ^[0-9-]+\ [0-9-]+\ [0-9-]+\ [0-9-]+$ ]]; then
        echo "e2e: FAIL — '$target' has no bounds in the dump (not on screen without scrolling; screen ${w}x${h})" >&2
        return 1
    fi
    read -r x1 y1 x2 y2 <<< "$bounds"
    vis_h=$(( (y2 < h ? y2 : h) - (y1 > 0 ? y1 : 0) )); [ "$vis_h" -lt 0 ] && vis_h=0
    vis_w=$(( (x2 < w ? x2 : w) - (x1 > 0 ? x1 : 0) )); [ "$vis_w" -lt 0 ] && vis_w=0
    if [ "$x1" -lt 0 ] || [ "$y1" -lt 0 ] || [ "$x2" -gt "$w" ] || [ "$y2" -gt "$h" ] \
        || [ "$x2" -le "$x1" ] || [ "$y2" -le "$y1" ]; then
        echo "e2e: FAIL — '$target' not fully visible without scrolling (bounds $x1,$y1-$x2,$y2, visible ${vis_w}x${vis_h}px of $((x2 - x1))x$((y2 - y1))px, screen ${w}x${h})" >&2
        return 1
    fi
    echo "e2e: ok — '$target' fully visible without scrolling (bounds $x1,$y1-$x2,$y2, screen ${w}x${h})"
}

# Assert a node's boolean attribute (checked/enabled/…) — attribute order in
# the dump is not guaranteed, so extract the whole tag first.
e2e_node_attr() { # TARGET ATTR -> prints value
    e2e_dump | E2E_TARGET="$1" E2E_ATTR="$2" python3 -c '
import os, re, sys
xml = sys.stdin.read()
target, attr = os.environ["E2E_TARGET"], os.environ["E2E_ATTR"]
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    tm = re.search(r"text=\"([^\"]*)\"", tag)
    dm = re.search(r"content-desc=\"([^\"]*)\"", tag)
    if target not in (tm and tm.group(1), dm and dm.group(1)):
        continue
    am = re.search(attr + r"=\"([^\"]*)\"", tag)
    if am:
        print(am.group(1))
        break
else:
    sys.exit(f"node not found: {target}")
'
}

e2e_tap_text() { # TEXT — tap the center of the matching node
    # Retries: an animating control (a ticking seek slider, a spinner)
    # keeps uiautomator from idling and a dump can fail several times
    # in a row; one failed dump must not kill the whole scenario.
    local center i
    for i in 1 2 3 4 5; do
        if center=$(e2e_node_center "$1" 2>/dev/null); then
            adb_e shell input tap $center
            return 0
        fi
        sleep 1
    done
    echo "e2e: node not found after retries: $1" >&2
    return 1
}

# Like e2e_tap_text, but matches a node whose text/content-desc
# CONTAINS the target (for long banner/sentence nodes whose full text
# the caller only knows a distinctive substring of).
e2e_tap_text_substring() { # SUBSTRING
    # Retries, same reason as e2e_tap_text. The python consumes the WHOLE
    # dump before printing: an early exit closes the pipe on the still-
    # flushing `adb shell cat` and SIGPIPEs it (rc=141 under pipefail).
    local center i
    for i in 1 2 3 4 5; do
        center=$(e2e_dump | E2E_TARGET="$1" python3 -c '
import os, re, sys
xml = sys.stdin.read()
target = os.environ["E2E_TARGET"]
found = None
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    tm = re.search(r"text=\"([^\"]*)\"", tag)
    dm = re.search(r"content-desc=\"([^\"]*)\"", tag)
    if not any(target in v for v in (tm and tm.group(1), dm and dm.group(1)) if v):
        continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm:
        continue
    x1, y1, x2, y2 = map(int, bm.groups())
    found = f"{(x1 + x2) // 2} {(y1 + y2) // 2}"
    break
if found is None:
    sys.exit(f"node not found (substring): {target}")
print(found)
') && { adb_e shell input tap $center; return 0; }
        sleep 1
    done
    echo "e2e: node not found (substring) after retries: $1" >&2
    return 1
}

e2e_launch() { # component (pkg/.Activity) or bare package
    if [[ "$1" == */* ]]; then
        local comp="$1"
        # A relative class (.MainActivity) resolves against the package, but
        # Kotlin namespace and applicationId can differ (podcasts: renamed to
        # com.connor.podcasts while the applicationId stayed
        # com.connor.podcasts2). The harness exports the namespace; rewrite
        # relative components against it (no-op when they're equal).
        if [[ -n "${E2E_NS:-}" && "$comp" == */.* ]]; then
            comp="${comp%%/*}/${E2E_NS}.${comp#*/.}"
        fi
        adb_e shell am start -n "$comp" >/dev/null
    else
        adb_e shell monkey -p "$1" -c android.intent.category.LAUNCHER 1 >/dev/null
    fi
}

# --- e2e test-send marker (muse_assistant_proxy voice sends) ---------------
# A voice clip uploaded while files/e2e_test_mode exists in the app's
# data dir rides the wire marked e2e_test=true; /wear/voice routes
# marked clips to the syslog side chat — never Connor's main chat —
# and prefixes the delivered text with "E2E test:" (the marker file
# convention lives in UploadWorker.kt). Call *_on AFTER force-stopping
# the app and BEFORE the first launch; call *_off in your EXIT trap so
# Connor's own recordings are never marked. The app also ignores a
# marker older than 6h, so a scenario killed before cleanup cannot
# mark anything.
e2e_test_sends_on() { # PKG
    adb_e shell "run-as $1 touch files/e2e_test_mode" >/dev/null 2>&1 || true
}
e2e_test_sends_off() { # PKG
    adb_e shell "run-as $1 rm -f files/e2e_test_mode" >/dev/null 2>&1 || true
}

# Folded foldables: plain screencap grabs a stale display-0 buffer — capture
# every display and keep the one matching `wm size` (podcasts'
# 30-fold-queue-icon.sh / movie_player osd-fold-layout.sh pattern, promoted
# here so new scenarios don't copy it a third time).
e2e_screenshot_matching_display() { # NAME — PNG into $E2E_OUT
    local name="$1" want f
    want=$(adb_e shell wm size | tr -d '\r' | grep -oE '[0-9]+x[0-9]+' | head -1)
    adb_e shell "rm -f /data/local/tmp/e2e_cap*.png" >/dev/null 2>&1 || true
    for d in $(adb_e shell dumpsys SurfaceFlinger --display-id 2>/dev/null \
        | grep -oE 'Display [0-9]+' | grep -oE '[0-9]+'); do
        adb_e shell screencap -d "$d" -p "/data/local/tmp/e2e_cap-$d.png" >/dev/null 2>&1 || true
    done
    for f in $(adb_e shell "ls /data/local/tmp/e2e_cap*.png 2>/dev/null" | tr -d '\r'); do
        adb_e pull "$f" "$E2E_OUT/$(basename "$f")" >/dev/null 2>&1 || true
    done
    python3 - "$E2E_OUT" "$want" "$name" <<'PY'
import os, struct, sys
out, want, name = sys.argv[1], sys.argv[2], sys.argv[3]
wx, wy = map(int, want.split("x"))
match = None
for fn in sorted(os.listdir(out)):
    if not (fn.startswith("e2e_cap-") and fn.endswith(".png")):
        continue
    p = os.path.join(out, fn)
    with open(p, "rb") as f:
        head = f.read(33)
    if head[:8] != b"\x89PNG\r\n\x1a\n":
        continue
    w, h = struct.unpack(">II", head[16:24])
    if (w, h) == (wx, wy):
        match = p
if match is None:
    sys.exit(f"e2e: no captured display matches wm size {want}")
os.rename(match, os.path.join(out, name + ".png"))
for fn in os.listdir(out):
    if fn.startswith("e2e_cap-"):
        os.remove(os.path.join(out, fn))
print(name)
PY
}

e2e_screenshot() { # NAME — PNG into $E2E_OUT
    # sdcard + pull, not exec-out streaming: on multi-display AVDs (fold)
    # exec-out screencap prepends a "[Warning] Multiple displays..." text
    # banner to the stream, corrupting the PNG (see the foldables notes in
    # the android-dev skill).
    # Retry: under concurrent pooled instances the guest/adb is briefly
    # sluggish and a screencap or pull can fail — a silent set -e death
    # here killed a whole otherwise-green scenario (clock, 2026-11-14).
    local i
    for i in 1 2 3; do
        if adb_e shell "screencap -p /data/local/tmp/e2e_shot.png" \
            && adb_e pull /data/local/tmp/e2e_shot.png "$E2E_OUT/$1.png" >/dev/null \
            && [ -s "$E2E_OUT/$1.png" ]; then
            adb_e shell rm -f /data/local/tmp/e2e_shot.png >/dev/null 2>&1 || true
            return 0
        fi
        sleep 2
    done
    echo "e2e: screenshot $1 failed after 3 attempts" >&2
    return 1
}

# Dismiss the system "Viewing full screen / To exit, swipe down" immersive
# cling. Pooled AVDs boot a pristine profile every run, so the first
# edge-to-edge draw (app home on targetSdk 35) and the first immersive entry
# (a video player) each pop it once; while it is up its scrim marks the app's
# nodes invisibleToUser, so every dump/tap silently misfires. Call after
# e2e_launch and after any transition that enters immersive (e.g. BACK out of
# a playing video) when nodes start going missing.
e2e_dismiss_cling() {
    local i
    for i in 1 2 3 4 5; do
        if e2e_text_on_screen "Got it"; then
            e2e_tap_text "Got it" || true
            sleep 1
        fi
        e2e_text_on_screen "Got it" || return 0
        sleep 1
    done
}

# Swipe a scrolling Compose column until TARGET (text or content-desc) sits
# fully visible between the status bar and the bottom obstruction (the IME
# when shown, else near the screen bottom). Compose only puts near-viewport
# items in the dump, so "not in dump" is treated as "below the fold — keep
# swiping up", never as a terminal state. A target already ABOVE the top
# gets a downward swipe. Swipe start points cycle so one that lands on a
# Material slider (which can claim the gesture) cannot stall the hunt.
# Screen-size agnostic (reads wm size; works on phone and fold AVDs).
e2e_scroll_to_text() { # TARGET [MAX_TRIES]
    local target="$1" tries="${2:-24}"
    local size w h sb nav bottom i sx sy ey x1 y1 x2 y2
    size=$(adb_e shell wm size | tr -d '\r' | tail -1)
    w=$(printf '%s' "$size" | sed -n 's/^[^0-9]*\([0-9][0-9]*\)x.*/\1/p')
    h=$(printf '%s' "$size" | sed -n 's/^[^0-9]*[0-9][0-9]*x\([0-9][0-9]*\).*/\1/p')
    w=${w:-1080}; h=${h:-2340}
    nav=$(adb_e shell dumpsys window | tr -d '\r' | \
        sed -nE 's/.*type=navigationBars frame=\[0,([0-9]+)\]\[[0-9]+,[0-9]+\].*/\1/p' | head -1)
    local starts=("$(( w / 2 )) $(( h * 3 / 4 ))" "$(( w / 9 )) $(( h / 2 ))" \
        "$(( w * 4 / 5 )) $(( h * 2 / 3 ))" "$(( w / 2 )) $(( h * 2 / 5 ))" \
        "$(( w / 9 )) $(( h * 4 / 5 ))" "$(( w * 4 / 5 )) $(( h / 3 ))")
    for i in $(seq 1 "$tries"); do
        sb=$(e2e_status_bar_height); sb="${sb:-0}"
        bottom=${nav:-$(( h - 80 ))}
        if adb_e shell dumpsys window | tr -d '\r' | grep -qE 'type=ime .*visible=true'; then
            bottom=$(adb_e shell dumpsys window | tr -d '\r' | \
                sed -nE 's/.*type=ime frame=\[[0-9]+,([0-9]+)\]\[[0-9]+,[0-9]+\].*/\1/p' | head -1)
        fi
        x1=""; y1=""; x2=""; y2=""
        read -r x1 y1 x2 y2 <<< "$(e2e_node_bounds "$target" 2>/dev/null || true)" || true
        if [ -n "${y2:-}" ] && [ "$y1" -gt "$sb" ] && [ "$y2" -le "$bottom" ]; then
            return 0
        fi
        read -r sx sy <<< "${starts[$(( (i - 1) % ${#starts[@]} ))]}"
        ey=$(( sy - h / 3 )); [ "$ey" -lt 200 ] && ey=200
        if [ -n "${y2:-}" ] && [ "$y2" -le "$sb" ]; then
            adb_e shell input swipe "$sx" "$ey" "$sx" "$sy" 300
        elif [ -n "${y2:-}" ] && [ "$y1" -le "$sb" ]; then
            # Target straddles the status bar — a mid-overscroll capture
            # (a large up-scroll rubber-bands Compose past the top). A
            # small downward swipe settles it fully below the bar; the
            # full up-swipe here would undo the scroll and ping-pong.
            adb_e shell input swipe "$sx" $(( h / 4 )) "$sx" $(( h / 4 + h / 8 )) 300
        else
            adb_e shell input swipe "$sx" "$sy" "$sx" "$ey" 300
        fi
        sleep 0.5
    done
    echo "e2e: could not scroll target on screen: $target" >&2
    return 1
}

# Bring a target that sits ABOVE the viewport back on screen. Compose drops
# off-screen nodes from the dump, and e2e_scroll_to_text treats "not in the
# dump" as "below", so it swipes the wrong way and can never return to a
# header button after a scroll to the footer. Swipe the content downward
# until the text exists, then hand off for the fully-visible adjustment.
e2e_scroll_up_to_text() { # TARGET [MAX_TRIES]
    local target="$1" tries="${2:-8}" i size w h y ey
    size=$(adb_e shell wm size | tr -d '\r' | sed -n 's/.*: \([0-9]*x[0-9]*\).*/\1/p' | tail -1)
    w=$(printf '%s' "$size" | cut -dx -f1)
    h=$(printf '%s' "$size" | cut -dx -f2)
    w=${w:-1080}; h=${h:-2340}
    for i in $(seq 1 "$tries"); do
        if e2e_text_on_screen "$target"; then
            e2e_scroll_to_text "$target" 6
            return 0
        fi
        # Left gutter, cycling the start y so one full-width button cannot
        # eat every swipe. Finger moves down → content moves down. The
        # swipe end stays on screen: an end coordinate past the display
        # edge cancels the gesture and the column snaps back (wide
        # unfolded-fold displays are wider than tall — a width-sized
        # swipe would never land).
        y=$(( 500 + (i % 4) * 180 ))
        ey=$(( y + w ))
        [ "$ey" -gt $(( h - 100 )) ] && ey=$(( h - 100 ))
        [ "$ey" -le $(( y + 200 )) ] && ey=$(( y + 200 ))
        adb_e shell input swipe $(( w / 12 )) "$y" $(( w / 12 )) "$ey" 280
        sleep 0.4
    done
    echo "e2e: could not scroll up to: $target" >&2
    return 1
}

# Disable CouchDB sync inside an app that syncs (com.connor.notes). Creates a
# marker file in the app's private storage; the app checks it before creating
# its sync engine or scheduling the periodic sync worker (see SyncOptOut in
# the app source), so notes seeded by a scenario can NEVER reach the
# production CouchDB database. This replaces the old airplane-mode trick,
# which was device-global and failed open: on 2026-11-07 a queued sync fired
# after airplane mode was lifted and the seeded E2E daily note overwrote the
# real one in production.
#
# Call this in every scenario that launches a sync-capable app, BEFORE the
# first launch. Tolerant of the app not being installed (run-as fails).
e2e_disable_app_sync() { # PKG
    local pkg="$1"
    # mkdir -p files first: on the pooled harness (fresh userdata overlay
    # every run, or after a pm clear) files/ does not exist until the app's
    # first launch — a bare `touch files/e2e_no_sync` failed silently (||
    # true) and the app synced the scratch DB on launch (found when
    # schedule-deadline pulled other scenarios' zz seeds, 2026-11-17).
    adb_e shell "run-as $pkg sh -c 'mkdir -p files && touch files/e2e_no_sync'" >/dev/null 2>&1 || true
    # Kill any running instance so the next launch picks the marker up (an
    # already-running process may have created its sync engine before the
    # marker appeared).
    adb_e shell am force-stop "$pkg" >/dev/null 2>&1 || true
}

# Drive the system folder picker (ACTION_OPEN_DOCUMENT_TREE) to grant
# the foreground app a fixture tree: tap PROMPT_TEXT (the app's own
# affordance that opens the picker), then the folder named FOLDER in
# the DocumentsUI listing, then USE THIS FOLDER, then the grant
# confirmation (ALLOW / Allow), which can lag the pick by seconds —
# poll for it and tap it when it appears. No-ops when PROMPT_TEXT is
# not on screen (the grant already exists and the app is not asking).
# For apps whose library lives behind SAF (music_player v2+); the
# step-by-step ancestor of this flow is audiobook_player/05-volume.sh.
e2e_grant_tree_via_picker() { # PROMPT_TEXT FOLDER_NAME
    local prompt="$1" folder="$2" i tapped=""
    e2e_text_on_screen "$prompt" || return 0
    # The prompt is usually a full sentence; the caller passes a
    # distinctive substring of it, so tap by substring.
    e2e_tap_text_substring "$prompt"
    # DocumentsUI's first paint is slow; the listing it opens on shows
    # the top-level folders of internal storage.
    e2e_wait_text "$folder" 30
    e2e_tap_text "$folder"
    for i in $(seq 20); do
        if e2e_text_on_screen "USE THIS FOLDER"; then
            e2e_tap_text "USE THIS FOLDER"; tapped=1; break
        fi
        if e2e_text_on_screen "Use This Folder"; then
            e2e_tap_text "Use This Folder"; tapped=1; break
        fi
        sleep 1
    done
    [ -n "$tapped" ] || { echo "e2e: FAIL — USE THIS FOLDER not found in picker" >&2; return 1; }
    for i in $(seq 10); do
        if e2e_text_on_screen "ALLOW"; then e2e_tap_text "ALLOW"; break; fi
        if e2e_text_on_screen "Allow"; then e2e_tap_text "Allow"; break; fi
        sleep 1
    done
    sleep 2
}

# Count of active notification records posted by PKG (arg 1), from
# dumpsys notification. When arg 2 is a path, the full dump is saved
# there too, so a scenario's artifacts keep the evidence either way.
e2e_notification_count() { # PKG [DUMPFILE]
    local dump count
    dump=$(adb_e shell dumpsys notification --noredact 2>/dev/null || true)
    [ -n "${2:-}" ] && printf '%s' "$dump" > "$2"
    count=$(printf '%s' "$dump" | grep "NotificationRecord" | grep -c "$1" || true)
    printf '%s' "$count"
}

# Tap the first node whose CONTENT-DESC equals TARGET (ignoring text
# matches). For controls whose label collides with a text node
# elsewhere on screen — e.g. a mini player's Play toggle (desc) vs an
# album page's Play button (text).
e2e_tap_desc() { # DESC
    # Retries, same reason as e2e_tap_text (animating controls can keep
    # the tree from idling for several dump attempts). The python consumes
    # the WHOLE dump before printing (SIGPIPE-safe, see e2e_tap_text).
    local center i
    for i in 1 2 3 4 5; do
        center=$(e2e_dump | E2E_TARGET="$1" python3 -c '
import os, re, sys
xml = sys.stdin.read()
target = os.environ["E2E_TARGET"]
found = None
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    dm = re.search(r"content-desc=\"([^\"]*)\"", tag)
    if target != (dm and dm.group(1)):
        continue
    bm = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", tag)
    if not bm:
        continue
    x1, y1, x2, y2 = map(int, bm.groups())
    found = f"{(x1 + x2) // 2} {(y1 + y2) // 2}"
    break
if found is None:
    sys.exit(f"node not found (desc): {target}")
print(found)
') && { adb_e shell input tap $center; return 0; }
        sleep 1
    done
    echo "e2e: node not found (desc) after retries: $1" >&2
    return 1
}

# Count of nodes whose content-desc equals DESC exactly.
e2e_desc_count() { # DESC
    e2e_dump | grep -o "content-desc=\"$1\"" | wc -l
}

# Pixel 9 Pro Fold inner display, via wm size (one display; screencap stays
# valid). Resets to the AVD default when done. Relaunches [component] after
# each size change because the activity is recreated, then checks the toggle
# is not under the status bar — inset bugs pass a single static shot and
# show up on the later cycle.
e2e_posture_shots() { # tag component wait-text
    local tag="$1" comp="$2" text="$3"
    _e2e_posture_reset
    e2e_launch "$comp"
    e2e_wait_text "$text" 20
    e2e_assert_below_status_bar "preamp toggle"
    e2e_screenshot "${tag}-folded"
    _e2e_unfold
    e2e_launch "$comp"
    e2e_wait_text "$text" 20
    e2e_assert_below_status_bar "preamp toggle"
    e2e_screenshot "${tag}-unfolded"
    _e2e_posture_reset
    sleep 1
    _e2e_unfold
    sleep 1
    _e2e_posture_reset
    sleep 1
    _e2e_unfold
    e2e_launch "$comp"
    e2e_wait_text "$text" 20
    e2e_assert_below_status_bar "preamp toggle"
    e2e_screenshot "${tag}-unfolded-cycled"
    _e2e_posture_reset
}

_e2e_unfold() {
    adb_e shell wm size 2076x2152
    adb_e shell wm density 480
    sleep 2
}

_e2e_posture_reset() {
    adb_e shell wm size reset
    adb_e shell wm density reset
}

# Screenshot assertion: the STATUS BAR strip must be legible — the system
# icons (clock left, battery/wifi right) must contrast with whatever the
# app painted behind them. Catches the white-on-white class of bug: a
# targetSdk 35 app draws edge to edge, its background runs up under the
# status bar, and if the app never sets the bar APPEARANCE the platform
# renders white icons — invisible over the app's white background. Nothing
# else in the harness can catch this: the icons are SystemUI, not app
# nodes, so every dump assertion passes; only the pixels are broken.
#
# Method (no PIL on any build host — pure-python PNG decode, see
# apps/android/learnings/e2e-pixel-assertions-without-pil.md): luminance
# of the strip rows, split into LEFT and RIGHT thirds; the middle third is
# skipped so a centered camera cutout cannot fake contrast. Each third
# must have >= E2E_SB_LEGIBLE_FRACTION (default 0.004) of samples deviating
# >= E2E_SB_LEGIBLE_DELTA (default 60) luminance from that third's median —
# clock digits and status icons easily clear that; an icon-invisible strip
# (icons == background) has ~0. Theme-agnostic: dark app + white icons
# passes, light app + dark icons passes, invisible icons fails.
e2e_assert_status_bar_legible() { # PNG_PATH [LABEL]
    local png="$1" label="${2:-$1}" sb out rc
    sb="$(e2e_status_bar_height)"; sb="${sb:-0}"
    out=$(E2E_SB_H="$sb" E2E_SB_FRACTION="${E2E_SB_LEGIBLE_FRACTION:-0.004}" \
        E2E_SB_DELTA="${E2E_SB_LEGIBLE_DELTA:-60}" python3 /dev/stdin "$png" <<'PYEOF'
import os, struct, sys, zlib

path, sb = sys.argv[1], int(os.environ["E2E_SB_H"])
fraction, delta = float(os.environ["E2E_SB_FRACTION"]), float(os.environ["E2E_SB_DELTA"])
data = open(path, "rb").read()
assert data[:8] == b"\x89PNG\r\n\x1a\n", "not a png"
pos, idat, w, h = 8, b"", None, None
while pos < len(data):
    (ln,) = struct.unpack(">I", data[pos:pos + 4])
    typ, chunk = data[pos + 4:pos + 8], data[pos + 8:pos + 8 + ln]
    pos += 12 + ln
    if typ == b"IHDR":
        w, h, depth, ctype = struct.unpack(">IIBB", chunk[:10])
        assert depth == 8 and ctype == 6, "expect 8-bit rgba"
    elif typ == b"IDAT":
        idat += chunk
    elif typ == b"IEND":
        break
# Sane status-bar height only; a bogus dumpsys number must not eat half the
# screenshot. Fallback: 5% of frame height.
if not (0 < sb < 0.15 * h):
    sb = int(h * 0.05)
raw = zlib.decompress(idat)
stride = w * 4
rows = []
prev = bytearray(stride)
p = 0
for y in range(sb):  # scanlines are top-down: stop after the strip
    f = raw[p]; p += 1
    line = bytearray(raw[p:p + stride]); p += stride
    if f == 1:
        for i in range(4, stride):
            line[i] = (line[i] + line[i - 4]) & 0xFF
    elif f == 2:
        for i in range(stride):
            line[i] = (line[i] + prev[i]) & 0xFF
    elif f == 3:
        for i in range(stride):
            a = line[i - 4] if i >= 4 else 0
            line[i] = (line[i] + ((a + prev[i]) >> 1)) & 0xFF
    elif f == 4:
        for i in range(stride):
            a = line[i - 4] if i >= 4 else 0
            b = prev[i]; c = prev[i - 4] if i >= 4 else 0
            pa, pb, pc = abs(b - c), abs(a - c), abs(a + b - 2 * c)
            pr = a if (pa <= pb and pa <= pc) else (b if pb <= pc else c)
            line[i] = (line[i] + pr) & 0xFF
    rows.append(line)
    prev = line

def stats(x0, x1):
    vals = sorted(
        0.299 * line[x * 4] + 0.587 * line[x * 4 + 1] + 0.114 * line[x * 4 + 2]
        for line in rows for x in range(x0, x1, 2)
    )
    med = vals[len(vals) // 2]
    dev = sum(1 for v in vals if abs(v - med) >= delta) / len(vals)
    return med, dev

thirds = [stats(0, w // 3), stats((2 * w) // 3, w)]
bad = [name for name, t in zip(("left", "right"), thirds) if t[1] < fraction]
print(
    "strip h=%d img=%dx%d left(median=%.0f,dev=%.4f) right(median=%.0f,dev=%.4f) "
    "want dev>=%g" % (sb, w, h, thirds[0][0], thirds[0][1], thirds[1][0], thirds[1][1], fraction)
)
if bad:
    sys.exit("status bar illegible in the %s third (icons match background)" % " and ".join(bad))
PYEOF
    ) && rc=0 || rc=$?
    if [ "$rc" -ne 0 ]; then
        echo "e2e: FAIL — status bar not legible ($label): $out" >&2
        return 1
    fi
    echo "e2e: ok status bar legible ($label) — $out"
}

# ---- video-player pause primitives (fullscreen-fold originals; pip.sh and
# any scenario that must dump a PLAYING player share them). The player OSD
# auto-hides 3s into playback and uiautomator dumps land too late to beat
# it, so the reliable order is: probe -> media-session dispatch -> shade
# media card -> show-OSD-kept-alive-by-gutter-taps, then tap Pause by the
# bounds from a dump that could finally land.

# True when the first seek-time text in the dump is present and unchanged
# across 1.3s (playback paused). With STRICT=1 a missing time text counts
# as "not paused" instead of giving up.
e2e_player_paused() { # [STRICT=1]
    local t1 t2 tries=0 strict="${STRICT:-0}"
    while :; do
        t1=$(e2e_dump | grep -oE 'text="[0-9]+:[0-9][0-9]?"' | head -1)
        [ -n "$t1" ] && break
        tries=$((tries + 1))
        [ "$tries" -ge 3 ] && { [ "$strict" = "1" ] && return 1 || return 0; }
        sleep 1
    done
    sleep 1.3
    t2=$(e2e_dump | grep -oE 'text="[0-9]+:[0-9][0-9]?"' | head -1)
    [ -n "$t1" ] && [ "$t1" = "$t2" ]
}

# Center of the node with CONTENT_DESC in ALREADY-CAPTURED dump xml.
# Prints "x y"; empty when absent. (lib-local so scenarios need no copy.)
_e2e_center_from() { # XML CONTENT_DESC
    E2E_XML="$1" E2E_TARGET="$2" python3 /dev/stdin <<'PYEOF'
import os, re, sys
xml = os.environ["E2E_XML"]
target = os.environ["E2E_TARGET"]
for node in re.finditer(r"<node [^>]*>", xml):
    tag = node.group(0)
    tm = re.search('text="([^"]*)"', tag)
    dm = re.search('content-desc="([^"]*)"', tag)
    if target not in (tm and tm.group(1), dm and dm.group(1)):
        continue
    bm = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', tag)
    if not bm:
        continue
    x1, y1, x2, y2 = map(int, bm.groups())
    print((x1 + x2) // 2, (y1 + y2) // 2)
    sys.exit(0)
PYEOF
}

# Pause the foreground player video deterministically and seed the cached
# Pause coordinate into E2E_PAUSE_CACHE (default /tmp/e2e-pause-center).
# Callers keep their own OSD loop afterwards; the cache lets them show
# controls + pause inside the 3s auto-hide window without dumping.
e2e_player_pause() { # [CACHE_FILE]
    local i k xml c bg dim W H cache="${1:-/tmp/e2e-pause-center}"
    STRICT=1 e2e_player_paused && { [ -s "$cache" ] || echo "" > "$cache"; return 0; }
    for i in 1 2; do
        adb_e shell cmd media_session dispatch pause >/dev/null 2>&1 || true
        sleep 2.5
        STRICT=1 e2e_player_paused && return 0
    done
    if adb_e shell cmd statusbar expand-notifications >/dev/null 2>&1; then
        sleep 1.5
        if e2e_tap_text "Pause" 2>/dev/null; then
            sleep 1
            adb_e shell input keyevent 4 >/dev/null 2>&1 || true
            sleep 1
            STRICT=1 e2e_player_paused && return 0
        fi
        adb_e shell input keyevent 4 >/dev/null 2>&1 || true
        sleep 1
    fi
    dim=$(adb_e shell wm size | tr -dc '0-9x'); W=${dim%%x*}; H=${dim##*x}
    for i in 1 2 3; do
        adb_e shell input tap $((W / 2)) $((H * 47 / 100))
        ( for k in 1 2 3 4 5 6 7 8; do
              adb_e shell input tap 30 $((H - 60)) >/dev/null 2>&1
              sleep 1.5
          done ) &
        bg=$!
        xml=$(e2e_dump) || xml=""
        wait "$bg" || true
        if printf '%s' "$xml" | grep -q 'text="Got it"'; then
            c=$(_e2e_center_from "$xml" "Got it")
            [ -n "$c" ] && adb_e shell input tap $c
            sleep 1.5
            continue
        fi
        [ -n "$xml" ] || continue
        c=$(_e2e_center_from "$xml" "Pause")
        if [ -n "$c" ]; then
            echo "$c" > "$cache"
            adb_e shell input tap $c
            sleep 1
            STRICT=1 e2e_player_paused && return 0
        fi
    done
    return 1
}

# Tap BUTTON in the list row whose title is ANCHOR, both read from ONE
# dump per attempt (a find-in-A, tap-in-B pair races any list that
# re-sorts), swiping up and retrying when the pair is not on screen.
# (personal_app_manager smoke.sh original, promoted for install-anr.sh.)
e2e_tap_row_button() { # ANCHOR_TEXT BUTTON_TEXT [MAX_TRIES]
    local anchor="$1" button="$2" tries="${3:-6}" dumpf="$E2E_OUT/dump-row.xml" c i w
    for i in $(seq 1 "$tries"); do
        e2e_dump > "$dumpf" || true
        c=$(python3 - "$dumpf" "$anchor" "$button" <<'PY'
import re, sys
t = open(sys.argv[1]).read()
nodes = [(m.group(1), int(m.group(3)), (int(m.group(2)) + int(m.group(4))) // 2, (int(m.group(3)) + int(m.group(5))) // 2)
         for m in re.finditer(r'text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', t)]
anchor_y = next((y for txt, y, cx, cy in nodes if txt == sys.argv[2]), None)
if anchor_y is not None:
    below = [(y, cx, cy) for txt, y, cx, cy in nodes if txt == sys.argv[3] and y > anchor_y]
    if below:
        y, cx, cy = min(below)
        print(f"{cx} {cy}")
PY
)
        if [ -n "$c" ]; then adb_e shell input tap $c; return 0; fi
        read -r w _ <<< "$(e2e_disp_size)"
        adb_e shell input swipe $(( w / 2 )) 1800 $(( w / 2 )) 900 300 </dev/null; sleep 1
    done
    echo "e2e: no '$button' button in '$anchor' row after $tries tries" >&2
    return 1
}

# ---- Shizuku on the emulator (audio_preamp 04-safety original, promoted so
# a second Shizuku-dependent scenario does not copy it) ----
#
# Two steps, because order matters: e2e_shizuku_install puts the manager
# APK on the device (pinned release, cached under ~/.cache/android-e2e; it
# also DEFINES the runtime permission moe.shizuku.manager.permission.API_V23,
# so `pm grant` of it fails until this ran) and reaps a stale
# shizuku_server from a --keep-emulator reuse (same uid, no root needed).
# Then `pm grant <pkg> moe.shizuku.manager.permission.API_V23`. THEN
# e2e_shizuku_server_start launches shizuku_server as the SHELL uid from
# adb (what the manager's "start via adb" does) and waits until ps shows
# it: a server that was already running keeps answering "denied" to the app
# for a grant made after it started (probed 2026-12-02). adbd RULE: never
# switch adb root/unroot after the server starts — restarting adbd kills
# its orphaned children, the server included.
e2e_shizuku_install() {
    local SZ=moe.shizuku.privileged.api ver=v13.6.0
    local url="https://github.com/RikkaApps/Shizuku/releases/download/$ver/shizuku-v13.6.0.r1086.2650830c-release.apk"
    local sha=6e273ab0e991c4e79bc8b1bbb9b9dd739ccac1a8712a541a214078886b7b790f
    local cachedir="${XDG_CACHE_HOME:-$HOME/.cache}/android-e2e" i apkdir abi
    local apk="$cachedir/shizuku-$ver.apk"
    if ! adb_e shell pm path "$SZ" </dev/null 2>/dev/null | grep -q '^package:'; then
        mkdir -p "$cachedir"
        if [ ! -s "$apk" ] || ! echo "$sha  $apk" | sha256sum -c --quiet >/dev/null 2>&1; then
            curl -sL --fail -o "$apk" "$url" || { echo "e2e: Shizuku download failed: $url" >&2; return 1; }
        fi
        echo "$sha  $apk" | sha256sum -c --quiet || { echo "e2e: Shizuku APK checksum mismatch" >&2; return 1; }
        adb_e install -r -g "$apk" >/dev/null </dev/null
    fi
    adb_e shell "pkill -f shizuku_server" </dev/null >/dev/null 2>&1 || true
}

e2e_shizuku_server_start() {
    local SZ=moe.shizuku.privileged.api i apkdir abi
    adb_e shell "pkill -f shizuku_server" </dev/null >/dev/null 2>&1 || true
    apkdir=$(adb_e shell pm path "$SZ" </dev/null | head -1 | tr -d '\r' | sed 's/^package://' | xargs dirname)
    abi=$(adb_e shell getprop ro.product.cpu.abi </dev/null | tr -d '\r')
    adb_e shell "setsid $apkdir/lib/$abi/libshizuku.so >/dev/null 2>&1 < /dev/null &" </dev/null || true
    for i in $(seq 1 20); do
        adb_e shell "ps -A | grep -c shizuku_server" </dev/null 2>/dev/null | grep -q '[1-9]' && return 0
        sleep 1
    done
    echo "e2e: shizuku_server did not start (ps shows none after 20s)" >&2
    return 1
}

# Install + start in one go, for scenarios that need no grant in between.
e2e_shizuku_start() { e2e_shizuku_install && e2e_shizuku_server_start; }

# ---- foldable posture primitives (file_manager 05-open-external originals,
# promoted here so a second posture-aware scenario doesn't copy them) ----

e2e_is_fold_avd() { # true when the AVD exposes >= 2 displays (fold profile)
    local n
    n=$(adb_e shell dumpsys SurfaceFlinger --display-id 2>/dev/null |
        grep -oE '[0-9]{15,}' | sort -u | grep -c . || true)
    [ "$n" -ge 2 ]
}

e2e_set_posture() { # CLOSED|OPENED — real fold state on a fold AVD
    if [ "$1" = "CLOSED" ]; then adb_e emu fold; else adb_e emu unfold; fi
    sleep 3
}

# Screenshot the ACTIVE display. While a fold AVD is folded, display 0 is
# black/stale (skill: foldables notes) — pass the cover display id explicitly.
e2e_shot_active_display() { # NAME — PNG into $E2E_OUT
    local name="$1" display_arg="" ids n
    ids=$(adb_e shell dumpsys SurfaceFlinger --display-id 2>/dev/null |
        grep -oE '[0-9]{15,}' | sort -u)
    n=$(echo "$ids" | grep -c . || true)
    if [ "$n" -ge 2 ] && adb_e shell cmd device_state print-state 2>/dev/null | grep -q "CLOSED"; then
        display_arg="-d $(echo "$ids" | tail -1)"
    fi
    adb_e shell screencap $display_arg -p /data/local/tmp/e2e_shot.png
    adb_e pull /data/local/tmp/e2e_shot.png "$E2E_OUT/$name.png" >/dev/null
    adb_e shell rm -f /data/local/tmp/e2e_shot.png >/dev/null 2>&1 || true
    head -c 4 "$E2E_OUT/$name.png" | od -An -tx1 | grep -q "89 50 4e 47" \
        || { echo "e2e: screenshot $name is not a PNG" >&2; return 1; }
}

# Median RGB of a 5x5 patch at one PNG coordinate (pure-python decode, no
# PIL — same decoder family as e2e_assert_status_bar_legible; the 5x5 median
# dodges antialiased glyph edges). Prints "R G B".
e2e_pixel_rgb() { # PNG X Y
    E2E_PX_X="$2" E2E_PX_Y="$3" python3 /dev/stdin "$1" <<'PYEOF'
import os, struct, sys, zlib
x, y = int(os.environ["E2E_PX_X"]), int(os.environ["E2E_PX_Y"])
data = open(sys.argv[1], "rb").read()
assert data[:8] == b"\x89PNG\r\n\x1a\n", "not a png"
pos, idat, w, h = 8, b"", None, None
while pos < len(data):
    (ln,) = struct.unpack(">I", data[pos:pos + 4])
    typ, chunk = data[pos + 4:pos + 8], data[pos + 8:pos + 8 + ln]
    pos += 12 + ln
    if typ == b"IHDR":
        w, h, depth, ctype = struct.unpack(">IIBB", chunk[:10])
        assert depth == 8 and ctype == 6, "expect 8-bit rgba"
    elif typ == b"IDAT":
        idat += chunk
    elif typ == b"IEND":
        break
raw = zlib.decompress(idat)
stride = w * 4
rows = []
prev = bytearray(stride)
p = 0
for yy in range(min(y + 3, h)):
    f = raw[p]; p += 1
    line = bytearray(raw[p:p + stride]); p += stride
    if f == 1:
        for i in range(4, stride):
            line[i] = (line[i] + line[i - 4]) & 0xFF
    elif f == 2:
        for i in range(stride):
            line[i] = (line[i] + prev[i]) & 0xFF
    elif f == 3:
        for i in range(stride):
            a = line[i - 4] if i >= 4 else 0
            line[i] = (line[i] + ((a + prev[i]) >> 1)) & 0xFF
    elif f == 4:
        for i in range(stride):
            a = line[i - 4] if i >= 4 else 0
            b = prev[i]; c = prev[i - 4] if i >= 4 else 0
            pa, pb, pc = abs(b - c), abs(a - c), abs(a + b - 2 * c)
            pr = a if (pa <= pb and pa <= pc) else (b if pb <= pc else c)
            line[i] = (line[i] + pr) & 0xFF
    rows.append(line)
    prev = line
vals = [[], [], []]
for dy in (-2, -1, 0, 1, 2):
    for dx in (-2, -1, 0, 1, 2):
        px = min(max(x + dx, 0), w - 1)
        py = min(max(y + dy, 0), len(rows) - 1)
        line = rows[py]
        for c in range(3):
            vals[c].append(line[px * 4 + c])
print(" ".join(str(sorted(v)[len(v) // 2]) for v in vals))
PYEOF
}

# Strongest luminance deviation from the median inside a rectangle of a
# screenshot: how "inky" the glyph cores or icon strokes drawn there are
# (median = the region's background). For "is this dimmed": text at 62%
# alpha over the background reads about 0.62x the full-strength label's
# value, in either theme — which the dump cannot show, alpha is not a node
# attribute. Feed it a node's bounds (e2e_node_bounds). Prints 0..255.
# ffmpeg does the decode (same as pic_slides/01-slideshow-settled.sh): a
# screencap picks PNG row filters by content, all five types occur in one
# capture, and a hand-rolled pure-python unfilter costs seconds per Paeth
# row here where the status-bar decoder above only ever walks a few rows.
# Worked example: movie_player/played-gray.sh.
e2e_ink_contrast() { # PNG X1 Y1 X2 Y2
    python3 /dev/stdin "$@" <<'PYEOF'
import struct, subprocess, sys
path, x1, y1, x2, y2 = sys.argv[1], *map(int, sys.argv[2:6])
w, h = struct.unpack(">II", open(path, "rb").read(24)[16:24])  # IHDR
if not (0 <= x1 < x2 <= w and 0 <= y1 < y2 <= h):
    sys.exit(f"e2e: region {x1},{y1}-{x2},{y2} lies outside the {w}x{h} capture")
raw = subprocess.run(
    ["ffmpeg", "-v", "error", "-i", path,
     "-vf", f"crop={x2 - x1}:{y2 - y1}:{x1}:{y1}", "-f", "rawvideo", "-pix_fmt", "rgb24", "-"],
    capture_output=True, check=True).stdout
lums = sorted((299 * raw[i] + 587 * raw[i + 1] + 114 * raw[i + 2]) // 1000
              for i in range(0, len(raw), 3))
med = lums[len(lums) // 2]
print(max(abs(lums[0] - med), abs(lums[-1] - med)))
PYEOF
}

# Flip the system dark theme and wait until it sticks (movie_player
# browser-theme.sh original, promoted for played-gray.sh's dark-mode leg —
# a second copy was the alternative). The activity recreates on the way;
# re-wait for your screen afterwards. `cmd uimode night` piped through
# grep|head dies silently under pipefail, so read the mode back from
# dumpsys in full.
e2e_set_night() { # yes|no (auto: fire and return)
    local want="$1" want_n=1 i mode
    adb_e shell cmd uimode night "$want" >/dev/null 2>&1 || true
    [ "$want" = auto ] && return 0
    if [ "$want" = yes ]; then want_n=2; fi
    for i in $(seq 1 15); do
        mode=$(adb_e shell dumpsys uimode 2>/dev/null | python3 -c '
import re, sys
m = re.search(r"mNightMode=(\d+)", sys.stdin.read())
print(m.group(1) if m else "")' || true)
        if [ "$mode" = "$want_n" ]; then sleep 2; return 0; fi
        sleep 1
    done
    echo "e2e: uimode night never became $want (mNightMode=$mode)" >&2
    return 1
}

# ---- media-session state (movie_player autoplay-next.sh originals, promoted
# for played-gray.sh rather than a fourth copy) ----
#
# PlaybackState name of the app's ACTIVE media session (PLAYING, PAUSED,
# ...), empty when it has none. Straight from dumpsys: no uiautomator dump,
# so it is cheap to poll, works with the OSD hidden, a system cling up, or a
# list screen in front of the player.
e2e_session_state() {
    adb_e shell dumpsys media_session 2>/dev/null | E2E_PKG="${E2E_PKG:?}" python3 -c '
import os, re, sys
for block in sys.stdin.read().split("package="):
    if not block.startswith(os.environ["E2E_PKG"]): continue
    if "active=true" not in block: continue
    m = re.search(r"state=PlaybackState \{state=([A-Z]+)\(\d+\)", block)
    if m: print(m.group(1))
    break' | tr -d "\r"
}

e2e_session_wait() { # STATE [TIMEOUT_S]
    local t="${2:-20}" i
    for i in $(seq 1 "$t"); do
        [ "$(e2e_session_state)" = "$1" ] && return 0
        sleep 1
    done
    echo "e2e: session never became $1 (state: $(e2e_session_state))" >&2
    return 1
}

# Pausing: do it through the app's own UI (played-gray.sh taps the mini
# player's Pause). `cmd media_session dispatch pause` is IGNORED for a
# Media3 session on the API 35 pool image — 15s of dispatches while
# PLAYING, 2026-12-03 — which is why e2e_player_pause above falls through
# to the notification and OSD taps.

# ---- real-device sessions (android-e2e --serial) ----
#
# The emulator path starts every run from a pristine pooled AVD; a phone
# does not, so a scenario that can land on one owns the device state it
# touches and restores it on exit. podcasts/89-transition-focus-stop.sh
# was the first (its own inline copy), 11-queue-gesture-arbitration.sh the
# second, so the save/restore lives here instead of being copied again.

# True when the scenario is driving a real device rather than an emulator.
e2e_on_real_device() {
    case "${ANDROID_SERIAL:-}" in
        emulator-*|"") return 1 ;;
    esac
    return 0
}

# Display density in dpi from `wm density`, read fresh on every call and
# preferring the OVERRIDE line when one is active (a phone may carry a
# user-set density; e2e_disp_size does the same for the size). Empty when
# unknown.
e2e_density() {
    adb_e shell wm density 2>/dev/null | tr -d '\r' |
        sed -nE 's/.*(Override|Physical) density: ([0-9]+).*/\2/p' | tail -1
}

# dp -> px on the current display (integer, rounded down).
e2e_dp2px() { # DP
    local dpi
    dpi="$(e2e_density)"
    [ -n "$dpi" ] || dpi=420
    echo $(( $1 * dpi / 160 ))
}

_E2E_DEV_PKG=""
_E2E_DEV_SYNC_KILL=""
_E2E_DEV_VOL=""
_E2E_DEV_AUTOROT=""
_E2E_DEV_USERROT=""

# Start a device session for PKG. Sync off for the run (the global
# `podcasts_disable_sync` switch the podcasts scenarios set; the previous
# value is saved). On a real device only: wake and unlock, lock the
# display to portrait (scenarios are written against the portrait pool
# AVD; the Pixel 8a lies on its side on mainframe with auto-rotate on,
# and in landscape its first run timed out on the first dump assertion),
# mute media volume (the fixture tones are loud; previous value saved)
# and lift app-idle (an APK installed over adb and never tapped by a user
# sits in the app-idle bucket and is firewalled off once it leaves the
# top; see
# apps/android/podcasts/learnings/device-e2e-real-phone-gotchas.md).
# Rotation and volume are restored by e2e_device_session_end.
# Call it AFTER the scenario has installed its EXIT trap, and put
# e2e_device_session_end in that trap: it sets no trap of its own.
e2e_device_session_begin() { # PKG
    _E2E_DEV_PKG="$1"
    _E2E_DEV_SYNC_KILL="$(adb_e shell settings get global podcasts_disable_sync 2>/dev/null | tr -d '\r')"
    adb_e shell settings put global podcasts_disable_sync 1 >/dev/null
    e2e_on_real_device || return 0
    _E2E_DEV_VOL="$(adb_e shell cmd media_session volume --stream 3 --get 2>/dev/null |
        tr -d '\r' | grep -oE 'volume is [0-9]+' | grep -oE '[0-9]+' | head -1)"
    adb_e shell input keyevent 224 >/dev/null 2>&1 || true   # WAKEUP
    adb_e shell wm dismiss-keyguard >/dev/null 2>&1 || true
    _E2E_DEV_AUTOROT="$(adb_e shell settings get system accelerometer_rotation | tr -d '\r')"
    _E2E_DEV_USERROT="$(adb_e shell settings get system user_rotation | tr -d '\r')"
    adb_e shell settings put system accelerometer_rotation 0 >/dev/null
    adb_e shell settings put system user_rotation 0 >/dev/null
    local i
    for i in 1 2 3 4 5; do
        if adb_e shell dumpsys window displays 2>/dev/null | grep -q 'mCurrentRotation=ROTATION_0'; then
            break
        fi
        sleep 1
    done
    adb_e shell cmd media_session volume --stream 3 --set 0 >/dev/null
    adb_e shell am set-standby-bucket "$1" active >/dev/null 2>&1 || true
    adb_e shell am set-inactive "$1" false >/dev/null 2>&1 || true
    adb_e shell dumpsys deviceidle whitelist +"$1" >/dev/null 2>&1 || true
}

# Undo e2e_device_session_begin. A no-op when none was begun.
e2e_device_session_end() {
    [ -n "$_E2E_DEV_PKG" ] || return 0
    adb_e shell dumpsys deviceidle whitelist -"$_E2E_DEV_PKG" >/dev/null 2>&1 || true
    case "$_E2E_DEV_SYNC_KILL" in
        null|"") adb_e shell settings delete global podcasts_disable_sync >/dev/null 2>&1 || true ;;
        *) adb_e shell settings put global podcasts_disable_sync "$_E2E_DEV_SYNC_KILL" >/dev/null 2>&1 || true ;;
    esac
    if [ -n "$_E2E_DEV_VOL" ]; then
        adb_e shell cmd media_session volume --stream 3 --set "$_E2E_DEV_VOL" >/dev/null 2>&1 || true
    fi
    # uiautomator freezes the rotation for every dump and unfreezes it when
    # it finishes. A dump killed by its own idle watchdog can finish that
    # unfreeze after this restore and lock the display again, so give any
    # still-running dump a moment to die first.
    sleep 2
    adb_e shell settings put system user_rotation "${_E2E_DEV_USERROT:-0}" >/dev/null 2>&1 || true
    adb_e shell settings put system accelerometer_rotation "${_E2E_DEV_AUTOROT:-1}" >/dev/null 2>&1 || true
    _E2E_DEV_PKG=""
}
