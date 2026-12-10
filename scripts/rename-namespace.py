"""Rename com.itsaky.androidide -> org.appdevforall.codeonthego (ADFA-174, ADR 0017).

usage: uv run scripts/rename-namespace.py --phase {2,3,all} [--check]

Phase 2 moves source directories and renames packages, but keeps everything that
follows BuildConfig.PACKAGE_NAME (generated R/BuildConfig/databinding/eventbus
indexes/lexers, the gradle-plugin package, the bare application id). Phase 3 flips
those. Vendored/external identities (KEEP) and EXCLUDE paths never change.

Idempotent: re-running a phase is a no-op. --check exits 1 if any old reference
outside EXCLUDE/KEEP remains (run after --phase all). Operates on tracked files only,
from the repo root. Rules were derived from commits f6c3827706 and 1a0b5adc11.
"""

import argparse
import os
import re
import subprocess
import sys

O, N = "com.itsaky.androidide", "org.appdevforall.codeonthego"
OS, NS = "com/itsaky/androidide", "org/appdevforall/codeonthego"

EXCLUDE = (
	"composite-builds/",
	"testing/resources/sample-project/",
	"gradle-plugin/src/test/resources/",
	"build-info/src/",
	"docs/superpowers/",
	"docs/adr/0003-",
	"docs/adr/0008-",
	"docs/adr/0017-",
	"docs/adr/README.md",
	"docs/PLUGIN_API_CHANGELOG.md",  # history: older entries keep the names they shipped with
	"docs/process/adfa-174-handoff/",
	"E2E_TESTING_REPORT.md",
	"app/v8/debug/output-metadata.json",
	"scripts/rename-namespace.py",
)

# External or vendored identities: never renamed, in any phase.
KEEP = re.compile(
	r"com[./]itsaky[./]androidide[./](?:treesitter|buildinfo)\b"
	r"|com[./]itsaky[./]androidide[./](?:build|desugaring|diffutils|fuzzysearch|layoutlib|zipfs2)\b"
	r"|com\.itsaky\.androidide\.javac\.config\b"
	r"|com\.itsaky\.androidide\.plugins\.(?:conf|extension|tasks|util)\b"
	# composite-builds classes that share the package com.itsaky.androidide.plugins with plugin-api
	r"|com\.itsaky\.androidide\.plugins\.(?:AndroidIDEPlugin|AndroidIDEAssetsPlugin|ExternalAssetsPlugin"
	r"|LexerGeneratorPlugin|PropertiesParserPlugin|SigningConfigPlugin)\b"
	r"|com\.itsaky\.androidide\.gradle:"
)

# Kept by phase 2, flipped by phase 3: whatever follows BuildConfig.PACKAGE_NAME.
P3_ONLY = re.compile(
	r"com\.itsaky\.androidide(?:\.[a-z_][a-z0-9_]*)*?\.(?:R|BuildConfig)\b"
	r"|com\.itsaky\.androidide(?:\.[a-z_][a-z0-9_]*)*?\.databinding\b"
	r"|com\.itsaky\.androidide\.events\.\w*EventsIndex\b"
	r"|com\.itsaky\.androidide\.lexers\b"
	r"|com\.itsaky\.androidide\.gradle\b"
	r"|com\.itsaky\.androidide(?![.\w])"
	r"|com\.itsaky\.androidide\.(?![A-Za-z_])"
)

ANY = re.compile(r"com[./]itsaky[./]androidide")

# Edits inside EXCLUDE paths that are not plain substitution: (phase, path, old, new).
HAND_EDITS = [
	(
		2,
		"composite-builds/build-logic/plugins/src/main/java/com/itsaky/androidide/plugins/conf/AndroidModuleConf.kt",
		'"com.itsaky.androidide.testing.android.TestInstrumentationRunner"',
		'"org.appdevforall.codeonthego.testing.android.TestInstrumentationRunner"',
	),
	(
		3,
		"composite-builds/build-logic/common/src/main/java/com/itsaky/androidide/build/config/BuildConfig.kt",
		'const val PACKAGE_NAME = "com.itsaky.androidide"',
		'const val PACKAGE_NAME = "org.appdevforall.codeonthego"',
	),
	(
		3,
		"composite-builds/build-deps-common/constants/src/main/java/org/adfa/constants/constants.kt",
		'"/data/data/com.itsaky.androidide/files/home/$IDE_DATA_DIR_NAME"',
		'"/data/data/org.appdevforall.codeonthego/files/home/$IDE_DATA_DIR_NAME"',
	),
	(
		3,
		"composite-builds/build-deps-common/constants/src/main/java/org/adfa/constants/constants.kt",
		'"/data/data/com.itsaky.androidide/files/$LOCAL_MAVEN_CACHES_DEST',
		'"/data/data/org.appdevforall.codeonthego/files/$LOCAL_MAVEN_CACHES_DEST',
	),
	(
		3,
		"composite-builds/build-logic/plugins/src/main/java/com/itsaky/androidide/plugins/tasks/GenerateInitScriptTask.kt",
		"apply plugin: com.itsaky.androidide.gradle.AndroidIDEInitScriptPlugin",
		"apply plugin: org.appdevforall.codeonthego.gradle.AndroidIDEInitScriptPlugin",
	),
]


def sub_text(s, phase):
	def rep(m):
		t = m.group(0)
		whole = s[m.start() : m.end() + 120]
		if KEEP.match(whole):
			return t
		if phase == 2 and P3_ONLY.match(whole):
			# A bare package declaration of the root package still moves in phase 2.
			bare_pkg = s[max(0, m.start() - 8) : m.start()] == "package " and not re.match(r"[.\w]", s[m.end() :][:1])
			if not bare_pkg:
				return t
		return N if t == O else NS

	return ANY.sub(rep, s)


def moved(path):
	if path.startswith(EXCLUDE) or OS not in path:
		return path
	i = path.index(OS)
	if KEEP.match(path[i:]):
		return path
	return path[:i] + NS + path[i + len(OS) :]


def git(*a, inp=None):
	return subprocess.run(["git", *a], input=inp, capture_output=True, check=True, text=True).stdout


def tracked():
	return [p for p in git("ls-files", "-z").split("\0") if p]


def read(path):
	try:
		with open(path, encoding="utf-8", newline="") as f:
			return f.read()
	except (UnicodeDecodeError, IsADirectoryError, FileNotFoundError):
		return None


def run_phase(phase):
	files = tracked()
	edited = []
	for p in files:
		if p.startswith(EXCLUDE) or os.path.islink(p):
			continue
		s = read(p)
		if s is None or not ANY.search(s):
			continue
		t = sub_text(s, phase)
		if t != s:
			with open(p, "w", encoding="utf-8", newline="") as f:
				f.write(t)
			edited.append(p)
	for ph, p, old, new in HAND_EDITS:
		if ph != phase:
			continue
		s = read(p)
		if s is None:
			sys.exit(f"hand edit target missing: {p}")
		if new in s and old not in s:
			continue
		if s.count(old) != 1:
			sys.exit(f"hand edit expected exactly one match in {p}: {old}")
		with open(p, "w", encoding="utf-8", newline="") as f:
			f.write(s.replace(old, new))
		edited.append(p)
	moves = [(p, moved(p)) for p in files if moved(p) != p] if phase == 2 else []
	for src, dst in moves:
		if os.path.exists(dst):
			sys.exit(f"move target exists: {dst}")
		os.makedirs(os.path.dirname(dst), exist_ok=True)
		os.rename(src, dst)
	if moves:
		git("rm", "--cached", "-q", "--pathspec-from-file=-", "--pathspec-file-nul", inp="\0".join(s for s, _ in moves))
		git("add", "--pathspec-from-file=-", "--pathspec-file-nul", inp="\0".join(d for _, d in moves))
		for src, _ in moves:
			d = os.path.dirname(src)
			while d and os.path.isdir(d) and not os.listdir(d):
				os.rmdir(d)
				d = os.path.dirname(d)
	if edited:
		git("add", "--pathspec-from-file=-", "--pathspec-file-nul", inp="\0".join(moved(p) if phase == 2 else p for p in edited))
	print(f"phase {phase}: {len(edited)} files edited, {len(moves)} files moved")


def check():
	bad = []
	for p in tracked():
		if p.startswith(EXCLUDE):
			continue
		if ANY.search(p) and moved(p) != p:
			bad.append(f"{p}: path not moved")
		s = read(p)
		if s is None:
			continue
		for i, line in enumerate(s.splitlines(), 1):
			for m in ANY.finditer(line):
				if not KEEP.match(line[m.start() :]):
					bad.append(f"{p}:{i}: {line.strip()[:160]}")
					break
	print("\n".join(bad))
	print(f"{len(bad)} old references outside EXCLUDE/KEEP", file=sys.stderr)
	return 1 if bad else 0


def main():
	ap = argparse.ArgumentParser()
	ap.add_argument("--phase", choices=["2", "3", "all"])
	ap.add_argument("--check", action="store_true")
	a = ap.parse_args()
	if not os.path.exists(".androidide_root"):
		sys.exit("run from the repository root")
	if a.phase in ("2", "all"):
		run_phase(2)
	if a.phase in ("3", "all"):
		run_phase(3)
	if a.check:
		sys.exit(check())


if __name__ == "__main__":
	main()
