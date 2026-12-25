package com.poscafe.pos

import com.poscafe.pos.data.local.entity.SettingEntity
import com.poscafe.pos.data.remote.PushOp
import com.poscafe.pos.data.repo.CartEngine
import com.poscafe.pos.data.repo.CartEngine.CartLine
import com.poscafe.pos.data.repo.CashSessionRepository
import com.poscafe.pos.data.repo.PaymentDesk
import com.poscafe.pos.data.repo.PaymentSums
import com.poscafe.pos.data.repo.RefundRepository
import com.poscafe.pos.data.repo.RefundRepository.RefundLine
import com.poscafe.pos.data.repo.SaleRepository
import com.poscafe.pos.data.repo.ServiceChargeEngine
import com.poscafe.pos.data.repo.SyncRepository
import com.poscafe.pos.data.repo.TillCurrencyEngine
import com.poscafe.pos.data.repo.TillPayment
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Random

/**
 * ADR-S106 — a day of refunds in a café whose own money has no cents (as shillings): bills with a tax on top and one in
 * the price, add-ons, things that were free, discounts and a service charge, paid in one to four parts (cash of three
 * currencies, two wallets, a bank account held in another currency), some with a tip, and taken back a part at a time.
 * The office changes its mind about the rounding while they are sold and given back.
 *
 * What the phone tells the cashier to give back is recorded next to what it sends (`refunds.json`); the backend's
 * `PosTillCurrencyPhoneIT` replays the day and holds every amount of it to what the server books. The bills are drawn by
 * lot, the same ones each time.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class RefundDayTest : RecordedDay("refunds-pull.json") {

    private val random = Random(24)
    private fun chance(oneIn: Int) = random.nextInt(oneIn) == 0
    private fun <T> any(of: List<T>): T = of[random.nextInt(of.size)]

    private fun product(name: String, price: Int, tax: String? = null, inPrice: Boolean = false) = CartLine(
        lineId = name, productId = "{{$name}}", name = name, quantity = 1.0, baseUnitPrice = price.toDouble(),
        taxId = tax, taxRatePercent = if (tax == null) 0.0 else 18.0, taxInclusive = inPrice,
    )

    /** What the café sells; its server has the same prices and taxes (`PosTillCurrencyPhoneIT.cafe`). */
    private val menu = listOf(
        product("tea", 3_700),
        product("cake", 9_650),
        product("fish", 40_333),
        product("bag", 10),
        product("water", 0),
        product("beer", 12_345, "{{vatOnTop}}"),
        product("wine", 11_999, "{{vatInPrice}}", inPrice = true),
        CartLine("dish", menuItemId = "{{dish}}", name = "dish", quantity = 1.0, baseUnitPrice = 8_500.0),
    )
    private val addOns = listOf(
        CartEngine.AccompanimentSel("{{chips}}", "Chips", 1_250.0),
        CartEngine.AccompanimentSel("{{salad}}", "Salad", 0.0),
    )

    private fun cart(): List<CartLine> = List(1 + random.nextInt(4)) { i ->
        val item = any(menu)
        item.copy(
            lineId = "$i", quantity = any(listOf(1.0, 1.0, 2.0, 3.0, 4.0, 1.5)),
            accompaniments = if (item.menuItemId != null) addOns.filter { random.nextBoolean() } else emptyList(),
        ).let { if (it.baseUnitPrice > 100 && chance(5)) it.copy(discountPercent = any(listOf(7.5, 100.0)), discountReason = "Regular guest") else it }
    }

    /** One of the buttons of the payment sheet. */
    private class Way(val method: String, val code: String? = null, val tile: String? = null)
    private val ways = listOf(
        Way("cash"), Way("cash"), Way("mobile_money", tile = "Mobile money"), Way("mobile_money", tile = "Airtel"),
        Way("cash", strong), Way("cash", weak), Way("bank", strong, "Strong transfer"),
    )

    /** A payment by [way] of all that is [left] ([last]), else of a part of it; null when it cannot be made. */
    private suspend fun payment(desk: PaymentDesk, way: Way, left: BigDecimal, last: Boolean): SaleRepository.Tender? {
        val rate = way.code?.let { desk.currency(it)!!.buy!!.rate }
        val part = left.multiply(BigDecimal(1 + random.nextInt(7))).divide(BigDecimal(8), 0, RoundingMode.DOWN)
        val amount = when {
            rate == null && way.method != "cash" -> if (last) left else part
            rate == null -> if (last) left.add(BigDecimal(any(listOf(0, 0, 500, 5_000)))) else part.movePointLeft(2).setScale(0, RoundingMode.DOWN).movePointRight(2)
            // notes, more than is owed with the last ones; a transfer to the cent, never more than is owed
            way.method == "cash" -> (if (last) left else part).divide(rate, 0, if (last) RoundingMode.UP else RoundingMode.DOWN)
            else -> (if (last) left else part).divide(rate, 2, RoundingMode.DOWN)
        }
        return if (amount.signum() > 0) pay(desk, TillCurrencyEngine.input(amount), way.code, way.tile) else null
    }

    /** What a guest hands over for [total] and a [tip], and how the change goes back; null when the sheet refuses it. */
    private suspend fun handedOver(desk: PaymentDesk, total: Double, tip: Double): Pair<PaymentSums.Result, List<TillCurrencyEngine.ChangeLeg>>? {
        val sums = PaymentSums(total, tip, desk)
        val parts = 1 + random.nextInt(4)
        val taken = mutableListOf<SaleRepository.Tender>()
        while (!sums.result(taken).complete) {
            if (taken.size == 6) return null
            val way = any(ways)
            val left = sums.remaining(taken, way.method, way.code != null)
            taken += payment(desk, way, left, last = taken.size >= parts - 1) ?: return null
        }
        val r = sums.result(taken)
        if (r.problem != null) return null
        val change = sums.changeWays(r).takeIf { it.isNotEmpty() }?.let(::any)?.legs.orEmpty()
        return (r to change).takeIf { sums.result(taken, change).problem == null }
    }

    /** Rings a bill up as the sheet does; null when nothing is to be paid for it. */
    private suspend fun sell(): SaleRepository.CompletedSale? {
        val lines = cart()
        val type = if (chance(3)) "dine_in" else "takeaway"
        val off = if (chance(5)) 3.3 else 0.0
        val items = CartEngine.totals(lines, off)
        val total = ServiceChargeEngine.withCharge(items, sales.serviceCharge(type, items)).total
        val desk = desk()
        if (TillCurrencyEngine.bill(BigDecimal.valueOf(total), desk.terms.rule, desk.terms.decimals).signum() == 0) return null
        val tip = if (chance(4)) 1_500.0 else 0.0
        var paid = handedOver(desk, total, tip)
        while (paid == null) paid = handedOver(desk, total, tip)
        val (r, change) = paid
        return sales.checkout(
            cashier, lines, r.tenders, db.cashSessionDao().open()!!.id, orderType = type, transactionDiscountPercent = off,
            discountReason = "Slow kitchen".takeIf { off > 0 }, tip = r.tip, change = change,
        )
    }

    /** The office rounds another way from now on, and the phone hears of it. */
    private suspend fun rounds(mode: String) =
        db.settingsDao().upsertAll(listOf(SettingEntity(TillCurrencyEngine.ROUNDING_KEY, """{"increment":100,"mode":"$mode","appliesTo":"cash"}""")))

    /** What the cashier was told for each refund, by its operation. */
    private val told = linkedMapOf<String, JsonObject>()
    private var tips = 0
    private var inOther = 0

    /** Takes a part of [sale] back, or all of it that is still out; false when the phone says there is no money in it. */
    private suspend fun giveBack(sale: String, all: Boolean, named: List<RefundLine>? = null): Boolean {
        val open = refunds.refundable(sale).filter { it.remaining > 0 }
        val lines = named ?: if (all) null else open.filter { open.size == 1 || random.nextBoolean() }.ifEmpty { listOf(open.first()) }
            .map { RefundLine(it.lineIndex, if (it.remaining > 1 && random.nextBoolean()) 1.0 else it.remaining) }
        val r = runCatching { refunds.refund(cashier, sale, "Sent back", approval.managerId, approval.pin, lines, any(RefundRepository.DISPOSITIONS.toList())) }
            .getOrElse { assertEquals("Nothing was paid for this, so there is no money to give back", it.message); return false }
        val back = TillPayment.tendersOf(r.refund.tendersJson)
        if (r.cashTip.signum() > 0 || back.any { it.tip.signum() > 0 }) tips++
        if (back.any { it.currency != null }) inOther++
        told[r.refund.id] = buildJsonObject {
            put("amount", TillPayment.num(BigDecimal.valueOf(r.refund.amount)))
            put("cash", TillPayment.num(r.cash))
            put("cashTip", TillPayment.num(r.cashTip))
            put("back", Json.parseToJsonElement(r.refund.tendersJson!!))
        }
        return true
    }

    @Test
    fun `a day of refunds, as the cashier was told and as it is sent`() = runBlocking {
        sync()
        assertEquals("a company whose money has no cents", 0, config.currencyDecimals)
        val shift = sessions.open(
            cashier, "{{registerId}}", 0.0, notes = "Floats",
            others = listOf(CashSessionRepository.OpeningCount(strong, BigDecimal("200"), "{{strongSafe}}")),
        )
        sessions.recordMovement(cashier, "pay_in", 5_000_000.0, "Change money", "{{equity}}")
        sessions.recordMovement(cashier, "pay_in", 100_000.0, "Small notes", "{{equity}}", currency = weak)

        // five cakes for 13 notes, taken back one at a time and each rounded up: 48,300 for the 48,250 they cost
        rounds("up")
        val sums = PaymentSums(48_250.0, 0.0, desk())
        val notes = sums.result(listOf(pay(desk(), "13", strong)))
        val change = sums.changeWays(notes).first { it.key == config.currencyCode }.legs
        val cakes = sales.checkout(cashier, listOf(menu[1].copy(quantity = 5.0)), notes.tenders, shift.id, change = change).localId
        repeat(5) { giveBack(cakes, all = false, listOf(RefundLine(0, 1.0))) }
        assertEquals(listOf("9700", "9700", "9700", "9700", "9500"), told.values.map { it["cash"].toString() })

        val modes = listOf("nearest", "nearest", "up", "down")
        val sold = List(60) { if (chance(4)) rounds(any(modes)); sell() }.filterNotNull()
        for (sale in sold) {
            if (chance(8)) continue
            var parts = 1 + random.nextInt(4)
            while (refunds.refundable(sale.localId).any { it.remaining > 0 } && parts-- > 0) {
                if (chance(4)) rounds(any(modes))
                giveBack(sale.localId, all = parts == 0 && chance(2))
            }
        }
        assertTrue("${sold.size} sales, ${told.size} refunds, $tips tips given back, $inOther in another currency",
            sold.size >= 50 && told.size >= 70 && tips >= 5 && inOther >= 5)

        val x = sessions.xReport()!!
        sessions.close(cashier, x.expectedCash, null, x.expectedByAccount.filterKeys { it == "{{wallet}}" || it == "{{airtel}}" }, emptyMap(), null,
            x.others.associate { it.currency to it.expected })
        assertEquals(0.0, sessions.zReport(shift.id)!!.variance!!, 0.0)

        SyncRepository(api, db, config).pushAll()
        val ops = api.pushed.flatMap { it.ops }
        assertEquals("in the order it happened", (1L..ops.size).toList(), ops.map { it.deviceSeq })
        recorded("refunds.json", """{"deviceId":"${config.deviceId}","ops":[""" + ops.joinToString(",\n", "\n", "\n") { Json.encodeToString(PushOp.serializer(), it) } +
            """],"told":{""" + told.entries.joinToString(",\n", "\n", "\n") { (id, said) -> "\"$id\":$said" } + "}}")
    }
}
