package com.poscafe.pos.data.repo

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/**
 * The total of a receipt in the company's second currency (Company Settings on the server), as the server's own receipts
 * print it. Only information for the customer. [rate]: units of the company's currency for 1 unit of [currency].
 */
data class ReceiptEquivalent(val currency: String, val rate: BigDecimal, val decimals: Int) {

    /** "In USD (at 4,500)". */
    val label: String
        get() = "In $currency (at ${TillCurrencyEngine.number(rate.round(MathContext(8, RoundingMode.HALF_UP)))})"

    /** "USD 22.22", or null when [total] comes to nothing in this currency. */
    fun text(total: Double): String? {
        val value = BigDecimal.valueOf(total).divide(rate, decimals, RoundingMode.HALF_UP)
        return if (value.signum() == 0) null else "$currency ${"%,.${decimals}f".format(java.util.Locale.US, value)}"
    }

    companion object {
        /** The settings row the server sends with every pull (`SyncPullService.withTillSettings`). */
        const val KEY = "pos.receiptEquivalent"

        /** From the settings row or from a sale that kept it; null when there is no second currency. */
        fun parse(valueJson: String?): ReceiptEquivalent? {
            if (valueJson.isNullOrBlank()) return null
            val o = runCatching { Json.parseToJsonElement(valueJson) as? JsonObject }.getOrNull() ?: return null
            fun str(key: String) = (o[key] as? JsonPrimitive)?.contentOrNull
            return ReceiptEquivalent(
                currency = str("currency")?.takeIf { it.isNotBlank() } ?: return null,
                rate = str("rate")?.toBigDecimalOrNull()?.takeIf { it.signum() > 0 } ?: return null,
                decimals = str("decimals")?.toIntOrNull()?.coerceIn(0, 6) ?: 2,
            )
        }
    }
}
