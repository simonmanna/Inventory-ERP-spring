package com.poscafe.pos

import com.poscafe.pos.data.remote.PushRequest
import com.poscafe.pos.data.repo.CartEngine
import com.poscafe.pos.data.repo.CashSessionRepository
import com.poscafe.pos.data.repo.PaymentSums
import com.poscafe.pos.data.repo.RefundRepository
import com.poscafe.pos.data.repo.SaleRepository
import com.poscafe.pos.data.repo.SyncRepository
import com.poscafe.pos.data.repo.TillCurrencyEngine
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigDecimal

/**
 * ADR-S106 — a whole day on the phone in the company's money and two others (a strong one worth thousands of it, as the dollar in
 * shillings, and a weak one worth less than one, as the South Sudanese pound), from what the server sends to what goes back to
 * it: the phone opens a shift, sells, moves cash, refunds and closes, paying as the payment sheet does. The batch that
 * would go on the wire is compared with `android.json` (written when missing or with `UPDATE_GOLDEN=1`), and the backend
 * test replays it: the books must come to the phone's totals and to the phone's count of every drawer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class TillCurrencyGoldenTest : RecordedDay("pull.json") {

    private val pretty = Json { prettyPrint = true; prettyPrintIndent = "  " }

    private fun product(price: Int) = CartEngine.CartLine(
        lineId = "p$price", productId = "{{p$price}}", name = "Bottle $price", quantity = 1.0, baseUnitPrice = price.toDouble(),
    )

    /** Rings [lines] up as the sheet does: paid with [taken], the change given the way [way] names (else the first). */
    private suspend fun sell(
        lines: List<CartEngine.CartLine>,
        taken: List<SaleRepository.Tender>,
        way: String? = null,
        tip: Double = 0.0,
    ): SaleRepository.CompletedSale {
        val desk = desk()
        val sums = PaymentSums(CartEngine.totals(lines).total, tip, desk)
        val r = sums.result(taken)
        assertNull(r.problem)
        assertTrue("the bill is covered", r.complete)
        val ways = sums.changeWays(r)
        val change = (if (way == null) ways.firstOrNull() else ways.single { it.key == way })?.legs.orEmpty()
        assertNull(sums.result(taken, change).problem)
        return sales.checkout(
            cashier, lines, r.tenders, db.cashSessionDao().open()!!.id, tip = r.tip, change = change, orderType = "takeaway",
        )
    }

    private fun text(v: BigDecimal) = TillCurrencyEngine.input(v)

    @Test
    fun `a day in three currencies, from the server's rows to the batch it gets back`() = runBlocking {
        sync()
        assertEquals("both currencies are offered", setOf(strong, weak), sessions.till()!!.currencies.map { it.code }.toSet())

        // ---- the shift: 50 dollars from the safe, shillings and pounds brought in
        val options = sessions.openingOptions()
        assertEquals("only a safe or bank held in dollars", listOf("{{strongBank}}", "{{strongSafe}}"), options.otherSources[strong]!!.map { it.id }.sorted())
        assertEquals(setOf(strong, weak), options.otherDrawers["{{registerId}}"]!!.map { it.currency }.toSet())
        val shift = sessions.open(
            cashier, "{{registerId}}", 0.0, notes = "Dollar float from the safe",
            others = listOf(CashSessionRepository.OpeningCount(strong, BigDecimal("50"), "{{strongSafe}}")),
        )
        sessions.recordMovement(cashier, "pay_in", 200_000.0, "Change money", "{{equity}}")
        sessions.recordMovement(cashier, "pay_in", 10_000.0, "Small notes", "{{equity}}", currency = weak)
        val desk = desk()
        assertEquals(setOf(strong, weak), desk.cash.map { it.code }.toSet())
        assertEquals("100", text(desk.terms.rule!!.increment))
        val base = config.currencyCode

        // ---- sales
        val a = sell(listOf(product(35_000)), listOf(pay(desk, "10", strong)), way = strong)
        assertEquals("a dollar back, the rest in shillings", "1 / 100", a.changeLegs.joinToString(" / ") { text(it.amount) })
        val b = sell(listOf(product(120_875)), listOf(pay(desk, "5", strong), pay(desk, "101375", tile = "Mobile money")))
        assertEquals("nothing is rounded without shillings in cash", 120_875.0, b.totals.total, 0.0)
        val c = sell(listOf(product(35_000), product(39_285)), listOf(pay(desk, "20000", weak), pay(desk, "70000")))
        assertEquals("the shillings are rounded, so is the bill", 74_300.0, c.totals.total, 0.0)
        assertEquals("7700", c.changeLegs.joinToString { text(it.amount) })
        val d = sell(listOf(product(39_285)), listOf(pay(desk, "50000")))
        assertEquals(39_300.0, d.totals.total, 0.0)
        assertEquals(10_700.0, d.change, 0.0)
        sell(listOf(product(78_000)), listOf(pay(desk, "20", strong, tile = "Strong transfer")))
        val f = sell(listOf(product(35_000)), listOf(pay(desk, "40000")), tip = 2_000.0)
        assertEquals("the tip stays in the drawer", 3_000.0, f.change, 0.0)

        // ---- cash out, and goods back: the money goes back in shillings
        sessions.recordMovement(cashier, "pay_out", 20.0, "To the safe", "{{strongSafe}}", approval, currency = strong)
        val whole = refunds.refund(cashier, a.localId, "Wrong bottle", approval.managerId, approval.pin, stockDisposition = "no_return")
        assertEquals(35_000.0 to 35_000.0, whole.refund.amount to whole.refund.cashAmount)
        val part = refunds.refund(cashier, c.localId, "Broken", approval.managerId, approval.pin, listOf(RefundRepository.RefundLine(1, 1.0)), "no_return")
        assertEquals("cash goes back in steps too", 39_300.0 to 39_300.0, part.refund.amount to part.refund.cashAmount)

        val tipped = refunds.refund(cashier, f.localId, "Wrong bottle", approval.managerId, approval.pin, stockDisposition = "no_return")
        assertEquals("the tip goes back with it", "Hand back $base 35,000 and the tip of $base 2,000", RefundRepository.handBack(tipped, base))
        val g = sell(listOf(product(35_000)), listOf(pay(desk, "36500", tile = "Mobile money")), tip = 1_500.0)
        val h = sell(listOf(product(39_285), product(35_000)), listOf(pay(desk, "30000", tile = "Mobile money"), pay(desk, "50000")))
        assertEquals("what is left in cash is rounded", 74_300.0, h.totals.total, 0.0)
        val wallet = refunds.void(cashier, g.localId, "Never handed over", approval.managerId, approval.pin, "no_return")
        assertEquals("Return $base 36,500 by Mobile money", RefundRepository.handBack(wallet, base))
        val both = refunds.refund(cashier, h.localId, "Broken", approval.managerId, approval.pin, listOf(RefundRepository.RefundLine(1, 1.0)), "no_return")
        assertEquals("by what each paid, the cash in steps", "Hand back $base 20,900. Return $base 14,131.9 by Mobile money", RefundRepository.handBack(both, base))
        sessions.recordMovement(cashier, "pay_out", 25_000.0, "To the agent", "{{wallet}}", approval)

        // ---- the count: exactly what each drawer should hold
        val x = sessions.xReport()!!
        assertEquals("USD 50 + 10 − 1 + 5 − 20", "44", text(x.drawer(strong)!!.expected))
        assertEquals("30000", text(x.drawer(weak)!!.expected))
        // 200,000 − 100 + 62,300 + 39,300 + 35,000 + 2,000 tip − 35,000 − 39,300 − 35,000 − 2,000 tip + 44,300 − 20,900 − 25,000
        assertEquals(225_600.0, x.expectedCash, 0.0)
        // 101,375 + 36,500 − 36,500 + 30,000 − 14,131.90 + 25,000
        assertEquals("the dollar account is not counted in shillings", mapOf("{{wallet}}" to 142_243.1), x.expectedByAccount.filterValues { it != 0.0 })
        sessions.close(
            cashier, x.expectedCash, null, x.expectedByAccount.filterKeys { it == "{{wallet}}" }, emptyMap(), null,
            x.others.associate { it.currency to it.expected },
        )
        val z = sessions.zReport(shift.id)!!
        assertEquals(0.0, z.variance!!, 0.0)
        assertTrue(z.others.all { it.difference!!.signum() == 0 })

        // ---- the wire
        SyncRepository(api, db, config).pushAll()
        val pushed = api.pushed.single()
        assertEquals("one batch, in the order it happened", (1L..pushed.ops.size).toList(), pushed.ops.map { it.deviceSeq })
        recorded("android.json", pretty.encodeToString(PushRequest.serializer(), pushed))
    }
}
