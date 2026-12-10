# Plan: catch CoGo `stage` up to the new package name (ADFA-174, rev 2)

Snapshot 2026-12-09: `origin/stage` = `6a94d14068`. The repo allows **squash merges only**. **30 open PRs** target stage.

| | #2136 Phase 2 | #2179 Phase 3 |
|---|---|---|
| Head | `1b377a97c8` | `d5c84d377d` (lacks `1b377a97c`) |
| Merge-base | `98e577ddf3` (2026-10-13) | same |
| Behind / ahead | 125 / 12 | 125 / 17 |
| Conflicts | 412 paths | 414 paths |
| Review | CHANGES_REQUESTED, 6 open | CHANGES_REQUESTED, 7 open |

## Recommendation: regenerate on a frozen stage tip

A merge of stage into the old branches gives 412 conflicts. A clean resolution still leaves 78 stage files at old paths and about 1,150 old-reference lines, including two runtime crashes:
- `content_editor.xml` `layout_behavior`;
- `SourceClassTrie.kt:38` `Class.forName`.

So the rename has to be re-run regardless. The safest route makes that re-run the whole method.

### Step 1. Commit the rename as a script (Wed-Thu)

- Write `scripts/rename-namespace.py`, run with `uv run`. Encode the rules from commit messages `f6c3827706` (Phase 2) and `1a0b5adc11` (Phase 3).
- Exclusions:
  - composite-builds;
  - vendored forks;
  - android-tree-sitter (`com.itsaky.androidide.treesitter`, including the 21 files #2136 wrongly moved, F06), and the new `:subprojects:tree-sitter-javascript`;
  - `testing/resources/sample-project`;
  - gradle-plugin test fixtures.
- Phase 3 additions:
  - the `R`/`BuildConfig`/databinding imports;
  - `TermuxConstants`;
  - the data-dir constants;
  - the `/data/data` literals;
  - XML class references (`layout_behavior`, manifests) and `Class.forName` strings.
- The script is idempotent. A post-run check fails on any `com.itsaky.androidide` outside an allow-list file, which is reviewable and committed.
- Why a script: it makes the result reproducible on any stage tip, it lets the 30 open PRs rebase (step 6), and it makes review a review of rules, not of 2,600 files. Rejected alternative: resolving the 412 conflicts by hand, which is days of work and is redone for every commit that lands meanwhile.

### Step 2. Rehearse on today's stage (Thu-Fri)

Build on a local branch from `origin/stage`. It is force-pushed into #2136's branch `ADFA-174-change-to-org-appdevforall-codeonthego` (decided; Hal is an org admin), which keeps the PR number and review history. #2179's content is folded in, and #2179 is closed with a link. Tell Jim before the force-push, and back up the old head as tag `adfa-174-old-2136` (`1b377a97c8`); do the same for #2179 (`d5c84d377d`). Commits, kept separate for review:

| # | Commit |
|---|---|
| 1 | ADR 0017 (cherry-pick `76bea7d8b7`), the changelog entry (`1b377a97c`), the script |
| 2 | Script, Phase 2 mode (mechanical only) |
| 3 | `spotlessApply` |
| 4 | Script, Phase 3 mode |
| 5 | Hand fixes (table below) |
| 6 | Regenerated `plugin-api.api`, docs |

Verify:
- `:app:assembleV8Debug`, all flavored unit tests, the instrumentation workflow.
- On the `Pixel9_AOSP` emulator (`emulator-5554`): install alongside an old-id build, first-run bootstrap from the new dev-assets, `apt install`, create/build/run a template project, debugger, sqlite-debugger, a renamed plugin from the staging catalog.
- Grep the APK for the old id.

### Step 3. Freeze stage (Mon 2026-12-14 morning)

- Announce the freeze, and lock `stage` with a temporary GitHub branch ruleset, so nothing merges between regenerate and merge.
- Tag the last pre-rename commit as `pre-rename-2026-12-14`. This is the rollback point and the base for the old-PR recipe.

### Step 4. Regenerate on the frozen tip and merge

- Rebuild on the frozen tip and force-push to #2136's branch: commits 1 and 5 by cherry-pick, and re-run the script for commits 2-4.
- CI green, plus a quick device smoke test.
- **Merge without squashing** (decided). Enable "Allow merge commits" in the repo settings, merge #2136 with a merge commit, then disable it again.
  - Why: a squash welds the 2,600 renames to the hand fixes. Kept separate, git rename detection, `git log --follow` and `git blame` stay clean.
  - Add the mechanical commits' SHAs to `.git-blame-ignore-revs`.
  - Rejected alternative: squash, which works but leaves one unreviewable commit forever.
- #2179 is already closed (step 2). Answer each open review thread on #2136 with its row from the table below.

### Step 5. Unfreeze and release (Mon 2026-12-14, all done by 20:00 PT; the 26.51 build runs Tue ~05:00 PT)

1. Republish `plugin-api-latest` from the new stage, after freezing a copy of the old jars to a tag.
2. Merge the addons PR and the TemplateManagerPlugin / template-examples PRs, then publish the catalog. Merge the dev-assets jar-tag bump and deploy.
3. **Before the release build:**
   - Register `org.appdevforall.codeonthego` in Firebase and update the GitHub secrets `GOOGLE_SERVICES_JSON` / `FIREBASE_APP_ID`.
   - Deploy the well-known-worker `assetlinks.json` with the new id and fingerprint (F11).
4. Merge stage into `main` and cut the release.
5. Archive the old artifacts: `apt/termux-main`, the old `.cgp`s and catalog.
6. Release notes must cover:
   - this is a new app: reinstall;
   - dependencies re-download;
   - apps built by the old IDE must be uninstalled first (new debug keystore);
   - old installs lose `apt`;
   - all plugins must be reinstalled from the new catalog.
7. Store listings: not part of this release.

### Step 6. Rebase recipe for the 30 open PRs (publish it in the freeze announcement)

```bash
git merge pre-rename-2026-12-14        # catch up to just before the rename, resolve normally
uv run scripts/rename-namespace.py --phase all   # rename the branch's own code the same way
git commit -am "rename: apply ADFA-174 script"
git merge origin/stage                 # both sides renamed identically; conflicts are only real edits
```

Rehearse the recipe on 2-3 real open PRs in step 2 before promising it works.

## Hand fixes in commit 5 (carried-over review findings + stage drift)

| ID | Fix |
|---|---|
| F01 | Plugin contract break is accepted. Old plugins are archived; the catalog is republished the same day. Say so in the PR body. |
| F02 | `AI_CORE_PLUGIN_ID` new id stays; addons renames to match. |
| F03/F04 | Provider authorities and Shizuku names are consistent, because Phase 2 and 3 land together. |
| F05 | `assets/core.cgt` stays deleted (stage). |
| F06 | Treesitter files excluded by the script. |
| F07 | Bootstrap and `core.cgt` URLs (`app/build.gradle.kts:1624-1715`) per the dev-assets path answer. `constants.kt:42` derives from `BuildConfig.PACKAGE_NAME` (F13). |
| F08 | `SYNC_META_VERSION` to "4" (stage is already "3"). |
| F09 | New debug keystore: not migrated (decided: dialog + reinstall). Release notes say: uninstall apps built by the old IDE before reinstalling them from the new one. Dependencies re-download on the first build. |
| F10 | Share-Your-Apps `CALLER` fixed in addons. |
| F11 | `signing-fingerprint.yml` / assetlinks for the new id. |
| F12 | Docs: adb/run-as/pm commands. |
| F21 | sqlite-debugger `EndpointBroadcast.kt:18-19` `ACTION`/`COGO_PACKAGE`, its manifest `<package>`, 6 test asserts, README, and the app manifest receiver. |
| F24 | ADFA-7274 dialog: once the flip is in, it hides itself (`APPLICATION_ID == "org.appdevforall.codeonthego"`); confirm. |
| F26 | `GlitchTipDiagnosticsContextTest`, `WebServerTest` literals. |
| F28 | `app/v8/debug/output-metadata.json` (committed build artifact): delete it, or regenerate it. |
| F29 | Firebase client and `GOOGLE_SERVICES_JSON` / `FIREBASE_APP_ID` secrets for the new id (Hal). |

## Rehearsal status (2026-12-09, branch `feature/ADFA-174-rename`, base stage `6a94d14068`)

Commits, in the order they are replayed on Monday. Cherry-pick the hand commits; re-run the script for the mechanical ones.

| Commit | Kind |
|---|---|
| Add `scripts/rename-namespace.py` | cherry-pick |
| Phase 2: `--phase 2` (2,814 moves, 2,966 files) | re-run |
| Phase 3: `--phase 3` (541 files); `--check` reports 0 | re-run |
| ARCHITECTURE.md / CLAUDE.md prose | cherry-pick |
| ADR 0017 (`76bea7d8b7`), index conflict resolved | cherry-pick |
| PLUGIN_API_CHANGELOG 26.51 entry; changelog excluded from the script | cherry-pick |
| `SYNC_META_VERSION` 3 -> 4 + test (fails without the fix) | cherry-pick |
| `:plugin-api:apiDump` | re-run |
| ktlint fixes, 49 files (reuses `b9e6916dce`) | cherry-pick, then fix any new violations |
| `spotlessApply` | re-run |
| dev-assets `codeonthego/` URLs in `app/build.gradle.kts` | cherry-pick |
| `LexerGeneratorPlugin` clears stale generated lexers (duplicate classes found in the APK) | cherry-pick |

Verified:
- `:app:assembleV8Debug` passes. The local build used a git-ignored `google-services.json` with the package name swapped; CI needs the real Firebase client.
- `spotlessCheck` and `:plugin-api:apiCheck` pass.
- Unit tests: every `testV8DebugUnitTest` plus the flavorless modules. The only failure, `BuildOutputLocationTest`, also fails on stage `6a94d14068` (pre-existing).
- Emulator `Pixel9_AOSP`: installs beside `com.itsaky.androidide` (no provider conflict), and SplashActivity -> OnboardingActivity launches with no crash.
- APK dex: old references only for allow-listed packages (treesitter, zipfs2, layoutlib, fuzzysearch, diffutils, desugaring, buildinfo, javac.config).

Not yet verified (blocked on new-id dev-assets and `apt/codeonthego-main`):
- first-run bootstrap and `apt install`;
- template build and run, debugger, sqlite-debugger;
- installing a renamed plugin.

Gotcha: a test run regenerates `testing/resources/test-project/app/src/main/res/layout/*.xml` with tabs. Restore them (`git checkout -- testing/resources/test-project/app/src/main/res/layout/`) before committing.
