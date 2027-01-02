package com.poscafe.pos.data.repo

import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.ServerUrlPolicy
import com.poscafe.pos.data.local.PosDatabase
import com.poscafe.pos.data.local.entity.*
import com.poscafe.pos.data.remote.PushOp
import com.poscafe.pos.data.remote.PushRequest
import com.poscafe.pos.data.remote.SyncApi
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import retrofit2.HttpException
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The device end of the sync protocol.
 *
 * PULL: incremental catalog download (per-scope updatedAt cursors, opaque to
 * us). Rows with deletedAt are tombstones → local delete. MenuItem arrives as
 * a full aggregate: children are wiped + re-inserted per item.
 *
 * PUSH: the op queue drains in device order. Results (ADR-S083 S1, protocol 2):
 *   applied/replayed → mark pushed, store invoice mapping + final numbers
 *   failed, retryable → stays queued under the SAME opId, re-sent after a backoff
 *                      (parked for a person after [MAX_AUTO_RETRIES])
 *   failed, definitive → marked failed (the server dead-lettered it); never re-sent.
 *                      A person discards it or resubmits a correction: a NEW op with
 *                      a new opId and sequence and `supersedesOpId` — an opId is never re-minted.
 */
@Singleton
class SyncRepository @Inject constructor(
    private val api: SyncApi,
    private val db: PosDatabase,
    private val config: DeviceConfig,
    /** ADR-S083 C5 paged first sync; null = always the plain full pull (tests, older wiring). */
    private val snapshots: com.poscafe.pos.data.remote.SyncSnapshotApi? = null,
) {
    /**
     * Serialises every push/pull. The periodic and one-shot workers have
     * different unique names, and screens (setup, messaging) call in directly,
     * so without this two runs could push the same batch and race on the
     * local status updates.
     */
    private val lock = Mutex()

    /**
     * Runs [block] under [lock]. A 401 from the device-token routes on a
     * device that has synced before means the token was revoked in the back
     * office: see [onRevoked].
     */
    private suspend fun <T> guarded(block: suspend () -> T): T = lock.withLock {
        try {
            block()
        } catch (e: HttpException) {
            if (e.code() == 400) {
                // A 400 rejects the whole batch (request validation), so nothing drains until it is fixed. Keep the
                // server's message (field names and rule text, no op payload values) so the cause is diagnosable.
                val body = runCatching { e.response()?.errorBody()?.string() }.getOrNull().orEmpty()
                android.util.Log.w("SyncRepository", "server refused the request (400): ${body.take(600)}")
            }
            if (e.code() == 426) {
                // ADR-S083 S8: this app's protocol is too old for the server's pull. The push before it still ran.
                config.setSyncProblem(PROBLEM_UPGRADE)
                throw UpgradeRequiredException()
            }
            if (e.code() == 401 && config.isEnrolled && db.syncStateDao().get()?.lastPullAt != null) {
                val message = runCatching { e.response()?.errorBody()?.string() }.getOrNull().orEmpty()
                if (message.contains("expired", ignoreCase = true)) {
                    // ADR-S083 C4: an expired token is not a revocation. Nothing is wiped; queued work still
                    // pushes (the server holds it for a supervisor) and the till is re-enrolled to pull again.
                    config.setSyncProblem(PROBLEM_TOKEN_EXPIRED)
                    throw DeviceTokenExpiredException()
                }
                // Android review A2 (H8): wipe staff and enrollment only when the server says the device was revoked.
                // Any other 401 (a lost token rotation, a restored server) leaves the till selling; sync reports it.
                if (message.contains("DEVICE_REVOKED")) {
                    onRevoked()
                    throw DeviceRevokedException()
                }
                config.setSyncProblem(PROBLEM_TOKEN_REJECTED)
                throw e
            }
            throw e
        }
    }

    /**
     * Revocation wipe. Staff rows (PIN hashes) always go, so nobody can sign
     * in again; enrollment is forgotten so the app falls back to setup. The
     * rest of the database is cleared only when nothing is left to sync —
     * unsynced sales stay encrypted on the device and drain once a manager
     * re-enrolls it, because money is never silently dropped.
     */
    private suspend fun onRevoked() {
        db.staffDao().deleteAll()
        val unsynced = db.opQueueDao().queuedNow() + db.opQueueDao().failedNow()
        if (unsynced == 0) withContext(Dispatchers.IO) { db.clearAllTables() }
        config.clearEnrollment()
        config.markRevoked(true)
    }

    /**
     * One-time repair for devices upgraded from builds that stored menu
     * basePrice ÷100 (see [CartEngine.rescaleLegacyMenuItemPayload]):
     *  1. queued menuItem.upsert ops from the old build carry a ×100 price —
     *     rescale them before they are pushed (runs once, own flag);
     *  2. every pulled menu item in Room is ÷100 — [pull] ignores the cursor
     *     until one full snapshot has re-applied the catalog at true prices.
     * Sales already queued keep the price they were rung up at: that is what
     * the customer paid, so they are never rewritten.
     */
    private suspend fun ensureCatalogUnits() {
        if (config.legacyMenuQueueRescaled) return
        val dao = db.opQueueDao()
        for (op in dao.unpushedOfTypeBefore("menuItem.upsert", config.appUpdatedAt)) {
            dao.updatePayload(op.opId, CartEngine.rescaleLegacyMenuItemPayload(op.payloadJson))
        }
        config.legacyMenuQueueRescaled = true
    }

    suspend fun pull() = guarded { pullLocked() }

    /**
     * Point the device at a new server address (new router IP, moved to
     * HTTPS, ...). The address is saved only if that server accepts this
     * device's token; a 401 here is reported, not treated as revocation, so
     * a typo can never wipe the till.
     * @return null on success, otherwise why the address was not saved.
     */
    suspend fun changeServer(url: String): String? {
        val normalized = url.trim().removeSuffix("/") + "/"
        return if (normalized == config.otherServerUrl) switchAddress() else lock.withLock { changeServerLocked(normalized) }
    }

    private suspend fun changeServerLocked(normalized: String): String? {
        ServerUrlPolicy.problem(normalized)?.let { return it }
        val previous = config.serverUrl
        config.serverUrl = normalized
        return try {
            val answer = api.pull(cursor = null, scopes = "settings")
            // The server replaced the token with this answer: the old one is only good for another day.
            answer.deviceToken?.let { config.storeRotatedToken(it, answer.deviceTokenExpiresAt) }
            null
        } catch (e: Exception) {
            config.serverUrl = previous
            if (e is HttpException && e.code() == 401) {
                "That server does not recognise this device. Re-enroll it with a new device id and token."
            } else {
                "Could not reach the server: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    /**
     * Keep the second address of this phone (null: none). The two are the shop's own server and the one outside it; only
     * one is used at a time ([switchAddress]).
     */
    suspend fun saveOtherServer(url: String?): String? = lock.withLock {
        val normalized = url?.trim()?.takeIf { it.isNotEmpty() }?.let { it.removeSuffix("/") + "/" }
        if (normalized != null) {
            ServerUrlPolicy.problem(normalized)?.let { return@withLock it }
            if (normalized == config.serverUrl) return@withLock "That is the address in use already."
        }
        config.otherServerUrl = normalized
        null
    }

    /**
     * Use the other address from now on. It is the same device with the same token at both, and every operation keeps its
     * id, so nothing can be booked twice. But the two servers hear of work at different times: a refund sent to the one
     * before its sale has arrived there from the other would be refused. So this is done by a person, and only when
     * nothing of this phone is on its way: no operation waits here, and the shop server holds none of it.
     *
     * The cursor of the last sync belongs to the server that gave it, so the next sync is a full one.
     * @return null on success, otherwise why this phone stays where it is.
     */
    suspend fun switchAddress(): String? = lock.withLock {
        val next = config.otherServerUrl ?: return@withLock "This phone has only one server address."
        val previous = config.serverUrl
        addressBusy()?.let { return@withLock it }
        changeServerLocked(next)?.let { return@withLock it }
        // Something was sold while the other server was asked: it goes where everything before it went.
        addressBusy()?.let { config.serverUrl = previous; return@withLock it }
        config.otherServerUrl = previous
        db.syncStateDao().get()?.let { db.syncStateDao().put(it.copy(cursor = null)) }
        null
    }

    private suspend fun addressBusy(): String? {
        val dao = db.opQueueDao()
        val waiting = dao.queuedNow() + dao.failedNow()
        return when {
            waiting > 0 -> "$waiting change${if (waiting == 1) "" else "s"} on this phone must reach the server first. " +
                "Sync, and clear what was rejected, then change the address."
            dao.heldByRelay() > 0 -> "The shop's server has not passed on everything from this phone yet. Sync again in a while, then change the address."
            else -> null
        }
    }

    /**
     * Manager-initiated re-enrolment: forget the token but keep every local
     * row, so unsynced sales push once the new enrolment's first sync runs.
     */
    suspend fun startReenroll() = lock.withLock {
        config.clearEnrollment()
        config.requestSetup()
    }

    /**
     * Re-sends ops the server said may run again ([opId] null = all) under the SAME opId (ADR-S083 S1). A definitive
     * rejection is never re-sent: see [resubmitRejected].
     */
    suspend fun retryRejected(opId: String? = null) = lock.withLock {
        val dao = db.opQueueDao()
        for (op in dao.failedNowList()) {
            if (opId != null && op.opId != opId) continue
            if (op.retryable) dao.retryRetryable(op.opId)
        }
    }

    /**
     * A manager resubmits a definitively rejected op after fixing its cause (a permission granted, a shift opened,
     * stock received, …). ADR-S083 S1: this is a correction — a NEW op with its own opId and the next device
     * sequence, the same payload, and `supersedesOpId` naming the rejected one, which the server then closes as
     * resolved. The rejected op stays here as 'superseded'. The local sale/refund/expense row keeps its id
     * ([OpQueueEntity.rowId]), so the correction's result lands on it.
     * @return the new op's id, or null when [opId] is not (or no longer) a definitive rejection.
     */
    suspend fun resubmitRejected(opId: String, approverName: String): String? = lock.withLock {
        val dao = db.opQueueDao()
        val op = dao.byId(opId)?.takeIf { it.status == "failed" && !it.retryable } ?: return@withLock null
        val newId = UUID.randomUUID().toString()
        db.withTransaction {
            if (dao.supersede(opId, "Corrected by $approverName as $newId — ${op.lastError ?: "rejected"}") == 0) {
                return@withTransaction
            }
            dao.enqueueNext { seq ->
                OpQueueEntity(
                    opId = newId,
                    deviceSeq = seq,
                    type = op.type,
                    actorUserId = op.actorUserId,
                    occurredAt = op.occurredAt,
                    payloadJson = op.payloadJson,
                    status = "queued",
                    attempts = 0,
                    lastError = null,
                    supersedesOpId = op.wireOpId ?: op.opId,
                    rowId = op.rowId ?: op.opId,
                )
            }
        }
        val rowKey = op.rowId ?: op.opId
        db.saleDao().markSync(rowKey, "queued", null, null, null)
        db.refundDao().markSync(rowKey, "queued", null, null)
        db.expenseDao().markSync(rowKey, "queued", null)
        newId
    }

    /**
     * A manager gives up on a rejected op (e.g. its idempotency key is burned
     * server-side, so no retry can ever succeed). The server keeps its own
     * dead-letter row; locally the op and its sale/refund/expense/drawer row
     * (and the tip that came or went back with it) become 'discarded', drop out
     * of shift totals and stop blocking shift close.
     * Returns false when the op was not (or no longer) rejected.
     */
    suspend fun discardRejected(opId: String, approverName: String): Boolean = lock.withLock {
        val dao = db.opQueueDao()
        val op = dao.unpushed().firstOrNull { it.opId == opId && it.status == "failed" } ?: return@withLock false
        val note = "Discarded by $approverName — ${op.lastError ?: "rejected"}"
        if (dao.discard(opId, note) == 0) return@withLock false
        val row = op.rowId ?: opId
        val tip = db.saleDao().byId(row)?.let { SaleRepository.tipReason(it.provisionalNumber) }
        db.saleDao().markSync(row, "discarded", null, null, note)
        db.refundDao().markSync(row, "discarded", null, note)
        db.cashSessionDao().discardMovements(row, tip)
        db.messageDao().markState(row, "failed", note)
        db.expenseDao().markSync(row, "discarded", note)
        db.purchaseDao().markSync(row, "discarded")
        // Phase I6: the device mirror of a stock op / restock / kitchen void the server never took.
        db.inventoryDao().deleteForOp(row)
        true
    }

    /**
     * Called by setup before the first pull of a new enrolment. The cursor
     * belongs to whatever server the device talked to before; sent to a new
     * server it would ask only for changes since an unrelated point in time
     * and leave the catalog half-loaded. Dropping it makes the first pull a
     * full snapshot, which also prunes the previous server's catalog and staff.
     */
    suspend fun resetForEnrollment() = lock.withLock {
        val state = db.syncStateDao().get() ?: return@withLock
        db.syncStateDao().put(state.copy(cursor = null))
    }

    /** Paged first-sync progress (null when no snapshot is running), for the setup and sync screens. */
    val pullProgress: StateFlow<PullProgress?> get() = _pullProgress
    private val _pullProgress = MutableStateFlow<PullProgress?>(null)

    /** [pagesDone] of [pageCount] snapshot pages downloaded; [rows] applied so far; [scope] being downloaded. */
    data class PullProgress(val pagesDone: Int, val pageCount: Int, val rows: Long, val scope: String?) {
        val fraction: Float get() = if (pageCount <= 0) 0f else (pagesDone.toFloat() / pageCount).coerceIn(0f, 1f)
    }

    /**
     * The pull with the scopes this app applies ([PULL_SCOPES]: the server's default set plus those sent only when named).
     * A server that does not know a scope answers 400; then the set of before the price lists is pulled, then the default.
     */
    private suspend fun pullScoped(cursor: String?): com.poscafe.pos.data.remote.PullResponse {
        for (scopes in listOf(PULL_SCOPES, PULL_SCOPES - PRICE_SCOPES)) {
            try {
                return api.pull(cursor = cursor, scopes = scopes.joinToString(","))
            } catch (e: HttpException) {
                if (e.code() != 400) throw e
            }
        }
        return api.pull(cursor = cursor)
    }

    /**
     * ADR-S083 C5 paged first sync. Opens a snapshot, downloads every scope page by page (each page's raw `rows`
     * must hash to its `pageChecksum`, else it is fetched again, up to [PAGE_VERIFY_ATTEMPTS] times), applies each
     * verified page, completes the snapshot with per-scope row counts and checksums, prunes what the server no longer
     * has, and returns the delta cursor (watermarks = `snapshotAt`). Null when the server has no snapshot routes (or
     * none is wired), so the caller does the plain full pull.
     *
     * Pages are applied as they arrive (server rows, upserts); full-set scopes are applied once, after their last
     * page. Nothing is pruned and no cursor is stored until the server acknowledged the whole snapshot, so a sync that
     * dies half-way leaves a cursor-less device that starts a new snapshot next time (an expired or refused snapshot
     * is restarted once at once).
     */
    private suspend fun snapshotPull(): String? {
        val sapi = snapshots ?: return null
        return try {
            try {
                snapshotAttempt(sapi)
            } catch (e: HttpException) {
                // 410 expired, 409 verification refused / already completed: start over once.
                if (e.code() == 410 || e.code() == 409) snapshotAttempt(sapi) else throw e
            }
        } catch (e: HttpException) {
            if (e.code() == 404 || e.code() == 405) null else throw e
        } finally {
            _pullProgress.value = null
        }
    }

    private suspend fun snapshotAttempt(sapi: com.poscafe.pos.data.remote.SyncSnapshotApi): String {
        val open = sapi.open(com.poscafe.pos.data.remote.SnapshotOpenRequest(PULL_SCOPES.joinToString(",")))
        val json = Json { ignoreUnknownKeys = true }
        var pagesDone = 0
        var rowsDone = 0L
        val pageCount = open.pageCount.coerceAtLeast(open.scopes.size)
        _pullProgress.value = PullProgress(0, pageCount, 0, open.scopes.firstOrNull())
        val claims = linkedMapOf<String, com.poscafe.pos.data.remote.SnapshotScopeClaim>()
        val kept = mutableMapOf<String, MutableSet<String>>()
        val ordered = APPLY_ORDER.filter { it in open.scopes } + open.scopes.filterNot { it in APPLY_ORDER }
        for (scope in ordered) {
            var after: String? = null
            val sums = mutableListOf<String>()
            var count = 0L
            val fullSet = mutableListOf<JsonObject>()
            while (true) {
                var page: com.poscafe.pos.data.remote.SnapshotPage? = null
                for (attempt in 1..PAGE_VERIFY_ATTEMPTS) {
                    val raw = sapi.page(open.snapshotId, scope, after).use { it.string() }
                    val parsed = json.decodeFromString(com.poscafe.pos.data.remote.SnapshotPage.serializer(), raw)
                    if (SnapshotChecksum.verifyPage(raw, parsed.pageChecksum)) { page = parsed; break }
                }
                val p = page ?: throw IllegalStateException(
                    "Snapshot page for $scope failed its checksum $PAGE_VERIFY_ATTEMPTS times — sync again",
                )
                sums += p.pageChecksum
                count += p.rows.size
                if (scope in FULL_SET_SCOPES) {
                    fullSet += p.rows
                } else if (p.rows.isNotEmpty()) {
                    db.withTransaction { applyScope(scope, p.rows) }
                }
                if (scope in SNAPSHOT_SCOPES) {
                    kept.getOrPut(scope) { mutableSetOf() } += p.rows.filterNot { it.deleted() }.mapNotNull { it.str("id") }
                }
                pagesDone++
                rowsDone += p.rows.size
                _pullProgress.value = PullProgress(pagesDone, maxOf(pageCount, pagesDone), rowsDone, scope)
                if (!p.hasMore || p.nextAfter == null) break
                after = p.nextAfter
            }
            if (scope in FULL_SET_SCOPES) db.withTransaction { applyScope(scope, fullSet) }
            claims[scope] = com.poscafe.pos.data.remote.SnapshotScopeClaim(count, SnapshotChecksum.scopeChecksum(sums))
        }
        val ack = sapi.complete(open.snapshotId, com.poscafe.pos.data.remote.SnapshotCompleteRequest(claims))
        pruneToSnapshot(kept)
        return ack.cursor
    }

    /** One pulled scope's rows → Room. Unknown scopes are ignored (a newer server may send more). */
    private suspend fun applyScope(scope: String, rows: List<JsonObject>) {
        when (scope) {
            "menuCategories" -> applyCategories(rows)
            "taxes" -> applyTaxes(rows)
            "modifierGroups" -> applyModifierGroups(rows)
            "menuItems" -> applyMenuItems(rows)
            "posTables" -> applyTables(rows)
            "cashRegisters" -> applyRegisters(rows)
            "staff" -> applyStaff(rows)
            "settings" -> applySettings(rows)
            "products" -> applyProducts(rows)
            "productCategories" -> applyProductCategories(rows)
            "productPackagings" -> applyProductPackagings(rows)
            "productVariants" -> applyProductVariants(rows)
            "uomConversions" -> applyUomConversions(rows)
            "priceLists" -> applyPriceLists(rows)
            "customerCredit" -> applyCustomerCredit(rows)
            "partners" -> applyPartners(rows)
            "reservations" -> applyReservations(rows)
            "conversations" -> applyConversations(rows)
            "messages" -> applyMessages(rows)
            // Cash & inventory reference data (full snapshots, except stock/suppliers).
            "paymentMethods" -> applyPaymentMethods(rows)
            "ledgerAccounts" -> applyLedgerAccounts(rows)
            "expenseCategories" -> applyExpenseCategories(rows)
            "stockLocations" -> applyStockLocations(rows)
            "stockLevels" -> applyStockLevels(rows)
            "suppliers" -> applySuppliers(rows)
        }
    }

    /** Ids a full pull returned per [SNAPSHOT_SCOPES] scope (tombstones excluded): everything else is stale. */
    private fun keptIds(data: Map<String, List<JsonObject>>): Map<String, Set<String>> =
        SNAPSHOT_SCOPES.keys.mapNotNull { scope ->
            data[scope]?.let { rows -> scope to rows.filterNot { it.deleted() }.mapNotNull { it.str("id") }.toSet() }
        }.toMap()

    private suspend fun pullLocked() {
        ensureCatalogUnits()
        val fullResync = config.catalogUnitsVersion < CATALOG_UNITS_VERSION
        var state = db.syncStateDao().get()
        var cursor = if (fullResync) null else state?.cursor
        if (cursor == null) {
            // Retail scale: the first (or forced full) sync downloads the catalog in verified pages instead of one
            // response holding every product. A server without snapshots (404) falls back to the plain full pull.
            snapshotPull()?.let { snapCursor ->
                cursor = snapCursor
                state = SyncStateEntity(cursor = snapCursor, lastPullAt = state?.lastPullAt, lastPushAt = state?.lastPushAt)
                db.syncStateDao().put(state!!)
                if (fullResync) config.catalogUnitsVersion = CATALOG_UNITS_VERSION
            }
        }
        val res = pullScoped(cursor)
        // ADR-S083 (protocol 2): the rotated token is stored before anything else, so a crash while applying rows
        // cannot leave the device holding only the replaced token (which the server honours for 24 h).
        res.deviceToken?.let { config.storeRotatedToken(it, res.deviceTokenExpiresAt) }
        res.serverId?.let { config.serverId = it }
        config.deviceBranchId = res.deviceBranchId
        // Counted for all devices of the shop: none left means none of this one's either.
        if (res.relay?.pendingHqPosting == 0L) db.opQueueDao().clearRelayStates()
        // W5: provisional receipt numbers use the server-issued prefix, never a typed or default one that collides.
        res.devicePrefix?.trim()?.takeIf { it.isNotEmpty() && it != config.prefix }?.let { config.prefix = it }
        res.offlinePolicy?.let {
            config.applyOfflinePolicy(it.offlineWindowHours, it.idleTimeoutMinutes, it.pinMaxAttempts, it.pinLockoutMinutes)
        }

        for (scope in APPLY_ORDER) res.data[scope]?.let { applyScope(scope, it) }
        // Without a cursor the server sent everything it has, so anything else is stale.
        if (cursor == null) pruneToSnapshot(keptIds(res.data))

        db.syncStateDao().put(
            SyncStateEntity(
                cursor = res.cursor,
                lastPullAt = Instant.now().toEpochMilli(),
                lastPushAt = state?.lastPushAt,
            ),
        )
        if (fullResync) config.catalogUnitsVersion = CATALOG_UNITS_VERSION
        config.setSyncProblem(null)
        config.lastPullAt = System.currentTimeMillis()
        // The scale the server rounds tax to, so the till prices a sale to the server's total.
        res.currency?.let { config.taxScale = it.decimalPlaces ?: -1 }
        CartEngine.taxScale = config.taxScale
        // ...and the currency amounts are shown in.
        res.currency?.let {
            config.currencyCode = it.code
            config.currencyDecimals = it.decimalPlaces ?: 2
            com.poscafe.pos.ui.components.Money.configure(config.currencyCode, config.currencyDecimals)
        }
        // The installation's licence, as the server sees it right now. A pull from an older server
        // carries none, in which case the last known answer stands rather than being reset.
        res.license?.let { licence ->
            config.applyLicense(
                mode = licence.mode,
                writable = licence.writable,
                message = licence.message,
                daysRemaining = licence.daysRemaining,
                graceUntil = licence.graceUntil,
            )
        }
    }

    /**
     * Drain the whole queue, one batch of [BATCH] ops at a time. A till that sold
     * offline all day can have hundreds of ops; a single [push] would leave
     * the rest waiting for the next periodic run. Stops as soon as a batch
     * makes no progress (server returned fewer results than sent).
     * @return ops rejected across all batches.
     */
    suspend fun pushAll(): Int = guarded {
        var rejected = 0
        var remaining = db.opQueueDao().queuedNow()
        while (remaining > 0) {
            rejected += pushLocked()
            val after = db.opQueueDao().queuedNow()
            if (after >= remaining) break
            remaining = after
        }
        if (remaining == 0) rejected += pushLocked(askAgain = true)
        rejected
    }

    /** Whether the server was still working on something this device sent when it last answered. */
    suspend fun serverBusy(): Boolean = db.opQueueDao().busyAtServer() > 0

    /** @return number of ops that remain queued or failed after this push. */
    suspend fun push(): Int = guarded { pushLocked() }

    private suspend fun pushLocked(askAgain: Boolean = false): Int {
        ensureCatalogUnits()
        val deviceId = config.deviceId ?: error("Device not enrolled")
        renumberAfterRestore()
        // With nothing else to send: what became of the price changes a shop server or inbox took ([askAgain]).
        val ops = resolveSyncedSessions(dueBatch(System.currentTimeMillis())).ifEmpty {
            if (askAgain) db.opQueueDao().heldPriceChanges(BATCH) else emptyList()
        }
        if (ops.isEmpty()) return 0
        // Recorded before sending: a batch that reaches the server but loses its answer still used these numbers.
        config.seqHighWater = maxOf(config.seqHighWater, ops.maxOf { it.deviceSeq })

        val request = PushRequest(
            deviceId = deviceId,
            ops = ops.map { op ->
                PushOp(
                    // An op an older build re-keyed keeps the key the server knows; nothing is re-keyed any more.
                    opId = op.wireOpId ?: op.opId,
                    deviceSeq = op.deviceSeq,
                    type = op.type,
                    actorUserId = op.actorUserId,
                    occurredAt = Instant.ofEpochMilli(op.occurredAt).toString(),
                    payload = Json.parseToJsonElement(op.payloadJson),
                    supersedesOpId = op.supersedesOpId,
                )
            },
        )
        // Batch id doubles as the HTTP-level idempotency key; per-op keys are
        // the opIds, enforced server-side.
        val response = api.push(batchId = UUID.randomUUID().toString(), body = request)

        // Results name ops by the key that went over the wire.
        val byWire = ops.associateBy { it.wireOpId ?: it.opId }
        val now = System.currentTimeMillis()
        var unresolved = 0
        for (result in response.results) {
            val op = byWire[result.opId] ?: continue
            val row = op.rowId ?: op.opId
            when (result.status) {
                "applied", "replayed" -> {
                    db.opQueueDao().mark(op.opId, "pushed", null)
                    db.opQueueDao().setRelayState(op.opId, result.relayState?.takeIf { it in HELD_STATES })
                    applyMapping(row, result.mapping, result.finalNumbers)
                }
                else -> {
                    unresolved += 1
                    db.opQueueDao().setRelayState(op.opId, null)
                    if (isRetryable(result)) {
                        // The server is still at this op or at one before it: no failed attempt, ask again soon.
                        val busy = result.code == "OPERATION_PENDING"
                        if (busy || op.attempts + 1 < MAX_AUTO_RETRIES) {
                            // ADR-S083 S1: the same opId goes again after a backoff; nothing is marked failed yet.
                            val wait = backoffMs(op.attempts).coerceAtMost(if (busy) BUSY_WAIT_MS else Long.MAX_VALUE)
                            db.opQueueDao().markRetry(op.opId, result.error, result.code, now + wait)
                            continue
                        }
                        db.opQueueDao().markParked(op.opId, result.error, result.code)
                    } else {
                        db.opQueueDao().markFailed(
                            op.opId, result.error,
                            result.httpStatus.takeIf { it in DEFINITIVE_REJECTIONS }, result.code,
                        )
                    }
                    // The row id belongs to exactly one of these tables; the other
                    // updates are harmless no-ops (WHERE id = row matches none).
                    db.saleDao().markSync(row, "failed", null, null, result.error)
                    db.refundDao().markSync(row, "failed", null, result.error)
                    // message.send opId == the message id; flip its bubble to failed.
                    db.messageDao().markState(row, "failed", result.error)
                    // Expense / purchase ops are keyed by their row id too.
                    db.expenseDao().markSync(row, "failed", result.error)
                    db.purchaseDao().markSync(row, "failed")
                }
            }
        }

        val state = db.syncStateDao().get()
        db.syncStateDao().put(
            SyncStateEntity(
                cursor = state?.cursor,
                lastPullAt = state?.lastPullAt,
                lastPushAt = Instant.now().toEpochMilli(),
            ),
        )
        return unresolved
    }

    /**
     * Queued ops in device order, up to [BATCH] — stopping at the first op still waiting out a retry backoff, so a
     * later op never overtakes an earlier one it may depend on (the web engine's rule).
     */
    private suspend fun dueBatch(now: Long): List<OpQueueEntity> =
        db.opQueueDao().queuedInOrder(BATCH).takeWhile { it.nextAttemptAt <= now }

    /**
     * A restored backup brings back an older op queue, whose next sequence numbers the server may already have seen
     * under other opIds (it refuses those: SEQ_REUSED). Once after a restore ([DeviceConfig.renumberPending]), ops
     * not yet answered by the server are renumbered above anything sent, in their order. Safe: a sequence is not
     * part of an op's payload hash, and an op the server already has is matched by its opId first.
     */
    private suspend fun renumberAfterRestore() {
        if (!config.renumberPending) return
        val dao = db.opQueueDao()
        val floor = maxOf(config.seqHighWater, dao.maxSentSeq())
        val unsent = dao.unsentQueued()
        if (unsent.any { it.deviceSeq <= floor }) {
            db.withTransaction {
                unsent.forEachIndexed { i, op -> dao.setSeq(op.opId, floor + 1 + i) }
            }
        }
        config.renumberPending = false
    }

    /**
     * After a full pull, delete catalog rows and staff the server no longer
     * has: rows from a server the device was enrolled with before (staff whose
     * PINs must stop working, menu items that would be sold but rejected), or
     * rows deleted while the device was away. Anything referenced by an
     * unpushed op was created on this device and is kept until it syncs.
     */
    private suspend fun pruneToSnapshot(keptIds: Map<String, Set<String>>) = withContext(Dispatchers.IO) {
        val pending = db.opQueueDao().unpushed()
            .mapNotNull { op -> runCatching { Json.parseToJsonElement(op.payloadJson) as? JsonObject }.getOrNull() }
            .flatMap { p -> listOfNotNull(p.str("id"), p.str("clientId"), p.str("menuItemId"), p.str("productId")) }
            .toSet()
        val w = db.openHelper.writableDatabase
        for ((scope, table) in SNAPSHOT_SCOPES) {
            val keep = (keptIds[scope] ?: continue) + pending
            val stale = buildList {
                w.query("SELECT id FROM `$table`").use { c -> while (c.moveToNext()) c.getString(0).takeIf { it !in keep }?.let(::add) }
            }
            stale.chunked(500).forEach { ids ->
                w.execSQL("DELETE FROM `$table` WHERE id IN (${ids.joinToString(",") { "?" }})", ids.toTypedArray())
            }
        }
    }

    /**
     * Sales and cash ops name their shift by its local id. The server maps a
     * local id to its own only within the batch that opened the shift, so an
     * op pushed in a later batch (the usual case: the shift syncs at open, the
     * sales after) must carry the server id or it is rejected with "The
     * original register session is not open". Rewrite those references once
     * the shift has synced, and save the rewrite so a re-push sends the same
     * payload (the server's per-op idempotency compares payload hashes).
     */
    private suspend fun resolveSyncedSessions(ops: List<OpQueueEntity>): List<OpQueueEntity> {
        val serverIds = db.cashSessionDao().withServerIds().associate { it.id to it.serverId!! }
        if (serverIds.isEmpty()) return ops
        return ops.map { op ->
            // Already sent once: the server keyed its record of that attempt to the exact payload,
            // so a changed body would be refused as an idempotency conflict. Leave it as sent.
            if (op.attempts > 0) return@map op
            val payload = runCatching { Json.parseToJsonElement(op.payloadJson) as? JsonObject }.getOrNull()
                ?: return@map op
            val rewritten = JsonObject(
                payload.mapValues { (key, value) ->
                    val ref = (value as? JsonPrimitive)?.contentOrNull
                    if (key in SESSION_REF_KEYS && ref != null && ref in serverIds) JsonPrimitive(serverIds[ref]) else value
                },
            )
            if (rewritten == payload) return@map op
            val json = rewritten.toString()
            db.opQueueDao().updatePayload(op.opId, json)
            op.copy(payloadJson = json)
        }
    }

    private suspend fun applyMapping(opId: String, mapping: Map<String, String>?, finalNumbers: Map<String, String>?) {
        val invoiceId = mapping?.get("invoiceId")
        val invoiceNumber = finalNumbers?.get("invoiceNumber")
        if (invoiceId != null || invoiceNumber != null) {
            // opId keys a sale (sale.checkout) OR a refund (sale.refund/void) —
            // whichever it isn't, the update is a no-op.
            db.saleDao().markSync(opId, "pushed", invoiceId, invoiceNumber, null)
            db.refundDao().markSync(opId, "pushed", invoiceId, null)
        }
        // cash_session.open ops key the map by the session's clientId (== opId).
        mapping?.get(opId)?.let { serverId ->
            db.cashSessionDao().markSync(opId, "pushed", serverId)
        }
        // customer.upsert applied — the local row now mirrors the server.
        mapping?.get("customerId")?.let { db.customerDao().markSynced(it) }
        // reservation.* applied — mark the booking synced (keyed by its id, not
        // the opId, since seat/cancel/no-show ops have their own uuid).
        mapping?.get("reservationId")?.let { db.reservationDao().markSync(it, "synced") }
        // message.send applied — flip the optimistic bubble to 'sent'. The
        // authoritative seq arrives on the next pull (applyMessages).
        mapping?.get("messageId")?.let { db.messageDao().markState(it, "sent", null) }
        // expense.create / a drawer pay-out for an expense, and a purchase's stock.in —
        // all keyed by the local row id (== opId). No-ops for every other op.
        db.expenseDao().markSync(opId, "pushed", null)
        db.purchaseDao().markSync(opId, "pushed")
    }

    // ---------------------- pull-apply per scope ----------------------

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.num(key: String): Double? = (this[key] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
    private fun JsonObject.int(key: String): Int? = num(key)?.toInt()
    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()
    private fun JsonObject.deleted(): Boolean = this["deletedAt"]?.let { it !is JsonNull } == true

    private suspend fun applyCategories(rows: List<JsonObject>) {
        val dao = db.menuDao()
        val pending = pendingIds("menuCategory.upsert", "menuCategory.delete")
        for (row in rows) {
            val id = row.str("id") ?: continue
            if (id in pending) continue
            if (row.deleted()) { dao.deleteCategory(id); continue }
            dao.upsertCategories(
                listOf(
                    MenuCategoryEntity(
                        id = id,
                        name = row.str("name") ?: "",
                        sortOrder = row.int("sortOrder") ?: 0,
                        isActive = row.bool("isActive") ?: true,
                    ),
                ),
            )
        }
    }

    private suspend fun applyTaxes(rows: List<JsonObject>) {
        val dao = db.menuDao()
        val pending = pendingIds("tax.upsert", "tax.delete")
        for (row in rows) {
            val id = row.str("id") ?: continue
            if (id in pending) continue
            if (row.deleted()) { dao.deleteTax(id); continue }
            dao.upsertTaxes(
                listOf(
                    TaxEntity(
                        id = id,
                        name = row.str("name") ?: "",
                        rate = row.num("rate") ?: 0.0,
                        isActive = row.bool("isActive") ?: true,
                        isInclusive = row.bool("isInclusive") ?: false,
                    ),
                ),
            )
        }
    }

    private suspend fun applyModifierGroups(rows: List<JsonObject>) {
        val dao = db.menuDao()
        val pending = pendingIds("modifierGroup.upsert", "modifierGroup.delete")
        for (row in rows) {
            val id = row.str("id") ?: continue
            if (id in pending) continue
            if (row.deleted()) { dao.deleteModifierGroup(id); continue }
            dao.upsertModifierGroups(
                listOf(
                    ModifierGroupEntity(
                        id = id,
                        name = row.str("name") ?: "",
                        groupType = row.str("groupType") ?: "ADD_ON",
                        minSelect = row.int("minSelect") ?: 0,
                        maxSelect = row.int("maxSelect") ?: 1,
                        sortOrder = row.int("sortOrder") ?: 0,
                        isActive = row.bool("isActive") ?: true,
                    ),
                ),
            )
            (row["modifiers"] as? JsonArray)?.let { mods ->
                dao.upsertModifiers(
                    mods.filterIsInstance<JsonObject>().mapNotNull { m ->
                        val mid = m.str("id") ?: return@mapNotNull null
                        ModifierEntity(
                            id = mid,
                            groupId = id,
                            name = m.str("name") ?: "",
                            kitchenPrintName = m.str("kitchenPrintName"),
                            priceDelta = m.num("priceDelta") ?: 0.0,
                            isDefault = m.bool("isDefault") ?: false,
                            sortOrder = m.int("sortOrder") ?: 0,
                            isActive = m.bool("isActive") ?: true,
                        )
                    },
                )
            }
        }
    }

    private suspend fun applyMenuItems(rows: List<JsonObject>) {
        val dao = db.menuDao()
        val pending = pendingIds("menuItem.upsert", "menuItem.delete")
        for (row in rows) {
            val id = row.str("id") ?: continue
            if (id in pending) continue
            // A soft-deleted item arrives as a tombstone on protocol 2: it and its children leave the till. (The menu
            // manager's own "delete" is isAvailable=false — still an upsert.)
            if (row.deleted()) {
                dao.clearVariants(id); dao.clearItemModifierJoins(id); dao.clearItemAccompanimentJoins(id)
                dao.deleteItem(id)
                continue
            }
            dao.upsertItems(
                listOf(
                    MenuItemEntity(
                        id = id,
                        code = row.str("code"),
                        name = row.str("name") ?: "",
                        description = row.str("description"),
                        categoryId = row.str("categoryId"),
                        basePriceMajor = row.num("basePrice"), // already MAJOR on the server
                        taxId = row.str("taxId"),
                        image = row.str("image"),
                        isAvailable = row.bool("isAvailable") ?: true,
                        displayOrder = row.int("displayOrder") ?: 0,
                    ),
                ),
            )
            // Children arrive as the full aggregate → replace wholesale.
            dao.clearVariants(id)
            (row["variants"] as? JsonArray)?.let { variants ->
                dao.upsertVariants(
                    variants.filterIsInstance<JsonObject>().mapNotNull { v ->
                        val vid = v.str("id") ?: return@mapNotNull null
                        MenuItemVariantEntity(
                            id = vid,
                            menuItemId = id,
                            name = v.str("name") ?: "",
                            price = v.num("price") ?: 0.0,
                            sortOrder = v.int("sortOrder") ?: 0,
                            isActive = v.bool("isActive") ?: true,
                        )
                    },
                )
            }
            dao.clearItemModifierJoins(id)
            (row["modifierGroups"] as? JsonArray)?.let { joins ->
                dao.upsertItemModifierJoins(
                    joins.filterIsInstance<JsonObject>().mapNotNull { j ->
                        val gid = j.str("modifierGroupId") ?: (j["modifierGroup"] as? JsonObject)?.str("id")
                            ?: return@mapNotNull null
                        MenuItemModifierGroupEntity(menuItemId = id, modifierGroupId = gid, sortOrder = j.int("sortOrder") ?: 0)
                    },
                )
                // Groups embedded in the aggregate keep the local group tables warm.
                applyModifierGroups(joins.filterIsInstance<JsonObject>().mapNotNull { it["modifierGroup"] as? JsonObject })
            }
            dao.clearItemAccompanimentJoins(id)
            (row["accompanimentGroups"] as? JsonArray)?.let { joins ->
                for (j in joins.filterIsInstance<JsonObject>()) {
                    val group = j["accompanimentGroup"] as? JsonObject ?: continue
                    val gid = group.str("id") ?: continue
                    dao.upsertItemAccompanimentJoins(
                        listOf(MenuItemAccompanimentGroupEntity(menuItemId = id, accompanimentGroupId = gid, sortOrder = j.int("sortOrder") ?: 0)),
                    )
                    dao.upsertAccompanimentGroups(
                        listOf(
                            AccompanimentGroupEntity(
                                id = gid,
                                name = group.str("name") ?: "",
                                isRequired = group.bool("isRequired") ?: true,
                                minSelect = group.int("minSelect") ?: 1,
                                maxSelect = group.int("maxSelect") ?: 1,
                                sortOrder = group.int("sortOrder") ?: 0,
                                isActive = group.bool("isActive") ?: true,
                            ),
                        ),
                    )
                    (group["options"] as? JsonArray)?.let { options ->
                        dao.upsertAccompanimentOptions(
                            options.filterIsInstance<JsonObject>().mapNotNull { o ->
                                val oid = o.str("id") ?: return@mapNotNull null
                                AccompanimentOptionEntity(
                                    id = oid,
                                    groupId = gid,
                                    name = o.str("name") ?: "",
                                    priceImpact = o.num("priceImpact") ?: 0.0,
                                    isDefault = o.bool("isDefault") ?: false,
                                    sortOrder = o.int("sortOrder") ?: 0,
                                    isActive = o.bool("isActive") ?: true,
                                )
                            },
                        )
                    }
                }
            }
        }
    }

    private suspend fun applyTables(rows: List<JsonObject>) {
        val pending = pendingIds("posTable.upsert", "posTable.delete")
        db.tableDao().upsertAll(
            rows.mapNotNull { row ->
                val id = row.str("id") ?: return@mapNotNull null
                if (id in pending) return@mapNotNull null
                PosTableEntity(
                    id = id,
                    number = row.str("number") ?: "",
                    name = row.str("name"),
                    status = row.str("status") ?: "available",
                    sortOrder = row.int("sortOrder") ?: 0,
                )
            },
        )
    }

    private suspend fun applyRegisters(rows: List<JsonObject>) {
        // Skip registers with an un-pushed local edit, and preserve the
        // device-local isActive/sortOrder (the server has no such columns).
        val pending = pendingIds("cashRegister.upsert", "cashRegister.delete")
        val existing = db.registerDao().all().associateBy { it.id }
        // Protocol 2 tombstones: a deleted register leaves the till.
        rows.filter { it.deleted() }.mapNotNull { it.str("id") }.filterNot { it in pending }
            .forEach { db.registerDao().delete(it) }
        db.registerDao().upsertAll(
            rows.mapNotNull { row ->
                val id = row.str("id") ?: return@mapNotNull null
                if (id in pending || row.deleted()) return@mapNotNull null
                val local = existing[id]
                CashRegisterEntity(
                    id = id,
                    code = row.str("code") ?: local?.code ?: "",
                    name = row.str("name") ?: local?.name,
                    isActive = local?.isActive ?: true,
                    sortOrder = local?.sortOrder ?: 0,
                    defaultAccountId = row.str("defaultAccountId") ?: local?.defaultAccountId,
                    locationId = row.str("locationId") ?: local?.locationId,
                )
            },
        )
    }

    private suspend fun applyStaff(rows: List<JsonObject>) {
        val dao = db.staffDao()
        for (row in rows) {
            val id = row.str("id") ?: continue
            if (row.deleted()) { dao.delete(id); config.clearPinFailures(id); continue }
            val pinHash = row.str("pinHash")
            // A new hash means the PIN was reset in the back office: that is
            // what unlocks a locked-out account. Merely syncing must not — the
            // till syncs on every launch and sale, so a restart would wipe the
            // backoff.
            if (dao.byId(id)?.pinHash != pinHash) config.clearPinFailures(id)
            val permissions = (row["roles"] as? JsonArray)
                ?.filterIsInstance<JsonObject>()
                ?.flatMap { r -> (r["permissions"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList() }
                ?.toSet()
                ?: emptySet()
            dao.upsertAll(
                listOf(
                    StaffEntity(
                        id = id,
                        firstName = row.str("firstName") ?: "",
                        lastName = row.str("lastName"),
                        email = row.str("email") ?: "",
                        pinHash = pinHash,
                        permissions = permissions.joinToString(","),
                        isActive = row.bool("isActive") ?: true,
                    ),
                ),
            )
        }
    }

    private suspend fun applySettings(rows: List<JsonObject>) {
        // Keys with a queued setting.set op are mid-flight device edits — the
        // pull must not flip them back before the push lands (server wins once
        // the op is applied and the next pull re-delivers the merged value).
        val pendingKeys = db.opQueueDao().queuedOfType("setting.set")
            .mapNotNull { op -> parsePayload(op.payloadJson)?.str("key") }
            .toSet()
        db.settingsDao().upsertAll(
            rows.mapNotNull { row ->
                val key = row.str("key") ?: return@mapNotNull null
                if (key in pendingKeys) return@mapNotNull null
                SettingEntity(key = key, valueJson = row["value"]?.toString() ?: "null")
            },
        )
    }

    /**
     * Server customers (Partner rows, isCustomer only). Rows with a queued
     * local edit are skipped so an offline change isn't clobbered by a pull
     * that raced its push. Tombstones delete locally.
     */
    private suspend fun applyPartners(rows: List<JsonObject>) {
        val dao = db.customerDao()
        val pendingIds = (db.opQueueDao().queuedOfType("customer.upsert") + db.opQueueDao().queuedOfType("customer.delete"))
            .mapNotNull { op -> parsePayload(op.payloadJson)?.let { it.str("id") ?: it.str("clientId") } }
            .toSet()
        for (row in rows) {
            val id = row.str("id") ?: continue
            if (id in pendingIds) continue
            if (row.deleted()) { dao.delete(id); continue }
            val customFields = row["customFields"] as? JsonObject
            dao.upsert(
                CustomerEntity(
                    id = id,
                    name = row.str("name") ?: "",
                    phone = row.str("phone"),
                    email = row.str("email"),
                    note = row.str("notes"),
                    loyaltyPoints = customFields?.int("loyaltyPoints") ?: 0,
                    createdAt = parseEpoch(row.str("createdAt")),
                    updatedAt = parseEpoch(row.str("updatedAt")),
                    syncStatus = "synced",
                ),
            )
        }
    }

    /**
     * Bookings for the floor. Terminal statuses (cancelled/no_show/completed)
     * are tombstones — dropped locally. Rows with a queued local op are skipped
     * so an offline booking/seat isn't clobbered by a pull that raced its push.
     */
    private suspend fun applyReservations(rows: List<JsonObject>) {
        val dao = db.reservationDao()
        val pendingIds = (
            db.opQueueDao().queuedOfType("reservation.create") +
                db.opQueueDao().queuedOfType("reservation.seat") +
                db.opQueueDao().queuedOfType("reservation.cancel") +
                db.opQueueDao().queuedOfType("reservation.noShow")
            ).mapNotNull { op -> parsePayload(op.payloadJson)?.let { it.str("reservationId") ?: it.str("id") } }
            .toSet()
        for (row in rows) {
            val id = row.str("id") ?: continue
            if (id in pendingIds) continue
            val status = row.str("status") ?: "pending"
            if (status == "cancelled" || status == "no_show" || status == "completed") {
                dao.delete(id); continue
            }
            val tableId = row.str("tableId") ?: continue
            dao.upsert(
                ReservationEntity(
                    id = id,
                    tableId = tableId,
                    customerName = row.str("customerName") ?: "",
                    phone = row.str("phone"),
                    partySize = row.int("partySize") ?: 2,
                    startAt = parseEpoch(row.str("startAt")),
                    endAt = parseEpoch(row.str("endAt")),
                    status = status,
                    notes = row.str("notes"),
                    seatedOrderId = row.str("seatedOrderId"),
                    syncStatus = "synced",
                    updatedAt = parseEpoch(row.str("updatedAt")),
                ),
            )
        }
    }

    private fun parsePayload(payloadJson: String): JsonObject? =
        runCatching { Json.parseToJsonElement(payloadJson) as? JsonObject }.getOrNull()

    /**
     * Ids of rows with a still-queued master-data op of the given types. A pull
     * that raced an un-pushed local edit must NOT overwrite these — the server
     * wins only once the op has applied and the next pull re-delivers it.
     */
    private suspend fun pendingIds(vararg types: String): Set<String> =
        types.flatMap { db.opQueueDao().queuedOfType(it) }
            .mapNotNull { op -> parsePayload(op.payloadJson)?.str("id") }
            .toSet()

    private suspend fun applyProducts(rows: List<JsonObject>) {
        val dao = db.productDao()
        val pending = pendingIds("product.upsert", "product.delete")
        for (row in rows) {
            val id = row.str("id") ?: continue
            if (id in pending) continue
            if (row.deleted()) { dao.delete(id); continue }
            val category = row["category"] as? JsonObject
            val uom = row["uom"] as? JsonObject
            val tax = row["tax"] as? JsonObject
            dao.upsertAll(
                listOf(
                    ProductEntity(
                        id = id,
                        code = row.str("code"),
                        sku = row.str("sku"),
                        barcode = row.str("barcode"),
                        name = row.str("name") ?: "",
                        description = row.str("description"),
                        image = row.str("image"),
                        salesPrice = row.num("salesPrice") ?: 0.0,
                        costPrice = row.num("costPrice") ?: 0.0,
                        categoryId = row.str("categoryId"),
                        categoryName = category?.str("name"),
                        uomName = uom?.str("name"),
                        taxId = row.str("taxId"),
                        taxRate = tax?.num("rate") ?: 0.0,
                        // The server lets the tax row decide inclusivity; the product flag only without one.
                        taxInclusive = tax?.bool("isInclusive") ?: row.bool("taxInclusive") ?: false,
                        isActive = row.bool("isActive") ?: true,
                        isService = row.bool("isService") ?: false,
                        updatedAt = parseEpoch(row.str("updatedAt")),
                        salesUomId = row.str("salesUomId"),
                        hasVariants = row.bool("hasVariants") ?: false,
                        uomId = row.str("uomId") ?: uom?.str("id"),
                        askUnitAtTill = row.bool("askUnitAtTill") ?: false,
                        storedPrice = row.str("salesPrice"),
                    ),
                ),
            )
        }
    }

    private suspend fun applyProductPackagings(rows: List<JsonObject>) {
        val dao = db.productPackagingDao()
        for (row in rows) {
            val id = row.str("id") ?: continue
            // No deletedAt on this model — a deactivated pack is removed locally.
            if (row.bool("isActive") == false) { dao.delete(id); continue }
            val productId = row.str("productId") ?: continue
            dao.upsertAll(
                listOf(
                    ProductPackagingEntity(
                        id = id,
                        productId = productId,
                        name = row.str("name") ?: "",
                        quantity = row.num("quantity") ?: 1.0,
                        barcode = row.str("barcode"),
                        isActive = true,
                    ),
                ),
            )
        }
    }

    /**
     * `uomConversions` (a full set on every pull): each product's own units and their factor to its base unit. The
     * factor is kept as the server's decimal text (the JSON number as written), so pack conversions stay exact.
     */
    private suspend fun applyUomConversions(rows: List<JsonObject>) {
        db.productUomDao().replaceAll(
            rows.mapNotNull { row ->
                val id = row.str("id") ?: return@mapNotNull null
                ProductUomEntity(
                    id = id,
                    productId = row.str("productId") ?: return@mapNotNull null,
                    uomId = row.str("uomId") ?: return@mapNotNull null,
                    uomCode = row.str("uomCode"),
                    uomName = row.str("uomName"),
                    factor = row.str("factor")?.takeIf { it.toBigDecimalOrNull() != null } ?: return@mapNotNull null,
                    isSales = row.bool("isSales") ?: false,
                    isPurchase = row.bool("isPurchase") ?: false,
                    pack = row.bool("pack") ?: false,
                    salePrice = row.str("salePrice"),
                    variantPricesJson = (row["variantPrices"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.toString(),
                    storedSalePrice = row.str("storedSalePrice"),
                    storedVariantPricesJson = (row["storedVariantPrices"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.toString(),
                    storedKnown = "storedSalePrice" in row,
                )
            },
        )
    }

    /**
     * `priceLists` (a full set on every pull): a wholesale list can hold thousands of rules, so the rows are only written
     * again when they changed.
     */
    private suspend fun applyPriceLists(rows: List<JsonObject>) {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(rows.toString().toByteArray())
            .joinToString("") { "%02x".format(it) }
        if (db.settingsDao().byKey(PRICE_LISTS_DIGEST)?.valueJson == digest) return
        val lists = mutableListOf<PriceListEntity>()
        val rules = mutableListOf<PriceRuleEntity>()
        for (row in rows) {
            val id = row.str("id") ?: continue
            lists += PriceListEntity(
                id = id,
                position = lists.size,
                name = row.str("name") ?: row.str("code") ?: "",
                isDefault = row.bool("isDefault") ?: false,
                currencyCode = row.str("currencyCode"),
                branchId = row.str("branchId"),
                customerSiteId = row.str("customerSiteId"),
                basePricelistId = row.str("basePricelistId"),
                validFrom = row.str("validFrom"),
                validTo = row.str("validTo"),
                tillSelectable = row.bool("tillSelectable"),
            )
            for (i in (row["items"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()) {
                rules += PriceRuleEntity(
                    id = i.str("id") ?: continue,
                    priceListId = id,
                    position = rules.size,
                    scope = i.str("scope") ?: continue,
                    productId = i.str("productId"),
                    productCategoryId = i.str("productCategoryId"),
                    partnerId = i.str("partnerId"),
                    partnerCategoryId = i.str("partnerCategoryId"),
                    variantId = i.str("variantId"),
                    uomId = i.str("uomId"),
                    minQuantity = i.num("minQuantity") ?: 0.0,
                    branchId = i.str("branchId"),
                    validFrom = i.str("validFrom"),
                    validTo = i.str("validTo"),
                    compute = i.str("compute") ?: continue,
                    value = i.str("value"),
                    priority = i.num("priority") ?: 0.0,
                )
            }
        }
        db.priceListDao().replaceAll(lists, rules)
        db.settingsDao().upsert(SettingEntity(PRICE_LISTS_DIGEST, digest))
    }

    /** `customerCredit` (a full set on every pull): what each customer may still buy on account, and their price lists. */
    private suspend fun applyCustomerCredit(rows: List<JsonObject>) {
        db.customerCreditDao().replaceAll(
            rows.mapNotNull { row ->
                CustomerCreditEntity(
                    id = row.str("id") ?: return@mapNotNull null,
                    pricelistId = row.str("pricelistId"),
                    categoryPricelistId = row.str("categoryPricelistId"),
                    creditHold = row.bool("creditHold") ?: false,
                    creditLimit = row.str("limit"),
                    exposure = row.str("exposure"),
                    headroom = row.str("headroom"),
                )
            },
        )
    }

    private suspend fun applyProductCategories(rows: List<JsonObject>) {
        val dao = db.productCategoryDao()
        val pending = pendingIds("productCategory.upsert", "productCategory.delete")
        for (row in rows) {
            val id = row.str("id") ?: continue
            if (id in pending) continue
            if (row.deleted()) { dao.delete(id); continue }
            dao.upsertAll(
                listOf(
                    ProductCategoryEntity(
                        id = id,
                        name = row.str("name") ?: "",
                        parentId = row.str("parentId"),
                    ),
                ),
            )
        }
    }

    /** Device-visible channels only (server already filtered by syncToDevices). */
    private suspend fun applyConversations(rows: List<JsonObject>) {
        val dao = db.conversationDao()
        for (row in rows) {
            val id = row.str("id") ?: continue
            if (row.deleted()) { dao.delete(id); continue }
            val name = row.str("name") ?: row.str("kind") ?: "Channel"
            val updatedAt = parseEpoch(row.str("updatedAt"))
            dao.upsert(
                listOf(
                    ConversationEntity(
                        id = id,
                        title = name,
                        type = row.str("kind") ?: "channel",
                        // Preserve any newer local activity; a fresh row starts at updatedAt.
                        lastMessageAt = (dao.byId(id)?.lastMessageAt ?: 0L).coerceAtLeast(updatedAt),
                        lastMessagePreview = dao.byId(id)?.lastMessagePreview,
                        updatedAt = updatedAt,
                    ),
                ),
            )
        }
    }

    /**
     * Append-only messages, keyed by the seq cursor server-side. Guards:
     *  • skip ids with a still-queued local `message.send` (un-pushed optimistic
     *    bubble) so the pull can't clobber a mid-flight send;
     *  • preserve a locally-composed message's `outbound` direction on echo-back;
     *  • set the authoritative `seq` and flip to `sent`.
     * Retention (shared till): prune >30 days and keep ≤500 per conversation.
     */
    private suspend fun applyMessages(rows: List<JsonObject>) {
        val mDao = db.messageDao()
        val pending = pendingIdsByKey("message.send", "clientId", "id")
        val touched = mutableSetOf<String>()
        for (row in rows) {
            val id = row.str("id") ?: continue
            if (id in pending) continue
            val conversationId = row.str("conversationId") ?: continue
            val existing = mDao.byId(id)
            val senderUserId = row.str("senderUserId")
            val senderName = existing?.senderName
                ?: senderUserId?.let { db.staffDao().byId(it)?.let { s -> listOfNotNull(s.firstName, s.lastName).joinToString(" ").trim() } }
                ?: (row.str("senderType") ?: "Staff")
            val occurredAt = parseEpoch(row.str("occurredAt"))
            mDao.upsert(
                listOf(
                    MessageEntity(
                        id = id,
                        conversationId = conversationId,
                        senderUserId = senderUserId,
                        senderName = senderName.ifBlank { "Staff" },
                        // A message we composed here keeps its outbound identity on echo-back.
                        direction = existing?.direction ?: "inbound",
                        body = row.str("body") ?: "",
                        occurredAt = occurredAt,
                        seq = row.str("syncSequence")?.toLongOrNull() ?: existing?.seq,
                        deliveryState = "sent",
                        lastError = null,
                    ),
                ),
            )
            db.conversationDao().touch(conversationId, occurredAt, (row.str("body") ?: "").take(80))
            touched += conversationId
        }
        // Retention.
        mDao.pruneOlderThan(Instant.now().toEpochMilli() - 30L * 24 * 60 * 60 * 1000)
        for (cid in touched) mDao.trimConversation(cid, 500)
    }

    // ---------------------- cash & inventory reference data ----------------------

    private suspend fun applyPaymentMethods(rows: List<JsonObject>) {
        db.cashInventoryDao().replacePaymentMethods(
            rows.mapNotNull { row ->
                val id = row.str("id") ?: return@mapNotNull null
                if (row.bool("isActive") == false) return@mapNotNull null
                PaymentMethodEntity(
                    id = id,
                    code = row.str("code") ?: id,
                    label = row.str("label") ?: row.str("kind") ?: "Tender",
                    kind = row.str("kind") ?: "cash",
                    accountId = row.str("accountId"),
                    accountName = row.str("accountName"),
                    requiresReference = row.bool("requiresReference") ?: false,
                    trackInShift = row.bool("trackInShift") ?: false,
                    sortOrder = row.int("sortOrder") ?: 0,
                    accountCurrency = row.str("accountCurrency"),
                )
            },
        )
    }

    private suspend fun applyLedgerAccounts(rows: List<JsonObject>) {
        db.cashInventoryDao().replaceAccounts(
            rows.mapNotNull { row ->
                val id = row.str("id") ?: return@mapNotNull null
                LedgerAccountEntity(
                    id = id,
                    code = row.str("code") ?: "",
                    name = row.str("name") ?: "",
                    categoryKey = row.str("categoryKey"),
                    classification = row.str("classification"),
                    isCashEquivalent = row.bool("isCashEquivalent") ?: false,
                    balance = row.num("balance"),
                    roles = (row["roles"] as? JsonArray)
                        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                        ?.joinToString(",") ?: "",
                )
            },
        )
    }

    private suspend fun applyExpenseCategories(rows: List<JsonObject>) {
        db.cashInventoryDao().replaceExpenseCategories(
            rows.mapNotNull { row ->
                val id = row.str("id") ?: return@mapNotNull null
                ExpenseCategoryEntity(id = id, name = row.str("name") ?: "", accountId = row.str("accountId"))
            },
        )
    }

    private suspend fun applyStockLocations(rows: List<JsonObject>) {
        db.cashInventoryDao().replaceLocations(
            rows.mapNotNull { row ->
                val id = row.str("id") ?: return@mapNotNull null
                StockLocationEntity(id = id, code = row.str("code") ?: "", name = row.str("name") ?: "", type = row.str("type") ?: "warehouse")
            },
        )
    }

    /** Product variants (Phase I6): tombstones (deleted variant or product) and inactive rows leave the till. */
    private suspend fun applyProductVariants(rows: List<JsonObject>) {
        val dao = db.productVariantDao()
        for (row in rows) {
            val id = row.str("id") ?: continue
            if (row.deleted()) { dao.delete(id); continue }
            dao.upsertAll(
                listOf(
                    ProductVariantEntity(
                        id = id,
                        productId = row.str("productId") ?: continue,
                        name = row.str("name") ?: "",
                        sku = row.str("sku"),
                        barcode = row.str("barcode"),
                        price = row.num("price") ?: 0.0,
                        isActive = row.bool("isActive") ?: true,
                        ownPrice = row.str("ownPrice"),
                        ownPriceKnown = "ownPrice" in row,
                    ),
                ),
            )
        }
    }

    private suspend fun applyStockLevels(rows: List<JsonObject>) {
        db.cashInventoryDao().upsertStockLevels(
            rows.mapNotNull { row ->
                val id = row.str("id") ?: return@mapNotNull null
                StockLevelEntity(
                    id = id,
                    productId = row.str("productId") ?: return@mapNotNull null,
                    variantId = row.str("variantId"),
                    locationId = row.str("locationId") ?: return@mapNotNull null,
                    quantity = row.num("quantity") ?: 0.0,
                    updatedAt = parseEpoch(row.str("updatedAt")),
                )
            },
        )
    }

    /** Server suppliers merge into the device supplier list (device-made ones stay). */
    private suspend fun applySuppliers(rows: List<JsonObject>) {
        val dao = db.supplierDao()
        for (row in rows) {
            val id = row.str("id") ?: continue
            if (row.deleted()) { dao.delete(id); continue }
            dao.upsert(
                SupplierEntity(
                    id = id,
                    name = row.str("name") ?: "",
                    phone = row.str("phone"),
                    note = row.str("notes"),
                    createdAt = dao.byId(id)?.createdAt ?: parseEpoch(row.str("updatedAt")),
                ),
            )
        }
    }

    /** Like pendingIds but reads the id from any of the given payload keys in order. */
    private suspend fun pendingIdsByKey(type: String, vararg keys: String): Set<String> =
        db.opQueueDao().queuedOfType(type)
            .mapNotNull { op -> parsePayload(op.payloadJson)?.let { p -> keys.firstNotNullOfOrNull { p.str(it) } } }
            .toSet()

    /** Parse ISO-8601 date string or epoch-millis number to Long. */
    private fun parseEpoch(s: String?): Long {
        if (s == null) return 0L
        val n = s.toLongOrNull()
        if (n != null) return n
        return try { java.time.Instant.parse(s).toEpochMilli() } catch (_: Exception) { 0L }
    }

    companion object {
        /** Bump to force one full catalog re-pull after a local price-units fix. */
        // 2: Phase I6 — re-pull taxes/products for inclusivity, units, variants
        // 3: retail scale — re-pull products for their base unit (pack barcodes in sales units)
        // 4: price changes — re-pull products and variants for their stored prices, and whether the till asks for the unit
        const val CATALOG_UNITS_VERSION = 4

        /**
         * Scopes this app pulls: the server's default set (`SyncPullService.SCOPES`) plus `uomConversions`, the
         * per-product unit factors (an extension scope, sent only when named).
         */
        val PULL_SCOPES = listOf(
            "menuItems", "menuCategories", "modifierGroups", "taxes", "posTables", "cashRegisters", "staff", "settings",
            "products", "productCategories", "productPackagings", "partners", "reservations", "conversations",
            "messages", "paymentMethods", "ledgerAccounts", "expenseCategories", "stockLocations", "stockLevels",
            "suppliers", "productVariants", "uomConversions", "priceLists", "customerCredit",
        )

        /** The scopes an older server may not know: price lists and customers' credit at the till. */
        private val PRICE_SCOPES = setOf("priceLists", "customerCredit")

        /** The order pulled scopes are applied in. */
        private val APPLY_ORDER = listOf(
            "menuCategories", "taxes", "modifierGroups", "menuItems", "posTables", "cashRegisters", "staff", "settings",
            "products", "productCategories", "productPackagings", "productVariants", "uomConversions", "partners",
            "priceLists", "customerCredit",
            "reservations", "conversations", "messages", "paymentMethods", "ledgerAccounts", "expenseCategories",
            "stockLocations", "stockLevels", "suppliers",
        )

        /** Scopes whose apply replaces the whole local table: a paged snapshot applies them once, all pages together. */
        private val FULL_SET_SCOPES = setOf(
            "paymentMethods", "ledgerAccounts", "expenseCategories", "stockLocations", "uomConversions", "priceLists", "customerCredit",
        )

        /** Downloads of one snapshot page before the sync gives up on a checksum mismatch. */
        const val PAGE_VERIFY_ATTEMPTS = 3

        /**
         * Rejections where the server committed nothing (bad input, business
         * rule, missing reference, dependency). Not 409 (may be "needs recovery"
         * for possibly-committed work), 401 (revocation) or 429/5xx (transient).
         */
        private val DEFINITIVE_REJECTIONS = setOf(400, 403, 404, 422, 424)

        /** Automatic re-sends of a retryable op before it is parked for a person (who may retry, same opId). */
        const val MAX_AUTO_RETRIES = 8
        /** Longest wait before asking again for an op the server is still working on. */
        private const val BUSY_WAIT_MS = 30_000L
        /** A sale takes the server a second or two, and this app waits 60 s for the answer to a batch. */
        private const val BATCH = 20

        /** Local-only settings row: what the price lists were at the last sync. */
        private const val PRICE_LISTS_DIGEST = "local.priceListsDigest"

        /** What a shop server or inbox answers for an operation it has not delivered to the main server yet. */
        private val HELD_STATES = setOf("accepted_local", "pending_hq")

        const val PROBLEM_TOKEN_EXPIRED = "token_expired"
        /** A 401 that is not a revocation (Android review H8): the till keeps selling; sync is held until it clears. */
        const val PROBLEM_TOKEN_REJECTED = "token_rejected"
        const val PROBLEM_UPGRADE = "upgrade_required"

        /** 2 s, 4 s, 8 s … capped at 5 minutes. */
        fun backoffMs(attempts: Int): Long = minOf(300_000L, 2_000L shl attempts.coerceIn(0, 8))

        /**
         * ADR-S083 S1: the server says so (`retryable`). An older server sends no flag: 5xx, 424 (a dependency) and
         * 409 "still being processed" are transient there too.
         */
        fun isRetryable(r: com.poscafe.pos.data.remote.PushOpResult): Boolean = r.retryable
            ?: (r.httpStatus >= 500 || r.httpStatus == 424 || r.httpStatus == 429 ||
                (r.httpStatus == 409 && r.error?.contains("being processed") == true))

        /** Payload keys that reference a cash session by id (see [resolveSyncedSessions]). */
        private val SESSION_REF_KEYS = setOf("cashSessionId", "sessionId")

        /** Pull scopes that are complete when pulled without a cursor → their local table. */
        private val SNAPSHOT_SCOPES = mapOf(
            "staff" to "staff",
            "menuCategories" to "menu_categories",
            "menuItems" to "menu_items",
            "taxes" to "taxes",
            "posTables" to "pos_tables",
            "cashRegisters" to "cash_registers",
            "products" to "products",
            "productCategories" to "product_categories",
            "productVariants" to "product_variants",
        )
    }
}

/** ADR-S083 C4: the token expired. Nothing was wiped; the till must be re-enrolled to pull again. */
class DeviceTokenExpiredException : IllegalStateException(
    "This device's token expired. Queued work is still sent and held for a supervisor; re-enroll the device to sync again.",
)

/** ADR-S083 S8 (426): the server no longer serves this app's sync protocol on pull. Pushes still go through. */
class UpgradeRequiredException : IllegalStateException(
    "The server needs a newer version of this app to sync. Queued sales are still sent; update the app.",
)

/** The server no longer accepts this device's token; the device has been wiped back to setup. */
class DeviceRevokedException : IllegalStateException("This device was revoked in the back office")
