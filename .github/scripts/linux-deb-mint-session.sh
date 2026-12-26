#!/usr/bin/env bash
# Only called in the owned, disposable Mint userspace. No host X11 or bus socket is shared.
set -euo pipefail
[[ -f /run/.containerenv && "$(id -u)" != 0 && "$XDG_RUNTIME_DIR" == "/run/user/$(id -u)" ]]
launcher="${1:?installed launcher required}"
export DISPLAY=:91 XAUTHORITY="$XDG_RUNTIME_DIR/ozero-xauth"
export DBUS_SESSION_BUS_ADDRESS="unix:path=$XDG_RUNTIME_DIR/ozero-test-bus"
export OZERO_MINT_PRIVATE_DISPLAY=1
umask 077
touch "$XAUTHORITY"
echo OZERO_MINT_STAGE=private-display-starting
xauth -f "$XAUTHORITY" add "$DISPLAY" MIT-MAGIC-COOKIE-1 "$(mcookie)"
Xvfb "$DISPLAY" -screen 0 1024x900x24 -dpi 96 -nolisten tcp -noreset -auth "$XAUTHORITY" >"$XDG_RUNTIME_DIR/xvfb.log" 2>&1 &
xpid=$!
buspid=
traypid=
wmpid=
cleanup() {
  kill "$xpid" 2>/dev/null || true
  if [[ -n "$traypid" ]]; then kill "$traypid" 2>/dev/null || true; fi
  if [[ -n "$buspid" ]]; then kill "$buspid" 2>/dev/null || true; fi
  if [[ -n "$wmpid" ]]; then kill "$wmpid" 2>/dev/null || true; fi
}
trap cleanup EXIT
for attempt in {1..35}; do
  if timeout --foreground -k 1s 1s xdotool getdisplaygeometry >/dev/null 2>&1; then break; fi
  if ! kill -0 "$xpid" 2>/dev/null || [[ "$attempt" == 35 ]]; then
    tail -n 15 "$XDG_RUNTIME_DIR/xvfb.log" >&2; echo "::error::Mint test display did not start"; exit 1
  fi
  sleep 0.15
done
echo OZERO_MINT_STAGE=private-display-ready
dbus-daemon --session --nofork --nopidfile --address="$DBUS_SESSION_BUS_ADDRESS" >"$XDG_RUNTIME_DIR/dbus.log" 2>&1 &
buspid=$!
for attempt in {1..20}; do
  if timeout --foreground -k 1s 1s gdbus call --session --dest org.freedesktop.DBus \
      --object-path /org/freedesktop/DBus --method org.freedesktop.DBus.ListNames >/dev/null 2>&1; then break; fi
  if ! kill -0 "$buspid" 2>/dev/null || [[ "$attempt" == 20 ]]; then
    tail -n 15 "$XDG_RUNTIME_DIR/dbus.log" >&2; echo "::error::Mint test session bus did not start"; exit 1
  fi
  sleep 0.15
done
echo OZERO_MINT_STAGE=private-bus-ready
tray_ready="$XDG_RUNTIME_DIR/ozero-tray-ready"
tray_log="$XDG_RUNTIME_DIR/ozero-tray.log"
timeout --foreground -k 2s 175s /usr/bin/python3 -I -B /mnt/ozero-mint-tray.py "$tray_ready" >"$tray_log" 2>&1 &
traypid=$!
for attempt in {1..100}; do
  if [[ -s "$tray_ready" ]]; then break; fi
  if ! kill -0 "$traypid" 2>/dev/null || [[ "$attempt" == 100 ]]; then
    cat "$tray_log" >&2; echo "::error::Native XApp tray check did not become ready"; exit 1
  fi
  sleep 0.15
done
grep -Fxq OZERO_MINT_NATIVE_TRAY_HELPER_OK "$tray_log"
echo OZERO_MINT_NATIVE_TRAY_HELPER_OK
# This disposable X server has no DRI device. Use Mesa's real CPU OpenGL backend;
# do not override Skiko's renderer selection in the normal launch or alter an installed host.
export LIBGL_ALWAYS_SOFTWARE=1 GALLIUM_DRIVER=llvmpipe
timeout -k 2s 12s glxinfo -B 2>&1 | grep -E 'direct rendering|renderer string|version string|Error' | head -12 || true
if ! bash /mnt/ozero-menu-smoke.sh "$launcher"; then
  echo "::warning::Mint default rendering failed; checking the exact same UI through Skiko software for diagnosis"
  # Never let the secondary diagnostic turn a broken normal launch green.
  SKIKO_RENDER_API=SOFTWARE bash /mnt/ozero-menu-smoke.sh "$launcher" || true
  exit 1
fi
if ! wait "$traypid"; then
  cat "$tray_log" >&2
  echo "::error::The installed application did not expose and retire the native tray icon"
  exit 1
fi
traypid=
cat "$tray_log"
grep -Fxq OZERO_MINT_NATIVE_TRAY_APPLICATION_ICON_OK "$tray_log"
grep -Fxq OZERO_MINT_NATIVE_TRAY_APPLICATION_CLOSED_OK "$tray_log"
echo OZERO_MINT_STAGE=menu-passed
# Keep the earlier no-WM ICCCM and XApp checks intact. A separate launch advertises
# only the EWMH icon capability if no real lightweight WM is already installed.
if command -v openbox >/dev/null 2>&1; then
  openbox >"$XDG_RUNTIME_DIR/ozero-openbox.log" 2>&1 &
  wmpid=$!
  echo OZERO_MINT_EWMH_REAL_WM=1
else
  /usr/bin/python3 -I -B /mnt/ozero-launch-entry.py --ewmh-capability \
    "$XDG_RUNTIME_DIR/ozero-ewmh-ready" >"$XDG_RUNTIME_DIR/ozero-ewmh.log" 2>&1 &
  wmpid=$!
  echo OZERO_MINT_EWMH_REAL_WM=0
fi
for attempt in {1..60}; do
  if /usr/bin/python3 -I -B /mnt/ozero-launch-entry.py --ewmh-check >/dev/null 2>&1; then break; fi
  if ! kill -0 "$wmpid" 2>/dev/null || [[ "$attempt" == 60 ]]; then
    echo "::error::The isolated EWMH icon capability did not become available"; exit 1
  fi
  sleep 0.1
done
OZERO_MINT_EWMH_REQUIRED=1 OZERO_MINT_EWMH_ICON_ONLY=1 bash /mnt/ozero-menu-smoke.sh "$launcher"
kill "$wmpid" 2>/dev/null || true
wait "$wmpid" 2>/dev/null || true
wmpid=
echo OZERO_MINT_STAGE=ewmh-icon-passed
log="$XDG_RUNTIME_DIR/ozero-first-profile.log"
if ! timeout --foreground -k 5s 90s "$launcher" --linux-first-launch-smoke >"$log" 2>&1; then
  tail -n 15 "$log" >&2; echo "::error::Installed first-profile check failed"; exit 1
fi
grep -Fqx OZERO_LINUX_FIRST_LAUNCH_OK "$log"
echo OZERO_MINT_STAGE=first-profile-passed
