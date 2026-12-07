package com.poscafe.pos.data.repo

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Android review A1 (B2, owner decision D2): the till prices the service charge exactly as the server's
 * `PosServiceCharge.compute` does, so an offline dine-in bill carries the same charge (and VAT on it) as the web till.
 * The server ships the resolved policy as the `pos.serviceCharge` setting; the sale is sent with
 * `serviceChargeApplied` so the server re-prices it with the charge instead of skipping it.
 *
 * Server rule: amount = bill subtotal (after discounts, before tax) × percent / 100, rounded HALF_UP to the money
 * scale; the charge is one tax-exclusive line carrying the policy's tax (or the default sales tax).
 */
object ServiceChargeEngine {
    const val SETTING_KEY = "pos.serviceCharge"
    private val HUNDRED = BigDecimal(100)

    data class Policy(
        val active: Boolean,
        val percent: Double,
        /** `dine_in` (default) or `all`. */
        val appliesTo: String,
        val lineLabel: String,
        val taxId: String?,
        val moneyScale: Int,
    ) {
        fun appliesTo(orderType: String): Boolean = active && percent > 0 && (appliesTo == "all" || orderType == "dine_in")
    }

    data class Charge(
        val label: String,
        /** Net amount (before tax). */
        val amount: Double,
        val tax: Double,
        /** What the charge adds to the bill (6 decimals, like the cart total). */
        val total: Double,
    )

    /** The policy from the pulled `pos.serviceCharge` setting; null when absent or unreadable (no charge). */
    fun parse(valueJson: String?): Policy? {
        if (valueJson.isNullOrBlank() || valueJson == "null") return null
        val o: JsonObject = runCatching { Json.parseToJsonElement(valueJson).jsonObject }.getOrNull() ?: return null
        fun str(k: String) = o[k]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }?.takeIf { it != "null" }
        return Policy(
            active = o["active"]?.jsonPrimitive?.booleanOrNull == true,
            percent = o["percent"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
            appliesTo = str("appliesTo") ?: "dine_in",
            lineLabel = str("lineLabel") ?: "Service charge",
            taxId = str("effectiveTaxId"),
            moneyScale = o["moneyScale"]?.jsonPrimitive?.intOrNull ?: 2,
        )
    }

    /**
     * The charge on a bill whose cart [totals] were priced by [CartEngine], or null when none applies.
     * [taxRatePercent] is the rate of [Policy.taxId] (0 when untaxed).
     */
    fun charge(policy: Policy?, orderType: String, totals: CartEngine.CartTotals, taxRatePercent: Double): Charge? {
        if (policy == null || !policy.appliesTo(orderType)) return null
        // Server base.subtotal(): the lines' amounts after discounts, before tax = total − tax at 6 decimals.
        val base = BigDecimal.valueOf(totals.total).subtract(BigDecimal.valueOf(totals.taxTotal))
        if (base.signum() <= 0) return null
        val amount = base.multiply(BigDecimal.valueOf(policy.percent))
            .divide(HUNDRED, policy.moneyScale.coerceIn(0, 6), RoundingMode.HALF_UP)
        if (amount.signum() <= 0) return null
        // One tax-exclusive line, priced by the same golden-tested maths as every cart line.
        val line = CartEngine.CartLine(
            lineId = "service-charge",
            name = policy.lineLabel,
            quantity = 1.0,
            baseUnitPrice = amount.toDouble(),
            taxRatePercent = if (policy.taxId == null) 0.0 else taxRatePercent,
            taxInclusive = false,
            taxId = policy.taxId,
        )
        val t = CartEngine.lineTotals(line, transactionDiscountPercent = 0.0)
        return Charge(policy.lineLabel, amount.toDouble(), t.tax, t.total)
    }

    /** [totals] with [charge] added to the tax and the total (the cart's own lines are unchanged). */
    fun withCharge(totals: CartEngine.CartTotals, charge: Charge?): CartEngine.CartTotals {
        if (charge == null) return totals
        val six = { a: Double, b: Double ->
            BigDecimal.valueOf(a).add(BigDecimal.valueOf(b)).setScale(6, RoundingMode.HALF_UP).toDouble()
        }
        // The subtotal stays the items' (the bill shows the charge on its own row); tax and total include it.
        return totals.copy(
            taxTotal = six(totals.taxTotal, charge.tax),
            total = six(totals.total, charge.total),
        )
    }
}
