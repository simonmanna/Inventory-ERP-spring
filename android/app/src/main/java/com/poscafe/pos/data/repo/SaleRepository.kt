package com.poscafe.pos.data.repo

import androidx.room.withTransaction
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.PosDatabase
import com.poscafe.pos.data.local.dao.CashSessionDao
import com.poscafe.pos.data.local.dao.MenuDao
import com.poscafe.pos.data.local.dao.SettingsDao
import com.poscafe.pos.data.local.dao.InventoryDao
import com.poscafe.pos.data.local.dao.OpQueueDao
import com.poscafe.pos.data.local.dao.SaleDao
import com.poscafe.pos.data.local.entity.InventoryMovementEntity
import com.poscafe.pos.data.local.entity.LocalCashMovementEntity
import com.poscafe.pos.data.local.entity.LocalSaleEntity
import com.poscafe.pos.data.local.entity.OpQueueEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Offline checkout. Every sale is:
 *   1. Priced locally (CartEngine — parity with the server via golden vectors),
 *   2. Persisted as a LocalSaleEntity (the device's own record; device wins),
 *   3. Enqueued as a `sale.checkout` op whose payload is exactly the online
 *      CheckoutDto body (+ occurredAt, provisionalNumber, clientId refs),
 *   4. Given a provisional receipt number (D<n>-NNNNNN) for the printed ticket.
 *
 * The sale NEVER blocks on the network — the queue pushes when connectivity
 * returns and the server allocates the final invoice number then.
 */
@Singleton
class SaleRepository @Inject constructor(
    private val saleDao: SaleDao,
    private val opQueue: OpQueueDao,
    private val inventoryDao: InventoryDao,
    private val config: DeviceConfig,
    private val db: PosDatabase,
    private val settingsDao: SettingsDao,
    private val menuDao: MenuDao,
    private val cashSessionDao: CashSessionDao,
) {
    /** The service-charge policy the server shipped (`pos.serviceCharge`); null when none. */
    suspend fun serviceChargePolicy(): ServiceChargeEngine.Policy? =
        ServiceChargeEngine.parse(settingsDao.byKey(ServiceChargeEngine.SETTING_KEY)?.valueJson)

    /** The charge on a bill of [orderType] priced at [totals] (Android review A1, B2); null when none applies. */
    suspend fun serviceCharge(orderType: String, totals: CartEngine.CartTotals): ServiceChargeEngine.Charge? {
        val policy = serviceChargePolicy() ?: return null
        val rate = policy.taxId?.let { menuDao.tax(it)?.rate } ?: 0.0
        return ServiceChargeEngine.charge(policy, orderType, totals, rate)
    }

    /**
     * One payment leg. [accountId] is the receiving account of the configured
     * payment tile (null = cash drawer / the server's default mapping).
     *
     * ADR-S106: taken in another currency, [currency] names it, [tenderAmount] is what was handed over in it and
     * [rateId] / [rate] the rate it was taken at; [amount] is then what that is worth in the company's currency.
     */
    data class Tender(
        val method: String,
        val amount: Double,
        val reference: String? = null,
        val accountId: String? = null,
        val currency: String? = null,
        val tenderAmount: java.math.BigDecimal? = null,
        val rateId: String? = null,
        val rate: java.math.BigDecimal? = null,
    )

    /**
     * Review M2 (ADR-S100): a tip taken with the payment. It never changes the bill; a cash tip comes out of the cash
     * handed over, a card/mobile/bank tip is charged on top of that leg. [method] is one of [TIP_METHODS].
     */
    data class Tip(val amount: Double, val method: String)

    /** ADR-S113: what a manager approved at this till. The server keeps it as the till's word; the PIN is not sent. */
    data class TillApproval(val approvedById: String, val kinds: List<String>, val approvedAt: String)

    data class CompletedSale(
        val localId: String,
        val provisionalNumber: String,
        val totals: CartEngine.CartTotals,
        val occurredAt: Instant,
        /** Cash to hand back on an overpay; 0 when the legs paid exactly. */
        val change: Double = 0.0,
        /** The service charge included in [totals], for the receipt. */
        val serviceCharge: ServiceChargeEngine.Charge? = null,
        /** The tip taken with the payment (not part of [totals]). */
        val tip: Tip? = null,
        /** What the total was rounded by to be paid in cash (it is part of [totals]); 0 without rounding. */
        val rounding: Double = 0.0,
        /** ADR-S106: the change as it is handed back, when another currency is part of the sale; else empty. */
        val changeLegs: List<TillCurrencyEngine.ChangeLeg> = emptyList(),
        /** The second currency of the receipt; null: the company has none. */
        val equivalent: ReceiptEquivalent? = null,
    )

    private val json = Json { encodeDefaults = false }

    /**
     * How a bill is paid on this till: the company's currency and how it rounds cash. Null while the server has not said
     * (an older server, or a till that has not synced since the app was updated): the till then goes on as before.
     */
    suspend fun terms(): TillPayment.Terms? =
        TillPayment.terms(settingsDao.byKey(TillCurrencyEngine.ROUNDING_KEY)?.valueJson, config)

    /**
     * ADR-S106, the last guard before a sale is booked: money in another currency is taken and given only at the rates
     * this till has now, and only while its last sync is recent enough.
     */
    private suspend fun assertRates(tenders: List<Tender>, change: List<TillCurrencyEngine.ChangeLeg>) {
        val paid = tenders.filter { it.currency != null }
        val given = change.filter { it.rateId != null }
        if (paid.isEmpty() && given.isEmpty()) return
        val till = requireNotNull(TillCurrencyEngine.parse(settingsDao.byKey(TillCurrencyEngine.CURRENCIES_KEY)?.valueJson)) {
            "This till does not take other currencies"
        }
        TillCurrencyEngine.block(config.lastPullAt, System.currentTimeMillis())?.let { throw IllegalStateException(it) }
        for (t in paid) {
            check(till.currency(t.currency)?.buy?.rateId == t.rateId) { "The ${t.currency} rate changed. Take that payment again at the new rate." }
        }
        for (c in given) {
            val now = till.currency(c.currency)
            check(now?.allowChange == true && now.sell?.rateId == c.rateId) { "The ${c.currency} rate changed. Choose the change again." }
        }
    }

    /** The payments of a sale as they are booked: what the bill comes to, the wire, the phone's own copy, the change. */
    private class Paid(
        val total: Double,
        val tenders: JsonArray,
        val amountTendered: JsonPrimitive?,
        val change: JsonArray?,
        val ownTenders: JsonArray,
        val ownChange: JsonArray?,
        val changeValue: Double,
        val changeLegs: List<TillCurrencyEngine.ChangeLeg> = emptyList(),
        val rounding: Double? = null,
    )

    /** ADR-S106: paid by the server's rules for rounding and other currencies ([TillPayment]). */
    private fun payByTerms(
        total: Double,
        billTenders: List<Tender>,
        change: List<TillCurrencyEngine.ChangeLeg>,
        tenders: List<Tender>,
        tip: Tip?,
        terms: TillPayment.Terms,
    ): Paid {
        val cashTip = if (tip?.method == "cash") java.math.BigDecimal.valueOf(tip.amount) else java.math.BigDecimal.ZERO
        val settled = TillPayment.settle(java.math.BigDecimal.valueOf(total), billTenders, terms)
        TillPayment.problem(settled, cashTip, change, terms)?.let { throw IllegalArgumentException(it) }
        val booked = TillPayment.book(settled, cashTip, change, terms)
        val own = if (tip == null || tip.method == "cash") booked.legs else TillPayment.withTip(booked.legs, tip, tenders)
        return Paid(
            total = settled.due.toDouble(),
            tenders = TillPayment.tendersJson(booked.legs, booked.named),
            amountTendered = booked.amountTendered?.let(TillPayment::num),
            change = booked.change.takeIf { it.isNotEmpty() }?.let { TillPayment.changeJson(it) },
            ownTenders = TillPayment.tendersJson(own, booked.named, own = true, cashTip = cashTip),
            ownChange = booked.change.takeIf { it.isNotEmpty() }?.let { TillPayment.changeJson(it, own = true) },
            changeValue = if (booked.named) {
                booked.change.fold(java.math.BigDecimal.ZERO) { a, l -> a.add(l.value) }.toDouble()
            } else {
                booked.amountTendered?.let { settled.over.subtract(cashTip).toDouble() } ?: 0.0
            },
            changeLegs = booked.change,
            rounding = settled.due.subtract(java.math.BigDecimal.valueOf(total)).toDouble(),
        )
    }

    /** Nothing is paid now: the bill is owed to its last decimal. The phone's own copy names the account as the payment. */
    private fun payLater(total: Double) = Paid(
        total = total, tenders = JsonArray(emptyList()), amountTendered = null, change = null,
        ownTenders = tendersJson(listOf(onAccount(total))), ownChange = null, changeValue = 0.0,
    )

    /** As before the server said how cash is rounded: the legs settle the total to its last decimal. */
    private fun payExactly(total: Double, billTenders: List<Tender>, tenders: List<Tender>, tip: Tip?): Paid {
        require(billTenders.none { it.currency != null }) { "Sync this till before taking other currencies." }
        val cashTip = if (tip?.method == "cash") tip.amount else 0.0
        // Review M1: exact sum of the legs (Double addition drifts on currencies with cents).
        val tenderSum = billTenders.fold(java.math.BigDecimal.ZERO) { a, t -> a.add(java.math.BigDecimal.valueOf(t.amount)) }.toDouble()
        val minor = minorUnit()
        require(tenderSum >= total + cashTip - minor) { "Tendered $tenderSum < due ${total + cashTip}" }
        // The server wants the legs to settle exactly the amount due; change is
        // carried separately as `amountTendered`. Cash overpay becomes change
        // (taken off the cash legs, last first); a difference under one minor
        // currency unit (the exact total has 6 decimals, money is typed in whole
        // units) is absorbed by the last leg. Anything else is refused here —
        // never trimmed silently.
        val applied = settleExactly(billTenders, total, minor)
        val cashHanded = if (tenderSum > total + minor && billTenders.any { it.method == "cash" }) tenderSum else null
        val legs = applied.map { t -> java.math.BigDecimal.valueOf(t.amount).let { TillPayment.Leg(t, it, it) } }
        val own = if (tip == null || tip.method == "cash") legs else TillPayment.withTip(legs, tip, tenders)
        return Paid(
            total = total,
            tenders = tendersJson(applied),
            amountTendered = cashHanded?.let { JsonPrimitive(it) },
            change = null,
            ownTenders = TillPayment.tendersJson(own, named = false, own = true),
            ownChange = null,
            changeValue = cashHanded?.let { it - total - cashTip } ?: 0.0,
        )
    }

    suspend fun checkout(
        actorUserId: String,
        lines: List<CartEngine.CartLine>,
        tenders: List<Tender>,
        cashSessionLocalId: String?,
        tableId: String? = null,
        orderType: String = "takeaway",
        transactionDiscountPercent: Double = 0.0,
        partnerId: String? = null,
        /** R-series (audit P0-1): the order discount's reason; a line discount carries its own. */
        discountReason: String? = null,
        /** Android review A1 (H1): every line is already on a printed kitchen ticket — the server must not fire again. */
        kitchenFired: Boolean = false,
        /** Review M2: the tip; [tenders] then include it (the cash handed over, or the tipped leg's amount). */
        tip: Tip? = null,
        /**
         * ADR-S106: the change as the cashier hands it back, needed when another currency is part of the sale (taken, or
         * given as change). Empty for a sale in the company's currency.
         */
        change: List<TillCurrencyEngine.ChangeLeg> = emptyList(),
        /** The whole sale goes on the account of [partnerId] (`settleMode: credit`); [tenders] are empty then. */
        onAccount: Boolean = false,
        /** ADR-S113: the price list the cashier chose, and a manager's word for it when it needed one. */
        pricelistId: String? = null,
        approval: TillApproval? = null,
    ): CompletedSale {
        require(lines.isNotEmpty()) { "Cart is empty" }
        if (onAccount) {
            require(tenders.isEmpty() && tip == null && change.isEmpty()) { "A sale on account takes no payment" }
            require(partnerId != null) { "Select a customer to charge on account" }
            require(cashSessionLocalId != null) { "Open a cash session before selling on account" }
        }
        CartEngine.taxScale = config.taxScale
        val itemTotals = CartEngine.totals(lines, transactionDiscountPercent)
        val charge = serviceCharge(orderType, itemTotals)
        val totals = ServiceChargeEngine.withCharge(itemTotals, charge)
        if (tip != null) {
            require(tip.amount > 0) { "Tip amount must be positive" }
            require(tip.method in TIP_METHODS) { "A tip can be taken in cash, card, mobile money or bank only" }
        }
        // Review M2: a card/mobile/bank tip rides on its leg; take it off so the legs settle the bill alone.
        val billTenders = withoutTip(tenders, tip)
        val cashTip = if (tip?.method == "cash") tip.amount else 0.0
        require((billTenders.none { it.method == "cash" } && cashTip == 0.0) || cashSessionLocalId != null) {
            "Open a cash session before taking cash"
        }
        assertRates(tenders, change)
        val terms = terms()
        val pay = if (onAccount) payLater(totals.total)
            else if (terms != null) payByTerms(totals.total, billTenders, change, tenders, tip, terms)
            else payExactly(totals.total, billTenders, tenders, tip)

        val localId = UUID.randomUUID().toString()
        val occurredAt = Instant.now()
        val provisionalNumber = config.nextProvisionalNumber()

        val payload = buildJsonObject {
            put("lines", linesToJson(lines))
            put("tenders", pay.tenders)
            pay.amountTendered?.let { put("amountTendered", it) }
            pay.change?.let { put("change", it) }
            // Phase I6: the total the device charged, as it was rounded for the cash. The server re-prices from its
            // catalog; when it disagrees the sale is still kept (owner decision 1) and the difference is flagged on the
            // invoice.
            put("expectedTotal", pay.total)
            // ADR-S106: the rule this till rounded the cash by, for a company that rounds otherwise when the sale arrives
            if (!onAccount) terms?.let { put("cashRounding", TillCurrencyEngine.ruleJson(it.rule)) }
            if (onAccount) put("settleMode", "credit")
            pricelistId?.let { put("pricelistId", it) }
            approval?.let { a ->
                put("tillApproval", buildJsonObject {
                    put("approvedById", a.approvedById)
                    put("kinds", JsonArray(a.kinds.map(::JsonPrimitive)))
                    put("approvedAt", a.approvedAt)
                })
            }
            if (transactionDiscountPercent > 0) put("transactionDiscountPercent", transactionDiscountPercent)
            // R-series (audit P0-1): without a reason the server dead-lettered a discounted offline sale.
            saleDiscountReason(lines, transactionDiscountPercent, discountReason)?.let { put("discountReason", it) }
            // clientId of the locally-opened session — the server resolves it
            // to the real session id created earlier in the same push batch.
            cashSessionLocalId?.let { put("cashSessionId", it) }
            tableId?.let { put("tableId", it) }
            partnerId?.let { put("partnerId", it) }
            put("orderType", orderType)
            // Android review A1 (B2): the till priced and collected the service charge; the server re-prices with it.
            if (charge != null) put("serviceChargeApplied", true)
            if (kitchenFired) put("kitchenFired", true)
            tip?.let { t ->
                put("tip", buildJsonObject {
                    put("amount", t.amount)
                    put("method", t.method)
                    tipAccount(tenders, t)?.let { put("accountId", it) }
                })
            }
            put("provisionalNumber", provisionalNumber)
            put("clientId", localId)
        }

        val secondCurrencyJson = settingsDao.byKey(ReceiptEquivalent.KEY)?.valueJson
        val equivalent = ReceiptEquivalent.parse(secondCurrencyJson)

        // Android review A1 (H5): the sale, its stock movements and its outbox op commit together, so a crash can
        // never leave a sale that never syncs, or stock that moved without a sale.
        db.withTransaction {
            saleDao.insert(
                LocalSaleEntity(
                    id = localId,
                    occurredAt = occurredAt.toEpochMilli(),
                    actorUserId = actorUserId,
                    cashSessionLocalId = cashSessionLocalId,
                    tableId = tableId,
                    orderType = orderType,
                    provisionalNumber = provisionalNumber,
                    subtotal = totals.subtotal,
                    taxAmount = totals.taxTotal,
                    total = pay.total,
                    tendersJson = json.encodeToString(JsonArray.serializer(), pay.ownTenders),
                    changeJson = pay.ownChange?.let { json.encodeToString(JsonArray.serializer(), it) },
                    roundingAmount = pay.rounding,
                    secondCurrencyJson = secondCurrencyJson.takeIf { equivalent != null },
                    linesJson = json.encodeToString(JsonArray.serializer(), ownLines(lines, transactionDiscountPercent)),
                    syncStatus = "queued",
                    serverInvoiceId = null,
                    finalInvoiceNumber = null,
                    lastError = null,
                ),
            )

            // Movement-based stock: one 'sale' issue per catalog/product line.
            // Best-effort and never blocks the sale; negative on-hand is allowed.
            runCatching {
                inventoryDao.insertAll(
                    lines.filter { it.menuItemId != null || it.productId != null }.map { l ->
                        InventoryMovementEntity(
                            id = UUID.randomUUID().toString(),
                            menuItemId = l.menuItemId ?: "",
                            productId = l.productId,
                            // A retail line's variant is a product variant (its own quant on the server).
                            variantId = if (l.productId != null) l.variantId else null,
                            type = "sale",
                            qtyDelta = -l.quantity,
                            unitCost = null,
                            supplierId = null,
                            reason = null,
                            saleLocalId = localId,
                            actorUserId = actorUserId,
                            occurredAt = occurredAt.toEpochMilli(),
                        )
                    },
                )
            }

            // A cash tip goes into the drawer: count it in the till's expected cash (the server books the same pay-in
            // from the sale, so this row is never pushed on its own).
            if (cashTip > 0 && cashSessionLocalId != null) {
                cashSessionDao.insertMovement(
                    LocalCashMovementEntity(
                        id = localId + LocalCashMovementEntity.TIP,
                        sessionLocalId = cashSessionLocalId,
                        movementType = "pay_in",
                        amount = cashTip,
                        reason = tipReason(provisionalNumber),
                        occurredAt = occurredAt.toEpochMilli(),
                        syncStatus = "with_sale",
                    ),
                )
            }

            opQueue.enqueueNext { seq ->
                OpQueueEntity(
                    opId = localId,
                    deviceSeq = seq,
                    type = "sale.checkout",
                    actorUserId = actorUserId,
                    occurredAt = occurredAt.toEpochMilli(),
                    payloadJson = payload.toString(),
                    status = "queued",
                    attempts = 0,
                    lastError = null,
                )
            }
        }

        return CompletedSale(
            localId, provisionalNumber, totals.copy(total = pay.total), occurredAt,
            change = pay.changeValue,
            serviceCharge = charge,
            tip = tip,
            rounding = pay.rounding ?: 0.0,
            changeLegs = pay.changeLegs,
            equivalent = equivalent,
        )
    }

    /** One minor unit of the server's currency (tax rounding scale); 0.000001 when it keeps 6 places. */
    private fun minorUnit(): Double = config.taxScale.let { s -> if (s < 0) 0.000001 else Math.pow(10.0, -s.toDouble()) }

    companion object {
        /** How a sale on the customer's account is kept and shown on this phone: as one payment of this kind. */
        const val ON_ACCOUNT = "credit"

        fun onAccount(total: Double) = Tender(method = ON_ACCOUNT, amount = total)

        fun tendersJson(legs: List<Tender>): JsonArray = buildJsonArray {
            legs.forEach { t ->
                add(buildJsonObject {
                    put("method", t.method)
                    put("amount", t.amount)
                    t.reference?.let { put("reference", it) }
                    t.accountId?.let { put("accountId", it) }
                })
            }
        }

        /** What the drawer row of a cash tip is called. */
        fun tipReason(provisionalNumber: String): String = "Tip on $provisionalNumber"

        /** The one of [tenders] a non-cash [tip] came in on: the last by its method, in the company's currency; -1 for none. */
        fun tipped(tenders: List<Tender>, tip: Tip): Int = tenders.indexOfLast { it.method == tip.method && it.currency == null }

        /**
         * The account a non-cash [tip] came in on. Without it the server books the tip on the default account of its
         * method, or refuses the sale when there is none.
         */
        fun tipAccount(tenders: List<Tender>, tip: Tip): String? =
            if (tip.method == "cash") null else tenders.getOrNull(tipped(tenders, tip))?.accountId

        /** Tender methods a tip can be taken in (the server's `PosTipsService.METHODS`). */
        val TIP_METHODS = setOf("cash", "card", "mobile_money", "bank")

        /**
         * [tenders] with a non-cash [tip] taken off its leg (the last leg of the tip's method): the legs then pay
         * the bill exactly. A cash tip stays in the cash handed over and comes off as part of the overpay.
         */
        fun withoutTip(tenders: List<Tender>, tip: Tip?): List<Tender> {
            if (tip == null || tip.method == "cash") return tenders
            val i = tipped(tenders, tip)
            require(i >= 0) { "The tip must be paid with a ${tip.method} payment" }
            val leg = java.math.BigDecimal.valueOf(tenders[i].amount)
            val rest = leg.subtract(java.math.BigDecimal.valueOf(tip.amount))
            require(rest.signum() >= 0) { "The tip is more than the ${tip.method} payment" }
            return tenders.toMutableList().apply {
                if (rest.signum() == 0) removeAt(i) else set(i, tenders[i].copy(amount = rest.toDouble()))
            }
        }

        /**
         * The sale-level `discountReason`: the order discount's own reason, else the first discounted line's (the
         * server refuses a discounted sale without one). Null when nothing is discounted or no reason was given.
         */
        fun saleDiscountReason(
            lines: List<CartEngine.CartLine>,
            transactionDiscountPercent: Double,
            orderReason: String?,
        ): String? {
            if (transactionDiscountPercent <= 0 && lines.none { it.discountPercent > 0 }) return null
            return orderReason?.takeIf { it.isNotBlank() }
                ?: lines.firstOrNull { it.discountPercent > 0 && !it.discountReason.isNullOrBlank() }?.discountReason
        }

    /**
     * Legs that pay exactly [total]: a cash overpay is change and comes off the
     * cash legs (last first); a rounding difference under [minor] goes on the
     * last leg. Legs reduced to nothing are dropped (their cash is in the change).
     */
    internal fun settleExactly(tenders: List<Tender>, total: Double, minor: Double): List<Tender> {
        val exact = java.math.BigDecimal.valueOf(total)
        fun sum(ts: List<Tender>) = ts.fold(java.math.BigDecimal.ZERO) { a, t -> a.add(java.math.BigDecimal.valueOf(t.amount)) }
        val out = tenders.toMutableList()
        var over = sum(out).subtract(exact)
        val tolerance = java.math.BigDecimal.valueOf(minor)
        if (over > tolerance) {
            require(out.any { it.method == "cash" }) { "Only cash can be overpaid — reduce the non-cash amount" }
            for (i in out.indices.reversed()) {
                if (over.signum() <= 0) break
                val t = out[i]
                if (t.method != "cash") continue
                val amount = java.math.BigDecimal.valueOf(t.amount)
                val cut = amount.min(over)
                out[i] = t.copy(amount = amount.subtract(cut).toDouble())
                over = over.subtract(cut)
            }
            require(over <= tolerance) { "Only cash can be overpaid — reduce the non-cash amount" }
        }
        val kept = out.filter { it.amount > 0.0 }.toMutableList()
        // Rounding residue (both signs, under one minor unit): the last leg settles it.
        val residue = sum(kept).subtract(exact)
        if (residue.signum() != 0 && kept.isNotEmpty()) {
            val last = kept.last()
            kept[kept.lastIndex] = last.copy(amount = java.math.BigDecimal.valueOf(last.amount).subtract(residue).toDouble())
        }
        return kept
    }

        /**
         * The lines as they are kept with the sale: what is sent, and what each is booked at. A refund gives that back,
         * and the prices alone do not tell it (add-ons, a tax on top, the order discount).
         */
        fun ownLines(lines: List<CartEngine.CartLine>, transactionDiscountPercent: Double): JsonArray = JsonArray(
            linesToJson(lines).mapIndexed { i, sent ->
                val booked = CartEngine.booked(lines[i], transactionDiscountPercent)
                JsonObject((sent as JsonObject) + mapOf("subtotal" to TillPayment.num(booked.subtotal), "taxAmount" to TillPayment.num(booked.tax)))
            },
        )

        /**
         * The `lines` of a `sale.checkout` payload (the online CheckoutDto lines). Pure, so the wire shape is unit-tested:
         * a discounted line carries its own `discountReason`.
         */
        fun linesToJson(lines: List<CartEngine.CartLine>): JsonArray = buildJsonArray {
            lines.forEach { l ->
                add(buildJsonObject {
                    l.menuItemId?.let { put("menuItemId", it) }
                    l.productId?.let { put("productId", it) }
                    put("description", l.name)
                    put("quantity", l.quantity)
                    // The server re-resolves modifier/accompaniment prices from its
                    // own DB (anti-tamper), so we send the UN-baked base price and
                    // the selections — never the folded unit price.
                    put("unitPrice", l.baseUnitPrice)
                    if (l.discountPercent > 0) put("discountPercent", l.discountPercent)
                    if (l.discountPercent > 0) l.discountReason?.takeIf { it.isNotBlank() }?.let { put("discountReason", it) }
                    // A menu line's variant is a MenuItemVariant; a product line's a ProductVariant (ADR-S058).
                    l.variantId?.let { put("variantId", it) }
                    l.productVariantName?.let { put("variantName", it) }
                    // The server prices from its catalog and sells in the product's sales unit; the device states
                    // what it rang up so the op keeps a record of it (owner decision 1).
                    l.uomId?.let { put("uomId", it) }
                    l.taxId?.let { put("taxId", it) }
                    if (l.accompaniments.isNotEmpty()) {
                        put("accompanimentOptionIds", buildJsonArray {
                            l.accompaniments.forEach { add(JsonPrimitive(it.optionId)) }
                        })
                    }
                    if (l.modifiers.isNotEmpty()) {
                        put("modifiers", buildJsonArray {
                            l.modifiers.forEach { m ->
                                add(buildJsonObject {
                                    put("modifierId", m.modifierId)
                                    put("name", m.name)
                                    put("priceDelta", m.priceDelta)
                                })
                            }
                        })
                    }
                    l.note?.let { put("note", it) }
                    if (l.taxInclusive) put("taxInclusive", true)
                })
            }
        }
    }
}
