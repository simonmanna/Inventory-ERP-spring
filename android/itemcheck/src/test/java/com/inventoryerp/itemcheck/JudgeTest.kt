package com.inventoryerp.itemcheck

import com.inventoryerp.itemcheck.core.Answer
import com.inventoryerp.itemcheck.core.Check
import com.inventoryerp.itemcheck.core.Glance
import com.inventoryerp.itemcheck.core.Item
import com.inventoryerp.itemcheck.core.Kind
import com.inventoryerp.itemcheck.core.Likeness
import com.inventoryerp.itemcheck.core.Mark
import com.inventoryerp.itemcheck.core.Memo
import com.inventoryerp.itemcheck.core.Memory
import com.inventoryerp.itemcheck.core.Model
import com.inventoryerp.itemcheck.core.Score
import com.inventoryerp.itemcheck.core.Trial
import com.inventoryerp.itemcheck.core.Verdict
import com.inventoryerp.itemcheck.eyes.Look
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JudgeTest {
    private val items = listOf(
        Item("W", "Clear Water 500 ml", "0.5"), Item("B", "Glen Example Whisky 750 ml", "40"), Item("B1", "Glen Example Whisky 1 L", "52"), Item("G", "Sample Gin 750 ml", "12"),
    )

    /** A look that points mostly along one axis. */
    private fun look(axis: Int, blur: Float = 0.3f) = Look.unit(FloatArray(8) { if (it == axis) 1f else blur })
    private fun memo(item: String, axis: Int, vararg words: String) = Memo(item, words.toSet(), listOf(look(axis)))
    private val memory = Memory(
        items,
        listOf(
            memo("W", 0, "CLEAR", "WATER", "SPRING"), memo("W", 1, "MINERAL", "WATER"),
            memo("B", 2, "GLEN", "EXAMPLE", "SCOTCH", "WHISKY"), memo("B", 3, "DISTILLED", "SCOTLAND"),
            memo("B1", 2, "GLEN", "EXAMPLE", "SCOTCH", "WHISKY"),
            memo("G", 4, "SAMPLE", "GIN", "JUNIPER"), memo("G", 5, "DISTILLED", "ENGLAND"),
        ),
    )

    private fun atBeep(claimed: String, photo: Memo) = memory.judge(claimed, listOf(photo))

    @Test
    fun anItemWithItsOwnBarcodeFits() {
        val a = atBeep("B", memo("?", 2, "GLEN", "EXAMPLE"))
        assertEquals(Verdict.FITS, a.verdict)
        assertEquals("B", a.own.item)
    }

    @Test
    fun waterOnWhiskyDoesNotFitAndIsNamed() {
        val a = atBeep("W", memo("?", 2, "GLEN", "EXAMPLE", "WHISKY"))
        assertEquals(Verdict.DIFFERENT, a.verdict)
        assertTrue(a.best.first().item in setOf("B", "B1"))
    }

    @Test
    fun aClearLookIsEnoughWithoutWords() {
        val clear = Memo("?", emptySet(), listOf(look(3, 0f)))
        assertEquals(Verdict.DIFFERENT, atBeep("W", clear).verdict)
        assertEquals(Verdict.FITS, atBeep("B", clear).verdict)
    }

    @Test
    fun onePhotoNeedsAWiderGapThanTwo() {
        // Nothing to read, and all the bottles look a little alike
        val dim = memo("?", 3)
        assertEquals(Verdict.UNCLEAR, atBeep("W", dim).verdict)
        assertEquals(Verdict.DIFFERENT, memory.judge("W", listOf(dim, dim)).verdict)
        assertEquals(Verdict.FITS, atBeep("B", dim).verdict)
    }

    @Test
    fun bothPhotosSpeakTogether() {
        // The barcode side looks like the whisky, the front like the water: neither outweighs the other
        val side = memo("?", 3)
        val front = memo("?", 0)
        val both = memory.judge("W", listOf(side, front))
        assertEquals(Verdict.FITS, both.verdict)
        assertEquals((atBeep("W", side).own.look + atBeep("W", front).own.look) / 2, both.own.look, 0.001f)
        // Words that only the whisky carries, read on the first photo, still count when the front is there
        val spoken = memory.judge("W", listOf(memo("?", 3, "SCOTCH", "WHISKY", "SCOTLAND"), front))
        assertEquals(Verdict.UNCLEAR to "B", spoken.verdict to spoken.best.first().item)
    }

    @Test
    fun aClearLookDoesNotWaitForTheWords() {
        assertEquals(Verdict.FITS, memory.atOnce("B", listOf(memo("?", 2)))?.verdict)
        assertEquals(null, memory.atOnce("W", listOf(memo("?", 2))))
        // As much like the one as like the other
        assertEquals(null, memory.atOnce("B", listOf(memo("?", 7))))
        assertTrue(atBeep("B", memo("?", 2)).atOnce)
        assertFalse(atBeep("W", memo("?", 2)).atOnce)
    }

    @Test
    fun wordsCanTakeBackWhatTheLookLetThrough() {
        val label = "CLEAR SPRING MINERAL SOURCE BOTTLED MOUNTAIN GLACIER STILL PURE NATURAL SODIUM CALCIUM".split(' ').toTypedArray()
        val memory = Memory(items, listOf(memo("W", 0, *label), memo("W", 1, *label), memo("B", 2), memo("B", 3)))
        val glass = Look.unit(FloatArray(8) { if (it == 2) 1f else if (it == 0) 0.7f else 0.3f })
        fun photo(vararg words: String) = listOf(Memo("?", words.toSet(), listOf(glass)))
        assertEquals(Verdict.FITS, memory.atOnce("B", photo())?.verdict)
        assertEquals(Verdict.FITS, memory.judge("B", photo("WATER")).verdict)
        val whole = memory.judge("B", photo(*label))
        assertEquals(Verdict.DIFFERENT to false, whole.verdict to whole.atOnce)
    }

    @Test
    fun anotherSizeOfTheSameItemIsNotAnotherItem() {
        val a = atBeep("B1", memo("?", 2, "GLEN", "EXAMPLE"))
        assertEquals(Verdict.FITS, a.verdict)
        assertFalse(a.best.any { it.item == "B" })
    }

    @Test
    fun somethingNeverSeenDoesNotFit() {
        val strange = Memo("?", emptySet(), listOf(look(7, 0f)))
        for (scan in listOf(listOf(strange), listOf(strange, strange))) assertEquals(Verdict.UNCLEAR, memory.judge("W", scan).verdict)
    }

    @Test
    fun aPhotoOfTheWrongThingIsFound() {
        val good = listOf(memo("W", 0), Memo("W", emptySet(), listOf(look(0, 0.35f))), memo("G", 4), Memo("G", emptySet(), listOf(look(4, 0.35f))))
        val wrong = Memo("W", emptySet(), listOf(look(4, 0.25f)))
        val memory = Memory(items, good + wrong)
        assertEquals(listOf(wrong), (good + wrong).filter(memory::odd))
        // One photo alone has nothing to be compared with
        assertFalse(Memory(items, listOf(memo("W", 0), memo("G", 4))).odd(memo("W", 4)))
    }

    // ---- the pass marks

    private fun check(n: Int, kind: Kind, verdict: Verdict, ms: Long = 700, removed: Boolean = false, truth: String? = null) = Check(
        "$kind$n", 0, kind, "1", "W", truth = truth, removed = removed,
        glances = listOf(Glance("p", mapOf(Model.DINO to Answer(verdict, Likeness("W", 0.5f, 0f), listOf(Likeness("B", 0.8f, 0f)))), 200, ms - 200, mapOf(Model.DINO to 100))),
    )

    private fun trial(found: Int, swaps: Int, alarms: Int, unclear: Int, normal: Int, slow: Int = 0) = List(swaps) {
        check(it, Kind.SWAP, if (it < found) Verdict.DIFFERENT else Verdict.FITS)
    } + List(normal) { check(it, Kind.NORMAL, if (it < alarms) Verdict.DIFFERENT else if (it < alarms + unclear) Verdict.UNCLEAR else Verdict.FITS, if (it < slow) 1500 else 700) }

    private fun marks(checks: List<Check>) = Trial.rules(checks, Model.DINO).map { it.mark }

    @Test
    fun justPassed() {
        val checks = trial(57, 60, 2, 20, 200, slow = 13)
        assertEquals(List(4) { Mark.MET }, marks(checks))
        assertEquals(Mark.MET, Trial.result(Trial.rules(checks, Model.DINO)))
    }

    @Test
    fun justNotPassed() {
        assertEquals(listOf(Mark.MISSED, Mark.MET, Mark.MET, Mark.MET), marks(trial(56, 60, 2, 20, 200)))
        assertEquals(listOf(Mark.MET, Mark.MISSED, Mark.MET, Mark.MET), marks(trial(57, 60, 3, 20, 200)))
        assertEquals(listOf(Mark.MET, Mark.MET, Mark.MISSED, Mark.MET), marks(trial(57, 60, 2, 21, 200)))
        assertEquals(listOf(Mark.MET, Mark.MET, Mark.MET, Mark.MISSED), marks(trial(57, 60, 2, 20, 200, slow = 14)))
    }

    @Test
    fun tooManySlipsEndItEarly() {
        assertEquals(listOf(Mark.OPEN, Mark.OPEN, Mark.OPEN, Mark.OPEN), marks(trial(10, 10, 1, 5, 50)))
        assertEquals(listOf(Mark.MISSED, Mark.OPEN, Mark.OPEN, Mark.OPEN), marks(trial(6, 10, 1, 5, 50)))
        assertEquals(Mark.OPEN, Trial.result(Trial.rules(emptyList(), Model.DINO)))
    }

    @Test
    fun scansTakenBackDoNotCount() {
        val checks = trial(60, 60, 0, 0, 200) + List(9) { check(1000 + it, Kind.NORMAL, Verdict.DIFFERENT, removed = true) }
        assertEquals(Mark.MET, Trial.result(Trial.rules(checks, Model.DINO)))
        assertEquals(200, Score(checks, Kind.NORMAL, Model.DINO).done)
    }

    @Test
    fun aScanThatNeededTheFrontCountsAsUnclear() {
        val cleared = check(1, Kind.NORMAL, Verdict.UNCLEAR).let { c -> c.copy(glances = c.glances + check(1, Kind.NORMAL, Verdict.FITS).glances) }
        val s = Score(listOf(cleared, check(2, Kind.NORMAL, Verdict.FITS)), Kind.NORMAL, Model.DINO)
        assertEquals(listOf(1, 0, 2), listOf(s.hesitated, s.unclear, s.fits))
        assertEquals("1 in 2", Trial.rules(listOf(cleared, check(2, Kind.NORMAL, Verdict.FITS)), Model.DINO)[2].now)
    }

    @Test
    fun aClearFirstAnswerIsNotOverturnedByAFrontAnotherModelAskedFor() {
        val c = check(1, Kind.SWAP, Verdict.DIFFERENT).let { c -> c.copy(glances = c.glances + check(1, Kind.SWAP, Verdict.UNCLEAR).glances) }
        assertEquals(Verdict.DIFFERENT, c.answer(Model.DINO)?.verdict)
        assertEquals(null, c.answer(Model.MOBILE))
    }

    @Test
    fun namingCountsOnlyWhereThePersonSaidWhatItWas() {
        val checks = listOf(check(1, Kind.SWAP, Verdict.DIFFERENT, truth = "B"), check(2, Kind.SWAP, Verdict.DIFFERENT, truth = "G"), check(3, Kind.SWAP, Verdict.DIFFERENT))
        val s = Score(checks, Kind.SWAP, Model.DINO)
        assertEquals(1 to 2, s.named to s.known)
    }

    @Test
    fun theWaitEndsWithTheAnswer() {
        val slow = check(1, Kind.NORMAL, Verdict.FITS, ms = 1500).glances[0]
        assertEquals(1500, slow.waited(Model.DINO))
        assertEquals(300, slow.copy(answers = slow.answers.mapValues { it.value.copy(atOnce = true) }).waited(Model.DINO))
    }

    @Test
    fun percents() {
        assertEquals(50L, Trial.percent((1L..100L).toList(), 50))
        assertEquals(95L, Trial.percent((1L..100L).toList(), 95))
        assertEquals(7L, Trial.percent(listOf(7L), 95))
        assertEquals("0.7 s", Trial.seconds(749))
    }
}
