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
      "description": "Runs the project's import formatter",
      "file_extensions": ["kt", "java"],
      "gradle_task": "formatImports"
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
| `arguments` | array of string | `[]` | Passed to the command or task |
| `working_directory` | string | project root | `command` only. Relative to the project root, and can't escape it |
| `environment` | object of strings | `{}` | `command` only |
| `timeout_ms` | int | `600000` | Must be positive |

The entry keys match `build_actions` (`ManifestBuildAction`), except that there is no `id` or `category`, and `file_extensions` and `icon` are new.

**Id.** `plugin.codeAction.<pluginId>.<slug>`, where the slug is `name` in lowercase (locale-independent) with each run of characters other than letters and digits replaced by one `-`, and none at either end. The example gives `plugin.codeAction.<pluginId>.format-imports`. Renaming an action therefore changes its id.

## Errors

A bad file never stops the plugin from loading.

- **Whole file ignored:** invalid JSON, a missing or unsupported `format`, or more than 64 KB uncompressed. The size is enforced while reading, not taken from the ZIP header.
- **Entry skipped, others kept:** no `name` or an empty slug, neither or both of `command` and `gradle_task`, a non-positive timeout, or a slug already used earlier in the file.
- **Unknown keys** are ignored, so a later version can add optional ones.

Each case logs a warning naming the plugin and the entry. Gson ignores Kotlin nullability and defaults, so the parser must handle nulls itself, as `PluginManifest.normalize()` does.

## Permission

Actions run through the plugin's `IdeCommandService`, which requires `system.commands` in `plugin.permissions` and allows 3 commands at once. If the plugin doesn't declare it, its actions are not registered and a warning is logged, rather than showing items that always fail.

## Implementation

1. **Read.** `PluginLoader` reads the file from the `.cgp`, and a new `CodeActionsParser` parses and validates it. Not through `PluginManifest`, so both manifest paths behave alike.
2. **Register.** A new `PluginCodeActionManager`, modelled on `PluginBuildActionManager`, holds each plugin's actions. `PluginManager.activateLoadedPlugin` fills it, so disabled plugins contribute nothing.
3. **Show.** Items are added as children of `CodeActionsMenu`, as `LSPEditorActions` does for the language servers. Registering them with `ActionsRegistry` is not enough: the menu shows only its children. `prepare()` hides an item when `file_extensions` excludes the current file.
4. **Run.** Same as `PluginBuildActionItem`: output goes to the Build Output pane, and the item cancels the action while it runs. Extract the shared code instead of copying it.
5. **Remove.** Both cleanup paths, `PluginManager`'s unload and `cleanupPluginContributions` (disable), must clear the manager **and** remove the items from `CodeActionsMenu`. That menu is a singleton that `EditorActivityActions.clear()` never touches, so anything left stays until the app restarts.

**Tests:** the parser (each error above), slugs and duplicates, extension matching, a missing permission, and that disabling, unloading and re-enabling a plugin leaves no stale or duplicate items.

**Docs:** add the format to `docs/PLUGIN_AUTHORING.md` when the code ships, not before, so authors don't rely on something that isn't there.

## Open questions

1. **The current file.** Nothing here tells the command which file is open, so an action can only work on the whole project. A placeholder such as `${file}` in `arguments` would fix that. It needs a decision before `format` 1 is final.
2. **Unsaved changes.** Commands read the file on disk. Should the editor save first, and reload the file afterwards?

## Not covered

- **Actions that edit the open text**, such as quick fixes and refactorings. These need plugin code. `EditorExtension.provideCodeActions()` exists in the plugin API, but nothing calls it, and its `CodeAction` returns no text edits.
- **`build_actions`.** It has the same `plugin.json` limitation. The same approach would fix it, in its own ticket.
