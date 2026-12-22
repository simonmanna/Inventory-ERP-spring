package com.poscafe.pos.ui.screens.report

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.poscafe.pos.data.local.dao.ExpenseDao
import com.poscafe.pos.data.repo.PosReport
import com.poscafe.pos.data.repo.PosSummary
import com.poscafe.pos.ui.screens.report.PosReportViewModel.Option
import com.poscafe.pos.ui.screens.report.PosReportViewModel.Period
import com.poscafe.pos.ui.screens.report.PosReportViewModel.Preset
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import javax.inject.Inject

/**
 * The Summary screen (dashboard tile and POS sidebar "Summary"): sales, expenses, and sales against the cost of the
 * goods sold over a period, filtered by cashier and payment method. It reads the till's own records through
 * [PosReportSource], so it works offline and agrees with the POS report.
 */
@HiltViewModel
class SummaryViewModel @Inject constructor(
    private val source: PosReportSource,
    private val expenseDao: ExpenseDao,
) : ViewModel() {

    /** The cashiers and payment methods seen in the period, in sales or expenses. */
    data class Options(val cashiers: List<Option> = emptyList(), val methods: List<Option> = emptyList())

    val zone: ZoneId = ZoneId.systemDefault()

    internal var window by mutableStateOf(ReportWindow.of(Period.Today, LocalDate.now(zone))!!); private set
    var cashierId by mutableStateOf<String?>(null); private set
    var method by mutableStateOf<String?>(null); private set
    var now by mutableStateOf<PosSummary.Figures?>(null); private set

    /** The same filters over the comparison window; null while loading. */
    var before by mutableStateOf<PosSummary.Figures?>(null); private set

    /** Sales per hour around the trading hours of one day, else per day. */
    var trend by mutableStateOf<List<Double>>(emptyList()); private set
    var options by mutableStateOf(Options()); private set
    var loading by mutableStateOf(true); private set

    private var job: Job? = null

    init { load() }

    fun choosePeriod(p: Period) {
        // Custom has no days of its own: the screen opens the quick picks.
        ReportWindow.of(p, LocalDate.now(zone))?.let { window = it; load() }
    }

    fun choosePreset(p: Preset) {
        window = ReportWindow.of(p, LocalDate.now(zone))
        load()
    }

    fun setRange(from: LocalDate, to: LocalDate) {
        window = ReportWindow.range(from, to)
        load()
    }

    fun filter(cashier: String?, paidBy: String?) {
        cashierId = cashier
        method = paidBy
        load()
    }

    fun load() {
        job?.cancel()
        job = viewModelScope.launch {
            loading = true
            val w = window
            val (prevFrom, prevTo) = w.previous
            fun startOf(d: LocalDate) = d.atStartOfDay(zone).toInstant().toEpochMilli()
            val start = startOf(w.from)
            val end = startOf(w.to.plusDays(1))
            val prevStart = startOf(prevFrom)
            val prevEnd = startOf(prevTo.plusDays(1))

            val data = source.load(start, end, prevStart)
            val filter = PosReport.Filter(w.from, w.to, cashierId = cashierId, method = method)
            val result = data.build(filter, zone)
            val earlier = data.build(filter.copy(from = prevFrom, to = prevTo), zone)
            val rows = expenseDao.between(minOf(prevStart, start), end)
            now = PosSummary.figures(result, PosSummary.expenses(rows, start, end, cashierId, method))
            before = PosSummary.figures(earlier, PosSummary.expenses(rows, prevStart, prevEnd, cashierId, method))
            trend = series(result, w.from == w.to, { it.amount }, { it.amount })

            // Filter choices come from the whole period, so picking one never hides the others.
            val everyone = data.build(filter.copy(cashierId = null, method = null), zone)
            val spent = rows.filter { it.occurredAt in start until end }
            options = Options(
                cashiers = (everyone.byCashier.map { Option(it.key, it.label) } +
                    spent.mapNotNull { it.actorUserId }.map { Option(it, data.lookups.cashierName(it)) })
                    .distinctBy { it.id }
                    .sortedBy { it.label.lowercase() },
                methods = (everyone.byMethod.map { it.key } + spent.map { it.paymentMethod })
                    .distinct()
                    .map { Option(it, PosReport.methodLabel(it)) },
            )
            loading = false
        }
    }

    /** The summary as CSV for the share sheet. */
    fun csv(): String {
        val f = now ?: return ""
        val cashier = cashierId?.let { id -> options.cashiers.firstOrNull { it.id == id }?.label ?: id }
        return summaryCsv(window, cashier, method?.let(PosReport::methodLabel), f)
    }
}

/** One row per figure: period, filters, sales, expenses by category, sales against cost, and the bottom line. */
internal fun summaryCsv(w: ReportWindow, cashier: String?, method: String?, f: PosSummary.Figures): String {
    val sb = StringBuilder("Section,Label,Amount\n")
    fun esc(s: String) = if (s.any { it == ',' || it == '"' || it == '\n' }) "\"${s.replace("\"", "\"\"")}\"" else s
    fun row(section: String, label: String, amount: String = "") {
        sb.append(esc(section)).append(',').append(esc(label)).append(',').append(amount).append('\n')
    }
    fun num(v: Double) = "%.2f".format(Locale.ROOT, v)
    row("Period", "${w.from} to ${w.to}")
    cashier?.let { row("Filter", "Cashier: $it") }
    method?.let { row("Filter", "Paid by: $it") }
    row("Sales", "Sales incl. tax", num(f.sales))
    row("Sales", "Receipts", f.receipts.toString())
    row("Sales", "Average sale", num(f.avgSale))
    row("Sales", "Tax", num(f.tax))
    row("Sales", "Refunds", num(f.refunds))
    row("Expenses", "Total", num(f.expenses.total))
    f.expenses.categories.forEach { row("Expenses", it.name, num(it.amount)) }
    row("Sales vs cost of goods", "Sales excl. tax", num(f.salesExTax))
    row("Sales vs cost of goods", "Cost of goods", num(f.cogs))
    row("Sales vs cost of goods", "Gross profit", num(f.grossProfit))
    row("Sales vs cost of goods", "Margin %", f.margin?.let { "%.1f".format(Locale.ROOT, it) } ?: "")
    row("Bottom line", "Profit after expenses", num(f.afterExpenses))
    return sb.toString()
}
