package com.poscafe.pos

import com.poscafe.pos.data.repo.PaymentDesk
import com.poscafe.pos.data.repo.PaymentSums
import com.poscafe.pos.data.repo.SaleRepository
import com.poscafe.pos.data.repo.SaleRepository.Tender
import com.poscafe.pos.data.repo.TillCurrencyEngine
import com.poscafe.pos.data.repo.TillCurrencyEngine.CashRule
import com.poscafe.pos.data.repo.TillCurrencyEngine.ChangeLeg
import com.poscafe.pos.data.repo.TillCurrencyEngine.Currency
import com.poscafe.pos.data.repo.TillCurrencyEngine.Rate
import com.poscafe.pos.data.repo.TillPayment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

/**
 * A bill paid at the phone in several currencies (ADR-S106): what is left for the next payment, what goes back, and what
 * the sale sends and keeps. The sums behind it are held to the server's by [TillCurrencyEngineTest].
 */
class TillPaymentTest {

    private val hundred = CashRule(BigDecimal("100"), "nearest", false)
    private val ugx = Currency("UGX", 0)

    private fun dec(v: String) = BigDecimal(v)
    private fun plain(v: BigDecimal) = TillCurrencyEngine.input(v)
    private fun usd(buy: String, sell: String = buy) = Currency("USD", 2, listOf(100, 50, 20, 10, 5, 1).map { BigDecimal(it) }, true,
        Rate("usd-buy", dec(buy), null), Rate("usd-sell", dec(sell), null))
    private fun ssp(buy: String, sell: String = buy) = Currency("SSP", 2, listOf(1000, 500, 100, 50, 25, 20, 10, 5, 1).map { BigDecimal(it) }, true,
        Rate("ssp-buy", dec(buy), null), Rate("ssp-sell", dec(sell), null))

    private fun desk(vararg currencies: Currency, rule: CashRule? = hundred) = PaymentDesk(
        terms = TillPayment.Terms("UGX", 0, rule), base = ugx,
        cash = currencies.toList(), offered = currencies.toList(), change = currencies.toList(),
    )

    private fun own(method: String, amount: String, account: String? = null) = Tender(method, dec(amount).toDouble(), accountId = account)
    private fun other(c: Currency, amount: String, method: String = "cash", account: String? = null) = Tender(
        method, TillCurrencyEngine.valueAt(dec(amount), c.buy!!.rate, 0).toDouble(), null, account, c.code, dec(amount), c.buy!!.rateId, c.buy!!.rate)

    /** Paid as [taken] with the change given as [change] (none: the first way): what the sale sends. */
    private fun wire(desk: PaymentDesk, total: String, taken: List<Tender>, tip: String = "0", change: List<ChangeLeg>? = null): Wire {
        val sums = PaymentSums(dec(total), dec(tip), desk)
        val open = sums.result(taken)
        val legs = change ?: sums.changeWays(open).firstOrNull()?.legs.orEmpty()
        val r = sums.result(taken, legs)
        assertNull(r.problem)
        assertTrue("the bill is covered", r.complete)
        val cashTip = if (r.tip?.method == "cash") dec(tip) else BigDecimal.ZERO
        val booked = TillPayment.book(r.settled, cashTip, legs, desk.terms)
        return Wire(
            plain(r.settled.due), TillPayment.tendersJson(booked.legs, booked.named).toString(),
            TillPayment.changeJson(booked.change).toString(), booked.amountTendered?.let(::plain),
            TillPayment.tendersJson(booked.legs, booked.named, own = true, cashTip = cashTip).toString(),
            TillPayment.changeJson(booked.change, own = true).toString(),
        )
    }

    private data class Wire(val total: String, val tenders: String, val change: String, val amountTendered: String?, val ownTenders: String, val ownChange: String) {
        val moves: Map<String, String> get() = TillPayment.cashMoves(ownTenders, ownChange, "UGX").mapValues { TillCurrencyEngine.input(it.value) }
    }

    // ------------------------------------------------------------------ the owner's examples, cash in steps of 100

    @Test
    fun `dollars and the rest by mobile money`() {
        val d = desk(usd("3750"))
        val taken = listOf(other(usd("3750"), "5"))
        val rest = PaymentSums(dec("120875"), BigDecimal.ZERO, d).remaining(taken, "mobile_money", false)
        assertEquals("102125", plain(rest))
        val w = wire(d, "120875", taken + own("mobile_money", plain(rest), "wallet"))
        assertEquals("120875", w.total)
        assertEquals("""[{"method":"cash","amount":18750,"tenderCurrency":"USD","tenderAmount":5,"rateId":"usd-buy"},""" +
            """{"method":"mobile_money","amount":102125,"accountId":"wallet"}]""", w.tenders)
        assertEquals(mapOf("USD" to "5"), w.moves)
    }

    @Test
    fun `too many dollars, change in shillings`() {
        val d = desk(usd("3750"))
        val w = wire(d, "120875", listOf(other(usd("3750"), "35")))
        assertEquals("120875", w.total)
        assertEquals("""[{"method":"cash","amount":120875,"tenderCurrency":"USD","tenderAmount":35,"rateId":"usd-buy"}]""", w.tenders)
        assertEquals("""[{"currency":"UGX","amount":10400}]""", w.change)
        assertEquals(mapOf("USD" to "35", "UGX" to "-10400"), w.moves)
    }

    @Test
    fun `dollars and the rest in shillings, in steps`() {
        val d = desk(usd("3755"))
        val taken = listOf(other(usd("3755"), "10"))
        val sums = PaymentSums(dec("120875"), BigDecimal.ZERO, d)
        assertEquals("83300", plain(sums.remaining(taken, "cash", false)))
        val w = wire(d, "120875", taken + own("cash", "100000"))
        assertEquals("the shillings are rounded, so is the bill", "120850", w.total)
        assertEquals("""[{"method":"cash","amount":37550,"tenderCurrency":"USD","tenderAmount":10,"rateId":"usd-buy"},""" +
            """{"method":"cash","amount":83300,"tenderAmount":100000}]""", w.tenders)
        assertEquals("""[{"currency":"UGX","amount":16700}]""", w.change)
        assertEquals(mapOf("USD" to "10", "UGX" to "83300"), w.moves)
    }

    @Test
    fun `change in the dollars that were too much, the rest in shillings`() {
        val d = desk(usd("3900", "3950"), ssp("0.6"))
        val sums = PaymentSums(dec("150000"), BigDecimal.ZERO, d)
        val taken = listOf(other(usd("3900", "3950"), "50"))
        val ways = sums.changeWays(sums.result(taken))
        assertEquals(listOf("UGX", "USD", "SSP"), ways.map { it.key })
        assertEquals("USD 11 + UGX 1600", ways[1].legs.joinToString(" + ") { "${it.currency} ${plain(it.amount)}" })
        val w = wire(d, "150000", taken, change = ways[1].legs)
        assertEquals("""[{"currency":"USD","amount":11,"rateId":"usd-sell"},{"currency":"UGX","amount":1600}]""", w.change)
        assertEquals("the phone also keeps what each part was worth", """[{"currency":"USD","amount":11,"rateId":"usd-sell","value":43450,"rate":3950},""" +
            """{"currency":"UGX","amount":1600,"value":1600}]""", w.ownChange)
        assertEquals(mapOf("USD" to "39", "UGX" to "-1600"), w.moves)
    }

    @Test
    fun `shillings paid, dollars given back`() {
        val d = desk(usd("3900", "3950"))
        val change = listOf(ChangeLeg("USD", dec("5"), dec("19750"), "usd-sell"), ChangeLeg("UGX", dec("17000"), dec("17000")))
        val w = wire(d, "63250", listOf(own("cash", "100000")), change = change)
        assertEquals("63300", w.total)
        assertEquals("""[{"method":"cash","amount":63300,"tenderAmount":100000}]""", w.tenders)
        assertNull("what was handed over stands on the payment", w.amountTendered)
        assertEquals(mapOf("UGX" to "83000", "USD" to "-5"), w.moves)
    }

    @Test
    fun `a bank account held in dollars gives no change, and a rest no coin pays is dropped`() {
        val d = desk(usd("3900"))
        val sums = PaymentSums(dec("150000"), BigDecimal.ZERO, d)
        val left = sums.remaining(emptyList(), "bank", true)
        val amount = TillCurrencyEngine.amountWithin(left, dec("3900"), 2, 0)
        assertEquals("38.46", plain(amount))
        val w = wire(d, "150000", listOf(other(usd("3900"), "38.46", "bank", "bank-usd")))
        assertEquals("149994", w.total)
        assertEquals("""[{"method":"bank","amount":149994,"accountId":"bank-usd","tenderCurrency":"USD","tenderAmount":38.46,"rateId":"usd-buy"}]""", w.tenders)
        assertEquals("nothing went through the drawer", emptyMap<String, String>(), w.moves)
        assertEquals("A bank payment cannot be more than what is owed", sums.result(listOf(other(usd("3900"), "39", "bank"))).problem)
    }

    // ------------------------------------------------------------------ shillings only: as before

    @Test
    fun `a sale in shillings sends what it always sent`() {
        val d = desk(usd("3900"))
        val w = wire(d, "39285", listOf(own("cash", "50000")))
        assertEquals("39300", w.total)
        assertEquals("""[{"method":"cash","amount":39300}]""", w.tenders)
        assertEquals("[]", w.change)
        assertEquals("50000", w.amountTendered)
        assertEquals(mapOf("UGX" to "39300"), w.moves)
        val card = wire(d, "39285", listOf(own("card", "39285")))
        assertEquals("only cash is rounded", "39285" to null, card.total to card.amountTendered)
    }

    @Test
    fun `without rounding the legs are those the till made before`() {
        val d = desk(rule = null)
        for ((total, taken) in listOf(
            "50000" to listOf(own("card", "20000"), own("cash", "50000")),
            "50000" to listOf(own("cash", "20000"), own("cash", "40000")),
            "50000" to listOf(own("cash", "50000")),
        )) {
            val before = SaleRepository.settleExactly(taken, total.toDouble(), 1.0)
            val now = TillPayment.book(PaymentSums(dec(total), BigDecimal.ZERO, d).result(taken).settled, BigDecimal.ZERO, emptyList(), d.terms)
            assertEquals("$total $taken", before.map { it.method to it.amount }, now.legs.map { it.tender.method to it.pays.toDouble() })
        }
    }

    @Test
    fun `the bill is at the currency's decimals, a hidden fraction does not reach the payment`() {
        val d = desk(rule = null)
        val w = wire(d, "7626.271186", listOf(own("mobile_money", "7626", "wallet")))
        assertEquals("7626", w.total)
    }

    // ------------------------------------------------------------------ tips

    @Test
    fun `a cash tip stays in the drawer and is no change`() {
        val d = desk(usd("3900"))
        val sums = PaymentSums(dec("120875"), dec("2000"), d)
        val taken = listOf(other(usd("3900"), "10"))
        assertEquals("a payment in dollars covers the bill only", "81875", plain(sums.remaining(taken, "cash", true)))
        assertEquals("shillings cover the tip too", "83900", plain(sums.remaining(taken, "cash", false)))
        val w = wire(d, "120875", taken + own("cash", "90000"), tip = "2000")
        assertEquals("""[{"method":"cash","amount":39000,"tenderCurrency":"USD","tenderAmount":10,"rateId":"usd-buy"},""" +
            """{"method":"cash","amount":81900,"tenderAmount":90000}]""", w.tenders)
        assertEquals("""[{"currency":"UGX","amount":6100}]""", w.change)
        assertEquals("the tip has a drawer row of its own", mapOf("USD" to "10", "UGX" to "81900"), w.moves)
    }

    @Test
    fun `a cash tip needs shillings, a card can carry it`() {
        val d = desk(usd("3900"))
        val sums = PaymentSums(dec("39000"), dec("2000"), d)
        val dollars = listOf(other(usd("3900"), "10"))
        assertTrue(!sums.result(dollars).complete)
        assertEquals("2000", plain(sums.remaining(dollars, "cash", false)))
        assertTrue(sums.result(dollars + own("cash", "2000")).problem!!.startsWith("A cash tip is kept from cash in UGX"))
        val card = sums.result(dollars + own("card", "2000"))
        assertNull(card.problem)
        assertEquals("card", card.tip!!.method)
        assertEquals("the card paid the tip only", 1, card.settled.legs.size)
        val too = sums.result(listOf(other(usd("3900"), "20")))
        assertTrue("dollars given too much are no tip", too.complete && too.problem != null)
    }

    @Test
    fun `a card tip in shillings goes with the card as before`() {
        val d = desk(rule = null)
        val r = PaymentSums(dec("50000"), dec("2500"), d).result(listOf(own("cash", "30000"), own("card", "22500")))
        assertNull(r.problem)
        assertEquals(listOf("cash" to "30000", "card" to "20000"), r.settled.legs.map { it.tender.method to plain(it.pays) })
        assertEquals("0", plain(r.changeDue))
    }

    @Test
    fun `mobile money of more than the rest sends the cash before it back`() {
        val d = desk()
        fun paid(vararg taken: Tender) = PaymentSums(dec("15250"), BigDecimal.ZERO, d).result(taken.toList())
        fun legs(r: PaymentSums.Result) = r.settled.legs.joinToString { "${it.tender.method} ${plain(it.pays)}" }
        val r = paid(own("cash", "10000"), own("mobile_money", "10000"))
        assertNull(r.problem)
        assertEquals("the cash pays the rest, in steps", "cash 5300, mobile_money 10000", legs(r))
        assertEquals("15300" to "4700", plain(r.settled.due) to plain(r.changeDue))
        assertEquals("""[{"method":"cash","amount":5300},{"method":"mobile_money","amount":10000}]""",
            wire(d, "15250", listOf(own("cash", "10000"), own("mobile_money", "10000"))).tenders)
        assertEquals("the first cash first", "cash 5000, cash 300, mobile_money 10000",
            legs(paid(own("cash", "5000"), own("cash", "2000"), own("mobile_money", "10000"))))
        val tooMuch = "A mobile money payment cannot be more than what is owed"
        assertEquals("the cash does not reach the next step", tooMuch, paid(own("cash", "5260"), own("mobile_money", "10000")).problem)
        assertEquals("nothing is left for the cash", tooMuch, paid(own("cash", "5000"), own("mobile_money", "15250")).problem)
        assertEquals("next to dollars every payment says what it paid", tooMuch,
            PaymentSums(dec("50000"), BigDecimal.ZERO, desk(usd("3900"))).result(listOf(other(usd("3900"), "5"), own("cash", "20000"), own("mobile_money", "20000"))).problem)
    }

    // ------------------------------------------------------------------ what is refused

    @Test
    fun `what the server would never take is refused at the till`() {
        val c = usd("3900")
        val sums = PaymentSums(dec("40000"), BigDecimal.ZERO, desk(c))
        assertEquals("A card payment is taken in UGX only", sums.result(listOf(other(c, "10", "card", "usd-card"), own("cash", "1000"))).problem)
        assertEquals("UGX amounts have no decimals", sums.result(listOf(other(c, "10"), own("cash", "1000.5"))).problem)
        assertEquals("a tip as well", "UGX amounts have no decimals",
            PaymentSums(dec("40000"), dec("500.5"), desk(c)).result(listOf(other(c, "10"), own("cash", "2000"))).problem)
        assertNull("in shillings alone the bill is settled as always", sums.result(listOf(own("cash", "40000.5"))).problem)
        val cents = PaymentDesk(TillPayment.Terms("EUR", 2, null), Currency("EUR", 2), listOf(c), listOf(c), listOf(c))
        assertEquals("EUR amounts take at most 2 decimals",
            PaymentSums(dec("40000"), BigDecimal.ZERO, cents).result(listOf(other(c, "10"), own("cash", "1000.555"))).problem)
    }

    @Test
    fun `a cash tip is never taken out of what the dollars were too much`() {
        val c = usd("3900")
        // 12 dollars are 5,925 over a bill of 40,875; 1,000 shillings on top are no tip of 6,000
        val r = PaymentSums(dec("40875"), dec("6000"), desk(c)).result(listOf(other(c, "12"), own("cash", "1000")))
        assertTrue(r.complete)
        assertTrue("${r.problem}", r.problem!!.startsWith("A cash tip is kept from cash in UGX"))
        val shillings = PaymentSums(dec("40875"), dec("6000"), desk(c)).result(listOf(other(c, "10"), own("cash", "8000")))
        assertNull("the shillings pay the rest and the tip", shillings.problem)
        assertEquals("cash", shillings.tip!!.method)
    }

    @Test
    fun `payments that do not add up are refused in words`() {
        val d = desk(usd("3900"))
        val sums = PaymentSums(dec("50000"), BigDecimal.ZERO, d)
        assertEquals("not covered yet, nothing wrong with it", null to false,
            sums.result(listOf(own("card", "20000"))).let { it.problem to it.complete })
        assertEquals("A card payment cannot be more than what is owed", sums.result(listOf(own("card", "60000"))).problem)
        val covered = listOf(other(usd("3900"), "20"))
        assertEquals("The bill was covered before the last payment. Take that payment off", sums.result(covered + own("cash", "1000")).problem)
        val change = listOf(ChangeLeg("UGX", dec("20000"), dec("20000")))
        assertEquals("The change does not add up to UGX 28,000", sums.result(covered, change).problem)
        val short = TillPayment.settle(dec("50000"), listOf(own("cash", "10000")), d.terms)
        assertNotNull(TillPayment.problem(short, BigDecimal.ZERO, emptyList(), d.terms))
    }

    // ------------------------------------------------------------------ every sale can be settled

    @Test
    fun `any bill can be paid in any mix, with every shilling amount in steps`() {
        var sales = 0
        val rules = listOf(hundred, CashRule(BigDecimal("500"), "down", false), CashRule(BigDecimal("50"), "up", true), null)
        for (rule in rules) for (rate in listOf("3750", "3755", "3777.77", "0.6", "0.58")) {
            val c = if (rate.startsWith("0")) ssp(rate) else usd(rate)
            val d = desk(c, rule = rule)
            for (total in listOf("700", "1530", "18750", "39285", "63250", "120875", "999999")) {
                val sums = PaymentSums(dec(total), BigDecimal.ZERO, d)
                val note = c.faces.last { TillCurrencyEngine.valueAt(it, c.buy!!.rate, 0).signum() > 0 }
                val part = TillCurrencyEngine.largestPayable(dec(total).divide(dec("2").multiply(c.buy!!.rate), 2, java.math.RoundingMode.DOWN), c.faces, 2)
                val starts = listOfNotNull(emptyList(), listOf(own("mobile_money", "300")), listOf(own("cash", "500")),
                    part.takeIf { it.signum() > 0 }?.let { listOf(other(c, plain(it))) })
                for (start in starts) for (last in listOf("mobile_money", "cash", "other", "other too much")) {
                    val foreign = last.startsWith("other")
                    val method = if (last == "mobile_money") last else "cash"
                    val left = sums.remaining(start, method, foreign)
                    val taken = start + when {
                        left.signum() == 0 -> emptyList()
                        !foreign -> listOf(own(method, plain(left)))
                        else -> {
                            val need = TillCurrencyEngine.amountCovering(left, c.buy!!.rate, 2, 0)
                            listOf(other(c, plain(if (last == "other") need else need.divide(note, 0, java.math.RoundingMode.UP).multiply(note).add(note))))
                        }
                    }
                    val at = "$rule $rate $total $start $last"
                    val open = sums.result(taken)
                    assertTrue(at, open.complete)
                    for (legs in sums.changeWays(open).map { it.legs }.ifEmpty { listOf(emptyList()) }) {
                        val r = sums.result(taken, legs)
                        assertNull("$at $legs", r.problem)
                        val booked = TillPayment.book(r.settled, BigDecimal.ZERO, legs, d.terms)
                        assertEquals("$at: the payments pay the bill", 0, r.settled.due.compareTo(booked.legs.fold(BigDecimal.ZERO) { a, l -> a.add(l.pays) }))
                        if (rule != null) {
                            // a payment too small for one step down stays as it is: a bill is never rounded to nothing
                            val shillings = booked.change.filter { it.currency == "UGX" }.map { it.amount } +
                                booked.legs.filter { it.ownCash && it.tender !in start }.map { it.worth }
                                    .filter { TillCurrencyEngine.steps(it, rule).signum() > 0 }
                            shillings.forEach { assertEquals("$at: $it", 0, it.remainder(rule.increment).signum()) }
                        }
                        sales++
                    }
                }
            }
        }
        assertTrue("$sales sales", sales > 2000)
    }

    // ------------------------------------------------------------------ what the phone kept

    @Test
    fun `a sale from before other currencies counts as it did`() {
        val old = """[{"method":"cash","amount":104.391},{"method":"card","amount":50.0,"accountId":"a"}]"""
        assertEquals(mapOf("UGX" to "104.391"), TillPayment.cashMoves(old, null, "UGX").mapValues { plain(it.value) })
        assertEquals(emptyMap<String, BigDecimal>(), TillPayment.cashMoves("broken", null, "UGX"))
        val t = TillPayment.tendersOf("""[{"method":"cash","amount":37550,"tenderCurrency":"USD","tenderAmount":10,"rateId":"r","rate":3755}]""").single()
        assertEquals("USD 10 at 3755 = 37550", "${t.currency} ${plain(t.tenderAmount!!)} at ${plain(t.rate!!)} = ${plain(t.amount)}")
    }

    @Test
    fun `what the payments cover above the bill is the tip on the card`() {
        fun tip(total: String, tenders: String) = TillPayment.tipOf(TillPayment.paidOf(tenders, total.toDouble()))
        val card = """{"method":"card","amount":22000.0,"accountId":"a"}"""
        assertEquals(SaleRepository.Tip(2_000.0, "card"), tip("35000", """[{"method":"cash","amount":15000},$card]"""))
        assertNull("no tip", tip("37000", """[{"method":"cash","amount":15000},$card]"""))
        assertNull("the change is not one", tip("35000", """[{"method":"cash","amount":35000,"tenderAmount":50000}]"""))
        assertNull("a fraction of a cent is none", tip("104.390997", """[{"method":"card","amount":104.391,"accountId":"a"}]"""))
        // kept with its payment since: nothing to guess, also when a second wallet took it
        val two = """[{"method":"mobile_money","amount":2000,"tip":2000,"accountId":"a"},{"method":"mobile_money","amount":35000,"accountId":"b"}]"""
        val paid = TillPayment.paidOf(two, 35_000.0)
        assertEquals(SaleRepository.Tip(2_000.0, "mobile_money"), TillPayment.tipOf(paid))
        assertEquals("what each paid of the bill", "a 0, b 35000", paid.joinToString { "${it.accountId} ${plain(it.ofBill)}" })
    }

    @Test
    fun `the payment the change comes from is booked last, as the server does`() {
        val usd = usd("3750")
        val d = desk(usd, ssp("0.6"))
        val w = wire(d, "74285", listOf(own("cash", "10000"), other(usd, "20")))
        assertEquals("""[{"method":"cash","amount":10000},{"method":"cash","amount":64285,"tenderCurrency":"USD","tenderAmount":20,"rateId":"usd-buy"}]""", w.tenders)
        // mobile money takes the place of cash taken before it: the change comes from the cash, here in dollars
        val dollars = listOf(ChangeLeg("USD", dec("2"), dec("7500"), "usd-sell", dec("3750")), ChangeLeg("UGX", dec("3200"), dec("3200")))
        val back = wire(d, "74285", listOf(own("cash", "50000"), own("mobile_money", "35000", "wallet")), change = dollars)
        assertEquals("""[{"method":"mobile_money","amount":35000,"accountId":"wallet"},{"method":"cash","amount":39300,"tenderAmount":50000}]""", back.tenders)
        assertEquals(mapOf("UGX" to "46800", "USD" to "-2"), back.moves)
    }
}
