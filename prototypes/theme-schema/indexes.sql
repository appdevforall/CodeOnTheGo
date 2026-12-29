-- Kept out of schema.sql so that a database can ship without them.
-- They also enforce uniqueness, so create them before the first write.
CREATE UNIQUE INDEX ModeByName                     ON Mode (name);
CREATE UNIQUE INDEX ThemeByName                    ON Theme (name COLLATE NOCASE);
CREATE UNIQUE INDEX ThemeModeByThemeAndMode        ON ThemeMode (themeId, modeId);
CREATE UNIQUE INDEX ColorGroupByName               ON ColorGroup (name);
CREATE UNIQUE INDEX ColorRoleByGroupAndName        ON ColorRole (colorGroupId, name);
CREATE UNIQUE INDEX ThemeColorByModeAndRole        ON ThemeColor (themeModeId, colorRoleId);
CREATE UNIQUE INDEX AssetKindByName                ON AssetKind (name);
CREATE UNIQUE INDEX AssetSlotByName                ON AssetSlot (name);
CREATE UNIQUE INDEX AssetByHash                    ON Asset (sha256);
CREATE UNIQUE INDEX ThemeAssetByThemeAndSlot       ON ThemeAsset (themeId, assetSlotId);
CREATE UNIQUE INDEX BackgroundBrightnessByAsset    ON BackgroundBrightness (themeAssetId);
CREATE UNIQUE INDEX UiPartByName                   ON UiPart (name);
CREATE UNIQUE INDEX ThemeOpacityByThemeAndPart     ON ThemeOpacity (themeId, uiPartId);
CREATE UNIQUE INDEX ThemeScaleByThemeAndPart       ON ThemeScale (themeId, uiPartId);
CREATE UNIQUE INDEX ProjectByPath                  ON Project (path);
CREATE UNIQUE INDEX ProjectThemeByProject          ON ProjectTheme (projectId);
