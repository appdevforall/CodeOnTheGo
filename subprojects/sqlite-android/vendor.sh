#!/usr/bin/env bash
# Rebuilds upstream/ from requery's sqlite-android release REQUERY_VERSION and the SQLite
# amalgamation SQLITE_VERSION, plus any patches/, or checks that it matches.
# Usage: vendor.sh [--check] [REQUERY_TARBALL SQLITE_ZIP]   (without them, downloads both)
set -euo pipefail
REQUERY_VERSION=3.49.0
REQUERY_SHA256=b10b99f79098f813a71fa0640aa949c8f8a8ac401457f4ed9e31b6a9d62a1519
REQUERY_URL=https://github.com/requery/sqlite-android/archive/refs/tags/$REQUERY_VERSION.tar.gz
SQLITE_VERSION=3.54.1
# sqlite.org lists the zip's SHA3-256 as 92281c86e2957f9b9305890f9ac04204caa7b677cc868dc326d942689df28e30
SQLITE_SHA256=0a9c8e34352dad46006aa82836d5383bff9dc6bc9ce5a60553c05aa30e6ad1f9
SQLITE_URL=https://www.sqlite.org/2026/sqlite-amalgamation-3540100.zip
HERE=$(cd "$(dirname "$0")" && pwd)
for tool in curl sha256sum tar unzip patch cmp install; do
	command -v "$tool" >/dev/null || { echo "vendor.sh needs $tool, which isn't on the PATH" >&2; exit 1; }
done
CHECK=false
if [ "${1:-}" = --check ]; then CHECK=true; shift; fi
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
REQUERY_TARBALL=${1:-$WORK/sqlite-android-$REQUERY_VERSION.tar.gz}
SQLITE_ZIP=${2:-$WORK/sqlite-amalgamation-$SQLITE_VERSION.zip}
[ -f "$REQUERY_TARBALL" ] || curl -fsSL -o "$REQUERY_TARBALL" "$REQUERY_URL"
[ -f "$SQLITE_ZIP" ] || curl -fsSL -o "$SQLITE_ZIP" "$SQLITE_URL"
echo "$REQUERY_SHA256  $REQUERY_TARBALL" | sha256sum -c --quiet -
echo "$SQLITE_SHA256  $SQLITE_ZIP" | sha256sum -c --quiet -

# Each archive's one top-level directory is named after its tag or version: drop it
SRC=$WORK/src
mkdir -p "$SRC/requery" "$SRC/sqlite"
tar -xzf "$REQUERY_TARBALL" -C "$SRC/requery" --strip-components=1
unzip -q -j "$SQLITE_ZIP" '*/sqlite3.c' '*/sqlite3.h' '*/sqlite3ext.h' -d "$SRC/sqlite"
shopt -s nullglob  # patches/ holds our changes, applied to the requery tree, and may be empty or missing
PATCHES=
for p in "$HERE"/patches/*.patch; do
	patch -d "$SRC/requery" -p1 --quiet --no-backup-if-mismatch <"$p"
	PATCHES="$PATCHES ${p##*/}"
done

# What the build uses, and where it goes: upstream/ for the sources, the resources for the notices.
# The Java and JNI glue come from requery; its own SQLite download is replaced by SQLITE_VERSION.
LIB=sqlite-android/src/main
FILES="LICENSE $LIB/AndroidManifest.xml"
for f in $(cd "$SRC/requery" && find "$LIB/java" "$LIB/jni/sqlite" -type f \( -name '*.java' -o -name '*.cpp' -o -name '*.h' \) | LC_ALL=C sort); do
	FILES="$FILES $f"
done
CONSUMER_RULES=sqlite-android/proguard-rules.pro
RES=$HERE/src/main/resources
NOTICE=META-INF/LICENSE-requery-sqlite-android.txt
SQLITE_NOTICE=META-INF/LICENSE-sqlite.txt
# SQLite has no license file: its sources are in the public domain, as each one's heading says
{
	echo "SQLite $SQLITE_VERSION is in the public domain. From the heading of its source files:"
	echo
	sed -n '4,9p' "$SRC/sqlite/sqlite3.h" | sed 's/^\*\* \{0,1\}//'
} >"$SRC/sqlite/LICENSE"
if $CHECK; then
	for f in $FILES $CONSUMER_RULES; do
		cmp -s "$SRC/requery/$f" "$HERE/upstream/requery/$f" || { echo "upstream/requery/$f is not requery's sqlite-android $REQUERY_VERSION with any patches/ applied" >&2; exit 1; }
	done
	# A file left over from another release, which the build would still compile
	extra=$(cd "$HERE/upstream/requery" && find . -type f | sed 's|^\./||' | LC_ALL=C sort | while read -r f; do
		case " $FILES $CONSUMER_RULES " in *" $f "*) ;; *) echo "$f" ;; esac
	done)
	[ -z "$extra" ] || { echo "upstream/requery has files requery's $REQUERY_VERSION does not: $extra" >&2; exit 1; }
	extra=$(cd "$HERE/upstream/sqlite" && find . -type f | sed 's|^\./||' | LC_ALL=C sort | while read -r f; do
		case $f in sqlite3.c | sqlite3.h | sqlite3ext.h) ;; *) echo "$f" ;; esac
	done)
	[ -z "$extra" ] || { echo "upstream/sqlite has files the SQLite amalgamation does not: $extra" >&2; exit 1; }
	for f in sqlite3.c sqlite3.h sqlite3ext.h; do
		cmp -s "$SRC/sqlite/$f" "$HERE/upstream/sqlite/$f" || { echo "upstream/sqlite/$f is not SQLite $SQLITE_VERSION" >&2; exit 1; }
	done
	cmp -s "$SRC/requery/LICENSE" "$RES/$NOTICE" || { echo "src/main/resources/$NOTICE is not requery's LICENSE" >&2; exit 1; }
	cmp -s "$SRC/sqlite/LICENSE" "$RES/$SQLITE_NOTICE" || { echo "src/main/resources/$SQLITE_NOTICE is not SQLite $SQLITE_VERSION's notice" >&2; exit 1; }
	# The places that name the SQLite version by hand
	grep -qE "^description = \".*SQLite ${SQLITE_VERSION//./\\.}[ ,\"]" "$HERE/build.gradle.kts" || { echo "build.gradle.kts's description doesn't name SQLite $SQLITE_VERSION" >&2; exit 1; }
	grep -qF "assertEquals(\"$SQLITE_VERSION\", queryString(\"SELECT sqlite_version()\"))" "$HERE/src/androidTest/java/io/requery/android/sqlite/BuildTest.java" || { echo "BuildTest doesn't expect SQLite $SQLITE_VERSION" >&2; exit 1; }
	echo "upstream/ is requery's sqlite-android $REQUERY_VERSION with patches:${PATCHES:- none}, and SQLite $SQLITE_VERSION"
else
	rm -rf "$HERE/upstream"
	for f in $FILES $CONSUMER_RULES; do install -D -m 644 "$SRC/requery/$f" "$HERE/upstream/requery/$f"; done
	for f in sqlite3.c sqlite3.h sqlite3ext.h; do install -D -m 644 "$SRC/sqlite/$f" "$HERE/upstream/sqlite/$f"; done
	install -D -m 644 "$SRC/requery/LICENSE" "$RES/$NOTICE"
	install -D -m 644 "$SRC/sqlite/LICENSE" "$RES/$SQLITE_NOTICE"
	echo "upstream/ rebuilt from requery's sqlite-android $REQUERY_VERSION with patches:${PATCHES:- none}, and SQLite $SQLITE_VERSION"
fi
