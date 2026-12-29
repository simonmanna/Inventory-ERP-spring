package com.inventoryerp.itemcheck.core

import kotlin.math.hypot

/**
 * Lets a barcode through once each time it is shown, as soon as it is held still: the picture of that moment is the one that is judged, and
 * a label can be read long before the item is all in view. The camera reads the same label many times a second; it counts again only after
 * it was out of view for [awayMs]. Of several labels in the picture the one nearest the middle is meant.
 */
class Gate(private val awayMs: Long = 1_200, private val stillMs: Long = 500) {
    private var last: String? = null
    private var seen = 0L

    /** A label that is not let through yet: where it was in the picture before, and since when it is in view. */
    private class Coming(val key: String, val x: Float, val y: Float, val at: Long, val since: Long)
    private var coming: Coming? = null

    /**
     * One picture of the camera, [width] × [height] and upright, at [now]. The code that was newly shown, or null. While the gate is not [open]
     * nothing gets through, and a label that stays in view meanwhile is still the old one afterwards.
     */
    fun pass(codes: List<Code>, width: Int, height: Int, now: Long, open: Boolean = true): String? {
        if (last != null && now - seen >= awayMs) last = null
        if (codes.any { Codes.key(it.value) == last }) {
            seen = now
            return null
        }
        if (!open) return null
        fun x(c: Code) = (c.box.left + c.box.right) / 2f / width - 0.5f
        fun y(c: Code) = (c.box.top + c.box.bottom) / 2f / height - 0.5f
        val aimed = codes.filter { it.value.isNotBlank() }.minByOrNull { hypot(x(it), y(it)) } ?: return null
        val key = Codes.key(aimed.value)
        val before = coming?.takeIf { it.key == key && now - it.at < awayMs }
        coming = Coming(key, x(aimed), y(aimed), now, before?.since ?: now)
        // A hand that never rests, or a phone with few pictures a second, does not have to wait for ever
        if (before == null || hypot(x(aimed) - before.x, y(aimed) - before.y) > STILL && now - before.since < stillMs) return null
        last = key
        seen = now
        coming = null
        return aimed.value
    }

    private companion object {
        /** So little may a label move between two pictures, as a share of the picture, to count as held still. */
        const val STILL = 0.03f
    }
}
