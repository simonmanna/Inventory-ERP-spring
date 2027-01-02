@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)

package com.poscafe.pos.ui.screens.report

import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material.icons.outlined.Assessment
import androidx.compose.material.icons.outlined.Balance
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.IosShare
import androidx.compose.material.icons.outlined.Payments
import androidx.compose.material.icons.outlined.Savings
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.poscafe.pos.data.repo.PosReport
import com.poscafe.pos.data.repo.PosSummary
import com.poscafe.pos.ui.components.Money
import com.poscafe.pos.ui.screens.report.PosReportViewModel.Period
import com.poscafe.pos.ui.screens.report.PosReportViewModel.Preset
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Everything the summary draws, so it renders the same in a JVM test as on the till. */
internal data class SummaryUi(
    val window: ReportWindow,
    val cashierId: String?,
    val method: String?,
    val now: PosSummary.Figures?,
    val before: PosSummary.Figures?,
    val trend: List<Double>,
    val options: SummaryViewModel.Options,
    val loading: Boolean,
    val zone: ZoneId,
    /** The last read failed: no figures, a "Try again" instead. */
    val failed: Boolean = false,
    /** The figures of all tills can be chosen; [shop] holds them when they are ([wholeShop]). */
    val shopOffered: Boolean = false,
    val wholeShop: Boolean = false,
    val shop: WholeShopUi = WholeShopUi(),
) {
    val filterCount: Int get() = listOfNotNull(cashierId, method).size
}

internal class SummaryActions(
    val onBack: () -> Unit = {},
    val onPeriod: (Period) -> Unit = {},
    val onPreset: (Preset) -> Unit = {},
    val onRange: (LocalDate, LocalDate) -> Unit = { _, _ -> },
    val onFilter: (cashierId: String?, method: String?) -> Unit = { _, _ -> },
    val onExport: () -> Unit = {},
    val onRetry: () -> Unit = {},
    val onScope: (wholeShop: Boolean) -> Unit = {},
    val onRetryShop: () -> Unit = {},
)

private enum class SummarySheet { Filters, Period, Range }

/** Spending: orange, so it never reads as sales (blue) or profit (green). */
private val ExpenseOrange = Color(0xFFEA580C)

/** The cost-of-goods part of the sales bar. */
private val CostAmber = Color(0xFFF59E0B)

/**
 * Summary: what the till sold, what was spent, and what the goods cost against what they sold for, over a period with a
 * cashier and payment-method filter. From the till's own records, so it works offline; the figures match the POS report.
 */
@Composable
fun SummaryScreen(onBack: () -> Unit, vm: SummaryViewModel = hiltViewModel()) {
    val context = LocalContext.current
    SummaryContent(
        SummaryUi(vm.window, vm.cashierId, vm.method, vm.now, vm.before, vm.trend, vm.options, vm.loading, vm.zone, vm.failed,
            vm.shopOffered, vm.showShop, vm.shop),
        SummaryActions(
            onBack = onBack,
            onPeriod = vm::choosePeriod,
            onPreset = vm::choosePreset,
            onRange = vm::setRange,
            onFilter = vm::filter,
            onRetry = vm::load,
            onScope = vm::chooseShop,
            onRetryShop = vm::loadShop,
            onExport = {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/csv"
                    putExtra(Intent.EXTRA_SUBJECT, "Summary ${vm.window.from} – ${vm.window.to}")
                    putExtra(Intent.EXTRA_TEXT, vm.csv())
                }
                context.startActivity(Intent.createChooser(intent, "Export summary"))
            },
        ),
    )
}

@Composable
internal fun SummaryContent(ui: SummaryUi, actions: SummaryActions) {
    var sheet by remember { mutableStateOf<SummarySheet?>(null) }
    val now = ui.now
    LazyColumn(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerLowest),
        contentPadding = PaddingValues(bottom = 24.dp),
    ) {
        item(key = "header") { SummaryHeader(ui, actions) }
        item(key = "periods") {
            Readable {
                PeriodChips(ui.window.period, ui.window.customLabel) { p ->
                    if (p == Period.Custom) sheet = SummarySheet.Period else actions.onPeriod(p)
                }
            }
        }
        if (ui.shopOffered) item(key = "scope") { Readable { ScopeChips(ui.wholeShop, actions.onScope) } }
        if (!ui.wholeShop) item(key = "filters") { Readable { FilterBar(ui, actions) { sheet = SummarySheet.Filters } } }
        if (ui.wholeShop) {
            item(key = "shop") { Readable { WholeShopPart(ui.shop, ui.zone, actions.onRetryShop) } }
        } else if (now == null) {
            if (ui.failed && !ui.loading) {
                item(key = "failed") { Readable { LoadFailed(actions.onRetry) } }
            } else {
                item(key = "loading") {
                    Box(Modifier.fillMaxWidth().padding(48.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                }
            }
        } else {
            item(key = "sales") { Readable { SalesCard(now, ui.before, ui) } }
            item(key = "expenses") { Readable { ExpensesCard(now, ui.before, ui) } }
            item(key = "cost") { Readable { CostCard(now, ui.before) } }
            item(key = "bottom") { Readable { BottomLine(now, ui.before) } }
            item(key = "note") { Readable { Footnote() } }
        }
    }
    when (sheet) {
        SummarySheet.Filters -> SummaryFilterSheet(ui, actions) { sheet = null }
        SummarySheet.Period -> PeriodSheet(
            ui.zone, ui.window.period, ui.window.preset, ui.window.customLabel,
            onPreset = { actions.onPreset(it); sheet = null },
            onPickDates = { sheet = SummarySheet.Range },
            onDismiss = { sheet = null },
        )
        SummarySheet.Range -> RangeDialog(ui.window.from, ui.window.to, actions.onRange) { sheet = null }
        null -> Unit
    }
}

@Composable
private fun SummaryHeader(ui: SummaryUi, actions: SummaryActions) {
    ReportHeaderBand(loading = ui.loading && ui.now != null) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 6.dp, bottom = 34.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = actions.onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White) }
            Icon(Icons.Outlined.Assessment, null, tint = Color.White, modifier = Modifier.size(36.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("Summary", color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.headlineMedium)
                Text(
                    "${if (ui.wholeShop) "Whole shop" else "This till"} · ${shortDates(ui.window.from, ui.window.to, ui.zone)}",
                    color = Color.White.copy(alpha = 0.9f),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = actions.onExport, enabled = ui.now != null && !ui.wholeShop) {
                Icon(Icons.Outlined.IosShare, "Export CSV", tint = Color.White.copy(alpha = if (ui.now != null && !ui.wholeShop) 1f else 0.5f))
            }
        }
    }
}

/** The filter button, then what is filtered: "All cashiers · all payment methods", or a removable pill per filter. */
@Composable
private fun FilterBar(ui: SummaryUi, actions: SummaryActions, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilterChip(
            selected = ui.filterCount > 0,
            onClick = onOpen,
            label = { Text(if (ui.filterCount == 0) "Filters" else "Filters · ${ui.filterCount}") },
            leadingIcon = { Icon(Icons.Outlined.FilterList, null, Modifier.size(18.dp)) },
            shape = RoundedCornerShape(999.dp),
        )
        if (ui.filterCount == 0) {
            Text(
                "All cashiers · all payment methods",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        ui.cashierId?.let { id ->
            FilterPill(ui.options.cashiers.firstOrNull { it.id == id }?.label ?: "Cashier") { actions.onFilter(null, ui.method) }
        }
        ui.method?.let { FilterPill(PosReport.methodLabel(it)) { actions.onFilter(ui.cashierId, null) } }
    }
}

@Composable
private fun SalesCard(f: PosSummary.Figures, b: PosSummary.Figures?, ui: SummaryUi) {
    Section(
        "Sales",
        subtitle = "After refunds, tax included",
        icon = Icons.Outlined.Payments,
        accent = KpiBlue,
        action = { Delta(f.netSales, b?.netSales, empty = "No sales") },
    ) {
        BigAmount(signedMoney(f.netSales))
        BeforeLine(ui, b?.let { signedMoney(it.netSales) })
        if (ui.trend.count { it > 0.005 } >= 2) {
            Spacer(Modifier.height(10.dp))
            Sparkline(ui.trend, KpiBlue)
        }
        HorizontalDivider(Modifier.padding(vertical = 10.dp), color = MaterialTheme.colorScheme.outlineVariant)
        SalesStatement(f.sales, f.refunds, f.netSales)
        Spacer(Modifier.height(10.dp))
        KvRow("Receipts", "%,d".format(Locale.US, f.receipts))
        KvRow("Average sale", Money.format(f.avgSale))
        KvRow("Tax included", signedMoney(f.netTax))
    }
}

@Composable
private fun ExpensesCard(f: PosSummary.Figures, b: PosSummary.Figures?, ui: SummaryUi) {
    val e = f.expenses
    Section(
        "Expenses",
        subtitle = if (e.count == 0) "Recorded on this till" else "${plural(e.count, "expense")} recorded on this till",
        icon = Icons.Outlined.AccountBalanceWallet,
        accent = ExpenseOrange,
        action = { Delta(e.total, b?.expenses?.total, empty = "None", upIsGood = false) },
    ) {
        BigAmount(Money.format(e.total))
        BeforeLine(ui, b?.let { Money.format(it.expenses.total) })
        Spacer(Modifier.height(8.dp))
        if (e.count == 0) {
            Text(
                "No expenses recorded in this period.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            e.categories.forEach { c ->
                Column(Modifier.padding(vertical = 5.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                            Text(c.name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            // Dot and share apart, so a right-to-left row mirrors to "38% · Electricity".
                            Text(" · ", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                            Text(
                                "%.0f%%".format(Locale.US, c.amount / e.total.coerceAtLeast(0.01) * 100),
                                style = MaterialTheme.typography.labelMedium.ltr(),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(Money.format(c.amount), style = MaterialTheme.typography.bodyMedium.ltr(), fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                    Spacer(Modifier.height(4.dp))
                    ShareBar((c.amount / e.total.coerceAtLeast(0.01)).toFloat(), ExpenseOrange)
                }
            }
        }
    }
}

@Composable
private fun CostCard(f: PosSummary.Figures, b: PosSummary.Figures?) {
    val profit = f.grossProfit
    val loss = profit < -0.005
    Section(
        "Sales vs cost of goods",
        subtitle = "Sales without tax against cost",
        icon = Icons.Outlined.Balance,
        accent = KpiGreen,
        action = { Delta(profit, b?.grossProfit, empty = "No sales") },
    ) {
        if (f.salesExTax <= 0.005) {
            Text(
                if (f.refunds > 0.005) "Refunds took back more than was sold in this period." else "Nothing sold in this period.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@Section
        }
        CostBar(f.netCogs, f.salesExTax)
        Spacer(Modifier.height(10.dp))
        LegendRow(KpiBlue, "Sales without tax", Money.format(f.salesExTax), null)
        LegendRow(CostAmber, "Cost of goods", signedMoney(f.netCogs), f.costShare?.let { "%.0f%% of sales".format(Locale.US, it) })
        LegendRow(
            if (loss) MaterialTheme.colorScheme.error else KpiGreen,
            if (loss) "Gross loss" else "Gross profit",
            signedMoney(profit),
            f.margin?.let { "Margin %.1f%%".format(Locale.US, it) },
            bold = true,
        )
        if (f.cogs <= 0.005) {
            Spacer(Modifier.height(6.dp))
            Text(
                "These items have no cost price on the till yet, so the cost shows as nothing. Add cost prices to see the real profit.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** One bar for the sales without tax: what the goods cost in amber, the gross profit left over in green. */
@Composable
private fun CostBar(cogs: Double, sales: Double) {
    val cost = (cogs / sales).toFloat().coerceIn(0f, 1f)
    Row(
        Modifier.fillMaxWidth().height(16.dp).clip(RoundedCornerShape(999.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        if (cost > 0f) Box(Modifier.weight(cost).fillMaxHeight().background(if (cogs > sales) MaterialTheme.colorScheme.error else CostAmber))
        if (cost < 1f) Box(Modifier.weight(1f - cost).fillMaxHeight().background(KpiGreen))
    }
}

@Composable
private fun LegendRow(color: Color, label: String, value: String, hint: String?, bold: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Swatch(color)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, fontWeight = if (bold) FontWeight.SemiBold else null)
            hint?.let { Text(it, style = MaterialTheme.typography.labelSmall.copy(textDirection = TextDirection.Content), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        Text(
            value,
            style = (if (bold) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium).ltr(),
            fontWeight = FontWeight.SemiBold,
            color = if (bold) color else Color.Unspecified,
        )
    }
}

/** Gross profit less the expenses: what the period leaves, green, or red when it does not cover them. */
@Composable
private fun BottomLine(f: PosSummary.Figures, b: PosSummary.Figures?) {
    val v = f.afterExpenses
    val negative = v < -0.005
    val tone = if (negative) MaterialTheme.colorScheme.error else KpiGreen
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = tone.copy(alpha = 0.08f),
        border = BorderStroke(1.dp, tone.copy(alpha = 0.25f)),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(32.dp).clip(RoundedCornerShape(10.dp)).background(tone.copy(alpha = 0.15f)), contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.Savings, null, tint = tone, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(if (negative) "Loss after expenses" else "Profit after expenses", style = MaterialTheme.typography.titleSmall)
                Text("Gross profit − expenses", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(signedMoney(v), style = MaterialTheme.typography.titleMedium.ltr(), fontWeight = FontWeight.Bold, color = tone)
                Delta(v, b?.afterExpenses, empty = "No change")
            }
        }
    }
}

@Composable
private fun Footnote() {
    Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp)) {
        Icon(Icons.Outlined.Info, null, Modifier.padding(top = 1.dp).size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(6.dp))
        Text(
            "From this till's own records, so it works offline. Refunds come off the sales, and goods put back on " +
                "the shelf come off the cost. Expenses entered in the web ERP are not included.",
            style = MaterialTheme.typography.labelSmall.copy(textDirection = TextDirection.Content),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Cards keep a phone's reading width on a tablet, centred under the full-width header. */
@Composable
internal fun Readable(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        Box(Modifier.widthIn(max = 720.dp).fillMaxWidth()) { content() }
    }
}

/** Figures read left to right on every phone, so "−UGX 12,500" never shows as "UGX 12,500−". */
private fun TextStyle.ltr() = copy(textDirection = TextDirection.Ltr)

/** The till's records could not be read: say so plainly and offer to read them again. */
@Composable
private fun LoadFailed(onRetry: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.3f)),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Outlined.ErrorOutline, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(32.dp))
            Spacer(Modifier.height(8.dp))
            Text("The summary could not be loaded", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(
                "The till's records could not be read just now. Your sales are safe.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = onRetry) { Text("Try again") }
        }
    }
}

/** The card's headline figure, as large as fits on one line. */
@Composable
private fun BigAmount(text: String) {
    BasicText(
        text,
        style = MaterialTheme.typography.headlineMedium.copy(
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            textDirection = TextDirection.Ltr,
        ),
        maxLines = 1,
        autoSize = TextAutoSize.StepBased(minFontSize = 16.sp, maxFontSize = 30.sp, stepSize = 1.sp),
    )
}

/** "Yesterday: UGX 2,445,000": the same figure over the window the change is measured against. */
@Composable
private fun BeforeLine(ui: SummaryUi, amount: String?) {
    val label = ui.window.compareLabel.removePrefix("vs ").replaceFirstChar { it.uppercase() }
    Text(
        if (amount == null) " " else "$label: $amount",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
    )
}

@Composable
private fun KvRow(label: String, value: String, color: Color = Color.Unspecified) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium.ltr(), fontWeight = FontWeight.SemiBold, color = color)
    }
}

@Composable
private fun SummaryFilterSheet(ui: SummaryUi, actions: SummaryActions, onDismiss: () -> Unit) {
    var cashier by remember { mutableStateOf(ui.cashierId) }
    var method by remember { mutableStateOf(ui.method) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Text("Filter summary", style = MaterialTheme.typography.headlineSmall)
            Text(
                "Sales and expenses both follow these; the period stays as picked.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FilterGroup("Cashier", ui.options.cashiers, cashier) { cashier = it }
            FilterGroup("Payment method", ui.options.methods, method) { method = it }
            if (ui.options.cashiers.isEmpty() && ui.options.methods.isEmpty()) {
                Spacer(Modifier.height(16.dp))
                Text("Nothing to filter by in this period yet.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = { cashier = null; method = null }, modifier = Modifier.weight(1f)) { Text("Reset") }
                Button(onClick = { actions.onFilter(cashier, method); onDismiss() }, modifier = Modifier.weight(1f)) { Text("Apply") }
            }
        }
    }
}

/** "Tue 22 Dec", "1 – 22 Dec" or "28 Nov – 4 Dec", with the year when it is not this year. */
private fun shortDates(from: LocalDate, to: LocalDate, zone: ZoneId): String {
    val year = LocalDate.now(zone).year
    fun fmt(d: LocalDate, pattern: String) = d.format(DateTimeFormatter.ofPattern(if (d.year != year) "$pattern yyyy" else pattern))
    return when {
        from == to -> fmt(from, "EEE d MMM")
        from.year == to.year && from.month == to.month -> "${from.dayOfMonth} – ${fmt(to, "d MMM")}"
        else -> "${fmt(from, "d MMM")} – ${fmt(to, "d MMM")}"
    }
}
