#!/usr/bin/env bash
set -Eeuo pipefail

directory="${1:?private directory required}"
stage() { printf '%s\n' "$1" > "$directory/stage"; }

if [[ "${2:-}" == isolated ]]; then
  # This process has a private network, PID and mount namespace and no inherited credentials.
  stage WINDOW
  desktop="$3"
  binary="$4"
  xvfb-run -a -s "-screen 0 1280x800x24 -nolisten tcp" dbus-run-session -- bash -c '
    set -Eeuo pipefail
    directory="$1"
    desktop="$2"
    binary="$3"
    bundled="$4"
    stage() { printf "%s\n" "$1" > "$directory/stage"; }
    stage DESKTOP
    # Exercise the generic xdg-utils path with the upstream system entry,
    # which does not advertise the scheme in MimeType.
    xdg-mime default "$(basename "$desktop")" x-scheme-handler/karing
    [[ "$(xdg-mime query default x-scheme-handler/karing)" == "$(basename "$desktop")" ]]
    stage WINDOW
    "$binary" > "$directory/gui.log" 2>&1 &
    app=$!
    window_pid=
    cleanup() {
      status=$?
      kill "$app" 2>/dev/null || true
      if [[ -n "$window_pid" ]]; then kill "$window_pid" 2>/dev/null || true; fi
      exit "$status"
    }
    trap cleanup EXIT
    visible=false
    for ((attempt=0; attempt<30; attempt++)); do
      if window="$(xdotool search --onlyvisible --name "^Karing" 2>/dev/null)" && [[ -n "$window" ]]; then
        window="${window%%$'\''\n'\''*}"
        window_pid="$(xdotool getwindowpid "$window")"
        if [[ "$(basename "$(readlink "/proc/$window_pid/exe")")" == karing ]]; then
          visible=true
          break
        fi
      fi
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
  ' bash "$directory" "$desktop" "$binary" "$5"
  stage COMPLETE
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
  xdotool desktop-file-utils xdg-utils libglib2.0-bin iproute2

stage PACKAGE_BINARY
binary=/opt/karing/karing
[[ "$(readlink -f /usr/bin/karing)" == "$binary" ]]
printf '%s  %s\n' '88f5f71dbd1573e3b288ffaa38b8520c8cfc10091c39513581d83bb49c7f13f6' "$binary" | sha256sum --check --status
[[ "$(dpkg-query -S "$binary")" == "$package_name: $binary" ]]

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
    mount -t tmpfs -o mode=0755,nosuid,nodev tmpfs /run
    mkdir -m 1777 /tmp/.X11-unix
    ip link set lo up
    cd /
    exec runuser -u "$3" -- env -i \
      PATH=/usr/bin:/bin HOME=/tmp/home XDG_RUNTIME_DIR=/tmp/runtime \
      XDG_CONFIG_HOME=/tmp/config XDG_CACHE_HOME=/tmp/cache \
      bash /tmp/probe.sh /tmp isolated "$4" "$5" "$6"
  ' bash "$directory" "$runner_home" "$(id -un)" "$desktop" "$binary" "$bundled"
