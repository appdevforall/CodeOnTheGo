#!/usr/bin/env bash
# Builds the vendored sqlite-js for this host and runs test_schema.py with it.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
U=$HERE/../../subprojects/sqlite-js/upstream
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
gcc -shared -fPIC -O2 -w -DQJS_BUILD_LIBC -I"$U/src" -I"$U/libs" "$U/src/sqlitejs.c" "$U/libs/quickjs.c" -o "$WORK/js.so" -lm -lpthread -ldl
python3 -I "$HERE/test_schema.py" "$WORK/js.so"
