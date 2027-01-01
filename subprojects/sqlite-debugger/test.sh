#!/usr/bin/env bash
# Host tests of the SQLite debugger's extension (ADFA-7135): src/test/c/sqlitedbg_test.c, with
# SQLite built from the amalgamation as requery builds it (SQLITE_THREADSAFE=2), under
# AddressSanitizer + UBSan and then ThreadSanitizer.
# Usage: test.sh [--update-fixture] [AMALGAMATION_TARBALL]   (without the tarball, downloads it)
#   --update-fixture  rewrites src/test/resources/.../events.bin and events.tsv, which the JVM test
#                     of EventDecoder reads; without it the committed pair is checked against the
#                     current record layout instead.
# Then, if a JDK is on PATH (javac, java, jni.h), the JNI layer is built as on a device (no SQLITE_CORE,
# against a requery-like libsqlite3x.so) and src/test/jni/JniQueryTest.java runs the real query path.
# That java must not load another SQLite (the flox JDK does); if it does, the script stops (ADFA-7783).
# Needs gcc, curl, tar and sha256sum.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)

# SQLite 3.49.1, the version of the vendored headers in ../sqlite-js/upstream/libs (the script
# checks they are the same). sqlite.org's own zip (sqlite-amalgamation-3490100.zip) is the usual
# source; this is the same amalgamation as bundled in the sqlean.py sdist, which PyPI serves where
# sqlite.org is not reachable. sqlean appends its own init code after SQLite's last line, which is
# cut off below. SHA256 is of the tarball, SQLITE3_C_SHA256 of the cut sqlite3.c.
VERSION=3.49.1
SHA256=210d89989226b988d7d6391f837387d3b81e8cd608c997e0bd37826e395970e7
URL=https://files.pythonhosted.org/packages/67/eb/ac95fab0bc4658124b4ec8fbc31fc494165ab4544606ae91b9a489907dad/sqlean_py-3.49.1.tar.gz
SQLITE3_C_SHA256=ff80c36ef1bb44eb357c7ff1d15be77540d41c28fb671088215a6cd12785c5d3
SQLITE_SOURCE_ID="2025-02-18 13:38:58 873d4e274b4988d260ba8354a9718324a1c26187a4ab4c1cc0227c03d0f10e70"

UPDATE=0
if [ "${1:-}" = "--update-fixture" ]; then UPDATE=1; shift; fi

WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
TARBALL=${1:-$WORK/sqlite-$VERSION.tar.gz}
[ -f "$TARBALL" ] || curl -fsSL -o "$TARBALL" "$URL"
echo "$SHA256  $TARBALL" | sha256sum -c --quiet -
mkdir "$WORK/src"
tar -xzf "$TARBALL" -C "$WORK/src" --strip-components=1
AMAL=$WORK/src/sqlite
sed -i '/^\/\*.* End of sqlite3\.c \*/q' "$AMAL/sqlite3.c"
echo "$SQLITE3_C_SHA256  $AMAL/sqlite3.c" | sha256sum -c --quiet -
grep -q "SQLITE_SOURCE_ID      \"$SQLITE_SOURCE_ID\"" "$AMAL/sqlite3.h" || { echo "unexpected SQLite source id"; exit 1; }

LIBS=$HERE/../sqlite-js/upstream/libs
for h in sqlite3.h sqlite3ext.h; do
	cmp -s "$AMAL/$h" "$LIBS/$h" || { echo "$h differs from $LIBS/$h"; exit 1; }
done

build () { "$@" >"$WORK/build.log" 2>&1 || { cat "$WORK/build.log"; exit 1; }; }
CPP=$HERE/src/main/cpp
DEFS=(-DSQLITE_CORE -DSQLITE_THREADSAFE=2 -DSQLITE_DQS=0 -DSQLITE_DEFAULT_MEMSTATUS=0)

run_with () {
	local name=$1 sanitize=$2
	echo "# $name"
	mkdir "$WORK/$name"
	build gcc -O1 -g -w -fsanitize="$sanitize" "${DEFS[@]}" -I"$AMAL" -c "$AMAL/sqlite3.c" -o "$WORK/$name/sqlite3.o"
	build gcc -O1 -g -Wall -Wextra -Werror -fsanitize="$sanitize" -fno-sanitize-recover=all "${DEFS[@]}" \
		-DSQLITEDBG_TEST -I"$AMAL" -I"$CPP" "$CPP/sqlitedbg.c" "$CPP/sqlitedbg_expert.c" "$HERE/src/test/c/sqlitedbg_test.c" "$WORK/$name/sqlite3.o" \
		-o "$WORK/$name/test" -lpthread -ldl -lm
	TSAN_OPTIONS=halt_on_error=1 "$WORK/$name/test" ${3:+"${@:3}"}
}

RES=$HERE/src/test/resources/org/appdevforall/sqlitedebugger/engine
if [ "$UPDATE" = 1 ]; then
	mkdir -p "$RES"
	run_with asan-ubsan address,undefined --write-fixture "$RES/events.bin" "$RES/events.tsv"
else
	run_with asan-ubsan address,undefined
	"$WORK/asan-ubsan/test" --check-fixture "$RES/events.bin" "$RES/events.tsv"
fi
run_with tsan thread

# The JNI query path on a host JVM. The Java stubs of NativeBridge and DebugEngineException under
# src/test/jni stand in for the Kotlin classes (no Kotlin compiler needed); the native names are
# checked against NativeBridge.kt below.
run_jni () {
	local jdk
	jdk=$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")
	[ -f "$jdk/include/jni.h" ] || { echo "# jni: skipped, no jni.h under $jdk"; return 0; }
	# libsqlite3x.so exports every SQLite symbol, as requery's does, so it must be the only SQLite in
	# the JVM's global symbol scope. A java whose launcher links another one (nixpkgs' OpenJDK, the
	# flox JDK: libjli.so -> GTK 3 -> tinysparql -> libsqlite3.so) binds libsqlite3x.so's own calls to
	# that copy, and the JVM crashes in sqlite3MutexAlloc (ADFA-7783). Without ldd, or when java is
	# a script rather than the launcher itself, there is no check.
	local java_bin other
	java_bin=$(readlink -f "$(command -v java)")
	other=$(ldd "$java_bin" 2>/dev/null | awk '!/not found/ {
		for (i = 1; i <= NF; i++) if ($i ~ /(^|\/)libsqlite3\.so(\.[0-9]+)*$/) lib = $i
	} END { if (lib) print lib }' || true)
	if [ -n "$other" ]; then
		echo "# jni: not run (the C tests above passed). $java_bin loads another SQLite at start, $other,"
		echo "# whose symbols would bind ahead of the test's libsqlite3x.so and crash the JVM (ADFA-7783)."
		echo "# Run test.sh outside flox with a JDK whose java does not link GTK, such as Ubuntu's"
		echo "# openjdk-17-jdk-headless: PATH=/usr/lib/jvm/java-17-openjdk-amd64/bin:\$PATH $0"
		exit 1
	fi
	echo "# jni"
	local jni=$HERE/src/test/jni out=$WORK/jni
	mkdir -p "$out/lib" "$out/classes"
	local kotlin_names java_names
	kotlin_names=$(sed -n 's/.*external fun \([A-Za-z]*\)(.*/\1/p' "$HERE/src/main/java/org/appdevforall/sqlitedebugger/engine/NativeBridge.kt" | sort | tr '\n' ' ')
	java_names=$(sed -n 's/.*static native .* \([A-Za-z]*\)(.*/\1/p' "$jni/org/appdevforall/sqlitedebugger/engine/NativeBridge.java" | sort | tr '\n' ' ')
	[ "$kotlin_names" = "$java_names" ] || { echo "NativeBridge.kt has ($kotlin_names) but the test stub has ($java_names)"; exit 1; }
	local jinc=(-I"$jdk/include" -I"$jdk/include/linux")
	# as requery builds it: everything exported, so dlsym finds sqlite3_auto_extension. FTS5 is on for the shadow
	# tables of a virtual table (dump), which SQLite builds nothing else with.
	build gcc -O1 -w -shared -fPIC -DSQLITE_ENABLE_FTS5 -DSQLITE_THREADSAFE=2 -DSQLITE_DQS=0 -DSQLITE_DEFAULT_MEMSTATUS=0 -I"$AMAL" \
		"$AMAL/sqlite3.c" -o "$out/lib/libsqlite3x.so" -lpthread -ldl -lm
	# SQLITEDBG_JNI_TEST: the test hook in bridge_query (a cancel just before the first step)
	build gcc -O1 -Wall -Wextra -Werror -shared -fPIC -fvisibility=hidden -DSQLITEDBG_TEST -DSQLITEDBG_JNI_TEST -I"$AMAL" -I"$CPP" "${jinc[@]}" \
		"$CPP/sqlitedbg.c" "$CPP/sqlitedbg_jni.c" "$CPP/sqlitedbg_expert.c" -Wl,--version-script="$CPP/sqlitedbg.map" \
		-o "$out/lib/libsqlitedbg.so" -lpthread -ldl
	build gcc -O1 -Wall -Wextra -Werror -shared -fPIC -I"$AMAL" "${jinc[@]}" "$jni/helper.c" \
		-L"$out/lib" -lsqlite3x -Wl,-rpath,"$out/lib" -o "$out/lib/libhosthelper.so"
	build javac -d "$out/classes" "$jni/org/appdevforall/sqlitedebugger/engine/NativeBridge.java" \
		"$jni/org/appdevforall/sqlitedebugger/engine/DebugEngineException.java" "$jni/Helper.java" "$jni/JniQueryTest.java" "$jni/ParseTreeTest.java"
	# JniQueryTest's temp directory (its databases, ~80 MB with the 6,000,000-row table) goes under $WORK, which the trap removes
	LD_LIBRARY_PATH="$out/lib" java -Djava.io.tmpdir="$WORK" -Djava.library.path="$out/lib" -cp "$out/classes" JniQueryTest
	# The parse tree (ADFA-7867) and the parameters' columns (ADFA-7872): this SQLite has neither, and the one apps get,
	# from ../sqlite-android, has both
	LD_LIBRARY_PATH="$out/lib" java -Djava.io.tmpdir="$WORK" -Djava.library.path="$out/lib" -cp "$out/classes" ParseTreeTest none
	mkdir "$out/tree"
	cp "$out/lib/libsqlitedbg.so" "$out/lib/libhosthelper.so" "$out/tree/"
	build gcc -O1 -w -shared -fPIC -DCOGO_PARSE_TREE -DCOGO_PARAMETER_COLUMNS -DSQLITE_MAX_EXPR_DEPTH=0 -DSQLITE_THREADSAFE=2 -DSQLITE_DQS=0 -DSQLITE_DEFAULT_MEMSTATUS=0 \
		-I"$HERE/../sqlite-android/upstream/sqlite" -I"$HERE/../sqlite-android/src/main/cpp" \
		"$HERE/../sqlite-android/upstream/sqlite/sqlite3.c" "$HERE/../sqlite-android/src/main/cpp/cogo_log.c" "$jni/log_config.c" \
		-o "$out/tree/libsqlite3x.so" -lpthread -ldl -lm
	SQLITE_LOG="$out/sqlite.log" LD_LIBRARY_PATH="$out/tree" java -Djava.io.tmpdir="$WORK" -Djava.library.path="$out/tree" -cp "$out/classes" ParseTreeTest
}

# The JavaScript conditions of breakpoints (sqlitedbg_js.c), with the QuickJS of ../sqlite-js and no SQLite.
run_js () {
	local jdk js=$HERE/src/test/js out=$WORK/js
	jdk=$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")
	[ -f "$jdk/include/jni.h" ] || return 0
	echo "# js"
	mkdir -p "$out"
	# as CMakeLists.txt does
	sed 's/^#define JS_INTERRUPT_COUNTER_INIT 10000$/#define JS_INTERRUPT_COUNTER_INIT 64/' "$LIBS/quickjs.c" >"$out/quickjs_ours.c"
	! cmp -s "$LIBS/quickjs.c" "$out/quickjs_ours.c" || { echo "quickjs.c has another JS_INTERRUPT_COUNTER_INIT"; exit 1; }
	build gcc -O1 -w -fPIC -I"$LIBS" -c "$out/quickjs_ours.c" -o "$out/quickjs.o"
	build gcc -O1 -Wall -Wextra -Werror -shared -fPIC -fvisibility=hidden -I"$LIBS" -I"$jdk/include" -I"$jdk/include/linux" \
		"$CPP/sqlitedbg_js.c" "$out/quickjs.o" -Wl,--version-script="$CPP/sqlitedbg.map" -o "$out/libsqlitedbgjs.so" -lpthread -lm
	build javac -d "$out" "$js"/org/appdevforall/sqlitedebugger/engine/*.java "$js/JavaScriptTest.java"
	java -Djava.library.path="$out" -cp "$out" JavaScriptTest
}

if command -v javac >/dev/null && command -v java >/dev/null; then
	run_jni
	run_js
else
	echo "# jni: skipped, no JDK (javac and java) on PATH"
fi
