# Declarative code actions for plugins (ADFA-5648)

**Status: design, not implemented.** No released version of Code on the Go reads this file.

A plugin ships `assets/code_actions.json` in its `.cgp`. Each entry becomes an item in the editor's "Code actions" menu that runs a shell command or a Gradle task. The plugin writes no code for the actions; it still needs its usual `plugin.main_class`.

## Why a separate file

| Option | Verdict |
|---|---|
| **`assets/code_actions.json`** | **Chosen.** Read for every plugin, whatever its manifest looks like |
| `code_actions` in `plugin.json` (the September draft) | Rejected. `PluginLoader` reads `plugin.json` only when reading the `AndroidManifest.xml` meta-data throws, so a normal plugin's actions would be ignored. `build_actions` has this limitation today |
| `<meta-data>` in `AndroidManifest.xml` | Rejected. A tag holds one string, not a list of objects |
| A new file type beside `.cgp` and `.cgt` | Rejected. It would need its own installer, manager screen and security rules. Inside a `.cgp`, actions get the plugin's id, permissions, signature and uninstall, and fit in a `.cgb` bundle (ADFA-5639) unchanged |

## Format

```json
{
  "format": 1,
  "code_actions": [
    {
      "name": "Format Imports",
      "description": "Formats the imports in the open file",
      "file_extensions": ["kt", "java"],
      "gradle_task": "formatImports",
      "arguments": ["-PtargetFile=${file}"]
    }
  ]
}
```

| Top-level key | Type | Required | Notes |
|---|---|---|---|
| `format` | int | yes | `1`. A higher number is not read: no actions, and a log warning |
| `code_actions` | array | yes | May be empty |

| Entry key | Type | Default | Notes |
|---|---|---|---|
| `name` | string | required | The menu label. The id is derived from it, never written separately |
| `description` | string | `""` | |
| `file_extensions` | array of string | `[]` | Without the dot, compared case-insensitively. The item shows only for these files; empty means every file |
| `icon` | string | none | Path inside the `.cgp`, as for `plugin.icon_day`, e.g. `assets/format_icon.png` |
| `command` | string | | Executable to run. Exactly one of `command` and `gradle_task` is required |
| `gradle_task` | string | | Gradle task to run |
| `arguments` | array of string | `[]` | Passed to the command or task. May contain `${file}`, below |
| `working_directory` | string | project root | `command` only. Relative to the project root, and can't escape it |
| `environment` | object of strings | `{}` | `command` only |
| `timeout_ms` | int | `600000` | Must be positive |

The entry keys match `build_actions` (`ManifestBuildAction`), except that there is no `id` or `category`, and `file_extensions` and `icon` are new.

**Id.** `plugin.codeAction.<pluginId>.<slug>`, where the slug is `name` in lowercase (locale-independent) with each run of characters other than letters and digits replaced by one `-`, and none at either end. The example gives `plugin.codeAction.<pluginId>.format-imports`. Renaming an action therefore changes its id.

**`${file}`.** In `arguments`, `${file}` becomes the absolute path of the file open in the editor. It can be a whole argument or part of one, and is not replaced in any other key. An action that uses it is hidden when the editor has no file.

Each argument reaches the process as is, with no shell in between, so spaces and quotes in a path are safe. That stops being true if the plugin runs a shell itself: use `"command": "sh", "arguments": ["-c", "fmt \"$1\"", "sh", "${file}"]`, never `${file}` inside the script text.

## Errors

A bad file never stops the plugin from loading.

- **Whole file ignored:** invalid JSON, a missing or unsupported `format`, or more than 64 KB uncompressed. The size is enforced while reading, not taken from the ZIP header.
- **Entry skipped, others kept:** no `name` or an empty slug, neither or both of `command` and `gradle_task`, a non-positive timeout, any `${...}` in `arguments` other than `${file}` (so a later version can add more), or a slug already used earlier in the file.
- **Unknown keys** are ignored, so a later version can add optional ones.

Each case logs a warning naming the plugin and the entry. Gson ignores Kotlin nullability and defaults, so the parser must handle nulls itself, as `PluginManifest.normalize()` does.

## Permission

Actions run through the plugin's `IdeCommandService`, which requires `system.commands` in `plugin.permissions` and allows 3 commands at once. If the plugin doesn't declare it, its actions are not registered and a warning is logged, rather than showing items that always fail.

## Implementation

1. **Read.** `PluginLoader` reads the file from the `.cgp`, and a new `CodeActionsParser` parses and validates it. Not through `PluginManifest`, so both manifest paths behave alike.
2. **Register.** A new `PluginCodeActionManager`, modelled on `PluginBuildActionManager`, holds each plugin's actions. `PluginManager.activateLoadedPlugin` fills it, so disabled plugins contribute nothing.
3. **Show.** Items are added as children of `CodeActionsMenu`, as `LSPEditorActions` does for the language servers. Registering them with `ActionsRegistry` is not enough: the menu shows only its children. `prepare()` hides an item when `file_extensions` excludes the current file.
4. **Save.** Before running, save every open file with `saveAllResult()`, since a Gradle task may read any of them. A failed write throws an `IOException` out of it: catch that, and rethrow `CancellationException`. If it threw, or `hasFilesThatFailedToSave()` is true, don't run, and say which file or error stopped it. Then record a baseline for each open file, below.
5. **Run.** Same as `PluginBuildActionItem`: output goes to the Build Output pane, and the item cancels the action while it runs. Extract the shared code instead of copying it.
6. **Reload.** When the command ends, whether it succeeded, failed or was cancelled, check every open file as described in [Reloading](#reloading). A Gradle task that is cancelled or times out is reported as ended after 15 s even if Gradle hasn't stopped (`GradleTaskExecution`). If the build is still in progress then, keep the baselines and check again when `EditorBuildEventListener` reports that it finished.
7. **Remove.** Both cleanup paths, `PluginManager`'s unload and `cleanupPluginContributions` (disable), must clear the manager **and** remove the items from `CodeActionsMenu`. That menu is a singleton that `EditorActivityActions.clear()` never touches, so anything left stays until the app restarts.

### Reloading

`checkForExternalFileChanges()` can't be used as it is. It reloads only when a file's timestamp has increased, so it misses a command that keeps the old one. `onPause()` also overwrites those timestamps, so it misses changes made before the app went to the background. And it protects only unsaved edits, not ones the user saved during the run.

Compare text instead. The **baseline** is a `ContentSnapshot` of the text the editor last took from disk or saved in step 4. It is set again by every reload, and when a file is opened during the run, but not when the user saves. Baselines are per file, shared by all running actions, and kept in the view model so that recreating the activity doesn't lose them.

Check in this order; the first row that fits applies:

| State | Do |
|---|---|
| The disk has the editor's text | Nothing |
| The editor still has the baseline text | Reload: only the command changed the file |
| The disk has the baseline text, and the editor has unsaved edits | Nothing: only the user changed the file |
| Anything else | **Conflict.** Keep the user's text, mark the file modified, and name it in a message |

The last row includes a command that puts the baseline text back over an edit the user saved during the run.

- **Marking it modified** needs `IDEEditor.markSaved(diskContent, diskContent.snapshot())`, not `markModified()`. Otherwise an undo could make the file look saved, and the next check would replace the user's text.
- **`onResume()`** must use the same rule while an action is running, or it would reload over an edit the user had saved. A forced reload, after a Git operation, works as today.
- **Archives and files too large for the editor** are handled as `checkForExternalFileChanges()` handles them now. Share that code.

**Tests:** the parser (each error above), slugs and duplicates, extension matching, `${file}` (whole, embedded, with spaces, unknown placeholder, no file), a missing permission, a failed save blocking the run (a write that throws, and a file left modified), each row of the reload table, a changed file whose timestamp did not increase, a pause during the run, an edit saved during the run and then overwritten, including with the baseline text, a Gradle task that stops after its result, and that disabling, unloading and re-enabling a plugin leaves no stale or duplicate items.

**Docs:** add the format to `docs/PLUGIN_AUTHORING.md` when the code ships, not before, so authors don't rely on something that isn't there.

## Limitations

- **Undo.** A reload replaces the editor's text with `setText`, as it does today for files changed outside the app. Whether undo can cross it is untested.
- **Edits made while a command runs** are kept, not merged. After a conflict, saving the file replaces the command's version; closing it without saving and reopening it shows the command's version.
- **A user's save can replace the command's output unnoticed,** if the command has already written that file. The disk and the editor then match, so there is nothing to detect.

## Not covered

- **Actions that edit the open text**, such as quick fixes and refactorings. These need plugin code. `EditorExtension.provideCodeActions()` exists in the plugin API, but nothing calls it, and its `CodeAction` returns no text edits.
- **`build_actions`.** It has the same `plugin.json` limitation. The same approach would fix it, in its own ticket.
