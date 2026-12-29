package com.inventoryerp.itemcheck.core

import kotlinx.serialization.Serializable
import kotlin.math.ln

/** The two ways of describing a look that the trial compares. */
enum class Model(val file: String, val output: String, val label: String) {
    DINO("dinov2-small.onnx", "last_hidden_state", "DINOv2 small"),
    MOBILE("mobilenetv3-large.onnx", "/flatten/Flatten_output_0", "MobileNetV3 large"),
}

enum class Verdict { FITS, UNCLEAR, DIFFERENT }

/** Whether the size printed on the item is the size of the barcode. */
enum class SizeSeen { UNREAD, SAME, OTHER }

/** How much a scan is like one item: by its look (at most 1) and by the words on it (0 to 1), each the average of the scan's photos. */
@Serializable
data class Likeness(val item: String, val look: Float, val words: Float) {
    val total: Float get() = look + Limits.WORDS * words
}

/** What one model says about a scan. [best] are the items it is most like, other than the one of the barcode. */
@Serializable
data class Answer(
    val verdict: Verdict, val own: Likeness, val best: List<Likeness>,
    /** The look alone was so clear that nobody had to wait for the words. */
    val atOnce: Boolean = false,
)

/**
 * Where the line is drawn, chosen on public photos of drinks before the trial (ADR-S114) and not changed during it.
 *
 * The *lead* is how much more a scan is like the item of the barcode than like the nearest other item. From [FITS] up the item fits,
 * down to [different] it is another one, and between them the app cannot tell.
 */
enum class Limits(val different: Float) {
    /** One photo, of whatever side the barcode is on. Only a wide gap is proof; in doubt the app asks for the front. */
    BEEP(-0.35f),

    /** That photo and one of the front, on average. Two say more than one, and there is no third. */
    BOTH(-0.225f);

    companion object {
        const val FITS = -0.05f

        /** How much the words count next to the look. */
        const val WORDS = 0.75f

        /** A photo less like its own item than this shows something the app has never seen, and never "fits". */
        const val LEAST = 0.45f

        /** With such a lead of the look alone the item is let through before a word is read. */
        const val AT_ONCE = 0.05f
    }
}

/** One photo the app was taught with, or one it has to judge. */
class Memo(val item: String, val words: Set<String>, val looks: List<FloatArray>)

/** Everything one model has learnt from the photos of the shop's items. New photos need a new memory, never a new model. */
class Memory(items: List<Item>, memos: List<Memo>) {
    private val family = items.associate { it.id to it.family }
    private val photos: Map<String, List<Memo>> = memos.filter { it.item in family }.groupBy(Memo::item)

    /** For each item its words. Seen on one photo only, a word may be a misreading and counts half. */
    private val shown: Map<String, Map<String, Float>> = photos.mapValues { (id, taken) ->
        val times = taken.flatMap(Memo::words).groupingBy { it }.eachCount().mapValues { (_, n) -> if (n > 1) 1f else 0.5f }
        times + Words.of(items.first { it.id == id }.name).associateWith { 1f }
    }
    private val index = WordIndex(shown.values.flatMap { it.keys })

    /** "Scotch" is on many labels and says little; "Amarula" is on one. */
    private val rarity: Map<String, Float> = buildMap {
        val families = shown.entries.groupBy({ family.getValue(it.key) }, { it.value.keys })
        val count = families.values.flatMap { it.flatten().toSet() }.groupingBy { it }.eachCount()
        for ((word, n) in count) put(word, ln((families.size + 1f) / n))
    }

    fun photosOf(item: String): Int = photos[item]?.size ?: 0

    /** Whether a photo the app was taught with is more like another item than like the other photos of its own. */
    fun odd(photo: Memo): Boolean {
        val rest = photos.mapValues { (_, taken) -> taken.filterNot { it.looks.first().contentEquals(photo.looks.first()) } }.filterValues { it.isNotEmpty() }
        val (own, others) = compare(photo, rest).partition { family[it.item] == family[photo.item] }
        return own.isNotEmpty() && others.isNotEmpty() && own.maxOf { it.total } < others.maxOf { it.total }
    }

    /** The likeness of a photo with every item. */
    private fun compare(photo: Memo, photos: Map<String, List<Memo>> = this.photos): List<Likeness> {
        val read = photo.words.mapNotNull(index::find).toSet()
        val all = read.sumOf { rarity.getValue(it).toDouble() }.toFloat()
        return photos.map { (id, taken) ->
            val look = taken.maxOf { likeness(it, photo) }
            val own = shown.getValue(id)
            val same = read.sumOf { (rarity.getValue(it) * (own[it] ?: 0f)).toDouble() }.toFloat()
            Likeness(id, look, same / (all + DOUBT))
        }
    }

    /** The answer from the look alone, or null when it is not clear enough: then the words are needed. */
    fun atOnce(claimed: String, scan: List<Memo>): Answer? = judge(claimed, scan.map { Memo(it.item, emptySet(), it.looks) }).takeIf { it.atOnce }

    /** What the photos of a [scan], one or two, say together about the barcode of [claimed]. */
    fun judge(claimed: String, scan: List<Memo>): Answer {
        val limits = if (scan.size > 1) Limits.BOTH else Limits.BEEP
        val each = scan.map { compare(it) }
        val both = each.first().mapIndexed { i, l -> Likeness(l.item, each.sumOf { it[i].look.toDouble() }.toFloat() / each.size, each.sumOf { it[i].words.toDouble() }.toFloat() / each.size) }
        val (own, others) = both.sortedByDescending { it.total }.partition { family[it.item] == family[claimed] }
        val mine = own.firstOrNull() ?: Likeness(claimed, 0f, 0f)
        val lead = mine.total - (others.firstOrNull()?.total ?: 0f)
        val look = own.maxOfOrNull { it.look } ?: 0f
        val atOnce = look >= Limits.LEAST && look - (others.maxOfOrNull { it.look } ?: 0f) >= Limits.AT_ONCE
        val verdict = when {
            // Also when it was let through already: the words speak clearly for another item
            lead <= limits.different -> Verdict.DIFFERENT
            atOnce || lead >= Limits.FITS && mine.total >= Limits.LEAST -> Verdict.FITS
            else -> Verdict.UNCLEAR
        }
        return Answer(verdict, mine, others.take(3), atOnce && verdict == Verdict.FITS)
    }

    private fun likeness(a: Memo, b: Memo) = a.looks.maxOf { x -> b.looks.maxOf { y -> dot(x, y) } }

    private fun dot(a: FloatArray, b: FloatArray): Float {
        var sum = 0f
        for (i in a.indices) sum += a[i] * b[i]
        return sum
    }

    private companion object {
        /** About one and a half rare words: a single matching word is a hint, several are proof. */
        const val DOUBT = 6f
    }
}
