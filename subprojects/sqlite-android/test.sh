#!/usr/bin/env bash
# Host test of our change to SQLite, patches/sqlite/0001-parse-tree.patch (ADFA-7867):
# src/test/c/parse_tree_test.c, with upstream/sqlite built with the options in CMakeLists.txt, under
# AddressSanitizer + UBSan and under ThreadSanitizer. Needs gcc.
# Usage: test.sh
set -euo pipefail
cd "$(dirname "$0")"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
# The options of the first target_compile_definitions, without its comments
mapfile -t OPTIONS < <(sed 's/#.*//; s/[[:space:]]*$//' src/main/cpp/CMakeLists.txt |
	sed -n '/^target_compile_definitions(sqlite3x PRIVATE$/,/)$/p' |
	sed '1d; s/)$//; s/^[[:space:]]*//; /^$/d; s/^/-D/')
[[ " ${OPTIONS[*]} " == *" -DCOGO_PARSE_TREE "* ]] || { echo "CMakeLists.txt doesn't define COGO_PARSE_TREE" >&2; exit 1; }

# run NAME FLAGS...: one build and run of the test; -O1 keeps the build short
run() {
	local name=$1
	shift
	gcc -O1 -g -w "${OPTIONS[@]}" -DPACKED= "$@" -Iupstream/sqlite src/test/c/parse_tree_test.c upstream/sqlite/sqlite3.c \
		-o "$WORK/$name" -lpthread -ldl -lm
	echo "# $name"
	"$WORK/$name" "$WORK/$name.db"
}
run asan -fsanitize=address,undefined -fno-sanitize-recover=undefined >"$WORK/asan.log" 2>&1 &
ASAN=$!
run tsan -fsanitize=thread >"$WORK/tsan.log" 2>&1 &
TSAN=$!
STATUS=0
wait $ASAN || STATUS=1
wait $TSAN || STATUS=1
cat "$WORK/asan.log" "$WORK/tsan.log"
exit $STATUS
