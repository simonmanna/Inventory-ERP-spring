package com.poscafe.pos.data.repo

import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.account.AccountException
import com.poscafe.pos.data.account.AccountParsers
import com.poscafe.pos.data.account.AccountRepository
import com.poscafe.pos.data.remote.WholeShopApi
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import retrofit2.HttpException
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What every till of the shop sold together, from the server this phone uses. Needs a connection and the person's own
 * account; the phone's own figures stay there without either.
 */
@Singleton
class WholeShop @Inject constructor(
    private val api: WholeShopApi,
    private val account: AccountRepository,
    private val config: DeviceConfig,
) {
    data class Method(val method: String, val total: Double)

    /** What is left after costs; [expenses] and [net] are null for who may not see the expenses. */
    data class Profit(val cost: Double, val gross: Double, val expenses: Double?, val net: Double?)

    /** [asOf]: the server is a copy and has everything until then; null: it is the main server, or too old to say. */
    data class Figures(
        val sales: Double,
        val refunds: Double,
        val net: Double,
        val receipts: Int,
        val average: Double,
        val discounts: Double,
        val tax: Double,
        val byMethod: List<Method>,
        val profit: Profit?,
        val asOf: Instant?,
    )

    /** Offered to who is signed in with an account that may read the till reports. */
    val offered: Boolean get() = !config.standalone && has("pos:reports")

    private fun has(right: String) = account.account.value?.permissions?.contains(right) == true

    suspend fun figures(from: LocalDate, to: LocalDate, withProfit: Boolean = true): Result<Figures> = try {
        val asOf = asOf()
        val sales = account.authed { api.sales(it, from.toString(), to.toString()) }
        val profit = if (!withProfit || !has("sales:cost:read")) null else try {
            account.authed { api.profit(it, from.toString(), to.toString()) }
        } catch (e: HttpException) {
            null // an older server, or the right was taken away: the sales still stand
        }
        Result.success(read(sales, profit, asOf))
    } catch (e: CancellationException) {
        throw e
    } catch (e: HttpException) {
        val body = runCatching { e.response()?.errorBody()?.string() }.getOrNull()
        Result.failure(AccountException(AccountParsers.errorMessage(body, e.code()), status = e.code()))
    } catch (e: IOException) {
        Result.failure(AccountException("No connection to the server. The figures of this till are still here."))
    } catch (e: Exception) {
        Result.failure(e)
    }

    private suspend fun asOf(): Instant? = try {
        asOf(api.mode())
    } catch (e: HttpException) {
        null // a server from before it could say
    }

    companion object {
        private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
        private fun JsonObject.amount(key: String): Double = text(key)?.toDoubleOrNull() ?: 0.0

        internal fun asOf(mode: JsonObject): Instant? = mode.text("dataAsOf")?.let { runCatching { Instant.parse(it) }.getOrNull() }

        internal fun read(sales: JsonObject, profit: JsonObject?, asOf: Instant?): Figures {
            val t = sales["totals"] as? JsonObject ?: throw IllegalStateException("The server's answer has no totals")
            return Figures(
                sales = t.amount("grossSales"),
                refunds = t.amount("refunds"),
                net = t.amount("netSales"),
                receipts = t.amount("orders").toInt(),
                average = t.amount("avgOrderValue"),
                discounts = t.amount("discounts"),
                tax = t.amount("taxes"),
                byMethod = (sales["byMethod"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                    .map { Method(it.text("method") ?: "other", it.amount("total")) }.sortedByDescending { it.total },
                profit = (profit?.get("totals") as? JsonObject)?.let { p ->
                    Profit(p.amount("costOfSales"), p.amount("grossProfit"), p.text("expenses")?.toDoubleOrNull(), p.text("netProfit")?.toDoubleOrNull())
                },
                asOf = asOf,
            )
        }
    }
}
