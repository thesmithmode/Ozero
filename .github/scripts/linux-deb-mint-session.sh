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
cleanup() {
  kill "$xpid" 2>/dev/null || true
  if [[ -n "$buspid" ]]; then kill "$buspid" 2>/dev/null || true; fi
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
bash /mnt/ozero-menu-smoke.sh "$launcher"
echo OZERO_MINT_STAGE=menu-passed
log="$XDG_RUNTIME_DIR/ozero-first-profile.log"
if ! timeout --foreground -k 5s 90s "$launcher" --linux-first-launch-smoke >"$log" 2>&1; then
  tail -n 15 "$log" >&2; echo "::error::Installed first-profile check failed"; exit 1
fi
grep -Fqx OZERO_LINUX_FIRST_LAUNCH_OK "$log"
echo OZERO_MINT_STAGE=first-profile-passed
