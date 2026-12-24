package com.poscafe.pos

import com.poscafe.pos.data.repo.CartEngine
import com.poscafe.pos.data.repo.CartEngine.CartLine
import com.poscafe.pos.data.repo.RefundEngine
import com.poscafe.pos.data.repo.RefundEngine.Before
import com.poscafe.pos.data.repo.RefundEngine.Bill
import com.poscafe.pos.data.repo.RefundEngine.Line
import com.poscafe.pos.data.repo.RefundEngine.Payment
import com.poscafe.pos.data.repo.TillCurrencyEngine
import com.poscafe.pos.data.repo.TillCurrencyEngine.CashRule
import com.poscafe.pos.data.repo.TillPayment.Terms
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.util.Random

/**
 * What a refund gives back on each payment, for cases with a figure to check. That the server comes to the same is held by
 * the recorded refunds ([RefundDayTest] and the backend's `PosTillCurrencyPhoneIT`).
 */
class RefundEngineTest {

    private val hundred = Terms("UGX", 0, CashRule(BigDecimal("100"), "nearest", false))
    private val exact = Terms("UGX", 0, null)

    private fun dec(v: String) = BigDecimal(v)
    private fun plain(v: BigDecimal) = TillCurrencyEngine.input(v)
    private fun line(value: String, quantity: String = "1", tax: String = "0") = Line(dec(quantity), dec(value), dec(tax))
    private fun cash(amount: String, foreign: Boolean = false) = Payment(dec(amount), cash = true, foreign = foreign)
    private fun other(amount: String) = Payment(dec(amount), cash = false)
    private fun bill(vararg goods: Line, paid: List<Payment>, rounding: String = "0", service: Line? = null) =
        Bill(goods.toList(), service, dec(rounding), paid).also {
            assertEquals("the payments pay the bill", 0, it.total.compareTo(paid.fold(BigDecimal.ZERO) { a, p -> a.add(p.amount) }))
        }

    /** Refunds [parts] of the bill one after the other: "off the bill = by payment, cash handed out" for each. */
    private fun refunds(bill: Bill, terms: Terms, vararg parts: Map<Int, Int>): List<String> {
        var before = Before(shares = bill.payments.map { BigDecimal.ZERO })
        return parts.map { part ->
            val taken = part.mapValues { BigDecimal(it.value) }
            val r = RefundEngine.refund(bill, before, taken, terms)
            before = Before(before.goods + taken, before.amount.add(r.amount), before.shares.zip(r.shares, BigDecimal::add), before.cash.add(r.cash))
            "${plain(r.amount)} = ${r.shares.joinToString("+", transform = ::plain)}, ${plain(r.cash)} in cash" + if (r.all) ", all" else ""
        }
    }

    @Test
    fun `goods go back at what they were sold for, not at their share of the prices`() {
        // a burger of 20,000 with chips for 5,000 and a soda of 3,000: the soda is not worth 3,000 of 23,000
        val b = bill(line("25000"), line("3000"), paid = listOf(cash("28000")))
        assertEquals(listOf("3000 = 3000, 3000 in cash", "25000 = 25000, 25000 in cash, all"), refunds(b, hundred, mapOf(1 to 1), mapOf(0 to 1)))
        // a tax of 18 % on one line only
        val taxed = bill(line("10000", tax = "1800"), line("10000"), paid = listOf(cash("21800")))
        assertEquals(listOf("11800 = 11800, 11800 in cash", "10000 = 10000, 10000 in cash, all"), refunds(taxed, hundred, mapOf(0 to 1), mapOf(1 to 1)))
        // three for 10,000: the last one takes what is left
        val three = bill(line("10000", quantity = "3"), paid = listOf(other("10000")))
        assertEquals(List(2) { "3333 = 3333, 0 in cash" } + "3334 = 3334, 0 in cash, all", refunds(three, hundred, mapOf(0 to 1), mapOf(0 to 1), mapOf(0 to 1)))
    }

    @Test
    fun `what the bill was rounded by goes back with the last goods that were paid for`() {
        val b = bill(line("2833"), line("10000"), rounding = "-33", paid = listOf(cash("12800")))
        assertEquals(listOf("2800 = 2800, 2800 in cash", "10000 = 10000, 10000 in cash, all"), refunds(b, hundred, mapOf(0 to 1), mapOf(1 to 1)))
        // a free glass keeps nothing back, whether it comes with it or not
        val free = bill(line("2833"), line("0"), rounding = "-33", paid = listOf(cash("2800")))
        assertEquals(listOf("2800 = 2800, 2800 in cash, all"), refunds(free, hundred, mapOf(0 to 1)))
        assertEquals("only the glass", listOf("0 = 0, 0 in cash"), refunds(free, hundred, mapOf(1 to 1)))
        // goods worth more than what the roundings left of the bill take what is left
        val bag = bill(line("9650"), line("9650"), line("10"), rounding = "-10", paid = listOf(cash("19300")))
        assertEquals(listOf("9700 = 9700, 9700 in cash", "9600 = 9600, 9600 in cash, all"), refunds(bag, hundred, mapOf(0 to 1), mapOf(1 to 1)))
    }

    @Test
    fun `a service charge goes back with the goods, in proportion and in whole units`() {
        val b = bill(line("30000"), line("3333"), service = line("3333", tax = "600"), paid = listOf(other("37266")))
        assertEquals(listOf("3726 = 3726, 0 in cash", "33540 = 33540, 0 in cash, all"), refunds(b, exact, mapOf(1 to 1), mapOf(0 to 1)))
    }

    @Test
    fun `it goes back through the payments by what is left of each, and only its cash is rounded`() {
        val b = bill(line("39285"), line("35000"), rounding = "15", paid = listOf(other("30000"), cash("44300")))
        assertEquals(listOf("35032 = 14132+20900, 20900 in cash", "39268 = 15868+23400, 23400 in cash, all"), refunds(b, hundred, mapOf(1 to 1), mapOf(0 to 1)))
        // three payments: the last one takes the rest of the division
        val three = bill(line("8"), line("81492"), paid = listOf(other("30000"), other("39000"), other("12500")))
        assertEquals("8 = 3+4+1, 0 in cash", refunds(three, exact, mapOf(0 to 1)).single())
        // never up to all that is left while goods are out
        val nearly = bill(line("39290"), line("10"), paid = listOf(cash("39300")))
        assertEquals("39290 = 39290, 39290 in cash", refunds(nearly, hundred, mapOf(0 to 1)).first())
    }

    @Test
    fun `cash of another currency goes back in the company's, so that all of the cash is a round amount`() {
        val dollars = bill(line("120875"), paid = listOf(cash("120875", foreign = true)))
        assertEquals(listOf("120875 = 120875, 120900 in cash, all"), refunds(dollars, hundred, mapOf(0 to 1)))
        assertEquals("a till that does not round", listOf("120875 = 120875, 120875 in cash, all"), refunds(dollars, exact, mapOf(0 to 1)))
        val both = bill(line("120999", quantity = "3"), rounding = "1", paid = listOf(cash("18750", foreign = true), cash("102250")))
        assertEquals("the last cash is what the first two left", listOf("40300 = 6217+34083, 40300 in cash", "40300 = 6231+34069, 40300 in cash",
            "40400 = 6302+34098, 40400 in cash, all"), refunds(both, hundred, *Array(3) { mapOf(0 to 1) }))
        // the change of this one was rounded, so what goes back of it is too
        val stepped = Bill(listOf(line("7650"), line("20")), null, dec("0"), listOf(Payment(dec("7670"), cash = true, changeInSteps = true)))
        assertEquals("7650 = 7650, 7700 in cash", refunds(stepped, hundred, mapOf(0 to 1)).single())
    }

    @Test
    fun `taken back one at a time, each rounded up, a bill gives no more cash than it was paid with, rounded once`() {
        val up = Terms("UGX", 0, CashRule(BigDecimal("100"), "up", false))
        fun handed(bill: Bill, pieces: Int, terms: Terms = up) =
            refunds(bill, terms, *Array(pieces) { mapOf(0 to 1) }).map { it.substringAfter(", ").substringBefore(" in cash") }
        assertEquals(listOf("800", "800", "800", "800", "600"), handed(bill(line("3750", quantity = "5"), paid = listOf(cash("3750", foreign = true))), 5))
        // bags of 10 at the end of a bill: 100 for each of them would make 4,200
        val bags = bill(line("150", quantity = "15"), line("3600"), paid = listOf(cash("3750", foreign = true)))
        assertEquals(listOf("3600 = 3600, 3600 in cash", "100 = 100, 100 in cash", "10 = 10, 100 in cash", "10 = 10, 0 in cash"),
            refunds(bags, up, mapOf(1 to 1), *Array(3) { mapOf(0 to 1) }))
        assertEquals("cut to whole steps", listOf("1900", "1900", "1900", "1800"),
            handed(bill(line("7480", quantity = "4"), paid = listOf(cash("7480", foreign = true))), 4, hundred))
        // the shillings next to the dollars go back as they came, and the dollars leave room for them
        val both = bill(line("8000", quantity = "10"), paid = listOf(cash("3750", foreign = true), cash("4250")))
        assertEquals(8_000, handed(both, 10).sumOf { it.toInt() })
    }

    @Test
    fun `a transfer in another currency goes back in it, to the cent with the last part`() {
        fun back(share: String, left: String, dollars: String) =
            plain(RefundEngine.inItsCurrency(dec(share), dec(left), dec(dollars), dec("4500"), 2))
        assertEquals("2.22", back("10000", "90000", "20"))
        assertEquals("nine of them are 19.98", "2.24", back("10000", "10000", "2.24"))
        assertEquals("less than a cent", "0.01", back("9", "90000", "20"))
        assertEquals("never more than is left", "0.01", back("20000", "30000", "0.01"))
    }

    @Test
    fun `however a bill is taken back, together it is the bill, and no refund is refused`() {
        val random = Random(20261224)
        var refunds = 0
        repeat(4_000) {
            val goods = List(1 + random.nextInt(4)) {
                val quantity = 1 + random.nextInt(4)
                val price = if (random.nextInt(8) == 0) 0.0 else (random.nextInt(60_000) + 1).toDouble()
                val cart = CartLine("x", name = "x", quantity = quantity.toDouble(), baseUnitPrice = price, discountPercent = listOf(0.0, 0.0, 7.5, 100.0)[random.nextInt(4)],
                    taxRatePercent = listOf(0.0, 18.0)[random.nextInt(2)], taxInclusive = random.nextBoolean())
                CartEngine.booked(cart, listOf(0.0, 3.3)[random.nextInt(2)], 0).let { Line(BigDecimal(quantity), it.subtotal, it.tax) }
            }
            val net = goods.fold(BigDecimal.ZERO) { a, l -> a.add(l.value) }
            if (net.signum() == 0) return@repeat
            val service = if (random.nextInt(3) == 0) Line(BigDecimal.ONE, net.multiply(dec("0.1")).setScale(0, java.math.RoundingMode.HALF_UP), BigDecimal.ZERO).takeUnless { it.free } else null
            val full = net.add(service?.value ?: BigDecimal.ZERO)
            val terms = when (random.nextInt(5)) {
                0 -> exact
                1 -> Terms("UGX", 0, CashRule(BigDecimal("100"), "up", false))
                2 -> Terms("UGX", 0, CashRule(BigDecimal("100"), "down", false))
                else -> hundred
            }
            val due = TillCurrencyEngine.cash(full.setScale(0, java.math.RoundingMode.HALF_UP), terms.rule)
            // over one to four payments, the first of them a whole number of steps
            var rest = due
            val paid = buildList {
                repeat(random.nextInt(4)) {
                    val part = BigDecimal(random.nextInt(rest.toInt().coerceAtLeast(1)))
                    if (part.signum() > 0) add(Payment(part, cash = random.nextBoolean(), foreign = random.nextInt(3) == 0))
                    rest = rest.subtract(part)
                }
                if (rest.signum() > 0) add(Payment(rest, cash = random.nextBoolean(), foreign = random.nextInt(3) == 0))
            }
            val bill = Bill(goods, service, due.subtract(full), paid)
            val out = goods.map { it.quantity.toInt() }.toMutableList()
            val cash = paid.filter { it.cash }.fold(BigDecimal.ZERO) { a, p -> a.add(p.amount) }.let { it.max(TillCurrencyEngine.steps(it, terms.rule)) }
            var before = Before(shares = paid.map { BigDecimal.ZERO })
            var all = false
            while (!all) {
                val taken = out.indices.associateWith { i -> if (out[i] == 0) 0 else random.nextInt(out[i] + 1) }.filterValues { it > 0 }
                if (taken.keys.none { !goods[it].free }) continue
                taken.forEach { (i, n) -> out[i] -= n }
                val r = RefundEngine.refund(bill, before, taken.mapValues { BigDecimal(it.value) }, terms)
                val at = "$bill $before $taken $r"
                val left = due.subtract(before.amount)
                assertTrue(at, r.amount <= left && (r.amount.signum() > 0 || left.signum() == 0))
                assertEquals(at, 0, r.amount.compareTo(r.shares.fold(BigDecimal.ZERO, BigDecimal::add)))
                before = Before(before.goods + taken.mapValues { BigDecimal(it.value) }, before.amount.add(r.amount), before.shares.zip(r.shares, BigDecimal::add), before.cash.add(r.cash))
                paid.zip(before.shares).forEach { (p, back) -> assertTrue(at, back <= p.amount && back.signum() >= 0) }
                assertTrue(at, r.cash.signum() >= 0 && before.cash <= cash)
                assertEquals("$at: refunded in full with the last of what was paid for", goods.indices.all { goods[it].free || out[it] == 0 }, r.all)
                all = r.all
                refunds++
            }
            assertEquals(0, before.amount.compareTo(due))
            assertEquals(paid.map { plain(it.amount) }, before.shares.map(::plain))
        }
        assertTrue("$refunds refunds", refunds > 6_000)
    }
}
