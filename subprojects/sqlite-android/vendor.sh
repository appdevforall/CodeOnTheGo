#!/usr/bin/env bash
# Rebuilds upstream/ from requery's sqlite-android release REQUERY_VERSION, the SQLite amalgamation
# SQLITE_VERSION and Android's phone-number code at AOSP_COMMIT, plus any patches/, or checks that it
# matches.
# Usage: vendor.sh [--check] [REQUERY_TARBALL SQLITE_ZIP]   (without them, downloads both; the AOSP files are always downloaded)
set -euo pipefail
REQUERY_VERSION=3.49.0
REQUERY_SHA256=b10b99f79098f813a71fa0640aa949c8f8a8ac401457f4ed9e31b6a9d62a1519
REQUERY_URL=https://github.com/requery/sqlite-android/archive/refs/tags/$REQUERY_VERSION.tar.gz
SQLITE_VERSION=3.54.1
# sqlite.org lists the zip's SHA3-256 as 92281c86e2957f9b9305890f9ac04204caa7b677cc868dc326d942689df28e30
SQLITE_SHA256=0a9c8e34352dad46006aa82836d5383bff9dc6bc9ce5a60553c05aa30e6ad1f9
SQLITE_URL=https://www.sqlite.org/2026/sqlite-amalgamation-3540100.zip
# Android's phone-number comparison (ADFA-7457), from AOSP's external/sqlite: main on 2025-03-26, the
# same android/ files as Android 11 to 14. Fetched file by file, each checked against its SHA-256.
AOSP_COMMIT=38878b88206dbc25342587258cbe8723b3c19d50
AOSP_URL=https://android.googlesource.com/platform/external/sqlite/+/$AOSP_COMMIT/android
AOSP_FILES="NOTICE=38751245389e1e23f73e6f5384b5cbe7fa972cc4410c5adc9c04b082a0b9561a
OldPhoneNumberUtils.cpp=0822bf88d7c957b741cfe9ddac0540c019c910a59b398cc8db7311a9cbe6c7ed
PhoneNumberUtils.cpp=9b468e524fe2450f1d238ce57afc1473552a86e1e3ec572482291b6db79654b0
PhoneNumberUtils.h=83e6b3f1d2506485013ef5ec2895981c2aba34436728c939ce6798f62039e70f"
HERE=$(cd "$(dirname "$0")" && pwd)
for tool in curl tar unzip patch cmp install base64; do
	command -v "$tool" >/dev/null || { echo "vendor.sh needs $tool, which isn't on the PATH" >&2; exit 1; }
done
# GNU coreutils has sha256sum; macOS has shasum instead
if command -v sha256sum >/dev/null; then SHA256SUM=(sha256sum)
elif command -v shasum >/dev/null; then SHA256SUM=(shasum -a 256)
else echo "vendor.sh needs sha256sum or shasum, and neither is on the PATH" >&2; exit 1; fi
CHECK=false
if [ "${1:-}" = --check ]; then CHECK=true; shift; fi
[ $# -le 2 ] || { echo "Usage: vendor.sh [--check] [REQUERY_TARBALL SQLITE_ZIP]" >&2; exit 1; }
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
# Archives given on the command line are copied in first, so the bytes checked are the bytes extracted
REQUERY_TARBALL=$WORK/sqlite-android-$REQUERY_VERSION.tar.gz
SQLITE_ZIP=$WORK/sqlite-amalgamation-$SQLITE_VERSION.zip
if [ -n "${1:-}" ]; then cp -- "$1" "$REQUERY_TARBALL"; else curl -fsSL --retry 3 -o "$REQUERY_TARBALL" "$REQUERY_URL"; fi
if [ -n "${2:-}" ]; then cp -- "$2" "$SQLITE_ZIP"; else curl -fsSL --retry 3 -o "$SQLITE_ZIP" "$SQLITE_URL"; fi
for archive in "$REQUERY_SHA256 $REQUERY_TARBALL" "$SQLITE_SHA256 $SQLITE_ZIP"; do
	actual=$("${SHA256SUM[@]}" "${archive#* }" | cut -d' ' -f1)
	[ "$actual" = "${archive%% *}" ] || { echo "${archive#* } has SHA-256 $actual, not ${archive%% *}" >&2; exit 1; }
done

# Each archive's one top-level directory is named after its tag or version: drop it
SRC=$WORK/src
mkdir -p "$SRC/requery" "$SRC/sqlite" "$SRC/aosp"
# Gitiles serves a file's raw bytes only as base64, with ?format=TEXT
for entry in $AOSP_FILES; do
	f=${entry%%=*}
	curl -fsSL --retry 3 "$AOSP_URL/$f?format=TEXT" | base64 -d >"$SRC/aosp/$f"
	actual=$("${SHA256SUM[@]}" "$SRC/aosp/$f" | cut -d' ' -f1)
	[ "$actual" = "${entry#*=}" ] || { echo "AOSP's android/$f has SHA-256 $actual, not ${entry#*=}" >&2; exit 1; }
done
tar -xzf "$REQUERY_TARBALL" -C "$SRC/requery" --strip-components=1
unzip -q -j "$SQLITE_ZIP" '*/sqlite3.c' '*/sqlite3.h' '*/sqlite3ext.h' -d "$SRC/sqlite"
shopt -s nullglob  # patches/ holds our changes, applied to the requery tree, and may be empty or missing
PATCHES=
for p in "$HERE"/patches/*.patch; do
	patch -d "$SRC/requery" -p1 --quiet --no-backup-if-mismatch <"$p"
	PATCHES="$PATCHES ${p##*/}"
done
for p in "$HERE"/patches/sqlite/*.patch; do  # and to SQLite's own files (ADFA-7867)
	patch -d "$SRC/sqlite" -p1 --quiet --no-backup-if-mismatch <"$p"
	PATCHES="$PATCHES sqlite/${p##*/}"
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
AOSP_NOTICE=META-INF/NOTICE-aosp-external-sqlite.txt
AOSP_SOURCES="OldPhoneNumberUtils.cpp PhoneNumberUtils.cpp PhoneNumberUtils.h"
# SQLite has no license file: its sources are in the public domain, as each one's heading says
{
	echo "SQLite $SQLITE_VERSION is in the public domain. From the heading of its source files:"
	echo
	sed -n '4,9p' "$SRC/sqlite/sqlite3.h" | sed 's/^\*\* \{0,1\}//'
} >"$SRC/sqlite/LICENSE"
if $CHECK; then
	# cmp follows a symlink and find -type f skips one, so a link would pass unseen; vendor.sh writes none
	for d in "$HERE/upstream/requery" "$HERE/upstream/sqlite" "$HERE/upstream/aosp" "$RES"; do
		[ -d "$d" ] || { echo "${d#"$HERE"/} is missing: run vendor.sh without --check" >&2; exit 1; }
	done
	links=$(find "$HERE/upstream" "$RES" -type l)
	[ -z "$links" ] || { echo "vendor.sh writes regular files, not symlinks: $links" >&2; exit 1; }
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
		cmp -s "$SRC/sqlite/$f" "$HERE/upstream/sqlite/$f" || { echo "upstream/sqlite/$f is not SQLite $SQLITE_VERSION with any patches/sqlite/ applied" >&2; exit 1; }
	done
	extra=$(cd "$HERE/upstream/aosp" && find . -type f | sed 's|^\./||' | LC_ALL=C sort | while read -r f; do
		case " $AOSP_SOURCES " in *" $f "*) ;; *) echo "$f" ;; esac
	done)
	[ -z "$extra" ] || { echo "upstream/aosp has files vendor.sh doesn't take from AOSP: $extra" >&2; exit 1; }
	for f in $AOSP_SOURCES; do
		cmp -s "$SRC/aosp/$f" "$HERE/upstream/aosp/$f" || { echo "upstream/aosp/$f is not AOSP's at $AOSP_COMMIT" >&2; exit 1; }
	done
	cmp -s "$SRC/aosp/NOTICE" "$RES/$AOSP_NOTICE" || { echo "src/main/resources/$AOSP_NOTICE is not AOSP external/sqlite's android/NOTICE" >&2; exit 1; }
	cmp -s "$SRC/requery/LICENSE" "$RES/$NOTICE" || { echo "src/main/resources/$NOTICE is not requery's LICENSE" >&2; exit 1; }
	cmp -s "$SRC/sqlite/LICENSE" "$RES/$SQLITE_NOTICE" || { echo "src/main/resources/$SQLITE_NOTICE is not SQLite $SQLITE_VERSION's notice" >&2; exit 1; }
	# The places that name the SQLite version by hand
	grep -qE "^description = \".*SQLite ${SQLITE_VERSION//./\\.}[ ,\"]" "$HERE/build.gradle.kts" || { echo "build.gradle.kts's description doesn't name SQLite $SQLITE_VERSION" >&2; exit 1; }
	grep -qF "assertEquals(\"$SQLITE_VERSION\", queryString(\"SELECT sqlite_version()\"))" "$HERE/src/androidTest/java/io/requery/android/sqlite/BuildTest.java" || { echo "BuildTest doesn't expect SQLite $SQLITE_VERSION" >&2; exit 1; }
	echo "upstream/ is requery's sqlite-android $REQUERY_VERSION with patches:${PATCHES:- none}, SQLite $SQLITE_VERSION, and AOSP's phone-number code at ${AOSP_COMMIT:0:12}"
else
	rm -rf "$HERE/upstream"
	for f in $FILES $CONSUMER_RULES; do install -D -m 644 "$SRC/requery/$f" "$HERE/upstream/requery/$f"; done
	for f in sqlite3.c sqlite3.h sqlite3ext.h; do install -D -m 644 "$SRC/sqlite/$f" "$HERE/upstream/sqlite/$f"; done
	for f in $AOSP_SOURCES; do install -D -m 644 "$SRC/aosp/$f" "$HERE/upstream/aosp/$f"; done
	install -D -m 644 "$SRC/aosp/NOTICE" "$RES/$AOSP_NOTICE"
	install -D -m 644 "$SRC/requery/LICENSE" "$RES/$NOTICE"
	install -D -m 644 "$SRC/sqlite/LICENSE" "$RES/$SQLITE_NOTICE"
	echo "upstream/ rebuilt from requery's sqlite-android $REQUERY_VERSION with patches:${PATCHES:- none}, SQLite $SQLITE_VERSION, and AOSP's phone-number code at ${AOSP_COMMIT:0:12}"
fi
