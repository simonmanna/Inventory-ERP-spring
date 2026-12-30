package com.inventoryerp.itemcheck.core

import kotlinx.serialization.Serializable
import java.math.BigDecimal
import java.text.Normalizer
import java.util.Locale

/** A place in the upright picture, in pixels. */
@Serializable
data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
    fun holds(x: Int, y: Int) = x in left..right && y in top..bottom

    /**
     * The label a barcode is printed on. A sticker often carries the name of the item it was made for right above or below the
     * bars, and those words must not speak for the item it was stuck on. On a label that stands on its side they are left and right.
     */
    fun sticker(): Box {
        val (x, y) = if (height > width) width to height / 4 else width / 4 to height
        return Box(left - x, top - y, right + x, bottom + y)
    }
}

/** One line of print on the item, as the label reader gave it. */
@Serializable
data class Print(val text: String, val box: Box) {
    fun within(area: Box) = area.holds((box.left + box.right) / 2, (box.top + box.bottom) / 2)
}

/** A barcode on the photo. */
@Serializable
data class Code(val value: String, val box: Box)

/** The words of a label in one spelling, so that they can be compared. */
object Words {
    private val MARKS = Regex("\\p{Mn}+")
    private val BETWEEN = Regex("[^\\p{L}\\p{N}]+")
    private val MISREAD = mapOf('0' to 'O', '1' to 'I', '5' to 'S', '8' to 'B')

    fun of(text: String): Set<String> =
        Normalizer.normalize(text, Normalizer.Form.NFD).replace(MARKS, "").uppercase(Locale.ROOT).split(BETWEEN).mapNotNull(::word).toSet()

    /** Null when it says nothing about the item: one or two letters, and long numbers such as the digits under a barcode. */
    private fun word(w: String): String? {
        val letters = w.count(Char::isLetter)
        return when {
            letters == 0 -> w.takeIf { it.length in 2..4 }
            w.length < 3 -> null
            letters * 2 > w.length -> String(CharArray(w.length) { MISREAD[w[it]] ?: w[it] })
            else -> w
        }
    }
}

/** Finds a word among many, also when one letter of it was read wrongly, left out or added. */
class WordIndex(words: Collection<String>) {
    private val exact = words.toHashSet()
    private val gaps = HashMap<String, MutableList<String>>()

    init {
        for (w in exact.sorted()) if (w.length >= SHORTEST) for (i in w.indices) gaps.getOrPut(w.removeRange(i, i + 1)) { ArrayList(1) } += w
    }

    fun find(word: String): String? {
        if (word in exact) return word
        if (word.length < SHORTEST) return null
        gaps[word]?.let { return it.first() }
        for (i in word.indices) {
            val without = word.removeRange(i, i + 1)
            if (without.length >= SHORTEST && without in exact) return without
            gaps[without]?.firstOrNull { it.length == word.length && it.removeRange(i, i + 1) == without }?.let { return it }
        }
        return null
    }

    private companion object { const val SHORTEST = 5 }
}

/** The contents printed on a label or written in a name: "750 ml", "75cl", "0,75 L", "1 Litre", "5lt". */
object Sizes {
    private val PATTERN = Regex("(?<![\\d.,])(\\d{1,4}(?:[.,]\\d{1,3})?)\\s*(ml|cl|dl|litres?|liters?|ltrs?|lt|l|kg|gms?|gr|g)(?![\\p{L}\\d])", RegexOption.IGNORE_CASE)
    private val EACH = mapOf("ml" to 1, "cl" to 10, "dl" to 100, "l" to 1000, "k" to 1000, "g" to 1)

    /** In millilitres, or in grams for what is sold by weight. */
    fun of(text: String): Set<Int> = PATTERN.findAll(text).mapNotNull { m ->
        val unit = m.groupValues[2].lowercase(Locale.ROOT)
        val each = EACH[unit] ?: EACH.getValue(unit.take(1))
        val n = BigDecimal(m.groupValues[1].replace(',', '.')) * BigDecimal(each)
        n.toInt().takeIf { it in 20..20_000 }
    }.toSet()

    /** The name without the size: two sizes of one item look alike and have the same family. */
    fun family(name: String): String =
        name.replace(PATTERN, " ").lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
}
