package com.poscafe.pos.data.repo

import androidx.room.withTransaction
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.PosDatabase
import com.poscafe.pos.data.local.dao.CashSessionDao
import com.poscafe.pos.data.local.dao.InventoryDao
import com.poscafe.pos.data.local.dao.OpQueueDao
import com.poscafe.pos.data.local.dao.RefundDao
import com.poscafe.pos.data.local.dao.SaleDao
import com.poscafe.pos.data.local.dao.SettingsDao
import com.poscafe.pos.data.local.entity.InventoryMovementEntity
import com.poscafe.pos.data.local.entity.LocalCashMovementEntity
import com.poscafe.pos.data.local.entity.LocalCashSessionEntity
import com.poscafe.pos.data.local.entity.LocalRefundEntity
import com.poscafe.pos.data.local.entity.LocalSaleEntity
import com.poscafe.pos.data.local.entity.OpQueueEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Offline refunds & voids. Mirrors [SaleRepository]:
 *   1. Write the LocalRefundEntity (device wins for its own money records),
 *   2. Put restocked goods back in the movement-based stock (best-effort, never blocks),
 *   3. Enqueue a `sale.refund` / `sale.void` op whose payload is the online
 *      RefundDto body. The server reverses the invoice GL, handles the stock
 *      per the disposition, and returns drawer cash when the op replays.
 *
 * A void is a full refund with a MANDATORY manager override — the manager PIN
 * is verified on-device (bcrypt, like cashier login) before we ever enqueue.
 *
 * Partial refunds (Phase I6): lines are addressed by their position in the
 * sale (`lineNumber` on the wire = index + 1; the server numbers invoice lines
 * in checkout order). Each refund carries one stock disposition — restock,
 * waste or no_return — so a refund with mixed dispositions is one op per
 * disposition. Only restocked goods come back to the device's stock.
 *
 * What the server would refuse is refused here, before anything is recorded and
 * the money handed over: cash needs an open shift, and no more of it than the
 * drawer holds; goods that were free give no money back. What goes back on each
 * payment is worked out as the server will do it ([RefundEngine]). A sale
 * refunded in full gives its tip back with it, as the server books it.
 *
 * It goes by this till's own records. A refund of the same sale on the web or at
 * another till is not known here: the server then books what is left of the bill,
 * and the count of the shift shows the difference.
 */
@Singleton
class RefundRepository @Inject constructor(
    private val refundDao: RefundDao,
    private val saleDao: SaleDao,
    private val cashSessionDao: CashSessionDao,
    private val opQueue: OpQueueDao,
    private val inventoryDao: InventoryDao,
    private val settingsDao: SettingsDao,
    private val config: DeviceConfig,
    private val shifts: CashSessionRepository,
    private val db: PosDatabase,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * A refund as it was recorded. [others]: what goes back on payments that were not cash, a tip in them included;
     * [cashTip]: the tip that goes back out of the drawer, next to the refund's own cash. [wallets]: what this till calls
     * the accounts of its payment buttons.
     */
    data class Recorded(
        val refund: LocalRefundEntity,
        val others: List<TillPayment.Stored>,
        val cashTip: BigDecimal,
        val wallets: Map<String, String> = emptyMap(),
    ) {
        val cash: BigDecimal get() = BigDecimal.valueOf(refund.cashAmount ?: 0.0)
        /** The drawer has to open for it. */
        val paysCash: Boolean get() = cash.add(cashTip).signum() > 0
    }

    /** One refunded line: [lineIndex] is the 0-based position in the sale's lines. */
    data class RefundLine(val lineIndex: Int, val quantity: Double)

    /** A sale line with what is still refundable on it. */
    data class Refundable(val lineIndex: Int, val description: String, val sold: Double, val remaining: Double)

    /**
     * Refund of a settled sale. [lines] = null refunds everything still
     * refundable. [overrideById] is the manager who approved it (PIN-verified
     * on-device). The server demands a transaction-bound approval, so the
     * manager's [overridePin] travels with the op and is re-verified on replay
     * (the queue lives in the SQLCipher DB).
     */
    suspend fun refund(
        actorUserId: String,
        saleLocalId: String,
        reason: String,
        overrideById: String,
        overridePin: String,
        lines: List<RefundLine>? = null,
        stockDisposition: String = "restock",
    ): Recorded =
        record(actorUserId, saleLocalId, "refund", reason, overrideById, overridePin, lines, stockDisposition)

    /**
     * Void = full refund with a mandatory manager override. [overrideById] is
     * the manager whose PIN was verified on-device.
     */
    suspend fun void(
        actorUserId: String,
        saleLocalId: String,
        reason: String,
        overrideById: String,
        overridePin: String,
        stockDisposition: String = "restock",
    ): Recorded =
        record(actorUserId, saleLocalId, "void", reason, overrideById, overridePin, null, stockDisposition)

    /** What is still refundable on [saleLocalId], per sale line: nothing once all of its money is back. */
    suspend fun refundable(saleLocalId: String): List<Refundable> {
        val sale = saleDao.byId(saleLocalId) ?: return emptyList()
        val saleLines = saleLines(sale.linesJson)
        val previous = previous(saleLocalId)
        val left = if (refundedInFull(sale, previous)) null else left(saleLines, previous)
        return saleLines.mapIndexed { i, l -> Refundable(i, l.description, l.quantity.toDouble(), left?.get(i)?.toDouble() ?: 0.0) }
    }

    /** [booked]: what it was sold for; null in a sale from before the phone kept that. [list]: by its price alone. */
    private class SaleLine(
        val menuItemId: String?,
        val productId: String?,
        val variantId: String?,
        val description: String,
        val quantity: BigDecimal,
        val booked: RefundEngine.Line?,
        val list: BigDecimal,
        val addOns: Boolean,
    )

    private fun saleLines(linesJson: String): List<SaleLine> {
        val arr = json.parseToJsonElement(linesJson) as? JsonArray ?: return emptyList()
        return arr.filterIsInstance<JsonObject>().map { l ->
            fun str(k: String) = l[k]?.jsonPrimitive?.contentOrNull
            fun num(k: String) = str(k)?.toBigDecimalOrNull()
            val qty = num("quantity") ?: BigDecimal.ZERO
            val modifiers = (l["modifiers"] as? JsonArray)?.filterIsInstance<JsonObject>()
                ?.mapNotNull { it["priceDelta"]?.jsonPrimitive?.contentOrNull?.toBigDecimalOrNull() }.orEmpty()
            val unit = modifiers.fold(num("unitPrice") ?: BigDecimal.ZERO, BigDecimal::add)
            val subtotal = num("subtotal")
            SaleLine(
                menuItemId = str("menuItemId"),
                productId = str("productId"),
                variantId = str("variantId"),
                description = str("description") ?: "Item",
                quantity = qty,
                booked = subtotal?.let { RefundEngine.Line(qty, it, num("taxAmount") ?: BigDecimal.ZERO) },
                list = unit.multiply(qty).multiply(BigDecimal.ONE.subtract((num("discountPercent") ?: BigDecimal.ZERO).movePointLeft(2))),
                addOns = (l["accompanimentOptionIds"] as? JsonArray).orEmpty().isNotEmpty(),
            )
        }
    }

    /**
     * The sale as the server books it. A service charge is no line of its own here: it is what the bill has beyond its
     * goods. A sale from before the phone kept what each line was sold for: the bill by the prices of its lines.
     */
    private fun billOf(sale: LocalSaleEntity, saleLines: List<SaleLine>, paid: List<TillPayment.Stored>): RefundEngine.Bill {
        val rounding = BigDecimal.valueOf(sale.roundingAmount ?: 0.0)
        val exact = BigDecimal.valueOf(sale.total).subtract(rounding)
        val booked = saleLines.mapNotNull { it.booked }
        val change = TillPayment.changeOf(sale.changeJson)
        val payments = paid.map { t ->
            val ownCash = t.method == "cash" && t.currency == null
            val changeDue = if (ownCash) t.tenderAmount?.subtract(t.amount) else null
            RefundEngine.Payment(
                t.ofBill, t.method == "cash", foreign = t.currency != null,
                changeInSteps = changeDue != null && change.fold(changeDue) { a, c -> a.subtract(c.value) }.signum() != 0,
            )
        }
        if (booked.size < saleLines.size) {
            // without a price of its own on any line (a dish sold by its add-ons): all of it on them alike
            val prices = saleLines.map { it.list }.takeIf { p -> p.any { it.signum() > 0 } } ?: saleLines.map { BigDecimal.ONE }
            val values = RefundEngine.split(exact, prices, 6)
            return RefundEngine.Bill(saleLines.mapIndexed { i, l -> RefundEngine.Line(l.quantity, values[i], BigDecimal.ZERO) }, null, rounding, payments)
        }
        val tax = booked.fold(BigDecimal.valueOf(sale.taxAmount)) { a, l -> a.subtract(l.tax) }
        val net = booked.fold(exact.subtract(tax)) { a, l -> a.subtract(l.value) }
        return RefundEngine.Bill(booked, RefundEngine.Line(BigDecimal.ONE, net, tax).takeUnless { it.free }, rounding, payments)
    }

    private suspend fun previous(saleLocalId: String): List<LocalRefundEntity> =
        refundDao.forSale(saleLocalId).filter { it.syncStatus != "discarded" }.sortedBy { it.occurredAt }

    /**
     * A bill from before the phone kept what each line was sold for, whose list prices do not say it either: add-ons are
     * not in them, nor is a tax on top. What a part of it comes to is not known here.
     */
    private fun unknownParts(sale: LocalSaleEntity, saleLines: List<SaleLine>): Boolean =
        saleLines.any { it.booked == null } && (sale.taxAmount != 0.0 || saleLines.any { it.addOns })

    private fun refundedInFull(sale: LocalSaleEntity, previous: List<LocalRefundEntity>): Boolean =
        previous.isNotEmpty() && previous.fold(BigDecimal.ZERO) { a, r -> a.add(BigDecimal.valueOf(r.amount)) } >= BigDecimal.valueOf(sale.total).subtract(EPS)

    /** The goods each refund took, in turn: how many of the line at a position (one without lines took what was left). */
    private fun taken(saleLines: List<SaleLine>, previous: List<LocalRefundEntity>): List<Map<Int, BigDecimal>> {
        val left = saleLines.map { it.quantity }.toMutableList()
        return previous.map { r ->
            val lines = r.linesJson?.let(::decodeLines) ?: left.withIndex().filter { it.value.signum() > 0 }.associate { it.index to it.value }
            lines.filterKeys { it in left.indices }.onEach { (i, quantity) -> left[i] = left[i].subtract(quantity) }
        }
    }

    /** How many of each line are still out. */
    private fun left(saleLines: List<SaleLine>, previous: List<LocalRefundEntity>): List<BigDecimal> {
        val taken = taken(saleLines, previous)
        return saleLines.mapIndexed { i, l -> quantity(taken.fold(l.quantity) { a, t -> a.subtract(t[i] ?: BigDecimal.ZERO) }).max(BigDecimal.ZERO) }
    }

    /** A quantity as the books keep it: 1.3 less 1 is 0.3, not 0.30000000000000004. */
    private fun quantity(q: BigDecimal): BigDecimal = q.setScale(6, RoundingMode.HALF_UP)

    private fun decodeLines(s: String): Map<Int, BigDecimal>? = runCatching {
        (json.parseToJsonElement(s) as JsonArray).filterIsInstance<JsonObject>()
            .groupBy({ it["lineIndex"]!!.jsonPrimitive.content.toInt() }, { it["quantity"]!!.jsonPrimitive.content.toBigDecimal() })
            .mapValues { (_, quantities) -> quantities.fold(BigDecimal.ZERO, BigDecimal::add) }
    }.getOrNull()

    /** What [previous] refunds gave back; one from before the phone kept it per payment: by what was left of each. */
    private fun before(saleLines: List<SaleLine>, bill: RefundEngine.Bill, previous: List<LocalRefundEntity>, decimals: Int): RefundEngine.Before {
        var shares = bill.payments.map { BigDecimal.ZERO }
        for (r in previous) {
            val rows = TillPayment.tendersOf(r.tendersJson)
            val more = if (r.tendersJson == null) {
                val left = bill.payments.mapIndexed { i, p -> p.amount.subtract(shares[i]).max(BigDecimal.ZERO) }
                RefundEngine.split(BigDecimal.valueOf(r.amount).min(left.fold(BigDecimal.ZERO, BigDecimal::add)), left, decimals)
            } else {
                bill.payments.indices.map { i -> rows.filter { it.payment == i }.fold(BigDecimal.ZERO) { a, t -> a.add(t.ofBill) } }
            }
            shares = shares.zip(more, BigDecimal::add)
        }
        fun sum(of: (LocalRefundEntity) -> Double?) = previous.fold(BigDecimal.ZERO) { a, r -> a.add(BigDecimal.valueOf(of(r) ?: 0.0)) }
        return RefundEngine.Before(taken(saleLines, previous), sum { it.amount }, shares, sum { it.cashAmount })
    }

    private suspend fun record(
        actorUserId: String,
        saleLocalId: String,
        type: String,
        reason: String,
        overrideById: String,
        overridePin: String,
        requested: List<RefundLine>?,
        stockDisposition: String,
    ): Recorded = db.withTransaction { // one after the other: what is left of the sale and of the drawer holds until written
        require(reason.isNotBlank()) { "Enter a reason for the ${if (type == "void") "void" else "refund"}" }
        require(stockDisposition in DISPOSITIONS) { "Unknown stock disposition" }
        val sale = saleDao.byId(saleLocalId) ?: error("Sale not found")
        require(sale.syncStatus != "discarded") { "This sale was discarded: there is nothing to refund in the books" }
        val saleLines = saleLines(sale.linesJson)
        val previous = previous(saleLocalId)
        // its money is out, but the books do not have it: what the next one comes to depends on what becomes of it
        require(previous.none { it.syncStatus == "failed" }) {
            "The server did not take an earlier refund of this sale. Resubmit or discard that one on the Sync screen first"
        }
        require(!refundedInFull(sale, previous) && (type != "void" || previous.isEmpty())) { "Sale already refunded" }
        val left = left(saleLines, previous)

        // Resolve the lines: everything still refundable, or the requested quantities within it.
        val lines: Map<Int, BigDecimal> = if (requested == null) {
            left.withIndex().filter { it.value.signum() > 0 }.associate { it.index to it.value }
        } else {
            requested.filter { it.quantity > 0.0 }.groupBy { it.lineIndex }.mapValues { (i, rs) ->
                require(i in saleLines.indices) { "Refund line is not on this sale" }
                val quantity = quantity(rs.fold(BigDecimal.ZERO) { a, r -> a.add(BigDecimal.valueOf(r.quantity)) })
                require(quantity <= left[i]) { "Only ${TillPayment.num(left[i])} of ${saleLines[i].description} can still be refunded" }
                quantity
            }.filterValues { it.signum() > 0 }
        }
        require(lines.isNotEmpty()) { "Select something to refund" }
        // The whole sale in one go is a plain full refund (no line list on the wire).
        val whole = previous.isEmpty() && saleLines.indices.all { i -> (lines[i] ?: BigDecimal.ZERO) >= saleLines[i].quantity }
        require(whole || !unknownParts(sale, saleLines)) {
            "This sale is from before the app was updated. A part of it can only be refunded in the back office"
        }

        val paid = TillPayment.paidOf(sale.tendersJson, sale.total)
        // null: the server has not said how cash is rounded, so nothing is
        val terms = TillPayment.terms(settingsDao.byKey(TillCurrencyEngine.ROUNDING_KEY)?.valueJson, config)
        val inTerms = terms ?: TillPayment.Terms(config.currencyCode, config.currencyDecimals, null)
        val bill = billOf(sale, saleLines, paid)
        val before = before(saleLines, bill, previous, inTerms.decimals)
        val sum = RefundEngine.refund(bill, before, lines, inTerms)
        require(sum.amount.signum() > 0) { "Nothing was paid for this, so there is no money to give back" }

        val session = cashSessionDao.open()
        val holds = shifts.xReport()?.expectedCash?.let(BigDecimal::valueOf)
        // a share of cash needs the shift also when none of it is left to hand over: the server books it on one
        if (bill.payments.indices.any { bill.payments[it].cash && sum.shares[it].signum() > 0 } && !config.standalone) {
            check(session != null) { "Open a cash session before handing back cash" }
            // no figure: the cashier may be closing blind
            check(holds == null || sum.cash <= holds.add(SLACK)) {
                "The drawer does not hold that much cash. Bring cash in first, or refund this sale in the back office"
            }
        }
        // the tip goes back with the last of the bill, while the shift it came in on is open
        val tipShift = session?.takeIf { sum.all && it.id == sale.cashSessionLocalId }
        val back = backOn(paid, bill, before, sum, previous, withTip = tipShift != null)
        val cashTip = tipShift?.let { cashTipBack(sale, it, holds?.subtract(sum.cash)) } ?: BigDecimal.ZERO
        val id = UUID.randomUUID().toString()
        val now = Instant.now()
        // Real server invoice id when the sale already synced; otherwise the
        // sale's local id — the server resolves it via the batch clientId map.
        val invoiceRef = sale.serverInvoiceId ?: sale.id
        // Prefer the current open session's server id so the refund cash-out
        // lands on the drawer that is physically open; resolved server-side if
        // the session was opened earlier in the same push batch.
        val cashSessionRef = session?.let { it.serverId ?: it.id }

        val row = LocalRefundEntity(
            id = id,
            saleLocalId = saleLocalId,
            serverInvoiceId = invoiceRef,
            type = type,
            reason = reason,
            amount = sum.amount.toDouble(),
            overrideById = overrideById,
            cashSessionLocalId = session?.id,
            occurredAt = now.toEpochMilli(),
            syncStatus = "queued",
            lastError = null,
            linesJson = if (whole) {
                null
            } else {
                buildJsonArray {
                    lines.forEach { (i, quantity) ->
                        add(buildJsonObject { put("lineIndex", i); put("quantity", TillPayment.num(quantity)) })
                    }
                }.toString()
            },
            stockDisposition = stockDisposition,
            cashAmount = sum.cash.toDouble(),
            tendersJson = TillPayment.storedJson(back),
        )
        refundDao.insert(row)
        if (tipShift != null && cashTip.signum() > 0) {
            // booked by the server with the refund, so this row is never pushed on its own (like the tip when it came in)
            cashSessionDao.insertMovement(
                LocalCashMovementEntity(
                    id = id + LocalCashMovementEntity.TIP,
                    sessionLocalId = tipShift.id,
                    movementType = "pay_out",
                    amount = cashTip.toDouble(),
                    reason = givenBack(SaleRepository.tipReason(sale.provisionalNumber)),
                    occurredAt = now.toEpochMilli(),
                    syncStatus = "with_sale",
                ),
            )
        }

        // Only restocked goods come back to the shelf; waste / no_return leave the device's stock alone
        // (the server books the waste itself).
        if (stockDisposition == "restock") {
            runCatching {
                val movements = lines.mapNotNull { (i, quantity) ->
                    val l = saleLines[i]
                    if (l.menuItemId == null && l.productId == null) return@mapNotNull null
                    InventoryMovementEntity(
                        id = UUID.randomUUID().toString(),
                        menuItemId = l.menuItemId ?: "",
                        productId = l.productId,
                        type = "refund",
                        qtyDelta = quantity.toDouble(), // add back
                        unitCost = null,
                        supplierId = null,
                        reason = "Refund ${sale.provisionalNumber}",
                        saleLocalId = saleLocalId,
                        actorUserId = actorUserId,
                        occurredAt = now.toEpochMilli(),
                        variantId = if (l.productId != null) l.variantId else null,
                        opId = id,
                    )
                }
                if (movements.isNotEmpty()) inventoryDao.insertAll(movements)
            }
        }

        val opType = if (type == "void") "sale.void" else "sale.refund"
        opQueue.enqueueNext { seq ->
            OpQueueEntity(
                opId = id,
                deviceSeq = seq,
                type = opType,
                actorUserId = actorUserId,
                occurredAt = now.toEpochMilli(),
                payloadJson = buildJsonObject {
                    put("invoiceId", invoiceRef)
                    put("reason", reason.trim())
                    cashSessionRef?.let { put("cashSessionId", it) }
                    put("overrideById", overrideById)
                    put("overridePin", overridePin)
                    put("stockDisposition", stockDisposition)
                    // ADR-S106: the rule this till rounded the cash by, so that the books hold what was handed back
                    terms?.let { put("cashRounding", TillCurrencyEngine.ruleJson(it.rule)) }
                    if (!whole) {
                        put(
                            "lines",
                            buildJsonArray {
                                lines.forEach { (i, quantity) ->
                                    add(
                                        buildJsonObject {
                                            put("lineNumber", i + 1)
                                            put("quantity", TillPayment.num(quantity))
                                        },
                                    )
                                }
                            },
                        )
                    }
                }.toString(),
                status = "queued",
                attempts = 0,
                lastError = null,
            )
        }
        val wallets = db.cashInventoryDao().paymentMethods().mapNotNull { m -> m.accountId?.let { it to m.label } }.reversed().toMap()
        Recorded(row, back.filter { it.method != "cash" }, cashTip, wallets)
    }

    /**
     * What goes back on each payment of the sale. Money that came in in another currency goes back in it when it was not
     * cash; cash goes back in the company's (ADR-S106: the first version on the phone). [withTip]: a tip that came in on
     * one of them goes back with it.
     */
    private suspend fun backOn(
        paid: List<TillPayment.Stored>,
        bill: RefundEngine.Bill,
        before: RefundEngine.Before,
        sum: RefundEngine.Refund,
        previous: List<LocalRefundEntity>,
        withTip: Boolean,
    ): List<TillPayment.Stored> {
        val till = TillCurrencyEngine.parse(settingsDao.byKey(TillCurrencyEngine.CURRENCIES_KEY)?.valueJson)
        val gone = previous.flatMap { TillPayment.tendersOf(it.tendersJson) }
        return paid.mapIndexedNotNull { i, t ->
            val share = sum.shares[i]
            // once: a refund that was discarded and made again finds the tip gone with the one after it
            val tip = if (withTip) gone.filter { it.payment == i }.fold(t.tip) { a, g -> a.subtract(g.tip) }.max(BigDecimal.ZERO) else BigDecimal.ZERO
            if (share.signum() == 0 && tip.signum() == 0) return@mapIndexedNotNull null
            val inOther = if (t.method == "cash" || t.currency == null || t.tenderAmount == null || t.rate == null) null
                else RefundEngine.inItsCurrency(
                    share, bill.payments[i].amount.subtract(before.shares[i]),
                    gone.filter { it.payment == i }.fold(t.tenderAmount) { a, g -> a.subtract(g.tenderAmount ?: BigDecimal.ZERO) },
                    t.rate, till?.currency(t.currency)?.decimals ?: 2,
                )
            t.copy(
                amount = share.add(tip), tip = tip, payment = i, reference = null,
                currency = t.currency.takeIf { inOther != null }, tenderAmount = inOther, rate = t.rate.takeIf { inOther != null },
            )
        }
    }

    /**
     * The cash tip of [sale], taken in the open [shift], that goes back with the last of its goods, unless it did
     * already. As on the server it stays where it is when the drawer does not hold it after the refund ([left]).
     */
    private suspend fun cashTipBack(sale: LocalSaleEntity, shift: LocalCashSessionEntity, left: BigDecimal?): BigDecimal {
        val reason = SaleRepository.tipReason(sale.provisionalNumber)
        val tip = cashSessionDao.movements(shift.id).filter { it.syncStatus == "with_sale" }.fold(BigDecimal.ZERO) { a, m ->
            val amount = BigDecimal.valueOf(m.amount)
            when {
                m.movementType == "pay_in" && (m.id == sale.id + LocalCashMovementEntity.TIP || m.reason == reason) -> a.add(amount)
                m.movementType == "pay_out" && m.reason == givenBack(reason) -> a.subtract(amount)
                else -> a
            }
        }
        return if (left == null || tip <= left.add(SLACK)) tip.max(BigDecimal.ZERO) else BigDecimal.ZERO
    }

    companion object {
        val DISPOSITIONS = setOf("restock", "waste", "no_return")
        private val EPS = BigDecimal("0.000001")
        private val SLACK = BigDecimal("0.005")

        /** The refunds before this one were rounded up: all of the cash of the bill, rounded once, is back. */
        private const val NOTHING_LEFT = "Nothing to hand back: the customer has the money for it already"

        private fun givenBack(tip: String) = "$tip given back"

        /** What the cashier gives back for [r], in words ("Hand back UGX 35,000 and the tip of UGX 2,000"); null for nothing. */
        fun handBack(r: Recorded, base: String): String? {
            fun text(v: BigDecimal, code: String) = TillCurrencyEngine.text(v, code)
            val out = mutableListOf<String>()
            val tip = r.cashTip.takeIf { it.signum() > 0 }?.let { "the tip of ${text(it, base)}" }
            val cash = r.cash.takeIf { it.signum() > 0 }?.let { text(it, base) }
            listOfNotNull(cash, tip).takeIf { it.isNotEmpty() }?.let { out += "Hand back ${it.joinToString(" and ")}" }
            for (t in r.others) {
                if (t.method == SaleRepository.ON_ACCOUNT) {
                    out += "${text(t.amount, base)} goes back to the customer's account"
                    continue
                }
                val amount = if (t.currency != null && t.tenderAmount != null) text(t.tenderAmount, t.currency) else text(t.amount, base)
                out += "Return $amount by ${r.wallets[t.accountId] ?: t.method.replace('_', ' ')}"
            }
            if (out.isEmpty() && TillPayment.tendersOf(r.refund.tendersJson).any { it.method == "cash" }) out += NOTHING_LEFT
            return out.takeIf { it.isNotEmpty() }?.joinToString(". ")
        }
    }
}
