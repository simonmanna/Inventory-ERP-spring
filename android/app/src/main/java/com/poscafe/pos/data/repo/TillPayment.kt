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

    /** One payment: [worth] is the value of what was handed over, [pays] what of it the bill takes. */
    data class Leg(val tender: SaleRepository.Tender, val worth: BigDecimal, val pays: BigDecimal) {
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

    /** The payments in the order they were taken: each covers what is left of the bill, the rest of it is too much. */
    fun settle(total: BigDecimal, tenders: List<SaleRepository.Tender>, terms: Terms): Settled {
        val legs = mutableListOf<Leg>()
        for (t in tenders) {
            val left = left(total, t.method, t.currency != null, legs, terms)
            val worth = worth(t, terms.decimals)
            legs += Leg(t, worth, worth.min(left))
        }
        val due = TillCurrencyEngine.due(total, legs.map { it.pay }, terms.rule, terms.decimals)
        return Settled(due, legs, legs.fold(BigDecimal.ZERO) { a, l -> a.add(l.over) })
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
        val named = isNamed(settled, change, terms)
        val changeDue = settled.over.subtract(cashTip)
        // money taken after the bill was covered: only cash for the tip that joins cash of the same currency before it
        val idle = settled.legs.withIndex().firstOrNull { (i, l) ->
            l.pays.signum() == 0 && !(l.ownCash && settled.legs.take(i).any { it.ownCash && it.pays.signum() > 0 })
        }
        return when {
            !settled.covered || changeDue.signum() < 0 -> "The payments do not cover the ${TillCurrencyEngine.text(
                settled.due.add(cashTip), terms.base)} to collect"
            tooMuch != null -> "A ${tooMuch.tender.method.replace('_', ' ')} payment cannot be more than what is owed"
            // the server keeps a tip only from cash of the company's own currency
            named && cashTip.signum() > 0 && (settled.overCurrency != null || settled.legs.none { it.ownCash && it.pays.signum() > 0 }) ->
                "A cash tip is kept from cash in ${terms.base}. Take a card or mobile money tip, or none, with this payment"
            named && cashTip.signum() == 0 && idle != null ->
                "The bill was covered before the last payment. Take that payment off"
            change.isNotEmpty() && !TillCurrencyEngine.isChangeFor(changeDue, change, terms.base, terms.rule) ->
                "The change does not add up to ${TillCurrencyEngine.text(changeDue, terms.base)}"
            else -> null
        }
    }

    /** Whether the sale names another currency: then every payment says what was handed over, and the change is stated. */
    fun isNamed(settled: Settled, change: List<ChangeLeg>, terms: Terms): Boolean =
        settled.inOther || change.any { it.currency != terms.base }

    /**
     * The payments and the change as they are booked. In the company's currency only: the payments as they settle the
     * bill, and [amountTendered] when more cash was handed over (the change is its difference). With another currency:
     * what was handed over stands on each payment, and [change] says what went back.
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
        return Booked(legs, null, given, true)
    }

    /**
     * [legs] with a [tip] taken in a card, mobile money or bank payment back on that payment: what its account received.
     * A payment that was nothing but the tip is not among [legs] any more; it is found in the [original] ones.
     */
    fun withTip(legs: List<Leg>, tip: SaleRepository.Tip, original: List<SaleRepository.Tender>): List<Leg> {
        val amount = BigDecimal.valueOf(tip.amount)
        val i = legs.indexOfLast { it.tender.method == tip.method && !it.foreign }
        if (i < 0) return legs + Leg(original.last { it.method == tip.method && it.currency == null }, amount, amount)
        return legs.toMutableList().apply { set(i, legs[i].copy(worth = legs[i].worth.add(amount), pays = legs[i].pays.add(amount))) }
    }

    // ------------------------------------------------------------------ the wire, and the phone's own copy

    /** A decimal as a plain JSON number (never `1E+2`). */
    fun num(v: BigDecimal): JsonPrimitive =
        JsonPrimitive(v.stripTrailingZeros().let { if (it.scale() < 0) it.setScale(0) else it })

    /**
     * The payments as JSON: for the server ([own] false), or for the phone's own copy, which also keeps the rate a
     * payment was taken at and leaves the [cashTip] out of the cash (the tip has its own drawer row).
     */
    fun tendersJson(legs: List<Leg>, named: Boolean, own: Boolean = false, cashTip: BigDecimal = BigDecimal.ZERO): JsonArray = buildJsonArray {
        val tipFrom = if (own && cashTip.signum() > 0) legs.indexOfLast { it.ownCash } else -1
        legs.forEachIndexed { i, l ->
            add(buildJsonObject {
                put("method", l.tender.method)
                put("amount", num(l.pays))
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

    /** A payment of a stored sale. [amount] is what it paid of the bill; [currency] is null in the company's own. */
    data class Stored(
        val method: String,
        val accountId: String?,
        val amount: BigDecimal,
        val reference: String?,
        val currency: String?,
        val tenderAmount: BigDecimal?,
        val rate: BigDecimal?,
    ) {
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
        )
    }

    /**
     * The tip in a card, mobile money or bank payment of a stored sale of [total]: the payments are kept as they settle the
     * bill, so what is above it can only be that. A cash tip is not kept with the sale (it has its own drawer row).
     */
    fun tipOf(total: BigDecimal, paid: List<Stored>): SaleRepository.Tip? {
        val above = paid.fold(BigDecimal.ZERO) { a, t -> a.add(t.amount) }.subtract(total).setScale(2, RoundingMode.HALF_UP)
        val carrier = paid.lastOrNull { it.currency == null && it.method != "cash" && it.method in SaleRepository.TIP_METHODS }
        return if (above.signum() > 0 && carrier != null) SaleRepository.Tip(above.toDouble(), carrier.method) else null
    }

    fun changeOf(changeJson: String?): List<ChangeLeg> = rows(changeJson).mapNotNull { o ->
        ChangeLeg(
            o.str("currency") ?: return@mapNotNull null, o.dec("amount") ?: BigDecimal.ZERO, o.dec("value") ?: BigDecimal.ZERO,
            o.str("rateId"), o.dec("rate"),
        )
    }

    /** What a refund comes to: [amount] off the bill, [cash] out of the drawer. */
    data class RefundSum(val amount: BigDecimal, val cash: BigDecimal)

    /**
     * A refund of [amount] as the server pays it (`RefundPayout`, `TillTenderService.refund`): it goes back through the
     * payments of the bill in proportion to what is left of them ([cashLeft] of the cash, [otherLeft] of the rest).
     * Cash goes back in the company's currency, also for money that came in in another ([foreignCash]), in steps like
     * the cash of a sale. Only with everything back is cash of the company's own currency returned as it was taken.
     */
    fun refund(
        amount: BigDecimal,
        cashLeft: BigDecimal,
        otherLeft: BigDecimal,
        foreignCash: Boolean,
        everythingBack: Boolean,
        terms: Terms,
    ): RefundSum {
        val left = cashLeft.add(otherLeft)
        val whole = amount.setScale(terms.decimals, RoundingMode.HALF_UP).min(left)
        if (whole.signum() <= 0 || cashLeft.signum() <= 0) return RefundSum(whole.max(BigDecimal.ZERO), BigDecimal.ZERO)
        val share = if (otherLeft.signum() <= 0) whole
            else whole.multiply(cashLeft).divide(left, terms.decimals, RoundingMode.HALF_UP).min(whole)
        if (share.signum() == 0) return RefundSum(whole, share)
        val given = TillCurrencyEngine.cash(share, terms.rule)
        if (everythingBack) return RefundSum(whole, if (foreignCash) given else share)
        val rounded = whole.subtract(share).add(given)
        // never up to all that is left of the bill while goods of it are still out
        return if (rounded < left) RefundSum(rounded, given) else RefundSum(whole, if (foreignCash) given else share)
    }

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
