# Brief: other org repos for org.appdevforall.codeonthego

Read `00-README.md` first. **In scope for this window: TemplateManagerPlugin and template-examples only** (ticket ADFA-7369; start fresh from `origin/main`, because Jim's local work is not used). Every other row is deferred (Hal, 2026-12-09): it does not block the 2026-12-14 release and needs no change now.

Every count below comes from the default branch on 2026-12-09. No repo has a rename branch or PR yet.

| Repo | Hits | What | Phase 2 | Phase 3 | Notes |
|---|---|---|---|---|---|
| TemplateManagerPlugin | 18 | 16 host imports, Gradle id, `README:79` | yes | no | Needs AGP bumped to CoGo stage's version, or the new gradle-plugin jar fails (Jim, 2026-11-30) |
| template-examples | 17 | `templatize-project/`: 15 imports, Gradle id, `README:127` | yes | no | Same AGP bump |
| PCFTemplateInstallerPlugin | 12 | 8 imports, Gradle id, 3 `/data/data` | yes | yes | Older copy of addons' PCF installer. Ask whether it is retired in favour of addons before fixing it. |
| ShareYourApps (private) | 29 | 11 imports, Gradle id, 12 `/data/data`, `CALLER = "com.itsaky.androidide"`, ProGuard | yes | yes | Older copy of addons' Share-Your-Apps. Same question. |
| PebbleCustomFunctions | 3 | `/data/data` in template (bash, documentation.db, aapt2) | no | yes | |
| PebbleSyntaxChecker | 1 | `DryRun.sh:11` aapt2 path | no | yes | |
| tools | 1 | `installatron.sh:6` `COGO="com.itsaky.androidide"` | no | yes | |
| OfflineDocumentationTools | 1 | `CLAUDE.md:22` link to CoGo's `com/itsaky/androidide/localWebServer/WebServer.kt` | link breaks | no | Fix the link after #2136 merges |
| bookshelf-plugin (archived), layouteditor (archived) | 6 / 2 | imports, Gradle id | no | no | Leave archived repos alone |
| KnowledgeToGo, TemplateManager, kotlin-android, Curriculum, FunandGames-*, templatize-project, agentic-skills, .github, platform-tools, termux-app, engineering-plumbing | 0 | - | no | no | No action |

## documentation.db content (built by OfflineDocumentationTools; a copy is in dev-assets)

Scanned from the local copy dated 2026-07-30; the production copy was not checked.

| Page | Hit | Phase |
|---|---|---|
| `i/build-keystore.html` | `/data/data/com.itsaky.androidide/files/home/.androidide/keystore` | 3 |
| `i/zoom_index.js` | search token for that path | 3 |
| `d/PluginDevelopmentGuide.pdf` | `com.itsaky.androidide.plugins.base.PluginFragmentHelper` (most PDF streams undecoded, so there may be more) | 2 |

Tooltip tables: 0 hits.

Plugin tooltips use category `plugin_<pluginId>` (CoGo `PluginDocumentationManager.kt:24`). Plugin ids are being renamed, so those rows must move too.

## Tasks

1. **TemplateManagerPlugin and template-examples:**
   - Rename the imports and the Gradle id, bump AGP, and build against jars from the CoGo rename branch.
   - Open one PR per repo on ADFA-7369.
2. *(Deferred.)* **Phase 3 path fixes** in PebbleCustomFunctions, PebbleSyntaxChecker and tools:
   - Prefer deriving the path from the running app (`$PREFIX`/`$HOME` in shell; `context.dataDir` in code) over hard-coding the new id. That way the next rename costs nothing.
   - Have the PRs ready to merge on Mon 2026-12-14.
3. *(Deferred.)* **documentation.db:**
   - Fix the content at its source: the HTML/PDF inputs in OfflineDocumentationTools' pipeline, not the DB file.
   - The keystore page should describe the path as `~/.androidide/keystore` (home-relative), not as an absolute path.
4. *(Deferred.)* **PCFTemplateInstallerPlugin and ShareYourApps:** report back whether each is superseded by its addons copy. Do not change them until Hal answers.

## Acceptance

- One PR per repo, with the Jira link on the first line once a ticket exists.
- A grep before and after, in each PR body.
- A build log for each repo that compiles.
