#!/usr/bin/env bash
set -euo pipefail
[[ $# == 1 && $1 == /* ]] || { echo "usage: $0 /absolute/output" >&2; exit 2; }
host=$(cd "$(dirname "$0")" && pwd)
src=$(realpath "$host/../../../main/cpp/src")
mkdir -p "$1"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
for header in common/logger/logger.h spdlog/spdlog.h \
    fptn-protocol-lib/https/{api_client/api_client,censorship_strategy,obfuscator/methods/tls/tls_obfuscator,websocket_client/websocket_client}.h \
    fptn-protocol-lib/connection/strategies/{base_strategy_connection,browser_mimicry/browser_mimicry,rolling_tunnel/rolling_tunnel}.h; do
  mkdir -p "$(dirname "$header")"
  echo '#include "protocol.h"' > "$header"
done
mapfile -d '' sources < <(find "$src" -name '*.cpp' -print0)
flags=(-std=c++20 -pthread -I"$host" -I. -I"$src" --coverage -fprofile-update=atomic)
g++ "${flags[@]}" -c "${sources[@]}"
# Only this Linux host executable advances the reconnect worker's steady clock.
g++ "${flags[@]}" ./*.o "$host/tests.cpp" -Wl,--wrap=_ZNSt6chrono3_V212steady_clock3nowEv,--wrap=_Znwm -o tests
timeout 30 ./tests
for source in "${sources[@]}"; do
  gcov --json-format --branch-probabilities -o . "$source" > /dev/null
done
mv ./*.gcov.json.gz "$1/"
