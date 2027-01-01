-- Kept out of schema.sql so that a theme can ship without them.
-- They also enforce uniqueness, so create them before the first write.
CREATE UNIQUE INDEX ModeByName                   ON Mode (name);
CREATE UNIQUE INDEX ThemeModeByMode              ON ThemeMode (modeId);
CREATE UNIQUE INDEX ColorGroupByName             ON ColorGroup (name);
CREATE UNIQUE INDEX ColorRoleByGroupAndName      ON ColorRole (colorGroupId, name);
CREATE UNIQUE INDEX ThemeColorByModeAndRole      ON ThemeColor (themeModeId, colorRoleId);
CREATE UNIQUE INDEX PaneGroupByName              ON PaneGroup (name);
CREATE UNIQUE INDEX PaneByName                   ON Pane (name);
CREATE UNIQUE INDEX PaneGroupColorByModeAndRole  ON ThemePaneGroupColor (themeModeId, paneGroupId, colorRoleId);
CREATE UNIQUE INDEX PaneColorByModeAndRole       ON ThemePaneColor (themeModeId, paneId, colorRoleId);
CREATE UNIQUE INDEX AssetTypeByName              ON AssetType (name);
CREATE UNIQUE INDEX AssetRoleByName              ON AssetRole (name);
CREATE UNIQUE INDEX AssetSlotByName              ON AssetSlot (name);
CREATE UNIQUE INDEX AssetByFilename              ON Asset (filename COLLATE NOCASE);
CREATE UNIQUE INDEX ThemeAssetBySlot             ON ThemeAsset (themeModeId, assetSlotId);
CREATE UNIQUE INDEX UiPartByName                 ON UiPart (name);
CREATE UNIQUE INDEX ThemeOpacityByPart           ON ThemeOpacity (themeModeId, uiPartId);
CREATE UNIQUE INDEX ThemeScaleByPart             ON ThemeScale (themeModeId, uiPartId);
CREATE UNIQUE INDEX BackgroundBrightnessByAsset  ON BackgroundBrightness (themeAssetId);
CREATE UNIQUE INDEX BackgroundFitByName          ON BackgroundFit (name);
CREATE UNIQUE INDEX ThemeBackgroundFitByAsset    ON ThemeBackgroundFit (themeAssetId);
CREATE UNIQUE INDEX CursorHotspotByAsset         ON CursorHotspot (themeAssetId);
