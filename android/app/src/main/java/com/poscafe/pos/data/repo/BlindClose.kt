package com.poscafe.pos.data.repo

import com.poscafe.pos.data.local.dao.CashSessionDao
import com.poscafe.pos.data.local.dao.SettingsDao
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Blind session closing (web: POS Settings, "Blind session closing"). While a shift is open, whoever may not approve a
 * cash difference is not told the cash the drawer should hold, nor (unless the company switched that off) what the
 * shift sold. The server ships the choice with the resolved capabilities; the rule is the server's
 * `CashSessionService.blindFor`. A closed shift is never blind: its count is done.
 */
@Singleton
class BlindClose @Inject constructor(
    settings: SettingsDao,
    sessions: CashSessionDao,
    private val auth: AuthRepository,
) {
    /** What to hide now from the person at the till. */
    data class Hidden(val cash: Boolean = false, val sales: Boolean = false)

    val hidden: Flow<Hidden> = combine(settings.byKeyFlow(CAPABILITIES_KEY), sessions.openFlow()) { row, open ->
        hiddenFor(row?.valueJson, open != null, auth.currentHas(APPROVE_VARIANCE))
    }

    companion object {
        const val CAPABILITIES_KEY = "pos.capabilities"
        const val APPROVE_VARIANCE = "cash_session:approve_variance"

        internal fun hiddenFor(capabilities: String?, shiftOpen: Boolean, mayApprove: Boolean): Hidden {
            if (!shiftOpen || mayApprove || capabilities == null) return Hidden()
            val caps = runCatching { Json.parseToJsonElement(capabilities) as? JsonObject }.getOrNull() ?: return Hidden()
            fun flag(key: String) = (caps[key] as? JsonPrimitive)?.content
            val blind = flag("blindClose") == "true"
            // An older server does not name blindSales: hide, as its default says.
            return Hidden(cash = blind, sales = blind && flag("blindSales") != "false")
        }
    }
}
