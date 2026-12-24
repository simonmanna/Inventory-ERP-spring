package com.poscafe.pos.data.repo

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant

/**
 * ADR-S106 on the phone: money in other currencies, and cash in whole steps. In exact decimals and by the same rules as
 * the server (`TillTenderService`, `PosRounding`) and the web till (`till-currency.ts`, `retail-money.ts`); the shared
 * cases in `till-currency-vectors.json` hold the three together.
 *
 * Money in another currency counts at its value: amount × buy rate, half up at the decimals of the company's currency.
 * Only cash of the company's own currency is rounded, coming in and going out.
 */
object TillCurrencyEngine {
    /** Settings rows the server sends with every pull (`SyncPullService.withTillSettings`). */
    const val CURRENCIES_KEY = "pos.tillCurrencies"
    const val ROUNDING_KEY = "pos.cashRounding"

    /**
     * The phone sells from its own queue and cannot ask the server whether a rate still holds, so it takes other
     * currencies only while its last sync is at most this old.
     */
    const val MAX_SYNC_AGE_HOURS = 24

    /** Payment methods another currency can be taken with (`TillTenderService.FOREIGN_METHODS`). */
    val FOREIGN_METHODS = setOf("cash", "bank", "mobile_money")

    /** A rate as the server stored it: the sale names [rateId], so it is booked at the rate the customer was told. */
    data class Rate(val rateId: String, val rate: BigDecimal, val since: Instant?)

    data class Currency(
        val code: String,
        val decimals: Int,
        /** Notes and coins, largest first. */
        val faces: List<BigDecimal> = emptyList(),
        val allowChange: Boolean = false,
        /** What the till takes it at, and what it gives it at as change. */
        val buy: Rate? = null,
        val sell: Rate? = null,
    )

    /** A register's drawer of another currency; [balance] is what the books held in it at the last sync. */
    data class Drawer(
        val cashRegisterId: String,
        val currency: String,
        val decimals: Int,
        val accountId: String,
        val balance: BigDecimal,
    )

    data class Till(
        val base: Currency,
        val currencies: List<Currency>,
        val drawers: List<Drawer>,
        /** From which age on a rate is shown as an old one (0: never). */
        val rateOldAfterHours: Int,
    ) {
        fun currency(code: String?): Currency? = currencies.firstOrNull { it.code == code }

        fun drawersOf(cashRegisterId: String?): List<Drawer> = drawers.filter { it.cashRegisterId == cashRegisterId }

        /** The currencies cash is taken in at this register: those with a rate and a drawer. */
        fun cashCurrencies(cashRegisterId: String?): List<Currency> {
            val held = drawersOf(cashRegisterId).map { it.currency }.toSet()
            return currencies.filter { it.buy != null && it.code in held }
        }

        /** The currencies change may be given in at this register. */
        fun changeCurrencies(cashRegisterId: String?): List<Currency> {
            val held = drawersOf(cashRegisterId).map { it.currency }.toSet()
            return currencies.filter { it.allowChange && it.sell != null && it.code in held }
        }
    }

    /** How the company's cash is handed over: in steps of [increment]. [everyTotal]: other payments are rounded too. */
    data class CashRule(val increment: BigDecimal, val mode: String, val everyTotal: Boolean)

    // ------------------------------------------------------------------ what the server sent

    private fun obj(valueJson: String?): JsonObject? {
        if (valueJson.isNullOrBlank() || valueJson == "null") return null
        return runCatching { Json.parseToJsonElement(valueJson) as? JsonObject }.getOrNull()
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.dec(key: String): BigDecimal? = str(key)?.toBigDecimalOrNull()
    private fun JsonObject.flag(key: String): Boolean = str(key) == "true"
    private fun JsonObject.rows(key: String): List<JsonObject> =
        (this[key] as? JsonArray)?.filterIsInstance<JsonObject>() ?: emptyList()

    /** The till currencies from the pulled `pos.tillCurrencies` setting; null when the company takes none. */
    fun parse(valueJson: String?): Till? {
        val o = obj(valueJson) ?: return null
        if (!o.flag("enabled")) return null
        val base = (o["baseCurrency"] as? JsonObject)?.let(::currency) ?: return null
        return Till(
            base = base,
            currencies = o.rows("currencies").mapNotNull(::currency),
            drawers = o.rows("drawers").mapNotNull { d ->
                Drawer(
                    cashRegisterId = d.str("cashRegisterId") ?: return@mapNotNull null,
                    currency = d.str("currencyCode") ?: return@mapNotNull null,
                    decimals = d.str("decimals")?.toIntOrNull() ?: 2,
                    accountId = d.str("accountId") ?: return@mapNotNull null,
                    balance = d.dec("balance") ?: BigDecimal.ZERO,
                )
            },
            rateOldAfterHours = o.str("rateOldAfterHours")?.toIntOrNull() ?: 24,
        )
    }

    private fun currency(o: JsonObject): Currency? = Currency(
        code = o.str("currencyCode") ?: return null,
        decimals = o.str("decimals")?.toIntOrNull() ?: 2,
        faces = (o["denominations"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.toBigDecimalOrNull() }
            .filter { it.signum() > 0 }.distinctBy { it.stripTrailingZeros() }.sortedDescending(),
        allowChange = o.flag("allowChange"),
        buy = rate(o["buy"]),
        sell = rate(o["sell"]),
    )

    private fun rate(e: JsonElement?): Rate? {
        val o = e as? JsonObject ?: return null
        val rate = o.dec("rate")?.takeIf { it.signum() > 0 } ?: return null
        return Rate(
            rateId = o.str("rateId") ?: return null,
            rate = rate,
            since = o.str("inForceSince")?.let { runCatching { Instant.parse(it) }.getOrNull() },
        )
    }

    /**
     * How the server rounds cash (`pos.cashRounding`), as a pair: whether it said anything at all (an older server, or
     * a till that has not synced since the update, does not), and the rule, null when nothing is rounded.
     */
    fun parseRounding(valueJson: String?): Pair<Boolean, CashRule?> {
        val o = obj(valueJson) ?: return false to null
        val increment = o.dec("increment")?.takeIf { it.signum() > 0 } ?: return true to null
        return true to CashRule(increment, o.str("mode") ?: "nearest", o.str("appliesTo") == "all")
    }

    /**
     * [rule] in the shape of the setting, as a sale or refund names it: the company may round otherwise by the time it is
     * sent, and the books have to hold what was handed over.
     */
    fun ruleJson(rule: CashRule?): JsonObject = buildJsonObject {
        put("increment", TillPayment.num(rule?.increment ?: BigDecimal.ZERO))
        if (rule != null) {
            put("mode", rule.mode)
            put("appliesTo", if (rule.everyTotal) "all" else "cash")
        }
    }

    // ------------------------------------------------------------------ when other currencies are taken

    /** Why no other currency may be taken right now, in the cashier's words, or null when it may. */
    fun block(lastPullAt: Long?, now: Long): String? = when {
        lastPullAt == null -> "Sync this till before taking other currencies."
        now < lastPullAt -> "This till's clock reads earlier than its last sync. Fix the date and time before taking other currencies."
        now - lastPullAt > MAX_SYNC_AGE_HOURS * 3_600_000L ->
            "The rates on this till are more than $MAX_SYNC_AGE_HOURS hours old. Sync before taking other currencies."
        else -> null
    }

    /** Whether a rate has been in force for longer than the company thinks a rate lasts. */
    fun isOld(rate: Rate?, afterHours: Int, now: Instant): Boolean =
        afterHours > 0 && rate?.since != null && now.toEpochMilli() - rate.since.toEpochMilli() > afterHours * 3_600_000L

    // ------------------------------------------------------------------ amounts of another currency

    private fun unit(decimals: Int): BigDecimal = BigDecimal.ONE.movePointLeft(decimals)
    private fun half(decimals: Int): BigDecimal = BigDecimal("0.5").movePointLeft(decimals)

    /** What [amount] of another currency is worth at [rate], in the company's. */
    fun valueAt(amount: BigDecimal, rate: BigDecimal, baseDecimals: Int): BigDecimal =
        amount.multiply(rate).setScale(baseDecimals, RoundingMode.HALF_UP)

    /** The smallest amount worth at least [value]: what the customer owes in that currency. */
    fun amountCovering(value: BigDecimal, rate: BigDecimal, decimals: Int, baseDecimals: Int): BigDecimal {
        if (value.signum() <= 0 || rate.signum() <= 0) return BigDecimal.ZERO
        // from half a unit below it on, an amount rounds up to `value`
        return value.subtract(half(baseDecimals)).divide(rate, decimals, RoundingMode.CEILING).max(unit(decimals))
    }

    /** The largest amount worth no more than [value]: a payment that cannot give change, or the change itself. */
    fun amountWithin(value: BigDecimal, rate: BigDecimal, decimals: Int, baseDecimals: Int): BigDecimal {
        if (value.signum() <= 0 || rate.signum() <= 0) return BigDecimal.ZERO
        val limit = value.add(half(baseDecimals)) // worth this much, an amount rounds up and is over
        val amount = limit.divide(rate, decimals, RoundingMode.FLOOR)
        return (if (amount.multiply(rate).compareTo(limit) == 0) amount.subtract(unit(decimals)) else amount).max(BigDecimal.ZERO)
    }

    /** The largest amount not above [limit] that these notes and coins make, the largest first; any amount without a list. */
    fun largestPayable(limit: BigDecimal, faces: List<BigDecimal>, decimals: Int): BigDecimal {
        if (limit.signum() <= 0) return BigDecimal.ZERO
        var left = limit.setScale(decimals, RoundingMode.DOWN)
        if (faces.isEmpty()) return left
        var total = BigDecimal.ZERO
        for (face in faces.filter { it.signum() > 0 }.sortedDescending()) {
            val part = left.divideToIntegralValue(face).multiply(face)
            total = total.add(part)
            left = left.subtract(part)
        }
        return total
    }

    /** What is owed, then the next amounts one note size makes above it (USD 22.23 → 22.23 · 23 · 25 · 30 · 40). */
    fun quickAmounts(due: BigDecimal, faces: List<BigDecimal>, max: Int = 5): List<BigDecimal> {
        if (due.signum() <= 0) return emptyList()
        val ups = faces.filter { it.signum() > 0 && it.movePointRight(2) >= due }
            .map { due.divide(it, 0, RoundingMode.CEILING).multiply(it) }
        return (ups + due).distinctBy { it.stripTrailingZeros() }.sorted().take(max)
    }

    // ------------------------------------------------------------------ cash in whole steps

    /** [amount] as the company's cash is handed over, possibly nothing. */
    fun steps(amount: BigDecimal, rule: CashRule?): BigDecimal {
        if (rule == null) return amount
        val mode = when (rule.mode) {
            "down" -> RoundingMode.FLOOR
            "up" -> RoundingMode.CEILING
            else -> RoundingMode.HALF_UP
        }
        return amount.divide(rule.increment, 0, mode).multiply(rule.increment)
    }

    /** The same for something that has to be paid: never rounded down to nothing. */
    fun cash(amount: BigDecimal, rule: CashRule?): BigDecimal = steps(amount, rule).let { if (it.signum() == 0) amount else it }

    /** A payment as far as the sums go: [pays] is in the company's currency; [foreign]: it was taken in another one. */
    data class Pay(val method: String, val pays: BigDecimal = BigDecimal.ZERO, val foreign: Boolean = false) {
        val ownCash: Boolean get() = method == "cash" && !foreign
    }

    fun sumOf(pays: List<Pay>): BigDecimal = pays.fold(BigDecimal.ZERO) { a, p -> a.add(p.pays) }

    /** The bill before the cash in it is rounded: at the currency's decimals, and in steps where every total is. */
    fun bill(total: BigDecimal, rule: CashRule?, decimals: Int): BigDecimal {
        val whole = total.setScale(decimals, RoundingMode.HALF_UP)
        return if (rule?.everyTotal == true) cash(whole, rule) else whole
    }

    /**
     * What a bill is due at with these payments (`PosRounding.target`): what the others pay plus the cash that completes
     * it, rounded. With money in another currency and no cash next to it, a rest that no coin can pay is dropped.
     */
    fun due(total: BigDecimal, pays: List<Pay>, rule: CashRule?, decimals: Int): BigDecimal {
        val bill = bill(total, rule, decimals)
        val foreign = pays.any { it.foreign }
        val own = pays.any { it.ownCash }
        if (rule == null || (if (rule.everyTotal) !foreign else !own && !foreign)) return bill
        val other = sumOf(pays.filterNot { it.ownCash })
        val rest = bill.subtract(other)
        if (rest.signum() <= 0) return bill
        if (own) return other.add(cash(rest, rule))
        return if (steps(rest, rule).signum() == 0) other else bill
    }

    /**
     * What the payment [next] still has to cover after [pays] (0 or less: the bill is covered): own cash a round amount,
     * anything else exactly what is left.
     */
    fun left(next: Pay, pays: List<Pay>, total: BigDecimal, rule: CashRule?, decimals: Int): BigDecimal {
        val paid = sumOf(pays)
        if (pays.isNotEmpty()) {
            val left = due(total, pays, rule, decimals).subtract(paid)
            if (left.signum() <= 0) return left
        }
        val whole = if (next.ownCash) due(total, pays + next.copy(pays = BigDecimal.ZERO), rule, decimals) else bill(total, rule, decimals)
        return whole.subtract(paid)
    }

    // ------------------------------------------------------------------ change

    /** One part of the change; [value] is what it is worth in the company's currency, at [rate] in another one. */
    data class ChangeLeg(
        val currency: String,
        val amount: BigDecimal,
        val value: BigDecimal,
        val rateId: String? = null,
        val rate: BigDecimal? = null,
    )

    /** A way to give the change. [key] is the other currency it gives, or the company's for "all in our currency". */
    data class ChangeWay(val key: String, val legs: List<ChangeLeg>)

    /**
     * What a drawer can give back: what the shift holds of each currency ([holds]; null when it is not known, or the
     * cashier closes blind and must not learn it) and the cash this sale puts in ([cashIn]).
     */
    data class Drawers(val holds: Map<String, BigDecimal>? = null, val cashIn: Map<String, BigDecimal> = emptyMap()) {
        fun canGive(code: String): BigDecimal? =
            holds?.get(code)?.let { it.max(BigDecimal.ZERO).add(cashIn[code] ?: BigDecimal.ZERO) }
    }

    /** Change left for the company's own currency, as its cash is given: in steps, so possibly nothing. */
    private fun ownPart(rest: BigDecimal, rule: CashRule?): BigDecimal = if (rest.signum() > 0) steps(rest, rule) else rest

    private fun ownLeg(base: Currency, amount: BigDecimal): List<ChangeLeg> =
        if (amount.signum() > 0) listOf(ChangeLeg(base.code, amount, amount)) else emptyList()

    /**
     * The ways to give [changeDue] back, for the cashier to pick from or edit: all of it in the company's currency (the
     * first, preselected); then the currency that was too much ([over]): the largest amount its notes make that is worth
     * no more than the change and that the drawer holds, the rest in the company's currency; then the same for every
     * other currency of [currencies]. A sale paid and changed in the company's currency only gives it exactly.
     */
    fun suggestChange(
        changeDue: BigDecimal,
        base: Currency,
        currencies: List<Currency>,
        over: String?,
        paidInOther: Boolean,
        rule: CashRule?,
        drawers: Drawers = Drawers(),
    ): List<ChangeWay> {
        if (changeDue.signum() <= 0) return emptyList()
        val out = mutableListOf(ChangeWay(base.code, ownLeg(base, if (paidInOther) ownPart(changeDue, rule) else changeDue)))
        for (c in currencies.sortedByDescending { it.code == over }) {
            val sell = c.sell ?: continue
            var limit = amountWithin(changeDue, sell.rate, c.decimals, base.decimals)
            drawers.canGive(c.code)?.let { limit = limit.min(it) }
            val amount = largestPayable(limit, c.faces, c.decimals)
            if (amount.signum() <= 0) continue
            val value = valueAt(amount, sell.rate, base.decimals)
            val rest = changeDue.subtract(value)
            if (rest.signum() < 0) continue
            out += ChangeWay(c.code, listOf(ChangeLeg(c.code, amount, value, sell.rateId, sell.rate)) + ownLeg(base, ownPart(rest, rule)))
        }
        return out
    }

    /** What the cashier typed as change, or why it cannot be given like that. */
    data class TypedChange(val legs: List<ChangeLeg>, val error: String? = null)

    /**
     * The change with an amount typed per other currency; the rest goes back in the company's. A drawer that holds less
     * is only named when the cashier may know it ([Drawers.holds]).
     */
    fun changeFromAmounts(
        changeDue: BigDecimal,
        base: Currency,
        currencies: List<Currency>,
        amounts: Map<String, BigDecimal>,
        paidInOther: Boolean,
        rule: CashRule?,
        drawers: Drawers = Drawers(),
    ): TypedChange {
        val legs = mutableListOf<ChangeLeg>()
        for (c in currencies) {
            val amount = amounts[c.code]?.takeIf { it.signum() > 0 } ?: continue
            val sell = c.sell ?: return TypedChange(emptyList(), "Change cannot be given in ${c.code}")
            decimalsProblem(amount, c.code, c.decimals)?.let { return TypedChange(emptyList(), it) }
            if (drawers.canGive(c.code)?.let { amount > it } == true) return TypedChange(emptyList(), tooLittleIn(c.code))
            legs += ChangeLeg(c.code, amount, valueAt(amount, sell.rate, base.decimals), sell.rateId, sell.rate)
        }
        val rest = changeDue.subtract(legs.fold(BigDecimal.ZERO) { a, l -> a.add(l.value) })
        if (rest.signum() < 0) return TypedChange(emptyList(), "That is more than the change due")
        return TypedChange(legs + ownLeg(base, if (paidInOther || legs.isNotEmpty()) ownPart(rest, rule) else rest))
    }

    /**
     * The currency these parts of the change need more of than its drawer can give, or null. Also the company's own: with
     * dollars taken, the shillings that go back were in the drawer before. Nothing is known without [Drawers.holds].
     */
    fun shortIn(legs: List<ChangeLeg>, drawers: Drawers): String? = legs.groupBy { it.currency }.entries.firstOrNull { (code, parts) ->
        drawers.canGive(code)?.let { parts.fold(BigDecimal.ZERO) { a, l -> a.add(l.amount) } > it } == true
    }?.key

    /** [changeDue] all in the company's currency [code], next to money in another: in steps, so possibly nothing. */
    fun ownChange(changeDue: BigDecimal, code: String, rule: CashRule?): List<ChangeLeg> {
        val given = ownPart(changeDue, rule)
        return if (given.signum() > 0) listOf(ChangeLeg(code, given, given)) else emptyList()
    }

    /** Whether [legs] is a way to give [changeDue] back: worth it exactly, or with the company's own part in steps. */
    fun isChangeFor(changeDue: BigDecimal, legs: List<ChangeLeg>, baseCode: String, rule: CashRule?): Boolean {
        val own = legs.filter { it.currency == baseCode }.fold(BigDecimal.ZERO) { a, l -> a.add(l.amount) }
        val rest = changeDue.subtract(legs.filter { it.currency != baseCode }.fold(BigDecimal.ZERO) { a, l -> a.add(l.value) })
        return rest.signum() >= 0 && (own.compareTo(rest) == 0 || own.compareTo(ownPart(rest, rule)) == 0)
    }

    // ------------------------------------------------------------------ text

    /** No figure: it would tell a cashier who counts blind what the drawer holds. */
    fun tooLittleIn(code: String): String = "The $code drawer does not hold that much"

    /** Why [amount] is no amount of [code], which has [decimals], or null. */
    fun decimalsProblem(amount: BigDecimal, code: String, decimals: Int): String? = when {
        amount.stripTrailingZeros().scale() <= decimals -> null
        decimals == 0 -> "$code amounts have no decimals"
        else -> "$code amounts take at most $decimals decimals"
    }

    /** An amount with its currency and no more decimals than it needs ("USD 22.5", "UGX 20,000"), the same in every locale. */
    fun text(amount: BigDecimal, code: String): String = "$code ${number(amount)}"

    /** The number alone, grouped ("3,950"). */
    fun number(amount: BigDecimal): String {
        val plain = amount.stripTrailingZeros().let { if (it.scale() < 0) it.setScale(0) else it }
        return "%,.${plain.scale()}f".format(java.util.Locale.US, plain)
    }

    /** An amount for an input field: no grouping, no trailing zeros. */
    fun input(amount: BigDecimal): String =
        amount.stripTrailingZeros().let { if (it.scale() < 0) it.setScale(0) else it }.toPlainString()
}
