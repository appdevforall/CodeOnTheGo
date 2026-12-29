-- JavaScript validators. Register them on every connection that writes, from the
-- app's own code. Do not store them in the database (js_functions): see README.md.

-- A name fit to show: NFC, 1 to 80 characters, no leading or trailing space,
-- no control or invisible formatting characters (including bidi overrides).
SELECT js_create_scalar('isCleanName', '(function (args) {
    const s = args[0];
    if (typeof s !== "string" || s !== s.normalize("NFC") || s !== s.trim()) return 0;
    const n = [...s].length;
    return n >= 1 && n <= 80 && !/[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/u.test(s) ? 1 : 0;
})');

-- Reads a file's bytes and returns {"type", "codec", "metadata"}, or NULL if unrecognized.
-- PNG, JPEG, WAV, TrueType and OpenType so far.
SELECT js_create_scalar('assetInfo', '(function (args) {
    if (!(args[0] instanceof ArrayBuffer)) return null;
    const b = new Uint8Array(args[0]);
    const v = new DataView(args[0]);
    const tag = (at) => String.fromCharCode(...b.subarray(at, at + 4));
    const out = (type, codec, metadata) => JSON.stringify({ type, codec, metadata });
    try {
        if (v.getUint32(0) === 0x89504e47 && tag(12) === "IHDR") {
            return out("Image", "png", { width: v.getUint32(16), height: v.getUint32(20),
                bitDepth: b[24], colorType: b[25] });
        }
        if (v.getUint16(0) === 0xffd8) {
            for (let at = 2; at + 9 < b.length; at += 2 + v.getUint16(at + 2)) {
                const m = b[at + 1];
                if (m >= 0xc0 && m <= 0xcf && m !== 0xc4 && m !== 0xc8 && m !== 0xcc) {
                    return out("Image", "jpeg", { width: v.getUint16(at + 7), height: v.getUint16(at + 5),
                        bitDepth: b[at + 4], components: b[at + 9], progressive: m === 0xc2 });
                }
            }
            return null;
        }
        if (tag(0) === "RIFF" && tag(8) === "WAVE") {
            for (let at = 12; at + 8 <= b.length; at += 8 + v.getUint32(at + 4, true) + (v.getUint32(at + 4, true) & 1)) {
                if (tag(at) === "fmt ") {
                    return out("Sound", "wav", { channels: v.getUint16(at + 10, true),
                        sampleRate: v.getUint32(at + 12, true), bitRate: 8 * v.getUint32(at + 16, true),
                        bitsPerSample: v.getUint16(at + 22, true) });
                }
            }
            return null;
        }
        if (v.getUint32(0) === 0x00010000 || tag(0) === "OTTO") {
            const metadata = {};
            for (let i = 0; i < v.getUint16(4); i++) {
                const entry = 12 + 16 * i;
                if (tag(entry) !== "name") continue;
                const table = v.getUint32(entry + 8);
                const strings = table + v.getUint16(table + 4);
                for (let n = 0; n < v.getUint16(table + 2); n++) {
                    const r = table + 6 + 12 * n;
                    const key = { 1: "family", 2: "style" }[v.getUint16(r + 6)];
                    if (!key || v.getUint16(r) !== 3) continue; // Windows records are UTF-16BE
                    let s = "";
                    const from = strings + v.getUint16(r + 10);
                    for (let c = 0; c < v.getUint16(r + 8); c += 2) s += String.fromCharCode(v.getUint16(from + c));
                    metadata[key] = s;
                }
            }
            return out("Font", tag(0) === "OTTO" ? "otf" : "ttf", metadata);
        }
    } catch (e) {
        return null; // truncated or malformed
    }
    return null;
})');
