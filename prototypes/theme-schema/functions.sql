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

-- Free text that may be empty: isCleanText(value, maxCharacters, allowNewlines).
SELECT js_create_scalar('isCleanText', '(function (args) {
    const [s, max, newlines] = args;
    if (typeof s !== "string" || s !== s.normalize("NFC") || s !== s.trim()) return 0;
    const t = newlines ? s.replace(/\n/g, " ") : s;
    return [...s].length <= max && !/[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/u.test(t) ? 1 : 0;
})');

-- Reads a file's bytes and returns {"type", "codec", "metadata"}, or NULL if unrecognized.
-- Images: PNG, JPEG, GIF, WebP, BMP. Sounds: WAV, MP3, Ogg (Vorbis, Opus), M4A (AAC), FLAC.
-- Fonts: TrueType, OpenType. An MP3's bitRate is that of its first frame.
-- Only what Android documents for the oldest version CoGo runs on (9, API 28) is accepted:
-- https://developer.android.com/media/platform/supported-formats
-- So: WAV is 8 or 16 bit PCM, FLAC is mono or stereo, M4A is AAC up to 48 kHz.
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
                    let format = v.getUint16(at + 8, true);
                    if (format === 0xfffe) format = v.getUint16(at + 32, true); // extensible
                    if (format !== 1 || ![8, 16].includes(v.getUint16(at + 22, true))) return null;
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
        if (tag(0) === "GIF8") {
            return out("Image", "gif", { width: v.getUint16(6, true), height: v.getUint16(8, true) });
        }
        if (tag(0).startsWith("BM") && v.getUint32(14, true) >= 40) {
            return out("Image", "bmp", { width: v.getInt32(18, true), height: Math.abs(v.getInt32(22, true)),
                bitDepth: v.getUint16(28, true) });
        }
        if (tag(0) === "RIFF" && tag(8) === "WEBP") {
            const u24 = (at) => v.getUint16(at, true) | (v.getUint8(at + 2) << 16);
            if (tag(12) === "VP8X") {
                return out("Image", "webp", { width: 1 + u24(24), height: 1 + u24(27),
                    alpha: (b[20] & 0x10) !== 0, animated: (b[20] & 0x02) !== 0 });
            }
            if (tag(12) === "VP8 " && v.getUint16(23) === 0x9d01 && b[25] === 0x2a) {
                return out("Image", "webp", { width: v.getUint16(26, true) & 0x3fff,
                    height: v.getUint16(28, true) & 0x3fff, alpha: false, animated: false });
            }
            if (tag(12) === "VP8L" && b[20] === 0x2f) {
                const bits = v.getUint32(21, true);
                return out("Image", "webp", { width: (bits & 0x3fff) + 1, height: ((bits >>> 14) & 0x3fff) + 1,
                    alpha: ((bits >>> 28) & 1) === 1, animated: false });
            }
            return null;
        }
        if (tag(0) === "fLaC" && (b[4] & 0x7f) === 0) {
            const x = v.getUint32(18); // 20 bits rate, 3 channels, 5 bits per sample
            if (((x >>> 9) & 7) > 1) return null;
            return out("Sound", "flac", { channels: ((x >>> 9) & 7) + 1, sampleRate: x >>> 12,
                bitsPerSample: ((x >>> 4) & 31) + 1 });
        }
        if (tag(0) === "OggS") {
            const at = 27 + v.getUint8(26);
            if (v.getUint8(at) === 1 && tag(at + 1) === "vorb") {
                return out("Sound", "vorbis", { channels: v.getUint8(at + 11),
                    sampleRate: v.getUint32(at + 12, true), bitRate: v.getInt32(at + 20, true) });
            }
            if (tag(at) === "Opus" && tag(at + 4) === "Head") {
                return out("Sound", "opus", { channels: v.getUint8(at + 9), sampleRate: 48000 });
            }
            return null;
        }
        if (tag(4) === "ftyp") {
            // AAC audio only: a video track, or any other codec, is refused.
            const entries = [];
            const walk = (from, to) => {
                for (let at = from; at + 8 <= to;) {
                    const size = v.getUint32(at) || to - at;
                    if (size < 8 || at + size > to) throw new Error("bad box");
                    if (["moov", "trak", "mdia", "minf", "stbl"].includes(tag(at + 4))) walk(at + 8, at + size);
                    if (tag(at + 4) === "stsd") entries.push(at + 16);
                    at += size;
                }
            };
            walk(0, b.length);
            // "mp4a" can hold other codecs; the esds box says which. 0x40 and 0x67 are AAC.
            const isAac = (entry) => {
                const end = entry + v.getUint32(entry);
                for (let at = entry + 36; at + 8 <= end && v.getUint32(at) >= 8; at += v.getUint32(at)) {
                    if (tag(at + 4) !== "esds") continue;
                    let d = at + 12;
                    const open = (id) => { // a descriptor: tag, then a length of up to 4 bytes
                        if (v.getUint8(d++) !== id) throw new Error("bad esds");
                        while (v.getUint8(d++) & 0x80);
                    };
                    open(3);
                    const flags = v.getUint8(d + 2);
                    d += 3 + (flags & 0x80 ? 2 : 0);
                    if (flags & 0x40) d += 1 + v.getUint8(d);
                    d += flags & 0x20 ? 2 : 0;
                    open(4);
                    const type = v.getUint8(d);
                    if (type === 0x67) return true;
                    if (type !== 0x40) return false;
                    d += 13;
                    open(5);
                    return [2, 5, 29].includes(v.getUint8(d) >> 3); // LC, HE, HE v2
                }
                return false;
            };
            if (!entries.length || !entries.every((at) => tag(at + 4) === "mp4a" && isAac(at)
                && v.getUint16(at + 32) <= 48000)) return null;
            return out("Sound", "aac", { channels: v.getUint16(entries[0] + 24),
                sampleRate: v.getUint16(entries[0] + 32) });
        }
        // MP3 has no signature: an optional ID3 tag, then a Layer III frame header.
        let at = 0;
        if (tag(0).startsWith("ID3")) {
            at = 10 + ((b[6] << 21) | (b[7] << 14) | (b[8] << 7) | b[9]) + (b[5] & 0x10 ? 10 : 0);
            while (at < b.length && b[at] === 0) at++;
        }
        const head = v.getUint32(at);
        const version = (head >>> 19) & 3; // 3 is MPEG-1, 2 is MPEG-2, 0 is MPEG-2.5
        const bitIndex = (head >>> 12) & 15;
        const rateIndex = (head >>> 10) & 3;
        if ((head >>> 21) === 0x7ff && version !== 1 && ((head >>> 17) & 3) === 1
                && bitIndex > 0 && bitIndex < 15 && rateIndex < 3) {
            const kbps = version === 3
                ? [32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320]
                : [8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160];
            return out("Sound", "mp3", { channels: ((head >>> 6) & 3) === 3 ? 1 : 2,
                sampleRate: [44100, 48000, 32000][rateIndex] >> (version === 3 ? 0 : version === 2 ? 1 : 2),
                bitRate: 1000 * kbps[bitIndex - 1] });
        }
    } catch (e) {
        return null; // truncated or malformed
    }
    return null;
})');
