# ADFA-174 cross-repo handoff (rev 2, 2026-12-09)

Rename Code On The Go from `com.itsaky.androidide` to `org.appdevforall.codeonthego`. Ticket: https://appdevforall.atlassian.net/browse/ADFA-174.

Window: **Wed 2026-12-09 to Mon 2026-12-14 20:00 PT**, every phase. The release build (26.51, Jira release date 2026-12-15) runs Tue 2026-12-15 around 05:00 PT from `main`.

Snapshot: CoGo `origin/stage` = `6a94d14068`, #2136 head `1b377a97c8`, #2179 head `d5c84d377d`.

## Phases

The ADFA-174 description numbers its steps from 0. Jira's renderer shows them as 1-6, which is why "Phase 1" seemed to be missing.

| Phase | What | State |
|---|---|---|
| 0 | Cross-repo unblock: terminal packages and bootstraps rebuilt for the new prefix. Grown to include dev-assets, addons and the other plugin repos. | Not done (`10`, `20`, `30`, `40`) |
| 1 | Supersede ADR 0008 with ADR 0017 | Done: commit `76bea7d8b7`, on the #2136 branch only (not on stage yet) |
| 2 | Mechanical rename of packages, directories, imports, plugin API, plugin Gradle id (#2136) | Must be rebuilt on current stage (`50`) |
| 3 | applicationId / namespace flip; data dir becomes `/data/data/org.appdevforall.codeonthego` (#2179) | Must be rebuilt on current stage (`50`) |
| 4 | External re-wiring: Firebase client and secrets, `assetlinks.json`, CI references | On Dec 14, before the release build. Store listings are not in this window. |
| 5 | User migration story | Decided: the ADFA-7274 dialog plus reinstall. No data migration. Release notes cover re-downloaded dependencies and the new debug keystore. |

ADR 0017 itself has 4 steps, without numbers: unblock, rename, flip, re-wiring plus migration.

## Decisions taken (Hal, 2026-12-09)

- **No min/max IDE version enforcement** in this window. Plugins still get a MAJOR bump and `min_ide_version` metadata, which costs nothing.
- **All phases ship together**: one CoGo release, with the addons catalog republished the same day.
- **The plugins' own ids are renamed** to drop `androidide` (`org.appdevforall.codeonthego.plugins.*`). #2136's `AI_CORE_PLUGIN_ID` change becomes correct once addons follows.
- **Old artifacts are frozen and archived** on a side website for a few months. New builds use only the new name. There is no long-lived dual support, so defaults flip to the new id.
- **dev-assets:** new-id assets go at new `codeonthego/` paths, and the old files stay as the archive.
- **CoGo:** rebuild on fresh stage, force-push into #2136, fold in #2179 and close it, merge with a one-time merge commit.
- **Old apt repo:** `apt/termux-main` moves to archive.appdevforall.org. Old installs lose `apt`; the release notes must say so.
- **addons:** an agent starts fresh from `main` on ADFA-7369; Jim's unpushed work is not used. ADFA-6791 is closed as a duplicate.
- **Archive site:** `https://archive.appdevforall.org` (R2 bucket, live). Two folders:
  - `/terminal-packages/` holds the old apt repo, with its tree kept as `apt/termux-main/...`.
  - `/addons/` holds the old `.cgp`s and `catalog.json`.
  - Old plugin-api jars are frozen as a CoGo GitHub release tag `plugin-api-androidide-final`.
  - Old dev-assets stay at their current paths.
- **CoGo catch-up:** done by Claude in Hal's session; `50` is the plan.
- **Dec 14 release:** stage merged into `main` the same day, plus the new Firebase client/secrets and `assetlinks.json`. No store listings.
- **Deferred:** PebbleCustomFunctions, PebbleSyntaxChecker, tools, OfflineDocumentationTools/documentation.db, PCFTemplateInstallerPlugin, ShareYourApps.
- **CI is GitHub Actions only.**

## Cutover order

1. **Freeze the old artifacts first**, before anything is overwritten:
   - the `apt/termux-main` repo;
   - the dev-assets old bootstraps and `core.cgt`;
   - the current addons `.cgp` files and `catalog.json`;
   - CoGo's current `plugin-api-latest` jars, copied to a frozen release tag.
2. **terminal-packages:** flip the defaults, build, and publish `apt/codeonthego-main` (staging, then prod).
3. **dev-assets:** build the new-id bootstraps and the new plugin template.
4. **CoGo stage catch-up** in a freeze window (`50`). Then republish `plugin-api-latest` from the renamed stage.
5. **addons and the other repos:** merge, rebuild `libs/`, republish the catalog the same day.
6. **dev-assets deploy, then the CoGo release.**

## Rules every agent follows

- Branch from the default branch, named `fix/ADFA-####-slug` after the brief's ticket. Open a PR; never merge it.
- Stage files by explicit path, never `git add -A`. Large binaries go into git only where the repo already commits them (dev-assets split parts).
- Write to Jira only on the brief's ticket.
- Back each claim with a command and its output, and list what you could not verify.
- No publishing to R2/production from a laptop. A human triggers the repo's GitHub Actions workflow.
