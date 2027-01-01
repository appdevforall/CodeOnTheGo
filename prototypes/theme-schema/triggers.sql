-- Validation on insert and update. Cross-table checks run AFTER the write, so they
-- see the new state; RAISE(ABORT) then undoes the whole statement.
-- Foreign keys cover missing rows, and STRICT tables cover wrong types.
-- Checks that must read a file are in connection.sql.

CREATE TRIGGER ThemeInsertCheck AFTER INSERT ON Theme
BEGIN
    SELECT RAISE(ABORT, 'Theme.name is not a clean name') WHERE NOT isCleanName(NEW.name);
    SELECT RAISE(ABORT, 'Theme.author is not clean text') WHERE NOT isCleanText(NEW.author, 80, 0);
    SELECT RAISE(ABORT, 'Theme.description is not clean text') WHERE NOT isCleanText(NEW.description, 1000, 1);
    SELECT RAISE(ABORT, 'Theme.license is not clean text') WHERE NOT isCleanText(NEW.license, 80, 0);
    SELECT RAISE(ABORT, 'Theme holds one row') WHERE (SELECT count(*) FROM Theme) > 1;
    SELECT RAISE(ABORT, 'Theme.id must be positive') WHERE NEW.id < 1;
    SELECT RAISE(ABORT, 'Theme.formatVersion must be at least 1') WHERE NEW.formatVersion < 1;
    SELECT RAISE(ABORT, 'Theme.modifiedMillis must not be negative') WHERE NEW.modifiedMillis < 0;
END;

CREATE TRIGGER ThemeUpdateCheck AFTER UPDATE ON Theme
BEGIN
    SELECT RAISE(ABORT, 'Theme.name is not a clean name') WHERE NOT isCleanName(NEW.name);
    SELECT RAISE(ABORT, 'Theme.author is not clean text') WHERE NOT isCleanText(NEW.author, 80, 0);
    SELECT RAISE(ABORT, 'Theme.description is not clean text') WHERE NOT isCleanText(NEW.description, 1000, 1);
    SELECT RAISE(ABORT, 'Theme.license is not clean text') WHERE NOT isCleanText(NEW.license, 80, 0);
    SELECT RAISE(ABORT, 'Theme holds one row') WHERE (SELECT count(*) FROM Theme) > 1;
    SELECT RAISE(ABORT, 'Theme.id must be positive') WHERE NEW.id < 1;
    SELECT RAISE(ABORT, 'Theme.formatVersion must be at least 1') WHERE NEW.formatVersion < 1;
    SELECT RAISE(ABORT, 'Theme.modifiedMillis must not be negative') WHERE NEW.modifiedMillis < 0;
END;

CREATE TRIGGER ThemeUpdateIdCheck AFTER UPDATE ON Theme
BEGIN
    SELECT RAISE(ABORT, 'Theme.id cannot change') WHERE NEW.id <> OLD.id;
END;

CREATE TRIGGER ThemeDeleteCheck BEFORE DELETE ON Theme
BEGIN
    SELECT RAISE(ABORT, 'Theme holds one row') WHERE 1;
END;

CREATE TRIGGER ModeInsertCheck AFTER INSERT ON Mode
BEGIN
    SELECT RAISE(ABORT, 'Mode.name must be Light or Dark') WHERE NEW.name NOT IN ('Light', 'Dark');
END;

CREATE TRIGGER ModeUpdateCheck AFTER UPDATE ON Mode
BEGIN
    SELECT RAISE(ABORT, 'Mode.name must be Light or Dark') WHERE NEW.name NOT IN ('Light', 'Dark');
END;

CREATE TRIGGER ColorGroupInsertCheck AFTER INSERT ON ColorGroup
BEGIN
    SELECT RAISE(ABORT, 'ColorGroup.name is not a clean name') WHERE NOT isCleanName(NEW.name);
END;

CREATE TRIGGER ColorGroupUpdateCheck AFTER UPDATE ON ColorGroup
BEGIN
    SELECT RAISE(ABORT, 'ColorGroup.name is not a clean name') WHERE NOT isCleanName(NEW.name);
END;

CREATE TRIGGER ColorRoleInsertCheck AFTER INSERT ON ColorRole
BEGIN
    SELECT RAISE(ABORT, 'ColorRole.name is not a clean name') WHERE NOT isCleanName(NEW.name);
END;

CREATE TRIGGER ColorRoleUpdateCheck AFTER UPDATE ON ColorRole
BEGIN
    SELECT RAISE(ABORT, 'ColorRole.name is not a clean name') WHERE NOT isCleanName(NEW.name);
END;

CREATE TRIGGER AssetTypeInsertCheck AFTER INSERT ON AssetType
BEGIN
    SELECT RAISE(ABORT, 'AssetType.name is not a clean name') WHERE NOT isCleanName(NEW.name);
END;

CREATE TRIGGER AssetTypeUpdateCheck AFTER UPDATE ON AssetType
BEGIN
    SELECT RAISE(ABORT, 'AssetType.name is not a clean name') WHERE NOT isCleanName(NEW.name);
END;

CREATE TRIGGER AssetRoleInsertCheck AFTER INSERT ON AssetRole
BEGIN
    SELECT RAISE(ABORT, 'AssetRole.name is not a clean name') WHERE NOT isCleanName(NEW.name);
END;

CREATE TRIGGER AssetRoleUpdateCheck AFTER UPDATE ON AssetRole
BEGIN
    SELECT RAISE(ABORT, 'AssetRole.name is not a clean name') WHERE NOT isCleanName(NEW.name);
END;

CREATE TRIGGER UiPartInsertCheck AFTER INSERT ON UiPart
BEGIN
    SELECT RAISE(ABORT, 'UiPart.name is not a clean name') WHERE NOT isCleanName(NEW.name);
END;

CREATE TRIGGER UiPartUpdateCheck AFTER UPDATE ON UiPart
BEGIN
    SELECT RAISE(ABORT, 'UiPart.name is not a clean name') WHERE NOT isCleanName(NEW.name);
END;

CREATE TRIGGER PaneGroupInsertCheck AFTER INSERT ON PaneGroup
BEGIN
    SELECT RAISE(ABORT, 'PaneGroup.name is not a clean name') WHERE NOT isCleanName(NEW.name);
END;

CREATE TRIGGER PaneInsertCheck AFTER INSERT ON Pane
BEGIN
    SELECT RAISE(ABORT, 'Pane.name is not a clean name') WHERE NOT isCleanName(NEW.name);
END;

CREATE TRIGGER ThemePaneGroupColorInsertCheck AFTER INSERT ON ThemePaneGroupColor
BEGIN
    SELECT RAISE(ABORT, 'ThemePaneGroupColor.argb is out of range') WHERE NEW.argb NOT BETWEEN 0 AND 4294967295;
END;

CREATE TRIGGER ThemePaneColorInsertCheck AFTER INSERT ON ThemePaneColor
BEGIN
    SELECT RAISE(ABORT, 'ThemePaneColor.argb is out of range') WHERE NEW.argb NOT BETWEEN 0 AND 4294967295;
END;

CREATE TRIGGER PaneGroupUpdateCheck AFTER UPDATE ON PaneGroup
BEGIN
    SELECT RAISE(ABORT, 'PaneGroup.name is not a clean name') WHERE NOT isCleanName(NEW.name);
END;

CREATE TRIGGER PaneUpdateCheck AFTER UPDATE ON Pane
BEGIN
    SELECT RAISE(ABORT, 'Pane.name is not a clean name') WHERE NOT isCleanName(NEW.name);
END;

CREATE TRIGGER ThemePaneGroupColorUpdateCheck AFTER UPDATE ON ThemePaneGroupColor
BEGIN
    SELECT RAISE(ABORT, 'ThemePaneGroupColor.argb is out of range') WHERE NEW.argb NOT BETWEEN 0 AND 4294967295;
END;

CREATE TRIGGER ThemePaneColorUpdateCheck AFTER UPDATE ON ThemePaneColor
BEGIN
    SELECT RAISE(ABORT, 'ThemePaneColor.argb is out of range') WHERE NEW.argb NOT BETWEEN 0 AND 4294967295;
END;

CREATE TRIGGER ThemeColorInsertCheck AFTER INSERT ON ThemeColor
BEGIN
    SELECT RAISE(ABORT, 'ThemeColor.argb is out of range') WHERE NEW.argb NOT BETWEEN 0 AND 4294967295;
END;

CREATE TRIGGER ThemeColorUpdateCheck AFTER UPDATE ON ThemeColor
BEGIN
    SELECT RAISE(ABORT, 'ThemeColor.argb is out of range') WHERE NEW.argb NOT BETWEEN 0 AND 4294967295;
END;

-- BEFORE, so that no other trigger opens the file of an unsafe name.
CREATE TRIGGER AssetInsertCheck BEFORE INSERT ON Asset
BEGIN
    SELECT RAISE(ABORT, 'Asset.filename is not a safe file name') WHERE length(CAST(NEW.filename AS BLOB)) <> length(NEW.filename)
        OR length(NEW.filename) > 100
        OR NEW.filename NOT GLOB '[A-Za-z0-9_]*'       -- empty, or hidden, . and ..
        OR NEW.filename GLOB '*[^A-Za-z0-9_.]*'
        OR NEW.filename GLOB '*..*'
        OR NEW.filename GLOB '*.'
        OR lower(NEW.filename) = 'theme.db';
END;

-- BEFORE, so that no other trigger opens the file of an unsafe name.
CREATE TRIGGER AssetUpdateCheck BEFORE UPDATE ON Asset
BEGIN
    SELECT RAISE(ABORT, 'Asset.filename is not a safe file name') WHERE length(CAST(NEW.filename AS BLOB)) <> length(NEW.filename)
        OR length(NEW.filename) > 100
        OR NEW.filename NOT GLOB '[A-Za-z0-9_]*'       -- empty, or hidden, . and ..
        OR NEW.filename GLOB '*[^A-Za-z0-9_.]*'
        OR NEW.filename GLOB '*..*'
        OR NEW.filename GLOB '*.'
        OR lower(NEW.filename) = 'theme.db';
END;

CREATE TRIGGER AssetSlotInsertCheck AFTER INSERT ON AssetSlot
BEGIN
    SELECT RAISE(ABORT, 'AssetSlot.name is not a clean name') WHERE NOT isCleanName(NEW.name);
    SELECT RAISE(ABORT, 'a slot cannot fall back to itself') WHERE NEW.fallbackAssetSlotId = NEW.id;
    SELECT RAISE(ABORT, 'the fallback must be an existing slot of the same role') WHERE NEW.fallbackAssetSlotId IS NOT NULL AND NOT EXISTS (SELECT 1 FROM AssetSlot f
        WHERE f.id = NEW.fallbackAssetSlotId AND f.assetRoleId = NEW.assetRoleId);
END;

CREATE TRIGGER AssetSlotUpdateCheck AFTER UPDATE ON AssetSlot
BEGIN
    SELECT RAISE(ABORT, 'AssetSlot.name is not a clean name') WHERE NOT isCleanName(NEW.name);
    SELECT RAISE(ABORT, 'a slot''s id and fallback cannot change') WHERE NEW.id <> OLD.id
        OR NEW.fallbackAssetSlotId IS NOT OLD.fallbackAssetSlotId;
END;

CREATE TRIGGER AssetSlotUpdateRoleCheck AFTER UPDATE ON AssetSlot
BEGIN
    SELECT RAISE(ABORT, 'AssetSlot.assetRoleId cannot change') WHERE NEW.assetRoleId <> OLD.assetRoleId;
END;

CREATE TRIGGER AssetRoleUpdateFixedCheck AFTER UPDATE ON AssetRole
BEGIN
    SELECT RAISE(ABORT, 'AssetRole cannot change') WHERE NEW.assetTypeId <> OLD.assetTypeId OR NEW.name <> OLD.name;
END;

CREATE TRIGGER ThemeAssetUpdateCheck AFTER UPDATE ON ThemeAsset
BEGIN
    SELECT RAISE(ABORT, 'brightness applies only to backgrounds') WHERE EXISTS (SELECT 1 FROM BackgroundBrightness WHERE themeAssetId = NEW.id)
        AND NOT EXISTS (SELECT 1 FROM ThemeAsset t
        JOIN AssetSlot s ON s.id = t.assetSlotId JOIN AssetRole r ON r.id = s.assetRoleId
        WHERE t.id = NEW.id AND r.name = 'Background');
    SELECT RAISE(ABORT, 'a fit applies only to backgrounds') WHERE EXISTS (SELECT 1 FROM ThemeBackgroundFit WHERE themeAssetId = NEW.id)
        AND NOT EXISTS (SELECT 1 FROM ThemeAsset t
        JOIN AssetSlot s ON s.id = t.assetSlotId JOIN AssetRole r ON r.id = s.assetRoleId
        WHERE t.id = NEW.id AND r.name = 'Background');
    SELECT RAISE(ABORT, 'a hotspot applies only to cursors') WHERE EXISTS (SELECT 1 FROM CursorHotspot WHERE themeAssetId = NEW.id)
        AND NOT EXISTS (SELECT 1 FROM ThemeAsset t
        JOIN AssetSlot s ON s.id = t.assetSlotId JOIN AssetRole r ON r.id = s.assetRoleId
        WHERE t.id = NEW.id AND r.name = 'Cursor');
END;

CREATE TRIGGER ThemeOpacityInsertCheck AFTER INSERT ON ThemeOpacity
BEGIN
    SELECT RAISE(ABORT, 'opacity must be 30 to 100') WHERE NEW.percent NOT BETWEEN 30 AND 100;
END;

CREATE TRIGGER ThemeOpacityUpdateCheck AFTER UPDATE ON ThemeOpacity
BEGIN
    SELECT RAISE(ABORT, 'opacity must be 30 to 100') WHERE NEW.percent NOT BETWEEN 30 AND 100;
END;

CREATE TRIGGER ThemeScaleInsertCheck AFTER INSERT ON ThemeScale
BEGIN
    SELECT RAISE(ABORT, 'scale must be 75 to 200') WHERE NEW.percent NOT BETWEEN 75 AND 200;
END;

CREATE TRIGGER ThemeScaleUpdateCheck AFTER UPDATE ON ThemeScale
BEGIN
    SELECT RAISE(ABORT, 'scale must be 75 to 200') WHERE NEW.percent NOT BETWEEN 75 AND 200;
END;

CREATE TRIGGER BackgroundBrightnessInsertCheck AFTER INSERT ON BackgroundBrightness
BEGIN
    SELECT RAISE(ABORT, 'brightness must be 0 to 100') WHERE NEW.percent NOT BETWEEN 0 AND 100;
    SELECT RAISE(ABORT, 'brightness applies only to backgrounds') WHERE NOT EXISTS (SELECT 1 FROM ThemeAsset t
        JOIN AssetSlot s ON s.id = t.assetSlotId JOIN AssetRole r ON r.id = s.assetRoleId
        WHERE t.id = NEW.themeAssetId AND r.name = 'Background');
END;

CREATE TRIGGER BackgroundBrightnessUpdateCheck AFTER UPDATE ON BackgroundBrightness
BEGIN
    SELECT RAISE(ABORT, 'brightness must be 0 to 100') WHERE NEW.percent NOT BETWEEN 0 AND 100;
    SELECT RAISE(ABORT, 'brightness applies only to backgrounds') WHERE NOT EXISTS (SELECT 1 FROM ThemeAsset t
        JOIN AssetSlot s ON s.id = t.assetSlotId JOIN AssetRole r ON r.id = s.assetRoleId
        WHERE t.id = NEW.themeAssetId AND r.name = 'Background');
END;

CREATE TRIGGER BackgroundFitInsertCheck AFTER INSERT ON BackgroundFit
BEGIN
    SELECT RAISE(ABORT, 'BackgroundFit.name must be Crop, Stretch, Center or Tile') WHERE NEW.name NOT IN ('Crop', 'Stretch', 'Center', 'Tile');
END;

CREATE TRIGGER ThemeBackgroundFitInsertCheck AFTER INSERT ON ThemeBackgroundFit
BEGIN
    SELECT RAISE(ABORT, 'a fit applies only to backgrounds') WHERE NOT EXISTS (SELECT 1 FROM ThemeAsset t
        JOIN AssetSlot s ON s.id = t.assetSlotId JOIN AssetRole r ON r.id = s.assetRoleId
        WHERE t.id = NEW.themeAssetId AND r.name = 'Background');
END;

CREATE TRIGGER BackgroundFitUpdateCheck AFTER UPDATE ON BackgroundFit
BEGIN
    SELECT RAISE(ABORT, 'BackgroundFit.name must be Crop, Stretch, Center or Tile') WHERE NEW.name NOT IN ('Crop', 'Stretch', 'Center', 'Tile');
END;

CREATE TRIGGER ThemeBackgroundFitUpdateCheck AFTER UPDATE ON ThemeBackgroundFit
BEGIN
    SELECT RAISE(ABORT, 'a fit applies only to backgrounds') WHERE NOT EXISTS (SELECT 1 FROM ThemeAsset t
        JOIN AssetSlot s ON s.id = t.assetSlotId JOIN AssetRole r ON r.id = s.assetRoleId
        WHERE t.id = NEW.themeAssetId AND r.name = 'Background');
END;

CREATE TRIGGER CursorHotspotInsertCheck AFTER INSERT ON CursorHotspot
BEGIN
    SELECT RAISE(ABORT, 'a hotspot cannot be negative') WHERE NEW.x < 0 OR NEW.y < 0;
    SELECT RAISE(ABORT, 'a hotspot applies only to cursors') WHERE NOT EXISTS (SELECT 1 FROM ThemeAsset t
        JOIN AssetSlot s ON s.id = t.assetSlotId JOIN AssetRole r ON r.id = s.assetRoleId
        WHERE t.id = NEW.themeAssetId AND r.name = 'Cursor');
END;

CREATE TRIGGER CursorHotspotUpdateCheck AFTER UPDATE ON CursorHotspot
BEGIN
    SELECT RAISE(ABORT, 'a hotspot cannot be negative') WHERE NEW.x < 0 OR NEW.y < 0;
    SELECT RAISE(ABORT, 'a hotspot applies only to cursors') WHERE NOT EXISTS (SELECT 1 FROM ThemeAsset t
        JOIN AssetSlot s ON s.id = t.assetSlotId JOIN AssetRole r ON r.id = s.assetRoleId
        WHERE t.id = NEW.themeAssetId AND r.name = 'Cursor');
END;

-- Keep Theme.modifiedMillis current. An import inserts the Theme row last, so the
-- sender's date survives.

CREATE TRIGGER ThemeModeInsertTouch AFTER INSERT ON ThemeMode
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemeModeUpdateTouch AFTER UPDATE ON ThemeMode
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemeModeDeleteTouch AFTER DELETE ON ThemeMode
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemeColorInsertTouch AFTER INSERT ON ThemeColor
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemeColorUpdateTouch AFTER UPDATE ON ThemeColor
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemeColorDeleteTouch AFTER DELETE ON ThemeColor
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemePaneGroupColorInsertTouch AFTER INSERT ON ThemePaneGroupColor
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemePaneGroupColorUpdateTouch AFTER UPDATE ON ThemePaneGroupColor
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemePaneGroupColorDeleteTouch AFTER DELETE ON ThemePaneGroupColor
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemePaneColorInsertTouch AFTER INSERT ON ThemePaneColor
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemePaneColorUpdateTouch AFTER UPDATE ON ThemePaneColor
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemePaneColorDeleteTouch AFTER DELETE ON ThemePaneColor
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER AssetInsertTouch AFTER INSERT ON Asset
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER AssetUpdateTouch AFTER UPDATE ON Asset
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER AssetDeleteTouch AFTER DELETE ON Asset
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemeAssetInsertTouch AFTER INSERT ON ThemeAsset
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemeAssetUpdateTouch AFTER UPDATE ON ThemeAsset
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemeAssetDeleteTouch AFTER DELETE ON ThemeAsset
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemeOpacityInsertTouch AFTER INSERT ON ThemeOpacity
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemeOpacityUpdateTouch AFTER UPDATE ON ThemeOpacity
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemeOpacityDeleteTouch AFTER DELETE ON ThemeOpacity
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemeScaleInsertTouch AFTER INSERT ON ThemeScale
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemeScaleUpdateTouch AFTER UPDATE ON ThemeScale
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemeScaleDeleteTouch AFTER DELETE ON ThemeScale
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER BackgroundBrightnessInsertTouch AFTER INSERT ON BackgroundBrightness
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER BackgroundBrightnessUpdateTouch AFTER UPDATE ON BackgroundBrightness
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER BackgroundBrightnessDeleteTouch AFTER DELETE ON BackgroundBrightness
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemeBackgroundFitInsertTouch AFTER INSERT ON ThemeBackgroundFit
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemeBackgroundFitUpdateTouch AFTER UPDATE ON ThemeBackgroundFit
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemeBackgroundFitDeleteTouch AFTER DELETE ON ThemeBackgroundFit
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER CursorHotspotInsertTouch AFTER INSERT ON CursorHotspot
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER CursorHotspotUpdateTouch AFTER UPDATE ON CursorHotspot
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER CursorHotspotDeleteTouch AFTER DELETE ON CursorHotspot
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;

CREATE TRIGGER ThemeUpdateTouch AFTER UPDATE OF name, author, description, license, formatVersion ON Theme
BEGIN
    UPDATE Theme SET modifiedMillis = CAST(unixepoch('subsec') * 1000 AS INTEGER);
END;
