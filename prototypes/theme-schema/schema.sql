-- One theme: theme.db and its asset files, side by side in one folder (ADFA-7822).
-- Load order: functions.sql, schema.sql, indexes.sql, triggers.sql, connection.sql.
-- Each connection needs PRAGMA foreign_keys = ON.

-- The theme itself. Exactly one row.
CREATE TABLE Theme (
    id                   INTEGER NOT NULL PRIMARY KEY,      -- random, made once; follows the theme everywhere
    name                 TEXT NOT NULL,
    author               TEXT NOT NULL,                     -- may be empty
    description          TEXT NOT NULL,                     -- may be empty
    license              TEXT NOT NULL,                     -- may be empty
    formatVersion        INTEGER NOT NULL,
    modifiedMillis       INTEGER NOT NULL                   -- Unix epoch, UTC
) STRICT;

-- Light or Dark.
CREATE TABLE Mode (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    name                 TEXT NOT NULL
) STRICT;

-- The modes this theme supplies: one or both.
CREATE TABLE ThemeMode (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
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

-- The bottom window panes come in groups (Logs, Tools). A pane's color is its own,
-- else its group's, else the theme's ThemeColor.
CREATE TABLE PaneGroup (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    name                 TEXT NOT NULL
) STRICT;

CREATE TABLE Pane (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    paneGroupId          INTEGER NOT NULL REFERENCES PaneGroup (id),
    name                 TEXT NOT NULL                      -- the stable key that code looks up
) STRICT;

CREATE TABLE ThemePaneGroupColor (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    themeModeId          INTEGER NOT NULL REFERENCES ThemeMode (id) ON DELETE CASCADE,
    paneGroupId          INTEGER NOT NULL REFERENCES PaneGroup (id),
    colorRoleId          INTEGER NOT NULL REFERENCES ColorRole (id),
    argb                 INTEGER NOT NULL                   -- 0xAARRGGBB
) STRICT;

CREATE TABLE ThemePaneColor (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    themeModeId          INTEGER NOT NULL REFERENCES ThemeMode (id) ON DELETE CASCADE,
    paneId               INTEGER NOT NULL REFERENCES Pane (id),
    colorRoleId          INTEGER NOT NULL REFERENCES ColorRole (id),
    argb                 INTEGER NOT NULL                   -- 0xAARRGGBB
) STRICT;

-- What a file is: Image, Sound, Font.
CREATE TABLE AssetType (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    name                 TEXT NOT NULL
) STRICT;

-- What a file is used as: Font, Background, Icon, Cursor, Cue.
CREATE TABLE AssetRole (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    assetTypeId          INTEGER NOT NULL REFERENCES AssetType (id),
    name                 TEXT NOT NULL
) STRICT;

-- A place that takes a file: editor font, terminal background, ...
CREATE TABLE AssetSlot (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    assetRoleId          INTEGER NOT NULL REFERENCES AssetRole (id),
    name                 TEXT NOT NULL,                     -- the stable key that code looks up
    fallbackAssetSlotId  INTEGER REFERENCES AssetSlot (id)  -- NULL: none
) STRICT;

-- The files in the theme folder, other than theme.db. See the AssetDetail view.
CREATE TABLE Asset (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    filename             TEXT NOT NULL                      -- no path
) STRICT;

CREATE TABLE ThemeAsset (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    themeModeId          INTEGER NOT NULL REFERENCES ThemeMode (id) ON DELETE CASCADE,
    assetSlotId          INTEGER NOT NULL REFERENCES AssetSlot (id),
    assetId              INTEGER NOT NULL REFERENCES Asset (id)
) STRICT;

-- Release 2. Dialog, Menu, Toolbar, System bar, Debugger overlay.
CREATE TABLE UiPart (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    name                 TEXT NOT NULL
) STRICT;

CREATE TABLE ThemeOpacity (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    themeModeId          INTEGER NOT NULL REFERENCES ThemeMode (id) ON DELETE CASCADE,
    uiPartId             INTEGER NOT NULL REFERENCES UiPart (id),
    percent              INTEGER NOT NULL                   -- 30 to 100
) STRICT;

CREATE TABLE ThemeScale (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    themeModeId          INTEGER NOT NULL REFERENCES ThemeMode (id) ON DELETE CASCADE,
    uiPartId             INTEGER NOT NULL REFERENCES UiPart (id),
    percent              INTEGER NOT NULL                   -- 75 to 200
) STRICT;

-- Release 3. Background images only.
CREATE TABLE BackgroundBrightness (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    themeAssetId         INTEGER NOT NULL REFERENCES ThemeAsset (id) ON DELETE CASCADE,
    percent              INTEGER NOT NULL                   -- 0 to 100
) STRICT;

-- Release 3. How a background fits the screen: Crop, Stretch, Center, Tile.
CREATE TABLE BackgroundFit (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    name                 TEXT NOT NULL
) STRICT;

CREATE TABLE ThemeBackgroundFit (                           -- no row: Crop
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    themeAssetId         INTEGER NOT NULL REFERENCES ThemeAsset (id) ON DELETE CASCADE,
    backgroundFitId      INTEGER NOT NULL REFERENCES BackgroundFit (id)
) STRICT;

-- Release 4. The click point of a cursor image.
CREATE TABLE CursorHotspot (
    id                   INTEGER PRIMARY KEY AUTOINCREMENT,
    themeAssetId         INTEGER NOT NULL REFERENCES ThemeAsset (id) ON DELETE CASCADE,
    x                    INTEGER NOT NULL,                  -- pixels from the left
    y                    INTEGER NOT NULL                   -- pixels from the top
) STRICT;
