package com.poscafe.pos

import com.poscafe.pos.data.repo.PriceEngine
import com.poscafe.pos.data.repo.PriceList
import com.poscafe.pos.data.repo.PriceRule
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import kotlin.math.abs

/**
 * The phone prices a cart like the server and the web till: the examples all three share
 * (`contract-tests/sync-protocol/parity/till-prices.json`; the web's side is `offline-quote.test.ts`).
 */
class PriceEngineParityTest {

    private val examples = Json.parseToJsonElement(
        File("../../contract-tests/sync-protocol/parity/till-prices.json").readText(),
    ).jsonObject
    private val today = "2026-12-24"

    private fun JsonObject.text(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.num(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull?.toDouble()
    private fun JsonObject.day(k: String) = num(k)?.let { LocalDate.parse(today).plusDays(it.toLong()).toString() + "T00:00:00.000Z" }

    private fun lists(from: JsonObject): List<PriceList> = from["lists"]!!.jsonObject.map { (id, e) ->
        val l = e.jsonObject
        PriceList(
            id = id, name = id, isDefault = l.text("isDefault") == "true", basePricelistId = l.text("base"), validTo = l.day("validTo"),
            tillSelectable = l.text("offered") == "true",
            // the server keeps a rule for one delivery zone to itself
            items = l["items"]!!.jsonArray.map { it.jsonObject }.filter { "zone" !in it }.map { i ->
                PriceRule(
                    scope = if ("product" in i) "product" else "all", productId = i.text("product"), variantId = i.text("variant"),
                    uomId = i.text("unit"), partnerId = i.text("customer"), minQuantity = i.num("minQuantity") ?: 0.0,
                    priority = i.num("priority") ?: 0.0, compute = i.text("compute")!!, value = i.num("value")!!,
                    validFrom = i.day("validFrom"), validTo = i.day("validTo"),
                )
            },
        )
    }

    private fun goods(from: JsonObject, id: String, variant: String?): PriceEngine.Goods {
        val p = from["products"]!!.jsonObject[id]!!.jsonObject
        val own = variant?.let { v -> (p["variantPacks"] as? JsonObject)?.get(v) as? JsonObject }
        return PriceEngine.Goods(
            productId = id,
            listPrice = variant?.let { p["variants"]!!.jsonObject.num(it) } ?: p.num("salesPrice")!!,
            baseUomId = "bottle",
            variantId = variant,
            packs = (p["packs"] as? JsonObject).orEmpty().filterValues { it.jsonObject.text("sold") != "false" }.map { (u, k) ->
                PriceEngine.Pack("$id.$u", k.jsonObject.num("factor")!!, if (variant != null) own?.num(u) else k.jsonObject.num("price"))
            },
        )
    }

    @Test
    fun `price lists charge what the server would`() {
        val lists = lists(examples)
        val cases = examples["cases"]!!.jsonArray.map { it.jsonObject }
        assertTrue(cases.size >= 24)
        for (c in cases) {
            val customer = c.text("customer")?.let {
                PriceEngine.Customer(it, examples["customers"]!!.jsonObject.text(it), examples["categories"]!!.jsonObject.text(it))
            }
            val e = PriceEngine.estimate(
                goods(examples, c.text("product")!!, c.text("variant")), c.num("quantity")!!, lists, today, customer, c.text("chosen"),
            )
            assertEquals(c.text("name"), c["price"]!!.jsonPrimitive.double, e.net, 1e-6)
        }
    }

    @Test
    fun `full packs have the pack price`() {
        val from = examples["packs"]!!.jsonObject
        val lists = lists(from)
        for (c in from["cases"]!!.jsonArray.map { it.jsonObject }) {
            val quantity = c.num("quantity")!!
            val e = PriceEngine.estimate(
                goods(from, c.text("product")!!, c.text("variant")), quantity, lists, today, null, c.text("chosen"),
            )
            // one unit price of six decimals for the whole line
            assertTrue("${c.text("name")}: ${e.net * quantity}", abs(e.net * quantity - c.num("total")!!) <= quantity * 1e-6 + 1e-9)
        }
    }

    @Test
    fun `a product sold by the carton counts its pieces`() {
        val cola = goods(examples["packs"]!!.jsonObject, "cola", null)
            .copy(listPrice = 8.4, salesUomId = "cola.case12", salesFactor = 12.0)
        assertEquals(8.4, PriceEngine.estimate(cola, 1.0, emptyList(), today).net, 1e-9)
        assertEquals(7.8, PriceEngine.estimate(cola, 2.0, emptyList(), today).net, 1e-9)
    }
}
