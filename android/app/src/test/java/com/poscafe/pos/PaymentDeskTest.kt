package com.poscafe.pos

import com.poscafe.pos.data.repo.PaymentDesk
import com.poscafe.pos.data.repo.SaleRepository
import com.poscafe.pos.data.repo.TillCurrencyEngine.Currency
import com.poscafe.pos.data.repo.TillCurrencyEngine.Drawer
import com.poscafe.pos.data.repo.TillCurrencyEngine.Rate
import com.poscafe.pos.data.repo.TillCurrencyEngine.Till
import com.poscafe.pos.data.repo.TillPayment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

/** When the payment sheet offers another currency, and why not. */
class PaymentDeskTest {

    private val now = 1_800_000_000_000L
    private val terms = TillPayment.Terms("UGX", 0, null)
    private fun currency(code: String, change: Boolean = true) =
        Currency(code, 2, emptyList(), change, Rate("$code-buy", BigDecimal("3900"), null), Rate("$code-sell", BigDecimal("3950"), null))
    private fun drawer(register: String, code: String) = Drawer(register, code, 2, "acc-$register-$code", BigDecimal.TEN)
    private val till = Till(Currency("UGX", 0), listOf(currency("USD"), currency("SSP", change = false), currency("KES")),
        listOf(drawer("till-1", "USD"), drawer("till-1", "SSP"), drawer("till-2", "KES")), 24)

    private fun desk(opened: Set<String>? = setOf("USD", "SSP"), lastPull: Long? = now, terms: TillPayment.Terms? = this.terms, till: Till? = this.till) =
        PaymentDesk.of(till, terms, this.terms, "till-1", opened, null, lastPull, now)

    @Test
    fun `cash is taken where the register keeps a drawer and the shift counted a float`() {
        val d = desk()
        assertEquals(listOf("USD", "SSP"), d.cash.map { it.code })
        assertEquals("the company does not give SSP as change", listOf("USD"), d.change.map { it.code })
        assertEquals("a bank account can be held in any of them", listOf("USD", "SSP", "KES"), d.offered.map { it.code })
        assertNull(d.blocked)
        assertEquals(emptyList<String>(), d.nextShift)
    }

    @Test
    fun `a drawer that came after the shift opened waits for the next one`() {
        val d = desk(opened = setOf("USD"))
        assertEquals(listOf("USD"), d.cash.map { it.code })
        assertEquals(listOf("SSP"), d.nextShift)
        assertEquals("without a shift no cash at all", emptyList<String>(), desk(opened = null).cash.map { it.code })
        assertEquals(emptyList<String>(), desk(opened = null).nextShift)
    }

    @Test
    fun `an old sync stops other currencies and says so`() {
        val d = desk(lastPull = now - 25 * 3_600_000L)
        assertTrue(d.cash.isEmpty() && d.offered.isEmpty() && d.change.isEmpty())
        assertTrue(d.blocked!!.contains("Sync"))
        assertNull("a company without other currencies is not bothered", desk(lastPull = null, till = till.copy(currencies = emptyList())).blocked)
    }

    @Test
    fun `an older server leaves the till as it was`() {
        for (d in listOf(desk(terms = null), desk(till = null))) {
            assertTrue(d.cash.isEmpty() && d.offered.isEmpty() && d.change.isEmpty())
            assertNull(d.blocked)
            assertEquals("UGX", d.base.code)
        }
    }

    @Test
    fun `a payment taken at a rate that changed since is noticed`() {
        val d = desk()
        fun paid(code: String?, rateId: String?) = SaleRepository.Tender("cash", 39000.0, currency = code, tenderAmount = BigDecimal.TEN, rateId = rateId, rate = BigDecimal("3900"))
        assertTrue(d.holdsRateOf(paid("USD", "USD-buy")))
        assertFalse(d.holdsRateOf(paid("USD", "older")))
        assertFalse("a currency that is not offered any more", d.holdsRateOf(paid("EUR", "EUR-buy")))
        assertTrue(d.holdsRateOf(SaleRepository.Tender("cash", 1000.0)))
    }
}
