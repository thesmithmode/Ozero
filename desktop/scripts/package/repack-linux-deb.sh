#!/usr/bin/env bash
set -euo pipefail
umask 022

fail() {
  printf 'Debian package repack failed: %s\n' "$*" >&2
  exit 1
}

compression_options=()
case "${OZERO_DEB_FAST_COMPRESSION:-0}" in
  0) ;;
  1) compression_options=(-Zgzip -z1) ;;
  *) fail "OZERO_DEB_FAST_COMPRESSION must be 0 or 1" ;;
esac

script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
repo_root="$(cd -- "$script_dir/../../.." && pwd)"
deb_dir="$repo_root/desktop/build/compose/binaries/main/deb"
helper_source="$repo_root/desktop/linux/ozero-net-helper"
helper_assembler="$repo_root/desktop/scripts/assemble-linux-net-helper.py"
hev_source="$repo_root/desktop/src/main/resources/native/linux-x86_64/hev-socks5-tunnel"
hev_sha256_source="$repo_root/desktop/src/main/resources/native/linux-x86_64/hev-runtime.sha256"
awg_go_source="$repo_root/desktop/src/main/resources/native/warp/linux-x86_64/amneziawg-go"
awg_tools_source="$repo_root/desktop/src/main/resources/native/warp/linux-x86_64/awg"
awg_go_license_source="$repo_root/desktop/src/main/resources/native/warp/linux-x86_64/AMNEZIAWG-GO-LICENSE.txt"
awg_tools_license_source="$repo_root/desktop/src/main/resources/native/warp/linux-x86_64/AMNEZIAWG-TOOLS-COPYING.txt"
go_license_source="$repo_root/desktop/src/main/resources/native/warp/linux-x86_64/GO-LICENSE.txt"
awg_manifest_source="$repo_root/desktop/src/main/resources/native/warp/linux-x86_64/source-manifest.json"
byedpi_source="$repo_root/desktop/src/main/resources/native/byedpi/linux-x86_64/ciadpi"
singbox_source="$repo_root/desktop/src/main/resources/native/singbox/linux-x86_64/sing-box"
singbox_library_source="$repo_root/desktop/src/main/resources/native/singbox/linux-x86_64/libcronet.so"
singbox_license_source="$repo_root/desktop/src/main/resources/native/singbox/linux-x86_64/LICENSE"
fptn_stager="$script_dir/stage-linux-fptn-runtime.py"
fptn_source="$repo_root/desktop/src/main/resources/native/fptn/linux-x86_64"
policy_source="$repo_root/desktop/linux/org.ozero.vpn.policy"
vendor_rule_source="$repo_root/desktop/linux/49-ozero-vpn.rules"
verifier_source="$repo_root/desktop/linux/ozero-auth-verify"
auth_source="$repo_root/desktop/linux/ozero-auth-agent.c"
tray_source="$repo_root/desktop/linux/ozero-tray.py"
icon_source="$repo_root/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png"
auth_policy="$repo_root/desktop/linux/ozero-auth-policy.h"
rulesets_list="$repo_root/desktop/rulesets/bundled.txt"
rulesets_fetcher="$repo_root/desktop/scripts/rulesets/fetch_rulesets.py"
rulesets_source="${OZERO_RULESETS_DIR:-$repo_root/desktop/build/rulesets}"

temporary_root="${RUNNER_TEMP:-${TMPDIR:-/tmp}}"
[[ -d "$temporary_root" && -w "$temporary_root" ]] || fail "temporary directory is not writable: $temporary_root"
[[ -d "$deb_dir" && ! -L "$deb_dir" ]] || fail "Gradle Debian output directory is missing or is a symlink: $deb_dir"
for source in "$helper_source" "$helper_assembler" "$hev_source" "$hev_sha256_source" "$awg_go_source" "$awg_tools_source" \
  "$awg_go_license_source" "$awg_tools_license_source" "$go_license_source" \
  "$fptn_stager" "$awg_manifest_source" "$byedpi_source" "$singbox_source" "$singbox_library_source" "$singbox_license_source" "$policy_source" "$vendor_rule_source" "$verifier_source" "$auth_source" "$auth_policy" "$tray_source" "$icon_source"; do
  [[ -f "$source" && ! -L "$source" && -s "$source" ]] || fail "required payload file is missing, empty, or a symlink: $source"
done
python3 "$helper_assembler" --check || fail "generated Linux helper is stale"
# Routing rule-sets (.srs) are packaged into /usr/lib/ozero/rulesets; fetch them once if not staged.
if [[ ! -f "$rulesets_source/manifest.json" || ! -f "$rulesets_source/regions-manifest.json" ]]; then
  python3 "$rulesets_fetcher" --list "$rulesets_list" --output "$rulesets_source" || fail "could not fetch bundled rule-sets"
fi
python3 - "$rulesets_list" "$rulesets_source" <<'PY' || fail "bundled rule-sets do not match desktop/rulesets/bundled.txt"
import hashlib
import json
import pathlib
import re
import sys

listing = [line.split()[0] for line in pathlib.Path(sys.argv[1]).read_text(encoding="utf-8").splitlines()
           if line.strip() and not line.startswith("#")]
source = pathlib.Path(sys.argv[2])
manifest = json.loads((source / "manifest.json").read_text(encoding="utf-8"))
if sorted(manifest) != sorted(listing):
    raise SystemExit("rule-set manifest does not list exactly the bundled rule-sets")
for name in listing:
    path = source / name
    if path.is_symlink() or not path.is_file():
        raise SystemExit("rule-set is missing or a symlink: " + name)
    data = path.read_bytes()
    if not data.startswith(b"SRS") or len(data) != manifest[name]["size"] or hashlib.sha256(data).hexdigest() != manifest[name]["sha256"]:
        raise SystemExit("rule-set does not match its manifest: " + name)
regions = json.loads((source / "regions-manifest.json").read_text(encoding="utf-8"))
expected_regions = {name for name in regions if re.fullmatch(r"region-geoip-[a-z]{2}\.srs", name)}
expected_geosites = {"region-geosite-cn.srs", "region-geosite-ir.srs"}
if len(expected_regions) != 250 or expected_regions | expected_geosites != set(regions):
    raise SystemExit("regional rule-set manifest does not list the expected GeoIP and GeoSite files")
for name, metadata in regions.items():
    path = source / name
    if path.is_symlink() or not path.is_file():
        raise SystemExit("regional rule-set is missing or a symlink: " + name)
    data = path.read_bytes()
    if not data.startswith(b"SRS") or len(data) != metadata.get("size") or hashlib.sha256(data).hexdigest() != metadata.get("sha256"):
        raise SystemExit("regional rule-set does not match its manifest: " + name)
PY
[[ "$(<"$hev_sha256_source")" =~ ^[a-f0-9]{64}$ ]] || fail "HEV runtime checksum manifest is invalid"
for tool in basename cc chmod cmp cp dpkg-deb find install mkdir mktemp mv pkg-config python3 rm touch; do
  command -v "$tool" >/dev/null 2>&1 || fail "required tool is unavailable: $tool"
done

if [[ ${SOURCE_DATE_EPOCH+x} ]]; then
  source_date_epoch="$SOURCE_DATE_EPOCH"
else
  command -v git >/dev/null 2>&1 || fail "git is required to determine SOURCE_DATE_EPOCH"
  source_date_epoch="$(git -C "$repo_root" log -1 --format=%ct HEAD)" || fail "could not read the current commit timestamp"
fi
[[ "$source_date_epoch" =~ ^[0-9]{1,12}$ ]] || fail "SOURCE_DATE_EPOCH must be a non-negative Unix timestamp"
source_date_epoch="$(python3 - "$source_date_epoch" <<'PY'
import sys

value = int(sys.argv[1])
if value > 253402300799:
    raise SystemExit("SOURCE_DATE_EPOCH is outside the supported timestamp range")
print(value)
PY
)" || fail "SOURCE_DATE_EPOCH is invalid"
export SOURCE_DATE_EPOCH="$source_date_epoch"

scratch="$(mktemp -d "$temporary_root/ozero-deb-repack.XXXXXX")"
replacement=''
cleanup() {
  rm -rf -- "$scratch"
  if [[ -n "$replacement" ]]; then
    rm -f -- "$replacement"
  fi
}
trap cleanup EXIT

# Built on the Linux CI packaging runner. The installed agent is unprivileged.
pkg-config --exists gtk+-3.0 polkit-agent-1 polkit-gobject-1 x11 || fail "missing authentication agent development libraries"
cc -std=c11 -O2 -Wall -Wextra -o "$scratch/ozero-auth-agent" "$auth_source" \
  $(pkg-config --cflags --libs gtk+-3.0 polkit-agent-1 polkit-gobject-1 x11) || fail "could not build authentication agent"

package_list="$scratch/package-files.list"
find "$deb_dir" -mindepth 1 -maxdepth 1 -name '*.deb' -print0 > "$package_list" || fail "could not enumerate generated Debian packages in $deb_dir"
packages=()
mapfile -d '' packages < "$package_list"
(( ${#packages[@]} == 1 )) || fail "expected exactly one generated .deb in $deb_dir; found ${#packages[@]}"
package_file="${packages[0]}"
[[ -f "$package_file" && ! -L "$package_file" ]] || fail "generated package is not a regular file"

package_root="$scratch/package-root"
mkdir -p -- "$package_root"
dpkg-deb --raw-extract "$package_file" "$package_root"
entry="$(python3 "$script_dir/set-linux-startup-wm-class.py" "$package_root")"
# Use the same verified branded PNG as Android, not jpackage's generic Kotlin icon.
for icon_parent in "$package_root/opt" "$package_root/opt/ozero" "$package_root/opt/ozero/lib"; do
  [[ -d "$icon_parent" && ! -L "$icon_parent" ]] || fail "unsafe application icon directory"
done
package_icon="$package_root/opt/ozero/lib/Ozero.png"
[[ -f "$package_icon" && ! -L "$package_icon" ]] || fail "application icon is missing"
cmp -s "$icon_source" "$package_icon" || fail "jpackage did not use the Ozero launcher icon"
grep -Fxq 'Icon=ozero-Ozero' "$entry" || fail "desktop entry does not use the Ozero launcher icon"
# Match the installed desktop ID. Keep the original PNG and use a smaller
# viewport on the same embedded artwork for small panels and pinned launchers.
theme="$package_root/usr/share/icons/hicolor"
for directory in "$package_root/usr/share/icons" "$theme" "$theme/192x192" "$theme/192x192/apps" \
  "$theme/scalable" "$theme/scalable/apps"; do
  [[ ! -L "$directory" && ( ! -e "$directory" || -d "$directory" ) ]] || fail "unsafe icon theme directory"
  install -d -m 0755 "$directory"
done
theme_png="$theme/192x192/apps/ozero-Ozero.png"
theme_svg="$theme/scalable/apps/ozero-Ozero.svg"
for target in "$theme_png" "$theme_svg"; do
  [[ ! -e "$target" && ! -L "$target" ]] || fail "unexpected existing theme icon"
done
install -m 0644 "$package_icon" "$theme_png"
{
  printf '%s\n' '<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" width="152" height="152" viewBox="20 23 152 152">'
  printf '%s' '<image width="192" height="192" xlink:href="data:image/png;base64,'
  base64 -w 0 "$package_icon"
  printf '%s\n' '"/></svg>'
} > "$theme_svg"
chmod 0644 "$theme_svg"
control_file="$package_root/DEBIAN/control"
[[ -d "$package_root/DEBIAN" && ! -L "$package_root/DEBIAN" ]] || fail "extracted Debian control directory is missing or is a symlink"
[[ -f "$control_file" && ! -L "$control_file" ]] || fail "extracted Debian control file is missing"

update_control_after_staging() {
python3 - "$control_file" <<'PY'
from pathlib import Path
import re
import stat
import sys

control = Path(sys.argv[1])
try:
    lines = control.read_text(encoding="utf-8").splitlines()
except (OSError, UnicodeError) as error:
    raise SystemExit(f"cannot read Debian control file: {error}")

records = []
for line in lines:
    if not line:
        # Debian control files may include blank paragraph separators. The
        # repacked package has one control paragraph, so omit those separators.
        continue
    if line.startswith((" ", "\t")):
        if not records:
            raise SystemExit("orphan continuation line in Debian control file")
        records[-1]["lines"].append(line)
        records[-1]["values"].append(line[1:])
        continue
    match = re.fullmatch(r"([A-Za-z0-9][A-Za-z0-9-]*):(?: ?)(.*)", line)
    if match is None:
        raise SystemExit("invalid field in Debian control file")
    records.append({
        "name": match.group(1),
        "lines": [line],
        "values": [match.group(2)],
    })

package_fields = [record for record in records if record["name"].lower() == "package"]
depends_fields = [record for record in records if record["name"].lower() == "depends"]
if len(package_fields) != 1:
    raise SystemExit("Debian control file must contain exactly one Package field")
recommends_fields = [record for record in records if record["name"].lower() == "recommends"]
if len(depends_fields) > 1 or len(recommends_fields) > 1:
    raise SystemExit("Debian control file contains duplicate dependency fields")

required = ("python3", "iproute2", "pkexec", "util-linux", "nftables", "libpolkit-agent-1-0", "libpolkit-gobject-1-0")
if depends_fields:
    dependency_text = " ".join(depends_fields[0]["values"])
    dependencies = [item.strip() for item in dependency_text.split(",") if item.strip()]
else:
    dependencies = []

def is_direct_dependency(expression, package):
    # Count only a standalone mandatory dependency. An alternative such as
    # "other-package | python3" does not make python3 a package requirement.
    pattern = (
        r"" + re.escape(package)
        + r"(?::[A-Za-z0-9-]+)?(?:\s*\([^()]*\))?"
        + r"(?:\s*\[[^\]]*\])?(?:\s*<[^>]*>)?"
    )
    return re.fullmatch(pattern, expression.strip()) is not None

# jpackage derives Depends from the build host (libasound2t64 on Ubuntu 24.04,
# libasound2 on 22.04), which made the package uninstallable elsewhere. Rewrite the
# renamed 64-bit time_t libraries to alternatives and merge a fixed baseline valid on
# Ubuntu 22.04, Ubuntu 24.04 and Debian 12, so the result does not depend on the host.
time64_alternatives = {
    "libasound2": "libasound2t64 | libasound2",
    "libasound2t64": "libasound2t64 | libasound2",
    "libgtk-3-0": "libgtk-3-0t64 | libgtk-3-0",
    "libgtk-3-0t64": "libgtk-3-0t64 | libgtk-3-0",
    "libpng16-16": "libpng16-16t64 | libpng16-16",
    "libpng16-16t64": "libpng16-16t64 | libpng16-16",
}
baseline = (
    "libasound2t64 | libasound2", "libc6", "libexpat1", "libfontconfig1", "libfreetype6",
    "fonts-wqy-microhei | fonts-noto-cjk", "fonts-lohit-deva | fonts-noto-core",
    "libgl1", "libpng16-16t64 | libpng16-16", "libx11-6", "libxext6", "libxi6",
    "libxrender1", "libxtst6", "libgtk-3-0t64 | libgtk-3-0", "xdg-utils", "zlib1g",
    "hicolor-icon-theme", "librsvg2-common",
)
def base_name(expression):
    return re.split(r"[\s(:\[<]", expression.strip(), maxsplit=1)[0]
normalized = []
for item in list(baseline) + dependencies:
    if "|" not in item and base_name(item) in time64_alternatives:
        name = base_name(item)
        suffix = item.strip()[len(name):]
        item = " | ".join(part.strip() + suffix for part in time64_alternatives[name].split("|"))
    if item not in normalized:
        normalized.append(item)
dependencies = normalized
for package in required:
    if not any(is_direct_dependency(item, package) for item in dependencies):
        dependencies.append(package)

recommendations = [
    item.strip()
    for item in (" ".join(recommends_fields[0]["values"]).split(",") if recommends_fields else [])
    if item.strip()
]
if not any(is_direct_dependency(item, "network-manager") for item in recommendations):
    recommendations.append("network-manager")
recommendations = [item for item in recommendations if item != "systemd-resolved | systemd"]

def format_dependencies(field, items):
    # Fold only at dependency boundaries, which keeps the control syntax clear.
    result = []
    prefix = f"{field}: "
    current = prefix
    for index, item in enumerate(items):
        suffix = "," if index + 1 < len(items) else ""
        token = item + suffix
        separator = "" if current == prefix else " "
        if len(current) + len(separator) + len(token) > 78 and current != prefix:
            result.append(current)
            current = " " + token
        else:
            current += separator + token
    result.append(current)
    return result

# Debian Policy 5.6.20: measure the shipped payload, not the original jpackage tree.
root = control.parent.parent
installed_kib = 1  # The data archive includes its root directory.
seen = set()
for path in root.rglob("*"):
    if path.relative_to(root).parts[0] == "DEBIAN":
        continue
    info = path.lstat()
    if stat.S_ISREG(info.st_mode) or stat.S_ISLNK(info.st_mode):
        identity = (info.st_dev, info.st_ino)
        if identity not in seen:
            installed_kib += (info.st_size + 1023) // 1024
            seen.add(identity)
    else:
        installed_kib += 1

new_lines = []
for record in records:
    field = record["name"].lower()
    if field == "depends":
        new_lines.extend(format_dependencies("Depends", dependencies))
    elif field == "recommends":
        new_lines.extend(format_dependencies("Recommends", recommendations))
    elif field != "installed-size":
        new_lines.extend(record["lines"])
        if field == "package":
            if not depends_fields:
                new_lines.extend(format_dependencies("Depends", dependencies))
            if not recommends_fields:
                new_lines.extend(format_dependencies("Recommends", recommendations))
new_lines.append(f"Installed-Size: {installed_kib}")
control.write_text("\n".join(new_lines) + "\n", encoding="utf-8")
PY
}

python3 - "$package_root/DEBIAN" <<'PY'
from pathlib import Path
import sys

control_directory = Path(sys.argv[1])
path_setup = (
    'XDG_DATA_DIRS="/usr/share"\n'
    'export XDG_DATA_DIRS\n'
)
patched_scripts = []
for name in ("preinst", "postinst", "prerm", "postrm"):
    path = control_directory / name
    if not path.exists():
        if name == "postrm":
            path.write_text("#!/bin/sh\n", encoding="utf-8", newline="\n")
            path.chmod(0o755)
        else:
            continue
    if path.is_symlink() or not path.is_file():
        raise SystemExit(f"Debian maintainer script is not a regular file: {name}")
    try:
        content = path.read_text(encoding="utf-8")
    except (OSError, UnicodeError) as error:
        raise SystemExit(f"cannot read Debian maintainer script {name}: {error}")
    if "xdg-desktop-menu" not in content:
        continue
    if "XDG_DATA_DIRS" in content:
        raise SystemExit(f"Debian maintainer script already references XDG_DATA_DIRS: {name}")
    lines = content.splitlines(keepends=True)
    if not lines or not lines[0].startswith("#!"):
        raise SystemExit(f"Debian maintainer script has no interpreter line: {name}")
    script = lines[0] + path_setup + "".join(lines[1:])
    path.write_text(script, encoding="utf-8", newline="\n")
    if script.count(path_setup) != 1 or 'XDG_DATA_DIRS="${' in script:
        raise SystemExit(f"Debian maintainer script does not use a fixed XDG data path: {name}")
    patched_scripts.append(name)

if not patched_scripts:
    raise SystemExit("Debian package has no xdg-desktop-menu maintainer script to normalize")
if not {"postinst", "prerm"}.issubset(patched_scripts):
    raise SystemExit(
        "Debian package is missing the expected xdg-desktop-menu install or removal script"
    )

hooks = {
    # dpkg unwinds a failed prerm by invoking the old postinst, not just postrm.
    # resume is idempotent and retains the maintenance lock if cleanup is unsafe.
    "postinst": (
        'case "${1:-}" in\n'
        '  configure|abort-upgrade|abort-remove|abort-deconfigure)\n'
        '    if ! /usr/bin/env -i PATH=/usr/bin:/bin /usr/libexec/ozero/ozero-net-helper resume; then\n'
        '      printf "%s\\n" "Ozero could not resume VPN sessions after package setup or recovery." >&2\n'
        '      exit 1\n'
        '    fi\n'
        # jpackage's prerm already unregistered the menu; its postinst only registers on configure.
        '    if [ "$1" != configure ]; then\n'
        '      XDG_DATA_DIRS=/usr/share xdg-desktop-menu install /opt/ozero/lib/ozero-Ozero.desktop || exit 1\n'
        '    fi\n'
        '    ;;\n'
        'esac\n'
    ),
    "prerm": (
        'if [ "${1:-}" = "remove" ] || [ "${1:-}" = "upgrade" ]; then\n'
        '  if ! /usr/bin/env -i PATH=/usr/bin:/bin /usr/libexec/ozero/ozero-net-helper shutdown; then\n'
        '    printf "%s\\n" "Ozero could not stop VPN sessions; package change was cancelled." >&2\n'
        '    exit 1\n'
        '  fi\n'
        'fi\n'
        'if [ "${1:-}" = "remove" ]; then\n'
        '  if ! /usr/bin/env -i PATH=/usr/bin:/bin /usr/libexec/ozero/ozero-net-helper revoke-authorizations; then\n'
        '    printf "%s\\n" "Ozero could not revoke VPN authorizations; package removal was cancelled." >&2\n'
        '    exit 1\n'
        '  fi\n'
        'fi\n'
    ),
    "postrm": (
        'case "${1:-}" in\n'
        '  abort-upgrade|abort-remove|abort-deconfigure)\n'
        '    if [ -x /usr/libexec/ozero/ozero-net-helper ]; then\n'
        '      if ! /usr/bin/env -i PATH=/usr/bin:/bin /usr/libexec/ozero/ozero-net-helper resume; then\n'
        '        printf "%s\\n" "Ozero could not resume VPN sessions after package recovery." >&2\n'
        '        exit 1\n'
        '      fi\n'
        '    fi\n'
        '    ;;\n'
        'esac\n'
        'if [ "${1:-}" = "remove" ] && [ -x /usr/libexec/ozero/ozero-net-helper ]; then\n'
        '  if ! /usr/bin/env -i PATH=/usr/bin:/bin /usr/libexec/ozero/ozero-net-helper shutdown; then\n'
        '    printf "%s\\n" "Ozero could not complete VPN cleanup after package removal." >&2\n'
        '    exit 1\n'
        '  fi\n'
        'fi\n'
    ),
}
for name, hook in hooks.items():
    path = control_directory / name
    content = path.read_text(encoding="utf-8")
    lines = content.splitlines(keepends=True)
    if not lines or not lines[0].startswith("#!"):
        raise SystemExit(f"Debian maintainer script has no interpreter line: {name}")
    if "/usr/libexec/ozero/ozero-net-helper" in content:
        raise SystemExit(f"Debian maintainer script already contains Ozero lifecycle commands: {name}")
    script = lines[0] + hook + "".join(lines[1:])
    path.write_text(script, encoding="utf-8", newline="\n")
    path.chmod(0o755)
PY

# Reject symlinked or non-directory components before adding fixed system paths.
for directory in \
  "$package_root/usr" \
  "$package_root/usr/libexec" \
  "$package_root/usr/libexec/ozero" \
  "$package_root/usr/share" \
  "$package_root/usr/share/applications" \
  "$package_root/usr/share/desktop-directories" \
  "$package_root/usr/share/polkit-1" \
  "$package_root/usr/share/polkit-1/actions" \
  "$package_root/usr/share/polkit-1/rules.d"; do
  [[ ! -L "$directory" ]] || fail "package contains a symlink in a required path: ${directory#"$package_root"}"
  [[ ! -e "$directory" || -d "$directory" ]] || fail "package has a non-directory in a required path: ${directory#"$package_root"}"
done
install -d -m 0755 \
  "$package_root/usr/libexec/ozero" \
  "$package_root/usr/share/applications" \
  "$package_root/usr/share/desktop-directories" \
  "$package_root/usr/share/polkit-1/actions" \
  "$package_root/usr/share/polkit-1/rules.d"
chmod 0755 \
  "$package_root/usr/libexec" \
  "$package_root/usr/libexec/ozero" \
  "$package_root/usr/share/applications" \
  "$package_root/usr/share/desktop-directories" \
  "$package_root/usr/share/polkit-1" \
  "$package_root/usr/share/polkit-1/actions"

for destination in \
  "$package_root/usr/libexec/ozero/ozero-net-helper" \
  "$package_root/usr/libexec/ozero/ozero-auth-verify" \
  "$package_root/usr/share/polkit-1/rules.d/49-ozero-vpn.rules" \
  "$package_root/usr/libexec/ozero/ozero-auth-agent" \
  "$package_root/usr/libexec/ozero/ozero-tray.py" \
  "$package_root/usr/libexec/ozero/hev-socks5-tunnel" \
  "$package_root/usr/libexec/ozero/hev-runtime.sha256" \
  "$package_root/usr/libexec/ozero/amneziawg-go" \
  "$package_root/usr/libexec/ozero/awg" \
  "$package_root/usr/libexec/ozero/AMNEZIAWG-GO-LICENSE.txt" \
  "$package_root/usr/libexec/ozero/AMNEZIAWG-TOOLS-COPYING.txt" \
  "$package_root/usr/libexec/ozero/GO-LICENSE.txt" \
  "$package_root/usr/libexec/ozero/warp-source-manifest.json" \
  "$package_root/usr/libexec/ozero/ciadpi" \
  "$package_root/usr/libexec/ozero/sing-box" \
  "$package_root/usr/libexec/ozero/libcronet.so" \
  "$package_root/usr/libexec/ozero/SING-BOX-LICENSE.txt" \
  "$package_root/usr/share/polkit-1/actions/org.ozero.vpn.policy"; do
  [[ ! -L "$destination" ]] || fail "package contains a symlink at a required payload path: ${destination#"$package_root"}"
  [[ ! -e "$destination" || ! -d "$destination" ]] || fail "package contains a directory at a required payload path: ${destination#"$package_root"}"
done
staged_helper="$package_root/usr/libexec/ozero/ozero-net-helper"
python3 "$helper_assembler" --output "$staged_helper" || fail "failed to generate staged Linux helper"
[[ -f "$staged_helper" && ! -L "$staged_helper" ]] || fail "staged Linux helper was not generated as a regular file"
install -m 0755 "$scratch/ozero-auth-agent" "$package_root/usr/libexec/ozero/ozero-auth-agent"
install -m 0644 "$tray_source" "$package_root/usr/libexec/ozero/ozero-tray.py"
install -m 0755 "$hev_source" "$package_root/usr/libexec/ozero/hev-socks5-tunnel"
install -m 0644 "$hev_sha256_source" "$package_root/usr/libexec/ozero/hev-runtime.sha256"
install -m 0755 "$awg_go_source" "$package_root/usr/libexec/ozero/amneziawg-go"
install -m 0755 "$awg_tools_source" "$package_root/usr/libexec/ozero/awg"
install -m 0644 "$awg_go_license_source" "$package_root/usr/libexec/ozero/AMNEZIAWG-GO-LICENSE.txt"
install -m 0644 "$awg_tools_license_source" "$package_root/usr/libexec/ozero/AMNEZIAWG-TOOLS-COPYING.txt"
install -m 0644 "$go_license_source" "$package_root/usr/libexec/ozero/GO-LICENSE.txt"
install -m 0644 "$awg_manifest_source" "$package_root/usr/libexec/ozero/warp-source-manifest.json"
install -m 0755 "$byedpi_source" "$package_root/usr/libexec/ozero/ciadpi"
install -m 0755 "$singbox_source" "$package_root/usr/libexec/ozero/sing-box"
install -m 0644 "$singbox_library_source" "$package_root/usr/libexec/ozero/libcronet.so"
install -m 0644 "$singbox_license_source" "$package_root/usr/libexec/ozero/SING-BOX-LICENSE.txt"
python3 "$fptn_stager" --source "$fptn_source" --package-root "$package_root" || fail "could not stage the exact immutable FPTN runtime"
install -m 0644 "$policy_source" "$package_root/usr/share/polkit-1/actions/org.ozero.vpn.policy"
install -m 0644 "$vendor_rule_source" "$package_root/usr/share/polkit-1/rules.d/49-ozero-vpn.rules"
install -m 0755 "$verifier_source" "$package_root/usr/libexec/ozero/ozero-auth-verify"
for directory in "$package_root/usr/lib" "$package_root/usr/lib/ozero" "$package_root/usr/lib/ozero/rulesets"; do
  [[ ! -L "$directory" ]] || fail "package contains a symlink in a required path: ${directory#"$package_root"}"
done
install -d -m 0755 "$package_root/usr/lib/ozero/rulesets"
while read -r ruleset_name _; do
  [[ -z "$ruleset_name" || "$ruleset_name" == \#* ]] && continue
  install -m 0644 "$rulesets_source/$ruleset_name" "$package_root/usr/lib/ozero/rulesets/$ruleset_name"
done < "$rulesets_list"
install -m 0644 "$rulesets_source/manifest.json" "$package_root/usr/lib/ozero/rulesets/manifest.json"
install -m 0644 "$rulesets_source/regions-manifest.json" "$package_root/usr/lib/ozero/rulesets/regions-manifest.json"
for region_ruleset in "$rulesets_source"/region-geoip-??.srs "$rulesets_source"/region-geosite-*.srs; do
  [[ -f "$region_ruleset" && ! -L "$region_ruleset" ]] || fail "regional rule-set is not a regular file: $region_ruleset"
  install -m 0644 "$region_ruleset" "$package_root/usr/lib/ozero/rulesets/$(basename -- "$region_ruleset")"
done
update_control_after_staging
find "$package_root" -exec touch -h -d "@$SOURCE_DATE_EPOCH" -- {} +

candidate="$scratch/repacked.deb"
dpkg-deb --build --root-owner-group "${compression_options[@]}" "$package_root" "$candidate"
[[ -s "$candidate" ]] || fail "dpkg-deb did not produce a non-empty package"

dpkg-deb --contents "$candidate" > "$scratch/contents.txt"
python3 - "$scratch/contents.txt" "$rulesets_source/regions-manifest.json" <<'PY'
from pathlib import Path
import json
import sys

listing = Path(sys.argv[1]).read_text(encoding="utf-8", errors="strict").splitlines()
expected = {
    "./usr/libexec/ozero": ("drwxr-xr-x", "root/root"),
    "./usr/share/applications": ("drwxr-xr-x", "root/root"),
    "./usr/share/desktop-directories": ("drwxr-xr-x", "root/root"),
    "./usr/libexec/ozero/ozero-net-helper": ("-rwxr-xr-x", "root/root"),
    "./usr/libexec/ozero/ozero-auth-verify": ("-rwxr-xr-x", "root/root"),
    "./usr/share/polkit-1/rules.d/49-ozero-vpn.rules": ("-rw-r--r--", "root/root"),
    "./usr/libexec/ozero/ozero-auth-agent": ("-rwxr-xr-x", "root/root"),
    "./usr/libexec/ozero/ozero-tray.py": ("-rw-r--r--", "root/root"),
    "./opt/ozero/lib/Ozero.png": ("-rw-r--r--", "root/root"),
    "./usr/share/icons/hicolor/192x192/apps/ozero-Ozero.png": ("-rw-r--r--", "root/root"),
    "./usr/share/icons/hicolor/scalable/apps/ozero-Ozero.svg": ("-rw-r--r--", "root/root"),
    "./usr/libexec/ozero/hev-socks5-tunnel": ("-rwxr-xr-x", "root/root"),
    "./usr/libexec/ozero/hev-runtime.sha256": ("-rw-r--r--", "root/root"),
    "./usr/libexec/ozero/amneziawg-go": ("-rwxr-xr-x", "root/root"),
    "./usr/libexec/ozero/awg": ("-rwxr-xr-x", "root/root"),
    "./usr/libexec/ozero/AMNEZIAWG-GO-LICENSE.txt": ("-rw-r--r--", "root/root"),
    "./usr/libexec/ozero/AMNEZIAWG-TOOLS-COPYING.txt": ("-rw-r--r--", "root/root"),
    "./usr/libexec/ozero/GO-LICENSE.txt": ("-rw-r--r--", "root/root"),
    "./usr/libexec/ozero/warp-source-manifest.json": ("-rw-r--r--", "root/root"),
    "./usr/libexec/ozero/ciadpi": ("-rwxr-xr-x", "root/root"),
    "./usr/libexec/ozero/sing-box": ("-rwxr-xr-x", "root/root"),
    "./usr/libexec/ozero/libcronet.so": ("-rw-r--r--", "root/root"),
    "./usr/libexec/ozero/SING-BOX-LICENSE.txt": ("-rw-r--r--", "root/root"),
    "./usr/libexec/ozero/fptn": ("drwxr-xr-x", "root/root"),
    "./usr/libexec/ozero/fptn/licenses": ("drwxr-xr-x", "root/root"),
    "./usr/libexec/ozero/fptn/fptn-desktop-host": ("-rwxr-xr-x", "root/root"),
    "./usr/libexec/ozero/fptn/libfptn_desktop_host.so": ("-rw-r--r--", "root/root"),
    "./usr/libexec/ozero/fptn/SHA256SUMS": ("-rw-r--r--", "root/root"),
    "./usr/libexec/ozero/fptn/provenance.json": ("-rw-r--r--", "root/root"),
    "./usr/libexec/ozero/fptn/FPTN-LICENSE.txt": ("-rw-r--r--", "root/root"),
    "./usr/libexec/ozero/fptn/licenses/base64-LICENSE": ("-rw-r--r--", "root/root"),
    "./usr/libexec/ozero/fptn/licenses/boringssl-LICENSE": ("-rw-r--r--", "root/root"),
    "./usr/libexec/ozero/fptn/licenses/camouflage_tls-LICENSE": ("-rw-r--r--", "root/root"),
    "./usr/libexec/ozero/fptn/licenses/fptn-LICENSE": ("-rw-r--r--", "root/root"),
    "./usr/libexec/ozero/fptn/licenses/libtuntap-README.md": ("-rw-r--r--", "root/root"),
    "./usr/libexec/ozero/fptn/licenses/ntp_client-license.md": ("-rw-r--r--", "root/root"),
    "./usr/libexec/ozero/fptn/licenses/yaff-2-NOTICES": ("-rw-r--r--", "root/root"),
    "./usr/libexec/ozero/fptn/licenses/yaff-LICENSE": ("-rw-r--r--", "root/root"),
    "./usr/share/polkit-1/actions/org.ozero.vpn.policy": ("-rw-r--r--", "root/root"),
    "./usr/lib/ozero/rulesets": ("drwxr-xr-x", "root/root"),
    "./usr/lib/ozero/rulesets/manifest.json": ("-rw-r--r--", "root/root"),
    "./usr/lib/ozero/rulesets/regions-manifest.json": ("-rw-r--r--", "root/root"),
    "./usr/lib/ozero/rulesets/geosite-ru-blocked.srs": ("-rw-r--r--", "root/root"),
    "./usr/lib/ozero/rulesets/geoip-ru-blocked.srs": ("-rw-r--r--", "root/root"),
}
regions = json.loads(Path(sys.argv[2]).read_text(encoding="utf-8"))
if len(regions) != 252:
    raise SystemExit("unexpected regional rule-set count in package manifest")
for name in regions:
    expected[f"./usr/lib/ozero/rulesets/{name}"] = ("-rw-r--r--", "root/root")
found = {path: [] for path in expected}
for line in listing:
    fields = line.split()
    if len(fields) < 6:
        continue
    path = fields[-1].rstrip("/")
    if path in found:
        found[path].append((fields[0], fields[1]))
for path, (mode, owner) in expected.items():
    entries = found[path]
    if entries != [(mode, owner)]:
        raise SystemExit(
            f"package payload validation failed for {path}: expected one {mode} {owner} entry; got {entries}"
        )
PY

depends="$(dpkg-deb --field "$candidate" Depends)"
python3 - "$depends" <<'PY'
import re
import sys

value = sys.argv[1]
entries = [entry.strip() for entry in value.split(",") if entry.strip()]
required = ("python3", "iproute2", "pkexec", "util-linux", "nftables", "libpolkit-agent-1-0", "libpolkit-gobject-1-0")
def is_direct_dependency(expression, package):
    pattern = (
        re.escape(package)
        + r"(?::[A-Za-z0-9-]+)?(?:\s*\([^()]*\))?"
        + r"(?:\s*\[[^\]]*\])?(?:\s*<[^>]*>)?"
    )
    return re.fullmatch(pattern, expression.strip()) is not None
missing = [package for package in required if not any(is_direct_dependency(item, package) for item in entries)]
if missing:
    raise SystemExit("package is missing required direct Depends entries: " + ", ".join(missing))
PY

replacement="$(mktemp "$deb_dir/.$(basename -- "$package_file").repack.XXXXXX")"
cp -- "$candidate" "$replacement"
chmod --reference="$package_file" "$replacement"
cmp --silent -- "$candidate" "$replacement" || fail "validated package copy did not match the candidate"
mv -f -- "$replacement" "$package_file"
replacement=''
printf 'Repacked Debian package with root-owned helper payload: %s\n' "$package_file"
