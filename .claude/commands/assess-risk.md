---
description: Assess a CodeOnTheGo PR's risk and how many outside human reviewers it needs before merge
argument-hint: [PR-NUMBER] (defaults to the current branch's PR)
---
Assess the risk of CodeOnTheGo PR $ARGUMENTS (if empty, use the current branch's PR via `gh pr view --json number`). This is read-only: do not post, label, request reviewers, check out, or edit anything. Verdict goes to the terminal only. Run this before any bot reviews; their findings do not factor in.

## 1. Gather
- `gh pr view <N> --json number,title,author,body,headRefName,baseRefName,state`
- Full file list with per-file line counts (`gh pr view` truncates at 100 files, so use the API):
  `gh api --paginate repos/{owner}/{repo}/pulls/<N>/files --jq '.[] | [.filename,.status,.additions,.deletions] | @tsv'`
- `gh pr diff <N>` to read the actual changes (needed for the architecture and lowering judgments).
- Module list: the `include(...)` entries in `settings.gradle.kts` on the base branch, plus composite builds under `composite-builds/` and `plugin-api/plugin-builder`.

## 2. Classify each file (first match wins)
- **test**: `src/(test|androidTest|testFixtures|sharedTest)/`, names ending `Test|Tests|Spec.(kt|java)`, or under `testing/`
- **docs**: `*.md`, `docs/`, `LICENSE`, `NOTICE`, `*.txt` except `CMakeLists.txt`
- **strings**: `res/values*/(strings|plurals|arrays)*.xml`
- **generated/lock/binary**: `*.lock`, `*.api`, `/generated/`, `/build/`, `*.map`, images, fonts, `jar|aar|so|zip|apk|pb|bin|tsv`
- **vendored**: upstream/third-party sources, e.g. `*/upstream/*`, tree-sitter `grammar`/`src/parser.c`, minified or bundled JS (`*.min.js`, sqlite-js bundles). Say which files you put here and why.
- **code**: everything else (including layouts, manifests, `.pro`, `.yml`, `.toml`, `.sh`, `CMakeLists.txt`)

Metrics (code files only): code lines = additions + deletions; code files; modules touched = longest matching `include` path per file (files outside any module count by top-level dir; repo-root files count as `(root)`).

## 3. Size tier (thresholds from 600 merged PRs, 2026-03 → 2026-12)
- **Low**: code lines ≤ 200 AND code files ≤ 3 AND modules ≤ 2
- **High**: code lines > 1000 OR code files > 15 OR modules ≥ 5
- **Medium**: everything else
- If there are **zero code files** (only tests, docs, strings, generated, vendored): **Low**, regardless of size.

## 4. Floors (raise the tier to at least this level; never lower)
**At least Medium** if any changed path matches:
- `build.gradle*`, `gradle.properties`, `gradle/libs.versions.toml`, `composite-builds/build-logic/**` (but `app/build.gradle.kts` is High, below)
- `.github/**` (CI)
- `*.pro` (proguard / consumer-rules)
- `AndroidManifest.xml`
- Database code: Room, SQLite, migrations, DAOs

**High** if any of:
- Native/JNI: `*.c`, `*.cpp`, `*.h`, `CMakeLists.txt`, `src/main/cpp/**`
- Signing / keystore / secrets handling
- `settings.gradle.kts` changes or a new Gradle module
- Anything in the `plugin-api` module (public contract for third-party plugins)
- Architectural change, judged from the diff: new or changed module dependencies, new/changed public interfaces or base classes others extend, threading/lifecycle model changes, moving responsibilities between modules

**Trigger files** (fix-history and fan-in hotspots; all under the repo root):

High:
- `app/src/main/java/org/appdevforall/codeonthego/activities/editor/EditorHandlerActivity.kt`
- `app/src/main/java/org/appdevforall/codeonthego/activities/editor/BaseEditorActivity.kt`
- `app/build.gradle.kts`
- `app/src/main/java/org/appdevforall/codeonthego/app/IDEApplication.kt`
- `app/src/main/java/org/appdevforall/codeonthego/app/CredentialProtectedApplicationLoader.kt`
- `app/src/main/java/org/appdevforall/codeonthego/app/DeviceProtectedApplicationLoader.kt`
- `app/src/main/java/org/appdevforall/codeonthego/assets/AssetsInstallationHelper.kt`
- `idetooltips/src/main/java/org/appdevforall/codeonthego/idetooltips/ToolTipManager.kt`
- `app/src/main/java/org/appdevforall/codeonthego/localWebServer/WebServer.kt`
- `plugin-manager/src/main/kotlin/org/appdevforall/codeonthego/plugins/manager/core/PluginManager.kt`

At least Medium:
- `idetooltips/src/main/java/org/appdevforall/codeonthego/idetooltips/TooltipTag.kt`
- `app/src/main/java/org/appdevforall/codeonthego/ui/EditorBottomSheet.kt`
- `app/src/main/java/org/appdevforall/codeonthego/fragments/onboarding/PermissionsFragment.kt`
- `app/src/main/java/org/appdevforall/codeonthego/activities/editor/ProjectHandlerActivity.kt`
- `editor/src/main/java/org/appdevforall/codeonthego/editor/ui/IDEEditor.kt`
- `app/src/main/java/org/appdevforall/codeonthego/activities/MainActivity.kt`
- `app/src/main/java/org/appdevforall/codeonthego/services/builder/GradleBuildService.kt`
- `termux/termux-app/src/main/java/com/termux/app/TermuxService.java`
- `lsp/kotlin/src/main/java/org/appdevforall/codeonthego/lsp/kotlin/KotlinLanguageServer.kt`
- `lsp/java/src/main/java/org/appdevforall/codeonthego/lsp/java/JavaLanguageServer.kt`
- `app/src/main/java/org/appdevforall/codeonthego/roomData/recentproject/RecentProjectRoomDatabase.kt`
- `actions/src/main/java/org/appdevforall/codeonthego/actions/ActionData.java`
- `subprojects/projects/src/main/java/org/appdevforall/codeonthego/projects/IProjectManager.kt`
- `common/src/main/java/org/appdevforall/codeonthego/utils/Environment.java`
- `common/src/main/java/org/appdevforall/codeonthego/app/BaseApplication.kt`

If a trigger file no longer exists on the base branch, mention it in the summary so the list can be updated.

## 5. Lowering (size tier only, by one step, never below a floor)
Read the diff and lower the size tier one step if the code change is predominantly:
- mechanical (IDE rename/move, formatting, import cleanup) with no behavior change,
- a clean revert of a recent PR,
- deletion of code proven unused (grep for remaining references),
- new behavior shipped disabled behind a feature flag,
- a large risk-reducing change (e.g. mostly new tests plus small testability seams).
State the evidence for any lowering.

## 6. Verdict
Final tier = max(size tier after lowering, highest floor). Outside human reviewers required ("outside" = anyone other than the author):
- **Low**: 0 (author plus bots: CodeRabbit, Claude Code `/code-review`, open-code-review)
- **Medium**: 1
- **High**: 1 (never recommend more than one outside reviewer; High tells that reviewer to go deep, e.g. pull the branch and test on device)

Print:
1. One line: `PR #<N> "<title>" by <author>: <TIER>, <k> outside reviewer(s) required`
2. Metrics table: code lines, code files, modules (named), excluded files by class with counts.
3. Factors table, one row per factor that raised or lowered the tier, IDs `F01`, `F02`, … with columns: ID | Factor | Evidence (paths/numbers) | Effect.
4. Summary table with `S01`, … rows.
5. Closing line: "This is advisory. The human reviewer can override it and is accountable for the merge decision."
