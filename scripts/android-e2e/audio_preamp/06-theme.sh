#!/usr/bin/env bash
# System theme: app follows light/dark, live flip included, both postures.
. "$(dirname "${BASH_SOURCE[0]}")/../lib.sh"
PKG="${E2E_PKG:?}"

# Average luminance of a screenshot (pure-python PNG decode, no PIL).
# Light M3 surface is ~254, dark ~28; text/controls barely move the mean.
avg_lum() { # PNG
    python3 - "$1" <<'PYEOF'
import struct, sys, zlib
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
prev = bytearray(stride)
p = total = count = 0
for y in range(h):
    f = raw[p]; p += 1
    line = bytearray(raw[p:p + stride]); p += stride
    if f == 1:
        for i in range(4, stride): line[i] = (line[i] + line[i - 4]) & 0xFF
    elif f == 2:
        for i in range(stride): line[i] = (line[i] + prev[i]) & 0xFF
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
    if y % 8 == 0:
        for x in range(0, stride, 32):
            total += (line[x] * 299 + line[x + 1] * 587 + line[x + 2] * 114) // 1000
            count += 1
    prev = line
print(total // count)
PYEOF
}

assert_lum() { # PNG light|dark
    local lum; lum=$(avg_lum "$1")
    echo "e2e: $1 avg luminance $lum (expect $2)"
    if [ "$2" = light ]; then [ "$lum" -gt 180 ] || { echo "e2e: FAIL - not light" >&2; exit 1; }
    else [ "$lum" -lt 90 ] || { echo "e2e: FAIL - not dark" >&2; exit 1; }; fi
}

cleanup() {
    adb_e shell cmd uimode night no >/dev/null 2>&1 || true
    adb_e shell wm size reset >/dev/null 2>&1 || true
    adb_e shell wm density reset >/dev/null 2>&1 || true
}
trap cleanup EXIT
cleanup
adb_e shell pm clear "$PKG" >/dev/null
adb_e shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true

# Light, folded.
adb_e shell cmd uimode night no >/dev/null
sleep 1
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "Audio Preamp" 30
e2e_screenshot 06-light-folded
e2e_assert_status_bar_legible "$E2E_OUT/06-light-folded.png" "light-folded"
assert_lum "$E2E_OUT/06-light-folded.png" light

# Light, unfolded.
adb_e shell wm size 2076x2152; adb_e shell wm density 480; sleep 2
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "Audio Preamp" 20
e2e_screenshot 06-light-unfolded
e2e_assert_status_bar_legible "$E2E_OUT/06-light-unfolded.png" "light-unfolded"
assert_lum "$E2E_OUT/06-light-unfolded.png" light
adb_e shell wm size reset; adb_e shell wm density reset; sleep 1

# Live flip to dark while the app is open: no relaunch.
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "Audio Preamp" 20
adb_e shell cmd uimode night yes >/dev/null
sleep 2
e2e_wait_text "Audio Preamp" 20
e2e_screenshot 06-dark-live-flip
e2e_assert_status_bar_legible "$E2E_OUT/06-dark-live-flip.png" "dark-live-flip"
assert_lum "$E2E_OUT/06-dark-live-flip.png" dark

# Dark, unfolded.
adb_e shell wm size 2076x2152; adb_e shell wm density 480; sleep 2
e2e_launch "$PKG/.MainActivity"
e2e_wait_text "Audio Preamp" 20
e2e_screenshot 06-dark-unfolded
e2e_assert_status_bar_legible "$E2E_OUT/06-dark-unfolded.png" "dark-unfolded"
assert_lum "$E2E_OUT/06-dark-unfolded.png" dark

# Live flip back to light while open.
adb_e shell cmd uimode night no >/dev/null
sleep 2
e2e_wait_text "Audio Preamp" 20
e2e_screenshot 06-light-live-flip-back
e2e_assert_status_bar_legible "$E2E_OUT/06-light-live-flip-back.png" "light-live-flip-back"
assert_lum "$E2E_OUT/06-light-live-flip-back.png" light
