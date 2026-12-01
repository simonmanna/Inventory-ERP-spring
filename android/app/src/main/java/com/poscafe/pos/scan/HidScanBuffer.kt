package com.poscafe.pos.scan

/**
 * Tells a keyboard-wedge (HID) barcode scanner from a person typing, by timing alone.
 *
 * A scanner "types" the whole code in a burst — a few milliseconds per character — and ends it with Enter (or Tab).
 * Characters arriving at most [maxGapMs] apart belong to one burst; a longer gap starts a new one. A terminator that
 * follows the last character within [maxGapMs] closes the burst, and a burst of at least [minLength] characters is a
 * scan. Anything else (slow typing, a lone Enter) is not.
 *
 * Pure (time is passed in), so it is unit-tested on the JVM; [com.poscafe.pos.MainActivity] feeds it key events.
 */
class HidScanBuffer(
    val maxGapMs: Long = DEFAULT_MAX_GAP_MS,
    val minLength: Int = DEFAULT_MIN_LENGTH,
    private val maxLength: Int = 256,
) {
    private val buf = StringBuilder()
    private var lastAt = 0L

    /** Characters of the burst so far. */
    val pending: String get() = buf.toString()

    /** One printable character typed at [atMs]. */
    fun onChar(c: Char, atMs: Long) {
        if (buf.isNotEmpty() && atMs - lastAt > maxGapMs) buf.setLength(0)
        if (buf.length < maxLength) buf.append(c)
        lastAt = atMs
    }

    /**
     * Enter/Tab at [atMs]: the scanned code when it closes a fast burst of at least [minLength] characters, else
     * null. The buffer is cleared either way.
     */
    fun onTerminator(atMs: Long): String? {
        val code = buf.toString()
        val scan = code.length >= minLength && atMs - lastAt <= maxGapMs
        reset()
        return if (scan) code else null
    }

    /** True while a burst is open at [atMs] (a character arrived at most [maxGapMs] ago). */
    fun inBurst(atMs: Long): Boolean = buf.isNotEmpty() && atMs - lastAt <= maxGapMs

    fun reset() {
        buf.setLength(0)
        lastAt = 0L
    }

    companion object {
        const val DEFAULT_MAX_GAP_MS = 50L
        const val DEFAULT_MIN_LENGTH = 4
    }
}
