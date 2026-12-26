#!/usr/bin/env bash
# Self-test for check-plugin-api-changelog.sh: builds a throwaway git repo per case and checks
# the gate's exit code. Usage: scripts/test-check-plugin-api-changelog.sh

set -u
set -o pipefail

gate=$(cd "$(dirname "$0")" && pwd)/check-plugin-api-changelog.sh
root=$(mktemp -d)
trap 'rm -rf "$root"' EXIT
failures=0

changelog() { # <top heading> <top entries> <released heading>
	printf '# Plugin API Changelog\n\n## Changelog\n\n%s\n%s\n\n%s\n- **added — old** _(ADFA-1)_\n  body\n\n## Caveats\n' "$1" "$2" "$3"
}

# A repo whose stage holds tag 26.01 (ADFA-1) and, after it, an unreleased ADFA-2 entry.
setup() {
	dir=$root/$1
	mkdir -p "$dir" && cd "$dir" || exit 2
	git init -q -b stage
	git config user.email t@example.com
	git config user.name t
	mkdir -p docs plugin-api/src/main plugin-api/api
	echo one >plugin-api/src/main/A.kt
	echo dump >plugin-api/api/plugin-api.api
	echo build >plugin-api/build.gradle.kts
	changelog '### 26.01 — 2026-01-01' '- **added — first** _(ADFA-0)_' '### 26.00 — 2025-12-25' >docs/PLUGIN_API_CHANGELOG.md
	git add -A && git commit -qm base && git tag 26.01
	changelog '### YY.WW — unreleased' '- **added — two** _(ADFA-2)_' '### 26.01 — 2026-01-01' >docs/PLUGIN_API_CHANGELOG.md
	git commit -qam two
	git checkout -qb change
}

expect() { # <name> <expected exit> [commit message]
	git add -A && git commit -qm "${3:-change}" --allow-empty
	out=$("$gate" stage HEAD 2>&1)
	got=$?
	if [ "$got" = "$2" ]; then
		echo "ok   $1"
	else
		echo "FAIL $1: expected exit $2, got $got"
		echo "$out" | sed 's/^/     /'
		failures=$((failures + 1))
	fi
}

add_entry() { # <key> [top heading]: adds an entry above ADFA-2 in the top bucket
	changelog "${2:-### YY.WW — unreleased}" "- **added — new** _($1)_
- **added — two** _(ADFA-2)_" '### 26.01 — 2026-01-01' >docs/PLUGIN_API_CHANGELOG.md
}

setup build-only
echo changed >plugin-api/build.gradle.kts
expect "a build file change needs no entry" 0

setup source-no-entry
echo two >plugin-api/src/main/A.kt
expect "a source change without an entry fails" 1

setup dump-no-entry
echo dump2 >plugin-api/api/plugin-api.api
expect "an ABI dump change without an entry fails" 1

setup source-entry
echo two >plugin-api/src/main/A.kt
add_entry ADFA-3
expect "a source change with an entry in the unreleased bucket passes" 0

setup entry-in-released
echo two >plugin-api/src/main/A.kt
sed -i.bak 's/  body/  body, corrected/' docs/PLUGIN_API_CHANGELOG.md && rm docs/PLUGIN_API_CHANGELOG.md.bak
expect "an edit only under a released bucket fails" 1

setup opt-out
echo '// comment' >>plugin-api/src/main/A.kt
expect "a trailer with a reason opts out" 0 "comment

Plugin-API-Changelog: none - comment only"

setup opt-out-no-reason
echo '// comment' >>plugin-api/src/main/A.kt
expect "a trailer without a reason does not opt out" 1 "comment

Plugin-API-Changelog: none"

setup stale
git tag 26.02 stage
echo two >plugin-api/src/main/A.kt
add_entry ADFA-3
expect "an unreleased bucket that a tag already ships fails" 1

setup stale-renamed
git tag 26.02 stage
echo two >plugin-api/src/main/A.kt
changelog '### YY.WW — unreleased' "- **added — new** _(ADFA-3)_

### 26.02 — 2026-01-08
- **added — two** _(ADFA-2)_" '### 26.01 — 2026-01-01' >docs/PLUGIN_API_CHANGELOG.md
expect "renaming the shipped bucket and adding the entry above it passes" 0

setup no-unreleased-top
echo two >plugin-api/src/main/A.kt
add_entry ADFA-3 '### 26.02 — 2026-01-08'
expect "an entry when the top bucket is not unreleased fails" 1

setup follow-up-of-shipped-key
echo two >plugin-api/src/main/A.kt
add_entry ADFA-1
expect "a new entry for a ticket that already shipped another entry passes" 0

setup opt-out-then-api-change
echo '// comment' >>plugin-api/src/main/A.kt
git commit -qam "comment

Plugin-API-Changelog: none - comment only"
echo two >plugin-api/src/main/A.kt
expect "a trailer on one commit does not cover another commit's API change" 1

if [ "$failures" -gt 0 ]; then
	echo "$failures case(s) failed"
	exit 1
fi
echo "All cases passed."
