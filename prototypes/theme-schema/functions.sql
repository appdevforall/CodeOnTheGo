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
