# Brief: addons for org.appdevforall.codeonthego (ADFA-7369)

Repo: appdevforall/addons (public, default branch `main`, head `fdb29bc8` on 2026-12-07). Read `00-README.md` first.

**Start fresh from `origin/main` (decided).** Jim Turner's ADFA-7369 work exists only on his machine and is not used. All addons work and the PR live on ADFA-7369, branch `fix/ADFA-7369-package-rename`. ADFA-6791 is closed as a duplicate.

## Goal

A branch that builds every plugin against the **renamed** CoGo API (#2136 + #2179), with **all plugin ids and own packages renamed** to `org.appdevforall.codeonthego.plugins.*`. It is ready to merge on Mon 2026-12-14, the day CoGo republishes `plugin-api-latest`; the catalog is republished the same day. The old `.cgp`s and `catalog.json` are frozen to `archive.appdevforall.org/addons/` first. Everything must be merged and published by Mon 2026-12-14 20:00 PT.

## Current references (origin/main, 2,912 lines in 793 files)

| Category | Count / where | Phase |
|---|---|---|
| Host API imports | 1,145 lines in 371 files. Biggest: AI-Core 316/128 files, OpenAI 80, Claude 72, Gemini 60, Vector-Search 55. | 2 |
| Imports from `common.jar`, `eventbus-events.jar`, `idetooltips.jar` | Client-Time-Tracker `SessionTracker.kt`; Code-Together EditObserver, FileSystemApplier, FileSystemObserver, ProjectSyncCoordinator; Layout-Editor `LayoutEditorFragment:33-34`, `ProjectFile:10`, `PaletteListAdapter:11`, `DesignEditor:32`, `DrawableFragment:23`, `FileUtil:12`. Consumed via `compileOnly(files("../../libs/..."))`. | 2 |
| Gradle plugin id `com.itsaky.androidide.plugins.build` | 34 `.kts` (32 plugins + cotg-ndk + PCF installer); `tools/addons/src/addons/discover.py:3` PREDICATE; tests `test_catalog.py:8`, `test_check.py:6`, `test_discover.py:7`, `test_metadata.py:6`, `test_publish.py:107,139`, `test_tarball.py:9`; comments in `scripts/update-libs.sh:86`, `scripts/check-toolchain.sh:30` | 2 |
| `Class.forName` of host classes | `AI-Core/.../BuiltInToolHandlers.kt:63,67,71,75,80`. They run inside `runCatching`, so failures are silent. | 2 |
| The plugins' own packages | 71 packages in 9 plugins (AI-Core, AI-Agent-{Claude,Gemini,Local,MCP,OpenAI}, AI-Code-Suggestions, Speech-to-Text, Vector-Search); 18 namespace/applicationId lines | 2 (renamed) |
| Plugin ids (data) | 9 manifest `plugin.id` + PLUGIN_ID constants: `ClaudePlugin.kt:34`, `GeminiPlugin.kt:34`, `LocalLlmPlugin.kt:34`, `McpPlugin.kt:76,91`, `OpenAiPlugin.kt:32`, `AiCorePlugin.kt:42,107`, `ToolSourceScreens.kt:27`, `SpeechToTextPlugin.kt:1348,1356`, `VectorSearchPlugin.kt:377`, `GeminiPreferences.kt:73-74`, `LocalLlmPreferences.kt:53-54`; ~20 in AI-Core tests | 2 (renamed) |
| Own fragment class names in strings | `ClaudeBackend.kt:206`, `GeminiBackend.kt:407`, `LocalLlmBackend.kt:357`, `OpenAiBackend.kt:485`, `ToolSourceScreens.kt:32` | 2 (renamed) |
| `/data/data/com.itsaky.androidide` | `cotg-ndk/.../cotgndkFragment.kt:271,279`; PCF template `ext/build.gradle.kts.peb:82`, `QueryDbFunction.kt.peb:20`, `PCFBuilder/gradle.properties:28`; `Share-Your-Apps/build.gradle.kts:16`, `server/app/build.gradle.kts:12`; `FetchUrlHandlerTest.kt:35`; plus docs | 3 |
| Caller check | `plugins/Share-Your-Apps/server/.../Shared.kt:74` `CALLER = "com.itsaky.androidide"`, checked at `LaunchActivity.kt:44` | 3 |
| ProGuard | 57 lines in 19 files. Inert: every plugin has `isMinifyEnabled = false`. Some rules name packages that don't exist. | rename, don't duplicate |
| Docs | 47 lines in 19 `.md`, 17 lines in 15 `.html` | 2/3 |

## Facts that shape the work

- **Published `.cgp`s do not load on a renamed IDE.** `random-xkcd.cgp`'s dex references `Lcom/itsaky/androidide/plugins/IPlugin;`. The live catalog has 37 addons, so every plugin must be rebuilt and republished.
- **`publish-addons.yml` gets its jars from CoGo's `plugin-api-latest` release**, not from `libs/`. Once CoGo republishes that release from a renamed stage, any publish from addons `main` fails until this branch merges. That is why the merge and the republish happen the same day.
- **`scripts/update-libs.sh` refreshes only `plugin-api.jar` and `gradle-plugin.jar`.** `common.jar` (93 classes, last updated 2026-07-07), `eventbus-events.jar` and `idetooltips.jar` print "NOT REFRESHED".
- The IDE does not enforce `min_ide_version` / `max_ide_version`, and that is out of scope for this window. Set the metadata anyway.
- **The AI-Core id mismatch:** #2136 already uses `org.appdevforall.codeonthego.plugins.aicore`. Renaming AI-Core's id here makes the two match. Until both land, LLM backends never register.
- **The old IDE only opens the addons website** (`url_discover_plugins`); it does not read the catalog in-app. Old-IDE users who download a new `.cgp` get a load failure. The site should point old-IDE users at the archive.

## Tasks

1. **Host imports and Gradle id:** rename all host-API imports, the 34 Gradle plugin ids, `discover.py`, its tests and the scripts.
2. **Own packages and ids:**
   - Rename the 71 own packages and the 9 plugin ids together, including the cross-plugin id constants (MCP->AI-Core, STT->AI-Core, AI-Core->MCP), the fragment class-name strings, AI-Core's layout XML, the `namespace`/`applicationId` lines, and the tests.
   - Leave the legacy-migration reads of old prefs names (`AiCorePlugin.kt:107,937`, `GeminiPreferences.kt:73-78`, `LocalLlmPreferences.kt:53-54`) as they are, or delete them. Under the new app id the old prefs are unreachable, so deleting is fine; say which you chose.
   - Plugin tooltip rows move from category `plugin_<oldId>` to `plugin_<newId>`. Check whether any plugin ships its own tooltip rows, and rename them.
3. Check the catalog tooling: `addonId` changes for 9 addons. Confirm `tools/addons` publish does not keep the old ids as orphans in `catalog.json`.
4. Fix the `BuiltInToolHandlers.kt:63-80` `Class.forName` strings. Make a lookup failure log at warn level, not vanish.
5. Rename the ProGuard rules in place instead of duplicating them, and delete rules for packages that don't exist.
6. **Phase 3 items:** fix the `/data/data` paths, deriving them from the app (`context.dataDir`, `$PREFIX`) where possible. Set the Share-Your-Apps `CALLER` to the new id only.
7. `scripts/update-libs.sh`: make it also build and copy `common.jar`, `eventbus-events.jar` and `idetooltips.jar` from the CoGo ref. Find the Gradle tasks in CoGo for the `common`, `eventbus-events` and `idetooltips` modules; don't guess them.
8. **Versions:** MAJOR-bump every plugin. Set `plugin.min_ide_version` to `26.51`: the Jira release dated 2026-12-15, the first to ship the rename.
9. **Docs:** update the Gradle id and the adb/`run-as` package names.

## How to build before CoGo merges

- Build jars from the CoGo #2136 / #2179 branch: `scripts/update-libs.sh --ref <branch>`, plus the three extra jars from task 7.
- Run `build-plugins.sh` and `addons check`. Report which plugins build. Share-Your-Apps needs a CI signing key, so its build is expected to fail locally.
- **Do not commit test jars.** `libs/` is committed only from the merged CoGo.
- TemplateManagerPlugin and template-examples need an AGP bump to stage's version to load the new gradle-plugin jar; see `40-other-repos.md`.

## Out of scope; a human does it

- Archiving the current `.cgp`s and `catalog.json` before anything is republished.
- Running `publish-addons.yml` (staging first, then prod).
- Running `update-libs.yml`.
- Device testing: install every plugin on a renamed build; test all templates and core templates; launch, run, and test the debugger (Jim's 2026-10-27 checklist on ADFA-174).

## Acceptance

- `git grep -I 'com\.itsaky\.androidide' HEAD` leaves only the legacy-prefs reads, if any remain. List them in the PR.
- Every plugin compiles against jars from the renamed CoGo branch; give the build log summary.
- `tools/addons` tests pass (`uv run pytest` or the repo's documented command).
- The PR's first line links ADFA-7369. Comment only there.
