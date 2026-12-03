package com.poscafe.pos.data.lp

import com.poscafe.pos.data.crm.CrmParsers
import com.poscafe.pos.data.crm.CrmRepository
import com.poscafe.pos.data.remote.LpApi
import java.io.IOException
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import retrofit2.HttpException

/** One case in the manager inbox. The subject's name is shown only as the server returns it (never the caller's own). */
data class LpCaseItem(
    val id: String,
    val number: String,
    val title: String,
    val severity: String,
    val state: String,
    val businessDate: String,
    val subjectName: String?,
    val assigneeId: String?,
    val assigneeName: String?,
    val acknowledgedAt: String?,
    val dueAt: String?,
) {
    /** Unacknowledged and past its due time. */
    fun overdue(now: Instant = Instant.now()): Boolean =
        acknowledgedAt == null && state != "closed" && dueAt?.let { runCatching { Instant.parse(it) }.getOrNull() }?.isBefore(now) == true
}

object LpInboxParsers {
    private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { this[k] !is JsonNull }?.contentOrNull

    /** The `data` rows of `GET /loss-prevention/cases`; rows without an id are skipped. Critical first, then overdue. */
    fun cases(body: JsonObject): List<LpCaseItem> {
        val rows = body["data"] as? JsonArray ?: return emptyList()
        val items = rows.mapNotNull { r ->
            val o = r as? JsonObject ?: return@mapNotNull null
            val id = o.str("id") ?: return@mapNotNull null
            LpCaseItem(
                id = id,
                number = o.str("caseNumber") ?: "",
                title = o.str("title") ?: "",
                severity = o.str("severity") ?: "info",
                state = o.str("state") ?: "open",
                businessDate = o.str("businessDate") ?: "",
                subjectName = o.str("subjectName"),
                assigneeId = o.str("assigneeId"),
                assigneeName = o.str("assigneeName"),
                acknowledgedAt = o.str("acknowledgedAt"),
                dueAt = o.str("dueAt"),
            )
        }
        val rank = mapOf("critical" to 0, "warning" to 1, "info" to 2)
        return items.sortedWith(compareBy<LpCaseItem>({ rank[it.severity] ?: 3 }, { if (it.overdue()) 0 else 1 }))
    }
}

/** AI-2 manager inbox: open cases needing attention, acknowledge and assign-to-me, with the account session. */
@Singleton
class LpInboxRepository @Inject constructor(private val api: LpApi, private val crm: CrmRepository) {

    class LpException(message: String, val signedOut: Boolean = false) : Exception(message)

    fun canInvestigate(): Boolean = crm.can("lp:investigate")
    fun canAssign(): Boolean = crm.can("lp:assign")
    fun userId(): String? = crm.current()?.userId

    private fun bearer(): String = crm.current()?.let { "Bearer ${it.accessToken}" }
        ?: throw LpException("Sign in with your account to see loss-prevention cases.", signedOut = true)

    suspend fun inbox(): Result<List<LpCaseItem>> = call {
        LpInboxParsers.cases(api.cases(bearer(), mapOf("state" to "open", "acknowledged" to "false", "pageSize" to "100")))
    }

    suspend fun acknowledge(id: String): Result<Unit> = call { api.acknowledge(bearer(), id, buildJsonObject { }); Unit }

    suspend fun assignToMe(id: String): Result<Unit> = call {
        val me = userId() ?: throw LpException("Sign in with your account first.", signedOut = true)
        api.assign(bearer(), id, buildJsonObject { put("assigneeId", me) })
        Unit
    }

    private suspend fun <T> call(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: LpException) {
        Result.failure(e)
    } catch (e: HttpException) {
        val body = runCatching { e.response()?.errorBody()?.string() }.getOrNull()
        Result.failure(LpException(CrmParsers.errorMessage(body, e.code()), signedOut = e.code() == 401))
    } catch (e: IOException) {
        Result.failure(LpException("No connection to the server. Cases need the network."))
    } catch (e: Exception) {
        Result.failure(LpException(e.message ?: "Something went wrong."))
    }
}
