package com.poscafe.pos.data.repo

import com.poscafe.pos.data.local.entity.LocalCashMovementEntity
import com.poscafe.pos.data.local.entity.LocalRefundEntity
import com.poscafe.pos.data.local.entity.LocalSaleEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * POS report maths, kept free of Android so it is unit-tested on the JVM. The view model loads
 * rows from Room, resolves names/groups/costs into [Lookups], and hands everything here.
 *
 * Line amounts are allocated from the sale total (pro rata to each line's own price), so items,
 * groups and payment methods always add up to the same net sales figure as the receipts —
 * tax, order discounts and accompaniment prices included.
 */
object PosReport {

    /** What the user narrowed the report to; null = everything. Dates are inclusive. */
    data class Filter(
        val from: LocalDate,
        val to: LocalDate,
        val sessionId: String? = null,
        val cashierId: String? = null,
        val method: String? = null,
        val orderType: String? = null,
        val group: String? = null,
    ) {
        val activeCount: Int get() = listOfNotNull(sessionId, cashierId, method, orderType, group).size
    }

    /** Name/group/cost resolution done by the caller (Room lookups). */
    class Lookups(
        val cashierName: (String) -> String,
        val groupOf: (menuItemId: String?, productId: String?) -> String,
        val unitCostOf: (menuItemId: String?, productId: String?) -> Double,
        /** The customer a sale was rung up for (its checkout op's partner), null for a walk-in. */
        val customerOf: (saleId: String) -> String? = { null },
        /** The company's currency; money in any other has its own drawer (ADR-S106). */
        val baseCurrency: String = "",
    )

    data class Tender(val method: String, val amount: Double)

    /** A refund or void recorded against a sale, on any date. */
    data class RefundInfo(val type: String, val amount: Double, val reason: String?, val at: Instant)

    /** What a receipt shows on its pill. Refunds and voids win over the sync state. */
    enum class SaleStatus(val label: String) {
        Paid("Paid"),
        Pending("Pending sync"),
        Failed("Sync failed"),
        PartRefunded("Part refund"),
        Refunded("Refunded"),
        Voided("Voided"),
    }

    /** How a period is compared: the same span one day, week or month back, or the equal span just before. */
    enum class Compare { Day, Week, Month, Span }

    data class Line(
        val name: String,
        val menuItemId: String?,
        val productId: String?,
        val group: String,
        val qty: Double,
        /** Share of the sale total (tax and order discount included). */
        val amount: Double,
        val lineDiscount: Double,
        val cost: Double,
    )

    data class Sale(
        val id: String,
        val number: String,
        val at: Instant,
        val cashierId: String,
        val sessionId: String?,
        val orderType: String,
        val total: Double,
        val tax: Double,
        val tenders: List<Tender>,
        val lines: List<Line>,
        val synced: Boolean,
        /** The server rejected it (sync failed); see [syncNote]. */
        val failed: Boolean = false,
        val syncNote: String? = null,
        /** Customer name, null for a walk-in. */
        val customer: String? = null,
        val cashier: String = "",
        val tableId: String? = null,
        /** Refunds and voids against this sale, whenever they happened (filled in by [build]). */
        val refundRows: List<RefundInfo> = emptyList(),
        /**
         * ADR-S106: the cash this sale left in the drawers by currency, change taken off, when another currency was part
         * of it; null when it was paid in the company's only (its cash is then its cash payments).
         */
        val drawers: Map<String, BigDecimal>? = null,
    ) {
        /** The cash of the company's [base] currency it left in the drawer. */
        fun ownCash(base: String): Double =
            if (drawers != null) drawers[base]?.toDouble() ?: 0.0 else tenders.filter { it.method == "cash" }.sumOf { it.amount }
        val primaryMethod: String get() = tenders.maxByOrNull { it.amount }?.method ?: "cash"
        val refunded: Double get() = refundRows.sumOf { it.amount }
        val voided: Boolean get() = refundRows.any { it.type == "void" }
        val itemCount: Double get() = lines.sumOf { it.qty }
        val cost: Double get() = lines.sumOf { it.cost }

        /** The receipt's pill; a standalone till never syncs, so it has no sync states. */
        fun status(standalone: Boolean = false): SaleStatus = when {
            voided -> SaleStatus.Voided
            refunded > 0.0049 && refunded >= total - 0.005 -> SaleStatus.Refunded
            refunded > 0.0049 -> SaleStatus.PartRefunded
            standalone -> SaleStatus.Paid
            failed -> SaleStatus.Failed
            !synced -> SaleStatus.Pending
            else -> SaleStatus.Paid
        }
    }

    data class Bucket(
        val key: String,
        val label: String,
        val count: Int,
        val qty: Double,
        val amount: Double,
        /** Gross profit in the bucket (filled for [Result.byHour]). */
        val profit: Double = 0.0,
    )

    data class ItemRow(
        val name: String,
        val group: String,
        val qty: Double,
        val amount: Double,
        val cost: Double,
        val receipts: Int,
    ) {
        val profit: Double get() = amount - cost
        val margin: Double get() = if (amount > 0) profit / amount * 100 else 0.0
    }

    data class GroupRow(val name: String, val qty: Double, val amount: Double, val cost: Double, val items: List<ItemRow>) {
        val profit: Double get() = amount - cost
    }

    data class DayRow(val date: LocalDate, val count: Int, val amount: Double, val profit: Double = 0.0)

    /** ADR-S106: what the drawers of another currency gained over the period, in that currency. */
    data class CurrencyFlow(
        val currency: String,
        /** Taken for sales, less what was given as change. */
        val sales: BigDecimal,
        val payIns: BigDecimal,
        val payOuts: BigDecimal,
        val adjustments: BigDecimal,
    ) {
        val net: BigDecimal get() = sales.add(payIns).subtract(payOuts).add(adjustments)
    }

    /** The cash of the company's currency; other currencies are in [others]. */
    data class CashFlow(
        val cashSales: Double,
        val cashRefunds: Double,
        val payIns: Double,
        val payOuts: Double,
        val adjustments: Double,
        val movements: List<LocalCashMovementEntity>,
        val others: List<CurrencyFlow> = emptyList(),
    ) {
        /** Cash the drawer gained over the period (excluding opening floats). */
        val net: Double get() = cashSales - cashRefunds + payIns - payOuts + adjustments
    }

    data class Result(
        val sales: List<Sale>,
        val gross: Double,
        val tax: Double,
        val lineDiscounts: Double,
        /**
         * What the refunds and voids given in the period take back, tax included, measured the way the sales are. Under
         * a filter they are the refunds of the sales it keeps, whenever those were rung up, and a payment-method filter
         * takes the method's share of each; a shift filter keeps the refunds given in that shift, as its Z report does.
         */
        val refunds: Double,
        val refundCount: Int,
        val voidCount: Int,
        val itemsSold: Double,
        val cogs: Double,
        val byMethod: List<Bucket>,
        val byCashier: List<Bucket>,
        val byOrderType: List<Bucket>,
        val byHour: List<Bucket>,
        val byDay: List<DayRow>,
        /** [dayOfWeek 0=Mon..6][hour 0..23] → amount. */
        val heat: List<List<Double>>,
        val items: List<ItemRow>,
        val groups: List<GroupRow>,
        val cash: CashFlow,
        val unsynced: Int,
        /** The tax those refunds give back: their share of each sale's tax. */
        val refundTax: Double = 0.0,
        /** The cost of the refunded goods put back on the shelf; wasted or unreturned goods stay a cost. */
        val refundCost: Double = 0.0,
    ) {
        val count: Int get() = sales.size

        /** Net sales: sales less refunds, tax included. */
        val net: Double get() = gross - refunds

        /** Tax on the sales kept. */
        val netTax: Double get() = tax - refundTax

        /** Cost of the goods kept sold: refunded goods put back on the shelf come off, wasted ones stay. */
        val netCogs: Double get() = cogs - refundCost
        val avgTicket: Double get() = if (sales.isEmpty()) 0.0 else gross / sales.size

        /** Gross profit after refunds: net sales less their tax and the cost of the goods kept sold. */
        val profit: Double get() = net - netTax - netCogs
        val itemsPerSale: Double get() = if (sales.isEmpty()) 0.0 else itemsSold / sales.size
    }

    private val json = Json { ignoreUnknownKeys = true }

    /** Parse a stored sale into report facts. Discarded sales never reach the report. */
    fun toSale(e: LocalSaleEntity, lookups: Lookups): Sale {
        val tenders = parse(e.tendersJson).map {
            val o = it.jsonObject
            fun num(key: String) = o[key]?.jsonPrimitive?.doubleOrNull ?: 0.0
            Tender(o["method"]?.jsonPrimitive?.content ?: "cash", num("amount") - num("tip"))
        }
        // Stored legs already settle exactly, but older builds kept the overpay on cash: take it off.
        val change = (tenders.sumOf { it.amount } - e.total).coerceAtLeast(0.0)
        var left = change
        val netTenders = tenders.reversed().map { t ->
            if (t.method != "cash" || left <= 0.0) t
            else minOf(t.amount, left).let { cut -> left -= cut; t.copy(amount = t.amount - cut) }
        }.reversed().filter { it.amount > 0.0049 }

        // price: what the line was sold for; in a sale from before that was kept, by its price alone
        data class Raw(val name: String, val menu: String?, val product: String?, val qty: Double, val discount: Double, val price: Double)
        val raw = parse(e.linesJson).map {
            val o = it.jsonObject
            val qty = o["quantity"]?.jsonPrimitive?.doubleOrNull ?: 1.0
            val unit = o["unitPrice"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            val mods = (o["modifiers"] as? JsonArray)?.sumOf { m ->
                m.jsonObject["priceDelta"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            } ?: 0.0
            val disc = o["discountPercent"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            val list = qty * (unit + mods)
            val booked = o["subtotal"]?.jsonPrimitive?.doubleOrNull?.plus(o["taxAmount"]?.jsonPrimitive?.doubleOrNull ?: 0.0)
            Raw(
                name = o["description"]?.jsonPrimitive?.content ?: "Item",
                menu = o["menuItemId"]?.jsonPrimitive?.content?.takeIf { s -> s.isNotBlank() },
                product = o["productId"]?.jsonPrimitive?.content?.takeIf { s -> s.isNotBlank() },
                qty = qty,
                discount = list * (disc / 100.0),
                price = booked ?: (list * (1 - disc / 100.0)),
            )
        }
        val priced = raw.sumOf { it.price }
        val lines = raw.map { r ->
            val share = if (priced > 0) r.price / priced else 1.0 / raw.size
            Line(
                name = r.name,
                menuItemId = r.menu,
                productId = r.product,
                group = lookups.groupOf(r.menu, r.product),
                qty = r.qty,
                amount = e.total * share,
                lineDiscount = r.discount,
                cost = r.qty * lookups.unitCostOf(r.menu, r.product),
            )
        }
        return Sale(
            id = e.id,
            number = e.finalInvoiceNumber ?: e.provisionalNumber,
            at = Instant.ofEpochMilli(e.occurredAt),
            cashierId = e.actorUserId,
            sessionId = e.cashSessionLocalId,
            orderType = e.orderType,
            total = e.total,
            tax = e.taxAmount,
            tenders = netTenders,
            lines = lines,
            synced = e.syncStatus == "pushed",
            failed = e.syncStatus == "failed",
            syncNote = e.lastError?.takeIf { e.syncStatus == "failed" },
            customer = lookups.customerOf(e.id),
            cashier = lookups.cashierName(e.actorUserId),
            tableId = e.tableId,
            drawers = if (e.changeJson == null && TillPayment.tendersOf(e.tendersJson).none { it.currency != null }) null
                else TillPayment.cashMoves(e.tendersJson, e.changeJson, lookups.baseCurrency),
        )
    }

    /**
     * The window a period is compared with: today with yesterday, this week so far with the same days last week,
     * this month so far with the same days last month (a whole month with the whole month before), anything else
     * with the equal span just before it.
     */
    fun previousWindow(from: LocalDate, to: LocalDate, compare: Compare): Pair<LocalDate, LocalDate> = when (compare) {
        Compare.Day -> from.minusDays(1) to to.minusDays(1)
        Compare.Week -> from.minusWeeks(1) to to.minusWeeks(1)
        Compare.Month -> {
            val endsMonth = to.dayOfMonth == to.lengthOfMonth()
            val prevTo = to.minusMonths(1).let { if (endsMonth) it.withDayOfMonth(it.lengthOfMonth()) else it }
            from.minusMonths(1) to prevTo
        }
        Compare.Span -> {
            val days = java.time.temporal.ChronoUnit.DAYS.between(from, to) + 1
            from.minusDays(days) to from.minusDays(1)
        }
    }

    /** Percentage change, or null when there is nothing to compare with. */
    fun change(now: Double, before: Double): Double? =
        if (kotlin.math.abs(before) < 0.005) null else (now - before) / kotlin.math.abs(before) * 100

    private fun parse(s: String) = runCatching { json.parseToJsonElement(s).jsonArray }.getOrNull() ?: JsonArray(emptyList())

    /** Receipts, takings and profit falling in one hour or day. */
    private data class Slot(val count: Int = 0, val amount: Double = 0.0, val profit: Double = 0.0) {
        fun plus(amount: Double, profit: Double) = Slot(count + 1, this.amount + amount, this.profit + profit)

        /** A refund given in this slot takes its profit back; the takings and receipts stay as rung up. */
        fun less(profit: Double) = copy(profit = this.profit - profit)
    }

    fun build(
        sales: List<LocalSaleEntity>,
        refunds: List<LocalRefundEntity>,
        movements: List<LocalCashMovementEntity>,
        filter: Filter,
        zone: ZoneId,
        lookups: Lookups,
    ): Result {
        val start = filter.from.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = filter.to.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val inRange = { at: Long -> at in start until end }

        // A discarded refund was rejected by the server and given up on: like a discarded sale, it never happened.
        val liveRefunds = refunds.filter { it.syncStatus != "discarded" }
        // Every refund given (the caller passes them up to now) marks its sale, whatever the period.
        val refundsBySale = liveRefunds.groupBy { it.saleLocalId }
        val all = sales.filter { it.syncStatus != "discarded" && inRange(it.occurredAt) }.map { e ->
            val s = toSale(e, lookups)
            refundsBySale[s.id]?.let { rs ->
                s.copy(refundRows = rs.sortedBy { it.occurredAt }.map { RefundInfo(it.type, it.amount, it.reason, Instant.ofEpochMilli(it.occurredAt)) })
            } ?: s
        }
        // Who rang a sale up, how it was paid and what was in it. The shift is checked on its own: a sale belongs to the
        // shift it was rung up in, a refund to the shift it was given in.
        fun matchesSale(s: Sale) =
            (filter.cashierId == null || s.cashierId == filter.cashierId) &&
                (filter.orderType == null || s.orderType == filter.orderType) &&
                (filter.method == null || s.tenders.any { it.method == filter.method }) &&
                (filter.group == null || s.lines.any { it.group == filter.group })
        val picked = all.filter { s -> (filter.sessionId == null || s.sessionId == filter.sessionId) && matchesSale(s) }
        // Item/group filters narrow the lines too, so "Drinks" shows only drink revenue.
        val lineOk = { l: Line -> filter.group == null || l.group == filter.group }

        // Amount attributed to the filter: whole sale, or just its matching lines / method leg.
        fun valueOf(s: Sale): Double = when {
            filter.group != null -> s.lines.filter(lineOk).sumOf { it.amount }
            filter.method != null -> s.tenders.filter { it.method == filter.method }.sumOf { it.amount }
            else -> s.total
        }

        // A refund can hit a sale rung up before the period; look its tenders up among every sale given.
        val saleById = all.associateBy { it.id }
        val entityById = sales.associateBy { it.id }
        val pickedIds = picked.map { it.id }.toSet()
        // Only the drawer's cash refunds use this older rule: the refunds of the sales in view, plus, under a lone shift
        // filter, the refunds given in that shift. Every other refund figure is netted below.
        val drawerRefunds = liveRefunds.filter { r ->
            inRange(r.occurredAt) && (
                filter.activeCount == 0 || r.saleLocalId in pickedIds ||
                    (filter.activeCount == 1 && filter.sessionId != null && r.cashSessionLocalId == filter.sessionId)
                )
        }

        fun buckets(keyOf: (Sale) -> String, labelOf: (String) -> String) = picked.groupBy(keyOf).map { (k, rows) ->
            Bucket(k, labelOf(k), rows.size, rows.sumOf { s -> s.lines.filter(lineOk).sumOf { it.qty } }, rows.sumOf(::valueOf))
        }.sortedByDescending { it.amount }

        val methodTotals = linkedMapOf<String, Pair<Int, Double>>()
        picked.forEach { s ->
            s.tenders.filter { filter.method == null || it.method == filter.method }.forEach { t ->
                val v = if (filter.group != null) t.amount * (valueOf(s) / s.total.coerceAtLeast(0.01)) else t.amount
                val (c, a) = methodTotals[t.method] ?: (0 to 0.0)
                methodTotals[t.method] = (c + 1) to (a + v)
            }
        }

        // Cost attributed like the amount: a payment-method leg carries its share of the sale's cost, so a sale paid
        // half in cash and half by card shows half its cost under Cash.
        fun costOf(s: Sale): Double {
            val cost = s.lines.filter(lineOk).sumOf { it.cost }
            if (filter.group != null || filter.method == null) return cost
            return cost * (valueOf(s) / s.total.coerceAtLeast(0.01)).coerceIn(0.0, 1.0)
        }

        // Gross profit of one sale in this view. Summed over the picked sales, less what the refunds take back (netted
        // below), it is exactly Result.profit.
        fun profitOf(s: Sale): Double {
            val v = valueOf(s)
            return v - s.tax * (v / s.total.coerceAtLeast(0.01)) - costOf(s)
        }

        val heat = List(7) { MutableList(24) { 0.0 } }
        val hours = MutableList(24) { Slot() }
        val days = sortedMapOf<LocalDate, Slot>()
        var d = filter.from
        while (!d.isAfter(filter.to)) { days[d] = Slot(); d = d.plusDays(1) }
        picked.forEach { s ->
            val t = s.at.atZone(zone)
            val v = valueOf(s)
            val p = profitOf(s)
            heat[t.dayOfWeek.value - 1][t.hour] += v
            hours[t.hour] = hours[t.hour].plus(v, p)
            days[t.toLocalDate()] = (days[t.toLocalDate()] ?: Slot()).plus(v, p)
        }

        val itemRows = picked.flatMap { s -> s.lines.filter(lineOk).map { s.id to it } }
            .groupBy { (_, l) -> (l.productId ?: l.menuItemId ?: l.name) }
            .map { (_, rows) ->
                val first = rows.first().second
                ItemRow(
                    name = first.name.substringBefore(" · "),
                    group = first.group,
                    qty = rows.sumOf { it.second.qty },
                    amount = rows.sumOf { it.second.amount },
                    cost = rows.sumOf { it.second.cost },
                    receipts = rows.map { it.first }.distinct().size,
                )
            }
            .sortedByDescending { it.amount }
        val groupRows = itemRows.groupBy { it.group }.map { (g, rows) ->
            GroupRow(g, rows.sumOf { it.qty }, rows.sumOf { it.amount }, rows.sumOf { it.cost }, rows)
        }.sortedByDescending { it.amount }

        // Cash drawer view. Movements belong to shifts, not sales, so only the shift filter applies.
        val moves = movements.filter { inRange(it.occurredAt) && (filter.sessionId == null || it.sessionLocalId == filter.sessionId) }
        val ownMoves = moves.filter { it.currencyCode == null }
        val cashSales = picked.sumOf { it.ownCash(lookups.baseCurrency) }
        // Other currencies, each in its own: what sales and change left in their drawers, and money moved in and out.
        val otherSales = picked.flatMap { s -> s.drawers.orEmpty().filterKeys { it != lookups.baseCurrency }.toList() }
        val others = (otherSales.map { it.first } + moves.mapNotNull { it.currencyCode }).distinct().sorted().map { c ->
            fun moved(type: String) = moves.filter { it.currencyCode == c && it.movementType == type }
                .fold(BigDecimal.ZERO) { a, m -> a.add(BigDecimal.valueOf(m.amount)) }
            CurrencyFlow(
                currency = c,
                sales = otherSales.filter { it.first == c }.fold(BigDecimal.ZERO) { a, s -> a.add(s.second) },
                payIns = moved("pay_in"),
                payOuts = moved("pay_out"),
                adjustments = moved("adjustment"),
            )
        }
        val cashRefunds = drawerRefunds.sumOf { r ->
            r.cashAmount?.let { return@sumOf it } // what went out of the drawer, as it was rounded
            val s = saleById[r.saleLocalId] ?: entityById[r.saleLocalId]?.let { toSale(it, lookups) } ?: return@sumOf 0.0
            val cashShare = s.tenders.filter { it.method == "cash" }.sumOf { it.amount } / s.total.coerceAtLeast(0.01)
            r.amount * cashShare.coerceIn(0.0, 1.0)
        }

        // What a refund takes back of its sale, in this view: its share of the sale's value and tax, and the cost of the
        // goods that went back on the shelf. A partial refund names its lines; a void or full refund takes every line.
        fun refundedCost(r: LocalRefundEntity, s: Sale, share: Double): Double {
            val legs = r.linesJson?.let(::parse) ?: return costOf(s)
            if (legs.isEmpty()) return share * costOf(s)
            val cost = legs.sumOf { el ->
                val o = el as? JsonObject ?: return@sumOf 0.0
                val line = (o["lineIndex"] as? JsonPrimitive)?.intOrNull?.let { s.lines.getOrNull(it) } ?: return@sumOf 0.0
                val qty = (o["quantity"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
                if (!lineOk(line) || line.qty <= 0.0) 0.0 else line.cost * (qty / line.qty).coerceIn(0.0, 1.0)
            }
            if (filter.group != null || filter.method == null) return cost
            return cost * (valueOf(s) / s.total.coerceAtLeast(0.01)).coerceIn(0.0, 1.0)
        }
        // The refunds netted off the sales, the tax and the profit: every refund given in the period whose sale the filter
        // keeps, whenever that sale was rung up, so a cashier's or a method's figures add up to the whole. A shift filter
        // keeps the refunds given in that shift, as the shift's Z report counts them. A refund of a sale no longer on the
        // till counts, amount only, unless a filter needs the sale; a refund of a discarded sale never counts. What a
        // refund takes off the profit lands in the hour and day it was given, so those still add up to Result.profit.
        val saleFilters = listOfNotNull(filter.cashierId, filter.method, filter.orderType, filter.group).size
        var refundTotal = 0.0
        var refundTax = 0.0
        var refundCost = 0.0
        var refundCount = 0
        var voidCount = 0
        liveRefunds.forEach { r ->
            if (!inRange(r.occurredAt)) return@forEach
            if (filter.sessionId != null && r.cashSessionLocalId != filter.sessionId) return@forEach
            val entity = entityById[r.saleLocalId]
            if (entity?.syncStatus == "discarded") return@forEach
            val s = saleById[r.saleLocalId] ?: entity?.let { toSale(it, lookups) }
            val kept = if (s == null) saleFilters == 0 else matchesSale(s)
            if (!kept) return@forEach
            var back = r.amount
            var backTax = 0.0
            var backCost = 0.0
            if (s != null) {
                val total = s.total.coerceAtLeast(0.01)
                val share = (r.amount / total).coerceIn(0.0, 1.0)
                val v = valueOf(s)
                back = share * v
                backTax = share * s.tax * (v / total)
                if ((r.stockDisposition ?: "restock") == "restock") backCost = refundedCost(r, s, share)
            }
            refundTotal += back
            refundTax += backTax
            refundCost += backCost
            if (r.type == "void") voidCount++ else refundCount++
            val t = Instant.ofEpochMilli(r.occurredAt).atZone(zone)
            hours[t.hour] = hours[t.hour].less(back - backTax - backCost)
            days[t.toLocalDate()] = (days[t.toLocalDate()] ?: Slot()).less(back - backTax - backCost)
        }

        val pickedLines = picked.flatMap { s -> s.lines.filter(lineOk) }
        return Result(
            sales = picked.sortedByDescending { it.at },
            gross = picked.sumOf(::valueOf),
            tax = picked.sumOf { s -> s.tax * (valueOf(s) / s.total.coerceAtLeast(0.01)) },
            lineDiscounts = pickedLines.sumOf { it.lineDiscount },
            refunds = refundTotal,
            refundCount = refundCount,
            voidCount = voidCount,
            itemsSold = pickedLines.sumOf { it.qty },
            cogs = picked.sumOf { costOf(it) },
            byMethod = methodTotals.map { (m, ca) -> Bucket(m, methodLabel(m), ca.first, 0.0, ca.second) }.sortedByDescending { it.amount },
            byCashier = buckets({ it.cashierId }, lookups.cashierName),
            byOrderType = buckets({ it.orderType }, ::orderTypeLabel),
            byHour = hours.mapIndexed { h, slot -> Bucket(h.toString(), "%02d".format(h), slot.count, 0.0, slot.amount, slot.profit) },
            byDay = days.map { (date, slot) -> DayRow(date, slot.count, slot.amount, slot.profit) },
            heat = heat,
            items = itemRows,
            groups = groupRows,
            cash = CashFlow(
                cashSales = cashSales,
                cashRefunds = cashRefunds,
                payIns = ownMoves.filter { it.movementType == "pay_in" }.sumOf { it.amount },
                payOuts = ownMoves.filter { it.movementType == "pay_out" }.sumOf { it.amount },
                adjustments = ownMoves.filter { it.movementType == "adjustment" }.sumOf { it.amount },
                movements = moves.sortedByDescending { it.occurredAt },
                others = others,
            ),
            unsynced = picked.count { !it.synced },
            refundTax = refundTax,
            refundCost = refundCost,
        )
    }

    fun methodLabel(method: String): String = when (method) {
        "cash" -> "Cash"
        "card" -> "Card"
        "mobile_money" -> "Mobile money"
        "bank" -> "Bank"
        "store_credit" -> "Store credit"
        SaleRepository.ON_ACCOUNT -> "On account"
        else -> method.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }

    fun orderTypeLabel(type: String): String = when (type) {
        "dine_in" -> "Dine-in"
        "takeaway" -> "Takeaway"
        "delivery" -> "Delivery"
        else -> type.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }
}
