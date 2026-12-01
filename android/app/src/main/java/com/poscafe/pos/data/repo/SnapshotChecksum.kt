package com.poscafe.pos.data.repo

import java.security.MessageDigest

/**
 * ADR-S083 C5 snapshot page verification (port of the web client's `web/src/lib/offline/checksum.ts`).
 *
 * The server's `pageChecksum` is sha256 of the page's `rows` exactly as it serialised them, and it writes those very
 * bytes into the response. Re-serialising parsed JSON does not reproduce them (`1.50`, key order), so the raw text of
 * the top-level `rows` value is taken from the body and hashed.
 */
object SnapshotChecksum {

    /**
     * The raw JSON text of top-level key [key] in the object [raw], or null when absent. A small scanner: it tracks
     * strings (with escapes) and nesting depth, so a `"rows"` inside a nested value never matches.
     */
    fun rawTopLevelValue(raw: String, key: String): String? {
        var depth = 0
        var i = 0
        val n = raw.length
        val needle = "\"" + key + "\""
        while (i < n) {
            val c = raw[i]
            if (c == '"') {
                val start = i
                i = stringEnd(raw, i)
                if (depth == 1 && raw.regionMatches(start, needle, 0, needle.length) && i - start == needle.length) {
                    var j = i
                    while (j < n && raw[j].isWhitespace()) j++
                    if (j < n && raw[j] == ':') {
                        j++
                        while (j < n && raw[j].isWhitespace()) j++
                        return raw.substring(j, valueEnd(raw, j))
                    }
                }
                continue
            }
            if (c == '{' || c == '[') depth++ else if (c == '}' || c == ']') depth--
            i++
        }
        return null
    }

    /** Index just past the string starting at the quote at [start]. */
    private fun stringEnd(raw: String, start: Int): Int {
        var i = start + 1
        while (i < raw.length && raw[i] != '"') i += if (raw[i] == '\\') 2 else 1
        return minOf(i + 1, raw.length)
    }

    /** Index just past the JSON value starting at [start]. */
    private fun valueEnd(raw: String, start: Int): Int {
        val n = raw.length
        if (start >= n) return n
        val first = raw[start]
        if (first == '"') return stringEnd(raw, start)
        if (first == '{' || first == '[') {
            var depth = 0
            var i = start
            while (i < n) {
                val c = raw[i]
                if (c == '"') {
                    i = stringEnd(raw, i)
                    continue
                }
                if (c == '{' || c == '[') {
                    depth++
                } else if (c == '}' || c == ']') {
                    depth--
                    if (depth == 0) return i + 1
                }
                i++
            }
            return n
        }
        var i = start
        while (i < n && raw[i] != ',' && raw[i] != '}' && raw[i] != ']' && !raw[i].isWhitespace()) i++
        return i
    }

    fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** Scope checksum: sha256 of the page checksums joined by commas, in page order (`SyncSnapshotService`). */
    fun scopeChecksum(pageChecksums: List<String>): String = sha256Hex(pageChecksums.joinToString(","))

    /** True when the raw page body's `rows` hash to its `pageChecksum`. */
    fun verifyPage(rawBody: String, pageChecksum: String): Boolean {
        val rows = rawTopLevelValue(rawBody, "rows") ?: return false
        return sha256Hex(rows) == pageChecksum
    }
}
