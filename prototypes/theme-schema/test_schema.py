"""Loads the draft schema with the vendored sqlite-js and checks what it accepts and rejects.

Run: ./test.sh
"""
import json, pathlib, sqlite3, struct, sys, tempfile, zlib

here = pathlib.Path(__file__).parent
folder = tempfile.TemporaryDirectory()
files = pathlib.Path(folder.name)

def chunk(kind, data):
    return struct.pack('>I', len(data)) + kind + data + struct.pack('>I', zlib.crc32(kind + data))

(files / 'sky.png').write_bytes(b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', 64, 32, 8, 6, 0, 0, 0)))
(files / 'photo.jpg').write_bytes(b'\xff\xd8\xff\xc0' + struct.pack('>HBHHB', 17, 8, 48, 96, 3) + bytes(9))
(files / 'click.wav').write_bytes(b'RIFF' + struct.pack('<I', 36) + b'WAVEfmt ' + struct.pack('<IHHIIHH', 16, 1, 2, 44100, 176400, 4, 16))
family = 'Test Mono'.encode('utf-16-be')
names = struct.pack('>HHH', 0, 1, 18) + struct.pack('>6H', 3, 1, 0x409, 1, len(family), 0) + family
(files / 'mono.ttf').write_bytes(struct.pack('>IHHHH', 0x10000, 1, 16, 0, 0) + b'name' + struct.pack('>III', 0, 28, len(names)) + names)
(files / 'notes.txt').write_bytes(b'hello')
# Files from real encoders (ffmpeg, Pillow): 64x32 images, 0.1 s of 44.1 kHz stereo.
for f in (here / 'fixtures').iterdir():
    (files / f.name).write_bytes(f.read_bytes())
(files / 'huge.wav').write_bytes((files / 'click.wav').read_bytes() + bytes(10 * 1024 * 1024))

db = sqlite3.connect(':memory:', isolation_level=None)
db.enable_load_extension(True)
db.load_extension(sys.argv[1])
for f in ('functions.sql', 'schema.sql', 'indexes.sql', 'triggers.sql', 'connection.sql'):
    db.executescript((here / f).read_text())
db.execute('PRAGMA foreign_keys = ON')
db.execute('INSERT INTO ThemeFolder VALUES (?)', (str(files) + '/',))
failures = count = 0

def check(passed, *what):
    global failures, count
    count += 1
    if not passed:
        failures += 1
        print('FAILED:', *what)

def ok(sql, *args):
    try:
        db.execute(sql, args)
        check(True)
    except sqlite3.Error as e:
        check(False, 'rejected', sql, args, e)

def no(sql, *args):
    try:
        db.execute(sql, args)
        check(False, 'accepted', sql, args)
    except sqlite3.IntegrityError as e:
        check(True)
        return str(e)
    except sqlite3.Error as e:
        check(False, 'failed for another reason', repr(args), e)

def modified():
    return db.execute('SELECT modifiedMillis FROM Theme').fetchone()[0]

ok("INSERT INTO Mode (name) VALUES ('Light'), ('Dark')")
no("INSERT INTO Mode (name) VALUES ('Dim')")
theme = "INSERT INTO Theme (id, name, author, description, license, formatVersion, modifiedMillis) VALUES (?, ?, '', '', '', 1, 1000)"
for bad in ('', ' x', 'x\n', 'a\u202eb', 'Cafe\u0301', 'x' * 81):
    no(theme, 7, bad)
no(theme, 7, None)
ok(theme, 7, 'Caf\u00e9')
no(theme, 8, 'Second')
ok('UPDATE Theme SET author = ?, description = ?, license = ?', 'Ada', 'Two\nlines', 'CC0-1.0')
for column, bad in (('author', 'a\nb'), ('author', None), ('description', 'x' * 1001), ('description', 'a\x07'), ('license', ' x')):
    no(f'UPDATE Theme SET {column} = ?', bad)
no('UPDATE Theme SET id = 8')
no('DELETE FROM Theme')

ok('INSERT INTO ThemeMode (modeId) VALUES (1)')
check(modified() > 1000, 'a change stamps the theme')
no('INSERT INTO ThemeMode (modeId) VALUES (1)')
ok("INSERT INTO ColorGroup (name) VALUES ('Editor')")
ok("INSERT INTO ColorRole (colorGroupId, name) VALUES (1, 'cursor')")
ok('INSERT INTO ThemeColor (themeModeId, colorRoleId, argb) VALUES (1, 1, 4278217052)')
no('UPDATE ThemeColor SET argb = -1')
no('UPDATE ThemeColor SET argb = 4294967296')

ok("INSERT INTO PaneGroup (name) VALUES ('Logs')")
ok("INSERT INTO Pane (paneGroupId, name) VALUES (1, 'buildOutput'), (1, 'appLogs')")
group = 'INSERT INTO ThemePaneGroupColor (themeModeId, paneGroupId, colorRoleId, argb) VALUES (1, 1, 1, ?)'
pane = 'INSERT INTO ThemePaneColor (themeModeId, paneId, colorRoleId, argb) VALUES (1, ?, 1, ?)'
ok(group, 4278190080)
no(group, 4278190081)
ok(pane, 1, 4294901760)
ok(pane, 2, 4278255360)
no(pane, 1, 4278190080)
no('UPDATE ThemePaneColor SET argb = -1')
no('UPDATE ThemePaneGroupColor SET argb = -1')

asset = 'INSERT INTO Asset (filename) VALUES (?)'
for f in ('sky.png', 'photo.jpg', 'click.wav', 'mono.ttf'):
    ok(asset, f)
for bad in ('', '.', '..', '.hidden', 'a/b', 'a\\b', '../x', '/etc/passwd', 'c:x', 'a%2fb', 'a b', 'a..b', 'x.',
            'a\u2215b', 'sky\x00/../x', 'x' * 101, 'THEME.DB'):
    check(no(asset, bad) == 'Asset.filename is not a safe file name', 'wrong reason', repr(bad))
for bad in ('notes.txt', 'SKY.PNG'):
    no(asset, bad)
try:
    db.execute(asset, ('missing.png',))
    check(False, 'accepted a missing file')
except sqlite3.OperationalError:
    check(True)
no("UPDATE Asset SET filename = '../sky.png' WHERE id = 1")

ok("INSERT INTO AssetType (name) VALUES ('Image'), ('Sound'), ('Font')")
ok("INSERT INTO AssetRole (assetTypeId, name) VALUES (3, 'Font'), (1, 'Background'), (1, 'Cursor'), (2, 'Cue')")
slot = 'INSERT INTO AssetSlot (assetRoleId, name, fallbackAssetSlotId) VALUES (?, ?, ?)'
ok(slot, 1, 'editorFont', None)
ok(slot, 1, 'logFont', 1)
ok(slot, 2, 'editorBackground', None)
ok(slot, 3, 'arrowCursor', None)
ok(slot, 1, 'paneFont', 2)
no('UPDATE AssetSlot SET fallbackAssetSlotId = 5 WHERE id = 1')
no('INSERT INTO AssetSlot (id, assetRoleId, name, fallbackAssetSlotId) VALUES (20, 1, ?, 21), (21, 1, ?, 20)', 'loopA', 'loopB')
no(slot, 2, 'wrongRole', 1)
no('UPDATE AssetSlot SET assetRoleId = 2 WHERE id = 1')
use = 'INSERT INTO ThemeAsset (themeModeId, assetSlotId, assetId) VALUES (1, ?, ?)'
ok(use, 1, 4)
ok(use, 3, 1)
ok(use, 4, 1)
no(use, 2, 1)  # an image in a font slot
no('UPDATE ThemeAsset SET assetId = 3 WHERE id = 2')

ok('INSERT INTO BackgroundBrightness (themeAssetId, percent) VALUES (2, 50)')
no('INSERT INTO BackgroundBrightness (themeAssetId, percent) VALUES (1, 50)')
no('UPDATE BackgroundBrightness SET percent = 101')
ok("INSERT INTO BackgroundFit (name) VALUES ('Crop'), ('Tile')")
no("INSERT INTO BackgroundFit (name) VALUES ('Zoom')")
ok('INSERT INTO ThemeBackgroundFit (themeAssetId, backgroundFitId) VALUES (2, 2)')
no('INSERT INTO ThemeBackgroundFit (themeAssetId, backgroundFitId) VALUES (2, 1)')
no('INSERT INTO ThemeBackgroundFit (themeAssetId, backgroundFitId) VALUES (1, 1)')
no('UPDATE ThemeAsset SET assetSlotId = 1, assetId = 4 WHERE id = 2')
ok('INSERT INTO CursorHotspot (themeAssetId, x, y) VALUES (3, 0, 0)')
no('INSERT INTO CursorHotspot (themeAssetId, x, y) VALUES (2, 0, 0)')
no('UPDATE CursorHotspot SET x = -1')
ok("INSERT INTO UiPart (name) VALUES ('Dialog')")
ok('INSERT INTO ThemeOpacity (themeModeId, uiPartId, percent) VALUES (1, 1, 80)')
no('UPDATE ThemeOpacity SET percent = 0')
ok('INSERT INTO ThemeScale (themeModeId, uiPartId, percent) VALUES (1, 1, 150)')
no('UPDATE ThemeScale SET percent = 300')

ok('INSERT INTO ThemeMode (modeId) VALUES (2)')
ok('INSERT INTO ThemeAsset (themeModeId, assetSlotId, assetId) VALUES (2, 3, 2)')
ok('INSERT INTO ThemeOpacity (themeModeId, uiPartId, percent) VALUES (2, 1, 60)')

got = {r[0]: (r[1], r[2], json.loads(r[3])) for r in db.execute('SELECT * FROM AssetDetail')}
want = {
    'sky.png': (1, 'png', {'width': 64, 'height': 32, 'bitDepth': 8, 'colorType': 6}),
    'photo.jpg': (1, 'jpeg', {'width': 96, 'height': 48, 'bitDepth': 8, 'components': 3, 'progressive': False}),
    'click.wav': (2, 'wav', {'channels': 2, 'sampleRate': 44100, 'bitRate': 1411200, 'bitsPerSample': 16}),
    'mono.ttf': (3, 'ttf', {'family': 'Test Mono'}),
}
for f, row in want.items():
    check(got.get(f) == row, f, got.get(f))
size = {'width': 64, 'height': 32}
stereo = {'channels': 2, 'sampleRate': 44100}
real = {
    'real.png': ('png', size), 'real.jpg': ('jpeg', size), 'real.gif': ('gif', size), 'real.bmp': ('bmp', size),
    'lossy.webp': ('webp', size), 'lossless.webp': ('webp', size), 'alpha.webp': ('webp', dict(size, alpha=True)),
    'real.wav': ('wav', stereo), 'real.mp3': ('mp3', dict(stereo, bitRate=128000)),
    'untagged.mp3': ('mp3', dict(stereo, bitRate=128000)), 'vorbis.ogg': ('vorbis', stereo),
    'opus.ogg': ('opus', {'channels': 2, 'sampleRate': 48000}), 'real.m4a': ('aac', stereo),
    'real.flac': ('flac', stereo),
}
for f in real:
    ok(asset, f)
got = {r[0]: (r[2], json.loads(r[3])) for r in db.execute('SELECT * FROM AssetDetail')}
for f, (codec, expected) in real.items():
    found = got.get(f)
    check(found is not None and found[0] == codec and expected.items() <= found[1].items(), f, found)
for f in sorted(p.name for p in (here / 'fixtures').glob('bad_*')):
    check(no(asset, f) == 'unsupported asset file', 'accepted', f)
check(no(asset, 'video.mp4') == 'unsupported asset file', 'a video was accepted')
check(no(asset, 'huge.wav') == 'the theme is larger than 10 MB', 'wrong reason for a huge file')

try:
    db.execute("CREATE VIEW Stored AS SELECT js_load_blob('x')")
    db.execute('SELECT * FROM Stored')
    check(False, 'a stored view read a file')
except sqlite3.Error:
    check(True)

print(f'{count - failures}/{count} passed, SQLite {sqlite3.sqlite_version}')
sys.exit(1 if failures else 0)
