#!/usr/bin/env bash
# Run as an ordinary user on a throwaway display, never in an existing desktop session.
set -euo pipefail
[[ "$(id -u)" != 0 ]] || { echo "Run the menu smoke as an ordinary user" >&2; exit 1; }
command -v gio
command -v import
command -v convert
entry=/usr/share/applications/ozero-Ozero.desktop
test -f "$entry"
profile="$(mktemp -d "${TMPDIR:-/tmp}/ozero-menu-XXXXXX")"
# Keep the fresh menu profile separate from the CLI smokes and their migration paths.
export XDG_CONFIG_HOME="$profile/config" XDG_STATE_HOME="$profile/state"
export JAVA_TOOL_OPTIONS="-Duser.home=$profile"
export XDG_CURRENT_DESKTOP=X-Cinnamon
echo "OZERO_MENU_STAGE=starting-display"
timeout --kill-after=5s 60s dbus-run-session -- xvfb-run -a bash -euo pipefail -c '
  echo "OZERO_MENU_STAGE=display-ready"
  timeout -k 2s 15s gio launch "$1"
  echo "OZERO_MENU_STAGE=launch-returned"
  for attempt in $(seq 1 45); do
    while read -r window; do
      [[ -n "$window" ]] || continue
      pid="$(xdotool getwindowpid "$window" 2>/dev/null || true)"
      [[ "$pid" =~ ^[1-9][0-9]*$ ]] || continue
      if [[ "$(readlink -f "/proc/$pid/exe" || true)" == "$(readlink -f "$2")" ]]; then
        # A mapped Swing window may still be blank if the installed renderer failed.
        # Capture only this fresh application window, never the desktop or other sessions.
        if ! timeout -k 2s 5s import -silent -window "$window" "PNG:$3"; then continue; fi
        spread="$(convert "$3" -gravity center -crop 90%x80%+0+0 +repage -resize 128x128 \
          -colorspace Gray -format "%[fx:standard_deviation]" info:)"
        if ! LC_ALL=C awk -v spread="$spread" "BEGIN { exit !(spread > 0.018) }"; then continue; fi
        kill -TERM "$pid"
        printf "%s\n" "OZERO_DESKTOP_MENU_WINDOW_OK"
        exit 0
      fi
    done < <(xdotool search --all --onlyvisible --name "^Ozero VPN$" 2>/dev/null || true)
    sleep 1
  done
  echo "::error::Desktop menu entry did not paint a nonblank window owned by the installed Ozero launcher"
  exit 1
' bash "$entry" "${1:?installed launcher is required}" "${OZERO_MENU_SCREENSHOT:-$profile/paint.png}"
