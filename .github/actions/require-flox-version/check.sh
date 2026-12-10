#!/usr/bin/env bash
# Each Flox manifest schema-version ships in the CLI release with the same number, so a
# manifest's schema-version is the oldest CLI that can activate it. Older CLIs fail with
# "invalid schema version" only once a later step runs flox activate.
set -euo pipefail

manifest=$1
required=$(sed -n 's/^schema-version = "\([0-9.]*\)"$/\1/p' "$manifest")
if [ -z "$required" ]; then
	echo "$manifest has no schema-version; any Flox 1.x can activate it."
	exit 0
fi

if ! command -v flox >/dev/null 2>&1; then
	echo "::error::flox is not on PATH; $manifest needs Flox $required or newer."
	exit 1
fi

installed=$(flox --version | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -n 1)
oldest=$(printf '%s\n%s\n' "$required" "$installed" | sort -V | head -n 1)
if [ "$oldest" != "$required" ]; then
	echo "::error::Flox $installed cannot activate $manifest (schema-version $required). Upgrade Flox on runner ${RUNNER_NAME:-unknown} to $required or newer."
	exit 1
fi

echo "Flox $installed can activate $manifest (schema-version $required)."
