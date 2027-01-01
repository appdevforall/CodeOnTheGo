# Theme database, draft 2 (ADFA-7822)

A proposal for review, not part of the CoGo build. A theme is one folder: `theme.db` and its asset files, with no subfolders.

| File | Contents |
| --- | --- |
| `functions.sql` | JavaScript functions (sqlite-js): name check, file metadata |
| `schema.sql` | Tables of `theme.db` |
| `indexes.sql` | Indexes, all unique |
| `triggers.sql` | Validation on insert and update, and the last-modified stamp |
| `connection.sql` | TEMP objects that read files: the `AssetDetail` view and file type checks |
| `theme-items.md` | Draft list of what a theme can change in release 1 |
| `theme-recovery.md` | For users: getting out of an unreadable theme |
| `theme-in-git.md` | For users: committing a project's theme |
| `fixtures/` | Small files from real encoders, for the tests |
| `test.sh` | Builds the vendored sqlite-js on the host and checks what is accepted and rejected |

## Design

* The app-wide choice, the default theme and each project's theme are app state, not part of a theme.
* A theme is sparse. A value resolves through the project's theme, then the app-wide theme, then the default.
* `AssetDetail` is a view, not an SQLite virtual table: sqlite-js can't make virtual tables.
* `AssetType` is what a file is, read from its bytes. `AssetRole` is what it is used as.
* All tables are in BCNF and 4NF. The one nullable column is `AssetSlot.fallbackAssetSlotId`.

## Panes

* Each bottom window pane can be themed by itself or with its group. Logs: Build Output, App Logs, IDE Logs. Tools: Diagnostics, Search Results, Debugger, Git, Profiler. Plugin panes are not themed.
* A pane color resolves pane, group, then theme-wide, all within one theme before the next theme is tried.
* Pane fonts and backgrounds are ordinary slots that fall back along a chain, such as App Logs font, log font, editor font.

## Screen behavior (not built)

* A theme's Light and Dark modes may differ in colors, images, sounds, fonts, opacity and scale.
* A background with no `ThemeBackgroundFit` row is cropped to fill the screen.
* Applying a theme shows a preview that reverts unless confirmed within 15 seconds.
* If `Download/CodeOnTheGo.notheme` exists when CoGo starts, no theme is applied: the built-in default is used and a dialog that can be dismissed says so. The file stays, and so do the user's theme choices. CoGo can read it on Android 11 and later only once it has all-files access.

## What wins

* A user's own editor font, terminal font and terminal colors, set with files, win over a theme. Turning themes off leaves them in place.
* An editor color the theme doesn't set follows the theme's interface colors, where CoGo's built-in scheme takes it from a shared color: surface, surface variant, inverse surface, their text colors, primary, inverse primary and outline. Selected text background follows the primary container color. Other editor colors keep their built-in values.

## Project themes (not built)

* A project's theme is the folder `cogo-theme` in the project. Not `.cg`: duplicating a project skips it.
* When the app creates the folder it writes `cogo-theme/.gitignore` containing `*`, and never writes it again.
* A theme that arrived with a clone is someone else's database: read it the way import does, never run what is stored in it.

## Limits and formats

* A theme is at most 10 MB (10,485,760 bytes). A temp trigger checks files plus database when an asset row is written. The app checks a file's size on disk before adding it, because the triggers load the whole file.
* Images: PNG, JPEG, GIF, WebP, BMP. Sounds: WAV (8 or 16 bit PCM), MP3, Ogg (Vorbis, Opus), M4A (AAC, up to 48 kHz), FLAC (mono or stereo). Fonts: TTF, OTF.
* Accept a format only if Android documents it ([supported formats](https://developer.android.com/media/platform/supported-formats)). That page says nothing about fonts.
* Every format here works on Android 9, CoGo's minimum. A format added later that needs a newer Android must warn the user who adds such a file. Nothing needs the warning today.
* Windows `.cur` and `.ico` files, and sounds in other WAV encodings, are converted during Windows theme import.

## Privacy (not built)

* A theme has no unique ID and no timestamp. Its name, ignoring case, identifies it; renaming it in CoGo updates the saved choices. A renamed theme imports as a second copy.
* Export writes a new database, so deleted values don't survive in the file's free pages.
* Export gives every zip entry the same fixed date and no extra fields.
* Export strips hidden tags from images and sounds: location, camera, dates, author, comments, cover art.
* Export does not alter fonts, which their license may forbid. It shows the names and notices stored in each font before sharing.

## Sharing (not built)

* Export: check that `Asset` rows and files match one to one, copy `theme.db` without indexes and triggers, zip the folder with no compression, check that the zip is within 10 MB, then Brotli.
* Import: decompress Brotli, stopping and refusing past 10 MB, before reading the zip. Refuse compressed zip entries, which could expand past the limit.
* Then allow only flat, safe entry names; extract to a new folder; copy the rows of the received database into a new one made from these files, mapping reference rows by name; then run the one-to-one check. Nothing stored in the received database runs. A color role or slot this version doesn't know is skipped, and the user is told.

## Not enforced

* Deletes, beyond foreign keys and the `Theme` row.
* That a theme has a mode. A file changed on disk after its row was written.
* Unique theme names, ignoring case: that spans folders, so the app checks it.

## Checked

`./test.sh` on the host's SQLite 3.55.0. Not run on a device or on CoGo's SQLite 3.54.1.
