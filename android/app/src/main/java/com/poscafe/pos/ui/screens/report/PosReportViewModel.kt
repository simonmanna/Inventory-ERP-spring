package com.poscafe.pos.ui.screens.report

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.dao.CashSessionDao
import com.poscafe.pos.data.local.dao.CustomerDao
import com.poscafe.pos.data.local.dao.MenuDao
import com.poscafe.pos.data.local.dao.OpQueueDao
import com.poscafe.pos.data.local.dao.ProductDao
import com.poscafe.pos.data.local.dao.RefundDao
import com.poscafe.pos.data.local.dao.RegisterDao
import com.poscafe.pos.data.local.dao.SaleDao
import com.poscafe.pos.data.local.dao.StaffDao
import com.poscafe.pos.data.local.entity.LocalCashSessionEntity
import com.poscafe.pos.data.repo.AuthRepository
import com.poscafe.pos.data.repo.CashSessionRepository
import com.poscafe.pos.data.repo.PosReport
import com.poscafe.pos.ui.components.Money
import com.poscafe.pos.ui.screens.allowed
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.time.temporal.WeekFields
import java.util.Locale
import javax.inject.Inject

/**
 * POS report: sales records, overview, items, item groups, shifts and cash flow over a period, from the till's own
 * database (works offline; covers what this device sold). Maths lives in [PosReport].
 */
@HiltViewModel
class PosReportViewModel @Inject constructor(
    private val saleDao: SaleDao,
    private val refundDao: RefundDao,
    private val cashDao: CashSessionDao,
    private val menuDao: MenuDao,
    private val productDao: ProductDao,
    private val staffDao: StaffDao,
    private val registerDao: RegisterDao,
    private val customerDao: CustomerDao,
    private val opQueueDao: OpQueueDao,
    private val sessions: CashSessionRepository,
    private val config: DeviceConfig,
    private val auth: AuthRepository,
) : ViewModel() {

    /** The four period chips of the report (owner's mock-up 2026-12-21); Custom opens quick picks and dates. */
    enum class Period(val label: String) { Today("Today"), Week("This Week"), Month("This Month"), Custom("Custom") }

    /** Quick picks under Custom. */
    enum class Preset(val label: String) {
        Yesterday("Yesterday"), Last7("Last 7 days"), Last30("Last 30 days"), LastMonth("Last month")
    }

    data class Option(val id: String, val label: String)

    data class Options(
        val shifts: List<Option> = emptyList(),
        val cashiers: List<Option> = emptyList(),
        val methods: List<Option> = emptyList(),
        val orderTypes: List<Option> = emptyList(),
        val groups: List<Option> = emptyList(),
    )

    data class ShiftRow(
        val session: LocalCashSessionEntity,
        val register: String,
        val cashier: String,
        val z: CashSessionRepository.LocalZReport?,
        val byMethod: List<PosReport.Bucket>,
    )

    /** Where an alert under the bell leads. */
    enum class AttentionTarget { Pending, Failed, Refunds, Shifts }

    /** Something in the period a manager should look at (the bell's badge counts them). */
    data class Attention(val title: String, val detail: String, val severe: Boolean, val target: AttentionTarget)

    val zone: ZoneId = ZoneId.systemDefault()
    val standalone: Boolean get() = config.standalone

    /** Company settings sit behind organization:update, as on the dashboard. */
    val canOpenSettings: Boolean get() = allowed(auth.current?.permissions.orEmpty(), setOf("organization:update"))

    var period by mutableStateOf(Period.Today); private set
    var preset by mutableStateOf<Preset?>(null); private set
    var compare by mutableStateOf(PosReport.Compare.Day); private set
    var filter by mutableStateOf(PosReport.Filter(LocalDate.now(zone), LocalDate.now(zone))); private set
    var result by mutableStateOf<PosReport.Result?>(null); private set
    /** Same filters over the comparison window ([PosReport.previousWindow]); null while loading. */
    var previous by mutableStateOf<PosReport.Result?>(null); private set
    var shifts by mutableStateOf<List<ShiftRow>>(emptyList()); private set
    var options by mutableStateOf(Options()); private set
    var attention by mutableStateOf<List<Attention>>(emptyList()); private set
    var loading by mutableStateOf(true); private set

    private var job: Job? = null

    init { load() }

    /** Label of the fourth chip: the quick pick or dates in use, else "Custom". */
    val customLabel: String
        get() = when {
            period != Period.Custom -> Period.Custom.label
            preset != null -> preset!!.label
            filter.from == filter.to -> filter.from.format(SHORT_DAY)
            else -> "${filter.from.format(SHORT_DAY)} – ${filter.to.format(SHORT_DAY)}"
        }

    /** How the KPI changes read: "vs yesterday", "vs last week", ... */
    val compareLabel: String
        get() = when (compare) {
            PosReport.Compare.Day -> if (period == Period.Today) "vs yesterday" else "vs the day before"
            PosReport.Compare.Week -> "vs last week"
            PosReport.Compare.Month -> if (period == Period.Month) "vs last month" else "vs the month before"
            PosReport.Compare.Span -> "vs previous ${ChronoUnit.DAYS.between(filter.from, filter.to) + 1} days"
        }

    fun choosePeriod(p: Period) {
        if (p == Period.Custom) return // the screen opens the quick picks
        val today = LocalDate.now(zone)
        val from = when (p) {
            Period.Today -> today
            // The week starts on the device's first day of the week (Monday in most of the world).
            Period.Week -> today.with(TemporalAdjusters.previousOrSame(WeekFields.of(Locale.getDefault()).firstDayOfWeek))
            else -> today.withDayOfMonth(1)
        }
        apply(p, null, from, today, if (p == Period.Today) PosReport.Compare.Day else if (p == Period.Week) PosReport.Compare.Week else PosReport.Compare.Month)
    }

    fun choosePreset(p: Preset) {
        val today = LocalDate.now(zone)
        when (p) {
            Preset.Yesterday -> apply(Period.Custom, p, today.minusDays(1), today.minusDays(1), PosReport.Compare.Day)
            Preset.Last7 -> apply(Period.Custom, p, today.minusDays(6), today, PosReport.Compare.Span)
            Preset.Last30 -> apply(Period.Custom, p, today.minusDays(29), today, PosReport.Compare.Span)
            Preset.LastMonth -> today.minusMonths(1).let { m ->
                apply(Period.Custom, p, m.withDayOfMonth(1), m.withDayOfMonth(m.lengthOfMonth()), PosReport.Compare.Month)
            }
        }
    }

    fun setRange(from: LocalDate, to: LocalDate) =
        apply(Period.Custom, null, minOf(from, to), maxOf(from, to), PosReport.Compare.Span)

    private fun apply(p: Period, quick: Preset?, from: LocalDate, to: LocalDate, cmp: PosReport.Compare) {
        period = p
        preset = quick
        compare = cmp
        // A shift picked for another period may not exist in this one.
        filter = filter.copy(from = from, to = to, sessionId = null)
        load()
    }

    fun update(f: PosReport.Filter) { filter = f; load() }

    fun clearFilters() = update(filter.copy(sessionId = null, cashierId = null, method = null, orderType = null, group = null))

    fun load() {
        job?.cancel()
        job = viewModelScope.launch {
            loading = true
            val f = filter
            val start = f.from.atStartOfDay(zone).toInstant().toEpochMilli()
            val end = f.to.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val (prevFrom, prevTo) = PosReport.previousWindow(f.from, f.to, compare)
            val prev = f.copy(from = prevFrom, to = prevTo)
            val prevStart = prev.from.atStartOfDay(zone).toInstant().toEpochMilli()
            // Sales back to 60 days before the window too: refunds in the window may hit them.
            val salesFrom = minOf(prevStart, start - 60L * 86_400_000)

            val lookups = lookups(salesFrom, end)
            val sales = saleDao.between(salesFrom, end)
            // Refunds up to now: a refund given after the period still marks its receipt as refunded.
            val refunds = refundDao.between(prevStart, maxOf(end, System.currentTimeMillis() + 1))
            val moves = cashDao.movementsSince(prevStart).filter { it.occurredAt < end }

            val built = PosReport.build(sales, refunds, moves, f, zone, lookups)
            result = built
            previous = PosReport.build(sales, refunds, moves, prev, zone, lookups)

            val unfiltered = PosReport.build(sales, refunds, moves, f.copy(sessionId = null, cashierId = null, method = null, orderType = null, group = null), zone, lookups)
            val registers = registerDao.all().associateBy { it.id }
            val sessionRows = cashDao.overlapping(start, end)
            options = Options(
                shifts = sessionRows.map { Option(it.id, shiftLabel(it, registers[it.cashRegisterId]?.name, lookups.cashierName(it.actorUserId))) },
                cashiers = unfiltered.byCashier.map { Option(it.key, it.label) },
                methods = unfiltered.byMethod.map { Option(it.key, it.label) },
                orderTypes = unfiltered.byOrderType.map { Option(it.key, it.label) },
                groups = unfiltered.groups.map { Option(it.name, it.name) },
            )
            shifts = sessionRows
                .filter { (f.sessionId == null || it.id == f.sessionId) && (f.cashierId == null || it.actorUserId == f.cashierId) }
                .map { s ->
                    val shiftSales = saleDao.forSession(s.id).map { PosReport.toSale(it, lookups) }
                    ShiftRow(
                        session = s,
                        register = registers[s.cashRegisterId]?.let { it.name ?: it.code } ?: "Register",
                        cashier = lookups.cashierName(s.actorUserId),
                        z = sessions.zReport(s.id),
                        byMethod = shiftSales.flatMap { it.tenders }.groupBy { it.method }
                            .map { (m, t) -> PosReport.Bucket(m, PosReport.methodLabel(m), t.size, 0.0, t.sumOf { it.amount }) }
                            .sortedByDescending { it.amount },
                    )
                }
            attention = attentionFor(built, shifts, f.from, standalone, zone)
            loading = false
        }
    }

    private suspend fun lookups(from: Long, until: Long): PosReport.Lookups {
        val staff = staffDao.all().associate { it.id to listOfNotNull(it.firstName, it.lastName).joinToString(" ").ifBlank { it.email } }
        val menuCategories = menuDao.allCategoriesIncludingInactive().first().associate { it.id to it.name }
        val menuItems = menuDao.allItemsIncludingUnavailable().first().associateBy { it.id }
        val menuCost = menuDao.allLocalMeta().first().associate { it.menuItemId to (it.costMajor ?: 0.0) }
        val products = productDao.all().first().associateBy { it.id }
        // The customer is not a column of the sale: its checkout op (kept for good) carries the partner id.
        val customers = customerDao.all().first().associate { it.id to it.name }
        val partnerBySale = opQueueDao.saleCheckouts(from, until).mapNotNull { op ->
            runCatching { json.parseToJsonElement(op.payloadJson).jsonObject["partnerId"]?.jsonPrimitive?.content }
                .getOrNull()?.takeIf { it.isNotBlank() && it != "null" }?.let { op.opId to it }
        }.toMap()
        // Menu and product categories often share a name in different case ("PASTRIES" / "Pastries"):
        // one group, shown in its mixed-case spelling when there is one.
        val spelling = (menuCategories.values + products.values.mapNotNull { it.categoryName })
            .groupBy { it.trim().lowercase() }
            .mapValues { (_, names) -> names.firstOrNull { n -> n != n.uppercase() } ?: names.first() }
        fun group(name: String?) = name?.takeIf { it.isNotBlank() }?.let { spelling[it.trim().lowercase()] ?: it.trim() }
        return PosReport.Lookups(
            cashierName = { id -> staff[id] ?: "Unknown" },
            groupOf = { menuId, productId ->
                group(productId?.let { products[it]?.categoryName })
                    ?: group(menuId?.let { id -> menuItems[id]?.categoryId?.let(menuCategories::get) })
                    ?: "Other"
            },
            unitCostOf = { menuId, productId ->
                productId?.let { products[it]?.costPrice } ?: menuId?.let(menuCost::get) ?: 0.0
            },
            // A customer not (yet) on this till still is a customer, not a walk-in.
            customerOf = { saleId -> partnerBySale[saleId]?.let { customers[it]?.takeIf(String::isNotBlank) ?: "Account customer" } },
        )
    }

    private fun shiftLabel(s: LocalCashSessionEntity, register: String?, cashier: String): String =
        "${register ?: "Register"} · $cashier · ${SHIFT_TIME.format(Instant.ofEpochMilli(s.openedAt).atZone(zone))}"

    /** Flat CSV of every section, for the share sheet. */
    fun csv(): String {
        val r = result ?: return ""
        val sb = StringBuilder("Section,Label,Count,Qty,Amount\n")
        fun row(section: String, label: String, count: Any = "", qty: Any = "", amount: Any = "") =
            sb.append(section).append(',').append(esc(label)).append(',').append(count).append(',').append(qty).append(',').append(amount).append('\n')
        row("Period", "${filter.from} to ${filter.to}")
        row("Summary", "Gross sales", r.count, r.itemsSold, r.gross)
        row("Summary", "Refunds", r.refundCount + r.voidCount, "", r.refunds)
        row("Summary", "Net sales", "", "", r.net)
        row("Summary", "Tax", "", "", r.tax)
        row("Summary", "Cost of goods", "", "", r.cogs)
        row("Summary", "Gross profit", "", "", r.profit)
        r.byMethod.forEach { row("Payment", it.label, it.count, "", it.amount) }
        r.byCashier.forEach { row("Cashier", it.label, it.count, it.qty, it.amount) }
        r.byOrderType.forEach { row("Order type", it.label, it.count, it.qty, it.amount) }
        r.byDay.forEach { row("Day", it.date.toString(), it.count, "", it.amount) }
        r.byHour.filter { it.count > 0 }.forEach { row("Hour", it.label + ":00", it.count, "", it.amount) }
        r.groups.forEach { row("Item group", it.name, "", it.qty, it.amount) }
        r.items.forEach { row("Item", it.name, it.receipts, it.qty, it.amount) }
        r.sales.forEach { s ->
            val at = s.at.atZone(zone).format(RECEIPT_TIME)
            row("Receipt", "${s.number} · $at · ${s.customer ?: "Walk-in customer"} · ${s.status(standalone).label}", 1, s.itemCount, s.total)
        }
        row("Cash flow", "Cash sales", "", "", r.cash.cashSales)
        row("Cash flow", "Cash refunds", "", "", -r.cash.cashRefunds)
        row("Cash flow", "Pay-ins", "", "", r.cash.payIns)
        row("Cash flow", "Pay-outs", "", "", -r.cash.payOuts)
        row("Cash flow", "Adjustments", "", "", r.cash.adjustments)
        shifts.forEach { s ->
            row("Shift", "${s.register} · ${s.cashier}", s.z?.salesCount ?: "", "", s.z?.salesTotal ?: "")
            s.z?.let { z ->
                row("Shift", "  expected cash", "", "", z.expectedCash)
                z.counted?.let { row("Shift", "  counted", "", "", it) }
                z.variance?.let { row("Shift", "  variance", "", "", it) }
            }
        }
        return sb.toString()
    }

    private fun esc(s: String) = if (s.any { it == ',' || it == '"' || it == '\n' }) "\"${s.replace("\"", "\"\"")}\"" else s

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private val SHIFT_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM HH:mm")
        private val SHORT_DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM")
        private val RECEIPT_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

        /**
         * The bell's alerts for one report: receipts waiting to sync or rejected, refunds and voids, cash that did
         * not count up at a shift close, and shifts left open since an earlier day.
         */
        internal fun attentionFor(
            r: PosReport.Result,
            shifts: List<ShiftRow>,
            from: LocalDate,
            standalone: Boolean,
            zone: ZoneId,
        ): List<Attention> = buildList {
            fun plural(n: Int, word: String) = "$n $word${if (n == 1) "" else "s"}"
            if (!standalone) {
                val failed = r.sales.filter { it.status() == PosReport.SaleStatus.Failed }
                if (failed.isNotEmpty()) add(
                    Attention(
                        "${plural(failed.size, "receipt")} rejected by the server",
                        "${Money.format(failed.sumOf { it.total })} not in the back office. Open Sync to retry or discard.",
                        severe = true, target = AttentionTarget.Failed,
                    ),
                )
                val pending = r.sales.filter { it.status() == PosReport.SaleStatus.Pending }
                if (pending.isNotEmpty()) add(
                    Attention(
                        "${plural(pending.size, "receipt")} waiting to sync",
                        "${Money.format(pending.sumOf { it.total })} sold offline; it reaches the back office at the next sync.",
                        severe = false, target = AttentionTarget.Pending,
                    ),
                )
            }
            if (r.refundCount + r.voidCount > 0) add(
                Attention(
                    listOfNotNull(
                        r.refundCount.takeIf { it > 0 }?.let { plural(it, "refund") },
                        r.voidCount.takeIf { it > 0 }?.let { plural(it, "void") },
                    ).joinToString(" and ") + " · ${Money.format(r.refunds)}",
                    "Money given back in this period.",
                    severe = r.voidCount > 0, target = AttentionTarget.Refunds,
                ),
            )
            shifts.forEach { s ->
                val z = s.z
                val v = z?.variance
                if (z != null && s.session.status != "open" && v != null && kotlin.math.abs(v) >= Money.minor) add(
                    Attention(
                        "${s.register} closed ${Money.format(kotlin.math.abs(v))} ${if (v < 0) "short" else "over"}",
                        "${s.cashier} · counted ${z.counted?.let(Money::format) ?: "—"}, expected ${Money.format(z.expectedCash)}",
                        severe = v < 0, target = AttentionTarget.Shifts,
                    ),
                )
                val opened = Instant.ofEpochMilli(s.session.openedAt).atZone(zone).toLocalDate()
                if (s.session.status == "open" && opened.isBefore(LocalDate.now(zone)) && !opened.isBefore(from.minusDays(31))) add(
                    Attention(
                        "${s.register} open since ${opened.format(SHORT_DAY)}",
                        "${s.cashier}'s shift was never closed; close it to count the drawer.",
                        severe = false, target = AttentionTarget.Shifts,
                    ),
                )
            }
        }
    }
}
