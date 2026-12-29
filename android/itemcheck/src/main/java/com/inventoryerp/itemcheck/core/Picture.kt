package com.inventoryerp.itemcheck.core

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** A square in a picture. It may reach over the edge; what lies outside counts as the middle grey the models expect. */
data class Square(val left: Int, val top: Int, val side: Int)

/** An upright photo as plain pixels, so that the phone and the tests cut and shrink it with the same lines of code. */
class Picture(val width: Int, val height: Int, private val argb: IntArray) {
    init { require(argb.size == width * height) { "${argb.size} pixels for $width × $height" } }

    /** The square that holds the whole picture; grey stands at its short side. */
    fun whole(): Square = max(width, height).let { Square((width - it) / 2, (height - it) / 2, it) }

    /** The square around the middle whose side is [share] of the shorter side. */
    fun middle(share: Float): Square {
        val side = max(1, (min(width, height) * share).toInt())
        return Square((width - side) / 2, (height - side) / 2, side)
    }

    /**
     * What an image model takes in: [size] × [size] values for red, then green, then blue, each less [mean] and divided by [spread].
     * Every value averages all the pixels it stands for, as in the models' training; picking single pixels would turn
     * small print into noise.
     */
    fun input(cut: Square, size: Int, mean: FloatArray, spread: FloatArray): FloatArray {
        val across = taps(cut.left, cut.side, size, width)
        val down = taps(cut.top, cut.side, size, height)
        val firstRow = down.first.min()
        val rows = down.indices().maxOf { down.first[it] + down.share[it].size } - firstRow
        // Each needed row made narrow, then the rows brought together
        val narrow = FloatArray(max(0, rows) * size * 3)
        for (r in 0 until rows) {
            val line = (firstRow + r) * width
            for (x in 0 until size) {
                val from = across.first[x]
                val share = across.share[x]
                var red = 0f
                var green = 0f
                var blue = 0f
                for (i in share.indices) {
                    val p = argb[line + from + i]
                    red += share[i] * (p shr 16 and 255)
                    green += share[i] * (p shr 8 and 255)
                    blue += share[i] * (p and 255)
                }
                val at = (r * size + x) * 3
                narrow[at] = red
                narrow[at + 1] = green
                narrow[at + 2] = blue
            }
        }
        val out = FloatArray(3 * size * size)
        for (y in 0 until size) {
            val share = down.share[y]
            val from = down.first[y] - firstRow
            for (x in 0 until size) {
                if (share.isEmpty() || across.share[x].isEmpty()) continue // outside the picture
                for (c in 0..2) {
                    var sum = 0f
                    for (i in share.indices) sum += share[i] * narrow[((from + i) * size + x) * 3 + c]
                    out[(c * size + y) * size + x] = (sum / 255f - mean[c]) / spread[c]
                }
            }
        }
        return out
    }

    /** For each new pixel: the first old pixel it covers and the share of each. */
    private class Taps(val first: IntArray, val share: Array<FloatArray>) { fun indices() = first.indices }

    private fun taps(start: Int, side: Int, size: Int, limit: Int): Taps {
        val scale = side.toFloat() / size
        val reach = max(1f, scale)
        val first = IntArray(size)
        val share = Array(size) { i ->
            val centre = start + (i + 0.5f) * scale
            if (centre < 0 || centre >= limit) return@Array FloatArray(0)
            val a = max(0, floor(centre - reach).toInt())
            val b = min(limit, ceil(centre + reach).toInt())
            first[i] = a
            val w = FloatArray(b - a) { max(0f, 1f - abs(a + it + 0.5f - centre) / reach) }
            val sum = w.sum()
            for (k in w.indices) w[k] /= sum
            w
        }
        // Pixels outside point at a row that is there, so that they do not widen the part that is worked out
        val inside = share.indices.firstOrNull { share[it].isNotEmpty() }?.let { first[it] } ?: 0
        for (i in share.indices) if (share[i].isEmpty()) first[i] = inside
        return Taps(first, share)
    }
}
