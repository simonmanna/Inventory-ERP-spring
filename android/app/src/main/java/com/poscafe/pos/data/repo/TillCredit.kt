package com.poscafe.pos.data.repo

import com.poscafe.pos.data.local.entity.CustomerCreditEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.math.BigDecimal

/**
 * A sale on the customer's account without the server: the limits of the web till (`offline-quote.ts`, `payment-rules.ts`).
 * What was left at the last sync, less the credit sales this till has not delivered yet. The server decides when the sale
 * arrives: it is then kept in any case, and one over the limit waits for a person under Sync reviews.
 */
object TillCredit {

    data class Standing(
        val limit: BigDecimal,
        val onHold: Boolean,
        /** What the customer owes: at the last sync, and by this till since. */
        val outstanding: BigDecimal,
        /** What may still be sold on credit; null without a limit. */
        val available: BigDecimal?,
    )

    /** The credit sales of [payloads] (`sale.checkout` operations still on this device) to [partnerId]. */
    fun unsent(payloads: List<String>, partnerId: String): BigDecimal = payloads.mapNotNull { text ->
        val p = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return@mapNotNull null
        fun str(k: String) = (p[k] as? JsonPrimitive)?.contentOrNull
        if (str("settleMode") == "credit" && str("partnerId") == partnerId) str("expectedTotal")?.toBigDecimalOrNull() else null
    }.fold(BigDecimal.ZERO, BigDecimal::add)

    /** A customer the till knows nothing about has no limit. */
    fun standing(synced: CustomerCreditEntity?, unsent: BigDecimal): Standing {
        fun money(s: String?) = s?.toBigDecimalOrNull() ?: BigDecimal.ZERO
        val limit = money(synced?.creditLimit)
        return Standing(
            limit = limit,
            onHold = synced?.creditHold == true,
            outstanding = money(synced?.exposure).max(BigDecimal.ZERO).add(unsent),
            available = if (limit.signum() > 0) limit.min(money(synced?.headroom)).subtract(unsent).max(BigDecimal.ZERO) else null,
        )
    }

    /** Why this sale cannot go on the customer's account, null when it can. */
    fun problem(standing: Standing, total: BigDecimal, money: (Double) -> String): String? = when {
        standing.onHold -> "This customer is on credit hold — new credit sales are blocked."
        standing.limit.signum() <= 0 ->
            "This customer has no credit limit, so they cannot buy on account. Ask the office to set one, or take payment now."
        standing.available != null && standing.available.add(CENT) < total ->
            "Over the credit limit: only ${money(standing.available.toDouble())} of credit is left."
        else -> null
    }

    private val CENT = BigDecimal("0.01")
}
