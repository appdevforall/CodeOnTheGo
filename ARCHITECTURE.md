# Architecture

> Audience: engineers working in this repository. This describes how the code is *actually* organized today, including where the codebase is mid-migration. Patterns that are the agreed target for new code are called out explicitly.

## Overview

Code On The Go (CoGo) is a full Android IDE that runs **on the device** — it edits, builds, and deploys real Android apps offline, embedding a Termux toolchain and running an actual Gradle build in a separate process via the `tooling-api`. It is the maintained successor to AndroidIDE; its application id and namespace are `org.appdevforall.codeonthego` ([ADR 0017](docs/adr/0017-rename-to-appdevforall-codeonthego-namespace.md)).

There is **no single architectural philosophy** across the whole app. This large, layered application is still **predominantly View-based**: newer feature surfaces (plugin manager, AI agent, git, project list) follow a deliberate **Unidirectional Data Flow (UDF)** with Koin DI, `ViewModel` + `StateFlow`, sealed UI-state/effect types, and repositories, while older surfaces still use `LiveData` and talk to GreenRobot EventBus directly. New work follows the UDF pattern documented below, and new UI is built in **Jetpack Compose** ([ADR 0009](docs/adr/0009-jetpack-compose-for-new-ui.md)) — Compose replaces the view layer only; the UDF stack (ViewModel + `StateFlow`, Koin, repositories) is unchanged. Existing XML/View screens remain until substantially reworked. The first production example is the **Manager** screen (`PluginManagerActivity`) — merged Plugins/Templates tabs built with `Scaffold`/`TabRow`/`HorizontalPager` (ADFA-4928).

## Core Architecture & Data Flow

Feature code layers as **UI → ViewModel → Repository → data source**, with state flowing up and events/intents flowing down. Koin provides dependencies (`coreModule`, `pluginModule`, `templateModule`), constructor-injected into ViewModels.

- **Data sources** — Room (`RecentProjectRoomDatabase` + DAO, `suspend` functions), raw SQLite (`SQLiteOpenHelper`, e.g. `common/.../documentation/DocumentationContentSource`), the filesystem/preferences, the embedded `tooling-api` (on-device Gradle), and external clients (Gemini via the Google GenAI SDK, on-device llama.cpp, JGit). Most are exposed through `suspend` functions.
- **Repositories** — e.g. `agent/repository/GeminiRepository`, `repositories/PluginRepository`, `repositories/TemplateRepository`, `repositories/BreakpointRepository`. They wrap data sources and hide threading/IO from the ViewModel.
- **ViewModels** — run work in `viewModelScope` on `Dispatchers.IO`, hold a private `MutableStateFlow`/`MutableSharedFlow`, and expose read-only `StateFlow`/`SharedFlow`. One-shot effects (toasts, navigation, dialogs) go through a separate `SharedFlow` of a sealed `*UiEffect` type.
- **UI (Fragments / Activities / Views)** — collect state in a lifecycle-aware coroutine and render it; user actions return to the ViewModel as method calls or sealed `*UiEvent` intents. The existing UI is **Android Views + Fragments + RecyclerView adapters**; new UI is Jetpack Compose ([ADR 0009](docs/adr/0009-jetpack-compose-for-new-ui.md)) — first used in the Manager screen (`ui/compose/ManagerScreen.kt`, ADFA-4928). (The `compose-preview` plugin, a `.cgp` since ADFA-3598, previews the *user's* Compose code, not CoGo's own.)

```
                ┌─────────────────────────────────────────────┐
   intents ↓    │                  UI LAYER                    │   ↑ state
 (UiEvent /     │   Activity / Fragment / RecyclerView.Adapter │   (StateFlow)
  method call)  │   collects StateFlow, renders; emits intents │   ↑ effects
                └───────────────┬─────────────────────────────┘   (UiEffect SharedFlow)
                                │
                ┌───────────────▼─────────────────────────────┐
                │               VIEWMODEL LAYER                │
                │  viewModelScope + Dispatchers.IO             │
                │  private MutableStateFlow ──► StateFlow      │
                │  private MutableSharedFlow ─► UiEffect flow  │
                │  sealed UiState / UiEvent / UiEffect / State │
                └───────────────┬─────────────────────────────┘
                                │ suspend calls
                ┌───────────────▼─────────────────────────────┐
                │               REPOSITORY LAYER               │
                │  GeminiRepository / PluginRepository / ...   │
                └───────────────┬─────────────────────────────┘
                                │
        ┌───────────────────────┼────────────────────────────────────┐
        ▼                       ▼                                      ▼
  ┌───────────┐         ┌───────────────┐                    ┌──────────────────┐
  │  Room /   │         │ tooling-api   │                    │ External clients │
  │  SQLite / │         │ (on-device    │                    │ Gemini · llama   │
  │  FS / prefs│        │  Gradle build)│                    │ · JGit           │
  └───────────┘         └───────────────┘                    └──────────────────┘

  Cross-cutting: GreenRobot EventBus carries decoupled, app-wide events
  (build progress, install results, editor signals) outside the UDF spine.
```

**EventBus is a deliberate side-channel.** Long-running, cross-module signals (build/install lifecycle, editor events) are broadcast via GreenRobot EventBus (`@Subscribe(threadMode = ThreadMode.MAIN)`) and the `eventbus-events` module's shared event types. Treat it as the integration bus *between* subsystems; don't use it to replace a ViewModel's own state inside a single screen.

**App Links enter through a UI-less trampoline, not `MainActivity` directly.** `DeepLinkActivity` (`app/src/main/java/org/appdevforall/codeonthego/activities/DeepLinkActivity.kt`) is the sole `<intent-filter>` holder for `https://appdevforall.org/device/open/project/...` (and the identical `www` subdomain). It never renders anything — it parses the URI into a `DeepLinkRequest` (project name plus an optional file/line/column), checks whether an editor is already on screen (`ActionContextProvider.getActivity()`, the live `EditorHandlerActivity` tracker -- not `IProjectManager`'s `workspace`, which stays null for the whole duration of a Gradle sync even while the editor is already open), and routes to `MainActivity` (nothing open) or the live, `singleTask` `EditorActivityKt`/`EditorHandlerActivity` (a project is open — reused via `onNewIntent`), then finishes itself. This avoids a visible flash of `MainActivity`'s real UI when the actual destination is the already-running editor.

`EditorHandlerActivity.onNewIntent` then branches on `projectDirPath` (set as soon as a project starts opening) rather than `workspace` so the mid-sync case still matches correctly: **same project already open** — no project-wise work, just navigate to the requested file (`applyDeepLinkFileRequest`); **a different project is open** — the existing, unmodified `confirmProjectClose()` dialog runs (it also guards against a second confirm-close request overlapping a manual close or an in-flight save, and a *third* overlapping request supersedes the second's pending callback rather than being dropped), and only once the user actually confirms does an `onDestroy()`-triggered hand-off (`PendingDeepLinkOpen`, Koin-provided) start the new project — deliberately deferred to `onDestroy()`, not fired synchronously after `finish()`, so the new `PROJECT_PATH` can't race a `singleTask` re-delivery to the dying instance; `projectDirPath` **is still blank** — this instance never actually finished initializing a project (e.g. recreated after process death with no `PROJECT_PATH` extra), so `confirmProjectClose()` would silently no-op (`contentOrNull` is null); this case reuses the same `onDestroy()`-deferred hand-off instead of showing a close dialog for a project that was never really open; **nothing was open** — `MainActivity.openProject`/`EditorHandlerActivity.postProjectInit` apply the pending file request once the cold-opened project's sync succeeds.

**A link can name "the open project" with a wildcard instead of a name (ADFA-6773).** The project segment `<*>` (`DeepLinkRequest.WILDCARD_PROJECT`, written `%3C%2A%3E` in a published link) means whichever project the editor has open, for content such as the LLM Course plugin's lessons that cannot know what the learner named their project. It is hand-authored only: `buildUrl` never emits one, and `isLinkableProjectName` refuses any `<...>` name, which is reserved for future selectors so one can never collide with a real project (`parse` returns null for an unknown one, so an older IDE reports it as an invalid link). A wildcard cannot be resolved by `lookupValidProjectByName(projectsRoot, ...)` because the open project can live outside the projects root, so `EditorHandlerActivity.onNewIntent` answers it from the live `IProjectManager.projectDirPath` (`openInCurrentProject`) and **never** through `switchToProject`: that method's `isFinishing` and blank-path branches arm a `PendingDeepLinkOpen` hand-off to a path a wildcard does not have, which would finish the editor or reopen a project the user just closed. The same-project half of `switchToProject` was extracted as `navigateWithinOpenProject` so both callers share the close-in-progress, ready and mid-sync handling. With no project open (a link reaching `MainActivity`, a finishing editor, a blank path) the user sees `msg_deeplink_no_project_open` and the metric records `NO_PROJECT_OPEN`; there is deliberately no fallback to Recents. `isDeepLinkTargetOfOpenProject` returns true for the wildcard whenever the open path is non-blank, which covers `isProjectSwitchIntent` and `BaseEditorActivity.onCreate`'s mismatch check without separate handling. `applyDeepLinkFileRequest` collapses the editor's bottom sheet once the file opens, and a wildcard file-not-found names the project searched (`PendingFileRequest.viaWildcard`, carried so the deferred mid-sync path can still say so). Security: a link no longer has to name its project, so any web page can open a named file in whatever project is open; it only displays it, on the device, and the path-traversal checks still apply.

`DeepLinkActivity`'s "is a live editor already on screen" check (`ActionContextProvider.getActivity()`) is itself a heuristic, not a guarantee: Android can still spin up a genuinely new `EditorActivityKt` instance instead of delivering to the live one via `onNewIntent`. `BaseEditorActivity.onCreate` is `EXTRA_KEY`'s only other reader on the editor side for exactly this case — it compares the deep link's requested project name against whatever project the new instance actually ends up holding (explicit `PROJECT_PATH` extra, restored `savedInstanceState`, or the process-wide `ProjectManagerImpl` singleton's last-loaded project) and, on a mismatch, bounces back to `MainActivity` with the deep link forwarded rather than silently continuing to build editor UI for the wrong project.

The optional file path is attacker-controllable (a URL segment), so it's resolved through `PathTraversal.resolveWithinDirectory`'s traversal/symlink guard rather than a bare `File` join, both when opening a file in the already-open project and when matching the requested project name to a directory under `Environment.PROJECTS_DIR` (`findValidProjectByName`).

**The same scheme is also written, and the writer verifies itself against the reader.** `DeepLinkRequest.buildUrl` (same file as `parse`, deliberately) is the inverse: `CreateLinkAction` — the "Create link" item on the editor's file-tab drop-down — turns the current project, file and cursor into a URL on the clipboard. Two invariants are load-bearing. **Line and column are one-based in the URL and zero-based in the editor**; `buildUrl` takes the one-based form and `EditorHandlerActivity.zeroBasedOrInvalid` converts back, so a caller holding a cursor passes `cursor.leftLine + 1`. And **`buildUrl` parses its own output back and compares it against the arguments that built it**, returning `null` on any mismatch — because `parse` peels `line`/`column` *positionally*, so a file path whose own trailing segments look like that metadata (`.../file/src/line/5` with no line of its own) would otherwise read back as a different file. That check is what makes “will not be misread” a guarantee rather than a list of enumerated cases — distinct from, and narrower than, “the reader will accept it”, which no writer-side check can promise (see `buildUrl`'s own KDoc on symlinked file paths, unicode normalization and `isValidProjectDirectory`); it is why the action always writes both coordinates, and why a path it cannot express unambiguously yields no link instead of a wrong one.

Whether the open project *can* be named at all is `isDeepLinkTargetOfOpenProject` (`ProjectValidations.kt`): a link can only ever resolve to `<projectsRoot>/<name>`, but a project can be opened from anywhere. Its `deepLinkTargetOfOpenProjectWithoutIo` half exists so a caller on the main thread can settle the common case — equal path strings name the same directory — without the `canonicalPath` calls the full rule needs. `CreateLinkAction` sends its residue to `Dispatchers.IO` rather than to the StrictMode whitelist (ADR 0007); the two older callers (`EditorHandlerActivity.onNewIntent`, `BaseEditorActivity.onCreate`) still fall through to `canonicalPath` on the main thread and have not been migrated, so the shortcut narrows that exposure rather than removing it.

**Project session lifecycle: language servers stop before the project is destroyed, and only when the editor finishes.** Closing a project runs one teardown from `ProjectHandlerActivity.onPause` while the activity finishes (`ProjectSessionCloser`, with a `preDestroy` fallback for a `finish()` that arrives while already paused). It first reports the close to plugins (`PluginWorkspaceEvents.projectClosed`, which only queues `onProjectClosed` on the plugins' own thread), but only for the directory this editor reported open, kept in `EditorViewModel`. This path, and the open and save reports beside it, call the plugin manager directly rather than through EventBus: no event marks a project open or close, and `DocumentSaveEvent` is also posted on every Enter, with nothing written. After that, its order is the contract: (1) every language server's `shutdown()`, which must not block; (2) `ProjectManagerImpl.destroy()`, which ends the `IndexingServiceManager`'s session lifetime at once and closes its services and `IndexRegistry` in the background; (3) the Quick Build session restart. The next project's manager waits for that background close before it reopens the index databases, which are global files. Work the old session still has in flight may touch its closed indexes: reads return empty results, and `SQLiteIndex` logs that at DEBUG because the lifetime has ended (use after close in a live session stays ERROR, since it is a real bug). A closed registry refuses new indexes with `IndexRegistryClosedException`, which the Kotlin server's `CompilerSession` treats as the end of an update, not a failure. Each Kotlin project update binds one manager, under the same lock as its shutdown check, so a closing session never reads or writes the next session's indexes. A configuration change (rotation, font scale, dark mode) never runs the teardown: `isFinishing` is false, and servers and indexes survive the recreation. Other readers of the global `ProjectManagerImpl.indexingServiceManager` (the project setup, `GradleBuildService`, the Java and XML class lookups) are not bound to a session yet; a manager that sees a sync before any service registers retries setup on the next sync instead of staying empty.

**Gradle build output lives in app storage, not the project folder (ADFA-4930).** Projects sit on shared storage (`/sdcard`), which Android serves through FUSE, so every file a build writes pays a user-space round trip. Each project's build output goes to `noBackupFilesDir/gradle-build/<projectKey>/` (`services/builder/BuildOutputLocation`), keyed like Quick Build's scratch (`ProjectStorageKey` in `:shared`):
- `main/<name>-<hash>/` per Gradle project (`<hash>` of its full path, so `:core:ui` is not inside `:core`'s output); nested builds get their own key. The init script plugin sets `layout.buildDirectory` from `-Pcotg.build.outputDir` (`gradle-plugin/.../BuildOutputRedirect`).
- `project-cache/` (`--project-cache-dir`, Gradle's `.gradle/`) and `kotlin/` (`kotlin.project.persistent.dir`), for the main build; an included build keeps its own, as Gradle passes neither setting to it.
- `project-path`, a marker naming the project, used to delete a project's output with it and to sweep orphans at startup.

**The synced model is the record of where output goes.** Every sync relocates, and opening a project does not sync, so an existing project's cached model keeps building into the project folder until its next sync; a build relocates exactly when any project's build directory in the model is in the tree (a build script that sets its own overrides the relocation for that project alone), so its output is always where the model (APK listing file, classpath, Quick Build's `setup.json`, a plugin's `.cgp`) looks, and a sync that fails changes neither. Code that needs build output reads it from the model's build directories, never from `<project>/build`. Builds started outside the IDE (`./gradlew` in the terminal) don't get the redirect and still write to the project folder. After a project's first relocated initialization, the stale output its folder still held is removed once (`services/builder/OldBuildOutput`), without following symlinks.

## Commands & Keybindings

Keys bind to IDs, and an ID resolves to a `Command` first, else to an `ActionItem` wrapped as one. The command layer lives in `:actions` (`commands` package), so both `:app` and `:editor` can reach it.

- **`Command`** -- `id`, `title`, an argument schema, a side-effect-free `isEnabled(context, args)` and a synchronous `run(context, args)` on the main thread. Arguments are validated against the schema and reach `run` typed. `CommandRegistry` holds them; re-registering an ID replaces the command, and an ID an action already uses is rejected. Built-ins use the `ide.command.` prefix and are registered by `app`'s `IdeCommands`.
- **`CommandContext`** -- built per key press by the hosting activity and dropped after. It carries the `ActionData` plus typed capabilities the host implements (sidebar navigator, bottom-panel controller, file-search controller, `Dismissible`, editor file opener). A command that needs a capability the host lacks reports itself disabled; it never casts the activity.
- **Action fallback** -- `ActionItemCommand` wraps an `ActionItem` found in `ActionsRegistry`, so every action is bindable. It keeps the action's behavior (`prepare()` then async `executeAction`) and takes no arguments.
- **Contributor rule: shown in a menu or toolbar -> `ActionItem`; key-only -> `Command`.** Commands take arguments and have a pure enablement query, so new key-only code gets the cleaner semantics. The long-term direction is VS Code's model, where menus run commands and the two concepts merge; that migration is not started.
- **Keymap layers** (`app`'s `shortcuts` package) -- `KeymapStore` composes ordered layers, later winning: built-in defaults (Kotlin, in `shortcuts/groups`), plugin layers (future, none today), then the user file `keybindings.json` in the IDE home (`Environment.ANDROIDIDE_HOME`, `~/.cg` in the terminal). An entry can add a binding or remove a lower layer's (`-` prefix). The file is resolved once the IDE home is known and reloaded when saved from the editor and whenever the editor or main screen resumes; an `ide.command.*` ID with no command is reported as unknown; a bad file or entry never removes the defaults.
- **Resolution order** (`KeyShortcutDispatcher`, called from `dispatchKeyEvent` of `EditorHandlerActivity` and `MainActivity`) -- candidates are bindings for the exact keystroke (modifiers must match exactly) whose contexts are active and that pass the text-field rule. They rank by layer first, then context specificity (`MODAL` > `EDITOR` > `MAIN` > `APP_GLOBAL`), then later entry. The first target that resolves, validates and is enabled runs and consumes the key; otherwise the key passes through.
- **Esc** is `ide.command.dismiss`, which walks the screen's ordered `Dismissible` capabilities (editor popups, find-in-file options popup, find-in-file bar, file tree search, drawer, bottom panel; the drawer's entries first while it is open) and closes the first showing one. Dialogs have their own window and never reach this path.

The file format, commands and default shortcuts are documented in [docs/keybindings.md](docs/keybindings.md).

## Module Structure

Strategy: **layer-and-subsystem based**, not feature-by-feature. The Gradle build has ~80 modules (`settings.gradle.kts`) plus three included composite builds. `app` is the integration point; the rest are libraries it composes.

| Group | Modules | Responsibility |
|---|---|---|
| Application | `app` | The IDE itself — activities, fragments, services, DI, agent, web server. Wires everything together. |
| Build engine | `subprojects:tooling-api*`, `gradle-plugin*`, `subprojects:projects`, `subprojects:builder-model-impl` | Runs a real Gradle build of the user's project out-of-process and streams events back. |
| Quick Build (experimental, see [EXPERIMENTS.md](EXPERIMENTS.md)) | `quickbuild:core`, `quickbuild:daemon`, `quickbuild:protocol`, `quickbuild:runtime` | Live-reloads the user's app on every save in seconds, by running it as a generated proxy app instead of doing a full Gradle rebuild. |
| Language tooling | `lsp:{api,java,kotlin,xml,external,indexing,refactor-core,ui,…}`, `lexers`, `editor*`, `editor-treesitter` | Language servers, indexing, the Sora-based editor and highlighting, and the tree-sitter document outline (`editor/.../language/outline`, rendered by `app`'s sidebar `OutlineFragment`). Grammars come from android-tree-sitter's Maven artifacts, except JavaScript's, which `subprojects:tree-sitter-javascript` builds from vendored source because android-tree-sitter publishes none. `lsp:refactor-core` holds the language-agnostic half of the refactorings (offset spans, block geometry, rewrite composition, name primitives) so `lsp:java` and `lsp:kotlin` share one copy; `lsp:ui` holds the Compose sheets they share. Neither depends on a language server. `lsp:external` adapts a plugin's stdio language server to `ILanguageServer` over LSP4J; `app`'s `PluginLanguageSupport` installs plugin grammars and servers; for the JavaScript types the IDE highlights, it installs only a plugin's server. |
| UI design tooling | `layouteditor`, `uidesigner`, `xml-inflater`, `vectormaster` | Visual/XML design surfaces for the *user's* app. |
| Shell | `termux:{termux-app,termux-shared,termux-view,termux-emulator}` | Embedded Termux shell and terminal. |
| Plugin system | `plugin-api`, `plugin-api:plugin-builder`, `plugin-manager` | In-app plugin SDK + manager — `AndroidManifest.xml` `<meta-data>` contract, permissions, extensions. See [plugin-api.md](docs/plugin-api.md) for the API surface & compatibility policy. |
| On-device AI | `llama-api`, `llama-impl` | llama.cpp integration, shipped as a per-flavor native AAR. |
| Cross-cutting | `eventbus`, `eventbus-android`, `eventbus-events`, `common`, `common-ui`, `common-compose`, `logger`, `resources`, `preferences`, `shared`, `cogo-sqlite` | Shared infra and the event bus. `common-compose` holds the Compose theming any module can opt into (see [ADR 0009](docs/adr/0009-jetpack-compose-for-new-ui.md)); it is a leaf so modules that aren't Compose pay nothing. `cogo-sqlite` is the SQLite CoGo's own databases open through (ADFA-7451). |
| Testing | `testing:{android,unit,lsp,tooling,common}` | Shared test harnesses, split by what's under test. |

**Dependency rules (enforced):**

- **`app` depends inward; libraries never depend on `app`.** Subsystems are consumed by `app`, not vice versa.
- **Vendored forks are substituted, not imported ad hoc.** `composite-builds/build-deps` and `build-deps-common` provide forked `javac`/`jdt`/`layoutlib`/etc.; `settings.gradle.kts` substitutes them in for `com.itsaky.androidide.build:*`. Don't add a Maven coordinate for something already substituted. Pebble is likewise built from source, as `subprojects:pebble`, for a lexer fix Android needs (its `NOTICE` says what changed); depend on `projects.subprojects.pebble`, not `io.pebbletemplates:pebble`.
- **All module config flows through `composite-builds/build-logic`.** Every Android module gets the `v7`/`v8` ABI flavors centrally (`AndroidModuleConf.kt`) — there is no flavorless `assembleDebug`. `:plugin-api`, `:subprojects:sqlite-js`, `:subprojects:sqlite-debugger` and `:subprojects:sqlite-android`, libraries for other projects that need one artifact, are intentionally excluded from flavors.
- **`RepositoriesMode.FAIL_ON_PROJECT_REPOS`** — repositories are declared once in `settings.gradle.kts`; modules must not declare their own.
- **Avoid new dependencies.** Check `gradle/libs.versions.toml` first; the build almost certainly already has it.

## Build & Module Configuration

These structural facts shape every module. Day-to-day build *commands* live in `CLAUDE.md`; the rules that produce them live here.

- **Centralized convention logic.** All Android module setup flows through `composite-builds/build-logic` (`conf/AndroidModuleConf.kt`). Modules stay thin and share configuration, so understanding any module's setup starts here.
- **Toolchain** (ADFA-6400). CoGo builds with AGP 9.3.1 on Gradle 9.6.1, with Kotlin 2.3.21 and KSP 2.3.14; versions live in `gradle/libs.versions.toml`. Gradle runs on JDK 21 and every module targets Java 21 (`BuildConfig.JAVA_VERSION`); AGP 9.3.1's lint calls JDK 21 APIs, so a JDK 17 Gradle fails in tasks such as `extractV8ReleaseAnnotations`. The device's bundled JDK is 21 too (`Environment.DEFAULT_JAVA_HOME`), which the Quick Build daemon runs on. AGP 9 compiles Kotlin itself, so Android modules do not apply `kotlin-android`, and modules that use kapt apply `com.android.legacy-kapt`. Legacy kapt does not package the resources annotation processors write, so `conf/KaptResourcesConf.kt` adds them to each variant; without it, every `@AutoService` provider's `META-INF/services` entry is missing from the APK. Two AGP versions are kept apart: `agp` is the one CoGo builds with, and `agp-tooling` is the one shipped for on-device builds of users' projects (`AGP_VERSION_LATEST`, the harvested `localMvnRepository`), so either can move without the other.
- **ABI product flavors.** Every Android module *except* `:plugin-api`, `:subprojects:sqlite-js`, `:subprojects:sqlite-debugger` and `:subprojects:sqlite-android` gets two flavors on the `abi` dimension — `v7` (`armeabi-v7a`) and `v8` (`arm64-v8a`) — defined centrally. There is no flavorless variant; tasks are `assembleV8Debug`, `assembleV7Release`, etc. `v8` is marked `isDefault`, so Android Studio selects `v8Debug` on first sync.
- **SDK levels** (`build-logic/.../build/config/BuildConfig.kt`): `COMPILE_SDK=36`, `MIN_SDK=28`, `TARGET_SDK=28`. **`TARGET_SDK` is deliberately pinned at 28:** higher targets enforce W^X (write-xor-execute), which blocks executing code from app-writable files. That is fatal for an on-device IDE that compiles and runs code (Gradle, `javac`, Termux binaries), so it is a hard requirement, not tech debt. `MIN_SDK_FOR_APPS_BUILT_WITH_COGO=16` is the floor for the apps a *user* builds with CoGo — distinct from CoGo's own `MIN_SDK`.
- **Native asset bundling.** The on-device LLM (`llama-impl`) ships as a per-flavor native AAR, wired through the root `build.gradle.kts` (`bundleLlamaV8Assets` / `assembleV8Assets`, …); prebuilt per-flavor assets live under `assets/release/v7/` and `assets/release/v8/`.
- **sqlite-js for apps built with CoGo** (ADFA-7082). `subprojects:sqlite-js` builds the AAR that the JavaScript-in-SQLite project template depends on: the sqlite-js release vendored (see its README), for arm64-v8a and armeabi-v7a, minSdk 26, without core-library desugaring. Nothing in CoGo depends on it. Its default entry point runs no code stored in a database; loading stored functions is a separate entry point, only for databases the app made, since loading runs their code. `test-sqlite-js.yml` runs its host tests on pull requests. The manual `release-sqlite-js.yml` publishes it to the moving `sqlite-js-latest` release, from which dev-assets fetches it into the template, as it fetches `plugin-api-latest` for the plugin template.
- **SQLite debugger for apps built with CoGo** (ADFA-7131). `subprojects:sqlite-debugger` builds an AAR with a debug-only SQLite debugger and MCP server for apps built with CoGo: a native extension on requery's SQLite plus a loopback HTTP server. Like sqlite-js it has no ABI flavors, and nothing in CoGo depends on it; see its README.
- **Control channel to apps built with CoGo** (ADFA-7720, replacing Shizuku under ADFA-7190). `subprojects:target-runtime` builds a Java-only AAR, without core-library desugaring, that `TargetRuntimePlugin` (`gradle-plugin`) adds to the debuggable variants of a user's app when `cotg.targetruntime.enabled` is true; `ToolsManager` extracts it from assets like the LogSender AAR. In the app's main process it binds CoGo's `TargetControlHostService` (`subprojects:target-control`, which compiles the same AIDL rather than depending on the runtime, as `quickbuild:core` does) and offers JDWP arming, heap dumps, CPU stats and foreground reports. CoGo checks every call: the caller's uid must own the package it names, and that package must be the applicationId CoGo expects. The app checks every call, on the provider and on the service binder alike (`CallerCheck`): the caller's uid must own CoGo's package, and that package must be signed with the certificate whose SHA-256 `TargetRuntimePlugin` baked into the provider's meta-data from `cotg.ide.cert` (the `cotgIdeCert` manifest placeholder); with no baked digest it trusts nobody. The package name alone would let any app named `org.appdevforall.codeonthego`, on a phone without CoGo, arm JDWP and run code in the app. Its provider `TargetRuntimeInstaller` is exported for the debugger (ADFA-7162): `ContentResolver.call` starts a stopped app and is served on a binder thread before `Application.onCreate` returns. It answers `armJdwp` (port in `arg`, writes the one-shot `cotg-jdwp` marker wrap.sh reads within 30 s), `exitProcess` and `ping`, only in a debuggable build; a refusal or an unknown method throws `SecurityException`, never a null reply (a null reply can mean the process died mid-call), and the data methods always throw. Disclosed: the exported provider ships in every Debug and Run build made with the experiment on. The debugger uses it behind the `DIRECT_DEBUG` experiment (next item); the overlay and profiler will adopt it behind experiments too (ADFA-7721, ADFA-7722, ADFA-7723).
- **Debugging without Shizuku** (ADFA-7162, experiment `DIRECT_DEBUG`). Debug passes `cotg.wrapsh.enabled`, so `WrapShPlugin` (`gradle-plugin`) puts CoGo's `wrap.sh` into `lib/<abi>/` of the Debug build, with legacy native-lib packaging; a project's own `wrap.sh` is renamed `libcotg_user_wrap.so` and run after ours. In the main process `wrap.sh` reads and deletes the `cotg-jdwp` marker in the app's data directory (`/data/user/<userId>/<package>`, or under `/mnt/expand/<uuid>/` for an app on adopted storage, found from the script's own path) and, when it is under 30 s old, starts the VM with a JDWP agent that connects to `127.0.0.1:<port>` with `suspend=y`. `DirectDebugLauncher` (app) arms the marker through the runtime's provider, ends the old process (`exitProcess`, or JDI exit for a running VM, whatever the arm reply) and waits for its binder to die, starts the launcher activity and waits 15 s for the connection; a lost arm reply is retried once, a refusal stops. A VM still attached 5 s after it was ended stops the launch, since the debugger would refuse the new one. After the 15 s the session stays up for another 60 s, so a slow start that connects late is still debugged and kept alive. One launch runs at a time; Debug or Restart during one is ignored. A provider that is declared but cannot be reached means the process died at start, usually in the project's own `wrap.sh`, and is reported as such rather than as a missing runtime. While a VM stays attached, `DebuggeeKeepAlive` holds an unstable client of the app's provider, so the app ranks with CoGo and is never cached and frozen. It asks for the client only once the app has started: when its control channel connects, which the runtime does after `bindApplication` returns, or when the launched activity's class is prepared (`ClassPrepareWaits`, a `SUSPEND_NONE` JDI request), whichever comes first. Without the first, after a breakpoint in Application code the activity waits until the user returns to the app, and meanwhile the app can be cached and its binder frozen. A client already waiting on the provider when the process attaches makes AMS kill the app if it has not published its providers within 10 s, which a breakpoint in `attachBaseContext` can cause. Arm-to-start runs `NonCancellable`. On attach the adapter holds the SUSPEND_ALL VMStart set (`VmStartHold`) until the client's `setBreakpoints` finishes, at most 10 s, so breakpoints in `Application.onCreate` hit. An attach that fails before the client is told releases the set, so the app is not left waiting. With the experiment on, CoGo's JDWP listener binds `127.0.0.1` only (`JdwpOptions`); off, it binds every interface as before, since the Shizuku agent's host-less `address=<port>` has not been tested against a loopback-only listener. An armed start exports `COTG_JDWP=1`, and the log sender then binds to CoGo directly instead of starting its foreground service, which a paused main thread could not finish in time. With the experiment on and no Shizuku server to report the foreground app, the debugger overlay shows while a VM is attached, over other apps too, and hides over CoGo screens other than the editor (`shouldShowOverlay`). A debug launch that fails unbinds the debugger service at once, so the overlay does not cover the error (`releaseUnusedDebuggerService`). Known limits: a breakpoint held in a broadcast receiver is ANR-killed at ~15 s (foreground), and one held 15 s in `Application.onCreate` got the app killed for not finishing startup (API 37; 10 s passed). Both are deadlines Android relaxes only for an app marked as debugged, which needs `SET_DEBUG_APP` (Shizuku's `am start -D` had it). Choosing the app in Developer options > Select debug app avoided the receiver kill on the one phone checked (ADFA-7719); the startup kill was not checked with it.
- **sqlite-android, a newer SQLite** (ADFA-7451). `subprojects:sqlite-android` builds requery's sqlite-android, vendored from its release with a newer SQLite amalgamation (see its README), for arm64-v8a and armeabi-v7a, minSdk 21, without flavors or core-library desugaring. It adds Android's phone-number SQL functions (`PHONE_NUMBERS_EQUAL`, `_PHONE_NUMBER_STRIPPED_REVERSED`), ported from AOSP (ADFA-7457); its README lists what else Android's SQLite has that it doesn't. It is the SQLite of apps built with CoGo that use one of their own, such as the JavaScript-in-SQLite template, and is published for them by the manual `release-sqlite-android.yml`. `test-sqlite-android.yml` checks the vendored sources on pull requests. CoGo's own databases open through it via `cogo-sqlite`'s `CoGoSQLite` instead of the phone's SQLite: the symbol index now, `documentation.db` and `RecentProject_database` in later ADFA-7451 changes. No file is open in both SQLite builds at the same time, since each keeps its own record of the process's POSIX locks and closing the file in one can drop the other's; opening a file with one after the other has closed it is safe. The symbol index starts over under a new file name and deletes the old one; `RecentProject_database` will be opened in place. `checkAndroidSQLiteUses`, run in CI, fails the build when first-party main code uses `android.database.sqlite` outside its allowed list (its exception classes are allowed). Unit tests run on Robolectric's SQLite, because the desktop JVM can't load requery's library; the device tests in `cogo-sqlite` and `lsp:indexing` check our SQLite on a phone.
- **Native lib compression** (ADFA-2306, ADFA-4729). The app sets `jniLibs.useLegacyPackaging = true` for every variant (required: the installer must materialize libs in `nativeLibraryDir`, e.g. `libshizuku.so` is an executable the adb shell runs from there; AGP 9 rejects the old manifest `android:extractNativeLibs="true"`), so AGP packages `lib/<abi>/*.so` deflate-compressed in **every** APK — ~5.9 MB smaller (`libtree-sitter-kotlin.so` alone is 4.18 MB → 339 kB). The trap is the `recompressApk` post-step (release always, debug in CI only): its no-compress lists in `app/build.gradle.kts` must NOT contain `"so"`, or it silently re-stores the libs and undoes the saving — which is what ADFA-2306 fixed for release and ADFA-4729 for CI debug. Locally built debug APKs (including the e2e farm's) never run that step and were always fine.
- **Quick Build shares the Gradle distribution's toolchain** (ADFA-4931). `:app`'s `quickBuildDaemonZip` leaves the Kotlin compiler and eight other jars out of the daemon zip, because the on-device Gradle distribution already carries them; `QuickBuildArtifactStager` links them in at provision time. That makes the daemon's Kotlin version the distribution's, so `:quickbuild:daemon` takes its Kotlin artifacts at `org.adfa.constants.GRADLE_DISTRIBUTION_KOTLIN_VERSION`, and `:app:quickBuildDistJarCheck` fails the build when the distribution it packages lacks a linked jar. See [ADR 0016](docs/adr/0016-quick-build-compiles-outside-gradle.md).
- **`app` package layout is by concern, not feature:** `activities`, `fragments`, `services`, `di`, `agent`, `viewmodel(s)`, `repositories`, `roomData`, `localWebServer`, `preferences`, `ui` (Compose screens live under `ui/compose`), `templates/manager` (the Manager screen's `.cgt`-parsing data layer, with direct filesystem access to `Environment.TEMPLATES_DIR` — distinct from the plugin-facing `IdeTemplateService` in `plugin-api`/`plugin-manager`), `utils`, ….

## Sibling Repositories & Asset Provenance

Large assets are not in this repo. They are `.gitignore`d and fetched at build time by the `Asset(...)` list in `app/build.gradle.kts`, so a local copy can be stale regardless of git history.

- **[appdevforall/dev-assets](https://github.com/appdevforall/dev-assets)** (private) stores the blobs behind that `Asset(...)` list: the per-ABI Android SDK and bootstrap, the Gradle distribution and API jars, `localMvnRepository.zip`, `core.cgt` (built from its `templates/`), and a copy of `documentation.db` (`debug/`) / `documentation.db.br` (`release/`). It uses no Git LFS: `assets-update.sh` splits each blob into 90 MB parts plus an `.md5`, and `assets-reconstruct.sh` reassembles them. Its `deploy.yml` reconstructs the parts and mirrors them to the Cloudflare R2 bucket `dev-assets`, served at `https://dev-assets.appdevforall.org/{debug,release}/`. Local builds and CI both download over HTTPS and check each file against its `.md5`. Gradle tasks: `:app:assetsDownloadDebug`, `:app:assetsDownloadRelease`.
- **[appdevforall/OfflineDocumentationTools](https://github.com/appdevforall/OfflineDocumentationTools)** (public) builds and edits `documentation.db` and owns its schema (`docdb-studio`, ingest scripts, the `Dokka-plugin-kdoc2json` Dokka plugin that turns KDoc into JSON for Pebble templates). See [docs/documentation-database.md](docs/documentation-database.md).
- **[appdevforall/addons](https://github.com/appdevforall/addons)** (public; formerly `plugin-examples`) holds the plugins (`plugins/`, each a standalone Gradle project whose `assemblePlugin` builds a `.cgp`) and templates. Its `publish-addons.yml` builds them against this repo's `plugin-api-latest` GitHub Release and publishes the catalog to `https://addons.appdevforall.org` (the `url_discover_plugins` string).

**`documentation.db` provenance.** The canonical copy is on **Google Drive**; OfflineDocumentationTools' workflows edit it there. This repo's CI reads it from Drive, not from dev-assets:

- `compress_docdb.yml` (daily) downloads `documentation.db`, and if its MD5 changed, Brotli-compresses it and uploads `documentation.db.br` back to Drive.
- `release.yml` fetches dev-assets' release assets except `documentation.db.br` (`-PassetsSkip=<asset path>`), which its `download_documentation` job takes from Drive.
- `generate_assets.yml` (manual) fetches dev-assets' debug assets except `assets/documentation.db` (`-PassetsSkip`), takes that from Drive, builds `assets-arm64-v8a.zip` / `assets-armeabi-v7a.zip` (`:app:assembleAssets`), and uploads them to Drive.

Local builds get `documentation.db` from dev-assets instead, which is updated by hand and can lag Drive.

## Technology Stack

| Concern | Library / Approach |
|---|---|
| UI | **Jetpack Compose for all new UI** ([ADR 0009](docs/adr/0009-jetpack-compose-for-new-ui.md)); first production screen is the Manager screen (Plugins/Templates tabs, `app/.../ui/compose/`, ADFA-4928). The existing majority is still Android Views + Fragments + `RecyclerView` (Material Components); those legacy screens stay until reworked, but new IDE UI is Compose-only. |
| Dependency Injection | **Koin** (`org.koin`) — `coreModule`/`pluginModule`/`templateModule`, `startKoin` in `IDEApplication`, plus a `ServiceLocator : KoinComponent` for lazy post-startup access. No Hilt/Dagger. |
| Asynchronous work | **Kotlin Coroutines + Flow** (`StateFlow`/`SharedFlow`, `viewModelScope`, app-scoped `CoroutineScope(SupervisorJob() + Dispatchers.IO)`); **GreenRobot EventBus** for cross-subsystem events. |
| Networking | Offline-first; no general REST layer. External I/O is **Google GenAI SDK** (Gemini), **on-device llama.cpp**, and **JGit** (git). Retrofit is in the catalog but effectively unused in app code. |
| Database / Persistence | **Room** is the default for relational/queryable data; **filesystem + preferences (DataStore)** for non-relational settings. **Raw SQLite** (`SQLiteDatabase` / `SupportSQLiteOpenHelper`) only for justified exceptions (see policy below). |
| Serialization          | `kotlinx.serialization` and Gson.                            |
| Parceling              | Kotlin **`@Parcelize`** (`kotlin-parcelize` plugin) for `Parcelable` data classes — never hand-implement `Parcelable`. Do it manually only if `@Parcelize` genuinely can't express it (custom serialization logic, unsupported member types). |
| AI agent               | Google GenAI (cloud) + llama (local), behind `GeminiRepository` / `SwitchableGeminiRepository`, with planner/critic/executor agents in `agent/repository`. |

> **Persistence policy (authoritative):** new relational/queryable persistence uses **Room** (`@Entity` + DAO + `RoomDatabase` with explicit migrations, provided via Koin). Non-relational settings use the **filesystem/preferences (DataStore)**. **Raw SQLite is the exception, not the default** — see [ADR 0001](docs/adr/0001-prefer-room-for-persistence.md).
>
> **Recent Projects** is the reference example of the default: `app/src/main/java/org/appdevforall/codeonthego/roomData/recentproject/` (`RecentProjectRoomDatabase`, `@Database version = 6` with migrations 1→6; the `DebuggerEndpoint` `@Entity` → table `debugger_endpoint_table` pairs an app with its project through a foreign key to `recent_project_table.location`; `RecentProjectDao`; the `RecentProject` `@Entity` → table `recent_project_table`). It's provided via Koin in `di/AppModule.kt` and consumed by `RecentProjectsViewModel`, `ProjectInfoBottomSheet`, and `ProjectCreationManager` directly, and by `MainActivity`/`EditorHandlerActivity` indirectly through `RecentProjectRepository` (`repositories/RecentProjectRepository.kt`) -- kept behind that interface, rather than injecting the DAO into those two Activities directly, per this section's own UI -> ViewModel -> Repository -> data source layering.
>
> **Raw SQLite is allowed only when** the database is prebuilt and opened read-only, the data is performance/allocation-critical and needs granular schema control, or the schema is shared across a process/component boundary. Current exceptions: symbol indexing (`lsp/indexing/SQLiteIndex.kt`), tooltips (`idetooltips/ToolTipManager.kt`), in-app/plugin help (`plugin-manager/.../documentation/PluginDocumentationManager.kt` — the one *writer*, inserting plugin-contributed rows into a schema owned elsewhere), the shared compression-dictionary loader (`common/.../utils/DocumentationCompression.kt`), and documentation serving (`common/.../documentation/DocumentationContentSource.kt`, the one read pipeline behind both the in-process WebView transport and `app/.../localWebServer/WebServer.kt`). The `androidx.room:*` strings in `editor`'s `GroovyAutoComplete` are autocomplete suggestions for the *user's* code, not CoGo persistence.
>
> The tooltip, in-app/plugin-help, compression-dictionary and documentation-serving exceptions all use `documentation.db`, the prebuilt Tier 1/2/3 help database — see [docs/documentation-database.md](docs/documentation-database.md) for its schema and how each consumer queries it.

## State Management

- **Make illegal states unrepresentable.** When a screen's states are **mutually exclusive** (loading / content / success / error / installing …), model them as a **sealed interface/class** — *not* a `data class` carrying several `Boolean`s that can contradict each other ("boolean hell", state explosion). A single immutable `data class` is right only when the fields are genuinely **independent**.
- **Either shape** is exposed as a `StateFlow<…UiState>`; the ViewModel mutates a private `MutableStateFlow` — `update { it.copy(...) }` for a data class, or emit the next subtype for a sealed state. Derived flags live as computed properties (data class) or are implied by the subtype (sealed), so the UI stays dumb.
- **One-shot effects** (errors, navigation, dialogs, restart prompts) are modeled as a **sealed `…UiEffect`** emitted through a separate `SharedFlow` — never folded into the persistent state, so they don't replay on rotation.
- **Inbound intents** are a sealed `…UiEvent` (or direct ViewModel method calls on older screens).
- **Process/long-task state** uses dedicated sealed hierarchies — e.g. `BuildState`, `TaskState`, `InstallationState`, `ApkInstallationViewModel.SessionState`, `agent/AgentState`.
- **Legacy screens** still expose `LiveData` (~8 ViewModels) instead of `StateFlow` (~20). When touching one substantially, prefer migrating it to `StateFlow`.

Two shapes, chosen by whether the states are mutually exclusive.

**Mutually-exclusive states → sealed** (real example, `git-core/.../CloneRepoUiState.kt`) — the default when a screen moves through phases:

```kotlin
sealed interface CloneRepoUiState {
    data class Idle(val url: String = "", val localPath: String = "", val isCloneButtonEnabled: Boolean = false) : CloneRepoUiState
    data class Cloning(val url: String, val localPath: String, val cloneProgress: String = "", val clonePercentage: Int = 0) : CloneRepoUiState
    data class Success(val localPath: String) : CloneRepoUiState
    data class Error(val url: String, val errorMessage: String? = null, val canRetry: Boolean = false) : CloneRepoUiState
}
// The UI `when`s over the state — Idle/Cloning/Success/Error can never be true at once.
```

**Independent fields → a single immutable `data class`** (example, `ui/models/PluginManagerUiState.kt`). ⚠️ The booleans below (`isLoading`/`isInstalling`/`isEmpty`) only work because they're *independent*; the moment states become exclusive, switch to a sealed type rather than adding more flags:

```kotlin
// Persistent, immutable UI state — exposed as StateFlow<PluginManagerUiState>
data class PluginManagerUiState(
    val isLoading: Boolean = false,
    val plugins: List<PluginInfo> = emptyList(),
    val isPluginManagerAvailable: Boolean = false,
    val isInstalling: Boolean = false,
) {
    val isEmpty: Boolean get() = plugins.isEmpty() && !isLoading           // derived in state
    val showEmptyState: Boolean get() = isEmpty && isPluginManagerAvailable
}

// Inbound intents from the UI
sealed class PluginManagerUiEvent {
    object LoadPlugins : PluginManagerUiEvent()
    data class EnablePlugin(val pluginId: String) : PluginManagerUiEvent()
    data class InstallPlugin(val source: PluginInstallSource, val deleteSourceAfterInstall: Boolean) : PluginManagerUiEvent()
    // ...
}

// One-shot effects — emitted via a SharedFlow, not stored in UiState
sealed class PluginManagerUiEffect {
    data class ShowError(@StringRes val messageResId: Int, val formatArgs: List<Any> = emptyList()) : PluginManagerUiEffect()
    object ShowRestartPrompt : PluginManagerUiEffect()
    // ...
}
```

Typical ViewModel wiring:

```kotlin
private val _uiState = MutableStateFlow(PluginManagerUiState())
val uiState: StateFlow<PluginManagerUiState> = _uiState.asStateFlow()

private val _effects = MutableSharedFlow<PluginManagerUiEffect>()
val effects: SharedFlow<PluginManagerUiEffect> = _effects.asSharedFlow()

fun onEvent(event: PluginManagerUiEvent) = viewModelScope.launch(Dispatchers.IO) {
    when (event) {
        PluginManagerUiEvent.LoadPlugins -> {
            _uiState.update { it.copy(isLoading = true) }
            val plugins = repository.loadPlugins()
            _uiState.update { it.copy(isLoading = false, plugins = plugins) }
        }
        // ...
    }
}
```

## Testing Guidelines

Test code lives both alongside each module and in the shared `testing:{unit,android,lsp,tooling,common}` harnesses. Run with the flox wrapper, e.g. `flox activate -d flox/local -- ./gradlew :testing:unit:test` or a module's `:module:test --tests "…"`.

| Layer                   | Runner / Tools                                               | What to test                                                 |
| ----------------------- | ------------------------------------------------------------ | ------------------------------------------------------------ |
| Unit (pure JVM)         | **JUnit Jupiter (5)**, some legacy **JUnit 4**; assertions via **Google Truth**; mocking via **MockK** (primary) and **Mockito-Kotlin** (legacy) | ViewModels (state transitions over a fake repository), repositories, parsers, builder/tooling logic. Keep these off the device. |
| JVM + Android framework | **Robolectric**                                              | Code needing `Context`/resources/`SQLiteOpenHelper` without an emulator. |
| Instrumented / UI       | **Espresso** + **AndroidX Test** + **UiAutomator**, run under **Test Orchestrator**; `mockk-android` for on-device mocks | End-to-end IDE flows (create/build/deploy, editor, terminal). |

Preferences and conventions:

- **Assertions: Google Truth** (`assertThat(x).isEqualTo(...)`) over raw JUnit asserts.
- **Mocking: MockK** for new code; relax it deliberately rather than over-stubbing.
- For UDF ViewModels, drive `onEvent(...)`/method calls against a fake or mocked repository and assert the emitted `UiState` sequence (collect the `StateFlow`); assert effects by collecting the effect `SharedFlow`.
- On the M2 emulator, prefer short `flakySafely` timeouts (2–3s) and `AccessibilityNodeInfo.ACTION_CLICK` over raw coordinate taps — the bottom system-bar region swallows coordinate clicks, and tests must never obstruct the two system bars (top status, bottom nav).
```
