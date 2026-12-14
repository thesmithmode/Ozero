#!/usr/bin/env bash
# Run the real-kernel helper E2E tests (isolated network namespaces, never the host network).
# Needs root, nft and iproute2:  sudo desktop/scripts/run-netns-e2e.sh
set -euo pipefail
repo_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
if [[ "$(id -u)" -ne 0 ]]; then
  exec sudo -- "$0" "$@"
fi
cd "$repo_root"
exec python3 -m unittest discover -s desktop/tests -p 'test_*.py' -k NetnsE2E -v "$@"
