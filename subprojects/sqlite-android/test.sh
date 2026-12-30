#!/usr/bin/env bash
# Host tests of our changes to SQLite: patches/sqlite/0001-parse-tree.patch (ADFA-7867) by
# src/test/c/parse_tree_test.c and 0002-parameter-columns.patch (ADFA-7872) by parameter_columns_test.c,
# with upstream/sqlite built with the options in CMakeLists.txt, under AddressSanitizer + UBSan and
# under ThreadSanitizer. Needs gcc.
# Usage: test.sh
set -euo pipefail
cd "$(dirname "$0")"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
# The options of the first target_compile_definitions, without its comments
mapfile -t OPTIONS < <(sed 's/#.*//; s/[[:space:]]*$//' src/main/cpp/CMakeLists.txt |
	sed -n '/^target_compile_definitions(sqlite3x PRIVATE$/,/)$/p' |
	sed '1d; s/)$//; s/^[[:space:]]*//; /^$/d; s/^/-D/')
for option in COGO_PARSE_TREE COGO_PARAMETER_COLUMNS; do
	[[ " ${OPTIONS[*]} " == *" -D$option "* ]] || { echo "CMakeLists.txt doesn't define $option" >&2; exit 1; }
done

# run NAME FLAGS...: one build of SQLite and run of each test; -O1 keeps the build short
run() {
	local name=$1 test
	shift
	gcc -O1 -g -w "${OPTIONS[@]}" -DPACKED= "$@" -c upstream/sqlite/sqlite3.c -o "$WORK/$name.o"
	for test in parse_tree parameter_columns; do
		gcc -O1 -g -w "$@" -Iupstream/sqlite "src/test/c/${test}_test.c" "$WORK/$name.o" -o "$WORK/$name-$test" -lpthread -ldl -lm
		echo "# $name $test"
		"$WORK/$name-$test" "$WORK/$name-$test.db"
	done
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
