"""Loads the draft schema with the vendored sqlite-js and checks what the triggers accept and reject.

Run: ./test.sh
"""
import pathlib, sqlite3, sys

here = pathlib.Path(__file__).parent
db = sqlite3.connect(':memory:', isolation_level=None)
db.enable_load_extension(True)
db.load_extension(sys.argv[1], entrypoint='sqlite3_js_init') if sys.version_info >= (3, 12) else db.load_extension(sys.argv[1])
for f in ('functions.sql', 'schema.sql', 'indexes.sql', 'triggers.sql'):
    db.executescript((here / f).read_text())
db.execute('PRAGMA foreign_keys = ON')
failures = count = 0

def ok(sql, *args):
    global failures, count
    count += 1
    try:
        db.execute(sql, args)
    except sqlite3.Error as e:
        failures += 1
        print('rejected but should pass:', sql, args, e)

def no(sql, *args):
    global failures, count
    count += 1
    try:
        db.execute(sql, args)
        failures += 1
        print('accepted but should fail:', sql, args)
    except sqlite3.IntegrityError:
        pass

ok("INSERT INTO Mode (name) VALUES ('Light'), ('Dark')")
no("INSERT INTO Mode (name) VALUES ('Dim')")
theme = 'INSERT INTO Theme (name, formatVersion, isBuiltIn, isDynamic) VALUES (?, 1, ?, ?)'
ok(theme, 'Blue Wave', 1, 0)
ok(theme, 'Material You', 1, 1)
ok(theme, 'Mine', 0, 0)
ok(theme, 'Caf\u00e9', 0, 0)
for bad in ('', ' x', 'x\n', 'a\u202eb', 'Cafe\u0301', 'x' * 81, 'blue wave'):
    no(theme, bad, 0, 0)
no("UPDATE Theme SET name = ' padded' WHERE id = 3")
ok('INSERT INTO ThemeMode (themeId, modeId) VALUES (1, 1), (2, 1), (3, 2)')
no('INSERT INTO ThemeMode (themeId, modeId) VALUES (99, 1)')
ok("INSERT INTO ColorGroup (name) VALUES ('Editor')")
ok("INSERT INTO ColorRole (colorGroupId, name) VALUES (1, 'cursor')")
color = 'INSERT INTO ThemeColor (themeModeId, colorRoleId, argb) VALUES (?, 1, ?)'
ok(color, 1, 0xff00695c)
no(color, 3, -1)
no(color, 3, 2 ** 32)
no(color, 2, 0)  # dynamic theme
no('UPDATE ThemeColor SET themeModeId = 2 WHERE id = 1')
no('UPDATE ThemeMode SET themeId = 2, modeId = 2 WHERE id = 1')
no('UPDATE Theme SET isDynamic = 1 WHERE id = 1')

ok("INSERT INTO AssetKind (name) VALUES ('Font'), ('Image')")
slot = 'INSERT INTO AssetSlot (assetKindId, name, fallbackAssetSlotId) VALUES (?, ?, ?)'
ok(slot, 1, 'editorFont', None)
ok(slot, 1, 'logFont', 1)
ok(slot, 2, 'editorBackground', None)
no(slot, 1, 'deeperFont', 2)
no(slot, 2, 'wrongKind', 1)
no('UPDATE AssetSlot SET fallbackAssetSlotId = 1 WHERE id = 1')
no('UPDATE AssetSlot SET assetKindId = 2 WHERE id = 1')
asset = 'INSERT INTO Asset (assetKindId, name, sha256, byteCount) VALUES (?, ?, ?, ?)'
ok(asset, 1, 'Mono', 'a' * 64, 10)
ok(asset, 2, 'Sky', 'b' * 64, 10)
no(asset, 1, 'Bad', '../' + 'a' * 61, 10)
no(asset, 1, 'Empty', 'c' * 64, 0)
no('UPDATE Asset SET assetKindId = 2 WHERE id = 1')
use = 'INSERT INTO ThemeAsset (themeId, assetSlotId, assetId) VALUES (?, ?, ?)'
ok(use, 3, 1, 1)
ok(use, 3, 3, 2)
no(use, 1, 1, 2)
no('INSERT INTO BackgroundBrightness (themeAssetId, percent) VALUES (1, 50)')
ok('INSERT INTO BackgroundBrightness (themeAssetId, percent) VALUES (2, 50)')
no('UPDATE BackgroundBrightness SET percent = 101')
no('UPDATE ThemeAsset SET assetSlotId = 2, assetId = 1 WHERE id = 2')

ok("INSERT INTO UiPart (name) VALUES ('Dialog')")
ok('INSERT INTO ThemeOpacity (themeId, uiPartId, percent) VALUES (3, 1, 80)')
no('UPDATE ThemeOpacity SET percent = 0')
ok('INSERT INTO ThemeScale (themeId, uiPartId, percent) VALUES (3, 1, 150)')
no('UPDATE ThemeScale SET percent = 300')
ok("INSERT INTO Project (path) VALUES ('/sdcard/CodeOnTheGoProjects/App')")
no("INSERT INTO Project (path) VALUES ('App')")
ok('INSERT INTO ProjectTheme (projectId, themeId) VALUES (1, 3)')
no('INSERT INTO ProjectTheme (projectId, themeId) VALUES (1, 1)')
no('INSERT INTO DefaultTheme (themeId) VALUES (3)')
ok('INSERT INTO DefaultTheme (themeId) VALUES (1)')
no('UPDATE Theme SET isBuiltIn = 0 WHERE id = 1')
no('DELETE FROM Theme WHERE id = 1')
ok('INSERT INTO ActiveTheme (themeId) VALUES (3)')
no('INSERT INTO ActiveTheme (themeId) VALUES (1)')
no('DELETE FROM Theme WHERE id = 3')

print(f'{count - failures}/{count} passed, SQLite {sqlite3.sqlite_version}')
sys.exit(1 if failures else 0)
