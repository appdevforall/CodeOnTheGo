-- Theme database, draft 1 (ADFA-7822).
-- Load order: functions.sql, schema.sql, indexes.sql, triggers.sql.
-- Each connection needs PRAGMA foreign_keys = ON.

-- Light or Dark.
CREATE TABLE Mode (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    name                 TEXT NOT NULL
) STRICT;

CREATE TABLE Theme (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    name                 TEXT NOT NULL,
    formatVersion        INTEGER NOT NULL,                  -- version of the theme format
    isBuiltIn            INTEGER NOT NULL,                  -- 1: ships with the app
    isDynamic            INTEGER NOT NULL                   -- 1: colors come from Android (Material You)
) STRICT;

-- The modes a theme supplies: one or both.
CREATE TABLE ThemeMode (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    themeId              INTEGER NOT NULL REFERENCES Theme (id) ON DELETE CASCADE,
    modeId               INTEGER NOT NULL REFERENCES Mode (id)
) STRICT;

-- Interface, Editor, Terminal, Java syntax, Kotlin syntax, ...
CREATE TABLE ColorGroup (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    name                 TEXT NOT NULL
) STRICT;

-- One colorable thing, such as the editor cursor.
CREATE TABLE ColorRole (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    colorGroupId         INTEGER NOT NULL REFERENCES ColorGroup (id),
    name                 TEXT NOT NULL                      -- the stable key that code looks up
) STRICT;

CREATE TABLE ThemeColor (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    themeModeId          INTEGER NOT NULL REFERENCES ThemeMode (id) ON DELETE CASCADE,
    colorRoleId          INTEGER NOT NULL REFERENCES ColorRole (id),
    argb                 INTEGER NOT NULL                   -- 0xAARRGGBB
) STRICT;

-- Font, Image, Icon, Sound, Cursor.
CREATE TABLE AssetKind (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    name                 TEXT NOT NULL
) STRICT;

-- A place that takes a file: editor font, terminal background, ...
CREATE TABLE AssetSlot (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    assetKindId          INTEGER NOT NULL REFERENCES AssetKind (id),
    name                 TEXT NOT NULL,                     -- the stable key that code looks up
    fallbackAssetSlotId  INTEGER REFERENCES AssetSlot (id)  -- NULL: none
) STRICT;

-- A file, stored outside the database under its SHA-256.
CREATE TABLE Asset (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    assetKindId          INTEGER NOT NULL REFERENCES AssetKind (id),
    name                 TEXT NOT NULL,                     -- shown to the user
    sha256               TEXT NOT NULL,                     -- also the file name on disk
    byteCount            INTEGER NOT NULL
) STRICT;

CREATE TABLE ThemeAsset (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    themeId              INTEGER NOT NULL REFERENCES Theme (id) ON DELETE CASCADE,
    assetSlotId          INTEGER NOT NULL REFERENCES AssetSlot (id),
    assetId              INTEGER NOT NULL REFERENCES Asset (id)
) STRICT;

-- Release 3. Only for background images.
CREATE TABLE BackgroundBrightness (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    themeAssetId         INTEGER NOT NULL REFERENCES ThemeAsset (id) ON DELETE CASCADE,
    percent              INTEGER NOT NULL
) STRICT;

-- Release 2. Dialog, Menu, Toolbar, System bar, Debugger overlay.
CREATE TABLE UiPart (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    name                 TEXT NOT NULL
) STRICT;

CREATE TABLE ThemeOpacity (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    themeId              INTEGER NOT NULL REFERENCES Theme (id) ON DELETE CASCADE,
    uiPartId             INTEGER NOT NULL REFERENCES UiPart (id),
    percent              INTEGER NOT NULL
) STRICT;

CREATE TABLE ThemeScale (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    themeId              INTEGER NOT NULL REFERENCES Theme (id) ON DELETE CASCADE,
    uiPartId             INTEGER NOT NULL REFERENCES UiPart (id),
    percent              INTEGER NOT NULL
) STRICT;

CREATE TABLE Project (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    path                 TEXT NOT NULL                      -- absolute path of the project directory
) STRICT;

-- A project's override layer: an ordinary theme that may be very sparse.
CREATE TABLE ProjectTheme (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    projectId            INTEGER NOT NULL REFERENCES Project (id) ON DELETE CASCADE,
    themeId              INTEGER NOT NULL REFERENCES Theme (id)
) STRICT;

-- One row. Supplies every value that no other layer sets.
CREATE TABLE DefaultTheme (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    themeId              INTEGER NOT NULL REFERENCES Theme (id)
) STRICT;

-- One row. The app-wide choice.
CREATE TABLE ActiveTheme (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    themeId              INTEGER NOT NULL REFERENCES Theme (id)
) STRICT;
