package com.poscafe.pos.ui.screens.report

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.dao.CashSessionDao
import com.poscafe.pos.data.local.dao.RegisterDao
import com.poscafe.pos.data.local.dao.SaleDao
import com.poscafe.pos.data.local.entity.LocalCashSessionEntity
import com.poscafe.pos.data.repo.AuthRepository
import com.poscafe.pos.data.repo.CashSessionRepository
import com.poscafe.pos.data.repo.PosReport
import com.poscafe.pos.data.repo.TillCurrencyEngine
import com.poscafe.pos.ui.components.Money
import com.poscafe.pos.ui.screens.allowed
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject

/**
 * POS report: sales records, overview, items, item groups, shifts and cash flow over a period, from the till's own
 * database (works offline; covers what this device sold). Maths lives in [PosReport].
 */
@HiltViewModel
class PosReportViewModel @Inject constructor(
    private val source: PosReportSource,
    private val saleDao: SaleDao,
    private val cashDao: CashSessionDao,
    private val registerDao: RegisterDao,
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

    /** The period picked, as the chips and the comparison read it ([ReportWindow], shared with the summary). */
    private val window: ReportWindow get() = ReportWindow(period, preset, filter.from, filter.to, compare)

    /** Label of the fourth chip: the quick pick or dates in use, else "Custom". */
    val customLabel: String get() = window.customLabel

    /** How the KPI changes read: "vs yesterday", "vs last week", ... */
    val compareLabel: String get() = window.compareLabel

    fun choosePeriod(p: Period) {
        // Custom has no days of its own: the screen opens the quick picks.
        ReportWindow.of(p, LocalDate.now(zone))?.let(::apply)
    }

    fun choosePreset(p: Preset) = apply(ReportWindow.of(p, LocalDate.now(zone)))

    fun setRange(from: LocalDate, to: LocalDate) = apply(ReportWindow.range(from, to))

    private fun apply(w: ReportWindow) {
        period = w.period
        preset = w.preset
        compare = w.compare
        // A shift picked for another period may not exist in this one.
        filter = filter.copy(from = w.from, to = w.to, sessionId = null)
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
            val data = source.load(start, end, prevStart)
            val lookups = data.lookups

            val built = data.build(f, zone)
            result = built
            previous = data.build(prev, zone)

            val unfiltered = data.build(f.copy(sessionId = null, cashierId = null, method = null, orderType = null, group = null), zone)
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

    private fun shiftLabel(s: LocalCashSessionEntity, register: String?, cashier: String): String =
        "${register ?: "Register"} · $cashier · ${SHIFT_TIME.format(Instant.ofEpochMilli(s.openedAt).atZone(zone))}"

    /** Flat CSV of every section, for the share sheet. */
    fun csv(): String {
        val r = result ?: return ""
        val sb = StringBuilder("Section,Label,Count,Qty,Amount\n")
        fun row(section: String, label: String, count: Any = "", qty: Any = "", amount: Any = "") =
            sb.append(section).append(',').append(esc(label)).append(',').append(count).append(',').append(qty).append(',').append(amount).append('\n')
        row("Period", "${filter.from} to ${filter.to}")
        row("Summary", "Sales", r.count, r.itemsSold, r.gross)
        row("Summary", "Refunds", r.refundCount + r.voidCount, "", r.refunds)
        row("Summary", "Net sales", "", "", r.net)
        row("Summary", "Tax", "", "", r.netTax)
        row("Summary", "Cost of goods", "", "", r.netCogs)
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
        r.cash.others.forEach { o ->
            row("Cash flow", "Cash sales in ${o.currency}, net of change", "", "", o.sales.toPlainString())
            row("Cash flow", "Pay-ins in ${o.currency}", "", "", o.payIns.toPlainString())
            row("Cash flow", "Pay-outs in ${o.currency}", "", "", o.payOuts.negate().toPlainString())
            row("Cash flow", "Adjustments in ${o.currency}", "", "", o.adjustments.toPlainString())
        }
        shifts.forEach { s ->
            row("Shift", "${s.register} · ${s.cashier}", s.z?.salesCount ?: "", "", s.z?.salesTotal ?: "")
            s.z?.let { z ->
                row("Shift", "  expected cash", "", "", z.expectedCash)
                z.counted?.let { row("Shift", "  counted", "", "", it) }
                z.variance?.let { row("Shift", "  variance", "", "", it) }
                z.others.forEach { d ->
                    row("Shift", "  expected ${d.currency}", "", "", d.expected.toPlainString())
                    d.counted?.let { row("Shift", "  counted ${d.currency}", "", "", it.toPlainString()) }
                    d.difference?.let { row("Shift", "  variance ${d.currency}", "", "", it.toPlainString()) }
                }
            }
        }
        return sb.toString()
    }

    private fun esc(s: String) = if (s.any { it == ',' || it == '"' || it == '\n' }) "\"${s.replace("\"", "\"\"")}\"" else s

    companion object {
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
                // ADR-S106: each drawer of another currency is counted for itself
                if (z != null && s.session.status != "open") z.others.forEach { d ->
                    val diff = d.difference?.takeIf { it.signum() != 0 } ?: return@forEach
                    add(
                        Attention(
                            "${s.register} closed ${TillCurrencyEngine.text(diff.abs(), d.currency)} ${if (diff.signum() < 0) "short" else "over"}",
                            "${s.cashier} · counted ${d.counted?.let { TillCurrencyEngine.text(it, d.currency) }}, expected ${TillCurrencyEngine.text(d.expected, d.currency)}",
                            severe = diff.signum() < 0, target = AttentionTarget.Shifts,
                        ),
                    )
                }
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
