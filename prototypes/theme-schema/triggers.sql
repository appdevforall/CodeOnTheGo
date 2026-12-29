-- Validation on insert and update. Cross-table checks run AFTER the write, so they
-- see the new state; RAISE(ABORT) then undoes the whole statement.
-- Foreign keys cover missing rows, and STRICT tables cover wrong types.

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

CREATE TRIGGER AssetKindInsertCheck AFTER INSERT ON AssetKind
BEGIN
    SELECT RAISE(ABORT, 'AssetKind.name is not a clean name') WHERE NOT isCleanName(NEW.name);
END;

CREATE TRIGGER AssetKindUpdateCheck AFTER UPDATE ON AssetKind
BEGIN
    SELECT RAISE(ABORT, 'AssetKind.name is not a clean name') WHERE NOT isCleanName(NEW.name);
END;

CREATE TRIGGER UiPartInsertCheck AFTER INSERT ON UiPart
BEGIN
    SELECT RAISE(ABORT, 'UiPart.name is not a clean name') WHERE NOT isCleanName(NEW.name);
END;

CREATE TRIGGER UiPartUpdateCheck AFTER UPDATE ON UiPart
BEGIN
    SELECT RAISE(ABORT, 'UiPart.name is not a clean name') WHERE NOT isCleanName(NEW.name);
END;

CREATE TRIGGER ThemeInsertCheck AFTER INSERT ON Theme
BEGIN
    SELECT RAISE(ABORT, 'Theme.name is not a clean name') WHERE NOT isCleanName(NEW.name);
    SELECT RAISE(ABORT, 'Theme.formatVersion must be at least 1') WHERE NEW.formatVersion < 1;
    SELECT RAISE(ABORT, 'Theme.isBuiltIn must be 0 or 1') WHERE NEW.isBuiltIn NOT IN (0, 1);
    SELECT RAISE(ABORT, 'Theme.isDynamic must be 0 or 1') WHERE NEW.isDynamic NOT IN (0, 1);
    SELECT RAISE(ABORT, 'a dynamic theme has no colors') WHERE NEW.isDynamic = 1 AND EXISTS (SELECT 1 FROM ThemeColor c JOIN ThemeMode m ON m.id = c.themeModeId
        WHERE m.themeId = NEW.id);
END;

CREATE TRIGGER ThemeUpdateCheck AFTER UPDATE ON Theme
BEGIN
    SELECT RAISE(ABORT, 'Theme.name is not a clean name') WHERE NOT isCleanName(NEW.name);
    SELECT RAISE(ABORT, 'Theme.formatVersion must be at least 1') WHERE NEW.formatVersion < 1;
    SELECT RAISE(ABORT, 'Theme.isBuiltIn must be 0 or 1') WHERE NEW.isBuiltIn NOT IN (0, 1);
    SELECT RAISE(ABORT, 'Theme.isDynamic must be 0 or 1') WHERE NEW.isDynamic NOT IN (0, 1);
    SELECT RAISE(ABORT, 'a dynamic theme has no colors') WHERE NEW.isDynamic = 1 AND EXISTS (SELECT 1 FROM ThemeColor c JOIN ThemeMode m ON m.id = c.themeModeId
        WHERE m.themeId = NEW.id);
END;

CREATE TRIGGER ThemeModeUpdateCheck AFTER UPDATE ON ThemeMode
BEGIN
    SELECT RAISE(ABORT, 'a dynamic theme has no colors') WHERE EXISTS (SELECT 1 FROM ThemeColor c
        JOIN ThemeMode m ON m.id = c.themeModeId JOIN Theme t ON t.id = m.themeId WHERE t.isDynamic = 1
        AND m.id = NEW.id);
END;

CREATE TRIGGER ThemeColorInsertCheck AFTER INSERT ON ThemeColor
BEGIN
    SELECT RAISE(ABORT, 'ThemeColor.argb is out of range') WHERE NEW.argb NOT BETWEEN 0 AND 4294967295;
    SELECT RAISE(ABORT, 'a dynamic theme has no colors') WHERE EXISTS (SELECT 1 FROM ThemeColor c
        JOIN ThemeMode m ON m.id = c.themeModeId JOIN Theme t ON t.id = m.themeId WHERE t.isDynamic = 1
        AND c.id = NEW.id);
END;

CREATE TRIGGER ThemeColorUpdateCheck AFTER UPDATE ON ThemeColor
BEGIN
    SELECT RAISE(ABORT, 'ThemeColor.argb is out of range') WHERE NEW.argb NOT BETWEEN 0 AND 4294967295;
    SELECT RAISE(ABORT, 'a dynamic theme has no colors') WHERE EXISTS (SELECT 1 FROM ThemeColor c
        JOIN ThemeMode m ON m.id = c.themeModeId JOIN Theme t ON t.id = m.themeId WHERE t.isDynamic = 1
        AND c.id = NEW.id);
END;

CREATE TRIGGER AssetSlotInsertCheck AFTER INSERT ON AssetSlot
BEGIN
    SELECT RAISE(ABORT, 'AssetSlot.name is not a clean name') WHERE NOT isCleanName(NEW.name);
    SELECT RAISE(ABORT, 'a slot cannot fall back to itself') WHERE NEW.fallbackAssetSlotId = NEW.id;
    SELECT RAISE(ABORT, 'the fallback must be a slot of the same kind with no fallback') WHERE NEW.fallbackAssetSlotId IS NOT NULL AND NOT EXISTS (SELECT 1 FROM AssetSlot f
        WHERE f.id = NEW.fallbackAssetSlotId AND f.assetKindId = NEW.assetKindId AND f.fallbackAssetSlotId IS NULL);
    SELECT RAISE(ABORT, 'a fallback slot cannot itself fall back') WHERE NEW.fallbackAssetSlotId IS NOT NULL AND EXISTS (SELECT 1 FROM AssetSlot s
        WHERE s.fallbackAssetSlotId = NEW.id);
END;

CREATE TRIGGER AssetSlotUpdateCheck AFTER UPDATE ON AssetSlot
BEGIN
    SELECT RAISE(ABORT, 'AssetSlot.name is not a clean name') WHERE NOT isCleanName(NEW.name);
    SELECT RAISE(ABORT, 'a slot cannot fall back to itself') WHERE NEW.fallbackAssetSlotId = NEW.id;
    SELECT RAISE(ABORT, 'the fallback must be a slot of the same kind with no fallback') WHERE NEW.fallbackAssetSlotId IS NOT NULL AND NOT EXISTS (SELECT 1 FROM AssetSlot f
        WHERE f.id = NEW.fallbackAssetSlotId AND f.assetKindId = NEW.assetKindId AND f.fallbackAssetSlotId IS NULL);
    SELECT RAISE(ABORT, 'a fallback slot cannot itself fall back') WHERE NEW.fallbackAssetSlotId IS NOT NULL AND EXISTS (SELECT 1 FROM AssetSlot s
        WHERE s.fallbackAssetSlotId = NEW.id);
END;

CREATE TRIGGER AssetSlotKindCheck AFTER UPDATE ON AssetSlot
BEGIN
    SELECT RAISE(ABORT, 'AssetSlot.assetKindId cannot change') WHERE NEW.assetKindId <> OLD.assetKindId;
END;

CREATE TRIGGER AssetInsertCheck AFTER INSERT ON Asset
BEGIN
    SELECT RAISE(ABORT, 'Asset.name is not a clean name') WHERE NOT isCleanName(NEW.name);
    SELECT RAISE(ABORT, 'Asset.sha256 must be 64 lowercase hex digits') WHERE length(NEW.sha256) <> 64 OR NEW.sha256 GLOB '*[^0-9a-f]*';
    SELECT RAISE(ABORT, 'Asset.byteCount must be positive') WHERE NEW.byteCount < 1;
END;

CREATE TRIGGER AssetUpdateCheck AFTER UPDATE ON Asset
BEGIN
    SELECT RAISE(ABORT, 'Asset.name is not a clean name') WHERE NOT isCleanName(NEW.name);
    SELECT RAISE(ABORT, 'Asset.sha256 must be 64 lowercase hex digits') WHERE length(NEW.sha256) <> 64 OR NEW.sha256 GLOB '*[^0-9a-f]*';
    SELECT RAISE(ABORT, 'Asset.byteCount must be positive') WHERE NEW.byteCount < 1;
END;

CREATE TRIGGER AssetKindCheck AFTER UPDATE ON Asset
BEGIN
    SELECT RAISE(ABORT, 'Asset.assetKindId cannot change') WHERE NEW.assetKindId <> OLD.assetKindId;
END;

CREATE TRIGGER ThemeAssetInsertCheck AFTER INSERT ON ThemeAsset
BEGIN
    SELECT RAISE(ABORT, 'the file is the wrong kind for the slot') WHERE (SELECT assetKindId FROM Asset WHERE id = NEW.assetId)
        IS NOT (SELECT assetKindId FROM AssetSlot WHERE id = NEW.assetSlotId);
    SELECT RAISE(ABORT, 'brightness applies only to images') WHERE EXISTS (SELECT 1 FROM BackgroundBrightness WHERE themeAssetId = NEW.id)
        AND NOT EXISTS (SELECT 1 FROM ThemeAsset t
        JOIN AssetSlot s ON s.id = t.assetSlotId JOIN AssetKind k ON k.id = s.assetKindId
        WHERE t.id = NEW.id AND k.name = 'Image');
END;

CREATE TRIGGER ThemeAssetUpdateCheck AFTER UPDATE ON ThemeAsset
BEGIN
    SELECT RAISE(ABORT, 'the file is the wrong kind for the slot') WHERE (SELECT assetKindId FROM Asset WHERE id = NEW.assetId)
        IS NOT (SELECT assetKindId FROM AssetSlot WHERE id = NEW.assetSlotId);
    SELECT RAISE(ABORT, 'brightness applies only to images') WHERE EXISTS (SELECT 1 FROM BackgroundBrightness WHERE themeAssetId = NEW.id)
        AND NOT EXISTS (SELECT 1 FROM ThemeAsset t
        JOIN AssetSlot s ON s.id = t.assetSlotId JOIN AssetKind k ON k.id = s.assetKindId
        WHERE t.id = NEW.id AND k.name = 'Image');
END;

CREATE TRIGGER BackgroundBrightnessInsertCheck AFTER INSERT ON BackgroundBrightness
BEGIN
    SELECT RAISE(ABORT, 'brightness must be 0 to 100') WHERE NEW.percent NOT BETWEEN 0 AND 100;
    SELECT RAISE(ABORT, 'brightness applies only to images') WHERE NOT EXISTS (SELECT 1 FROM ThemeAsset t
        JOIN AssetSlot s ON s.id = t.assetSlotId JOIN AssetKind k ON k.id = s.assetKindId
        WHERE t.id = NEW.themeAssetId AND k.name = 'Image');
END;

CREATE TRIGGER BackgroundBrightnessUpdateCheck AFTER UPDATE ON BackgroundBrightness
BEGIN
    SELECT RAISE(ABORT, 'brightness must be 0 to 100') WHERE NEW.percent NOT BETWEEN 0 AND 100;
    SELECT RAISE(ABORT, 'brightness applies only to images') WHERE NOT EXISTS (SELECT 1 FROM ThemeAsset t
        JOIN AssetSlot s ON s.id = t.assetSlotId JOIN AssetKind k ON k.id = s.assetKindId
        WHERE t.id = NEW.themeAssetId AND k.name = 'Image');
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

CREATE TRIGGER ProjectInsertCheck AFTER INSERT ON Project
BEGIN
    SELECT RAISE(ABORT, 'Project.path must be absolute') WHERE NEW.path NOT GLOB '/?*';
END;

CREATE TRIGGER ProjectUpdateCheck AFTER UPDATE ON Project
BEGIN
    SELECT RAISE(ABORT, 'Project.path must be absolute') WHERE NEW.path NOT GLOB '/?*';
END;

CREATE TRIGGER DefaultThemeInsertCheck AFTER INSERT ON DefaultTheme
BEGIN
    SELECT RAISE(ABORT, 'DefaultTheme holds one row') WHERE NEW.id <> 1;
    SELECT RAISE(ABORT, 'the default theme must be built in and not dynamic') WHERE NOT EXISTS (SELECT 1 FROM Theme WHERE id = NEW.themeId AND isBuiltIn = 1 AND isDynamic = 0);
END;

CREATE TRIGGER DefaultThemeUpdateCheck AFTER UPDATE ON DefaultTheme
BEGIN
    SELECT RAISE(ABORT, 'DefaultTheme holds one row') WHERE NEW.id <> 1;
    SELECT RAISE(ABORT, 'the default theme must be built in and not dynamic') WHERE NOT EXISTS (SELECT 1 FROM Theme WHERE id = NEW.themeId AND isBuiltIn = 1 AND isDynamic = 0);
END;

CREATE TRIGGER ThemeDefaultCheck AFTER UPDATE ON Theme
BEGIN
    SELECT RAISE(ABORT, 'the default theme must be built in and not dynamic') WHERE (NEW.isBuiltIn = 0 OR NEW.isDynamic = 1)
        AND EXISTS (SELECT 1 FROM DefaultTheme WHERE themeId = NEW.id);
END;

CREATE TRIGGER ActiveThemeInsertCheck AFTER INSERT ON ActiveTheme
BEGIN
    SELECT RAISE(ABORT, 'ActiveTheme holds one row') WHERE NEW.id <> 1;
END;

CREATE TRIGGER ActiveThemeUpdateCheck AFTER UPDATE ON ActiveTheme
BEGIN
    SELECT RAISE(ABORT, 'ActiveTheme holds one row') WHERE NEW.id <> 1;
END;
