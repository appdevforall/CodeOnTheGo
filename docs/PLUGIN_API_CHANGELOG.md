# Plugin API Changelog

A version-mapped history of the Code on the Go **plugin API** — which release week
first shipped each plugin capability. It exists so a plugin author can choose a
correct `plugin.min_ide_version`.

- **Audience:** plugin developers (and maintainers changing the API).
- **Companions:** [PLUGIN_AUTHORING.md](PLUGIN_AUTHORING.md) (how to write a plugin),
  [plugin-api.md](plugin-api.md) (what counts as the API + compatibility policy).

## How to use this

Set `plugin.min_ide_version` to the **highest** version below among the
capabilities your plugin actually uses.

Neither `min` nor `max` is enforced at install today. `PluginLoader` reads both,
`PluginSecurityManager` checks only that `min` is not blank, and the Plugin Manager
shows `min` in the plugin's details; nothing compares either with the IDE's version.
So an IDE older than your floor still installs the plugin, and a call to a member it
lacks fails there with `NoSuchMethodError` (a missing class, `NoClassDefFoundError`).
Set the floor anyway: it records what the plugin needs, for users and for any check
added later.

```xml
<!-- src/main/AndroidManifest.xml -->
<meta-data android:name="plugin.min_ide_version" android:value="26.30" />
<meta-data android:name="plugin.max_ide_version" android:value="99.0.0" />
```

Versions are bare `YY.WW` — two-digit ISO year, two-digit ISO week (`26.30` =
2026, week 30). Not the R1 / R2 marketing names, and there is no separate integer
"API level" — the `YY.WW` string is the whole contract.

## Changelog

Newest first. Most changes are **additive**; the ones that are not carry a
`breaking` row saying what breaks and what to do about it. Read the `breaking`
rows at or below your `min_ide_version` before you bump it.

Legend: `added` = new capability, safe to adopt · `breaking` = existing plugins
need a source change, a recompile, or both · `tooling` = API-stability
milestone. **[verified]** = read from the checked-in ABI dump. **[reconstructed]**
= diffed from `plugin-api/src` history (predates the dump; symbol-accurate).

### YY.WW — unreleased (the release that ships ADFA-7178, ADFA-7302, ADFA-7596 and ADFA-7814)
- **added — Write to the offline Maven repository** _(ADFA-7814)_
  With `ide.environment.write`, `IdeFileService` can also write to and delete from `$HOME/maven/localMvnRepository`,
  the libraries that builds use without a connection, and `IdeArchiveService` can extract into it. Get it with
  `environmentService.getAndroidHomeDirectory().resolveSibling("maven/localMvnRepository")`, not from
  `getAppFilesDir()`: that path starts with `/data/user/0`, and the IDE refuses it. If the IDE's setup runs again,
  it replaces that folder, which removes what a plugin added: check for your files, and offer to install them again.
  Delete only what you added: the IDE refuses to delete the whole folder, but not the libraries it shipped there.
  A write that is cut off leaves a partial file, and every build reads this folder first, so a half-installed library
  fails builds with a connection too. Write each `.pom` after its `.jar`, record which files you add and when you are
  done, and in `activate()` remove what an unfinished install left. The Android Lint plugin does this.
  An older IDE refuses the write (`SecurityException`, as `ExtractResult.Failure` from `extract`). Floor `plugin.min_ide_version` at `YY.WW`.
- **added — Read and edit keyboard shortcuts** _(ADFA-7596)_ **[verified]**
  `IdeKeymapService` exposes the keymap that `docs/keybindings.md` documents.
  `getBindableTargets()` lists the commands (with their arguments as `KeymapParameter`s) and the
  actions registered so far, sorted by ID; the editor's actions appear once an editor screen has
  opened, and file-tree actions, which a key press cannot run, never appear. `getDefaultBindings()` returns the built-in bindings and `getUserKeymap()` the valid
  entries of the user's `keybindings.json` with its problems (`KeymapIssue`). Keys use the file's
  notation, such as `ctrl+shift+e`. `writeUserEntries(List<KeymapUserEntry>)` replaces the file and
  applies it at once; it writes nothing when an entry is invalid, returning the problems with
  `saved = false`, also returns `saved = false` when the written file cannot be read back (the
  defaults alone are then in effect), and drops entries of the old file that `getUserKeymap()` could not read. Reading
  needs no permission; writing needs the new `keymap.write` permission
  (`PluginPermission.KEYMAP_WRITE`) and throws `SecurityException` without it. Every call throws
  `IllegalStateException` on the main thread or when the IDE could not set up access to the keymap
  at startup. As with `debugger.endpoints`, the permission declares intent and cannot stop
  reflection. Floor `plugin.min_ide_version` at the release that ships this: an older IDE rejects
  the unknown `keymap.write` permission and refuses to install the plugin.
- **added — Render the project's SQL templates for the SQLite debugger** _(ADFA-7302)_ **[verified]**
  `SqlTemplateService.render(templatePath, variables, functions, timeoutMillis)` renders a Pebble template of the open
  project (a path relative to its root, ending in `.peb`, inside it once links are resolved) and returns the SQL, at
  most 4 Mi characters. It uses the engine and settings of Code on the Go's project templates: the `${{ }}`, `${% %}`
  and `${# #}` delimiters, strict variables and Pebble's newline trimming. One difference: autoescaping is off. Two
  filters quote what a template splices in: `sql_ident` (`"..."`) and `sql_literal` (`'...'`, a number as is but a
  negative one in parentheses, an integer in bare digits past 64 bits refused (a `BigDecimal` with a fraction or
  exponent, like a `Double`, is written as a REAL and can round as 0.1 does), a boolean as 1 or 0, null as `NULL`). Every render gets `project` (`name`, `path`) and
  `render_time` (ISO 8601, UTC); a caller may not pass those names. A variable may be a `java.util.function.Supplier`,
  read the first time the template uses it and never when it does not, and a `SqlTemplateFunction` runs each time the
  template calls it, with its arguments in order (a named argument fails the render). A function may not be named
  after Pebble's literals (`true`, `TRUE`, `false`, `FALSE`, `null`, `NULL`, `none`, `NONE`) or word operators (`and`,
  `or`, `not`, `is`, `contains`, `equals`), which a template cannot call, or after a filter this engine adds (`sql_ident`, `sql_literal`, `replace`, `join`, `split`). The render runs on a thread of its
  own under one time limit (at most `MAX_TIMEOUT_MILLIS`, 120 s); when it passes, the thread is interrupted (a function
  that ignores that keeps running). The limit starts once the service has read the template file and built the engine,
  so it bounds the render, not the whole call. A function that fails, or a template error, throws the checked
  `SqlTemplateException` with a message to show as it is. Pebble's `range` is limited to 100,000 values here (more fails
  the render), so is a string a template builds past 4 MiB (4,194,304 characters) or a list or map past 1,000,000
  entries (the render fails, naming the operation and the limit). A template reads a value's properties
  (`schema.entities`, `entry.key`, `list.size`) but calls no other method, and none with arguments: `l.addAll(l)` fails
  the render. That does not make a render safe: chaining filters in one
  expression (such as `base64encode` or `urlencode` repeated many times on a long string) or nesting a list in itself
  and printing or joining it can still run the app out of memory, so render only templates you trust. A `for` loop, a macro and an include end when the render is stopped. `listTemplates()` lists the
  project's `*.sql.peb` files, and `getRoomSchemas()` the schemas Room exported (`RoomSchema`: class name from the
  folder, version, identity hash, path, entities and views with Room's JSON keys, `indices`, `foreignKeys` and `views`
  present even where Room left them out). Both skip build output, `node_modules` and hidden folders, and folders more than 12 levels below the project root. Every call needs
  `debugger.endpoints` and throws `SecurityException` without it, and `IllegalStateException` on the main thread. Both
  lists stop at 2,000 entries (the first in their order; for the schemas, the host logs a warning when it stops there,
  or when it has read 4,000 candidate files or kept 32 Mi characters of schema files; past 50,000 candidate files the set is cut in walk order,
  then sorted, so the cut is not in that order). Floor `plugin.min_ide_version` at `YY.WW`.
- **breaking — A `ShellCommand` stops at its timeout or `cancel()`, with every process it started** _(ADFA-7178)_
  A timeout used to wait for the command to exit, and a stop killed only the command's own
  process, never its children. Each command now runs in a process group of its own, and a
  timeout, `cancel()` or `cancelAllCommands()` stops the whole group, and any group in its session
  that a child moved to, as GNU `timeout` does: SIGTERM, then SIGKILL 250 ms later.
  `await()` returns within a second of the timeout. A stopped command frees its slot, and
  `await()` returns, once the group has stopped, so after a `cancel()` too it can take up to
  about 750 ms.
  On Android 11, whose `setsid` always forks, the IDE uses the Terminal's `setsid` instead, if that
  one runs commands in place. The IDE checks which `setsid` to use on a thread of its own, starting
  with the first shell command, so a command never waits for the check and the check never counts
  against its timeout. Until the check has an answer, commands get no group of their own: a stop
  leaves their children running, as before. The Terminal's `setsid` is checked once it is
  installed, and a check that timed out or failed to run, as on a busy device, is tried again, up to
  three times.
  A command that exits on its own is never reported as timed out. If a background child still
  holds its output 500 ms after the command exits, the child is stopped, and `await()` returns
  within about 1.5 s of the exit. A command that exits before the IDE starts reading its output
  is the exception: Java drains and closes the output as it exits, so such a child is not seen.
  A child whose output goes elsewhere (`server >log 2>&1 &`) is left running, as is a process
  that calls `setsid` itself.

### 26.51 — 2026-12-14
- **breaking — The plugin API moves to `org.appdevforall.codeonthego.plugins`** _(ADFA-174)_ **[verified]**
  Every type in `com.itsaky.androidide.plugins` and its subpackages (`ai`, `ai.prompt`,
  `ai.ui`, `api`, `base`, `extensions`, `net`, `security`, `services`, `templates`) moves to
  the same name under `org.appdevforall.codeonthego.plugins`, for example
  `com.itsaky.androidide.plugins.IPlugin` becomes `org.appdevforall.codeonthego.plugins.IPlugin`.
  Type names, members and signatures do not change: the ABI dump is identical apart from the
  package. The build tooling moves with it:
  - Gradle plugin id: `com.itsaky.androidide.plugins.build` becomes
    `org.appdevforall.codeonthego.plugins.build`.
  - Library coordinate: `com.itsaky.androidide:plugin-api` becomes
    `org.appdevforall.codeonthego:plugin-api`.
  - `IdeUIService.ACTION_OPEN_PLUGIN_SCREEN` is now
    `"org.appdevforall.codeonthego.plugins.OPEN_PLUGIN_SCREEN"`. Code that uses the constant
    only needs a recompile; code that spells out the old string must change it.

  **What breaks:** a plugin built for an earlier IDE refers to classes that no longer exist and
  fails to load on this IDE, and a plugin built for this IDE fails to load on an earlier one.
  There is no compatibility shim, so every plugin needs a rebuild.

  **What to do:**
  1. In imports, ProGuard rules and the `plugins { id(...) }` block, replace the
     `com.itsaky.androidide.plugins` prefix with `org.appdevforall.codeonthego.plugins`.
     Your plugin's own package does not have to change, even if it sits under
     `com.itsaky.androidide.plugins`. In that case, keep the old `-keep ... com.itsaky.androidide.plugins.**`
     rule and add an `org.appdevforall.codeonthego.plugins.**` rule next to it, because
     the old rule is what keeps your own classes.
  2. Rebuild against the new `plugin-api.jar` and `gradle-plugin.jar`.
  3. Set `plugin.min_ide_version` to this release, and increment the plugin's MAJOR version.

  Unchanged: the manifest `plugin.*` meta-data keys, permission keys, the `.cgp` format, and
  `ServiceRegistry` lookups (they go by class, so a recompile fixes them). The IDE's own
  modules that some plugins compile against outside the API (`common`, `eventbus-events`,
  `idetooltips`) are renamed in the same change. For example,
  `com.itsaky.androidide.eventbus.events` becomes `org.appdevforall.codeonthego.eventbus.events`,
  so a plugin that imports them must be updated and rebuilt the same way.

### 26.49 — 2026-12-01
- **added — Show the IDE's own documentation from a plugin** _(ADFA-7134)_
  `IdeTooltipService.showTooltip(anchorView, category, tag)` now reads the IDE's documentation
  when `category` is `ide`, `java`, `kotlin` or `xml`, for example
  `showTooltip(view, "java", "android.widget.TextView")`. Before, every category was replaced
  with the plugin's own, so those calls found nothing. Any other category still reads the
  plugin's own entries, so a plugin that passes its own category under another spelling is
  unaffected. Floor `plugin.min_ide_version` at `26.49` to rely on it.
- **added — Find the SQLite debugger of the open project's apps** _(ADFA-7139)_ **[verified]**
  `DebuggerEndpointService.getEndpoints()` returns an unmodifiable `List<DebuggerEndpoint>`, one per app of the open
  project that has reported to the IDE: `applicationId`, `port` (on `127.0.0.1`), `token` (the bearer
  token the server requires) and `updatedAtMillis`. The list is empty, never null, when no project is
  open in the editor (the home screen, even right after a project was closed) or no app has reported. Port and token change every time the app starts, so call again after a
  refused connection or a 401/403. An app that was uninstalled is left out, but one whose process died stays
  listed until it reports again (`updatedAtMillis` is when it last reported). The call reads the IDE's database: use a background thread. It needs
  the new `debugger.endpoints` permission (`PluginPermission.DEBUGGER_ENDPOINTS`) and throws
  `SecurityException` without it. The token is the server's only credential, so a plugin holding the
  permission can query the databases of the open project's apps (read-only in this version; a later
  version may allow writes). The call throws `IllegalStateException` on the main thread, when the database
  cannot be read, or when the IDE could not set up access to the endpoints at startup (neither failure is
  reported as an empty list). Once the plugin is disabled
  or unloaded, a call throws `java.util.concurrent.CancellationException` until it is enabled again, as
  `IdeTerminalService` calls do. The method declares `InterruptedException`, thrown with the thread's
  interrupt status set again when the caller is interrupted during the read. Plugins run in Code on the
  Go's process, so the permission declares intent and cannot stop reflection, as with `IdeLogService`
  below, and does not stop a plugin from taking another plugin's service from
  `PluginManager.getInstance().getLoadedPlugin(id).context.services` or `PluginFragmentHelper.getServiceRegistry`
  (tracked in ADFA-7194). Floor `plugin.min_ide_version`
  at `26.49`: an IDE of 26.48 or older rejects the unknown `debugger.endpoints` permission when it
  validates the manifest, so it refuses to install a plugin that declares it.

### 26.48 — 2026-11-23
- **added — Hear the editor open and close a project, and save a file** _(ADFA-3570)_ **[verified]**
  `IdeProjectService.addProjectLifecycleListener(ProjectLifecycleListener)` calls
  `onProjectOpened(projectDir)` when the editor starts opening a project (its sync does not wait
  for listeners), and
  `onProjectClosed(projectDir)` when it closes one; a re-sync is not another open, and switching
  projects reports the close first. `IdeEditorService.addFileSaveListener(FileSaveListener)` calls
  `onFileSaved(file)` after each file the editor writes, whoever asked for the save. Both need
  `filesystem.read`. Calls arrive in order on one background thread shared by every plugin, so
  return quickly. The IDE drops the listeners when the plugin is disabled or unloads, so register
  them from `activate()`. A listener added while a project is open hears `onProjectOpened` for it
  first. Paths are canonical, except one the IDE cannot resolve (`getCanonicalFile()` fails),
  which is absolute instead. Floor `plugin.min_ide_version` at `26.48` to use them.

### 26.47 — 2026-11-17
- **breaking — JavaScript highlighting and the IDE's grammar names are the IDE's** _(ADFA-7084)_
  The IDE now highlights `js`, `mjs`, `cjs` and `jsx` itself. A `LanguageDefinition` can still
  claim them, but only with a language server: its grammar is ignored for them, and its server
  gives completion and diagnostics. Without a server the claim is refused with a log warning,
  and a definition left with no extension is not installed. Java, Kotlin, XML and the IDE's
  other types stay closed to plugins, server or not. A plugin grammar can no longer be named
  `java`, `javascript`, `json`, `kotlin`, `log` or `xml`, the IDE's own grammars; before, that
  failed only when the IDE had loaded its grammar first. No published plugin is affected (in
  appdevforall/addons only Python-Tools contributes a language, for `py`). JS-Tools, unpublished
  (addons branch `feat/js-tools`), claims these extensions with its `javascript` grammar and a
  server: it keeps its server and needs no change. A plugin that wants its own JavaScript grammar
  used claims another extension, and builds the grammar to export `tree_sitter_<name>` under a
  name of its own.

### 26.44 — 2026-10-27
- **tooling — Interface bodies are Java default methods again** _(ADFA-6560)_ **[verified]**
  Since ADFA-4058 (May 2026) pinned `languageVersion`, `plugin-api` compiled each Kotlin interface
  body as an abstract method plus a `DefaultImpls` static. Plugins built against an earlier
  `plugin-api` call the interface method itself, so they failed with `AbstractMethodError` (the
  April Keystore Generator left the editor blank on `UIExtension.getToolbarActions()`), and their
  calls to `IdeArchiveService.extract` and `IdeCommandService.executeCommand` that omit a defaulted
  argument failed with `NoSuchMethodError`. `plugin-api` now sets `jvmDefault = ENABLE`: each body
  is a Java default method, the `$default` helpers are back on the interfaces, and `DefaultImpls`
  stays for plugins built since May. A plugin that implements an interface now inherits the body
  of a method added after it was built instead of failing with `AbstractMethodError`.

  A plugin built against this `plugin-api` calls those bodies, and the `$default` helpers, on the
  interface, and an IDE built between ADFA-4058 and 26.43 has neither: there, any interface method
  the plugin does not override fails with `AbstractMethodError`, and a call that omits a defaulted
  argument of an interface method (such as `IdeArchiveService.extract` or
  `IdeCommandService.executeCommand`) fails with `NoSuchMethodError`. Only the plugin can avoid
  that on such an IDE: override every method of the interfaces you implement, and pass every
  argument when you call an interface method. Floor `plugin.min_ide_version` at `26.44` as well,
  to record the need; the IDE does not check it (see "How to use this").

### 26.43 — 2026-10-20
- **added — Tell whether a server is on this device, the local network or the internet** _(ADFA-6536)_ **[verified]**
  `net.ServerUrl.parse(url)` returns `ServerUrlParseResult.Valid(url)` or `Invalid(reason)`, where
  `Invalid.Reason` is `BLANK`, `MALFORMED`, `UNSUPPORTED_SCHEME` or `NO_HOST` (more may be added). A
  `ServerUrl` has `scheme` (`HTTP`/`HTTPS`, each with its URL `id` and `isEncrypted`), `host`, `port`, `isCleartext` and a `NetworkLocality`:
  `LOOPBACK` (`localhost`, `127.0.0.0/8`, `::1`, `0.0.0.0`, `::`), `PRIVATE_NETWORK` (RFC 1918, link-local, IPv6
  unique-local, `.local` and dotless names) or `PUBLIC`. It reads the URL as typed and never resolves
  a name, so it is safe on the main thread. It only classifies; each plugin decides what it allows
  for each locality. Floor `plugin.min_ide_version` at `26.43` to use it.
- **added — Start Quick Build and get its result** _(ADFA-6493)_ **[verified]**
  `IdeBuildService.getQuickBuildAvailability()` returns `QuickBuildAvailability.Available`, or
  `Unavailable(reason, message)` with a `QuickBuildUnavailableReason`: `EXPERIMENTS_DISABLED`,
  `NO_PROJECT`, `PROJECT_SYNCING`, `PLUGIN_PROJECT`, `NO_APP_MODULE`, `RELEASE_VARIANT`, or
  `NOT_SUPPORTED` from a host without Quick Build. `startQuickBuild()` runs the same tap as the
  toolbar button: it saves open files, asks the user before replacing an app installed under the
  project's application ID, and shows in the toolbar and Build Output as usual. It completes once
  with a `QuickBuildResult`: `Reloaded(durationMillis, restarted)`, `UpToDate` (nothing to build),
  `AppNotRunning(message)`, `Failed(reason, output)`, `Refused(reason)` (unavailable, another build
  or Quick Build running, no editor in the foreground), `Declined` (the user kept the installed app),
  or `Cancelled`. `cancelQuickBuild()` asks a running Quick Build to stop like the stop icon, or
  drops a plugin's start still saving or asking the user; the start's future reports what actually
  happened, usually `Cancelled`. It needs `system.commands`. `getQuickBuildStatus()` returns a `QuickBuildState`: `READY`, `BUILDING`,
  `FULL_BUILD_NEXT`, `RECONNECTING`, `ERROR`, or `UNAVAILABLE`. Floor `plugin.min_ide_version` at
  `26.43`: an older IDE has none of these methods or classes.
- **added — Context window and typed failures for LLM backends** _(ADFA-6493)_ **[verified]**
  `LlmInferenceService.ContextWindowReportingBackend.getContextWindowTokens()` lets a backend report
  the tokens one request may hold (for a local model, the context actually allocated), or 0 while
  unknown; a consumer asks with `instanceof`. `FailureKind` (`OTHER`, `CONTEXT_TOO_LONG`) says why a
  generation failed without matching its user-facing wording: `LlmResponse.failure(error, kind)`, a
  constructor taking `failureKind` for a failure that keeps its partial text and token count, and
  `LlmResponse.failureKind` (null on success, `OTHER` when the backend did not say), and a default
  `onError(error, kind)` that falls back to `onError(error)`, so consumers built before it still hear
  every failure. It lives on a new `ErrorCallback` that `StreamCallback` and `ToolStreamCallback`
  both extend, so one class can still implement both. Floor
  `plugin.min_ide_version` at `26.43` to call or implement any of them.

### 26.42 — 2026-10-13
- **added — Terminal readiness and visible terminal commands** _(ADFA-6373, ADFA-6385)_ **[verified]**
  `IdeTerminalService.isTerminalReady()` reports whether the terminal environment is installed
  and bash runs; it needs no permission. `runInTerminal(command, workingDirectory, waitMillis)`
  runs the command with bash in the visible Terminal, in an idle session of the plugin; a new
  session opens only while the plugin's others are busy, up to 3. Each command runs in its own
  bash process, so `cd` and `export` do not carry over; it starts from the session's login shell,
  so it sees the user's profile and anything the user exported there. It returns
  `TerminalCommandResult.Completed(exitCode, output)` with that command's output, `Running(commandId,
  sessionName, output)` when the command is still running after `waitMillis` (default 30 s; it keeps running), or
  `NotStarted(reason)` (environment missing, IDE not in the foreground, all 3 sessions busy, naming them).
  Cancelling the caller, or unloading the plugin, interrupts the command with Ctrl-C and ends its
  session if it has not exited a few seconds later. A session where the user started a program of
  their own is busy. `readCommand(commandId)` returns that command, `Running` or `Completed`, even
  after another command reuses its session; null for an id that is not the plugin's, or a command
  that exited before the plugin's last 8 others did. `stopCommand(commandId, waitMillis)` interrupts
  that command with Ctrl-C and returns its state as `readCommand` does after waiting up to
  `waitMillis` for it to exit; it never touches a later command in the same session. All three need `system.commands`;
  the working directory must lie inside the project. Floor `plugin.min_ide_version` at `26.42`:
  an older IDE has no `IdeTerminalService` class, so referencing it fails to load.
- **added — Run Gradle tasks with arguments, get a structured result, cancel** _(ADFA-6373)_ **[verified]**
  `IdeBuildService.executeTasks(tasks: List<String>, arguments: List<String>)` runs on the
  IDE's tooling server, so `--tests`, `-P` and `--info` work and the output reaches the Build
  Output pane (read it with `getBuildOutput()`). It completes with a `GradleTaskResult`:
  `Success`, `Failed(reason)`, `Refused(reason)` when the build never started (another build
  running, tooling server down, a task name starting with `-`), or `Cancelled`.
  `IdeBuildService.cancelBuild()` cancels the running build, whoever started it. Non-empty
  `arguments` and `cancelBuild()` need `system.commands` and throw `SecurityException` without
  it. While the build runs, a sync or build the user starts is refused. Floor
  `plugin.min_ide_version` at `26.42`: an older IDE has neither method.
- **added — List the project's Gradle tasks** _(ADFA-6373)_ **[verified]**
  `IdeBuildService.getTasks()` returns the open project's tasks, root project and modules alike,
  as `GradleTaskInfo(path, name, projectPath, group, description)`. It reflects the last sync:
  empty before one or with no project open, and a task added since appears after the next.
  Needs no permission. Floor `plugin.min_ide_version` at `26.42`: an older IDE has no such
  method or class.
- **breaking — `IdeBuildService.executeTasks(vararg String)` needs at least one task** _(ADFA-6373)_
  With no tasks it used to run the project's default tasks; it now completes with `false`
  without building. Name the tasks to run. A task name starting with `-` still completes with
  `false`, now without starting a build.
- **breaking — `CommandSpec.GradleTask` runs on the tooling server** _(ADFA-6373)_
  It used to start `./gradlew` as a separate process: a second Gradle daemon on the device,
  with output that never reached the Build Output pane. It now runs like `executeTasks` above.
  Output arrives in one batch of `StdOut` lines when the build ends instead of streaming; the
  exit code is 0 on success and 1 on a failed build; a refused build fails with exit code -1
  and the reason in `CommandResult.Failure.error`. No source change is needed. A plugin that
  ran a Gradle task while another build was running now gets that refusal instead of a
  second build, and while its task runs, a sync or build the user starts is refused: keep
  `timeoutMs` no longer than the task needs. A cancel or timeout completes once Gradle stops.
- **breaking — `CommandSpec.ShellCommand.workingDirectory` needs an open project** _(ADFA-6373)_
  With no project open, a `workingDirectory` used to be accepted unchecked; `executeCommand` now
  throws `SecurityException`, as it does for one outside the project. Pass null to run in the
  default directory.

### 26.41 — 2026-10-06
- **added — Plugin languages: tree-sitter highlighting and a language server** _(ADFA-4851)_ **[verified]**
  A plugin implementing `LanguageExtension` returns `LanguageDefinition`s, each claiming file
  extensions and optionally carrying a `TreeSitterGrammar` and a `LanguageServerDefinition`.
  The grammar is `lib/<abi>/libtree-sitter-<name>.so` exporting `tree_sitter_<name>`, built
  at tree-sitter language ABI 13 or 14, with `highlights.scm` (and optionally `locals`,
  `blocks`, `brackets`, `indents`) under `queriesAssetPath` in the plugin's assets. Captures
  use the standard names (`keyword`, `string`, `function`, `type`, ...); every colour scheme
  maps them through its `generic.json`. The server is any stdio LSP process: a bare command
  name resolves against the Termux `bin` directory, and it runs with the Termux environment
  plus `environment`. A grammar needs `native.code`; a server needs `system.commands`.
  Extensions the IDE already handles (`java`, `kt`, `kts`, `xml`, `json`, `log`, `gradle`,
  C/C++) cannot be claimed. Purely additive. Floor `plugin.min_ide_version` at `26.41`: an
  older IDE cannot load a plugin class that implements `LanguageExtension`.
- **added — No cap on sidebar items** _(ADFA-4977)_
  The sidebar held 12 items: the IDE's seven plus the slots plugins declared with
  `plugin.sidebar_items`. A plugin declaring more than the free slots failed to load, and
  plugins loaded before the editor counted its own items could overfill the sidebar and
  crash the IDE at launch. The sidebar now scrolls, so every declared item is shown.
  `IdeSidebarService.getMaxSidebarItems()` and `getAvailableSidebarSlots()` return
  `Int.MAX_VALUE`, and `canAddSidebarItems()` returns `true`. A plugin still returns no
  more items than it declares. Floor `plugin.min_ide_version` at `26.41` if the plugin
  declares more than 5 items, the slots an older IDE leaves free.
- **added — Tool-source groups and health, backend model names, and change listeners** _(ADFA-6278)_ **[verified]**
  A consumer such as the agent's chat screen could not tell which tools the agent has, whether
  they work, or which model will answer, and was never told when any of that changed.
  `ToolSourceRegistry.CONTRACT_VERSION` is now `2`.
  - `ToolSourceRegistry.GroupedToolSource` (new interface, extends `ToolSource`):
    `getToolGroups()` splits one source into `ToolSourceRegistry.ToolGroup`s (`getId`,
    `getDisplayName`, `getToolNames`, `getStatus`, `getStatusMessage`) — one per MCP server,
    say. A group may name no tools, which is how an unreachable server keeps its place.
  - `ToolSourceRegistry.StatusReportingToolSource` (new interface, extends `ToolSource`):
    `getStatus()` and `getStatusMessage()` report health as a `CapabilityStatus`:
    `AVAILABLE`, `CONNECTING` or `DEGRADED`. Both must be cheap and non-blocking, because
    consumers call them on the UI thread. A provider reports a change with
    `ToolSourceRegistry.notifyToolSourceStatusChanged`. The enum may grow; handle an unknown
    constant as `DEGRADED`. A source that does not implement it reads as `AVAILABLE`.
  - `ToolSourceRegistry.addToolSourceListener` / `removeToolSourceListener` take a
    `ToolSourceListener`. `onToolSourcesChanged` is told the provider id on register,
    unregister and `notifyToolsChanged`; `onToolSourceStatusChanged` on
    `notifyToolSourceStatusChanged`, so a status change need not re-read the tool list. It
    defaults to `onToolSourcesChanged`.
  - `LlmInferenceService.ActiveModelReportingBackend` (new interface, extends `LlmBackend`):
    `getActiveModelName()` names the model a backend will answer with. It is not called
    `getModelName` because the Gemini and OpenAI backends already declare a private
    `getModelName()`. A backend that does not implement it names no model.
  - `LlmInferenceService.StatusReportingBackend` (new interface, extends `LlmBackend`):
    `getStatus()` and `getStatusMessage()` report whether the backend can answer right now as
    the same `CapabilityStatus`. A backend
    that does not implement it reads as `AVAILABLE`. `isAvailable()` still means only "set up"; a
    configured OpenAI-compatible server that is not running is `DEGRADED`. Same cheap,
    non-blocking rule and unknown-constant reading as for a tool source.
  - `com.itsaky.androidide.plugins.services.CapabilityStatus` (new top-level enum) is the one
    status both contracts return, so a consumer showing backends and tool sources side by side
    maps one vocabulary, not two identical enums.
  - `com.itsaky.androidide.plugins.ai.LlmBackendRegistration` keeps a backend plugin's
    `LlmBackend` registered with the router: `start(backend)` from `activate`, `stop()` from
    `deactivate` and `dispose`. It re-registers when AI Core restarts, and calls
    `notifyBackendChanged` when one of the `watchedKeys` in the plugin's settings changes, so
    backend plugins stop carrying their own copy of that wiring.
  - `LlmInferenceService.addBackendChangeListener` / `removeBackendChangeListener` take a
    `BackendChangeListener`, which is told the backend id on register, unregister, a change
    in the user's selection, and `LlmInferenceService.notifyBackendChanged`. A backend calls
    that when its availability or model changes.
  - `LlmInferenceService.EmbeddingModelSelectable` (new interface, extends `EmbeddingBackend`)
    lets a screen outside the backend's plugin list (`listEmbeddingModels()`) and change
    (`setEmbeddingModelId`) the embedding model; the backend still stores the choice and calls
    `notifyBackendChanged`. `EmbeddingBackend.getEmbeddingDimensions()` is now constant per
    model rather than per backend instance.

  Listeners are called synchronously on the changing thread, outside the implementation's
  lock. An exception a listener throws is contained.

  Status, model name and groups are new interfaces rather than defaults on `ToolSource` and
  `LlmBackend`, per the "prefer a new interface" rule in [plugin-api.md](plugin-api.md): a
  default named `getStatusMessage`, `getActiveModelName` or `getToolGroups` could be taken for
  an unrelated method a plugin already declares. `LlmBackend` and `ToolSource` gain no
  members, and the ABI dump diff is additions only, so a plugin built against 26.40 loads
  unchanged.

  The registry and service defaults do nothing, and ai-core supplies the real behaviour. On an
  ai-core built before this change, listeners are accepted and never called. Floor
  `plugin.min_ide_version` at `26.41` to rely on the new members.

- **added — The AI prompt config engine and settings-pane helpers** _(ADFA-6281)_ **[verified]**
  Every AI plugin carried its own copy of the code that reads and renders its prompt
  config, and the credential screens their own copy of the reveal toggle and pane
  styling, so a fix had to be repeated per plugin and a missed copy made the plugins
  drift. The host now ships one copy.
  `com.itsaky.androidide.plugins.ai.prompt`: `PromptTemplateEngine` and `PromptText`
  (the `{{NAME}}` / `{{#NAME}}` / `{{^NAME}}` renderer; names may be in any case and hold
  dots, e.g. `{{fileName}}` or `{{item.name}}`, `{{{{` writes a literal `{{`, and config text keeps its whitespace as YAML
  parsed it); `PromptConfigLoader.load(source,
  parser)`, which reads `agent.yml` and its `include` list off the main thread;
  `PromptConfigDocument` and `PromptConfigObject`, the strict key-by-key reader a parser
  maps the merged YAML through; `PromptConfigSource` / `AssetPromptConfigSource`;
  `PromptConfigException`; and `PromptConfigStore<T>`, the per-activation cache, behind
  `PromptConfigProvider<T>`. Loader and store are generic over the plugin's config type:
  a plugin supplies only a `PromptConfigParser<T>` and keeps one store, e.g.
  `val shared = PromptConfigStore(MyParser)`, and calls `shared.reload(source, onLoaded, onFailed)`
  from `activate()` and `shared.clear()` from `deactivate()`. The YAML library (snakeyaml-engine 2.10)
  is on the host side, so a plugin using the loader no longer bundles it.
  `com.itsaky.androidide.plugins.ai.ui`: `SecretRevealController`, whose two states are
  each a `RevealToggle` (icon and content description), and
  `View.applyPaneStyling(PaneStyle, outlinedButtonIds)`, with `PaneStyle` grouping a
  `ButtonColors` per emphasis and a `FieldColors`. Both take the plugin's own resource ids
  rather than shipping any: they resolve against the view's context, which carries the
  plugin's resources, not the host's.
  Additive to the ABI (185 added lines in the dump, none removed), but no longer unused:
  AI-Core and the Gemini, Local and OpenAI agents now load and render their prompt config
  through `ai.prompt` and drop their private copies, and the Gemini, OpenAI and MCP
  settings screens use `ai.ui`. `LlmInferenceService.WebSearchBackend` (`canSearchWeb()`)
  lets a backend say whether a `web_search` request would be searched now; ai-core forces
  and offers its `web_search` tool only when it does. The `extraParams` keys both sides
  read are defined once, as `WebSearchBackend.EXTRA_PARAM_WEB_SEARCH` and
  `ToolCallingBackend.EXTRA_PARAM_REQUIRED_TOOL`. Floor
  `plugin.min_ide_version` at `26.41` to use any of it; an older IDE has none of these
  classes, and the plugin fails with `NoClassDefFoundError` on first use.
- **added — Read-only App Logs and IDE Logs** _(ADFA-6267)_ **[verified]**
  Plugins could read build output (`IdeBuildService.getBuildOutput()`) but not the App Logs
  or IDE Logs tabs, so an agent diagnosing a runtime crash had to ask the user to paste them.
  `IdeLogService.readLogs(LogSource, LogQuery): LogReadResult` returns the newest lines of
  either tab (`LogSource.APP` / `LogSource.IDE`), oldest first, as `LogEntry(level, text)`.
  `LogQuery` filters as the tab's filter bar does: `levels` (empty = all; a line with no
  known level always passes), `text` (case-insensitive substring of the rendered line, tag
  included), and `maxLines` (default 200, clamped to `1..1000`). A result is also capped at
  `LogQuery.MAX_CHARS` (131072 UTF-16 chars of line content, terminators not counted),
  dropping the oldest lines first; `truncated` says whether either bound left matching
  lines out, or cut the text of a single line longer than the cap. With no editor open or no log yet, the read returns
  `LogReadResult.EMPTY`, never a throw. The service has no clear or write method, and needs
  no permission: plugins run in-process under the IDE's uid, so a gate would disclose log
  access, not enforce it. Purely additive (the ABI dump diff is additions only). Floor
  `plugin.min_ide_version` at `26.41` to use it; an older IDE has no such service.

### 26.40 — 2026-09-29
- **added — An embedding capability a backend can declare** _(ADFA-6053)_ **[verified]**
  A backend that has an embedding model can now say so. The only embedding entry point
  before this was `LlmInferenceService.getEmbeddings(String, String)`, which addresses a
  backend by id and hands back a bare `float[]`: the caller learns neither which model
  produced the vector nor how long it is, and pays one round trip per text. Indexing a
  project is thousands of chunks, so that is thousands of requests, and a stored vector
  carries no provenance — swapping the model behind a backend silently degrades every
  vector already on disk instead of invalidating it.
  `LlmInferenceService.EmbeddingBackend extends LlmBackend` is an optional capability
  interface, like `ToolCallingBackend` and `HistoryCapableBackend`: implement it and the
  consumer finds it with `instanceof`, there is no flag to set. It declares
  `embed(List<String>)` returning `CompletableFuture<List<float[]>>` index-aligned with
  the input, `getEmbeddingDimensions()`, and `getEmbeddingModelId()` — the model's
  identity, not the backend's, because two models of equal width are mutually
  incomparable and a width check alone cannot detect a swap.
  The batch either completes whole or fails whole; it never yields a short list, a list
  padded with nulls, or a placeholder vector, so a caller can never store a partially-real
  batch. `embed` must not block the calling thread and must be safe for concurrent calls
  (indexing and a user's query can be in flight at once), and it snapshots the caller's
  list before returning, so a caller may reuse or clear its own list as soon as the call
  comes back; the caller owns the returned list and arrays outright. It reports every failure by
  completing the future exceptionally and throws synchronously only for a caller's own
  mistake — `NullPointerException` for a null argument or element, `IllegalArgumentException`
  for an empty list. The static `EmbeddingBackend.requireValidBatch(List<String>)` does
  those checks and returns the snapshot, so a backend calls it first in `embed`.
  Purely additive: a new interface with three new methods and one static helper, nothing
  existing changed (the ABI dump diff is seven added lines and no removals), so an already-built `.cgp` keeps
  loading and running against the refreshed jar. `getEmbeddings(String, String)` stays —
  the Vector-Search plugin is a live caller. Floor `plugin.min_ide_version` at `26.40` if
  you implement or consume `EmbeddingBackend`; an older IDE has no such type, and a
  consumer's `instanceof` against it there fails to resolve the class.
- **added — `SnippetContribution.language` accepts `kotlin`** _(ADFA-6189)_
  The host keys Kotlin snippets under `kt`, so a contribution declaring `kotlin` registered
  under a language nothing looks up and never appeared in a `.kt` file. The id is now
  lower-cased and `kotlin` is aliased to `kt`; `java`, `kt` and `xml` are unchanged.
  Accepted ids are `java`, `kt` (or `kotlin`) and `xml` — anything else registers but is
  never queried.

### 26.37 — 2026-09-08
- **added — Build provenance in every `.cgp`** _(ADFA-5394)_ **[verified]**
  A plugin artifact now records the commit it was built from, so a crash report or a
  support question can be traced back to source. Nothing in the pipeline carried a git
  revision before, and the autogenerated version was stamped from the wall clock, so two
  builds of one commit produced two different artifacts.
  Two new manifest placeholders, `${pluginVcsRevision}` and `${pluginBuildTimestamp}`,
  feed the `plugin.vcs_revision` and `plugin.build_timestamp` `meta-data` entries; the
  builder also writes `assets/cgp-build.properties` into the archive before signing, and
  the IDE shows both in the plugin details dialog and in the `active_plugins` context of
  every crash report. `PluginMetadata` gains `vcsRevision` and `buildTimestamp`, both
  nullable — a `.cgp` built before this change carries neither.
  Adding the two `meta-data` entries requires a builder jar from 26.36 or later: a
  manifest that references a placeholder the builder does not define fails the manifest
  merger outright. Existing manifests are unaffected, and both placeholders are always
  populated (`unknown` when nothing resolved), so referencing them can never fail on a
  new-enough builder.
  The autogenerated version keeps its shape; the revision is deliberately not folded into
  it, because the plugin list truncates a version past its third dot-segment. Opt in with
  `pluginBuilder { includeRevisionInVersion = true }` if you want it there anyway. See
  [PLUGIN_AUTHORING.md](PLUGIN_AUTHORING.md#provenance) for `revision_source`, the
  `+dirty` marker, and how to state a revision for a source-archive distribution.

- **breaking — `PluginMetadata.copy` gained two parameters** _(ADFA-5394)_ **[verified]**
  The two new fields are trailing and defaulted, so this is *Kotlin*-source-compatible:
  reading `metadata.version` or destructuring keeps working, and nothing needs editing.
  The constructor is safe on the binary ABI as well -- it carries `@JvmOverloads`, so the
  old 10-parameter `<init>` survives and a *Java* caller that constructs a
  `PluginMetadata` needs no source change.
  `copy` is the exception: it gained parameters rather than an overload, 10 to 12, so a
  plugin that *copies* a `PluginMetadata` and was compiled against an older `plugin-api`
  throws `NoSuchMethodError` there until it is recompiled, and a *Java* caller has to pass
  `vcsRevision` and `buildTimestamp` explicitly -- `null` for both reproduces the previous
  behaviour -- which is a source change, not just a recompile. `@JvmOverloads` also does
  not restore the synthetic default-argument constructor, so a *Kotlin* plugin that
  constructed a `PluginMetadata` while omitting a defaulted argument needs the recompile
  too. No plugin in `plugin-examples` is affected either way; plugins receive metadata
  rather than build it.
- **added — Dialogs and toasts from a floating window** _(ADFA-4500)_
  Show a dialog or a toast from a plugin tab the user has undocked into a floating
  window. An undocked fragment runs against a window context created for
  `TYPE_APPLICATION_OVERLAY`, and the platform requires every window added through it
  to carry that same type. A `Dialog` builds a `TYPE_APPLICATION` window and a `Toast`
  a `TYPE_TOAST` one, so both `AlertDialog.Builder(requireContext()).show()` and
  `Toast.makeText(requireContext(), ...)` throw `IllegalArgumentException` once the tab
  is floating — the toast after any work preceding it has already run.
  `PluginWindows.showDialog(Dialog)` applies the window type the dialog's context
  requires and shows it (`prepareDialog` does so without showing; build the dialog with
  `create()` rather than showing it from its builder).
  `PluginWindows.showToast(Context, CharSequence, Int)` posts the toast against the
  application context, which imposes no window type. Both keep the ordinary
  activity-backed behaviour while the plugin is docked, so one call site is correct in
  either state. Neither can be applied by the IDE
  on a plugin's behalf: `Window` has no theme attribute for its type, and a toast is
  posted by the system against whatever context built it.

### 26.36 — 2026-09-01
- **added — File-targeted editor save** _(ADFA-5259)_
  Save a named file's open buffer and find out whether the bytes actually landed.
  `saveCurrentFile` follows whichever tab the user has focused and returns as soon
  as a save is dispatched, so a plugin that edits one file and then persists it can
  save a different file, or read the file back before the write finishes.
  `IdeEditorService.saveFile(File): Boolean` (`suspend`, `default` returning
  `false`) resolves the editor by file, suspends until the write completes, and
  reports the on-disk outcome — `true` also when the buffer was already clean,
  `false` when the file has no open editor or the write failed. Throws
  `SecurityException` on an authorization failure (no `FILESYSTEM_WRITE`, or a path
  outside the plugin's allowed roots), as the other write methods do. Await it from
  a coroutine; a `runBlocking` bridge on the main thread deadlocks.

  Because an older IDE's `IdeEditorService` has no `saveFile` at all, calling it
  there fails with `NoSuchMethodError` at the call site — floor
  `plugin.min_ide_version` at `26.36` if you call it. Until 26.44 the Kotlin
  `default` body was not a Java default method: `plugin-api` set no `-Xjvm-default`,
  so the compiler emitted an abstract interface method plus a `DefaultImpls` static
  (both visible in the ABI dump). It therefore rescued neither a caller nor an
  implementer compiled against an older `plugin-api` — the latter got
  `AbstractMethodError`. Only the host's own implementers benefited, and they are
  recompiled with it. Since 26.44 the body is a Java default method (see that
  entry); it still does nothing for a caller on an IDE without `saveFile`.

- **added — Keystore-backed secret storage for plugins** _(ADFA-5269)_ **[verified]**
  A plugin that stores a credential can encrypt it with AES/GCM under a hardware-backed
  Android Keystore key instead of carrying its own copy of the cipher. Three AI plugins
  had already grown near-identical copies that were starting to diverge (only one zeroed
  its plaintext buffers, only one told "no secret stored" apart from "stored but no longer
  decryptable"), and the host's own `git-core/CryptoManager` is a fourth. Duplicating the
  source into each `.cgp` would not fix that: `compileOnly` against the host means one
  implementation in the process, loaded by the host's class loader.
  `KeystoreSecretStore(alias)` (`encrypt`, `decrypt`, `write`, `readAndMigrate`) and
  `KeystoreSecretStore.Stored` / `.Absent` / `.Value` / `.Unreadable` / `.Unavailable`. The
  `enc:v1:` marker it writes is deliberately **not** part of the surface: the on-disk format
  is the store's business, both formats are handled for the caller, and keeping it private is
  what leaves room for an `enc:v2:` later.
  Additions to the **class** are additive, because a plugin instantiates it rather than
  implementing it. `Stored` is the exception, and the one part of this entry that cannot grow
  quietly: it is a public **sealed** interface, so a fifth case makes every plugin's exhaustive
  `when` fail to compile, and a `.cgp` already built against four throws
  `NoWhenBranchMatchedException` at runtime. Any new `Stored` case needs a `breaking` row —
  including the `enc:v2:` state the paragraph above leaves room for, if it ever surfaces.
  `encrypt` throws `GeneralSecurityException` and nothing else: whatever the Keystore actually
  raises (`IOException` from `KeyStore.load`, the unchecked `ProviderException` from keygen) is
  wrapped in one, so catching the documented type is enough — an unwrapped throwable here
  reaches the host's crash handler as an IDE crash, not your plugin's error path.
  `readAndMigrate` keeps a lost key (`Unreadable` — ask the user for the secret again) apart
  from a Keystore that would not answer (`Unavailable` — retry), so a transient failure does
  not cost the user a credential that is still perfectly readable. That split covers the cipher
  step as well as key acquisition, and it enumerates the *permanent* failures rather than the
  transient ones: a wrong key, an altered payload, a malformed one, an invalidated or
  unrecoverable key are `Unreadable`, and anything else the Keystore surfaces — a dead binder, a
  busy backend — is `Unavailable`. (Asking the platform is not an option here: `BackendBusyException`
  is API 31+ and `KeyStoreException.isTransientFailure()` API 33+, against `minSdk 28`.)
  A blank stored value is no credential, and all three entry points agree about the same bytes on
  disk: `write` forgets one rather than storing it, `readAndMigrate` purges it and reports
  `Absent`, `decrypt` returns null. (`encrypt`/`decrypt` used as a bare codec still round-trip
  `""`; the rule is about what is *stored*.)
  Every one of the four methods does Keystore binder IPC, so **call them off the main thread** —
  `decrypt` and `write` additionally share one alias-scoped lock, and `write` holds it across a
  synchronous flush.
  The `alias` is a constructor parameter and must stay **distinct per
  plugin**: plugins share the host's process, UID and therefore its Keystore, so a shared
  alias would let one plugin's invalidated-key recovery (`deleteEntry`) destroy another's
  stored secret. It must also stay stable across releases, since a secret encrypted under
  one alias cannot be read under another. `readAndMigrate` re-encrypts a legacy plaintext
  value in place, so a plugin adopting this keeps working for users who configured a
  credential before it existed.

### 26.33 — 2026-08-12
- **added — Plugin-contributed agent tools** _(ADFA-2592)_ **[verified]**
  Any `.cgp` can add tools to the AI agent, whose tool set was previously fixed at
  ai-core compile time. The contract has to live in the host: each plugin is loaded
  by its own class loader with the host as parent, so a type packaged in one `.cgp`
  is not resolvable from another — and duplicating it into each plugin compiles
  cleanly, then fails on device with `ClassCastException`. ai-core implements the
  registry and publishes it under `SharedServices`, exactly as it does
  `LlmInferenceService`; a provider registers on `activate()` and unregisters on
  `deactivate()`. Host runtime behaviour, `PluginManager`, the loader and
  `PluginPermission` are unchanged — a provider declares the permissions its own
  work needs.
  `ToolSourceRegistry` (`registerToolSource`, `unregisterToolSource`,
  `getToolSources`, `notifyToolsChanged`, `CONTRACT_VERSION`),
  `ToolSourceRegistry.ToolSource` / `.ToolSpec` / `.ToolInvocation` / `.ToolOutcome`.
  Values crossing this boundary must be JDK types, and the registry hands each
  source a sanitized copy of the argument map rather than its own.
  `unregisterToolSource` takes the `ToolSource` instance, not a provider id, so a
  reused provider id cannot remove another plugin's source — but the registry is
  no trust boundary between plugins: `getToolSources` hands out the registered
  instances and registering under a taken id replaces it. `ToolSpec.requiresApproval()`
  defaults to **true**, inverted relative to the agent's own tools: those are
  contained by its path guard, a contributed tool by nothing.
- **added — Optional LLM backend capabilities** _(ADFA-5095)_ **[verified]**
  An LLM backend declares what it supports by the interfaces it implements, so a
  backend can ship as its own plugin and implement only what it can do. The
  consumer asks with `instanceof` before it calls; a backend that implements none
  of these is still a valid `LlmBackend`.
  `LlmInferenceService.HistoryCapableBackend` (`generateStreamingWithHistory`),
  `ToolCallingBackend` (`generateStreamingWithTools`),
  `CancellableBackend` (`cancelStreaming`),
  `ConfigurableBackend` (`getSettingsFragmentClassName` — the backend's own
  settings `Fragment`, loaded with the backend's classloader).
- **added — Backend-owned prompt and sampling** _(ADFA-5095)_ **[verified]**
  A backend supplies the system prompt and temperature its model needs, instead of
  the consumer hardcoding them per provider. Both are `default` and return null
  for "no preference"; `getDefaultTemperature()` is a boxed `Float`, so null-check
  before assigning it to the primitive `LlmConfig.temperature`.
  `LlmBackend.getSystemPrompt(SystemPromptRequest)`,
  `LlmBackend.getDefaultTemperature()`, `SystemPromptRequest`.
- **breaking — Tool results correlated by call id and tool name** _(ADFA-5095)_ **[verified]**
  A tool's output travels back into the next turn as a message of its own, so a
  turn's several calls are matched by correlator rather than by position. Both
  correlators travel with the result because providers key results differently —
  by call id, or by function name — and a backend can only forward what it was
  given.
  `ChatMessage.toolResult(String, String, String)`, `ChatMessage.toolCallId` /
  `toolName`, `ChatMessage.Role.TOOL`.
  **What breaks:** `Role` gains a fourth constant, so an exhaustive Kotlin `when`
  over it with no `else` stops compiling. A plugin already built against the
  three-constant enum has the worse failure: the `when` throws
  `NoWhenBranchMatchedException` with a null message, which reads as an
  unattributable crash inside the plugin rather than as anything to do with
  `Role`. A `TOOL` message reaches a backend that never calls `toolResult` — the
  consumer builds it and passes it in the history — so handling it is not
  optional for backends. **What to do:** add a `TOOL` branch (routing it as a
  user turn is fine for a backend with no native function calling) and republish;
  a `.cgp` that is only reinstalled, not rebuilt, stays exposed.
- **added — Preferred backend id** _(ADFA-5095)_ **[verified]**
  A backend can ask which backend the user selected, so one that would otherwise
  spend seconds and gigabytes preparing itself knows whether it is about to be
  used — without reading another plugin's preferences.
  `LlmInferenceService.getPreferredBackendId()` (`default`, null when unset).
- **breaking — Nullability annotated across the LLM surface** _(ADFA-5095)_
  Every parameter, return and field on `LlmInferenceService` and the types nested
  in it now carries `@NonNull` or `@Nullable`, so the contract is stated rather
  than inferred.
  **What breaks:** an unannotated Java type reaches Kotlin as a platform type
  (`String!`) that dereferences without a check; annotated `@Nullable` it becomes
  `String?`, and every existing dereference stops compiling with "only safe (?.)
  or non-null asserted (!!.) calls are allowed". This hits **callers**, not just
  implementors — `LlmResponse.text` / `.error`, `ToolCallRequest.args` and
  `ToolDefinition.parametersSchema` are the ones consumers touch, and
  `@NonNull` across `LlmBackend` tightens what an implementor may return.
  Bytecode is unchanged, so an installed `.cgp` keeps running; the break is at
  compile time in the plugin repo. **What to do:** `?.`, `.orEmpty()` or an
  explicit null check at each site — the annotations describe values the API
  could already return.

### 26.31 — 2026-07-29
- **tooling — Plugin API & builder resolvable by Maven coordinate on-device** _(ADFA-4911)_
  The plugin API and the builder Gradle plugin are injected into the on-device
  local Maven repository at onboarding, so a plugin resolves them by coordinate,
  offline, without committing `libs/*.jar`:
  `compileOnly("com.itsaky.androidide:plugin-api:1.0.0")` and
  `plugins { id("com.itsaky.androidide.plugins.build") version "1.0.0" }`.
  `plugin-api:1.0.0` bundles `:plugin-api` + `common` + `eventbus-events` +
  `idetooltips`. (No-`libs/` project detection lands separately in ADFA-4913.)

### 26.30 — 2026-07-20
- **added — Project-search providers** _(ADFA-4723, `88c20f3`)_ **[verified]**
  Plugins contribute their own project-search sources that render as dedicated
  result sections.
  `ProjectSearchExtension.searchProject(ProjectSearchRequest): CompletableFuture`,
  `ProjectSearchRequest`, `ProjectSearchResult`, `ProjectSearchSection`.

### 26.29 — 2026-07-14
- **added — Cross-plugin services & lifecycle** _(ADFA-4584, `875853d`)_ **[verified]**
  Register services other plugins consume, observe plugin lifecycle, query
  whether a plugin is active or its version, read app preferences.
  `PluginContext.registerService` / `unregisterService` / `getPluginService` /
  `getProvidedServices` / `addPluginLifecycleListener` / `isPluginActive` /
  `getPluginVersion` / `getAppSharedPreferences`, `PluginLifecycleListener`,
  `SharedServices`.
- **added — Editor inline suggestions (ghost text)** _(ADFA-4584, `875853d`)_ **[verified]**
  Show/dismiss inline completions and observe editor content changes.
  `IdeEditorService.showInlineSuggestion` / `dismissInlineSuggestion` /
  `addContentChangeListener`, `EditorContentChangeListener`.
- **added — Dynamic toolbar icons** _(ADFA-4584, `875853d`)_ **[verified]**
  `UIExtension.getIconProvider` / `setIconProvider`, `IdeUIService.refreshToolbarActions()`.

### 26.28 — 2026-07-07
- **added — Per-module context & task execution** _(ADFA-4582, `cc2f592`)_ **[verified]**
  Resolve a context for a specific Gradle module and run build tasks against it.
  `IdeProjectService.getModuleContext(String): ModuleContext`,
  `IdeBuildService.executeTasks(vararg String): CompletableFuture`.
- **tooling — API-stability baseline** _(ADFA-3588, `440e7dd`)_ **[verified]**
  First release where the whole public surface is frozen into a checked-in ABI
  dump (`plugin-api/api/plugin-api.api`) guarded by the binary-compatibility
  validator. From here on every API change is a reviewable diff. Adds the
  `@InternalPluginApi` opt-out marker.

### 26.18 — 2026-04-23
- **added — Archive & environment services** _(ADFA-3787, `88d2f4a`)_ **[reconstructed]**
  Extract archives (xz/gzip/tar/zip), locate IDE-managed directories (SDK, NDK,
  home, tmp), write binary/streamed files. Adds the `ide.environment.write`
  permission.
  `IdeArchiveService`, `IdeEnvironmentService`, `ArchiveFormat`, `ExtractResult`,
  `PluginPermission.IDE_ENVIRONMENT_WRITE`,
  `ResourceManager.openPluginResource` / `openPluginAsset`,
  `IdeFileService.writeBinary` / `writeStream` / `delete`.

### 26.17 — 2026-04-21 / 2026-04-17
- **added — Day / night plugin icons** _(ADFA-3694, `e5383d2`)_ **[reconstructed]**
  Ship separate light/dark icons; the manager renders the one matching the theme.
  Manifest keys `plugin.icon_day` / `plugin.icon_night`;
  `PluginMetadata.iconDayPath` / `iconNightPath`.
- **added — Code snippets** _(ADFA-3546, `683b551`)_ **[reconstructed]**
  Contribute reusable snippets in TextMate syntax.
  `SnippetExtension`, `IdeSnippetService`, `SnippetContribution`.

### 26.16 — 2026-04-13
- **added — Build actions & custom commands** _(ADFA-3580, `98b9ba1`)_ **[reconstructed]**
  Contribute actions to the build toolbar; run shell commands or Gradle tasks
  with streamed output; includes the toolbar-action IDs a plugin may hide.
  `BuildActionExtension`, `IdeCommandService`, `CommandExecution`,
  `PluginBuildAction`, `BuildActionCategory`, `ToolbarActionIds`,
  `CommandSpec` (`ShellCommand` / `GradleTask`), `CommandResult`.

### 26.14 — 2026-03-29 / 2026-03-26
- **added — Project-template contribution** _(#1122, `93ae25c`)_ **[reconstructed]**
  Contribute new-project templates in the `.cgt` format.
  `IdeTemplateService`, `CgtTemplateBuilder`.
- **added — Feature-flag access** _(ADFA-2808, `d924652`)_ **[reconstructed]**
  `IdeFeatureFlagService.isExperimentsEnabled()` - the overall experiments switch; individual experiments are not exposed ([EXPERIMENTS.md](../EXPERIMENTS.md#plugins)).

### 26.12 — 2026-03-12
- **added — File-open handling** _(ADFA-3162, `0681d66`)_ **[reconstructed]**
  Intercept file opens and contribute file-tab menu items — the basis for custom
  viewers like the APK viewer.
  `FileOpenExtension` (`canHandleFileOpen` / `handleFileOpen` / `getFileTabMenuItems`),
  `FileTabMenuItem`.

### 26.09 — 2026-02-17
- **added — Material 3 theming** _(ADFA-1718, `a004fc5`)_ **[reconstructed]**
  Read the active theme and react to theme changes.
  `IdeThemeService`, `ThemeChangeListener`.

### 26.02 — genesis (2025-09-24) + sidebar slots (2025-12-01)
- **added — Sidebar slots** _(ADFA-2139, `9fa0f17`)_ **[reconstructed]**
  Declare how many sidebar slots a plugin needs and query availability.
  `IdeSidebarService` (`getAvailableSidebarSlots` / `canAddSidebarItems` /
  `getMaxSidebarItems`), manifest key `plugin.sidebar_items` (Int).
- **added — Plugin system foundation (genesis)** _(#406, `6fdbe8e`)_ **[reconstructed]**
  The plugin system itself: lifecycle, the context + service registry handed to
  every plugin, the first extension points and core IDE services, and the
  manifest contract including `plugin.min_ide_version` / `plugin.max_ide_version`
  (present from day one).
  `IPlugin` (`initialize` / `activate` / `deactivate` / `dispose`),
  `PluginContext`, `ServiceRegistry`, `ResourceManager`, `PluginLogger`,
  `PluginMetadata`, `PluginPermission`, `UIExtension`, `EditorExtension`,
  `EditorTabExtension`, `ProjectExtension`, `DocumentationExtension`,
  `IdeProjectService`, `IdeEditorService`, `IdeUIService`, `IdeBuildService`,
  `IdeFileService`, `IdeEditorTabService`, `IdeTooltipService`,
  and the manifest `<meta-data>` contract.

## Caveats

- **Pre-26.28 has no ABI dump.** The validator arrived in 26.28. Earlier entries
  (`[reconstructed]`) were recovered by diffing each `plugin-api/src` commit — the
  symbol lists are accurate, but read from source rather than a frozen contract.
- **Early weeks collapse onto 26.02.** The oldest release tag is `26.02`, so both
  the September genesis and the December sidebar work report `26.02` as their
  first shipped version — not because they were written that week, but because no
  earlier release was ever tagged. A plugin can safely floor at `26.02` for
  anything in that band.
- **This is a history, not a compatibility guarantee.** The plugin API is
  deliberately still evolving — see [plugin-api.md](plugin-api.md).
- App-side/manager-only symbols (e.g. `IdeNavigationRailView`, `PluginValidation`,
  `.codeonthego/scripts.json`) are intentionally omitted — plugins don't compile
  against them.

## Regenerating this doc

The source of truth is the ABI dump, so each new release's additions can be listed
mechanically. For the window between two release tags:

```bash
git log --oneline 26.29..26.30 -- plugin-api/api/plugin-api.api
git diff 26.29 26.30 -- plugin-api/api/plugin-api.api
```

Map any commit to the release that first shipped it:

```bash
git tag --list --contains <sha> | grep -E '^[0-9]{2}\.[0-9]{2}$' | sort -V | head -1
```

When a release is tagged, replace its bucket's `YY.WW — unreleased` heading with
`<tag> — <date>`, move any entry the tag does not contain up to a new
`### YY.WW — unreleased` bucket above it, and set those entries' floors to the release
that ships them. The release tags are lightweight, so the tag date is the tagged
commit's date (`git log -1 --format=%cs <tag>`). When this was skipped from 26.41 to
26.48, entries sat up to four releases too early (ADFA-7211).

## Keeping this doc current

CI enforces two rules (`scripts/check-plugin-api-changelog.sh`, in the "Run checks"
job, which the required "Build Universal APK" check waits on). For any change under
`plugin-api/src/main/` or `plugin-api/api/`:

- it must add a line inside the top bucket, which must be `### YY.WW — unreleased`;
- no entry in that bucket may already ship in a release tag. The first plugin API
  change after a release renames the bucket as above.

A change plugin authors cannot see (a comment, a reformat) opts out with a commit
trailer that gives a reason, `Plugin-API-Changelog: none - <reason>`, on every commit
that touches those paths. The gate cannot
see changes outside `plugin-api/` that plugins notice (manifest keys, permission
strings, plugin-manager loading rules, service behaviour in `app/`): add those entries
yourself. `scripts/test-check-plugin-api-changelog.sh` is the gate's self-test.
