#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
REPOSITORY_ROOT="$(cd -- "$SCRIPT_DIR/../../../.." && pwd)"
CPP_DIR="$REPOSITORY_ROOT/engine-byedpi/src/main/cpp"
STUB_DIR="$SCRIPT_DIR/stubs"
OUTPUT_DIR="${1:-$REPOSITORY_ROOT/coverage-native}"
CC_BIN="${CC:-cc}"
GCOV_BIN="${GCOV:-gcov}"

if [[ -z "${JAVA_HOME:-}" || ! -f "$JAVA_HOME/include/jni.h" ]]; then
  echo "JAVA_HOME with JNI headers is required" >&2
  exit 2
fi

command -v "$CC_BIN" >/dev/null
command -v "$GCOV_BIN" >/dev/null
mkdir -p "$OUTPUT_DIR/native-lib" "$OUTPUT_DIR/listener-control"

COMMON_FLAGS=(--coverage -O0 -g -std=c11 -D_GNU_SOURCE -pthread)
LISTENER_FLAGS=(--coverage -O0 -g -std=gnu11 -Wall -Wextra -Werror -pthread)
JNI_FLAGS=(-I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux")

# Keep gcov state for the two executables in separate directories.
"$CC_BIN" "${LISTENER_FLAGS[@]}" -I"$CPP_DIR" \
  -c "$CPP_DIR/listener-control.c" \
  -o "$OUTPUT_DIR/listener-control/listener-control.o"
"$CC_BIN" "${LISTENER_FLAGS[@]}" -I"$CPP_DIR" \
  -c "$SCRIPT_DIR/listener-control-test.c" \
  -o "$OUTPUT_DIR/listener-control/listener-control-test.o"
"$CC_BIN" --coverage -pthread \
  "$OUTPUT_DIR/listener-control/listener-control.o" \
  "$OUTPUT_DIR/listener-control/listener-control-test.o" \
  -o "$OUTPUT_DIR/listener-control/listener-control-test"
"$OUTPUT_DIR/listener-control/listener-control-test"

"$CC_BIN" "${COMMON_FLAGS[@]}" "${JNI_FLAGS[@]}" -I"$STUB_DIR" -I"$CPP_DIR" \
  -Dmain=byedpi_main -c "$CPP_DIR/native-lib.c" \
  -o "$OUTPUT_DIR/native-lib/native-lib.o"
"$CC_BIN" "${LISTENER_FLAGS[@]}" -I"$CPP_DIR" \
  -c "$CPP_DIR/listener-control.c" \
  -o "$OUTPUT_DIR/native-lib/listener-control.o"
"$CC_BIN" "${COMMON_FLAGS[@]}" "${JNI_FLAGS[@]}" -I"$STUB_DIR" -I"$CPP_DIR" \
  -c "$SCRIPT_DIR/native-lib-test.c" \
  -o "$OUTPUT_DIR/native-lib/native-lib-test.o"
"$CC_BIN" --coverage -pthread \
  "$OUTPUT_DIR/native-lib/native-lib.o" \
  "$OUTPUT_DIR/native-lib/listener-control.o" \
  "$OUTPUT_DIR/native-lib/native-lib-test.o" \
  -Wl,--wrap=calloc -Wl,--wrap=strdup \
  -o "$OUTPUT_DIR/native-lib/native-lib-test"
"$OUTPUT_DIR/native-lib/native-lib-test"

for target in listener-control native-lib; do
  case "$target" in
    listener-control) source="$CPP_DIR/listener-control.c" ;;
    native-lib) source="$CPP_DIR/native-lib.c" ;;
  esac
  (
    cd "$OUTPUT_DIR/$target"
    "$GCOV_BIN" --json-format --branch-counts --branch-probabilities \
      --object-directory=. "$source"
  )
done

echo "gcov JSON coverage written under $OUTPUT_DIR/{native-lib,listener-control}"
