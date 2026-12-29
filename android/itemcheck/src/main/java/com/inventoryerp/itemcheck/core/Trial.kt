package com.inventoryerp.itemcheck.core

import kotlinx.serialization.Serializable
import kotlin.math.ceil

/** What the person said they were doing when they scanned. */
enum class Kind(val goal: Int) {
    /** An item with its own barcode. */
    NORMAL(200),
    /** The barcode of one item on another one. */
    SWAP(60),
    /** The barcode of one size on another size of the same item: only measured, no pass mark. */
    SIZE(20),
}

/** One photo of a scan and what each model said about it. */
@Serializable
data class Glance(
    val photo: String,
    val answers: Map<Model, Answer>,
    /** Milliseconds from the beep to the photo, for reading it, and for each model's look at it. Reading and looking start together. */
    val photoMs: Long,
    val readMs: Long,
    val lookMs: Map<Model, Long>,
    val size: SizeSeen = SizeSeen.UNREAD,
    /** The size of the photo as it was read, in pixels; the places of words and barcodes are measured in it. */
    val width: Int = 0,
    val height: Int = 0,
    /** What the readers found. With the photo it is all that another rule needs to judge the same scan again. */
    val prints: List<Print> = emptyList(),
    val codes: List<Code> = emptyList(),
) {
    /** From the beep to the answer, had this model been the one that was waited for. */
    fun waited(model: Model): Long = photoMs + (lookMs[model] ?: 0).let { if (answers[model]?.atOnce == true) it else maxOf(readMs, it) }
}

/** One scan of the trial. */
@Serializable
data class Check(
    val id: String,
    val at: Long,
    val kind: Kind,
    val code: String,
    val claimed: String,
    /** One photo, or two when the app asked for the front. */
    val glances: List<Glance>,
    /** What it really was, when the person said so. */
    val truth: String? = null,
    /** Taken back by the person; it does not count but stays in the file. */
    val removed: Boolean = false,
) {
    /** The first clear answer ends a scan; only when there is none does the last one count. */
    fun answer(model: Model): Answer? = glances.mapNotNull { it.answers[model] }.let { a -> a.firstOrNull { it.verdict != Verdict.UNCLEAR } ?: a.lastOrNull() }
}

/** The figures of one kind of scan for one model. */
class Score(checks: List<Check>, kind: Kind, model: Model) {
    private val answers = checks.filter { it.kind == kind && !it.removed }.mapNotNull { c -> c.answer(model)?.let { c to it } }
    val done = answers.size
    val fits = answers.count { it.second.verdict == Verdict.FITS }
    val unclear = answers.count { it.second.verdict == Verdict.UNCLEAR }
    val different = answers.count { it.second.verdict == Verdict.DIFFERENT }
    /** Unclear at the first look, also when the front cleared it up afterwards: each one holds up the cashier. */
    val hesitated = answers.count { it.first.glances.first().answers[model]?.verdict == Verdict.UNCLEAR }
    /** Of the scans that were stopped and whose item was named by the person: how often the app named the same one. */
    val known = answers.count { (c, a) -> a.verdict == Verdict.DIFFERENT && c.truth != null }
    val named = answers.count { (c, a) -> a.verdict == Verdict.DIFFERENT && c.truth != null && a.best.firstOrNull()?.item == c.truth }
    val sizeFound = checks.count { it.kind == kind && !it.removed && it.glances.lastOrNull()?.size == SizeSeen.OTHER }
}

enum class Mark { OPEN, MET, MISSED }

/** One pass mark of the plan. */
class Rule(val text: String, val now: String, val mark: Mark)

/** The pass marks of step 0, as written in the plan before the trial. */
object Trial {
    /** Allowed slips for the planned number of scans; more scans allow more in the same proportion. */
    private const val SWAPS_MISSED = 3
    private const val FALSE_ALARMS = 2
    private const val UNCLEAR = 20
    const val SECOND = 1000L
    /** The share of the scans that must be answered in time. */
    private const val IN_TIME = 95

    fun rules(checks: List<Check>, model: Model): List<Rule> {
        val normal = Score(checks, Kind.NORMAL, model)
        val swap = Score(checks, Kind.SWAP, model)
        val waits = waits(checks, model)
        val late = waits.count { it > SECOND }
        return listOf(
            Rule("At least 57 of 60 swapped labels found", "${swap.different} of ${swap.done}", mark(swap.done - swap.different, SWAPS_MISSED, swap.done, Kind.SWAP.goal)),
            Rule("At most 2 false alarms in 200 normal scans", "${normal.different} in ${normal.done}", mark(normal.different, FALSE_ALARMS, normal.done, Kind.NORMAL.goal)),
            Rule("At most 20 unclear in 200 normal scans", "${normal.hesitated} in ${normal.done}", mark(normal.hesitated, UNCLEAR, normal.done, Kind.NORMAL.goal)),
            Rule(
                "Answer within 1 second, in 95 of 100 scans", if (waits.isEmpty()) "no scans yet" else "${waits.size - late} of ${waits.size}, middle ${seconds(percent(waits, 50))}",
                (Kind.NORMAL.goal + Kind.SWAP.goal).let { goal -> mark(late, goal * (100 - IN_TIME) / 100, waits.size, goal) },
            ),
        )
    }

    fun result(rules: List<Rule>): Mark = when {
        rules.any { it.mark == Mark.MISSED } -> Mark.MISSED
        rules.all { it.mark == Mark.MET } -> Mark.MET
        else -> Mark.OPEN
    }

    /** From the beep to the answer for the first photo of every scan. */
    fun waits(checks: List<Check>, model: Model): List<Long> =
        checks.filter { !it.removed && it.kind != Kind.SIZE }.mapNotNull { it.glances.firstOrNull()?.waited(model) }.sorted()

    fun percent(sorted: List<Long>, share: Int): Long = sorted[(ceil(sorted.size * share / 100.0).toInt() - 1).coerceIn(sorted.indices)]

    fun seconds(ms: Long): String = "${ms / 1000}.${ms % 1000 / 100} s"

    /** Missed as soon as there are too many slips; met only once all the planned scans are done. */
    private fun mark(slips: Int, allowed: Int, done: Int, goal: Int): Mark = when {
        slips > maxOf(allowed, allowed * done / goal) -> Mark.MISSED
        done >= goal -> Mark.MET
        else -> Mark.OPEN
    }
}
