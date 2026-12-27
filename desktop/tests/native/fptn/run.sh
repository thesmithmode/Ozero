#!/usr/bin/env bash
set -euo pipefail

[[ ${1:-} == /* ]] || { echo "Usage: $0 /absolute/output" >&2; exit 2; }
tests=$(cd "$(dirname "$0")" && pwd)
overlay=$(cd "$tests/../../../scripts/native/fptn/overlay" && pwd)
mkdir -p "$1"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
flags=(-std=c++20 -pthread -I"$tests/stubs" -I"$overlay" -I"$tests/../../../../engine-fptn/src/main/cpp/src")
g++ "${flags[@]}" "$tests/retry.cpp" -o retry
timeout 15 ./retry
for name in fptn_host_api fptn_host_runner; do
  g++ "${flags[@]}" --coverage -fprofile-abs-path -fprofile-update=atomic -c "$overlay/$name.cpp"
done
g++ "${flags[@]}" -c "$tests/runner_faults.cpp"
g++ "${flags[@]}" --coverage fptn_host_api.o fptn_host_runner.o runner_faults.o \
  -Wl,--wrap=main,--wrap=_Znwm,--wrap=fptn_host_session_set_exit_callback -lcrypto -o runner
g++ "${flags[@]}" -c "$tests/api.cpp"
g++ "${flags[@]}" --coverage fptn_host_api.o api.o -lcrypto -o api
timeout 15 ./api
python3 "$tests/runner.py" ./runner
# Exercise the Windows continuation parser with the existing native stubs.
g++ "${flags[@]}" -DOZERO_FPTN_TEST_WINDOWS_PREFLIGHT -c "$overlay/fptn_host_runner.cpp" -o windows_runner.o
g++ "${flags[@]}" -c "$tests/windows_packet_channel_stub.cpp" -o windows_packet_channel_stub.o
g++ "${flags[@]}" --coverage fptn_host_api.o windows_runner.o windows_packet_channel_stub.o -lcrypto -o windows_runner
python3 "$tests/windows_preflight.py" ./windows_runner
# Test the actual Linux desktop TUN adapter, including all forbidden mutating ioctls.
g++ "${flags[@]}" --coverage -fprofile-abs-path -fprofile-update=atomic -c "$tests/owned_tun.cpp"
g++ --coverage owned_tun.o -o owned_tun
timeout 15 ./owned_tun
gcov --json-format --branch-probabilities fptn_host_api.gcno fptn_host_runner.gcno owned_tun.gcno > gcov.log
cp fptn_host_{api,runner}.gcov.json.gz owned_tun.gcov.json.gz "$1/"
