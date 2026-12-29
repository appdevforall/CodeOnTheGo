-- Run by the app on each connection, after functions.sql. Everything here is TEMP: it
-- reads files, so it is never stored in a theme. SQLite refuses js_load_blob() in a
-- stored view or trigger. The app first puts the theme folder, ending in /, in ThemeFolder.
CREATE TEMP TABLE IF NOT EXISTS ThemeFolder (
    path  TEXT NOT NULL
);

CREATE TEMP VIEW AssetDetail AS
WITH Info AS MATERIALIZED (
    SELECT filename, assetInfo(js_load_blob((SELECT path FROM ThemeFolder) || filename)) AS info
    FROM Asset
)
SELECT Info.filename, AssetType.id AS assetTypeId, info ->> 'codec' AS codec, info -> 'metadata' AS metadata
FROM Info LEFT JOIN AssetType ON AssetType.name = info ->> 'type';

-- The checks that read the file.

CREATE TEMP TRIGGER AssetInsertFileCheck AFTER INSERT ON main.Asset
BEGIN
    SELECT RAISE(ABORT, 'unrecognized asset file') WHERE assetInfo(js_load_blob((SELECT path FROM ThemeFolder) || NEW.filename)) IS NULL;
END;

CREATE TEMP TRIGGER ThemeAssetInsertFileCheck AFTER INSERT ON main.ThemeAsset
BEGIN
    SELECT RAISE(ABORT, 'the file is the wrong type for the slot') WHERE (SELECT assetInfo(js_load_blob((SELECT path FROM ThemeFolder) || a.filename)) ->> 'type' FROM Asset a WHERE a.id = NEW.assetId)
        IS NOT (SELECT y.name FROM AssetSlot s JOIN AssetRole r ON r.id = s.assetRoleId
        JOIN AssetType y ON y.id = r.assetTypeId WHERE s.id = NEW.assetSlotId);
END;

CREATE TEMP TRIGGER AssetUpdateFileCheck AFTER UPDATE ON main.Asset
BEGIN
    SELECT RAISE(ABORT, 'unrecognized asset file') WHERE assetInfo(js_load_blob((SELECT path FROM ThemeFolder) || NEW.filename)) IS NULL;
END;

CREATE TEMP TRIGGER ThemeAssetUpdateFileCheck AFTER UPDATE ON main.ThemeAsset
BEGIN
    SELECT RAISE(ABORT, 'the file is the wrong type for the slot') WHERE (SELECT assetInfo(js_load_blob((SELECT path FROM ThemeFolder) || a.filename)) ->> 'type' FROM Asset a WHERE a.id = NEW.assetId)
        IS NOT (SELECT y.name FROM AssetSlot s JOIN AssetRole r ON r.id = s.assetRoleId
        JOIN AssetType y ON y.id = r.assetTypeId WHERE s.id = NEW.assetSlotId);
END;

CREATE TEMP TRIGGER AssetInsertSizeCheck AFTER INSERT ON main.Asset
BEGIN
    SELECT RAISE(ABORT, 'the theme is larger than 10 MB')
    WHERE (SELECT page_count * page_size FROM pragma_page_count(), pragma_page_size())
        + (SELECT total(length(js_load_blob((SELECT path FROM ThemeFolder) || filename))) FROM Asset) > 10485760;
END;

CREATE TEMP TRIGGER AssetUpdateSizeCheck AFTER UPDATE ON main.Asset
BEGIN
    SELECT RAISE(ABORT, 'the theme is larger than 10 MB')
    WHERE (SELECT page_count * page_size FROM pragma_page_count(), pragma_page_size())
        + (SELECT total(length(js_load_blob((SELECT path FROM ThemeFolder) || filename))) FROM Asset) > 10485760;
END;
