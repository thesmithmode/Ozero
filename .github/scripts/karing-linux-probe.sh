#!/usr/bin/env bash
set -Eeuo pipefail

directory="${1:?private directory required}"
stage() { printf '%s\n' "$1" > "$directory/stage"; }

if [[ "${2:-}" == isolated ]]; then
  # This process has a private network, PID and mount namespace and no inherited credentials.
  stage XVFB
  xvfb-run -a -s "-screen 0 1280x800x24 -nolisten tcp" \
    bash "$directory/probe.sh" "$directory" display "$3" "$4" "$5"
  stage COMPLETE
  exit 0
fi

if [[ "${2:-}" == display ]]; then
  stage DBUS
  exec dbus-run-session -- bash "$directory/probe.sh" "$directory" session "$3" "$4" "$5"
fi

if [[ "${2:-}" == session ]]; then
  bash -c '
    set -Eeuo pipefail
    directory="$1"
    desktop="$2"
    binary="$3"
    bundled="$4"
    stage() { printf "%s\n" "$1" > "$directory/stage"; }
    stage DBUS
    gdbus call --session --dest org.freedesktop.DBus --object-path /org/freedesktop/DBus \
      --method org.freedesktop.DBus.ListNames > "$directory/dbus.log" 2>&1
    stage XDOTOOL
    xdotool getdisplaygeometry > "$directory/xdotool.log" 2>&1
    stage GL
    glxinfo -B > "$directory/gl.log" 2>&1
    stage WINDOW_MANAGER
    openbox > "$directory/window-manager.log" 2>&1 &
    wm=$!
    app=
    window_pid=
    cleanup() {
      status=$?
      if [[ -n "$app" ]]; then kill "$app" 2>/dev/null || true; fi
      if [[ -n "$window_pid" ]]; then kill "$window_pid" 2>/dev/null || true; fi
      kill "$wm" 2>/dev/null || true
      exit "$status"
    }
    trap cleanup EXIT
    wm_ready=false
    for ((attempt=0; attempt<25; attempt++)); do
      if wmctrl -m > "$directory/wm-check.log" 2>&1; then
        wm_ready=true
        break
      fi
      kill -0 "$wm" 2>/dev/null || break
      sleep 0.2
    done
    [[ "$wm_ready" == true ]]
    stage DESKTOP
    # Exercise the generic xdg-utils path with the upstream system entry,
    # which does not advertise the scheme in MimeType.
    xdg-mime default "$(basename "$desktop")" x-scheme-handler/karing
    [[ "$(xdg-mime query default x-scheme-handler/karing)" == "$(basename "$desktop")" ]]
    stage GUI_EXIT
    "$binary" > "$directory/gui.log" 2>&1 &
    app=$!
    visible=false
    for ((attempt=0; attempt<30; attempt++)); do
      if ! kill -0 "$app" 2>/dev/null; then
        stage GUI_EXIT
        if grep -Eqi "error while loading shared libraries|cannot open shared object file" "$directory/gui.log"; then
          stage MISSING_LIB
        elif grep -Eqi "permission denied|operation not permitted" "$directory/gui.log"; then
          stage PERMISSION
        elif grep -Eqi "dbus|d-bus" "$directory/gui.log"; then
          stage DBUS
        elif grep -Eqi "egl|opengl|glx|vulkan" "$directory/gui.log"; then
          stage GL
        fi
        exit 1
      fi
      stage WINDOW
      while IFS= read -r window; do
        [[ -n "$window" ]] || continue
        window_pid="$(xdotool getwindowpid "$window" 2>/dev/null || true)"
        if [[ "$window_pid" == "$app" ]] && \
            [[ "$(readlink -f "/proc/$window_pid/exe" 2>/dev/null || true)" == "$binary" ]]; then
          visible=true
          break
        fi
        window_pid=
      done < <(xdotool search --onlyvisible --pid "$app" 2>/dev/null || true)
      [[ "$visible" == true ]] && break
      sleep 1
    done
    [[ "$visible" == true ]]
    stage DISPATCH
    # No account, profile, consent or tunnel is configured.
    gio launch "$desktop" "karing://disconnect?background=true" > "$directory/launch.log" 2>&1
    kill -0 "$window_pid"
    stage DISPATCH_BUNDLED
    gio launch "$bundled" "karing://disconnect?background=true" >> "$directory/launch.log" 2>&1
    kill -0 "$window_pid"
  ' bash "$directory" "$3" "$4" "$5"
  exit 0
fi

stage DOWNLOAD
package="$directory/karing.deb"
curl --fail --location --silent --show-error --retry 2 --max-time 180 \
  --output "$package" \
  'https://github.com/KaringX/karing/releases/download/v1.2.28.3100/karing_1.2.28.3100_linux_amd64.deb'
stage PACKAGE_SHA256
printf '%s  %s\n' '6a24db3732cbd64ebe07c7db91280b1d8dbc1fd46757386a0f734d835f215147' "$package" | sha256sum --check --status
stage PACKAGE_ARCH
[[ "$(dpkg-deb --field "$package" Architecture)" == amd64 ]]
stage PACKAGE_VERSION
version="$(dpkg-deb --field "$package" Version)"
[[ "$version" == 1.2.28+3100 ]]
dpkg --validate-version "$version" >/dev/null 2>&1
stage PACKAGE_NAME
package_name="$(dpkg-deb --field "$package" Package)"
[[ "$package_name" == karing ]]

stage DEPENDENCIES
sudo apt-get update
# Install the verified package so its declared dependencies and desktop paths match deployment.
sudo apt-get install -y --no-install-recommends "$package" xvfb xauth dbus-daemon \
  xdotool desktop-file-utils xdg-utils libglib2.0-bin iproute2 mesa-utils openbox wmctrl

stage PACKAGE_BINARY
binary=/opt/karing/karing
service=/opt/karing/karingService
[[ "$(readlink -f /usr/bin/karing)" == "$binary" ]]
[[ -f "$binary" && ! -L "$binary" && "$(stat -c %s "$binary")" == 24640 ]]
printf '%s  %s\n' '88f5f71dbd1573e3b288ffaa38b8520c8cfc10091c39513581d83bb49c7f13f6' "$binary" | sha256sum --check --status
[[ "$(dpkg-query -S "$binary")" == "$package_name: $binary" ]]
stage PACKAGE_SERVICE
[[ -f "$service" && ! -L "$service" && "$(stat -c %s "$service")" == 73728248 ]]
printf '%s  %s\n' 'd3943acf7684995c9f4655c396fb5cc0c98e0c985d23cba8b054a7b0be185e12' "$service" | sha256sum --check --status
[[ "$(dpkg-query -S "$service")" == "$package_name: $service" ]]

stage DESKTOP_SYSTEM
desktop=/usr/share/applications/karing.desktop
bundled=/opt/karing/data/applications/karing.desktop
stage DESKTOP_NORMALIZE
mkdir -p "$directory/normalized/system" "$directory/normalized/bundled"
python3 - "$desktop" "$bundled" "$directory/normalized" <<'PY'
from pathlib import Path
import sys

for source, subdir in zip(sys.argv[1:3], ("system", "bundled")):
    data = Path(source).read_bytes().replace(b"\r\n", b"\n")
    if b"\r" in data:
        raise ValueError("Invalid desktop line ending")
    (Path(sys.argv[3]) / subdir / "karing.desktop").write_bytes(data)
PY
desktop-file-validate "$directory/normalized/system/karing.desktop"
stage DESKTOP_BUNDLED
desktop-file-validate "$directory/normalized/bundled/karing.desktop"
stage DESKTOP_ENTRIES
# Parse the Desktop Entry command without evaluating shell syntax.
python3 - "$desktop" "$bundled" <<'PY'
import configparser
import os
import shlex
import shutil
import sys

for path in sys.argv[1:]:
    entry = configparser.ConfigParser(interpolation=None, strict=True)
    entry.optionxform = str
    with open(path, encoding="utf-8") as source:
        entry.read_file(source)
    desktop = entry["Desktop Entry"]
    assert desktop["Type"] == "Application"
    if path == sys.argv[2]:
        assert "x-scheme-handler/karing" in desktop["MimeType"].split(";")
    command = shlex.split(desktop["Exec"])
    assert len(command) == 2 and command[1] in ("%u", "%U")
    assert command[0] == "karing"
    assert os.path.realpath(shutil.which(command[0]) or "") == "/opt/karing/karing"
PY
[[ -x "$binary" ]]

stage ISOLATION
mkdir -m 700 "$directory/home" "$directory/runtime" "$directory/config" "$directory/cache"
# Hide the runner home and host system bus. The private directory becomes /tmp.
cp -- "$0" "$directory/probe.sh"
runner_home="$(getent passwd "$(id -un)" | cut -d: -f6)"
[[ "$runner_home" == /home/* && -d "$runner_home" ]]
# The GUI receives only these explicit variables. Namespace exit kills remaining descendants.
sudo timeout --signal=TERM --kill-after=5 90 \
  unshare --mount --net --pid --fork --kill-child --mount-proc \
  bash -c '
    set -Eeuo pipefail
    mount --make-rprivate /
    mount --bind "$1" /tmp
    mount -t tmpfs -o mode=0755,nosuid,nodev tmpfs "$2"
    mount --bind /tmp/home "$2"
    mount -t tmpfs -o mode=0755,nosuid,nodev tmpfs /run
    mkdir -m 1777 /tmp/.X11-unix
    ip link set lo up
    cd /
    exec runuser -u "$3" -- env -i \
      PATH=/usr/bin:/bin HOME="$2" XDG_RUNTIME_DIR=/tmp/runtime \
      XDG_CONFIG_HOME=/tmp/config XDG_CACHE_HOME=/tmp/cache \
      LIBGL_ALWAYS_SOFTWARE=1 GALLIUM_DRIVER=llvmpipe \
      bash /tmp/probe.sh /tmp isolated "$4" "$5" "$6"
  ' bash "$directory" "$runner_home" "$(id -un)" "$desktop" "$binary" "$bundled"
