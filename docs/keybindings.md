# Keybindings

Code On The Go reads an optional keymap file that adds, changes and removes keyboard
shortcuts. Without the file you get the built-in defaults listed below, which follow
Android Studio's default Windows/Linux keymap.

## Where the file lives

`~/.cg/keybindings.json` in the terminal (the IDE's own data directory, under its home).

The easiest way to create and open it: press Ctrl+Shift+Comma in the editor (the command
`ide.command.keymap.openFile`, "Open keymap file"). It creates the file with no bindings
if it is missing and opens it in the editor.

The file is reloaded when you save it in CoGo's editor and when you return to the app,
for example after editing it from the terminal, so changes apply without restarting the
IDE.

## Format

```json
{
  "version": 1,
  "bindings": [
    { "key": "alt+6", "command": "ide.command.bottomPanel.show",
      "args": { "tab": "diagnostics" }, "inTextInput": true },
    { "key": "ctrl+shift+l", "command": "ide.command.bottomPanel.show",
      "args": { "tab": "ideLogs" }, "when": ["editor"] },
    { "key": "ctrl+f4", "command": "-ide.editor.fileTab.close.current" }
  ]
}
```

Top level:

| Field | Required | Meaning |
|---|---|---|
| `version` | yes | Must be `1`. Any other value rejects the whole file. |
| `bindings` | yes | Array of binding entries. |

Each entry in `bindings`:

| Field | Required | Meaning |
|---|---|---|
| `key` | yes | One keystroke: modifiers and a key name joined with `+`, for example `ctrl+shift+e`. |
| `command` | yes | A command ID or an action ID. A leading `-` removes a binding instead (see below). |
| `args` | no | Arguments for the command, as a JSON object. Only commands take arguments. |
| `when` | no | Array of context names where the binding applies. Default `["global"]`. |
| `inTextInput` | no | `true` lets the binding fire while a text field has focus. Default `false`. |

### Key names

- Modifiers: `ctrl`, `shift`, `alt`, `meta`. Case does not matter. `alt` is the left
  Alt key only. Keys pressed with the right Alt key (AltGr) never trigger a shortcut, so
  they type characters such as `{`.
- The key name is the part of an Android `KeyEvent.KEYCODE_*` constant after the prefix,
  in any case: `e`, `1`, `comma`, `f4`, `escape`, `enter`, `tab`, `space`, `dpad_up`.
- Modifiers must match exactly. `ctrl+e` does not fire when Shift is also held, and
  `e` alone does not fire when Ctrl is held.
- Only one keystroke per binding. A key with spaces, such as `ctrl+k ctrl+s`, is
  rejected for now; multi-key sequences are planned.

### Contexts (`when`)

| Name | Where the binding fires |
|---|---|
| `global` | Every screen. This is the default. |
| `main` | The main screen (project list). |
| `editor` | The editor screen. |
| `modal` | While a dialog is open. When a dialog is open only `global` and `modal` bindings can fire. |

When several bindings match one key, the most specific context wins (`modal`, then
`editor`, then `main`, then `global`). Your file always wins over the built-in defaults,
whatever the context. If the winning binding's command is disabled right now (for
example the file tree is not available), the next match is tried, and if none runs the
key passes through to the app as usual.

### Text fields

By default shortcuts do not fire while a text field (a dialog input, the file search box)
has focus, so typing is never stolen. Set `"inTextInput": true` to opt a binding in.
The defaults for the five `ide.command.*` shortcuts below opt in.

### Adding, changing and removing

- To add a binding, write an entry. To change a default, add a new binding on the same
  key; yours takes precedence.
- To remove a default, give the same key and the target ID prefixed with `-`:
  `{ "key": "ctrl+f4", "command": "-ide.editor.fileTab.close.current" }`.
  Without `when` it is removed in every context; with `when` only in the listed
  contexts. A removal only affects the built-in defaults, not other entries in your
  own file.

## Commands you can bind

`command` accepts any command below, or the ID of any registered action (the entries in
menus and toolbars). An action ID takes no `args`. An `ide.command.*` ID that matches no
command is reported as `unknown command "<id>"` and its entry is skipped, since every
built-in command exists before the file loads. Any other ID that matches nothing at load
time is kept, since actions and plugin commands register later; it is checked when the
key is pressed.

| Command ID | Arguments | What it does |
|---|---|---|
| `ide.command.sidebar.show` | `destination` (required): a sidebar action ID, such as `ide.editor.sidebar.fileTree` | Opens the start drawer on that destination. Closes the drawer if it already shows that destination. |
| `ide.command.bottomPanel.show` | `tab` (required): `buildOutput`, `appLogs`, `ideLogs`, `diagnostics`, `searchResults`, `debugger`, `git` or `profiler` | Expands the bottom panel on that tab. Collapses it if it is already expanded on that tab. |
| `ide.command.fileTree.findFiles` | none | Opens the drawer on the file tree and focuses its search. Never closes. |
| `ide.command.keymap.openFile` | none | Creates the keymap file if missing and opens it in the editor. |
| `ide.command.dismiss` | none | Closes the innermost thing showing, one per press: editor popups (completion, signature help, diagnostics, text-actions menu), the find-in-file options popup, the find-in-file bar, the file tree search (leaving the drawer open with focus in it), the drawer, the bottom panel. While the drawer is open, the file tree search and the drawer come first, since the drawer covers the editor. Does nothing, and passes the key through, when none is showing. |

## Default shortcuts

| Key | Target | Context |
|---|---|---|
| Ctrl+S | `ide.editor.files.saveAll` | editor |
| Ctrl+F4 | `ide.editor.fileTab.close.current` | editor |
| Ctrl+F | `ide.editor.find.inFile` | editor |
| Ctrl+Shift+F | `ide.editor.find.inProject` | editor |
| Ctrl+Shift+R | `ide.editor.replace.inProject` | editor |
| Alt+F12 | `ide.editor.sidebar.terminal` | editor |
| Ctrl+Alt+S | `ide.editor.sidebar.preferences` | editor |
| Ctrl+N | `ide.main.createProject` | main |
| Ctrl+O | `ide.main.openProject` | main |
| Ctrl+Shift+O | `ide.main.cloneRepository` | main |
| Alt+F12 | `ide.main.openTerminal` | main |
| Ctrl+Alt+S | `ide.main.preferences` | main |
| Alt+1 | `ide.command.sidebar.show` with `destination` `ide.editor.sidebar.fileTree` | editor, works in text fields |
| Alt+4 | `ide.command.bottomPanel.show` with `tab` `buildOutput` | editor, works in text fields |
| Ctrl+Shift+N | `ide.command.fileTree.findFiles` | editor, works in text fields |
| Escape | `ide.command.dismiss` | editor, works in text fields |
| Ctrl+Shift+Comma | `ide.command.keymap.openFile` | editor, works in text fields |

Ctrl+N, Ctrl+O and Ctrl+Shift+O on the project list and Ctrl+Shift+Comma have no
Android Studio counterpart. Ctrl+W is left to the editor, which selects the word at the
cursor, as Android Studio's Ctrl+W does. Android Studio has no key for its Build window, so
build output takes Alt+4, its Run window.

Holding a shortcut down fires it once; key repeats are ignored.

## Editing from a plugin

Plugins read and change shortcuts through `IdeKeymapService` rather than the file itself.
It lists the commands and actions a binding can target, the defaults above, and the
entries of your file with anything wrong in them. `writeUserEntries` replaces the file
and applies it at once; it needs the `keymap.write` permission, and it writes nothing
when an entry is invalid. Entries your file held that could not be read are dropped when
a plugin saves, so fix them first if you want to keep them. A plugin's file is written in
the format above, with `when` left out for `global` bindings.

## When something is wrong

A mistake in the file never removes the defaults and never crashes the IDE.

- A bad entry (unknown key name or context, unsupported multi-key sequence, unknown
  `ide.command.*` ID, missing or wrongly typed argument, argument on an action ID) is
  skipped. The rest of the file
  still applies.
- A file that is not valid JSON, is not an object, has no `bindings` array or has a
  `version` other than `1` is rejected whole. The defaults stay in effect.
- Each load shows one error message naming the file and the first problem. Every problem
  is written to the IDE log (`keybindings.json: ...`).
- If a binding refers to an ID that does not exist or an invalid argument is only found
  when the key is pressed, that binding is skipped with a warning in the log and the next
  binding on the key runs instead, such as the default. If none can run, the key does what
  it would without a shortcut.
