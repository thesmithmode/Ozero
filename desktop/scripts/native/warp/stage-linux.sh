#!/usr/bin/env bash
set -euo pipefail

script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
repo_root="$(cd -- "$script_dir/../../../.." && pwd)"
destination="$repo_root/desktop/src/main/resources/native/warp/linux-x86_64"
work="$(mktemp -d "${TMPDIR:-/tmp}/ozero-warp-linux.XXXXXX")"
cleanup() { rm -rf -- "$work"; }
trap cleanup EXIT

awg_go_commit='08fe3d33bbb116be09a6183d02609311b8b0c9e8'
awg_tools_commit='ee0f0a9aa34ff0a0da4b3433b9512781cfe02843'

for tool in git go make cc; do
  command -v "$tool" >/dev/null 2>&1 || { echo "Missing build tool: $tool" >&2; exit 1; }
done
[[ "$(go env GOOS)/$(go env GOARCH)" == 'linux/amd64' ]] || {
  echo 'The Linux AmneziaWG stager must run on Linux x86_64.' >&2
  exit 1
}
[[ "$(go env GOVERSION)" == 'go1.25.0' ]] || {
  echo 'The Linux AmneziaWG stager requires the pinned Go 1.25.0 toolchain.' >&2
  exit 1
}

timeout 5m git -c http.lowSpeedLimit=1000 -c http.lowSpeedTime=300 clone --quiet https://github.com/amnezia-vpn/amneziawg-go.git "$work/amneziawg-go"
git -C "$work/amneziawg-go" checkout --quiet --detach "$awg_go_commit"
[[ "$(git -C "$work/amneziawg-go" rev-parse HEAD)" == "$awg_go_commit" ]] || {
  echo 'Unexpected AmneziaWG Go source revision.' >&2
  exit 1
}

timeout 5m git -c http.lowSpeedLimit=1000 -c http.lowSpeedTime=300 clone --quiet https://github.com/amnezia-vpn/amneziawg-tools.git "$work/amneziawg-tools"
git -C "$work/amneziawg-tools" checkout --quiet --detach "$awg_tools_commit"
[[ "$(git -C "$work/amneziawg-tools" rev-parse HEAD)" == "$awg_tools_commit" ]] || {
  echo 'Unexpected AmneziaWG tools source revision.' >&2
  exit 1
}

mkdir -p "$work/output"
(cd "$work/amneziawg-go" && GOTOOLCHAIN=local go build -trimpath -buildvcs=false -ldflags='-s -w' -o "$work/output/amneziawg-go" .)
make -C "$work/amneziawg-tools/src" -j"$(getconf _NPROCESSORS_ONLN 2>/dev/null || printf '2')" wg
install -m 0755 "$work/amneziawg-tools/src/wg" "$work/output/awg"
install -m 0644 "$work/amneziawg-go/LICENSE" "$work/output/AMNEZIAWG-GO-LICENSE.txt"
install -m 0644 "$work/amneziawg-tools/COPYING" "$work/output/AMNEZIAWG-TOOLS-COPYING.txt"
install -m 0644 "$(go env GOROOT)/LICENSE" "$work/output/GO-LICENSE.txt"

cat > "$work/output/source-manifest.json" <<EOF
{
  "runtime": "AmneziaWG",
  "target": "linux-x86_64",
  "source_repository": "https://github.com/amnezia-vpn/amneziawg-go",
  "source_commit": "$awg_go_commit",
  "go_version": "$(go env GOVERSION)",
  "tools_repository": "https://github.com/amnezia-vpn/amneziawg-tools",
  "tools_source_commit": "$awg_tools_commit",
  "amneziawg_go_sha256": "$(sha256sum "$work/output/amneziawg-go" | cut -d ' ' -f 1)",
  "awg_tools_sha256": "$(sha256sum "$work/output/awg" | cut -d ' ' -f 1)"
}
EOF

mkdir -p "$(dirname -- "$destination")"
staged="$work/staged"
mkdir -p "$staged"
cp -a "$work/output/." "$staged/"
if [[ -L "$destination" ]]; then
  echo 'Refusing to replace a symlinked AmneziaWG runtime directory.' >&2
  exit 1
fi
rm -rf -- "$destination"
mv -- "$staged" "$destination"
printf 'Staged official AmneziaWG runtimes from %s and %s.\n' "$awg_go_commit" "$awg_tools_commit"
