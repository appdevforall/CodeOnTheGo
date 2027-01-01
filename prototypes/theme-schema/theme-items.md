# What a theme can change in release 1 (draft for editing)

Taken from CoGo's code. Delete, add or rename lines; the keys become the `ColorRole` and `AssetSlot` rows. A theme may set any subset.

## Fonts

| Slot | Used for | Built in | If the theme has none, use its |
| --- | --- | --- | --- |
| `interfaceFont` | Menus, buttons, dialogs | Atkinson Hyperlegible | (built in) |
| `editorFont` | Code editor and completion list | JetBrains Mono | (built in) |
| `logFont` | Build output and logs | JetBrains Mono | `editorFont` |
| `terminalFont` | Terminal | System monospace | `editorFont` |
| `buildOutputFont` | Build Output pane | JetBrains Mono | `logFont` |
| `appLogsFont` | App Logs pane | JetBrains Mono | `logFont` |
| `ideLogsFont` | IDE Logs pane | JetBrains Mono | `logFont` |
| `toolPaneFont` | All tool panes | Atkinson Hyperlegible | `interfaceFont` |
| `diagnosticsFont` | Diagnostics pane | Atkinson Hyperlegible | `toolPaneFont` |
| `searchResultsFont` | Search Results pane | Atkinson Hyperlegible | `toolPaneFont` |
| `debuggerFont` | Debugger pane | Atkinson Hyperlegible | `toolPaneFont` |
| `gitFont` | Git pane | Atkinson Hyperlegible | `toolPaneFont` |
| `profilerFont` | Profiler pane | Atkinson Hyperlegible | `toolPaneFont` |

Each slot takes one file, so Android imitates bold and italic. A font the user set with their own file wins over the theme, and so do their own terminal colors.

An editor color the theme does not set follows the interface colors where the built-in scheme uses a shared color; otherwise it keeps its built-in value.

## Window panes

Any color below can be set for one pane or for its whole group, and otherwise comes from the theme-wide value.

| Group | Panes |
| --- | --- |
| Logs | Build Output, App Logs, IDE Logs |
| Tools | Diagnostics, Search Results, Debugger, Git, Profiler |

## Interface colors (37)

| Key | What it colors |
| --- | --- |
| `ui.android:colorBackground` | Screen background |
| `ui.colorOnBackground` | Text and icons on the screen background |
| `ui.colorSurface` | Cards, sheets and dialogs |
| `ui.colorOnSurface` | Text and icons on surfaces |
| `ui.colorSurfaceVariant` | Second surface color |
| `ui.colorOnSurfaceVariant` | Text and icons on the second surface color |
| `ui.colorSurfaceInverse` | Snackbar background |
| `ui.colorOnSurfaceInverse` | Snackbar text |
| `ui.colorPrimary` | Main accent: buttons, switches, selected tab |
| `ui.colorOnPrimary` | Text and icons on the main accent |
| `ui.colorPrimaryContainer` | Softer main accent background |
| `ui.colorOnPrimaryContainer` | Text and icons on it |
| `ui.colorPrimaryDark` | Darker main accent |
| `ui.colorPrimaryInverse` | Main accent on a snackbar |
| `ui.colorSecondary` | Second accent |
| `ui.colorOnSecondary` | Text and icons on the second accent |
| `ui.colorSecondaryContainer` | Softer second accent background |
| `ui.colorOnSecondaryContainer` | Text and icons on it |
| `ui.colorTertiary` | Third accent |
| `ui.colorOnTertiary` | Text and icons on the third accent |
| `ui.colorTertiaryContainer` | Softer third accent background |
| `ui.colorOnTertiaryContainer` | Text and icons on it |
| `ui.colorError` | Errors |
| `ui.colorOnError` | Text and icons on the error color |
| `ui.colorErrorContainer` | Softer error background |
| `ui.colorOnErrorContainer` | Text and icons on it |
| `ui.colorOutline` | Borders and dividers |
| `ui.popupMenuBackground` | Menu background |
| `ui.color_success` | Success messages |
| `ui.color_warning` | Warnings |
| `ui.tooltip_text_color` | Help tooltip text |
| `ui.tooltip_link_color` | Help tooltip links |
| `ui.git_diff_add_text` | Git: added line, text |
| `ui.git_diff_add_bg` | Git: added line, background |
| `ui.git_diff_del_text` | Git: removed line, text |
| `ui.git_diff_del_bg` | Git: removed line, background |
| `ui.git_diff_header_text` | Git: section header |

## Editor colors (29)

| Key | What it colors |
| --- | --- |
| `editor.bg` | Editor background |
| `editor.text.normal` | Plain text |
| `editor.text.cursor` | Text cursor |
| `editor.text.selection.handle` | Selection handles |
| `editor.text.selected` | Selected text |
| `editor.text.selected.bg` | Selected text background |
| `editor.text.matched.bg` | Search match background |
| `editor.line.current` | Current line background |
| `editor.line.divider` | Line between numbers and text |
| `editor.line.num` | Line numbers |
| `editor.line.num.current` | Current line number |
| `editor.line.num.bg` | Line number column background |
| `editor.line.num.panel` | Scroll position label background |
| `editor.line.num.panel.text` | Scroll position label text |
| `editor.scrollbar.thumb` | Scroll bar handle |
| `editor.scrollbar.thumb.pressed` | Scroll bar handle while held |
| `editor.scrollbar.track` | Scroll bar track |
| `editor.code.block.line` | Block guide line |
| `editor.code.block.line.current` | Current block guide line |
| `editor.code.block.line.side` | Block guide line at the side |
| `editor.highlighted.delimiters.underline` | Matching bracket underline |
| `editor.highlighted.delimiters.bg` | Matching bracket background |
| `editor.highlighted.delimiters.fg` | Matching bracket |
| `editor.non_printable_char` | Spaces, tabs and other invisible characters |
| `editor.snippet.bg.editing` | Snippet field being edited |
| `editor.snippet.bg.related` | Snippet fields linked to it |
| `editor.snippet.bg.inactive` | Other snippet fields |
| `editor.breakpoint.line.indicator` | Breakpoint marker |
| `editor.breakpoint.line.bg` | Breakpoint line background |

## Syntax colors (23)

| Key | What it colors |
| --- | --- |
| `syntax.keyword` | Keywords |
| `syntax.type` | Type names |
| `syntax.variable` | Variables and parameters |
| `syntax.field` | Fields |
| `syntax.constant` | Constants |
| `syntax.number` | Numbers |
| `syntax.string` | Text strings |
| `syntax.comment` | Comments |
| `syntax.operator` | Operators |
| `syntax.attribute` | Annotations and attributes |
| `syntax.func.decl` | Function names where defined |
| `syntax.func.call` | Function calls |
| `syntax.java.package` | Java package names |
| `syntax.kt.preproc` | Kotlin: preprocessor-style lines |
| `syntax.kt.property` | Kotlin: properties |
| `syntax.kt.punctuation.special` | Kotlin: special punctuation |
| `syntax.kt.constructor` | Kotlin: constructors |
| `syntax.kt.string.esc` | Kotlin: escapes in strings |
| `syntax.xml.tag` | XML: tags |
| `syntax.xml.ref` | XML: resource references |
| `syntax.ns_prefix` | XML: namespace prefixes |
| `syntax.json.key` | JSON: keys |
| `syntax.json.escape` | JSON: escapes in strings |

## Logs colors (16)

| Key | What it colors |
| --- | --- |
| `log.frame.text` | Stack trace lines |
| `log.err.text` | Error message text |
| `log.err.pr.fg` | Error badge letter |
| `log.err.pr.bg` | Error badge background |
| `log.warn.text` | Warning message text |
| `log.warn.pr.fg` | Warning badge letter |
| `log.warn.pr.bg` | Warning badge background |
| `log.info.text` | Info message text |
| `log.info.pr.fg` | Info badge letter |
| `log.info.pr.bg` | Info badge background |
| `log.debug.text` | Debug message text |
| `log.debug.pr.fg` | Debug badge letter |
| `log.debug.pr.bg` | Debug badge background |
| `log.verbose.text` | Verbose message text |
| `log.verbose.pr.fg` | Verbose badge letter |
| `log.verbose.pr.bg` | Verbose badge background |

## Terminal colors (19)

| Key | What it colors |
| --- | --- |
| `terminal.foreground` | Text |
| `terminal.background` | Background |
| `terminal.cursor` | Cursor |
| `terminal.color0` | black |
| `terminal.color1` | red |
| `terminal.color2` | green |
| `terminal.color3` | yellow |
| `terminal.color4` | blue |
| `terminal.color5` | magenta |
| `terminal.color6` | cyan |
| `terminal.color7` | white |
| `terminal.color8` | Bright black |
| `terminal.color9` | Bright red |
| `terminal.color10` | Bright green |
| `terminal.color11` | Bright yellow |
| `terminal.color12` | Bright blue |
| `terminal.color13` | Bright magenta |
| `terminal.color14` | Bright cyan |
| `terminal.color15` | Bright white |
