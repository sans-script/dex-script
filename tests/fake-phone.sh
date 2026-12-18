#!/usr/bin/env bash
# Smoke test with a fake phone: a stub adb/scrcpy pair that behaves like a Galaxy on One UI 9.
# Checks the start flow end to end without hardware: device selection, wake-up, the freeform
# windowing fix on "New display", screen dim/restore, and the scrcpy argument list.
#   bash tests/fake-phone.sh
set -euo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/bin" "$tmp/cfg"
log="$tmp/calls.log"

cat > "$tmp/bin/adb" <<'EOF'
#!/usr/bin/env bash
# Records every call; answers like a connected Galaxy S25 (One UI 9, asleep, freeform option on).
# FAKE_ONEUI / FAKE_FF override the One UI version and the freeform option value.
printf 'adb %s\n' "$*" >> "$FAKE_LOG"
case "$*" in
  "devices -l") if [ -n "${FAKE_WIFI:-}" ]; then printf 'List of devices attached\n192.168.1.5:37123 device product:dm1q model:SM_S931B\n'; else printf 'List of devices attached\nR5CX1234567 device usb:1-2 product:dm1q model:SM_S931B\n'; fi ;;
  *"settings get system mouse_pointer_acceleration_enabled"*) echo "${FAKE_ACCEL:-null}" ;;
  *"getprop ro.product.manufacturer"*) echo "${FAKE_MANUFACTURER:-samsung}" ;;
  *"app_process / com.scrcpydex.server.Server activate"*)
    if [ -n "${FAKE_NO_WIRELESS:-}" ]; then echo "E IWifiDisplayConnectionCallback: Connection failed with code: 1"; exit 1; fi
    id="$(cat "$FAKE_LOG.wlid" 2>/dev/null || echo 41)"; echo "$id" > "$FAKE_LOG.wlcur"
    echo "I Samsung DeX ready for streaming! ID=$id"; echo "DEX_ACTIVATED_DISPLAY_ID=$id"; sleep 2 ;;
  *"app_process / com.scrcpydex.server.Server disconnect"*) rm -f "$FAKE_LOG.wlcur" ;;
  *"getprop ro.product.model"*) echo "SM-S931B" ;;
  *"getprop ro.product.marketname"*) echo "Galaxy S25" ;;
  *"getprop ro.serialno"*) echo "R5CX1234567" ;;
  *"getprop ro.build.version.oneui"*) echo "${FAKE_ONEUI:-90000}" ;;
  *"getprop ro.build.version.sdk"*) echo "${FAKE_SDK:-37}" ;;
  *"settings get global force_desktop_mode_on_external_displays"*) echo "${FAKE_FD:-0}" ;;
  *"dumpsys power"*) echo "  mWakefulness=Dozing" ;;
  *"dumpsys window policy"*) printf 'KeyguardServiceDelegate\n  showing=false\n' ;;
  *"settings get system screen_brightness_mode"*) echo 1 ;;
  *"settings get system screen_brightness"*) echo 180 ;;
  *"settings get global enable_freeform_support"*) echo "${FAKE_FF:-1}" ;;
  *"wm set-display-windowing-mode"*) exit 0 ;;
  *"settings put global overlay_display_devices"*) touch "$FAKE_LOG.overlay" ;;
  *"settings delete global overlay_display_devices"*) rm -f "$FAKE_LOG.overlay" ;;
  *"dumpsys display"*) if [ -e "$FAKE_LOG.wlcur" ]; then echo "    mBaseDisplayInfo=DisplayInfo{\"ScrcpyDeX\", displayId $(cat "$FAKE_LOG.wlcur"), displayGroupId 0, real 1920 x 1080}"; fi
    if [ -e "$FAKE_LOG.overlay" ] && [ -z "${FAKE_NO_OVERLAY:-}" ]; then echo '    mBaseDisplayInfo=DisplayInfo{"Overlay #1", displayId 31, displayGroupId 0, FLAG_PRESENTATION, FLAG_TRUSTED, real 1536 x 864, type OVERLAY, uniqueId "overlay:1"}'; fi ;;
  version) echo "Android Debug Bridge version 1.0.41" ;;
  *) ;;
esac
EOF
cat > "$tmp/bin/scrcpy" <<'EOF'
#!/usr/bin/env bash
printf 'scrcpy %s\n' "$*" >> "$FAKE_LOG"
case "$*" in --version) echo "scrcpy 5.0.1 <https://github.com/Genymobile/scrcpy>"; exit 0 ;; esac
echo "INFO: ADB device found:"
echo "[server] INFO: Device: [samsung] samsung SM-S931B (Android 17)"
case "$*" in *--new-display*) echo "[server] INFO: New display: 1536x864/160 (id=23)" ;; esac
# FAKE_WL_SWAP: Samsung rebuilds the DeX display as 42 during the first session.
# FAKE_WL_DROP: the loopback session ends during the first session; a new one comes up as 43.
if [ ! -e "$FAKE_LOG.swapped" ] && [[ "$*" == *--display-id=41* ]]; then
  if [ -n "${FAKE_WL_SWAP:-}" ]; then touch "$FAKE_LOG.swapped"; echo 42 > "$FAKE_LOG.wlcur"; fi
  if [ -n "${FAKE_WL_DROP:-}" ]; then touch "$FAKE_LOG.swapped"; rm -f "$FAKE_LOG.wlcur"; echo 43 > "$FAKE_LOG.wlid"; fi
fi
sleep 0.3
exit 0
EOF
chmod +x "$tmp/bin/adb" "$tmp/bin/scrcpy"

export FAKE_LOG="$log" DEX_ADB="$tmp/bin/adb" DEX_SCRCPY="$tmp/bin/scrcpy" DEX_CONFIG_DIR="$tmp/cfg" DEX_NO_TUI=1
export DEX_SERVER_PATCHED="$tmp/no-patched-server" # tests must not depend on what this machine has installed
export DEX_WIRELESS_JAR="$tmp/no-wireless-jar" DEX_WIRELESS_SETTLE=0

fail() { echo "FAIL: $*"; echo "--- calls:"; cat "$log"; exit 1; }
expect() { grep -qF -- "$1" "$log" || fail "expected call: $1"; }

echo "# dry run prints the scrcpy command"
: > "$log"
export DEX_DRY_RUN=1
out="$(bash "$here/bin/dex" code --res 1536x864 --dpi 160 --screen dim --display virtual 2>&1)" || fail "dry run exit"
grep -q -- "--new-display=1536x864/160 --flex-display --no-vd-destroy-content" <<< "$out" || fail "virtual display args: $out"
out2="$(bash "$here/bin/dex" code --res 1536x864 --dpi 160 2>&1)" || fail "dry run overlay exit"
grep -q -- "--display-id=OVERLAY" <<< "$out2" || fail "One UI 9 defaults to the overlay display: $out2"
grep -q -- "--new-display" <<< "$out2" && fail "overlay mode must not create a virtual display: $out2"
out2="$(FAKE_ONEUI=80000 bash "$here/bin/dex" code 2>&1)"
grep -q -- "--new-display=" <<< "$out2" || fail "One UI 8.0 keeps the virtual display: $out2"
out2="$(bash "$here/bin/dex" code --display bogus 2>&1)" && fail "--display bogus must be rejected"

echo "# patched server: auto on Android 17 when installed -> virtual display + SCRCPY_SERVER_PATH"
grep -q "SCRCPY_SERVER_PATH" <<< "$out" && fail "no patched server installed: must not set SCRCPY_SERVER_PATH: $out"
printf 'fake' > "$tmp/scrcpy-server-dex"
out2="$(DEX_SERVER_PATCHED="$tmp/scrcpy-server-dex" bash "$here/bin/dex" code --res 1536x864 --dpi 160 2>&1)" || fail "patched dry run exit"
grep -q "SCRCPY_SERVER_PATH=$tmp/scrcpy-server-dex scrcpy -s R5CX1234567 --new-display=1536x864/160 --flex-display" <<< "$out2" || fail "patched server -> virtual display: $out2"
out2="$(DEX_SERVER_PATCHED="$tmp/scrcpy-server-dex" bash "$here/bin/dex" code --server stock 2>&1)"
grep -q "SCRCPY_SERVER_PATH" <<< "$out2" && fail "--server stock must not use the patched server: $out2"
grep -q -- "--display-id=OVERLAY" <<< "$out2" || fail "stock server on One UI 9 -> overlay: $out2"
out2="$(DEX_SERVER_PATCHED="$tmp/scrcpy-server-dex" FAKE_SDK=36 bash "$here/bin/dex" code 2>&1)"
grep -q "SCRCPY_SERVER_PATH" <<< "$out2" && fail "patched server is Android 17+ only: $out2"
out2="$(DEX_SERVER_PATCHED="$tmp/scrcpy-server-dex" bash "$here/bin/dex" code --server patched --display overlay 2>&1)"
grep -q "SCRCPY_SERVER_PATH=.* --display-id=OVERLAY" <<< "$out2" || fail "explicit --display overlay wins over the patched default: $out2"
out2="$(DEX_SERVER_PATCHED="$tmp/missing" bash "$here/bin/dex" code --server patched 2>&1)" || fail "missing patched server must fall back, not fail"
grep -q "Patched server not installed" <<< "$out2" || fail "missing patched server warning: $out2"
out2="$(bash "$here/bin/dex" code --server bogus 2>&1)" && fail "--server bogus must be rejected"
rm -f "$tmp/scrcpy-server-dex"
grep -q -- "--keep-active" <<< "$out" || fail "--keep-active missing"
grep -q -- "--stay-awake" <<< "$out" || fail "--stay-awake missing on USB"
grep -q -- "--video-bit-rate=16M" <<< "$out" || fail "code bitrate"
grep -q -- "--turn-screen-off" <<< "$out" && fail "dim mode must not pass --turn-screen-off"
grep -q -- "--mouse=uhid --mouse-bind=++++:bhsn" <<< "$out" || fail "Android 15+: real HID mouse on the DeX display: $out"
grep -q -- "--display-ime-policy=hide" <<< "$out" || fail "on-screen keyboard hidden on the DeX screen by default: $out"
grep -q -- "--video-buffer" <<< "$out" && fail "USB: no video buffer: $out"

echo "# Wi-Fi: no video buffer with the uhid mouse (pointer travels in the video), 50 ms with sdk"
out="$(FAKE_WIFI=1 bash "$here/bin/dex" code --display virtual 2>&1)" || fail "wifi dry run: $out"
grep -q -- "--video-buffer" <<< "$out" && fail "wifi + uhid must not buffer video: $out"
grep -q -- "--video-bit-rate=8M" <<< "$out" || fail "wifi halves the bitrate: $out"
out="$(FAKE_WIFI=1 bash "$here/bin/dex" code --display virtual --mouse sdk 2>&1)"
grep -q -- "--video-buffer=50" <<< "$out" || fail "wifi + sdk keeps the 50 ms buffer: $out"
echo "DEX_VIDEO_BUFFER=30" >> "$tmp/cfg/config"
out="$(FAKE_WIFI=1 bash "$here/bin/dex" code --display virtual 2>&1)"
grep -q -- "--video-buffer=30" <<< "$out" || fail "DEX_VIDEO_BUFFER override: $out"
sed -i.bak '/^DEX_VIDEO_BUFFER=/d' "$tmp/cfg/config"

echo "# DEX_IME=default leaves the IME policy alone; mirror never passes it"
echo "DEX_IME=default" >> "$tmp/cfg/config"
out="$(bash "$here/bin/dex" code 2>&1)"
grep -q -- "--display-ime-policy" <<< "$out" && fail "DEX_IME=default: $out"
sed -i.bak '/^DEX_IME=/d' "$tmp/cfg/config"
out="$(bash "$here/bin/dex" mirror 2>&1)"
grep -q -- "--display-ime-policy" <<< "$out" && fail "mirror has no secondary display: $out"

echo "# --mouse sdk / config DEX_MOUSE / old Android fall back to sdk"
out="$(bash "$here/bin/dex" code --mouse sdk 2>&1)"
grep -q -- "--mouse=sdk" <<< "$out" || fail "--mouse sdk: $out"
out="$(FAKE_SDK=34 bash "$here/bin/dex" code 2>&1)"
grep -q -- "--mouse=sdk" <<< "$out" || fail "Android 14 must use sdk mouse: $out"
echo "DEX_MOUSE=sdk" >> "$tmp/cfg/config"
out="$(bash "$here/bin/dex" code 2>&1)"
grep -q -- "--mouse=sdk" <<< "$out" || fail "DEX_MOUSE=sdk: $out"
sed -i.bak '/^DEX_MOUSE=/d' "$tmp/cfg/config"
out="$(bash "$here/bin/dex" code --mouse touch 2>&1)" && fail "--mouse touch must be rejected"
out="$(bash "$here/bin/dex" mirror 2>&1)"
grep -q -- "--mouse=" <<< "$out" && fail "mirror keeps scrcpy's default mouse: $out"

echo "# screen off passes --turn-screen-off"
out="$(bash "$here/bin/dex" code --screen-off --display virtual 2>&1)"
grep -q -- "--turn-screen-off" <<< "$out" || fail "--turn-screen-off missing: $out"

echo "# fullscreen uses the full screen size"
out="$(bash "$here/bin/dex" school --fullscreen --display virtual 2>&1)"
grep -q -- "--fullscreen" <<< "$out" || fail "--fullscreen missing"
grep -q -- "/140 " <<< "$out" || fail "school dpi 140: $out"

echo "# full start on One UI 9: wake, overlay display, freeform fix on it, dim + restore, overlay removed"
unset DEX_DRY_RUN
: > "$log"
out="$(bash "$here/bin/dex" code --screen dim --res 1536x864 2>&1)" || fail "start exit code: $out"
expect "input keyevent KEYCODE_WAKEUP"
grep -q "enable_freeform_support" "$log" && fail "One UI 8.5+: the freeform developer option must be left alone"
expect "settings put global overlay_display_devices 1536x864/160"
expect "wm set-display-windowing-mode -d 31 5"
expect "scrcpy -s R5CX1234567 --display-id=31 --keyboard=uhid --mouse=uhid"
expect "settings delete global overlay_display_devices"
expect "settings put system screen_brightness 0"
expect "settings put system screen_brightness 180"
expect "settings put system screen_brightness_mode 1"
grep -q "Overlay display 31 created" <<< "$out" || fail "overlay message: $out"
expect "settings put system mouse_pointer_acceleration_enabled 0" # unset = Android default on
expect "settings delete system mouse_pointer_acceleration_enabled" # back to unset on exit
[ -e "$log.overlay" ] && fail "overlay display must be removed on exit"
awk '/scrcpy -s/{f=1} /settings delete global overlay_display_devices/{if(!f){exit 1}}' "$log" || fail "overlay removed only after scrcpy"

echo "# uhid mouse: phone mouse acceleration off for the session, restored on exit"
: > "$log"
FAKE_ACCEL=1 bash "$here/bin/dex" code >/dev/null 2>&1 || fail "accel start"
expect "settings put system mouse_pointer_acceleration_enabled 0"
expect "settings put system mouse_pointer_acceleration_enabled 1"
awk '/scrcpy -s/{f=1} /mouse_pointer_acceleration_enabled 1/{if(!f){exit 1}}' "$log" || fail "acceleration restored before scrcpy ran"
: > "$log"
FAKE_ACCEL=1 bash "$here/bin/dex" code --mouse sdk >/dev/null 2>&1 || fail "sdk start"
grep -q "mouse_pointer_acceleration_enabled 0" "$log" && fail "sdk mouse must not touch acceleration"
echo "DEX_MOUSE_ACCEL=1" >> "$tmp/cfg/config"
: > "$log"
FAKE_ACCEL=1 bash "$here/bin/dex" code >/dev/null 2>&1 || fail "accel keep start"
grep -q "mouse_pointer_acceleration_enabled 0" "$log" && fail "DEX_MOUSE_ACCEL=1 keeps acceleration"
sed -i.bak '/^DEX_MOUSE_ACCEL=/d' "$tmp/cfg/config"

echo "# full start, virtual display: freeform fix on New display"
: > "$log"
out="$(bash "$here/bin/dex" code --display virtual 2>&1)" || fail "virtual start exit code: $out"
expect "wm set-display-windowing-mode -d 23 5"
grep -q "Desktop windowing enabled on DeX display 23" <<< "$out" || fail "freeform message: $out"
grep -q "overlay_display_devices" "$log" && fail "virtual mode must not touch the overlay setting"

echo "# overlay display never appears -> falls back to the virtual display"
: > "$log"
out="$(FAKE_NO_OVERLAY=1 bash "$here/bin/dex" code 2>&1)" || fail "fallback exit: $out"
expect "scrcpy -s R5CX1234567 --new-display="
grep -q "falling back" <<< "$out" || fail "fallback message: $out"
grep -q "force_desktop_mode_on_external_displays 1" "$log" && fail "force desktop is opt-in"
grep -q "^DEX_PHONE_SERIAL=R5CX1234567$" "$tmp/cfg/config" || fail "phone serial remembered"
grep -q "^DEX_PHONE_NAME=Galaxy S25$" "$tmp/cfg/config" || fail "phone name remembered"

echo "# DEX_FORCE_DESKTOP=1: setting applied for the session and restored"
: > "$log"
echo "DEX_FORCE_DESKTOP=1" >> "$tmp/cfg/config"
FAKE_FD=null bash "$here/bin/dex" code >/dev/null 2>&1 || fail "force desktop start"
expect "settings put global force_desktop_mode_on_external_displays 1"
expect "settings delete global force_desktop_mode_on_external_displays"
sed -i.bak '/^DEX_FORCE_DESKTOP=/d' "$tmp/cfg/config"

echo "# debug: logcat captured to a file"
: > "$log"
out="$(bash "$here/bin/dex" debug 2>&1)" || fail "debug exit: $out"
expect "logcat -c"
ls "$tmp"/cfg/debug-*.log >/dev/null 2>&1 || fail "debug log file missing: $out"
grep -q "Debug log saved" <<< "$out" || fail "debug summary: $out"

echo "# One UI 8.0: freeform option turned on and the unset value restored"
: > "$log"
FAKE_ONEUI=80000 FAKE_FF=null bash "$here/bin/dex" code >/dev/null 2>&1 || fail "One UI 8.0 start"
expect "settings put global enable_freeform_support 1"
expect "settings delete global enable_freeform_support"

echo "# config DEX_FREEFORM_SUPPORT=0 forces the option off on One UI 9 and restores it"
: > "$log"
echo "DEX_FREEFORM_SUPPORT=0" >> "$tmp/cfg/config"
bash "$here/bin/dex" code >/dev/null 2>&1 || fail "override start"
expect "settings put global enable_freeform_support 0"
expect "settings put global enable_freeform_support 1"
sed -i.bak '/^DEX_FREEFORM_SUPPORT=/d' "$tmp/cfg/config"

echo "# mirror does not touch freeform"
: > "$log"
bash "$here/bin/dex" mirror >/dev/null 2>&1 || fail "mirror exit"
grep -q "settings put global enable_freeform_support" "$log" && fail "mirror must not change freeform support"
grep -q "wm set-display-windowing-mode" "$log" && fail "mirror must not force windowing (no New display line expected)"
grep -q "overlay_display_devices" "$log" && fail "mirror must not create an overlay display"

echo "# patched server + virtual display: windowing mode reset to 0 (DeX decides), DEX_FREEFORM=1 forces 5"
: > "$log"
touch "$tmp/scrcpy-server-dex"
DEX_SERVER_PATCHED="$tmp/scrcpy-server-dex" bash "$here/bin/dex" code >/dev/null 2>&1 || fail "patched start exit"
expect "--new-display="
expect "wm set-display-windowing-mode -d 23 0"
expect "while true; do sleep 2; m=\$(wm get-display-windowing-mode -d 23)"
grep -q "wm set-display-windowing-mode -d 23 5" "$log" && fail "patched server: the virtual display must not be forced into freeform"
: > "$log"
DEX_SERVER_PATCHED="$tmp/scrcpy-server-dex" bash "$here/bin/dex" code --display overlay >/dev/null 2>&1 || fail "patched overlay exit"
expect "wm set-display-windowing-mode -d 31 5"
: > "$log"
printf 'DEX_FREEFORM=1\n' >> "$tmp/cfg/config"
DEX_SERVER_PATCHED="$tmp/scrcpy-server-dex" bash "$here/bin/dex" code >/dev/null 2>&1 || fail "patched forced start exit"
expect "wm set-display-windowing-mode -d 23 5"
sed -i.bak '/^DEX_FREEFORM=1$/d' "$tmp/cfg/config" && rm -f "$tmp/cfg/config.bak"

echo "# Samsung + loopback server installed: Wireless DeX display, mirrored with --display-id, disconnected on exit"
: > "$log"
touch "$tmp/scrcpydex-server.jar"
DEX_WIRELESS_JAR="$tmp/scrcpydex-server.jar" bash "$here/bin/dex" code >/dev/null 2>&1 || fail "wireless start exit"
expect "push $tmp/scrcpydex-server.jar /data/local/tmp/dex-wireless.jar"
expect "app_process / com.scrcpydex.server.Server activate"
expect "scrcpy -s R5CX1234567 --display-id=41 --keyboard=uhid --mouse=uhid"
expect "wm size 1920x1080 -d 41"
expect "wm density 160 -d 41"
expect "wm size reset -d 41"
expect "app_process / com.scrcpydex.server.Server disconnect"
grep -q "wm set-display-windowing-mode" "$log" && fail "wireless DeX: Samsung manages the windowing mode"
grep -q -- "--new-display" "$log" && fail "wireless DeX must not create a scrcpy display"

grep -c -- "--display-id=" "$log" | grep -qx 1 || fail "closing the window must not reconnect"

echo "# Samsung rebuilds the DeX display with a new id -> scrcpy reconnects to it"
: > "$log"; rm -f "$log.swapped" "$log.wlid"
FAKE_WL_SWAP=1 DEX_WIRELESS_JAR="$tmp/scrcpydex-server.jar" bash "$here/bin/dex" code >/dev/null 2>&1 || fail "wireless swap exit"
expect "scrcpy -s R5CX1234567 --display-id=41"
expect "scrcpy -s R5CX1234567 --display-id=42"
expect "wm size 1920x1080 -d 42"

echo "# the loopback session drops -> dex starts a new one and reconnects"
: > "$log"; rm -f "$log.swapped" "$log.wlid"
FAKE_WL_DROP=1 DEX_WIRELESS_JAR="$tmp/scrcpydex-server.jar" bash "$here/bin/dex" code >/dev/null 2>&1 || fail "wireless drop exit"
expect "scrcpy -s R5CX1234567 --display-id=43"
[ "$(grep -c "Server activate" "$log")" = 2 ] || fail "expected a second activate"
rm -f "$log.swapped" "$log.wlid"

echo "# wireless: --res sets the DeX display size, the density scales from 1080p"
: > "$log"
DEX_WIRELESS_JAR="$tmp/scrcpydex-server.jar" bash "$here/bin/dex" code --res 2560x1440 >/dev/null 2>&1 || fail "wireless res exit"
expect "wm size 2560x1440 -d 41"
expect "wm density 213 -d 41"
rm -f "$log.swapped" "$log.wlid"

echo "# Samsung refuses the loopback session -> falls back to the virtual display"
: > "$log"
FAKE_NO_WIRELESS=1 DEX_WIRELESS_JAR="$tmp/scrcpydex-server.jar" bash "$here/bin/dex" code >/dev/null 2>&1 || fail "wireless fallback exit"
expect "app_process / com.scrcpydex.server.Server activate"
expect "--new-display="
expect "wm set-display-windowing-mode -d 23 5"

echo "# not a Samsung phone -> no loopback session"
: > "$log"
FAKE_MANUFACTURER=google DEX_WIRELESS_JAR="$tmp/scrcpydex-server.jar" bash "$here/bin/dex" code >/dev/null 2>&1 || fail "non-samsung exit"
grep -q "com.scrcpydex.server.Server" "$log" && fail "loopback Wireless DeX is Samsung only"

echo "# --no-freeform skips the fix"
: > "$log"
bash "$here/bin/dex" code --no-freeform >/dev/null 2>&1 || fail "no-freeform exit"
grep -q "wm set-display-windowing-mode" "$log" && fail "--no-freeform must skip the windowing fix"
expect "scrcpy -s R5CX1234567 --display-id=31"

echo "# doctor"
out="$(bash "$here/bin/dex" doctor 2>&1)" || fail "doctor exit: $out"
grep -q "One UI:  9.0" <<< "$out" || fail "doctor One UI: $out"
grep -q "mouse mode:       uhid" <<< "$out" || fail "doctor mouse: $out"
grep -q "display mode:     overlay" <<< "$out" || fail "doctor display: $out"
grep -q "server:           stock" <<< "$out" || fail "doctor server: $out"
grep -q "remembered: Galaxy S25" <<< "$out" || fail "doctor remembered phone: $out"

echo "# wake"
: > "$log"
bash "$here/bin/dex" wake >/dev/null 2>&1 || fail "wake exit"
expect "input -d 0 keyevent KEYCODE_WAKEUP"

echo "# connect: remembered phone -> mDNS picks the remembered serial, endpoint + IP saved"
cat > "$tmp/bin/adb" <<'EOF'
#!/usr/bin/env bash
printf 'adb %s\n' "$*" >> "$FAKE_LOG"
case "$*" in
  "devices -l") printf 'List of devices attached\n192.168.1.5:37123 device product:dm1q model:SM_S931B\n' ;;
  "mdns services") printf 'List of discovered mdns services\nadb-OTHER000000-abcdef\t_adb-tls-connect._tcp\t192.168.1.9:41000\nadb-R5CX1234567-abcdef\t_adb-tls-connect._tcp\t192.168.1.5:37123\n' ;;
  "connect 192.168.1.5:37123") echo "connected to 192.168.1.5:37123" ;;
  connect*) echo "failed to connect" ;;
  *"getprop ro.serialno"*) echo "R5CX1234567" ;;
  *"getprop ro.product.marketname"*) echo "Galaxy S25" ;;
  *) ;;
esac
EOF
: > "$log"
out="$(bash "$here/bin/dex" connect 2>&1)" || fail "connect exit: $out"
expect "connect 192.168.1.5:37123"
grep -q "connect 192.168.1.9" "$log" && fail "must prefer the remembered phone's mDNS entry"
grep -q "^DEX_LAST_ENDPOINT=192.168.1.5:37123$" "$tmp/cfg/config" || fail "endpoint saved"
grep -q "^DEX_LAST_IP=192.168.1.5$" "$tmp/cfg/config" || fail "ip saved"

echo "# remembered serial comes from the phone just connected, not the first TCP device"
grep -q "^DEX_PHONE_SERIAL=R5CX1234567$" "$tmp/cfg/config" || fail "serial after connect"
grep -q "shell getprop ro.serialno" "$log" || fail "serial read after connect"
grep -q "adb -s 192.168.1.5:37123 shell getprop ro.serialno" "$log" || fail "serial must be read from the connected endpoint: $(grep serialno "$log")"

echo "# connect <port>: bare port uses the remembered IP"
: > "$log"
bash "$here/bin/dex" connect 37123 >/dev/null 2>&1 || fail "connect port exit"
expect "connect 192.168.1.5:37123"

echo "# no device, remembered phone: help mentions it, no pairing code asked (non-interactive)"
cat > "$tmp/bin/adb" <<'EOF'
#!/usr/bin/env bash
case "$*" in "devices -l") echo "List of devices attached" ;; connect*) echo "failed to connect" ;; *) ;; esac
EOF
set +e; out="$(bash "$here/bin/dex" code 2>&1)"; code=$?; set -e
[ "$code" -eq 2 ] || fail "remembered/no device exit code $code: $out"
grep -q "Remembered: Galaxy S25 (last at 192.168.1.5)" <<< "$out" || fail "remembered phone hint: $out"
grep -q "Trying last endpoint 192.168.1.5:37123" <<< "$out" || fail "last endpoint tried: $out"

echo "# no device -> exit 2"
cat > "$tmp/bin/adb" <<'EOF'
#!/usr/bin/env bash
case "$*" in "devices -l") echo "List of devices attached" ;; *) ;; esac
EOF
set +e; bash "$here/bin/dex" >/dev/null 2>&1; code=$?; set -e
[ "$code" -eq 2 ] || fail "no device exit code $code"

echo "ALL OK"
