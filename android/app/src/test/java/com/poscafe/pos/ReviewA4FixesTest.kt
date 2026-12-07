package com.poscafe.pos

import com.poscafe.pos.data.ApiBase
import com.poscafe.pos.data.repo.SaleRepository
import com.poscafe.pos.data.repo.SaleRepository.Tender
import com.poscafe.pos.data.repo.SaleRepository.Tip
import com.poscafe.pos.ui.components.Money
import com.poscafe.pos.ui.screens.quickCashAmounts
import com.poscafe.pos.ui.screens.splitShare
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Android review A4/A5 fixes: tips (M2), currency-aware money (M1) and request re-rooting (L6). */
class ReviewA4FixesTest {

    @After fun ugx() = Money.configure("UGX", 0)

    @Test
    fun `a card tip comes off its leg so the legs settle the bill`() {
        val legs = listOf(Tender("cash", 5_000.0), Tender("card", 30_000.0, accountId = "acc"))
        val bill = SaleRepository.withoutTip(legs, Tip(4_000.0, "card"))
        assertEquals(listOf(Tender("cash", 5_000.0), Tender("card", 26_000.0, accountId = "acc")), bill)
        // Kept on the leg locally, so expected card takings include the tip like the server's books.
        assertEquals(legs, SaleRepository.withTipOnLeg(bill, Tip(4_000.0, "card"), legs))
    }

    @Test
    fun `a cash tip stays in the cash handed over, a tip needs a leg of its method`() {
        val legs = listOf(Tender("cash", 50_000.0))
        assertEquals(legs, SaleRepository.withoutTip(legs, Tip(2_000.0, "cash")))
        assertThrows(IllegalArgumentException::class.java) {
            SaleRepository.withoutTip(legs, Tip(2_000.0, "card"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            SaleRepository.withoutTip(listOf(Tender("card", 1_000.0)), Tip(2_000.0, "card"))
        }
        // A leg that was only the tip disappears from the bill legs and comes back locally.
        val onlyTip = listOf(Tender("cash", 10_000.0), Tender("mobile_money", 500.0))
        val bill = SaleRepository.withoutTip(onlyTip, Tip(500.0, "mobile_money"))
        assertEquals(listOf(Tender("cash", 10_000.0)), bill)
        assertEquals(onlyTip, SaleRepository.withTipOnLeg(bill, Tip(500.0, "mobile_money"), onlyTip))
    }

    @Test
    fun `money inputs keep the currency's cents and never use a locale comma`() {
        Money.configure("USD", 2)
        assertEquals("12.5", Money.input(12.5))
        assertEquals("12.35", Money.input(12.345))
        assertEquals("0.3", Money.input(Money.sum(listOf(0.1, 0.2))))
        assertEquals(0.01, Money.minor, 0.0)
        assertEquals(listOf(12.35, 13.0, 15.0, 20.0), quickCashAmounts(12.345, 2))
        assertEquals(10.01, splitShare(30.02, 3, 2), 0.0)
        Money.configure("UGX", 0)
        assertEquals("31000", Money.input(31_000.0))
        assertEquals(listOf(31_000.0, 32_000.0, 35_000.0, 40_000.0), quickCashAmounts(31_000.0, 0))
        assertEquals(10_334.0, splitShare(31_000.0, 3, 0), 0.0)
    }

    @Test
    fun `requests follow the server's current address and path prefix`() {
        val built = (ApiBase.PLACEHOLDER + "sync/pull?scopes=settings").toHttpUrl()
        assertEquals(
            "https://erp.example.com/pos/api/v1/sync/pull?scopes=settings",
            ApiBase.reroot(built, "https://erp.example.com/pos/api/v1".toHttpUrl()).toString(),
        )
        assertEquals(
            "http://10.0.0.5:3001/api/v1/sync/pull?scopes=settings",
            ApiBase.reroot(built, "http://10.0.0.5:3001/api/v1/".toHttpUrl()).toString(),
        )
    }
}
