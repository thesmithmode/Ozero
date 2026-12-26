#!/usr/bin/env bash
set -euo pipefail

[[ ${1:-} == /* ]] || { echo "Usage: $0 /absolute/output" >&2; exit 2; }
tests=$(cd "$(dirname "$0")" && pwd)
overlay=$(cd "$tests/../../../scripts/native/fptn/overlay" && pwd)
mkdir -p "$1"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
flags=(-std=c++20 -pthread -I"$tests/stubs" -I"$overlay")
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
# Test the actual Linux desktop TUN adapter, including all forbidden mutating ioctls.
g++ "${flags[@]}" --coverage -fprofile-abs-path -fprofile-update=atomic -c "$tests/owned_tun.cpp"
g++ --coverage owned_tun.o -o owned_tun
timeout 15 ./owned_tun
# Run the same packet fixture as Windows staging, with a POSIX socket adapter.
g++ "${flags[@]}" -I"$tests/winsock" --coverage -fprofile-abs-path -fprofile-update=atomic \
  -c "$overlay/windows_packet_fixture.cpp"
g++ --coverage windows_packet_fixture.o -lcrypto -o windows_packet_fixture
python3 "$tests/packet_fixture.py" ./windows_packet_fixture
gcov --json-format --branch-probabilities fptn_host_api.gcno fptn_host_runner.gcno \
  owned_tun.gcno windows_packet_fixture.gcno > gcov.log
cp fptn_host_{api,runner}.gcov.json.gz owned_tun.gcov.json.gz windows_packet_fixture.gcov.json.gz "$1/"
