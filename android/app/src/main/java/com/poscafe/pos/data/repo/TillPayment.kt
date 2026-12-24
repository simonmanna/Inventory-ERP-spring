package com.poscafe.pos.data.repo

import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.repo.TillCurrencyEngine.CashRule
import com.poscafe.pos.data.repo.TillCurrencyEngine.ChangeLeg
import com.poscafe.pos.data.repo.TillCurrencyEngine.Pay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * A bill being paid at the phone (ADR-S106): what each payment covers, what the bill comes to with them, what is left
 * and what goes back. Pure: the payment sheet shows it and [SaleRepository] books it, so both come to the same.
 */
object TillPayment {

    /** The currencies and the rounding a bill is paid under. [decimals] are those of the company's currency [base]. */
    data class Terms(val base: String, val decimals: Int, val rule: CashRule?)

    /** The terms the server sent, or null while it has not said how cash is rounded ([valueJson]: `pos.cashRounding`). */
    fun terms(valueJson: String?, config: DeviceConfig): Terms? {
        val (said, rule) = TillCurrencyEngine.parseRounding(valueJson)
        return if (said) Terms(config.currencyCode, config.currencyDecimals, rule) else null
    }

    /**
     * One payment: [worth] is the value of what was handed over, [pays] what of it the bill takes. [tip]: what was charged
     * on top of it by card, mobile money or bank; its account got that too.
     */
    data class Leg(val tender: SaleRepository.Tender, val worth: BigDecimal, val pays: BigDecimal, val tip: BigDecimal = BigDecimal.ZERO) {
        val over: BigDecimal get() = worth.subtract(pays)
        val foreign: Boolean get() = tender.currency != null
        val ownCash: Boolean get() = tender.method == "cash" && !foreign
        val pay: Pay get() = Pay(tender.method, pays, foreign)
    }

    /** What the payments come to. [over] is what was handed over too much, a cash tip still in it. */
    data class Settled(val due: BigDecimal, val legs: List<Leg>, val over: BigDecimal) {
        val paid: BigDecimal get() = legs.fold(BigDecimal.ZERO) { a, l -> a.add(l.pays) }
        val covered: Boolean get() = legs.isNotEmpty() && paid >= due
        /** Part of the bill is paid in another currency. */
        val inOther: Boolean get() = legs.any { it.foreign }
        /** The currency of the payment that was too much (null: the company's own, or none was). */
        val overCurrency: String? get() = legs.lastOrNull { it.over.signum() > 0 }?.tender?.currency
        /** Cash of each currency these payments put in the drawer, the company's own under [base]. */
        fun cashIn(base: String): Map<String, BigDecimal> {
            val out = linkedMapOf<String, BigDecimal>()
            for (l in legs) {
                if (l.tender.method != "cash") continue
                val code = l.tender.currency ?: base
                out[code] = (out[code] ?: BigDecimal.ZERO).add(l.tender.tenderAmount.takeIf { l.foreign } ?: l.worth)
            }
            return out
        }
    }

    /** The value of what was handed over, in the company's currency. */
    fun worth(t: SaleRepository.Tender, decimals: Int): BigDecimal =
        if (t.currency != null && t.tenderAmount != null && t.rate != null) {
            TillCurrencyEngine.valueAt(t.tenderAmount, t.rate, decimals)
        } else {
            BigDecimal.valueOf(t.amount)
        }

    /**
     * The payments in the order they were taken: each covers what is left of the bill, the rest of it is too much. In
     * the company's currency alone, a card or mobile money payment of more than what is left takes the place of cash
     * taken before it, which then goes back as change.
     */
    fun settle(total: BigDecimal, tenders: List<SaleRepository.Tender>, terms: Terms): Settled {
        var legs = listOf<Leg>()
        for (t in tenders) {
            val left = left(total, t.method, t.currency != null, legs, terms)
            val worth = worth(t, terms.decimals)
            legs = legs + Leg(t, worth, worth.min(left))
        }
        if (legs.none { it.foreign } && legs.any { !it.ownCash && it.over.signum() > 0 }) legs = cashLast(total, legs, terms)
        val due = TillCurrencyEngine.due(total, legs.map { it.pay }, terms.rule, terms.decimals)
        return Settled(due, legs, legs.fold(BigDecimal.ZERO) { a, l -> a.add(l.over) })
    }

    /** [legs] with the cash paying only what the other payments leave of the bill; as they are when it cannot be so. */
    private fun cashLast(total: BigDecimal, legs: List<Leg>, terms: Terms): List<Leg> {
        val full = legs.map { if (it.ownCash) Pay("cash") else Pay(it.tender.method, it.worth) }
        var cash = TillCurrencyEngine.due(total, full, terms.rule, terms.decimals).subtract(TillCurrencyEngine.sumOf(full))
        val handed = legs.filter { it.ownCash }.fold(BigDecimal.ZERO) { a, l -> a.add(l.worth) }
        if (cash.signum() <= 0 || handed < cash) return legs
        return legs.map { l ->
            if (!l.ownCash) return@map l.copy(pays = l.worth)
            val part = l.worth.min(cash)
            cash = cash.subtract(part)
            l.copy(pays = part)
        }
    }

    /** What a payment by [method] still has to cover after [legs], never less than nothing. */
    fun left(total: BigDecimal, method: String, foreign: Boolean, legs: List<Leg>, terms: Terms): BigDecimal =
        TillCurrencyEngine.left(Pay(method, foreign = foreign), legs.map { it.pay }, total, terms.rule, terms.decimals)
            .max(BigDecimal.ZERO)

    /**
     * Why these payments cannot be booked, in the cashier's words, or null. [settled] is without a tip in a card, mobile
     * money or bank payment ([SaleRepository.withoutTip]); [cashTip] is one kept from the cash.
     */
    fun problem(settled: Settled, cashTip: BigDecimal, change: List<ChangeLeg>, terms: Terms): String? {
        val tooMuch = settled.legs.firstOrNull { it.over.signum() > 0 && it.tender.method != "cash" }
        val ownOnly = settled.legs.firstOrNull { it.foreign && it.tender.method !in TillCurrencyEngine.FOREIGN_METHODS }
        val named = isNamed(settled, change, terms)
        val fraction = if (!named) null else (settled.legs.filterNot { it.foreign }.map { it.worth } + cashTip)
            .firstNotNullOfOrNull { TillCurrencyEngine.decimalsProblem(it, terms.base, terms.decimals) }
        val changeDue = settled.over.subtract(cashTip)
        // money taken after the bill was covered: only cash for the tip that joins cash of the same currency before it
        val idle = settled.legs.withIndex().firstOrNull { (i, l) ->
            l.pays.signum() == 0 && !(l.ownCash && settled.legs.take(i).any { it.ownCash && it.pays.signum() > 0 })
        }
        return when {
            !settled.covered || changeDue.signum() < 0 -> "The payments do not cover the ${TillCurrencyEngine.text(
                settled.due.add(cashTip), terms.base)} to collect"
            ownOnly != null -> ownCurrencyOnly(ownOnly.tender.method, terms.base)
            fraction != null -> fraction
            tooMuch != null -> "A ${tooMuch.tender.method.replace('_', ' ')} payment cannot be more than what is owed"
            // the server keeps a tip only from cash of the company's own currency, and gives change from one payment: what
            // another currency was too much is never part of a tip, also when shillings were added for the rest of it
            named && cashTip.signum() > 0 &&
                (settled.legs.any { it.foreign && it.over.signum() > 0 } || settled.legs.none { it.ownCash && it.pays.signum() > 0 }) ->
                "A cash tip is kept from cash in ${terms.base}. Take a card or mobile money tip, or none, with this payment"
            named && cashTip.signum() == 0 && idle != null ->
                "The bill was covered before the last payment. Take that payment off"
            change.isNotEmpty() && !TillCurrencyEngine.isChangeFor(changeDue, change, terms.base, terms.rule) ->
                "The change does not add up to ${TillCurrencyEngine.text(changeDue, terms.base)}"
            else -> null
        }
    }

    /** Why a payment by [method] cannot be taken in another currency than [base]. */
    fun ownCurrencyOnly(method: String, base: String): String = "A ${method.replace('_', ' ')} payment is taken in $base only"

    /** Whether the sale names another currency: then every payment says what was handed over, and the change is stated. */
    fun isNamed(settled: Settled, change: List<ChangeLeg>, terms: Terms): Boolean =
        settled.inOther || change.any { it.currency != terms.base }

    /**
     * The payments and the change as they are booked. In the company's currency only: the payments as they settle the
     * bill, and [amountTendered] when more cash was handed over (the change is its difference). With another currency:
     * what was handed over stands on each payment, and [change] says what went back; the payment it came from is the
     * last one, as the server books it, since a refund goes back through them in that order.
     */
    data class Booked(val legs: List<Leg>, val amountTendered: BigDecimal?, val change: List<ChangeLeg>, val named: Boolean)

    fun book(settled: Settled, cashTip: BigDecimal, change: List<ChangeLeg>, terms: Terms): Booked {
        val named = isNamed(settled, change, terms)
        val handed = settled.legs.fold(BigDecimal.ZERO) { a, l -> a.add(l.worth) }
        if (!named) {
            return Booked(settled.legs.filter { it.pays.signum() > 0 },
                handed.takeIf { settled.over.signum() > 0 && settled.legs.any { l -> l.ownCash } }, emptyList(), false)
        }
        // cash of the company's own currency that came after the bill was covered (for the tip) belongs to the cash before it
        // left to itself, the change is all in the company's currency
        val back = settled.over.subtract(cashTip)
        val given = change.ifEmpty { TillCurrencyEngine.ownChange(back, terms.base, terms.rule) }
        val legs = mutableListOf<Leg>()
        for (l in settled.legs) {
            val before = legs.indexOfLast { it.ownCash }
            when {
                l.pays.signum() > 0 -> legs += l
                l.ownCash && before >= 0 -> legs[before] = legs[before].let { it.copy(worth = it.worth.add(l.worth)) }
            }
        }
        return Booked(legs.sortedBy { it.over.signum() > 0 }, null, given, true)
    }

    /**
     * [legs] with a [tip] taken by card, mobile money or bank on the account it came in on. A payment that was nothing
     * but the tip pays nothing of the bill, so it is only among the [original] ones: it gets a row of its own.
     */
    fun withTip(legs: List<Leg>, tip: SaleRepository.Tip, original: List<SaleRepository.Tender>): List<Leg> {
        val from = original[SaleRepository.tipped(original, tip)]
        val amount = BigDecimal.valueOf(tip.amount)
        val i = legs.indexOfLast { !it.foreign && it.tender.method == from.method && it.tender.accountId == from.accountId }
        if (i < 0) return legs + Leg(from, BigDecimal.ZERO, BigDecimal.ZERO, amount)
        return legs.toMutableList().apply { set(i, legs[i].copy(tip = amount)) }
    }

    // ------------------------------------------------------------------ the wire, and the phone's own copy

    /** A decimal as a plain JSON number (never `1E+2`). */
    fun num(v: BigDecimal): JsonPrimitive =
        JsonPrimitive(v.stripTrailingZeros().let { if (it.scale() < 0) it.setScale(0) else it })

    /**
     * The payments as JSON: for the server ([own] false), or for the phone's own copy. That one also keeps the rate a
     * payment was taken at and the tip in it, and leaves the [cashTip] out of the cash (the tip has its own drawer row).
     */
    fun tendersJson(legs: List<Leg>, named: Boolean, own: Boolean = false, cashTip: BigDecimal = BigDecimal.ZERO): JsonArray = buildJsonArray {
        val tipFrom = if (own && cashTip.signum() > 0) legs.indexOfLast { it.ownCash } else -1
        legs.forEachIndexed { i, l ->
            add(buildJsonObject {
                put("method", l.tender.method)
                put("amount", num(l.pays.add(l.tip)))
                if (l.tip.signum() > 0) put("tip", num(l.tip))
                l.tender.reference?.let { put("reference", it) }
                l.tender.accountId?.let { put("accountId", it) }
                if (l.foreign) {
                    put("tenderCurrency", l.tender.currency)
                    put("tenderAmount", num(l.tender.tenderAmount ?: BigDecimal.ZERO))
                    l.tender.rateId?.let { put("rateId", it) }
                    if (own) l.tender.rate?.let { put("rate", num(it)) }
                } else if (named && l.ownCash) {
                    val handed = if (i == tipFrom) l.worth.subtract(cashTip) else l.worth
                    if (handed.compareTo(l.pays) != 0) put("tenderAmount", num(handed))
                }
            })
        }
    }

    /** The change as JSON; the phone's own copy ([own]) also keeps what each part was worth, and at which rate. */
    fun changeJson(change: List<ChangeLeg>, own: Boolean = false): JsonArray = buildJsonArray {
        change.forEach { c ->
            add(buildJsonObject {
                put("currency", c.currency)
                put("amount", num(c.amount))
                c.rateId?.let { put("rateId", it) }
                if (own) {
                    put("value", num(c.value))
                    c.rate?.let { put("rate", num(it)) }
                }
            })
        }
    }

    /**
     * A payment of a stored sale, or what went back on it with a refund. [amount] is in the company's currency, with the
     * [tip] in it; [currency] is null in the company's own. [payment]: which payment of the sale a refund went back on.
     */
    data class Stored(
        val method: String,
        val accountId: String?,
        val amount: BigDecimal,
        val reference: String?,
        val currency: String?,
        val tenderAmount: BigDecimal?,
        val rate: BigDecimal?,
        val tip: BigDecimal = BigDecimal.ZERO,
        val payment: Int? = null,
    ) {
        /** What of it is the bill's. */
        val ofBill: BigDecimal get() = amount.subtract(tip)

        /** As it was taken, for a receipt: what was handed over, and what that was worth. */
        fun tender(decimals: Int): SaleRepository.Tender {
            val handed = when {
                currency == null -> tenderAmount ?: amount
                tenderAmount != null && rate != null -> TillCurrencyEngine.valueAt(tenderAmount, rate, decimals)
                else -> amount
            }
            return SaleRepository.Tender(method, handed.toDouble(), reference, accountId, currency, tenderAmount, null, rate)
        }
    }

    private fun rows(json: String?): List<JsonObject> =
        json?.let { runCatching { (Json.parseToJsonElement(it) as? JsonArray)?.filterIsInstance<JsonObject>() }.getOrNull() } ?: emptyList()

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.dec(key: String): BigDecimal? = str(key)?.toBigDecimalOrNull()

    fun tendersOf(tendersJson: String?): List<Stored> = rows(tendersJson).map { o ->
        Stored(
            method = o.str("method") ?: "cash",
            accountId = o.str("accountId"),
            amount = o.dec("amount") ?: BigDecimal.ZERO,
            reference = o.str("reference"),
            currency = o.str("tenderCurrency"),
            tenderAmount = o.dec("tenderAmount"),
            rate = o.dec("rate"),
            tip = o.dec("tip") ?: BigDecimal.ZERO,
            payment = o.str("payment")?.toIntOrNull(),
        )
    }

    /**
     * The payments of a stored sale of [total]. One from before the tip was kept on its payment: the payments settle the
     * bill, so what is above it can only be a tip. (A cash tip is not kept with the sale: it has its own drawer row.)
     */
    fun paidOf(tendersJson: String?, total: Double): List<Stored> {
        val rows = tendersOf(tendersJson)
        if (rows.any { it.tip.signum() > 0 }) return rows
        val above = rows.fold(BigDecimal.ZERO) { a, t -> a.add(t.amount) }.subtract(BigDecimal.valueOf(total)).setScale(2, RoundingMode.HALF_UP)
        val i = rows.indexOfLast { it.currency == null && it.method != "cash" && it.method in SaleRepository.TIP_METHODS }
        return if (above.signum() <= 0 || i < 0) rows else rows.toMutableList().apply { set(i, rows[i].copy(tip = above.min(rows[i].amount))) }
    }

    /** The tip in a card, mobile money or bank payment of [paid]. */
    fun tipOf(paid: List<Stored>): SaleRepository.Tip? =
        paid.firstOrNull { it.tip.signum() > 0 }?.let { SaleRepository.Tip(it.tip.toDouble(), it.method) }

    fun changeOf(changeJson: String?): List<ChangeLeg> = rows(changeJson).mapNotNull { o ->
        ChangeLeg(
            o.str("currency") ?: return@mapNotNull null, o.dec("amount") ?: BigDecimal.ZERO, o.dec("value") ?: BigDecimal.ZERO,
            o.str("rateId"), o.dec("rate"),
        )
    }

    /** What a refund gave [back] on each payment, as it is kept with it (the shape of a sale's own copy). */
    fun storedJson(back: List<Stored>): String = buildJsonArray {
        back.forEach { t ->
            add(buildJsonObject {
                t.payment?.let { put("payment", it) }
                put("method", t.method)
                put("amount", num(t.amount))
                if (t.tip.signum() > 0) put("tip", num(t.tip))
                t.accountId?.let { put("accountId", it) }
                t.currency?.let { put("tenderCurrency", it) }
                t.tenderAmount?.let { put("tenderAmount", num(it)) }
                t.rate?.let { put("rate", num(it)) }
            })
        }
    }.toString()

    /**
     * The cash a stored sale moved, by currency (the company's own under [base]): what was handed over, less the change.
     * A sale stored before the phone knew other currencies has its change taken off the cash already.
     */
    fun cashMoves(tendersJson: String?, changeJson: String?, base: String): Map<String, BigDecimal> {
        val out = linkedMapOf<String, BigDecimal>()
        fun move(code: String, amount: BigDecimal) { out[code] = (out[code] ?: BigDecimal.ZERO).add(amount) }
        for (t in tendersOf(tendersJson)) if (t.method == "cash") move(t.currency ?: base, t.tenderAmount ?: t.amount)
        for (c in changeOf(changeJson)) move(c.currency, c.amount.negate())
        return out
    }
}
