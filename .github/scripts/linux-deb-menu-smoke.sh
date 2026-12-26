#!/usr/bin/env bash
# Run as an ordinary user on a throwaway display, never in an existing desktop session.
set -euo pipefail
[[ "$(id -u)" != 0 ]] || { echo "Run the menu smoke as an ordinary user" >&2; exit 1; }
command -v gio
command -v import
command -v convert
# The first-run window can paint correctly yet render native language names as empty squares.
# Check the exact scripts in the shipped Chinese, Hindi and Japanese menu labels using fontconfig.
# fc-list rather than fc-match: the latter silently substitutes a font that lacks the glyph.
for glyph in 4e2d 7b80 8a9e 0939 093f; do
  if [[ -z "$(fc-list ":charset=$glyph" --format "%{family}")" ]]; then
    echo "::error::No installed font can render Ozero language-menu glyph U+$glyph" >&2
    exit 1
  fi
done
entry=/usr/share/applications/ozero-Ozero.desktop
test -f "$entry"
profile="$(mktemp -d "${TMPDIR:-/tmp}/ozero-menu-XXXXXX")"
# Keep the fresh menu profile separate from the CLI smokes and their migration paths.
export XDG_CONFIG_HOME="$profile/config" XDG_STATE_HOME="$profile/state"
export JAVA_TOOL_OPTIONS="-Duser.home=$profile"
export XDG_CURRENT_DESKTOP=X-Cinnamon
echo "OZERO_MENU_STAGE=starting-display"
display_runner=(dbus-run-session -- xvfb-run -a)
if [[ "${OZERO_MINT_PRIVATE_DISPLAY:-}" == 1 ]]; then
  # The Mint harness owns both sockets in a throwaway test container. Never use a login display.
  [[ -f /run/.containerenv && "$DISPLAY" == :91 && "$XAUTHORITY" == "$XDG_RUNTIME_DIR/ozero-xauth" ]]
  [[ "$DBUS_SESSION_BUS_ADDRESS" == "unix:path=$XDG_RUNTIME_DIR/ozero-test-bus" ]]
  display_runner=()
fi
menu_timeout=60s
if [[ "${OZERO_MINT_PRIVATE_DISPLAY:-}" == 1 ]]; then menu_timeout=90s; fi
if [[ "${OZERO_MENU_TEST_XEMBED:-}" == 1 ]]; then
  [[ "${OZERO_MINT_PRIVATE_DISPLAY:-}" != 1 ]]
  menu_timeout=150s
fi
script_dir="$(realpath -- "$(dirname -- "$0")")"
timeout --foreground --kill-after=5s "$menu_timeout" "${display_runner[@]}" bash -euo pipefail -c '
  echo "OZERO_MENU_STAGE=display-ready"
  launch_pid=""
  if [[ "${OZERO_MENU_TEST_XEMBED:-}" == 1 || "${OZERO_MINT_PRIVATE_DISPLAY:-}" == 1 ]]; then
    if [[ "${OZERO_MENU_TEST_XEMBED:-}" == 1 ]]; then
      /usr/bin/python3 -I -B "$5" --preflight
      receipt="$(mktemp "$XDG_STATE_HOME-ozero-gio-pid-XXXXXX")"
      timeout --foreground -k 3s 140s /usr/bin/python3 -I -B "$4" "$1" "$2" "$receipt" &
    else
      receipt="$(mktemp "$XDG_RUNTIME_DIR/ozero-gio-pid-XXXXXX")"
      timeout --foreground -k 3s 85s /usr/bin/python3 -I -B /mnt/ozero-launch-entry.py "$1" "$2" "$receipt" &
    fi
    launcher_supervisor=$!
    for poll in {1..60}; do
      if [[ -s "$receipt" ]]; then break; fi
      kill -0 "$launcher_supervisor"
      sleep 0.1
    done
    launch_pid="$(<"$receipt")"
    [[ "$launch_pid" =~ ^[1-9][0-9]*$ ]]
    printf "OZERO_MENU_GIO_LAUNCHED_PID=%s\n" "$launch_pid"
  else
    timeout -k 2s 15s gio launch "$1"
  fi
  echo "OZERO_MENU_STAGE=launch-returned"
  expected="$(readlink -f "$2")"
  for attempt in $(seq 1 45); do
    if [[ "$attempt" == 5 || "$attempt" == 30 ]]; then
      # Only the disposable app display and its named process, never argv or other windows.
      printf "OZERO_MENU_DIAGNOSTIC attempt=%s visible=%s app_pids=%s\n" "$attempt" \
        "$(xdotool search --all --onlyvisible --name "^Ozero VPN$" 2>/dev/null | tr "\n" "," || true)" \
        "$(pgrep -u "$(id -u)" -x Ozero | tr "\n" "," || true)"
    fi
    while read -r window; do
      [[ -n "$window" ]] || continue
      pid="$(xdotool getwindowpid "$window" 2>/dev/null || true)"
      [[ "$pid" =~ ^[1-9][0-9]*$ ]] || continue
      actual="$(readlink -f "/proc/$pid/exe" 2>/dev/null || true)"
      if [[ "$attempt" == 5 || "$attempt" == 30 ]]; then
        printf "OZERO_MENU_WINDOW window=%s pid=%s expected=%s actual=%s\n" "$window" "$pid" "$expected" "${actual:-unreadable}"
      fi
      # The unprivileged Mint test user cannot always read /proc/PID/exe. GIO supplies the PID from spawning the
      # exact installed executable; require that PID on the fresh private X11 display.
      # No extra privilege, unverified process name, or fallback to any visible window.
      if [[ -n "$launch_pid" && "$pid" != "$launch_pid" ]]; then continue; fi
      if [[ "$actual" == "$expected" || ( -z "$actual" && "$pid" == "$launch_pid" ) ]]; then
        # In the real-Polkit lab, assert this exact application PID still belongs
        # to the actual active local logind session, not merely the caller env.
        if [[ -n "${OZERO_MENU_SESSION_VERIFIER:-}" ]]; then
          /usr/bin/python3 -I -B "$OZERO_MENU_SESSION_VERIFIER" --verify-session-pid "$pid"
        fi
        # A mapped Swing window may still be blank if the installed renderer failed.
        # Capture only this fresh application window, never the desktop or other sessions.
        if ! timeout -k 2s 5s import -silent -window "$window" "PNG:$3"; then continue; fi
        spread="$(convert "$3" -gravity center -crop 90%x80%+0+0 +repage -resize 128x128 \
          -colorspace Gray -format "%[fx:standard_deviation]" info:)"
        if [[ "$attempt" == 5 || "$attempt" == 30 ]]; then echo "OZERO_MENU_PAINT spread=$spread"; fi
        if ! LC_ALL=C awk -v spread="$spread" "BEGIN { exit !(spread > 0.018) }"; then continue; fi
        if [[ "${OZERO_MINT_PRIVATE_DISPLAY:-}" == 1 ]]; then
          # Verify the actual app-owned icon in the protocol supported by this
          # display: without a WM, OpenJDK publishes an ICCCM pixmap.
          if ! timeout -k 2s 5s /usr/bin/python3 -I -B /mnt/ozero-launch-entry.py --icon "$window" "$pid"; then
            continue
          fi
        fi
        # The shipped fresh-profile menu opens the same two-column onboarding at 460x800
        # on this fixed-DPI virtual display. Exercise its actual Skip control, not app internals.
        geometry="$(xdotool getwindowgeometry --shell "$window")"
        width="$(sed -n "s/^WIDTH=//p" <<<"$geometry")"
        height="$(sed -n "s/^HEIGHT=//p" <<<"$geometry")"
        [[ "$width" =~ ^[0-9]+$ && "$height" =~ ^[0-9]+$ && "$width" -ge 400 ]]
        prefs="$XDG_CONFIG_HOME/ozero/desktop/preferences.properties"
        [[ ! -e "$prefs" ]]
        xdotool mousemove --window "$window" "$(( width / 4 ))" "$((height - 48))" click 1
        home="${3%.png}-home.png"
        for refresh in {1..20}; do
          if [[ -s "$prefs" ]] && ! grep -q "^onboardingPending=true" "$prefs"; then
            if timeout -k 2s 5s import -silent -window "$window" "PNG:$home"; then
              delta="$(convert "$3" "$home" -compose difference -composite -colorspace Gray -format "%[fx:mean]" info:)"
              if LC_ALL=C awk -v delta="$delta" "BEGIN {exit !(delta > 0.01)}"; then break; fi
            fi
          fi
          if [[ "$refresh" == 20 ]]; then
            echo "::error::The first-run button did not save settings and paint a different home screen"
            exit 1
          fi
          sleep 0.25
        done
        echo OZERO_ONBOARDING_TO_HOME_OK
        if [[ "${OZERO_MENU_TEST_XEMBED:-}" == 1 ]]; then
          /usr/bin/python3 -I -B "$5" --window "$window" --pid "$pid" --launcher "$expected"
          wait "$launcher_supervisor"
          echo OZERO_DESKTOP_NORMAL_CLOSE_OK
        elif [[ -n "$launch_pid" ]]; then
          # Home may paint before the asynchronous native tray advertises
          # its icon. Do not close the real app until the monitor saw it.
          if [[ "${OZERO_MINT_EWMH_ICON_ONLY:-}" != 1 ]]; then
            for tray_poll in {1..50}; do
              if [[ -s "$XDG_RUNTIME_DIR/ozero-tray-application-ready" ]]; then break; fi
              if [[ "$tray_poll" == 50 ]]; then
                echo "::error::The application did not advertise the native XApp tray icon"
                exit 1
              fi
              sleep 0.2
            done
          fi
          timeout -k 2s 5s /usr/bin/python3 -I -B /mnt/ozero-launch-entry.py --close "$window" "$pid"
          # This is the original GIO direct child, not merely a disappearance of a window.
          # Require an ordinary application close, never force or overlook a failed shutdown.
          wait "$launcher_supervisor"
          echo OZERO_DESKTOP_NORMAL_CLOSE_OK
        else
          kill -TERM "$pid"
        fi
        printf "%s\n" "OZERO_DESKTOP_MENU_WINDOW_OK"
        exit 0
      fi
    done < <(xdotool search --all --onlyvisible --name "^Ozero VPN$" 2>/dev/null || true)
    sleep 1
  done
  echo "::error::Desktop menu entry did not paint a nonblank window owned by the installed Ozero launcher"
  exit 1
' bash "$entry" "${1:?installed launcher is required}" "${OZERO_MENU_SCREENSHOT:-$profile/paint.png}" \
  "$script_dir/linux-deb-launch-entry.py" "$script_dir/linux-deb-xembed-tray.py"
