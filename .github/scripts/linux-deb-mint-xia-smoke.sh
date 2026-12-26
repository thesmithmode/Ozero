#!/usr/bin/env bash
# Opt-in GitHub-hosted acceptance: Mint's authentic 22.1 Cinnamon userspace, not a booted Mint kernel.
set -euo pipefail
[[ "${GITHUB_ACTIONS:-}" == true && "${RUNNER_ENVIRONMENT:-}" == github-hosted ]] ||
  { echo "Only run on a disposable GitHub-hosted Linux runner" >&2; exit 1; }
shopt -s nullglob
packages=("${1:?verified candidate directory is required}"/*.deb)
(( ${#packages[@]} == 1 ))
package="$(realpath -e -- "${packages[0]}")"
menu="$(realpath -e -- "$(dirname -- "$0")/linux-deb-menu-smoke.sh")"
session="$(realpath -e -- "$(dirname -- "$0")/linux-deb-mint-session.sh")"
tray_smoke="$(realpath -e -- "$(dirname -- "$0")/linux-deb-mint-tray.py")"
entry_launcher="$(realpath -e -- "$(dirname -- "$0")/linux-deb-launch-entry.py")"
work="$(mktemp -d "${RUNNER_TEMP:?}/ozero-xia-XXXXXX")"
iso=linuxmint-22.1-cinnamon-64bit.iso
# https://linuxmint.com/edition.php?id=319 ; sha256sum.txt signed by Linux Mint's ISO key
# 27DE B156 44C6 B3CF 3BD7 D291 300F 846B A25B AE09. No third-party image or registry is trusted.
expected=ccf482436df954c0ad6d41123a49fde79352ca71f7a684a97d5e0a0c39d7f39f
downloaded=0
# Waterloo completed the pinned image after the first mirror twice timed out on hosted CI.
for base in https://mirror.csclub.uwaterloo.ca/linuxmint/stable/22.1 https://pub.linuxmint.io/stable/22.1 https://mirrors.kernel.org/linuxmint/stable/22.1; do
  if curl --proto '=https' --proto-redir '=https' --fail --location --silent --show-error \
      --connect-timeout 10 --max-time 300 --retry 1 --max-filesize 4000000000 "$base/$iso" -o "$work/$iso" &&
      printf '%s  %s\n' "$expected" "$work/$iso" | sha256sum --check --status; then
    downloaded=1
    break
  fi
done
[[ "$downloaded" == 1 ]] || { echo "Verified Linux Mint Cinnamon ISO unavailable" >&2; exit 1; }
mkdir "$work"/{iso,squash,upper,work,merged}
cleanup() {
  if [[ -s "$work/cid" ]]; then
    read -r id < "$work/cid" || true
    if [[ "${id:-}" =~ ^[[:xdigit:]]{64}$ ]]; then
      sudo timeout --kill-after=3s 20s podman rm --force --time=2 "$id" >/dev/null 2>&1 || true
    fi
  fi
  for dir in merged squash iso; do
    if mountpoint -q -- "$work/$dir"; then sudo umount --lazy -- "$work/$dir" || true; fi
  done
}
trap cleanup EXIT
sudo mount -o loop,ro,nodev,nosuid,noexec "$work/$iso" "$work/iso"
sudo mount -t squashfs -o loop,ro,nodev,nosuid "$work/iso/casper/filesystem.squashfs" "$work/squash"
# Overlayfs takes the ownership/mode of its upper root, not just its lower filesystem.
# The official image must remain root-owned and traversable by the simulated login user.
sudo chown 0:0 "$work/upper" "$work/work"
sudo chmod --reference="$work/squash" "$work/upper"
sudo mount -t overlay overlay -o "lowerdir=$work/squash,upperdir=$work/upper,workdir=$work/work" "$work/merged"
# Only the reviewed menu check and the immutable candidate enter the container. Its network is
# separate; it has no NET_ADMIN/SYS_ADMIN, no runner credentials, host devices or repository mount.
echo "OZERO_MINT_STAGE=image-verified"
sudo timeout --kill-after=10s 12m podman run --rm --init --hostname=ozero-mint-ci --cidfile="$work/cid" --pull=never --network=bridge \
  --tmpfs /tmp:rw,exec,nosuid,nodev,mode=1777 --tmpfs /run:rw,mode=755 --shm-size=256m --cap-drop=NET_RAW --security-opt=no-new-privileges \
  --volume "$package:/mnt/ozero-candidate.deb:ro" --volume "$menu:/mnt/ozero-menu-smoke.sh:ro" \
  --volume "$entry_launcher:/mnt/ozero-launch-entry.py:ro" --volume "$session:/mnt/ozero-mint-session.sh:ro" \
  --volume "$tray_smoke:/mnt/ozero-mint-tray.py:ro" \
  --env DEBIAN_FRONTEND=noninteractive --rootfs "$work/merged" /bin/bash -euo pipefail -c '
    trap "echo OZERO_MINT_STAGE_ERROR:line=\$LINENO" ERR
    [[ "$(stat -c %u /)" == 0 ]]
    . /etc/os-release
    [[ "$ID" == linuxmint && "$VERSION_ID" == 22.1 ]]
    grep -Eq "^EDITION=\"?Cinnamon\"?$" /etc/linuxmint/info
    dpkg-query -W -f="\${db:Status-Status}" cinnamon | grep -qx installed
    # Live images can also have an optional CD-ROM entry; no DVD is available to the container.
    if test -f /etc/apt/sources.list; then sed -i "/^deb cdrom:/d" /etc/apt/sources.list; fi
    echo "OZERO_MINT_STAGE=dependencies"
    timeout -k 10s 180s apt-get -o Acquire::Retries=2 update -qq
    timeout -k 10s 240s apt-get install --no-install-recommends -y -qq /mnt/ozero-candidate.deb xvfb xauth xdotool dbus-daemon libglib2.0-bin imagemagick python3-gi gir1.2-glib-2.0 python3-xlib libgl1-mesa-dri libglx-mesa0 mesa-utils
    package=$(dpkg-deb -f /mnt/ozero-candidate.deb Package)
    [[ "$package" == ozero ]]
    dpkg-query -W -f="\${db:Status-Status}" "$package" | grep -qx installed
    launcher=/opt/ozero/bin/Ozero
    test -x "$launcher"
    useradd --create-home ozeroqa
    echo "OZERO_MINT_STAGE=installed"
    stat -c "mode=%a owner=%u path=%n" / /tmp /run /home/ozeroqa /usr/share/applications/ozero-Ozero.desktop "$launcher"
    uid=$(id -u ozeroqa)
    install -d -m 1777 -o root -g root /tmp/.X11-unix
    install -d -m 0700 -o "$uid" -g "$(id -g ozeroqa)" "/run/user/$uid"
    # Live ISO ships an existing, empty machine-id. --ensure refuses that file.
    # This is the disposable overlay only; never change an installed host identity.
    if [[ ! -s /etc/machine-id ]]; then
      dbus-uuidgen > /etc/machine-id
    fi
    dbus-uuidgen --get=/etc/machine-id >/dev/null
    timeout --foreground -k 5s 320s runuser -u ozeroqa -- env HOME=/home/ozeroqa XDG_RUNTIME_DIR="/run/user/$uid" \
      bash /mnt/ozero-mint-session.sh "$launcher"
    apt-get purge -y -qq "$package"
    [[ ! -e "$launcher" ]]
    if dpkg-query -W "$package" >/dev/null 2>&1; then
      echo "Package is still registered after purge" >&2; exit 1
    fi
    echo "OZERO_MINT_22_1_USERSPACE_INSTALL_LAUNCH_PURGE_OK"
  '
