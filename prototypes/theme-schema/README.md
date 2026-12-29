# Theme database, draft 1 (ADFA-7822)

A proposal for review, not part of the CoGo build.

| File | Contents |
| --- | --- |
| `functions.sql` | JavaScript validator (sqlite-js) |
| `schema.sql` | Tables |
| `indexes.sql` | Indexes, all unique |
| `triggers.sql` | Validation on insert and update |
| `test.sh` | Builds the vendored sqlite-js on the host and checks what is accepted and rejected |

## Design

* A theme is sparse. A value resolves through the project's theme, then the active theme, then the default theme.
* Fonts, images, icons, sounds and cursors share `AssetSlot`, `Asset` and `ThemeAsset`.
* Files live outside the database, named by SHA-256.
* All tables are in BCNF and 4NF. The one nullable column is `AssetSlot.fallbackAssetSlotId`, whose name adds a role to the foreign key convention.
* Validators are registered by the app, never stored in `js_functions`: loading stored functions runs code from the database file, which can read the app's files.
* Every writer needs the validator registered, or writes to tables that use it fail. Unit tests under Robolectric use Android's SQLite, which can't load sqlite-js.

## Not enforced

* Deletes, beyond foreign keys.
* That a theme has a mode, or that the default theme sets every value.

## Checked

`./test.sh`: 61/61 on the host's SQLite 3.55.0. Not run on a device or on CoGo's SQLite 3.54.1.

Empty database, 4096-byte pages: 90 KB without indexes and 156 KB with them; compressed with zlib, 2.3 KB and 3.0 KB.
