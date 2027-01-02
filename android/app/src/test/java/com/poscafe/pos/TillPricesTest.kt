package com.poscafe.pos

import com.poscafe.pos.data.local.entity.CustomerCreditEntity
import com.poscafe.pos.data.local.entity.ProductEntity
import com.poscafe.pos.data.local.entity.ProductUomEntity
import com.poscafe.pos.data.local.entity.ProductVariantEntity
import com.poscafe.pos.data.repo.AutomaticLists
import com.poscafe.pos.data.repo.ListChoice
import com.poscafe.pos.data.repo.PriceEngine
import com.poscafe.pos.data.repo.PriceList
import com.poscafe.pos.data.repo.PriceRule
import com.poscafe.pos.data.repo.TillCredit
import com.poscafe.pos.data.repo.TillPriceLists
import com.poscafe.pos.data.repo.TillPricing
import com.poscafe.pos.data.repo.UnitChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

/** The price lists a till offers, the units it asks for, and what a customer may buy on account: as the web till has it. */
class TillPricesTest {

    private val today = "2026-12-24"
    private fun list(id: String, default: Boolean = false, offered: Boolean? = true, branch: String? = null, to: String? = null, currency: String? = null, items: List<PriceRule> = emptyList()) =
        PriceList(id, id, isDefault = default, currencyCode = currency, branchId = branch, validTo = to, tillSelectable = offered, items = items)
    private fun till(vararg lists: PriceList) = TillPriceLists(lists.toList(), "SSP", today)

    @Test
    fun `the till offers the lists of its branch that are good today, the default one first`() {
        val t = till(
            list("vip"), list("Retail", default = true, offered = false), list("bulk", branch = "b1"), list("other", branch = "b2"),
            list("old", to = "2026-12-23"), list("dollars", currency = "USD"), list("office", offered = false),
        )
        assertEquals(listOf("Retail", "bulk", "vip"), t.ofTill("b1").map { it.id })
        assertTrue("nothing to choose", till(list("Retail", default = true)).ofTill(null).isEmpty())
        assertTrue("an older server did not say", till(list("Retail", default = true), list("vip", offered = null)).ofTill(null).isEmpty())
        assertFalse(t.canPriceOn("old"))
    }

    @Test
    fun `a list the customer does not have needs a manager`() {
        val t = till(list("Retail", default = true), list("trade"), list("vip"))
        val shop = t.ofCustomer(PriceEngine.Customer("shop", "trade", null))
        assertEquals(AutomaticLists("trade", "trade", listOf("trade", "Retail")), shop)
        assertFalse(TillPriceLists.needsManager(shop, "Retail"))
        assertTrue(TillPriceLists.needsManager(shop, "vip"))
        assertTrue("a walk-in", TillPriceLists.needsManager(t.ofCustomer(null), "trade"))
        assertNull("the one they have anyway is no choice", TillPriceLists.chosen("trade", shop))
        assertEquals(
            listOf(ListChoice("Retail", "Retail", false), ListChoice("trade", "trade", true), ListChoice("vip", "vip", false)),
            TillPriceLists.choices(t.ofTill(null), shop, null),
        )
    }

    private val tea = ProductEntity(
        id = "tea", code = null, sku = null, barcode = null, name = "Tea", description = null, image = null, salesPrice = 1.0,
        costPrice = 0.5, categoryId = null, categoryName = null, uomName = "Piece", taxId = null, taxRate = 0.0, taxInclusive = false,
        isActive = true, isService = false, updatedAt = 0, uomId = "pc", askUnitAtTill = true,
    )
    private fun unit(id: String, factor: String, sales: Boolean = true, pack: Boolean = true, price: String? = null, variants: String? = null) =
        ProductUomEntity("u-$id", "tea", id, null, id, factor, sales, false, pack = pack, salePrice = price, variantPricesJson = variants)

    @Test
    fun `the till asks for the unit of a product that is marked for it`() {
        val units = listOf(unit("carton", "200"), unit("packet", "20"), unit("pallet", "4000", sales = false))
        assertEquals(listOf("pc" to 1.0, "packet" to 20.0, "carton" to 200.0), UnitChoice.of(tea, units).map { it.uomId to it.quantity })
        assertTrue(UnitChoice.of(tea.copy(askUnitAtTill = false), units).isEmpty())
        assertTrue("one way to sell it is no question", UnitChoice.of(tea, emptyList()).isEmpty())
        // sold by the packet: a piece is no whole packet
        assertEquals(listOf("packet" to 1.0, "carton" to 10.0), UnitChoice.of(tea.copy(salesUomId = "packet"), units).map { it.uomId to it.quantity })
    }

    @Test
    fun `a size has its own pack prices, never those of the product`() {
        val units = listOf(unit("packet", "20", price = "18", variants = """{"big":"30"}"""), unit("loose", "5", pack = false))
        assertEquals(listOf(18.0), TillPricing.packs(units, null).map { it.price })
        assertEquals(listOf(30.0), TillPricing.packs(units, "big").map { it.price })
        assertEquals(listOf<Double?>(null), TillPricing.packs(units, "small").map { it.price })
        val big = ProductVariantEntity("big", "tea", "Big", null, null, 2.0, true)
        assertEquals(1.5, PriceEngine.estimate(TillPricing.goods(tea, big, units), 20.0, emptyList(), today).net, 1e-9)
    }

    @Test
    fun `a tile shows the price of the list in force`() {
        val lists = listOf(
            list("Retail", default = true, items = listOf(PriceRule("all", compute = "discount", value = 50.0))),
            list("trade", items = listOf(PriceRule("product", productId = "tea", compute = "fixed", value = 0.8))),
            list("vip"),
        )
        fun tile(inForce: String?) = TillPricing.tilePrice(tea, null, emptyList(), lists, inForce, null, today)
        assertEquals(0.8, tile("trade")!!, 1e-9)
        assertNull("the default list: the shelf price as ever", tile("Retail"))
        assertNull("no price on that list", tile("vip"))
        assertNull("a unit the till cannot convert", TillPricing.tilePrice(tea.copy(salesUomId = "box"), null, emptyList(), lists, "trade", null, today))
    }

    @Test
    fun `lists in another currency are left out, and the capability is read`() {
        assertTrue(TillPricing.usesLists("""{"tables":false,"pricelists":true}"""))
        assertFalse(TillPricing.usesLists("""{"pricelists":false}"""))
        assertFalse(TillPricing.usesLists(null))
    }

    private fun credit(limit: String?, headroom: String?, hold: Boolean = false) =
        CustomerCreditEntity("shop", null, null, hold, limit, "200", headroom)

    @Test
    fun `credit is what was left at the sync, less what this till sold since`() {
        val sale = """{"settleMode":"credit","partnerId":"shop","expectedTotal":600}"""
        val unsent = TillCredit.unsent(listOf(sale, sale.replace("shop", "other"), """{"partnerId":"shop","expectedTotal":9}""", "not json"), "shop")
        assertEquals(0, BigDecimal(600).compareTo(unsent))
        val s = TillCredit.standing(credit("1000", "800"), unsent)
        assertEquals(0, BigDecimal(800).compareTo(s.outstanding))
        assertEquals(0, BigDecimal(200).compareTo(s.available))
        fun problem(x: TillCredit.Standing, total: Int) = TillCredit.problem(x, BigDecimal(total)) { it.toInt().toString() }
        assertNull(problem(s, 200))
        assertEquals("Over the credit limit: only 200 of credit is left.", problem(s, 201))
        assertTrue(problem(TillCredit.standing(credit("1000", "800", hold = true), BigDecimal.ZERO), 1)!!.contains("credit hold"))
        assertTrue(problem(TillCredit.standing(null, BigDecimal.ZERO), 1)!!.contains("no credit limit"))
    }
}
