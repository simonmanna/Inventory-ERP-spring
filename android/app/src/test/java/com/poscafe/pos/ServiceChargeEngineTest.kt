package com.poscafe.pos

import com.poscafe.pos.data.repo.CartEngine
import com.poscafe.pos.data.repo.ServiceChargeEngine
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Android review A1 (B2): the till prices the service charge exactly like the server's `PosServiceCharge.compute`
 * (base = subtotal after discounts, before tax; HALF_UP to the money scale; one tax-exclusive line). The cases mirror
 * `PosServiceChargeIT` on the server.
 */
class ServiceChargeEngineTest {

    private var savedScale = 0

    @Before fun scale() { savedScale = CartEngine.taxScale; CartEngine.taxScale = 2 }

    @After fun restore() { CartEngine.taxScale = savedScale }

    private fun policy(percent: Double = 10.0, appliesTo: String = "dine_in", taxId: String? = null, active: Boolean = true) =
        ServiceChargeEngine.Policy(active, percent, appliesTo, "Service charge ${percent.toInt()}%", taxId, moneyScale = 0)

    private fun line(qty: Double, price: Double, vat: Double = 0.0) = CartEngine.CartLine(
        lineId = "l$qty$price", productId = "p", name = "Steak", quantity = qty, baseUnitPrice = price,
        taxRatePercent = vat, taxInclusive = false, taxId = if (vat > 0) "vat" else null,
    )

    @Test
    fun `a dine-in bill carries the charge and the takeaway bill does not`() {
        val totals = CartEngine.totals(listOf(line(1.0, 50_000.0)))
        val charge = ServiceChargeEngine.charge(policy(), "dine_in", totals, 0.0)
        assertNotNull(charge)
        assertEquals(5_000.0, charge!!.amount, 0.0)
        assertEquals(55_000.0, ServiceChargeEngine.withCharge(totals, charge).total, 0.0)
        assertNull(ServiceChargeEngine.charge(policy(), "takeaway", totals, 0.0))
        assertNotNull(ServiceChargeEngine.charge(policy(appliesTo = "all"), "takeaway", totals, 0.0))
    }

    @Test
    fun `the charge is taken on the net subtotal, rounded to whole units, and taxed exclusive`() {
        // 3 × 11,111 net + VAT 18 % exclusive: base 33,333 → 3,333.3 → 3,333; VAT on it 599.94.
        val totals = CartEngine.totals(listOf(line(3.0, 11_111.0, vat = 18.0)))
        val charge = ServiceChargeEngine.charge(policy(taxId = "vat"), "dine_in", totals, 18.0)!!
        assertEquals(3_333.0, charge.amount, 0.0)
        assertEquals(599.94, charge.tax, 0.000001)
        val with = ServiceChargeEngine.withCharge(totals, charge)
        assertEquals(totals.total + 3_333.0 + 599.94, with.total, 0.000001)
        assertEquals(totals.taxTotal + 599.94, with.taxTotal, 0.000001)
        assertEquals("the items' subtotal is unchanged", totals.subtotal, with.subtotal, 0.0)
    }

    @Test
    fun `an order discount lowers the base`() {
        val totals = CartEngine.totals(listOf(line(1.0, 50_000.0)), transactionDiscountPercent = 10.0)
        assertEquals(4_500.0, ServiceChargeEngine.charge(policy(), "dine_in", totals, 0.0)!!.amount, 0.0)
    }

    @Test
    fun `no charge when the policy is off, missing or unreadable`() {
        val totals = CartEngine.totals(listOf(line(1.0, 50_000.0)))
        assertNull(ServiceChargeEngine.charge(policy(active = false), "dine_in", totals, 0.0))
        assertNull(ServiceChargeEngine.charge(null, "dine_in", totals, 0.0))
        assertNull(ServiceChargeEngine.parse(null))
        assertNull(ServiceChargeEngine.parse("not json"))
    }

    @Test
    fun `parses the policy the server ships as pos serviceCharge`() {
        val p = ServiceChargeEngine.parse(
            """{"enabled":true,"percent":10,"taxable":true,"label":"Service charge","appliesTo":"dine_in",""" +
                """"taxId":null,"active":true,"lineLabel":"Service charge 10%","effectiveTaxId":"tax-1","moneyScale":0}""",
        )!!
        assertEquals(true, p.active)
        assertEquals(10.0, p.percent, 0.0)
        assertEquals("tax-1", p.taxId)
        assertEquals(0, p.moneyScale)
        assertEquals("Service charge 10%", p.lineLabel)
        assertNull(ServiceChargeEngine.parse("""{"active":true,"percent":5,"effectiveTaxId":null}""")!!.taxId)
    }
}
