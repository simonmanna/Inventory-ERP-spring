package com.poscafe.pos

import com.poscafe.pos.data.repo.TillCurrencyEngine
import com.poscafe.pos.data.repo.TillCurrencyEngine.CashRule
import com.poscafe.pos.data.repo.TillCurrencyEngine.ChangeLeg
import com.poscafe.pos.data.repo.TillCurrencyEngine.Currency
import com.poscafe.pos.data.repo.TillCurrencyEngine.Drawers
import com.poscafe.pos.data.repo.TillCurrencyEngine.Pay
import com.poscafe.pos.data.repo.TillCurrencyEngine.Rate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.time.Instant

/**
 * The phone reckons money in other currencies like the server and the web till: the cases of
 * `till-currency-vectors.json` (written by `tools/till-currency-vectors/generate.py`) are checked by
 * `TillCurrencyVectorParityTest` on the server and `till-currency-vectors.test.ts` on the web too.
 */
class TillCurrencyEngineTest {

    private val vectors: JsonObject by lazy {
        val stream = javaClass.classLoader!!.getResourceAsStream("till-currency-vectors.json")
            ?: error("till-currency-vectors.json missing (android/app/src/test/resources)")
        Json.parseToJsonElement(stream.bufferedReader().readText()).jsonObject
    }

    private fun JsonObject.text(key: String): String = this[key]!!.jsonPrimitive.content
    private fun JsonObject.dec(key: String): BigDecimal = BigDecimal(text(key))
    private fun JsonObject.int(key: String): Int = text(key).toInt()
    private fun list(e: JsonElement?): List<JsonObject> = e!!.jsonArray.map { it.jsonObject }
    private fun faces(e: JsonElement?): List<BigDecimal> = (e as JsonArray).map { BigDecimal(it.jsonPrimitive.content) }
    private fun rule(e: JsonElement?): CashRule? =
        if (e == null || e is JsonNull) null else e.jsonObject.let { CashRule(it.dec("increment"), it.text("mode"), it.text("appliesTo") == "all") }

    /** A decimal the same however it is written (100, 100.00, 1E+2). */
    private fun plain(v: BigDecimal): String = TillCurrencyEngine.input(v)

    /** Runs every case and names all that differ. */
    private fun same(name: String, check: (JsonObject) -> Pair<Any, Any>) {
        val cases = list(vectors[name])
        assertTrue("no cases under $name", cases.isNotEmpty())
        val wrong = cases.mapNotNull { c ->
            val (actual, expected) = check(c)
            if (actual == expected) null else "$c\n   is $actual, should be $expected"
        }
        assertTrue("${wrong.size} of ${cases.size} differ:\n${wrong.take(8).joinToString("\n")}", wrong.isEmpty())
    }

    @Test
    fun `what an amount of another currency is worth`() = same("values") { c ->
        plain(TillCurrencyEngine.valueAt(c.dec("amount"), c.dec("rate"), c.int("baseDecimals"))) to plain(c.dec("value"))
    }

    @Test
    fun `the smallest amount that covers a bill and the largest within it`() = same("bounds") { c ->
        listOf(
            plain(TillCurrencyEngine.amountCovering(c.dec("value"), c.dec("rate"), c.int("decimals"), c.int("baseDecimals"))),
            plain(TillCurrencyEngine.amountWithin(c.dec("value"), c.dec("rate"), c.int("decimals"), c.int("baseDecimals"))),
        ) to listOf(plain(c.dec("covering")), plain(c.dec("within")))
    }

    @Test
    fun `the largest amount the notes make`() = same("payables") { c ->
        plain(TillCurrencyEngine.largestPayable(c.dec("limit"), faces(c["faces"]), c.int("decimals"))) to plain(c.dec("amount"))
    }

    @Test
    fun `what a bill is due at and what is left of it, with cash rounded`() = same("payments") { c ->
        val rule = rule(c["rule"])
        val decimals = c.int("baseDecimals")
        val pays = list(c["tenders"]).map { Pay(it.text("method"), it.dec("amount"), it.text("foreign") == "true") }
        listOf(
            TillCurrencyEngine.due(c.dec("total"), pays, rule, decimals),
            TillCurrencyEngine.left(Pay("cash"), pays, c.dec("total"), rule, decimals),
            TillCurrencyEngine.left(Pay("mobile_money"), pays, c.dec("total"), rule, decimals),
        ).map(::plain) to listOf("due", "leftInCash", "leftOtherwise").map { plain(c.dec(it)) }
    }

    @Test
    fun `the ways to give the change`() = same("changes") { c ->
        val base = c["base"]!!.jsonObject.let { Currency(it.text("code"), it.int("decimals")) }
        val rows = list(c["currencies"])
        val currencies = rows.filter { it.text("allowChange") == "true" && it.text("hasDrawer") == "true" }.map {
            Currency(it.text("code"), it.int("decimals"), faces(it["faces"]), true, Rate("b", it.dec("buy"), null), Rate("s", it.dec("sell"), null))
        }
        val ways = TillCurrencyEngine.suggestChange(
            changeDue = c.dec("changeDue"),
            base = base,
            currencies = currencies,
            over = (c["overCurrency"] as? JsonPrimitive)?.contentOrNull,
            paidInOther = c.text("paidInOther") == "true",
            rule = rule(c["rule"]),
            drawers = Drawers(
                holds = rows.mapNotNull { r -> (r["holds"] as? JsonPrimitive)?.contentOrNull?.let { r.text("code") to BigDecimal(it) } }.toMap(),
                cashIn = c["cashIn"]!!.jsonObject.mapValues { BigDecimal(it.value.jsonPrimitive.content) },
            ),
        )
        ways.map { w -> w.key to w.legs.map { "${it.currency} ${plain(it.amount)} = ${plain(it.value)}" } } to
            list(c["suggestions"]).map { s ->
                s.text("key") to list(s["legs"]).map { "${it.text("currency")} ${plain(it.dec("amount"))} = ${plain(it.dec("value"))}" }
            }
    }

    // ------------------------------------------------------------------ what the server sends

    private val row = """
        {"enabled":true,"baseCurrency":{"currencyCode":"UGX","name":"Ugandan Shilling","symbol":"USh","decimals":0,"denominations":[50000,1000,100]},
         "currencies":[
          {"currencyCode":"USD","name":"US Dollar","symbol":"$","decimals":2,"denominations":[1,5,10,20,50,100],"rateMode":"buy_sell",
           "allowChange":true,"buy":{"rateId":"rb","rate":"3900","inForceSince":"2026-12-24T05:00:00Z"},"sell":{"rateId":"rs","rate":3950,"inForceSince":null}},
          {"currencyCode":"SSP","decimals":2,"denominations":[],"allowChange":false,"buy":{"rateId":"sb","rate":"0.6"},"sell":{"rateId":"sb","rate":"0.6"}}],
         "drawers":[
          {"cashRegisterId":"till-1","currencyCode":"USD","decimals":2,"accountId":"acc-usd","balance":"299.50"},
          {"cashRegisterId":"till-1","currencyCode":"EUR","decimals":2,"accountId":"acc-eur","balance":5},
          {"cashRegisterId":"till-2","currencyCode":"SSP","decimals":2,"accountId":"acc-ssp","balance":0}],
         "rateOldAfterHours":24}
    """

    @Test
    fun `the pulled row becomes the till's currencies`() {
        val till = TillCurrencyEngine.parse(row)!!
        assertEquals("UGX" to 0, till.base.code to till.base.decimals)
        val usd = till.currency("USD")!!
        assertEquals(listOf("100", "50", "20", "10", "5", "1"), usd.faces.map(::plain))
        assertEquals("rb", usd.buy!!.rateId)
        assertEquals(0, BigDecimal("3950").compareTo(usd.sell!!.rate))
        assertEquals(Instant.parse("2026-12-24T05:00:00Z"), usd.buy!!.since)
        assertNull("no time given", usd.sell!!.since)
        assertEquals("299.5", plain(till.drawersOf("till-1").first().balance))
        assertEquals("taken in cash where a drawer is kept", listOf("USD"), till.cashCurrencies("till-1").map { it.code })
        assertEquals("EUR still lies in the drawer, but is not on offer", listOf("USD", "EUR"), till.drawersOf("till-1").map { it.currency })
        assertEquals(listOf("SSP"), till.cashCurrencies("till-2").map { it.code })
        assertEquals("SSP is not given as change", emptyList<String>(), till.changeCurrencies("till-2").map { it.code })
        assertEquals(24, till.rateOldAfterHours)
    }

    @Test
    fun `without the row, or switched off, the till takes the company's currency only`() {
        assertNull(TillCurrencyEngine.parse(null))
        assertNull(TillCurrencyEngine.parse("null"))
        assertNull(TillCurrencyEngine.parse("not json"))
        assertNull(TillCurrencyEngine.parse("""{"enabled":false,"baseCurrency":{"currencyCode":"UGX","decimals":0},"currencies":[],"drawers":[]}"""))
    }

    @Test
    fun `the rounding row tells an older server from one that does not round`() {
        assertEquals(false to null, TillCurrencyEngine.parseRounding(null))
        assertEquals(true to null, TillCurrencyEngine.parseRounding("""{"increment":0,"mode":"nearest","appliesTo":"cash"}"""))
        val (said, rule) = TillCurrencyEngine.parseRounding("""{"increment":100,"mode":"down","appliesTo":"all"}""")
        assertTrue(said)
        assertEquals("100 down true", rule!!.let { "${plain(it.increment)} ${it.mode} ${it.everyTotal}" })
    }

    // ------------------------------------------------------------------ rates

    @Test
    fun `other currencies are taken for a day after the last sync, with the clock right`() {
        val now = 1_800_000_000_000L
        val hour = 3_600_000L
        assertNotNull(TillCurrencyEngine.block(null, now))
        assertNull(TillCurrencyEngine.block(now, now))
        assertNull(TillCurrencyEngine.block(now - 24 * hour, now))
        assertTrue(TillCurrencyEngine.block(now - 24 * hour - 1, now)!!.contains("24 hours"))
        assertTrue(TillCurrencyEngine.block(now + 1, now)!!.contains("clock"))
    }

    @Test
    fun `a rate is old after the hours the company set`() {
        val now = Instant.parse("2026-12-24T12:00:00Z")
        val rate = Rate("r", BigDecimal("3900"), Instant.parse("2026-12-23T11:00:00Z"))
        assertTrue(TillCurrencyEngine.isOld(rate, 24, now))
        assertFalse(TillCurrencyEngine.isOld(rate, 26, now))
        assertFalse("never, when switched off", TillCurrencyEngine.isOld(rate, 0, now))
        assertFalse("a rate without a time", TillCurrencyEngine.isOld(rate.copy(since = null), 24, now))
    }

    // ------------------------------------------------------------------ change

    private val ugx = Currency("UGX", 0)
    private val usd = Currency("USD", 2, listOf(100, 50, 20, 10, 5, 1).map { BigDecimal(it) }, true,
        Rate("rb", BigDecimal("3900"), null), Rate("rs", BigDecimal("3950"), null))
    private val hundred = CashRule(BigDecimal("100"), "nearest", false)

    private fun typed(due: String, amounts: Map<String, BigDecimal>, drawers: Drawers = Drawers()) =
        TillCurrencyEngine.changeFromAmounts(BigDecimal(due), ugx, listOf(usd), amounts, true, hundred, drawers)

    @Test
    fun `an amount typed as change leaves the rest in shillings, in steps`() {
        val t = typed("45125", mapOf("USD" to BigDecimal("8")))
        assertNull(t.error)
        assertEquals(listOf("USD 8 = 31600", "UGX 13500 = 13500"), t.legs.map { "${it.currency} ${plain(it.amount)} = ${plain(it.value)}" })
        assertEquals("rs", t.legs.first().rateId)
    }

    @Test
    fun `change that is too much, too fine or not in the drawer is refused`() {
        assertEquals("That is more than the change due", typed("30000", mapOf("USD" to BigDecimal("8"))).error)
        assertEquals("USD amounts take at most 2 decimals", typed("45125", mapOf("USD" to BigDecimal("1.005"))).error)
        assertEquals("The USD drawer does not hold that much",
            typed("45125", mapOf("USD" to BigDecimal("8")), Drawers(mapOf("USD" to BigDecimal("5")))).error)
        assertNull("the note of this sale can go back out",
            typed("45125", mapOf("USD" to BigDecimal("8")), Drawers(mapOf("USD" to BigDecimal("5")), mapOf("USD" to BigDecimal("50")))).error)
        assertNull("a cashier who closes blind is not told", typed("45125", mapOf("USD" to BigDecimal("8")), Drawers()).error)
    }

    @Test
    fun `change adds up exactly, or with the shillings in steps`() {
        fun leg(c: String, amount: String, value: String = amount) = ChangeLeg(c, BigDecimal(amount), BigDecimal(value))
        fun ok(vararg legs: ChangeLeg) = TillCurrencyEngine.isChangeFor(BigDecimal("45125"), legs.toList(), "UGX", hundred)
        assertTrue(ok(leg("USD", "8", "31600"), leg("UGX", "13500")))
        assertTrue(ok(leg("USD", "8", "31600"), leg("UGX", "13525")))
        assertTrue(ok(leg("UGX", "45100")))
        assertFalse(ok(leg("USD", "8", "31600")))
        assertFalse(ok(leg("UGX", "45200")))
        assertFalse(ok(leg("USD", "12", "47400")))
    }

    // ------------------------------------------------------------------ text

    @Test
    fun `amounts read the same in every locale`() {
        val before = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            assertEquals("UGX 20,000", TillCurrencyEngine.text(BigDecimal("20000.00"), "UGX"))
            assertEquals("USD 1,022.5", TillCurrencyEngine.text(BigDecimal("1022.50"), "USD"))
            assertEquals("SSP 1,000", TillCurrencyEngine.text(BigDecimal("1E+3"), "SSP"))
            assertEquals("1000", TillCurrencyEngine.input(BigDecimal("1E+3")))
        } finally {
            java.util.Locale.setDefault(before)
        }
    }

    @Test
    fun `quick amounts are the amount due and the notes above it`() {
        assertEquals(listOf("22.23", "23", "25", "30", "40"), TillCurrencyEngine.quickAmounts(BigDecimal("22.23"), usd.faces).map(::plain))
        assertEquals(listOf("20", "50", "100"), TillCurrencyEngine.quickAmounts(BigDecimal("20"), usd.faces).map(::plain))
        assertEquals(emptyList<String>(), TillCurrencyEngine.quickAmounts(BigDecimal.ZERO, usd.faces).map(::plain))
        assertEquals("without a list of notes only what is owed", listOf("7.5"), TillCurrencyEngine.quickAmounts(BigDecimal("7.50"), emptyList()).map(::plain))
    }
}
