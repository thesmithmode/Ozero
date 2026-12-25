#!/usr/bin/env bash
# Install the built Ozero .deb on one distribution, exercise it and purge it.
#   linux-deb-distro-smoke.sh PACKAGE_DIR                 native GitHub runner (Ubuntu 22.04/24.04)
#   linux-deb-distro-smoke.sh PACKAGE_DIR IMAGE           privileged container (for example debian:12)
# Every run ends with smoke_linux_deb_leftovers.py --after-purge: no interfaces, rules,
# route table entries, nftables DNS table, leases or package files may remain.
set -Eeuo pipefail
trap 'status=$?; printf "::error title=Linux .deb distro smoke::line %s (exit %s): %s\n" "$LINENO" "$status" "$BASH_COMMAND"; exit "$status"' ERR

package_dir="$(cd -- "${1:?package directory is required}" && pwd)"
image="${2:-}"
repo_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"

if [[ -n "$image" && "${OZERO_INSIDE_CONTAINER:-}" != 1 ]]; then
  exec docker run --rm --privileged --cgroupns=host \
    -e OZERO_INSIDE_CONTAINER=1 -e DEBIAN_FRONTEND=noninteractive \
    -v "$repo_root:/src:ro" -v "$package_dir:/pkg:ro" -w /src \
    "$image" bash /src/.github/scripts/linux-deb-distro-smoke.sh /pkg "$image"
fi

as_root() { if [[ "$(id -u)" -eq 0 ]]; then "$@"; else sudo "$@"; fi; }

smoke_sudo_policy() {
  local uid="${1:?numeric uid is required}"
  [[ "$uid" =~ ^[0-9]+$ ]] || return 1
  sed "s/@UID@/$uid/g" <<'POLICY'
ozero-ci ALL=(root) NOPASSWD: /usr/bin/env ^PKEXEC_UID[=]@UID@ /usr/libexec/ozero/ozero-net-helper session$
ozero-ci ALL=(root) NOPASSWD: /usr/bin/mktemp ^-d -- /tmp/ozero-pkexec-smoke[.]XXXXXX$
ozero-ci ALL=(root) NOPASSWD: /usr/bin/install ^-o root -g root -m 0755 /tmp/ozero-pkexec-smoke-[0-9]+/pkexec /tmp/ozero-pkexec-smoke[.][a-zA-Z0-9]{6}/pkexec$
ozero-ci ALL=(root) NOPASSWD: /usr/bin/chmod ^0755 /tmp/ozero-pkexec-smoke[.][a-zA-Z0-9]{6}$
ozero-ci ALL=(root) NOPASSWD: /usr/bin/rm ^-rf -- /tmp/ozero-pkexec-smoke[.][a-zA-Z0-9]{6}$
POLICY
}

shopt -s nullglob
packages=("$package_dir"/*.deb)
(( ${#packages[@]} == 1 )) || { echo "::error::expected one .deb in $package_dir, found ${#packages[@]}"; exit 1; }
package="${packages[0]}"
package_name="$(dpkg-deb --field "$package" Package)"
printf 'Package %s %s on %s\n' "$package_name" "$(dpkg-deb --field "$package" Version)" "$(. /etc/os-release; echo "$PRETTY_NAME")"

as_root apt-get update -qq
# apt resolves the fixed Depends here; a host-specific dependency fails this step.
as_root apt-get install -y -qq xvfb xauth python3 "$package"

launcher="$(dpkg-query -L "$package_name" | awk '/\/bin\/Ozero$/ {print}')"
test -x "$launcher"
test -x /usr/libexec/ozero/ozero-net-helper
test -x /usr/libexec/ozero/ozero-auth-agent
test "$(stat -c '%U:%G:%a' /usr/libexec/ozero/ozero-auth-agent)" = root:root:755
test "$(stat -c '%U:%G:%a' /usr/libexec/ozero/ozero-tray.py)" = root:root:644
cmp -s "$repo_root/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" /opt/ozero/lib/Ozero.png
cmp -s /opt/ozero/lib/Ozero.png /usr/share/icons/hicolor/192x192/apps/ozero-Ozero.png
test -s /usr/share/icons/hicolor/scalable/apps/ozero-Ozero.svg
grep -Fxq 'Icon=ozero-Ozero' /usr/share/applications/ozero-Ozero.desktop
grep -Fxq 'Icon=ozero-Ozero' /opt/ozero/lib/ozero-Ozero.desktop
test -x /usr/bin/pkexec
cmp -s "$repo_root/desktop/linux/ozero-net-helper" /usr/libexec/ozero/ozero-net-helper

if [[ "$(id -u)" -eq 0 ]]; then
  if [[ "${OZERO_INSIDE_CONTAINER:-}" == 1 ]]; then
    apt-get install -y -qq sudo util-linux passwd coreutils
  fi
  id ozero-ci >/dev/null 2>&1 || useradd -m ozero-ci
  if [[ "${OZERO_INSIDE_CONTAINER:-}" == 1 ]]; then
    policy_file="$(mktemp)"
    smoke_sudo_policy "$(id -u ozero-ci)" >"$policy_file"
    visudo -cf "$policy_file"
    install -o root -g root -m 0440 "$policy_file" /etc/sudoers.d/ozero-ci-smoke
    rm -f -- "$policy_file"
    trap 'rm -f -- /etc/sudoers.d/ozero-ci-smoke' EXIT
    uid="$(id -u ozero-ci)"
    check_sudo_command() { runuser -u ozero-ci -- sudo -n -l -- "$@" >/dev/null; }
    check_sudo_command /usr/bin/env "PKEXEC_UID=$uid" /usr/libexec/ozero/ozero-net-helper session
    check_sudo_command /usr/bin/mktemp -d -- /tmp/ozero-pkexec-smoke.XXXXXX
    check_sudo_command /usr/bin/install -o root -g root -m 0755 /tmp/ozero-pkexec-smoke-123/pkexec /tmp/ozero-pkexec-smoke.aB1234/pkexec
    check_sudo_command /usr/bin/chmod 0755 /tmp/ozero-pkexec-smoke.aB1234
    check_sudo_command /usr/bin/rm -rf -- /tmp/ozero-pkexec-smoke.aB1234
    if check_sudo_command /usr/bin/env "PKEXEC_UID=0" /usr/libexec/ozero/ozero-net-helper session ||
       check_sudo_command /usr/bin/rm -rf -- /tmp/ozero-pkexec-smoke.aB1234/extra ||
       check_sudo_command /usr/bin/chmod 0755 /tmp/ozero-pkexec-smoke-123; then
      echo "::error::sudo policy accepted unexpected arguments"
      exit 1
    fi
  fi
  owner_uid="$(id -u ozero-ci)"
  owner_prefix=(runuser -u ozero-ci -- env HOME=/home/ozero-ci)
else
  owner_uid="$(id -u)"
  owner_prefix=()
fi

smoke_log="$(mktemp)"
chmod 0666 "$smoke_log"
if ! timeout --kill-after=10s 180s "${owner_prefix[@]}" xvfb-run -a "$launcher" --linux-package-smoke >"$smoke_log" 2>&1; then
  tail -n 80 "$smoke_log"
  echo "::error::--linux-package-smoke failed"
  exit 1
fi
grep -Fqx 'OZERO_LINUX_PACKAGE_SMOKE_OK' "$smoke_log"

# Real kernel checks of the DNS redirect and the other netns E2E tests.
(cd "$repo_root" && as_root python3 -m unittest discover -s desktop/tests -p 'test_*.py' -k NetnsE2E -v)

if [[ -z "$image" ]]; then
  # Native runners have systemd-resolved and the full installed-package lab:
  # real WireGuard traffic and reconnect, helper rollback, upgrade/remove with an active session.
  as_root /usr/bin/python3 -I -B "$repo_root/desktop/tests/smoke_linux_deb_warp.py" --owner-uid "$owner_uid"
  as_root python3 "$repo_root/desktop/tests/smoke_linux_deb_helper_cleanup.py" --owner-uid "$owner_uid"
  as_root python3 "$repo_root/desktop/tests/smoke_linux_deb_package_lifecycle.py" --owner-uid "$owner_uid" --package-file "$package"
  if ! dpkg-query -W -f='${db:Status-Status}' "$package_name" 2>/dev/null | grep -qx installed; then
    as_root apt-get install -y -qq "$package"
  fi
fi

as_root python3 "$repo_root/desktop/tests/smoke_linux_deb_leftovers.py"
as_root apt-get purge -y -qq "$package_name"
if dpkg-query -W -f='${db:Status-Status}' "$package_name" >/dev/null 2>&1; then
  echo "::error::$package_name is still registered after purge"
  exit 1
fi
as_root python3 "$repo_root/desktop/tests/smoke_linux_deb_leftovers.py" --after-purge
echo "OZERO_DISTRO_SMOKE_OK ${image:-native}"
