# Brief: terminal-packages for org.appdevforall.codeonthego (ADFA-6386)

Repo: appdevforall/terminal-packages (GitHub, default branch `main`). Read `00-README.md` first. Deadline: published to prod by **Fri 2026-12-11** so dev-assets can build bootstraps against it.

## Goal

1. `main` builds and publishes packages for `/data/data/org.appdevforall.codeonthego` to `https://packages.appdevforall.org/apt/codeonthego-main` by default.
2. The old `apt/termux-main` is never overwritten. A human moves it to archive.appdevforall.org at cutover.

## Current state (verified 2026-12-09)

**PR #3** (`ADFA-6386-terminal-package-rebuild-for-renaming`, head `40b0ac6`): open, CONFLICTING with `main`, 7 commits, no checks. It adds:
- `common.sh:23` `COTG_PACKAGE_NAME=org.appdevforall.codeonthego`
- `common.sh:41` `COTG_REPO=.../apt/codeonthego-main`
- build-fix patches: foot checksum, dos2unix moved to SourceForge, moved URLs for apr-util/nano/giflib
- brotli requirement in `generate-bootstrap-archive.sh`
- `utils.sh` `err` -> `scribe_error`
- README
- `.gitlab-ci.yml` edits (dead)

**CI** is `.github/workflows/build-packages.yml` (ADFA-6666, PR #4):
- Manual `workflow_dispatch`.
- Runs `./build.sh -n -a "$ARCH"`, so it uses the `common.sh` defaults.
- Publishes via `publish-apt-repo.sh` to R2 `packages-appdevforall-org` (or `stage-packages-appdevforall-org`) at path `${COTG_REPO#*://*/}`.

**`publish-apt-repo.sh`** exits "No repository at $remote" when there is no `Release` file. `apt/codeonthego-main` returns 404 today; `apt/termux-main` has 330 aarch64 packages.

**`build.sh`:**
- Takes `-p` / `-r` (around `:297-303`).
- Seds the package name at `:149` and the repo at `:186`.
- The `.scribe-patched` marker (`:189`, `:347`) skips re-patching.

**Open review on #3** (Daniel-ADFA):
- IMPORTANT: an already-patched tree silently keeps the old name and repo, because of the `.scribe-patched` skip combined with a sed that matches only `com.termux`.
- MINOR: the `ct.sym` repack in `patches/scripts-generate-bootstraps-CoGo-changes.patch` can fail silently.
- MINORs about the GitLab job; they are moot once it is deleted.

## Tasks

1. Rebase #3 onto `main` and keep its `common.sh` default flip. Under the archive decision, the new id is the default.
2. Fix the `.scribe-patched` IMPORTANT finding:
   - Record the package name and repo in the marker, and refuse or re-patch from clean when they differ.
   - Add a post-build check that fails if any built `.deb` or the prefix contains `com.itsaky.androidide`.
3. Make the `ct.sym` repack fail loudly.
4. Delete `.gitlab-ci.yml` in its own commit (dead since GitHub Actions took over).
5. `publish-apt-repo.sh`: add an explicit `init` input for the first publish into an empty repo. Keep refusing by default.
6. Confirm the `sources.list` written into the bootstrap points at `codeonthego-main`, and fix the existing `termux-main//` double slash.
7. Update the README.

## For a human

- **Archive `apt/termux-main` (decided).** Copy it to archive.appdevforall.org, then remove it from `packages.appdevforall.org`. Accepted consequence: `apt update`/`apt install` inside every old-id install fails from then on, and the release notes must say so. Do this at the Mon cutover, not before.
- **Run `build-packages.yml`** with `init`, for `aarch64` and `arm`, full package list: staging first, then prod.
- **Device test:** a #2179 build plus a new bootstrap, then `apt update && apt install <pkg>` (never tested so far).

## Acceptance

- Built packages: 0 hits for `com.itsaky.androidide`; show the grep.
- `curl -sI https://packages.appdevforall.org/apt/codeonthego-main/dists/stable/Release` returns 200 after the publish.
- `termux-main` is unchanged until the human archives it; compare the `Release` file before and after your publishes.
- The PR's first line links ADFA-6386. Comment only there.
