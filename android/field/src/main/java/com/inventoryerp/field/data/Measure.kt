package com.inventoryerp.field.data

import kotlinx.serialization.Serializable
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * What is measured on site, and its arithmetic (ADR-S111). Sizes keep the order they were measured in and are never turned
 * round. The checks mirror `MeasurementMath` on the server, which works everything out again.
 */
@Serializable
data class Row(
    val id: String,
    /** As typed, with a decimal point; plain numbers only. */
    val sideA: String,
    val sideB: String,
    val pieces: Int = 1,
    /** `stated`: somebody counted. `inferred`: nobody did, 1 is a guess. `confirmed`: the guess was checked. */
    val source: String = INFERRED,
    /** The side that is the length: `a`, `b`, or null while nobody chose. */
    val runSide: String? = null,
    val label: String? = null,
    val originalText: String? = null,
    /** The checks a person accepted for these figures. */
    val accepted: List<String> = emptyList(),
    /** The step this skirting runs along. */
    val sourceRowId: String? = null,
) {
    val a: BigDecimal get() = BigDecimal(sideA)
    val b: BigDecimal get() = BigDecimal(sideB)
    val guessed: Boolean get() = source == INFERRED

    /** The length is the first side unless the second is longer: then a person must say. */
    val run: String? get() = runSide ?: if (b <= a) "a" else null

    /** New figures: what was accepted or chosen for the old ones no longer holds. */
    fun resized(sideA: String, sideB: String, pieces: Int?, label: String?): Row {
        val sizes = BigDecimal(sideA).compareTo(a) != 0 || BigDecimal(sideB).compareTo(b) != 0
        return copy(
            sideA = sideA, sideB = sideB, pieces = pieces ?: 1, label = label?.trim()?.ifEmpty { null },
            source = when {
                pieces == null -> INFERRED // left empty: still a guess
                pieces == this.pieces && !guessed -> source
                originalText != null -> CONFIRMED
                else -> STATED
            },
            runSide = if (sizes) null else runSide,
            accepted = if (sizes || (pieces ?: 1) != this.pieces || label.orEmpty() != this.label.orEmpty()) emptyList() else accepted,
        )
    }

    companion object {
        const val STATED = "stated"
        const val INFERRED = "inferred"
        const val CONFIRMED = "confirmed"
    }
}

@Serializable
data class Group(val id: String, val name: String, val rows: List<Row> = emptyList())

data class Totals(val rows: Int, val pieces: Int, val area: BigDecimal, val run: BigDecimal, val guessed: Int, val toCheck: Int, val unchosen: Int)

object Measure {
    const val UNUSUAL_WIDTH = "unusual_width"
    const val VERY_LONG = "very_long"
    const val VERY_NARROW = "very_narrow"
    const val REPEATED = "repeated"
    const val MAX_PIECES = 99_999

    private val LONG = BigDecimal("3.5")
    private val NARROW = BigDecimal("0.05")
    private val UNLIKE = BigDecimal("1.5")
    private val SIDE = Regex("\\d{1,5}(\\.\\d{1,4})?")

    fun factor(unit: String): BigDecimal = when (unit) {
        "cm" -> BigDecimal("0.01")
        "mm" -> BigDecimal("0.001")
        else -> BigDecimal.ONE
    }

    /** A typed side as the server takes it (up to 5 digits and 4 decimals, above 0), or null. */
    fun side(typed: String): String? {
        var s = typed.trim().replace(',', '.')
        if (s.startsWith(".")) s = "0$s"
        if (s.endsWith(".")) s = s.dropLast(1)
        if (!SIDE.matches(s)) return null
        val v = BigDecimal(s)
        return if (v.signum() > 0) plain(v) else null
    }

    fun pieces(typed: String): Int? = typed.trim().toIntOrNull()?.takeIf { it in 1..MAX_PIECES }

    fun plain(v: BigDecimal): String = if (v.signum() == 0) "0" else v.stripTrailingZeros().toPlainString()

    fun area(unit: String, r: Row): BigDecimal {
        val f = factor(unit)
        return BigDecimal(r.pieces).multiply(r.a.multiply(f)).multiply(r.b.multiply(f)).setScale(6, RoundingMode.HALF_UP)
    }

    fun run(unit: String, r: Row): BigDecimal =
        BigDecimal(r.pieces).multiply((if (r.run == "b") r.b else r.a).multiply(factor(unit))).setScale(6, RoundingMode.HALF_UP)

    fun warnings(unit: String, rows: List<Row>): List<List<String>> {
        val f = factor(unit)
        val widths = rows.map { it.a.min(it.b) }.sorted()
        val usual = when {
            widths.size < 3 -> null
            widths.size % 2 == 1 -> widths[widths.size / 2]
            else -> widths[widths.size / 2 - 1].add(widths[widths.size / 2]).divide(BigDecimal(2), 6, RoundingMode.HALF_UP)
        }
        val seen = HashSet<String>()
        return rows.map { r ->
            val narrow = r.a.min(r.b)
            buildList {
                if (usual != null && r.label.isNullOrBlank() && (narrow > usual.multiply(UNLIKE) || narrow.multiply(UNLIKE) < usual)) {
                    add(UNUSUAL_WIDTH)
                }
                if (r.a.max(r.b).multiply(f) > LONG) add(VERY_LONG)
                if (narrow.multiply(f) < NARROW) add(VERY_NARROW)
                if (!seen.add("${plain(r.a)}x${plain(r.b)}x${r.pieces}x${r.label.orEmpty().trim().lowercase()}")) add(REPEATED)
            }
        }
    }

    /** The checks of each row that nobody accepted yet. */
    fun open(unit: String, rows: List<Row>): List<List<String>> =
        warnings(unit, rows).mapIndexed { i, w -> if (rows[i].accepted.containsAll(w)) emptyList() else w }

    fun totals(unit: String, groups: List<Group>): Totals {
        val rows = groups.flatMap { it.rows }
        return Totals(
            rows = rows.size,
            pieces = rows.sumOf { it.pieces },
            area = rows.fold(BigDecimal.ZERO) { t, r -> t.add(area(unit, r)) },
            run = rows.fold(BigDecimal.ZERO) { t, r -> t.add(run(unit, r)) },
            guessed = rows.count { it.guessed },
            toCheck = groups.sumOf { g -> open(unit, g.rows).count { it.isNotEmpty() } },
            unchosen = rows.count { it.run == null },
        )
    }

    /** Skirting along the chosen rows, for the operator to look at and change before it is added. */
    fun skirting(group: Group, rowIds: Set<String>, width: String, newId: () -> String): List<Row> =
        group.rows.filter { it.id in rowIds && it.run != null }.map { r ->
            Row(
                id = newId(), sideA = if (r.run == "b") r.sideB else r.sideA, sideB = width, pieces = r.pieces, source = r.source,
                runSide = "a", label = r.label, sourceRowId = r.id,
            )
        }

    /** The group that the skirting of this one goes into. */
    fun skirtingName(group: Group): String = if (group.name.equals("Steps", true)) "Skirting" else "${group.name} skirting"

    fun isSkirting(group: Group): Boolean = group.name.contains("skirting", ignoreCase = true)

    /** The labels that say something new about a row of this group. In English in every language: the office reads them. */
    fun labels(group: String): List<String> = when {
        group.equals("Steps", true) -> listOf("Step", "Riser")
        group.equals("Semi circle", true) -> listOf("Step", "Landing")
        group in PLAIN || group.contains("skirting", true) -> emptyList()
        else -> listOf("Step", "Landing", "Riser", "Semi circle")
    }

    /** Groups whose name says it all. */
    private val PLAIN = setOf("Landings", "Counter tops", "Flooring")

    /** Whether to offer skirting beside the group: its rows have a length to run along, and it has none yet. */
    fun offersSkirting(group: Group, all: List<Group>): Boolean = !isSkirting(group) && group.name !in setOf("Counter tops", "Flooring") &&
        group.rows.any(::takesSkirting) && all.none { it.name == skirtingName(group) }

    /** A riser stands up: skirting does not run along it, so it starts unticked. */
    fun takesSkirting(r: Row): Boolean = r.label?.contains("riser", ignoreCase = true) != true
}
