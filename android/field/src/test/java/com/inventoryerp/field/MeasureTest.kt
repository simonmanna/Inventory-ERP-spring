package com.inventoryerp.field

import com.inventoryerp.field.data.Choice
import com.inventoryerp.field.data.matching
import com.inventoryerp.field.data.Group
import com.inventoryerp.field.data.Job
import com.inventoryerp.field.data.Measure
import com.inventoryerp.field.data.Row
import com.inventoryerp.field.data.json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.math.BigDecimal

class MeasureTest {
    private var next = 0
    private fun row(a: String, b: String, pieces: Int? = null, label: String? = null) =
        Row("r${next++}", a, b, pieces ?: 1, if (pieces == null) Row.INFERRED else Row.STATED, label = label)

    private fun assertNumber(expected: String, actual: BigDecimal) = assertEquals(0, BigDecimal(expected).compareTo(actual))

    /** The same message the server's parser is tested with. */
    private fun staircase(): List<Group> {
        val file = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "backend/src/test/resources/measurements/staircase-message.txt") }.first { it.exists() }
        val size = Regex("""^\s*([\d.,]+)\s*[*x×]\s*([\d.,]+)\s*(?:(\d+)\s*pcs?)?\s*(.*)$""", RegexOption.IGNORE_CASE)
        val groups = mutableListOf<Group>()
        file.readLines().forEach { line ->
            val m = size.find(line)
            if (m == null) {
                if (line.isNotBlank()) groups += Group("g${groups.size}", line.trim())
            } else {
                val (a, b, n, label) = m.destructured
                groups[groups.lastIndex] = groups.last().let { it.copy(rows = it.rows + row(Measure.side(a)!!, Measure.side(b)!!, n.toIntOrNull(), label.trim().ifEmpty { null })) }
            }
        }
        return groups.filter { it.rows.isNotEmpty() }
    }

    @Test
    fun `the staircase from the message adds up to the figures of the server`() {
        val g = staircase()
        val t = Measure.totals("m", g)
        assertEquals(49, t.rows)
        assertEquals(105, t.pieces)
        assertEquals(21, t.guessed)
        assertNumber("63.9811", t.area)
        assertEquals(listOf("34.7775", "11.1716", "13.772", "4.26"), g.map { Measure.plain(Measure.totals("m", listOf(it)).area) })
        assertEquals("two sizes have the longer side second", 2, t.unchosen)
        // The landing's width copied into the skirting
        val skirting = g[2]
        val wrong = skirting.rows.indexOfFirst { it.sideA == "2.5" && it.sideB == "1.7" }
        assertTrue(Measure.UNUSUAL_WIDTH in Measure.warnings("m", skirting.rows)[wrong])
        val turned = skirting.rows.first { it.sideA == "0.15" }
        assertEquals("kept as measured", "1.93", turned.sideB)
        assertNull(turned.run)
    }

    @Test
    fun `sides are taken as the server takes them`() {
        assertEquals("1.87", Measure.side("1,870"))
        assertEquals("0.5", Measure.side(".5"))
        assertEquals("100", Measure.side("100"))
        listOf("", "0", "0.00", "1.23456", "123456", "-1", "1e3", "1.2.3").forEach { assertNull(it, Measure.side(it)) }
        assertEquals(5, Measure.pieces("5"))
        listOf("0", "", "100000", "1.5").forEach { assertNull(it, Measure.pieces(it)) }
        assertNumber("0.4114", Measure.area("cm", row("187", "44", 1).copy(sideB = "22")))
    }

    @Test
    fun `new figures need a new look, and a count is only sure when somebody counted`() {
        val r = row("0.15", "1.93").copy(runSide = "b", accepted = listOf(Measure.UNUSUAL_WIDTH))
        val changed = r.resized("0.15", "2", null, null)
        assertNull(changed.runSide)
        assertTrue(changed.accepted.isEmpty())
        assertTrue(changed.guessed)
        val same = r.resized("0.15", "1.93", null, null)
        assertEquals("b", same.runSide)
        assertEquals(r.accepted, same.accepted)
        assertEquals(Row.STATED, r.resized("0.15", "1.93", 1, null).source)
        assertEquals(Row.CONFIRMED, r.copy(originalText = "0.15 * 1.93").resized("0.15", "1.93", 1, null).source)
    }

    @Test
    fun `skirting follows the chosen steps and nothing else`() {
        val steps = Group("g", "Steps", listOf(row("1.87", "0.44", 5), row("1.87", "0.17", 6, "Riser"), row("1.0", "1.93"), row("0.4", "1.93", 2).copy(runSide = "b")))
        assertFalse(Measure.takesSkirting(steps.rows[1]))
        val made = Measure.skirting(steps, setOf(steps.rows[0].id, steps.rows[2].id, steps.rows[3].id), "0.15") { "n${next++}" }
        assertEquals("a row without a chosen length is left out", listOf("1.87", "1.93"), made.map { it.sideA })
        assertEquals(listOf(5, 2), made.map { it.pieces })
        assertEquals(steps.rows[0].id, made[0].sourceRowId)
    }

    @Test
    fun `nothing is sent while a count is a guess or a check is open`() {
        val job = Job(customer = "A", thickness = "20", groups = listOf(Group("g", "Steps", listOf(row("4.2", "0.4", 1), row("1.2", "0.4")))))
        assertEquals(listOf(Job.GUESSED, Job.UNCHECKED), job.missing())
        val rows = job.groups[0].rows
        val done = job.copy(groups = listOf(job.groups[0].copy(rows = listOf(rows[0].copy(accepted = listOf(Measure.VERY_LONG)), rows[1].copy(source = Row.CONFIRMED)))))
        assertTrue(done.missing().isEmpty())
        assertEquals(listOf(Job.NO_CUSTOMER, Job.NO_THICKNESS, Job.NO_ROWS), Job().missing())
        val copy = json.decodeFromString(Job.serializer(), json.encodeToString(Job.serializer(), done))
        assertEquals(done, copy)
        assertTrue(done.sameAs(copy))
        assertFalse(done.sameAs(job.copy(stone = "Red")))
        assertEquals("A\n20 mm\n\nSteps\n4.2 * 0.4 1pcs\n1.2 * 0.4 1pcs", done.asText())
    }

    @Test
    fun `only labels that say something new`() {
        assertEquals(listOf("Step", "Riser"), Measure.labels("Steps"))
        assertTrue(Measure.labels("Landings").isEmpty())
        assertTrue(Measure.labels("Semi circle skirting").isEmpty())
        assertEquals(4, Measure.labels("Entrance").size)
    }

    @Test
    fun `skirting is offered until it is there`() {
        val steps = Group("g", "Steps", listOf(Row("r", "1.5", "0.3")))
        assertTrue(Measure.offersSkirting(steps, listOf(steps)))
        assertFalse(Measure.offersSkirting(steps, listOf(steps, Group("s", "Skirting"))))
        assertFalse(Measure.offersSkirting(steps.copy(rows = listOf(Row("r", "1.5", "0.17", label = "Riser"))), listOf(steps)))
        assertFalse(Measure.offersSkirting(steps.copy(name = "Flooring"), listOf(steps)))
        assertFalse(Measure.offersSkirting(steps.copy(name = "Skirting"), listOf(steps)))
    }

    @Test
    fun `a customer is found by part of the name or by the number, however it is written`() {
        val all = listOf(Choice("1", "Kato Builders Ltd", "+256 772 123456"), Choice("2", "Kato John", "0701 555 000"), Choice("3", "Nobody"))
        assertEquals(listOf("1", "2"), all.matching("kato").map { it.id })
        assertEquals(listOf("2"), all.matching(" John ka").map { it.id })
        assertEquals(listOf("1"), all.matching("0772123").map { it.id })
        assertEquals(listOf("2"), all.matching("+256 701 555000").map { it.id })
        assertTrue(all.matching("k").isEmpty() && all.matching("07").isEmpty() && all.matching("").isEmpty())
    }
}
