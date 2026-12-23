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
work="$(mktemp -d "${RUNNER_TEMP:?}/ozero-xia-XXXXXX")"
iso=linuxmint-22.1-cinnamon-64bit.iso
# https://linuxmint.com/edition.php?id=319 ; sha256sum.txt signed by Linux Mint's ISO key
# 27DE B156 44C6 B3CF 3BD7 D291 300F 846B A25B AE09. No third-party image or registry is trusted.
expected=ccf482436df954c0ad6d41123a49fde79352ca71f7a684a97d5e0a0c39d7f39f
downloaded=0
for base in https://mirrors.kernel.org/linuxmint/stable/22.1 https://mirror.csclub.uwaterloo.ca/linuxmint/stable/22.1 https://pub.linuxmint.io/stable/22.1; do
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
  for dir in merged squash iso; do
    if mountpoint -q -- "$work/$dir"; then sudo umount -- "$work/$dir" || true; fi
  done
}
trap cleanup EXIT
sudo mount -o loop,ro,nodev,nosuid,noexec "$work/$iso" "$work/iso"
sudo mount -t squashfs -o loop,ro,nodev,nosuid "$work/iso/casper/filesystem.squashfs" "$work/squash"
sudo mount -t overlay overlay -o "lowerdir=$work/squash,upperdir=$work/upper,workdir=$work/work" "$work/merged"
# Only the reviewed menu check and the immutable candidate enter the container. Its network is
# separate; it has no NET_ADMIN/SYS_ADMIN, no runner credentials, host devices or repository mount.
sudo podman run --rm --pull=never --network=bridge --cap-drop=NET_RAW --security-opt=no-new-privileges \
  --volume "$package:/mnt/ozero-candidate.deb:ro" --volume "$menu:/mnt/ozero-menu-smoke.sh:ro" \
  --env DEBIAN_FRONTEND=noninteractive --rootfs "$work/merged" /bin/bash -euo pipefail -c '
    . /etc/os-release
    [[ "$ID" == linuxmint && "$VERSION_ID" == 22.1 ]]
    grep -Eq "^EDITION=\"?Cinnamon\"?$" /etc/linuxmint/info
    dpkg-query -W -f="\${db:Status-Status}" cinnamon | grep -qx installed
    # Live images can also have an optional CD-ROM entry; no DVD is available to the container.
    if test -f /etc/apt/sources.list; then sed -i "/^deb cdrom:/d" /etc/apt/sources.list; fi
    apt-get -o Acquire::Retries=2 update -qq
    apt-get install --no-install-recommends -y -qq /mnt/ozero-candidate.deb xvfb xauth xdotool dbus-daemon libglib2.0-bin imagemagick
    package=$(dpkg-deb -f /mnt/ozero-candidate.deb Package)
    [[ "$package" == ozero ]]
    dpkg-query -W -f="\${db:Status-Status}" "$package" | grep -qx installed
    launcher=/opt/ozero/bin/Ozero
    test -x "$launcher"
    useradd --create-home ozeroqa
    runuser -u ozeroqa -- env HOME=/home/ozeroqa bash /mnt/ozero-menu-smoke.sh "$launcher"
    log=$(mktemp)
    if ! timeout -k 8s 180s runuser -u ozeroqa -- env HOME=/home/ozeroqa xvfb-run -a "$launcher" --linux-first-launch-smoke >"$log" 2>&1; then
      echo "Installed launcher failed its first-profile check on Mint" >&2; exit 1
    fi
    grep -Fqx OZERO_LINUX_FIRST_LAUNCH_OK "$log"
    apt-get purge -y -qq "$package"
    [[ ! -e "$launcher" ]]
    if dpkg-query -W "$package" >/dev/null 2>&1; then
      echo "Package is still registered after purge" >&2; exit 1
    fi
    echo "OZERO_MINT_22_1_USERSPACE_INSTALL_LAUNCH_PURGE_OK"
  '
