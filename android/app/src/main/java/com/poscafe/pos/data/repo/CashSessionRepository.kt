package com.poscafe.pos.data.repo

import androidx.room.withTransaction
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.PosDatabase
import com.poscafe.pos.data.local.dao.CashInventoryDao
import com.poscafe.pos.data.local.dao.CashSessionDao
import com.poscafe.pos.data.local.dao.OpQueueDao
import com.poscafe.pos.data.local.dao.RefundDao
import com.poscafe.pos.data.local.dao.RegisterDao
import com.poscafe.pos.data.local.dao.SaleDao
import com.poscafe.pos.data.local.dao.SettingsDao
import com.poscafe.pos.data.local.dao.TabDao
import com.poscafe.pos.data.local.entity.LedgerAccountEntity
import com.poscafe.pos.data.local.entity.LocalCashMovementEntity
import com.poscafe.pos.data.local.entity.LocalCashSessionEntity
import com.poscafe.pos.data.local.entity.LocalRefundEntity
import com.poscafe.pos.data.local.entity.LocalSaleEntity
import com.poscafe.pos.data.local.entity.OpQueueEntity
import com.poscafe.pos.data.local.entity.PaymentMethodEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/**
 * Offline cash sessions. The device runs its OWN register (one CashRegister
 * per device — structurally no cross-device session conflicts). GL posting
 * happens exclusively on the server when the ops replay in order:
 * open → sales → movements → close.
 *
 * Every op is shaped to pass the server's shift rules on replay, pre-checked
 * here against the pulled cash reference data (ledger accounts, tender
 * methods) so a cashier learns about a problem at the till, not from a
 * dead-letter hours later:
 *   - open: the counted float may not be below the drawer ledger; float added
 *     on top of it needs a funding account and a reason;
 *   - movement: a reason and a counterpart account (adjustments: short/over);
 *   - close: every shift-tracked tender counted (or marked not counted with a
 *     reason + manager), a variance explained, open tabs settled, and no
 *     rejected sync ops outstanding.
 *
 * ADR-S106: a register can keep a drawer per other currency (USD, SSP) next to
 * its own. The shift opens with a float in each, money goes in and out of the
 * one it is in, and each is counted at the close.
 *
 * Every write checks and records in one transaction: two of them started at once
 * (a double tap) run one after the other, and a crash leaves no record without
 * its op.
 */
@Singleton
class CashSessionRepository @Inject constructor(
    private val dao: CashSessionDao,
    private val saleDao: SaleDao,
    private val refundDao: RefundDao,
    private val opQueue: OpQueueDao,
    private val registerDao: RegisterDao,
    private val refs: CashInventoryDao,
    private val tabDao: TabDao,
    private val config: DeviceConfig,
    private val settingsDao: SettingsDao,
    private val db: PosDatabase,
) {

    fun openSession(): Flow<LocalCashSessionEntity?> = dao.openFlow()

    /** Recent sessions (open + closed) for the shift history list. */
    fun recentSessions(): Flow<List<LocalCashSessionEntity>> = dao.recent()

    // ---------------------------------------------------------------- context

    /** What the cash dialogs need to offer only server-valid choices. */
    data class CashContext(
        /** The register's drawer account (null until reference data is pulled). */
        val drawer: LedgerAccountEntity?,
        val floatSources: List<LedgerAccountEntity>,
        val payInAccounts: List<LedgerAccountEntity>,
        val payOutAccounts: List<LedgerAccountEntity>,
        val shortOver: LedgerAccountEntity?,
        /** Tender accounts counted at close — one entry per account. */
        val trackedTenders: List<PaymentMethodEntity>,
        /** ADR-S106: this register's drawers of other currencies, as the last sync brought them. */
        val otherDrawers: List<TillCurrencyEngine.Drawer> = emptyList(),
        private val accounts: List<LedgerAccountEntity> = emptyList(),
    ) {
        /** True once the server's cash reference data has reached this device. */
        val synced: Boolean get() = drawer != null

        /**
         * Where cash of [currency] (null: the company's) may have come from or go to: a safe or bank held in it, or an
         * account that holds no cash. Money of one currency against a safe of another is an exchange, not a movement.
         */
        fun counterparts(movementType: String, currency: String?): List<LedgerAccountEntity> {
            val role = if (movementType == "pay_in") "pay_in" else "pay_out"
            if (currency == null) return accounts.filter { it.has(role) }
            return accounts.filter { it.has("$role:$currency") || (it.has(role) && !it.isCashEquivalent) }
        }
    }

    /** The other currencies this till takes (`pos.tillCurrencies`); null when none, or before the first sync. */
    suspend fun till(): TillCurrencyEngine.Till? =
        TillCurrencyEngine.parse(settingsDao.byKey(TillCurrencyEngine.CURRENCIES_KEY)?.valueJson)

    suspend fun context(cashRegisterId: String?): CashContext {
        val accounts = refs.accounts()
        val registerId = cashRegisterId ?: dao.open()?.cashRegisterId
        val register = registerId?.let { id -> registerDao.all().firstOrNull { it.id == id } }
        val drawer = register?.defaultAccountId?.let { id -> accounts.firstOrNull { it.id == id } }
        return CashContext(
            drawer = drawer,
            floatSources = accounts.filter { it.has("float_source") },
            payInAccounts = accounts.filter { it.has("pay_in") },
            payOutAccounts = accounts.filter { it.has("pay_out") },
            shortOver = accounts.firstOrNull { it.has("cash_short_over") },
            // A wallet or bank account held in another currency is not counted at the close (the server's rule too).
            trackedTenders = refs.paymentMethods()
                .filter { it.trackInShift && it.accountId != null && it.accountCurrency == null }
                .distinctBy { it.accountId },
            otherDrawers = closedSinceSync(registerId).let { closed -> till()?.drawersOf(registerId).orEmpty().map { it.after(closed) } },
            accounts = accounts,
        )
    }

    /**
     * The last shift on this register while the balances of the last sync do not know its close yet. The server books its
     * count as what the drawers hold, so the next shift starts from that: a till that changes shifts without a
     * connection was asked where the money came from that the cashier before had left in the drawer.
     */
    private suspend fun closedSinceSync(cashRegisterId: String?): LocalCashSessionEntity? {
        val last = cashRegisterId?.let { dao.lastClosed(it) } ?: return null
        val unsent = opQueue.queuedOfType("cash_session.close").any { op ->
            val of = runCatching { (Json.parseToJsonElement(op.payloadJson) as JsonObject)["sessionId"] as? JsonPrimitive }.getOrNull()?.contentOrNull
            of != null && (of == last.id || of == last.serverId)
        }
        return last.takeIf { unsent || (last.closedAt ?: 0L) > (config.lastPullAt ?: 0L) }
    }

    private fun TillCurrencyEngine.Drawer.after(closed: LocalCashSessionEntity?): TillCurrencyEngine.Drawer =
        amountsOf(closed?.closingCurrenciesJson)[currency]?.let { copy(balance = it) } ?: this

    // ------------------------------------------------------------------- open

    /** Everything the open-shift dialog shows: registers, drawer ledgers, float sources. */
    data class OpeningOptions(
        val registers: List<com.poscafe.pos.data.local.entity.CashRegisterEntity>,
        /** registerId → drawer ledger balance at last pull (absent = unknown). */
        val drawerBalance: Map<String, Double>,
        val floatSources: List<LedgerAccountEntity>,
        /** registerId → its drawers of other currencies, with what the books held in them at the last pull. */
        val otherDrawers: Map<String, List<TillCurrencyEngine.Drawer>> = emptyMap(),
        /** Currency → the safes and banks held in it, that a float in it can come from. */
        val otherSources: Map<String, List<LedgerAccountEntity>> = emptyMap(),
    )

    /** What was counted in a drawer of another currency at the opening, and where money added to it came from. */
    data class OpeningCount(val currency: String, val amount: BigDecimal, val sourceAccountId: String? = null)

    suspend fun openingOptions(): OpeningOptions {
        val accounts = refs.accounts().associateBy { it.id }
        val registers = registerDao.active()
        val closed = registers.associate { it.id to closedSinceSync(it.id) }
        val others = till()?.drawers.orEmpty().map { it.after(closed[it.cashRegisterId]) }
        return OpeningOptions(
            registers = registers,
            drawerBalance = registers.mapNotNull { r ->
                r.defaultAccountId?.let { accounts[it]?.balance }?.let { r.id to (closed[r.id]?.closingCounted ?: it) }
            }.toMap(),
            floatSources = accounts.values.filter { it.has("float_source") },
            otherDrawers = others.groupBy { it.cashRegisterId },
            otherSources = others.map { it.currency }.distinct().associateWith { c ->
                accounts.values.filter { it.has("float_source:$c") }
            },
        )
    }

    suspend fun open(
        actorUserId: String,
        cashRegisterId: String,
        openingFloat: Double,
        sourceAccountId: String? = null,
        notes: String? = null,
        /** ADR-S106: the counts of the register's other drawers; one left out opens with what the books hold in it. */
        others: List<OpeningCount> = emptyList(),
    ): LocalCashSessionEntity = db.withTransaction {
        check(dao.open() == null) { "A session is already open on this device" }
        // Android review A2 (B3): the till used to treat a shift as closed the moment it queued the close. When the
        // server then refused that close, a new shift was refused too and every later sale failed. A rejected close
        // must be resolved first (Sync screen: fix and resend it); a close still waiting to upload is fine — the
        // server applies the close before this open.
        opQueue.failedOfType("cash_session.close").firstOrNull()?.let { rejected ->
            error(
                "The server did not accept the last shift close" +
                    (rejected.lastError?.let { ": $it" } ?: "") +
                    ". Resolve it on the Sync screen (fix and resend the close) before opening a new shift.",
            )
        }
        require(openingFloat >= 0) { "The opening float cannot be negative" }
        val ctx = context(cashRegisterId)
        val ledger = ctx.drawer?.balance?.let { closedSinceSync(cashRegisterId)?.closingCounted ?: it }
        if (ledger != null) {
            val funding = openingFloat - ledger
            check(funding >= -0.005) {
                "The counted float is below the drawer's recorded ${fmt(ledger)}. Record the removal in the back office before opening."
            }
            if (funding > 0.005) {
                val source = sourceAccountId?.let { id -> ctx.floatSources.firstOrNull { it.id == id } }
                require(source != null && !notes.isNullOrBlank()) {
                    "Choose where the extra ${fmt(funding)} came from and give a reason"
                }
                source.balance?.let { bal ->
                    check(bal + 0.005 >= funding) { "${source.name} only has ${fmt(bal)} recorded" }
                }
            }
        }
        val needsSource = ledger != null && openingFloat - ledger > 0.005
        val drawers = ctx.otherDrawers.map { d -> d to otherOpening(d, others.firstOrNull { it.currency == d.currency }, notes) }

        val id = UUID.randomUUID().toString()
        val now = Instant.now()
        val session = LocalCashSessionEntity(
            id = id,
            cashRegisterId = cashRegisterId,
            actorUserId = actorUserId,
            openedAt = now.toEpochMilli(),
            closedAt = null,
            openingFloat = openingFloat,
            closingCounted = null,
            varianceReason = null,
            status = "open",
            syncStatus = "queued",
            serverId = null,
            openingCurrenciesJson = drawers.takeIf { it.isNotEmpty() }?.let { amounts(it.associate { (d, a) -> d.currency to a }) },
        )
        dao.insert(session)
        enqueue(id, "cash_session.open", actorUserId, now, buildJsonObject {
            put("cashRegisterId", cashRegisterId)
            put("openingFloat", openingFloat)
            put("clientId", id)
            if (needsSource) put("openingSourceAccountId", sourceAccountId)
            // Only a drawer whose count differs from the books is named: the others open with what the books hold then.
            val counted = drawers.filter { (d, amount) -> amount.compareTo(d.balance) != 0 }
            if (counted.isNotEmpty()) {
                put("openingCurrencies", buildJsonArray {
                    counted.forEach { (d, amount) ->
                        add(buildJsonObject {
                            put("currency", d.currency)
                            put("amount", TillPayment.num(amount))
                            others.first { it.currency == d.currency }.sourceAccountId?.let { put("sourceAccountId", it) }
                        })
                    }
                })
            }
            notes?.takeIf { it.isNotBlank() }?.let { put("notes", it.trim()) }
        })
        session
    }

    /** What the drawer [d] opens with, under the rules of the till's own drawer: not below the books, more only from a source. */
    private suspend fun otherOpening(d: TillCurrencyEngine.Drawer, count: OpeningCount?, notes: String?): BigDecimal {
        if (count == null) return d.balance
        require(count.amount.signum() >= 0) { "The opening float cannot be negative" }
        require(count.amount.stripTrailingZeros().scale() <= d.decimals) { "${d.currency} amounts take at most ${d.decimals} decimals" }
        val funding = count.amount.subtract(d.balance)
        check(funding.signum() >= 0) {
            "The counted ${d.currency} float is below the drawer's recorded ${TillCurrencyEngine.text(d.balance, d.currency)}. " +
                "Record the removal in the back office before opening."
        }
        if (funding.signum() > 0) {
            val source = count.sourceAccountId?.let { id -> refs.accounts().firstOrNull { it.id == id && it.has("float_source:${d.currency}") } }
            require(source != null && !notes.isNullOrBlank()) {
                "Choose where the extra ${TillCurrencyEngine.text(funding, d.currency)} came from and give a reason"
            }
            source.balance?.let { bal ->
                check(BigDecimal.valueOf(bal) >= funding) { "${source.name} only has ${TillCurrencyEngine.text(BigDecimal.valueOf(bal), d.currency)} recorded" }
            }
        }
        return count.amount
    }

    // --------------------------------------------------------------- movement

    /**
     * Pay-in / pay-out / adjustment on the open drawer. [counterpartAccountId]
     * is where the money came from or went (safe, bank, expense, owner…);
     * adjustments always book to the cash short/over account. Cash leaving the
     * drawer (pay-out, adjustment) needs a manager holding cash_session:cash_out
     * who is not the shift's cashier — their PIN travels with the op.
     */
    suspend fun recordMovement(
        actorUserId: String,
        movementType: String,
        amount: Double,
        reason: String,
        counterpartAccountId: String?,
        approval: Approval? = null,
        opId: String = UUID.randomUUID().toString(),
        /** ADR-S106: the other currency the money is in ([amount] is in it); null for the company's own. */
        currency: String? = null,
    ): Unit = db.withTransaction {
        val session = dao.open() ?: error("No open session")
        require(movementType in setOf("pay_in", "pay_out", "adjustment")) { "Unknown movement type" }
        require(amount != 0.0 && (movementType == "adjustment" || amount > 0)) { "Enter a positive amount" }
        require(reason.isNotBlank()) { "A reason is required for a cash movement" }
        val ctx = context(session.cashRegisterId)
        if (currency != null) {
            val drawer = ctx.otherDrawers.firstOrNull { it.currency == currency }
            require(drawer != null) { "This register has no $currency drawer" }
            require(BigDecimal.valueOf(amount).stripTrailingZeros().scale() <= drawer.decimals) {
                "$currency amounts take at most ${drawer.decimals} decimals"
            }
        }
        val counterpart = if (movementType == "adjustment") ctx.shortOver?.id ?: counterpartAccountId else counterpartAccountId
        // Standalone tills never sync, so the server's counterpart rule does not apply.
        require(!counterpart.isNullOrBlank() || config.standalone) {
            if (ctx.synced) "Select the account this cash ${if (movementType == "pay_in") "came from" else "went to"}"
            else "Sync with the server first — cash accounts have not reached this device"
        }
        if (movementType != "pay_in" && !config.standalone) {
            requireNotNull(approval) { "A manager must approve cash leaving the drawer" }
            require(approval.managerId != session.actorUserId) { "The shift's cashier cannot approve their own cash-out" }
        }
        if (movementType == "pay_out") {
            val x = xReport()
            val onHand = if (currency == null) x?.expectedCash else x?.drawer(currency)?.expected?.toDouble() ?: 0.0
            check(onHand == null || amount <= onHand + 0.005) { "The drawer does not hold that much cash" } // no figure: the cashier may be closing blind
        }
        val now = Instant.now()
        dao.insertMovement(
            LocalCashMovementEntity(
                id = opId,
                sessionLocalId = session.id,
                movementType = movementType,
                amount = amount,
                reason = reason.trim(),
                occurredAt = now.toEpochMilli(),
                syncStatus = "queued",
                currencyCode = currency,
                counterpartAccountId = counterpart,
            ),
        )
        enqueue(opId, "cash_session.movement", actorUserId, now, buildJsonObject {
            put("sessionId", session.id) // clientId — resolved server-side
            put("movementType", movementType)
            put("amount", amount)
            currency?.let { put("currency", it) }
            put("reason", reason.trim())
            counterpart?.let { put("counterpartAccountId", it) }
            approval?.let {
                put("approvedById", it.managerId)
                put("managerPin", it.pin)
            }
        })
    }

    // ------------------------------------------------------------------ no sale

    /**
     * "No sale": the cashier opens the drawer without a sale (LP2b). Queued as a
     * `cash_drawer.open` op with reason `no_sale` against the open shift; the
     * server records a CashDrawerOpening, which loss prevention counts per
     * cashier. No money moves, so there is no approval and no local ledger row.
     * The server takes a no-sale only on the actor's own shift, so a colleague's
     * shift is refused here instead of dead-lettering on replay.
     */
    suspend fun recordNoSale(
        actorUserId: String,
        note: String?,
        opId: String = UUID.randomUUID().toString(),
    ) {
        val session = dao.open() ?: error("No open session")
        require(session.actorUserId == null || session.actorUserId == actorUserId) {
            "This cash session belongs to a different cashier"
        }
        enqueue(opId, "cash_drawer.open", actorUserId, Instant.now(), noSalePayload(session.id, note))
    }

    /**
     * AI-0 (ADR-S102): cart lines taken off or reduced before they were sent to the
     * kitchen. The cart lives on this till until checkout, so without this op the
     * removal left no trace anywhere. Queued as one `sale.line_removed` op on the
     * open shift (one op per user action; a cleared cart carries all its lines).
     * Without an open shift there is nothing to attach it to and nothing is queued.
     * Returns whether an op was queued.
     */
    suspend fun recordCartRemoval(
        actorUserId: String,
        cartRef: String,
        lines: List<RemovedLine>,
        billPrinted: Boolean = false,
        opId: String = UUID.randomUUID().toString(),
        at: Instant = Instant.now(),
    ): Boolean {
        if (lines.isEmpty()) return false
        val session = dao.open() ?: return false
        enqueue(opId, "sale.line_removed", actorUserId, at, cartRemovalPayload(session.id, cartRef, lines, billPrinted))
        return true
    }

    // ------------------------------------------------------------------ close

    /** Manager approval: a cash-out, or a close with not-counted tenders / wallet or large cash variance. */
    data class Approval(val managerId: String, val pin: String)

    /** What blocks a close right now, as a message — null when closing is allowed. */
    suspend fun closeBlocker(): String? {
        val failed = opQueue.failedNow()
        if (failed > 0) return "$failed rejected sync op(s) must be resolved on the Sync screen before closing"
        val tabs = tabDao.openCount()
        if (tabs > 0) return "$tabs open table order(s) must be settled or voided before closing"
        return null
    }

    suspend fun close(
        actorUserId: String,
        closingCounted: Double,
        varianceReason: String?,
        closingAccounts: Map<String, Double> = emptyMap(),
        uncountedAccounts: Map<String, String> = emptyMap(),
        approval: Approval? = null,
        /** ADR-S106: what was counted in each drawer of another currency. */
        others: Map<String, BigDecimal> = emptyMap(),
    ): Unit = db.withTransaction {
        val session = dao.open() ?: error("No open session")
        require(closingCounted >= 0) { "Counted cash cannot be negative" }
        require(others.values.all { it.signum() >= 0 }) { "Counted cash cannot be negative" }
        closeBlocker()?.let { error(it) }
        val ctx = context(session.cashRegisterId)
        val missing = ctx.trackedTenders.filter { it.accountId !in closingAccounts && it.accountId !in uncountedAccounts }
        require(missing.isEmpty()) {
            "Enter closing balances for: ${missing.joinToString { it.label }} (or mark them not counted with a reason)"
        }
        require(uncountedAccounts.values.all { it.isNotBlank() }) { "Give a reason for every tender that was not counted" }
        val x = xReport()
        val uncounted = x?.others.orEmpty().filter { it.mustCount && it.currency !in others }
        require(uncounted.isEmpty()) { "Count the ${uncounted.joinToString { it.currency }} drawer before closing" }
        val variance = x?.let { closingCounted - it.expectedCash } ?: 0.0
        val otherDiff = x?.others.orEmpty().mapNotNull { d -> others[d.currency]?.let { d.currency to it.subtract(d.expected) } }
        val walletDiff = x?.let { rep ->
            closingAccounts.any { (acc, observed) -> abs(observed - (rep.expectedByAccount[acc] ?: 0.0)) > 0.005 }
        } ?: false
        if (abs(variance) > 0.005 || walletDiff || otherDiff.any { it.second.signum() != 0 }) {
            require(!varianceReason.isNullOrBlank()) { "Explain the difference between counted and expected balances" }
        }
        if (uncountedAccounts.isNotEmpty() || walletDiff || needsManager(variance, otherDiff, till())) {
            requireNotNull(approval) { "A manager must approve this close" }
        }
        require(approval == null || approval.managerId != actorUserId) { "The session cashier cannot approve their own close" }

        val now = Instant.now()
        val accountsJson = buildJsonObject { closingAccounts.forEach { (k, v) -> put(k, v) } }
        // An empty drawer that stayed empty is not named: the server counts it as nothing, and may not know it any more.
        val drawers = x?.others.orEmpty().filter { it.currency in others && (it.mustCount || others.getValue(it.currency).signum() != 0) }
        dao.close(
            session.id, now.toEpochMilli(), closingCounted, varianceReason, accountsJson.toString(),
            others.takeIf { it.isNotEmpty() }?.let(::amounts),
        )
        enqueue(UUID.randomUUID().toString(), "cash_session.close", actorUserId, now, buildJsonObject {
            // The local id is the session's clientId — the server maps it to its
            // own id (open earlier in this batch) or it already is the server id.
            put("sessionId", session.serverId ?: session.id)
            put("closingCounted", closingCounted)
            if (closingAccounts.isNotEmpty()) put("closingAccounts", accountsJson)
            if (drawers.isNotEmpty()) {
                put("closingCurrencies", buildJsonArray {
                    drawers.forEach { d ->
                        add(buildJsonObject {
                            put("currency", d.currency)
                            put("counted", TillPayment.num(others.getValue(d.currency)))
                        })
                    }
                })
            }
            if (uncountedAccounts.isNotEmpty()) putJsonObject("uncountedAccounts") {
                uncountedAccounts.forEach { (k, v) -> put(k, v.trim()) }
            }
            varianceReason?.takeIf { it.isNotBlank() }?.let { put("varianceReason", it.trim()) }
            approval?.let {
                put("approvedById", it.managerId)
                put("managerPin", it.pin)
            }
            // What the reason and the approval are about: the books may expect something else by the time this arrives,
            // and a difference that nobody saw here is then reviewed. Not for a server from before it asked for it.
            if (x != null && settingsDao.byKey(TillCurrencyEngine.ROUNDING_KEY) != null) putJsonObject("tillExpected") {
                fun amount(v: Double) = TillPayment.num(BigDecimal.valueOf(v).setScale(config.currencyDecimals, RoundingMode.HALF_UP))
                put("cash", amount(x.expectedCash))
                if (drawers.isNotEmpty()) putJsonObject("currencies") { drawers.forEach { put(it.currency, TillPayment.num(it.expected)) } }
                if (closingAccounts.isNotEmpty()) putJsonObject("accounts") {
                    closingAccounts.keys.forEach { put(it, amount(x.expectedByAccount[it] ?: 0.0)) }
                }
            }
        })
    }

    // ---------------------------------------------------------------- reports

    /**
     * ADR-S106: a shift's drawer of another currency, in that currency: what it opened with, what sales put in and
     * change took out, cash moved in and out, and the count of a closed shift.
     */
    data class CurrencyDrawer(
        val currency: String,
        val opening: BigDecimal,
        val sales: BigDecimal = BigDecimal.ZERO,
        val change: BigDecimal = BigDecimal.ZERO,
        val payIn: BigDecimal = BigDecimal.ZERO,
        val payOut: BigDecimal = BigDecimal.ZERO,
        val adjusted: BigDecimal = BigDecimal.ZERO,
        val counted: BigDecimal? = null,
    ) {
        val expected: BigDecimal get() = opening.add(sales).subtract(change).add(payIn).subtract(payOut).add(adjusted)
        val difference: BigDecimal? get() = counted?.subtract(expected)
        /** Money is in it, should be in it, or went through it: it has to be counted at the close. */
        val mustCount: Boolean get() = listOf(opening, sales, change, payIn, payOut, adjusted).any { it.signum() != 0 }
    }

    /** Local X-report: computed from Room, no server needed. */
    data class LocalXReport(
        val salesCount: Int,
        val salesTotal: Double,
        val openingFloat: Double,
        /** Cash the drawer should hold: float + cash takings − cash refunds ± movements. */
        val expectedCash: Double,
        /**
         * What the shift put on each account payments go to (its wallets are counted at the close): takings, tips
         * included, less what refunds sent back, and the drawer's cash that was taken there or fetched from it.
         */
        val expectedByAccount: Map<String, Double> = emptyMap(),
        /** ADR-S106: the drawers of other currencies. */
        val others: List<CurrencyDrawer> = emptyList(),
    ) {
        fun drawer(currency: String): CurrencyDrawer? = others.firstOrNull { it.currency == currency }
    }

    suspend fun xReport(): LocalXReport? {
        val session = dao.open() ?: return null
        val sales = saleDao.forSession(session.id)
        val takings = tenderTotals(sales)
        val refunds = refundDao.forSession(session.id)
        val movements = dao.movements(session.id)
        val own = movements.filter { it.currencyCode == null }
        fun intoDrawer(m: LocalCashMovementEntity) = if (m.movementType == "pay_out") -m.amount else m.amount
        val byAccount = takings.byAccount.toMutableMap()
        for (t in refunds.flatMap { TillPayment.tendersOf(it.tendersJson) }) {
            if (t.method != "cash" && t.currency == null && t.accountId != null) byAccount.merge(t.accountId, -t.amount.toDouble(), Double::plus)
        }
        val tenderAccounts = refs.paymentMethods().mapNotNull { it.accountId }.toSet()
        for (m in own) if (m.counterpartAccountId in tenderAccounts) byAccount.merge(m.counterpartAccountId!!, -intoDrawer(m), Double::plus)
        return LocalXReport(
            salesCount = sales.size,
            salesTotal = sales.sumOf { it.total },
            openingFloat = session.openingFloat,
            expectedCash = session.openingFloat + takings.cash - cashRefunds(refunds) + own.sumOf(::intoDrawer),
            expectedByAccount = byAccount,
            others = currencyDrawers(session, sales, movements, config.currencyCode),
        )
    }

    /** Full Z-report for a specific session (open or closed), straight from Room. */
    data class LocalZReport(
        val session: LocalCashSessionEntity,
        val salesCount: Int,
        val salesTotal: Double,
        val refunds: Double,
        val payIn: Double,
        val payOut: Double,
        val expectedCash: Double,
        val counted: Double?,
        val variance: Double?,
        /** ADR-S106: the drawers of other currencies. */
        val others: List<CurrencyDrawer> = emptyList(),
    )

    suspend fun zReport(sessionId: String): LocalZReport? {
        val s = dao.byId(sessionId) ?: return null
        val sales = saleDao.forSession(s.id)
        val takings = tenderTotals(sales)
        val refunds = refundDao.sessionRefundTotal(s.id)
        val movements = dao.movements(s.id)
        val own = movements.filter { it.currencyCode == null }
        val payIn = own.filter { it.movementType == "pay_in" }.sumOf { it.amount }
        val payOut = own.filter { it.movementType == "pay_out" }.sumOf { it.amount }
        val adjust = own.filter { it.movementType == "adjustment" }.sumOf { it.amount }
        val expected = s.openingFloat + takings.cash - cashRefunds(refundDao.forSession(s.id)) + payIn - payOut + adjust
        return LocalZReport(
            session = s,
            salesCount = sales.size,
            salesTotal = sales.sumOf { it.total },
            refunds = refunds,
            payIn = payIn,
            payOut = payOut,
            expectedCash = expected,
            counted = s.closingCounted,
            variance = s.closingCounted?.let { it - expected },
            others = currencyDrawers(s, sales, movements, config.currencyCode),
        )
    }

    private data class Takings(val cash: Double, val byAccount: Map<String, Double>)

    /** Split session takings into drawer cash and per-account electronic money. */
    private fun tenderTotals(sales: List<LocalSaleEntity>): Takings {
        var cash = 0.0
        val byAccount = mutableMapOf<String, Double>()
        for (sale in sales) {
            cash += TillPayment.cashMoves(sale.tendersJson, sale.changeJson, config.currencyCode)[config.currencyCode]?.toDouble() ?: 0.0
            // money that went to an account held in another currency is not counted in the company's
            for (t in TillPayment.tendersOf(sale.tendersJson)) {
                if (t.method != "cash" && t.currency == null) t.accountId?.let { acc -> byAccount[acc] = (byAccount[acc] ?: 0.0) + t.amount.toDouble() }
            }
        }
        return Takings(cash, byAccount)
    }

    /** The cash refunds took out of the drawer, always in the company's currency. */
    private suspend fun cashRefunds(refunds: List<LocalRefundEntity>): Double =
        refunds.sumOf { r -> cashRefund(r, saleDao.byId(r.saleLocalId)) }

    // ---------------------------------------------------------------- helpers

    private suspend fun enqueue(opId: String, type: String, actorUserId: String, at: Instant, payload: JsonObject) {
        opQueue.enqueueNext { seq ->
            OpQueueEntity(
                opId = opId,
                deviceSeq = seq,
                type = type,
                actorUserId = actorUserId,
                occurredAt = at.toEpochMilli(),
                payloadJson = payload.toString(),
                status = "queued",
                attempts = 0,
                lastError = null,
            )
        }
    }

    private fun fmt(v: Double) = "%,.0f".format(v)

    companion object {
        /** `{"USD":"299"}`: amounts by currency, as a shift keeps them. */
        internal fun amounts(byCurrency: Map<String, BigDecimal>): String =
            buildJsonObject { byCurrency.forEach { (c, a) -> put(c, TillCurrencyEngine.input(a)) } }.toString()

        internal fun amountsOf(valueJson: String?): Map<String, BigDecimal> = valueJson?.let {
            runCatching {
                (Json.parseToJsonElement(it) as JsonObject).mapNotNull { (c, v) ->
                    (v as? JsonPrimitive)?.contentOrNull?.toBigDecimalOrNull()?.let { a -> c to a }
                }.toMap()
            }.getOrNull()
        } ?: emptyMap()

        /** A shift's drawers of other currencies: those it opened with, and any that money went through since. */
        internal fun currencyDrawers(
            session: LocalCashSessionEntity,
            sales: List<LocalSaleEntity>,
            movements: List<LocalCashMovementEntity>,
            base: String,
        ): List<CurrencyDrawer> {
            val opening = amountsOf(session.openingCurrenciesJson)
            val counted = amountsOf(session.closingCurrenciesJson)
            val sold = mutableMapOf<String, BigDecimal>()
            val change = mutableMapOf<String, BigDecimal>()
            for (sale in sales) {
                for (t in TillPayment.tendersOf(sale.tendersJson)) {
                    if (t.method == "cash" && t.currency != null) sold.merge(t.currency, t.tenderAmount ?: BigDecimal.ZERO, BigDecimal::add)
                }
                for (c in TillPayment.changeOf(sale.changeJson)) if (c.currency != base) change.merge(c.currency, c.amount, BigDecimal::add)
            }
            fun moved(currency: String, type: String): BigDecimal =
                movements.filter { it.currencyCode == currency && it.movementType == type }
                    .fold(BigDecimal.ZERO) { a, m -> a.add(BigDecimal.valueOf(m.amount)) }
            return (opening.keys + sold.keys + change.keys + movements.mapNotNull { it.currencyCode } + counted.keys).distinct().map { c ->
                CurrencyDrawer(
                    currency = c,
                    opening = opening[c] ?: BigDecimal.ZERO,
                    sales = sold[c] ?: BigDecimal.ZERO,
                    change = change[c] ?: BigDecimal.ZERO,
                    payIn = moved(c, "pay_in"),
                    payOut = moved(c, "pay_out"),
                    adjusted = moved(c, "adjustment"),
                    counted = counted[c],
                )
            }
        }

        /** The cash a refund took out of the drawer; one from before the till rounded: its share of the sale's cash. */
        internal fun cashRefund(refund: LocalRefundEntity, sale: LocalSaleEntity?): Double {
            refund.cashAmount?.let { return it }
            if (sale == null || sale.total <= 0) return 0.0
            val cash = TillPayment.tendersOf(sale.tendersJson).filter { it.method == "cash" }.sumOf { it.amount.toDouble() }
            return refund.amount * (cash / sale.total).coerceIn(0.0, 1.0)
        }

        /**
         * Whether a manager must approve the close for its differences: all of them together count (an over in one
         * currency does not hide a short in another), each at its value in the company's money. The books value another
         * currency at what it was taken in at, which this till does not know: it adds a quarter to the rate of today, so
         * that the server does not refuse a close hours later for a manager nobody asked for here.
         */
        internal fun needsManager(variance: Double, others: List<Pair<String, BigDecimal>>, till: TillCurrencyEngine.Till?): Boolean {
            var value = BigDecimal.valueOf(abs(variance))
            for ((code, difference) in others) {
                if (difference.signum() == 0) continue
                val c = till?.currency(code)
                val rate = listOfNotNull(c?.buy?.rate, c?.sell?.rate).maxOrNull() ?: return true
                value = value.add(difference.abs().multiply(rate).multiply(BigDecimal("1.25")))
            }
            return value >= BigDecimal.valueOf(LARGE_VARIANCE)
        }

        /** Longest note a drawer opening keeps (server: CashDrawerOpening.note). */
        const val NO_SALE_NOTE_MAX = 500

        /**
         * The `cash_drawer.open` payload of a no-sale. [sessionId] is the local
         * shift id, resolved to the server's id on push like a movement's.
         */
        fun noSalePayload(sessionId: String, note: String?): JsonObject {
            val trimmed = note?.trim()?.takeIf { it.isNotEmpty() }
            require(trimmed == null || trimmed.length <= NO_SALE_NOTE_MAX) { "The note must be 500 characters or fewer" }
            return buildJsonObject {
                put("sessionId", sessionId)
                put("reason", "no_sale")
                trimmed?.let { put("note", it) }
            }
        }

        /** Server limit: PosCartLineRemoval.cartRef / description. */
        const val CART_REF_MAX = 100
        const val DESCRIPTION_MAX = 200

        /**
         * The `sale.line_removed` payload. [sessionId] is the local shift id, resolved
         * to the server's id on push like a no-sale's. Lines whose quantity did not go
         * down are dropped (the server refuses them).
         */
        fun cartRemovalPayload(
            sessionId: String,
            cartRef: String,
            lines: List<RemovedLine>,
            billPrinted: Boolean = false,
        ): JsonObject = buildJsonObject {
            put("sessionId", sessionId)
            put("cartRef", cartRef.take(CART_REF_MAX))
            put("billPrinted", billPrinted)
            put("lines", buildJsonArray {
                lines.filter { it.newQuantity >= 0 && it.newQuantity < it.previousQuantity }.forEach { l ->
                    add(buildJsonObject {
                        l.menuItemId?.let { put("menuItemId", it) }
                        l.productId?.let { put("productId", it) }
                        put("description", l.description.take(DESCRIPTION_MAX))
                        put("action", l.action)
                        put("previousQuantity", l.previousQuantity)
                        put("newQuantity", l.newQuantity)
                        l.unitPrice?.let { put("unitPrice", it) }
                    })
                }
            })
        }

        /** Server default CASH_VARIANCE_APPROVAL_THRESHOLD: at/over this a manager must approve. */
        const val LARGE_VARIANCE = 20_000.0
    }
}

/**
 * One cart line taken off or reduced before it reached the kitchen (AI-0).
 * [action] is `removed`, `reduced` (quantity still above 0) or `cleared` (the whole cart).
 */
data class RemovedLine(
    val description: String,
    val action: String,
    val previousQuantity: Double,
    val newQuantity: Double,
    val unitPrice: Double?,
    val menuItemId: String? = null,
    val productId: String? = null,
)
