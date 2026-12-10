# Brief: dev-assets for org.appdevforall.codeonthego (ADFA-6792)

Repo: appdevforall/dev-assets (private, default branch `main`, head `484123f` on 2026-12-09). Read `00-README.md` first.

Depends on `10-terminal-packages.md`: `apt/codeonthego-main` must be live before a new bootstrap is usable on a device. You can build sooner, because the pipeline builds from source into a local `file://` repo (`build-bootstrap.sh:1818`).

## Goal

New-id bootstraps (v7, v8; debug and release) and a new-id `core.cgt` plugin template, built and committed by **Sat 2026-12-12**, ready for the Mon 2026-12-14 cutover. The old ones are frozen for the archive.

## Current state (verified 2026-12-09)

**App id plumbing**

| What | Where |
|---|---|
| App id default | `scripts/app-package.sh:9` `COGO_APP_PACKAGE="${COGO_APP_PACKAGE:-${BOOTSTRAP_APP_PACKAGE:-com.itsaky.androidide}}"`; `:10` derives the prefix |
| Repo default | `scripts/pipelines/build-bootstrap.sh:24` (`termux-main`); passed as `-p`/`-r` at `:2383-2387` |
| Workflow | `.github/workflows/build-artifact-candidate.yml:251-265` sets neither value |
| Verify | `scripts/verify-bootstrap-candidate.sh:57-59` |
| `assets.yml` | `:57,86` `ref: main`; `:59,88` `repositoryUrl: .../apt/termux-main/` |
| Test | `scripts/tests/test-app-package.sh:9` |
| Docs | `README.md:341`, `docs/process/bootstrap.md:479`, `docs/process/jmod-zero-compress.md:93,96`, `docs/process/localmavenrepo-gradle-api.md:260` |

**Plugin template** in `templates/CodeOnTheGoPlugin/`:
- `build.gradle.kts.peb:3`: Gradle id.
- `src/main/kotlin/PACKAGE_NAME/CLASS_NAME.kt.peb`: 12 imports.
- `.../PLUGIN_SAMPLE/fragments/CLASS_NAMEFragment.kt.peb:11-12`: 2 imports.

**Deploy:**
- `deploy.yml` (from `main` only) downloads CoGo's `plugin-api-latest` jars to build `core.cgt`.
- It syncs to R2 `dev-assets`, then **deletes every key that is not in git** (around `:145-148`).
- The served old bootstraps have 1,420 files with the old id; debug v8 `bin/bash` has 13 hits.

**Unaffected:** android-sdk, platform-tools, the NDK scripts, `localMvnRepository.zip`, the Gradle zips.

**CoGo side:** `app/build.gradle.kts:1624-1715`. Bootstrap URLs are `debug/bootstrap-*.zip` and `release/v{7,8}/bootstrap.zip.br`, with no id in the path.

## Tasks

1. **Flip the defaults** to the new id and the `codeonthego-main` URL. Old bootstraps are never rebuilt again; their committed files stay as they are.
   - `app-package.sh:9`, `build-bootstrap.sh:24`, `assets.yml:59,88`;
   - the test, the verify script, the docs.
2. **Verify both ways.** `verify-bootstrap-candidate.sh` must find 0 occurrences of `com.itsaky.androidide`, including in `bin/bash` and `usr/etc/apt/sources.list`.
3. **Flip the plugin template** to `id("org.appdevforall.codeonthego.plugins.build")` and the 14 renamed imports.
4. **Pin the jars `deploy.yml` uses** to an explicit CoGo release tag instead of `plugin-api-latest`. The tag gets bumped in the same PR that is deployed after CoGo republishes. Otherwise the next deploy pairs the template with whatever jars happen to be latest.
5. **New paths (decided):**
   - Commit the new outputs at exactly these paths. CoGo `feature/ADFA-174-rename` `app/build.gradle.kts` already points at them:
     - `debug/codeonthego/bootstrap-arm64-v8a.zip`
     - `debug/codeonthego/bootstrap-armeabi-v7a.zip`
     - `release/codeonthego/v7/bootstrap.zip.br`
     - `release/codeonthego/v8/bootstrap.zip.br`
     - `debug/codeonthego/core.cgt`
     - `release/codeonthego/core.cgt.br` (both `core.cgt` files built from the flipped template)
   - The old files stay at their current paths, untouched. They are the archive for old-id builds of `main`.
   - Update `assets.yml` and `deploy.yml` so both sets are reassembled and uploaded. `deploy.yml` prunes keys that are not in git.
   - The old `core.cgt` must keep building against the **frozen old** plugin-api jars (the tag from task 4), not the renamed ones.
6. **Old artifacts.** Write a `docs/process/` note on where the frozen old artifacts went: archive location, dates, and the git SHA they came from.

## For a human

- **Before any deploy**, copy the old bootstraps and `core.cgt(.br)` to the archive.
- Run the self-hosted bootstrap builds; check that they fit the 480-minute step timeout.
- Commit the candidate parts.
- Trigger `deploy.yml` once the new paths are committed. With the side-by-side paths this is safe before the CoGo flip, so deploy early and device-test against the served files.

## Acceptance

- The new candidates: 0 old-id hits; show the grep.
- The template builds against jars from the renamed CoGo branch.
- `git diff --stat` shows no change to any existing served file.
- The PR's first line links ADFA-6792. Comment only there.
