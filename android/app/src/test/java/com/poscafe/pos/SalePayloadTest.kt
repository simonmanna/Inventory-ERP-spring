package com.poscafe.pos

import com.poscafe.pos.data.repo.CartEngine
import com.poscafe.pos.data.repo.SaleRepository
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** The `sale.checkout` wire shape: discount reasons travel with the discount (audit P0-1); pack lines keep their unit. */
class SalePayloadTest {

    private fun line(id: String, pct: Double = 0.0, reason: String? = null, qty: Double = 1.0, uom: String? = null) =
        CartEngine.CartLine(
            lineId = id, productId = "p-$id", name = "Item $id", quantity = qty, baseUnitPrice = 1000.0,
            discountPercent = pct, discountReason = reason, uomId = uom,
        )

    @Test
    fun `a discounted line carries its reason`() {
        val json = SaleRepository.linesToJson(listOf(line("a", 10.0, "Damaged box"), line("b")))
        val a = json[0].jsonObject
        assertEquals(10.0, a["discountPercent"]!!.jsonPrimitive.double, 0.0)
        assertEquals("Damaged box", a["discountReason"]!!.jsonPrimitive.content)
        val b = json[1].jsonObject
        assertFalse("no discount, no percent", b.containsKey("discountPercent"))
        assertFalse("no discount, no reason", b.containsKey("discountReason"))
    }

    @Test
    fun `a reason without a discount, or a blank reason, is not sent`() {
        val json = SaleRepository.linesToJson(listOf(line("a", 0.0, "stale"), line("b", 5.0, "  ")))
        assertFalse(json[0].jsonObject.containsKey("discountReason"))
        assertFalse(json[1].jsonObject.containsKey("discountReason"))
    }

    @Test
    fun `a pack line sends its sales-unit quantity with the sales unit`() {
        val o = SaleRepository.linesToJson(listOf(line("a", qty = 2.0, uom = "box12")))[0].jsonObject
        assertEquals(2.0, o["quantity"]!!.jsonPrimitive.double, 0.0)
        assertEquals("box12", o["uomId"]!!.jsonPrimitive.content)
        assertEquals(1000.0, o["unitPrice"]!!.jsonPrimitive.double, 0.0)
    }

    @Test
    fun `the sale-level reason is the order's, else the first discounted line's`() {
        val lines = listOf(line("a"), line("b", 10.0, "Loyal customer"))
        assertEquals("Manager deal", SaleRepository.saleDiscountReason(lines, 5.0, "Manager deal"))
        assertEquals("Loyal customer", SaleRepository.saleDiscountReason(lines, 5.0, " "))
        assertEquals("Loyal customer", SaleRepository.saleDiscountReason(lines, 0.0, null))
        assertNull("nothing discounted", SaleRepository.saleDiscountReason(listOf(line("a")), 0.0, "ignored"))
        assertNull("discount without any reason", SaleRepository.saleDiscountReason(listOf(line("a")), 5.0, null))
    }
}
