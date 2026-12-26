#!/usr/bin/env bash
# Usage: check-plugin-api-changelog.sh [base-ref] [head-ref]   (defaults: origin/stage, HEAD)
#
# Fails (exit 1) when the change from the merge base of base-ref and head-ref to head-ref touches
# the plugin API (plugin-api/src/main/ or plugin-api/api/) and docs/PLUGIN_API_CHANGELOG.md does
# not say so (ADFA-7211):
#   - the changelog must add at least one line inside its top bucket, whose heading reads
#     "### YY.WW — unreleased ...";
#   - that bucket must not hold an entry a release tag already ships. When a release is tagged, the
#     next plugin API change renames the bucket to "### <tag> — <date>" and opens a new unreleased one.
# A change with nothing for plugin authors (a comment, a reformat) opts out with a commit trailer
# that gives a reason, on every commit that touches the plugin API:
#   Plugin-API-Changelog: none - <reason>
# Exit 2 on bad usage or when git cannot read the refs.
#
# Gaps: behaviour that plugins see but that lives outside plugin-api/ (plugin-manager, termux, app
# services) is not detected; and a change checked before a release tag and merged after it lands
# in the bucket the tag already shipped, which the next plugin API change then reports.

set -u
set -o pipefail

base_ref=${1:-origin/stage}
head_ref=${2:-HEAD}
changelog=docs/PLUGIN_API_CHANGELOG.md
fail() {
	echo "PLUGIN_API_CHANGELOG: $*" >&2
	exit 1
}

base=$(git merge-base "$base_ref" "$head_ref") || {
	echo "cannot find the merge base of $base_ref and $head_ref" >&2
	exit 2
}

api_files=$(git diff --name-only "$base" "$head_ref" -- plugin-api/src/main plugin-api/api) || exit 2
if [ -z "$api_files" ]; then
	echo "No plugin API change."
	exit 0
fi
echo "Plugin API files changed:"
echo "$api_files" | sed 's/^/  /'

# The opt-out holds only if every commit that touches the plugin API carries the trailer, so a
# trailer on a comment fix does not cover a later API change on the same branch.
optout=1
for c in $(git log --no-merges --format=%H "$base..$head_ref" -- plugin-api/src/main plugin-api/api); do
	git log -1 --format=%B "$c" | grep -qiE '^Plugin-API-Changelog:[[:space:]]*none[[:space:]]*-[[:space:]]*[^[:space:]]' || optout=0
done
if [ "$optout" = 1 ]; then
	echo "Opted out: every commit that touches the plugin API carries Plugin-API-Changelog: none - <reason>."
	exit 0
fi

file=$(git show "$head_ref:$changelog") || fail "$changelog is missing"

# The top bucket: from the first "### " heading to the line before the next one.
top_start=$(echo "$file" | grep -n -m1 '^### ' | cut -d: -f1)
[ -n "$top_start" ] || fail "$changelog has no '### ' bucket heading"
top_heading=$(echo "$file" | sed -n "${top_start}p")
echo "$top_heading" | grep -qE '^### YY\.WW — unreleased' ||
	fail "the top bucket must be '### YY.WW — unreleased ...' for this change's entry; it is: $top_heading"
top_end=$(echo "$file" | awk -v s="$top_start" 'NR > s && /^#+ / { print NR - 1; f = 1; exit } END { if (!f) print NR }')

# Line numbers (in head) of the lines this change adds to the changelog.
added=$(git diff -U0 "$base" "$head_ref" -- "$changelog" | awk '
	/^@@/ { split($3, a, ","); n = (a[2] == "" ? 1 : a[2]); s = substr(a[1], 2); for (i = 0; i < n; i++) print s + i }')
in_top=0
for line in $added; do
	if [ "$line" -gt "$top_start" ] && [ "$line" -le "$top_end" ]; then
		in_top=1
		break
	fi
done
[ "$in_top" = 1 ] || fail "this change touches the plugin API but adds no entry under '$top_heading'.
Add one there (see the Legend in $changelog), or, if plugin authors see no change, add the commit trailer
Plugin-API-Changelog: none - <reason>"

# Stale bucket: an entry line the newest release tag already holds shipped in that tag, so the
# bucket was never renamed.
tag=$(git tag --list | grep -E '^[0-9]{2}\.[0-9]{2}$' | sort -V | tail -1)
if [ -n "$tag" ] && tagged=$(git show "$tag:$changelog" 2>/dev/null); then
	shipped=$(echo "$file" | sed -n "$((top_start + 1)),${top_end}p" | grep -E '^- \*\*' | grep -xF -f <(echo "$tagged") | head -1)
	[ -z "$shipped" ] || fail "an entry under '$top_heading' already shipped in $tag ($(git log -1 --format=%cs "$tag")):
$shipped
Rename that bucket to '### $tag — <date>', move any entry $tag does not contain to a new
'### YY.WW — unreleased' bucket above it, and put this change's entry there (see 'Regenerating this doc')."
fi

echo "Changelog entry found under: $top_heading"
