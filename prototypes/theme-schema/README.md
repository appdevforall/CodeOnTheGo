# Theme database, draft 2 (ADFA-7822)

A proposal for review, not part of the CoGo build. A theme is one folder: `theme.db` and its asset files, with no subfolders.

| File | Contents |
| --- | --- |
| `functions.sql` | JavaScript functions (sqlite-js): name check, file metadata |
| `schema.sql` | Tables of `theme.db` |
| `indexes.sql` | Indexes, all unique |
| `triggers.sql` | Validation on insert and update, and the last-modified stamp |
| `connection.sql` | TEMP objects that read files: the `AssetDetail` view and file type checks |
| `test.sh` | Builds the vendored sqlite-js on the host and checks what is accepted and rejected |

## Design

* The app-wide choice, the default theme and each project's theme are app state, not part of a theme.
* A theme is sparse. A value resolves through the project's theme, then the app-wide theme, then the default.
* `AssetDetail` is a view, not an SQLite virtual table: sqlite-js can't make virtual tables.
* `AssetType` is what a file is, read from its bytes. `AssetRole` is what it is used as.
* All tables are in BCNF and 4NF. The one nullable column is `AssetSlot.fallbackAssetSlotId`.

## Sharing (not built)

* Export: check that `Asset` rows and files match one to one, copy `theme.db` without indexes and triggers, zip the folder with no compression, then Brotli.
* Import: allow only flat, safe entry names; extract to a new folder; copy the rows of the received database into a new one made from these files, mapping reference rows by name and inserting `Theme` last; then run the one-to-one check. Nothing stored in the received database runs.

## Not enforced

* Deletes, beyond foreign keys and the `Theme` row.
* That a theme has a mode. A file changed on disk after its row was written.
* Unique theme names: that spans folders, so the app checks it.

## Checked

`./test.sh` on the host's SQLite 3.55.0. Not run on a device or on CoGo's SQLite 3.54.1.
