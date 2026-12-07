#!/usr/bin/env bash
set -euo pipefail

for command_name in curl sha256sum unzip go; do
    command -v "$command_name" >/dev/null 2>&1 || {
        printf 'Required command not found: %s\n' "$command_name" >&2
        exit 1
    }
done

script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
repo_root="$(cd -- "$script_dir/../../../.." && pwd)"
destination_parent="$repo_root/desktop/src/main/resources/native/masque"
destination="$destination_parent/linux-x86_64"
release_url="https://github.com/Diniboy1123/usque/releases/download/v4.2.1/usque_4.2.1_linux_amd64.zip"
release_sha256="4117e20695078af9c11edecd1a826c009bbc7ea0b7f64458612b4198910bc313"

mkdir -p "$destination_parent"
staging_root="$(mktemp -d "$destination_parent/.linux-x86_64.XXXXXX")"
staged_output="$staging_root/new"
previous_output="$staging_root/previous"
mkdir "$staged_output"

restore_previous_output() {
    if [[ -e "$previous_output" && ! -e "$destination" ]]; then
        mv -- "$previous_output" "$destination"
    fi
    rm -rf -- "$staging_root"
}
trap restore_previous_output EXIT

archive="$staging_root/usque.zip"
curl --fail --location --silent --show-error --retry 3 --retry-all-errors --retry-delay 2 --connect-timeout 20 --max-time 300 --output "$archive" "$release_url"
printf '%s  %s\n' "$release_sha256" "$archive" | sha256sum --check --status
unzip -p "$archive" usque > "$staged_output/usque"
unzip -p "$archive" LICENSE.md > "$staged_output/LICENSE.md"
chmod 755 "$staged_output/usque"
chmod 644 "$staged_output/LICENSE.md"
(
    cd -- "$repo_root"
    GO111MODULE=off GOOS=linux GOARCH=amd64 CGO_ENABLED=0 \
        go build -trimpath -buildvcs=false -o "$staged_output/ozero-masque-ready" \
        ./desktop/scripts/native/masque/ready-hook/main.go
)
chmod 755 "$staged_output/ozero-masque-ready"

if [[ -e "$destination" ]]; then
    mv -- "$destination" "$previous_output"
fi
mv -- "$staged_output" "$destination"
