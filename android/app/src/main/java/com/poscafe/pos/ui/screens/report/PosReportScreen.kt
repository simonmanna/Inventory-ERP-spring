@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)

package com.poscafe.pos.ui.screens.report

import android.content.Intent
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.automirrored.outlined.TrendingDown
import androidx.compose.material.icons.automirrored.outlined.TrendingUp
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.FilterAlt
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.outlined.AccountBalance
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.CardGiftcard
import androidx.compose.material.icons.outlined.Category
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CreditCard
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material.icons.outlined.DeliveryDining
import androidx.compose.material.icons.outlined.EditCalendar
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Event
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Insights
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.IosShare
import androidx.compose.material.icons.outlined.LocalOffer
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Payments
import androidx.compose.material.icons.outlined.Percent
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.PointOfSale
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Restaurant
import androidx.compose.material.icons.outlined.Savings
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.ShoppingBag
import androidx.compose.material.icons.outlined.ShoppingCart
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material.icons.outlined.Today
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.poscafe.pos.data.repo.PosReport
import com.poscafe.pos.data.repo.PosReport.SaleStatus
import com.poscafe.pos.ui.components.Money
import com.poscafe.pos.ui.screens.report.PosReportViewModel.AttentionTarget
import com.poscafe.pos.ui.screens.report.PosReportViewModel.Period
import com.poscafe.pos.ui.screens.report.PosReportViewModel.Preset
import com.poscafe.pos.ui.theme.LocalPosAccents
import com.poscafe.pos.ui.theme.PosColors
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

// ---------------------------------------------------------------------------
// Look: the owner's "POS · Sales Records" mock-up (2026-12-21) — royal-blue header, period chips, search,
// three KPI cards with a trend wave, receipt cards with a status pill, and a bottom bar.
// ---------------------------------------------------------------------------

/** Royal-blue header; white text is 5.2:1 or better on every stop. */
private val HeaderBrush = Brush.linearGradient(
    listOf(Color(0xFF1E40AF), Color(0xFF1D4ED8), Color(0xFF2563EB)),
    start = Offset(0f, Float.POSITIVE_INFINITY),
    end = Offset(Float.POSITIVE_INFINITY, 0f),
)

/** Selected chips, tabs and links (white text 5.2:1). */
private val Royal = Color(0xFF2563EB)
private val KpiBlue = Color(0xFF2563EB)
private val KpiGreen = Color(0xFF059669)
private val KpiPurple = Color(0xFF7C3AED)

private val DAY = DateTimeFormatter.ofPattern("d MMM")
private val DAY_LONG = DateTimeFormatter.ofPattern("EEE d MMM")
private val TIME = DateTimeFormatter.ofPattern("HH:mm")
private val DAY_TIME = DateTimeFormatter.ofPattern("d MMM HH:mm")
private val RECEIPT_TIME = DateTimeFormatter.ofPattern("d MMM yyyy • HH:mm")
private val RECEIPT_TIME_LONG = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy • HH:mm")

/** Receipts shown per page of the list. */
private const val PAGE = 25

/** Report sections; the sales records come first, as in the mock-up. */
internal enum class ReportTab(val label: String, val title: String, val icon: ImageVector) {
    Records("Sales records", "Sales Records", Icons.AutoMirrored.Outlined.ReceiptLong),
    Overview("Overview", "Sales Overview", Icons.Outlined.Insights),
    Items("Items", "Items Sold", Icons.Outlined.Inventory2),
    Groups("Item groups", "Item Groups", Icons.Outlined.Category),
    Shifts("Shifts", "Shifts", Icons.Outlined.PointOfSale),
    Cash("Cash flow", "Cash Flow", Icons.Outlined.Payments),
}

/** The status chips above the receipts. */
internal enum class RecordFilter(val label: String) {
    All("All"), Paid("Paid"), Pending("Pending sync"), Refunds("Refunds"), Failed("Sync failed");

    fun matches(s: SaleStatus): Boolean = when (this) {
        All -> true
        Paid -> s == SaleStatus.Paid
        Pending -> s == SaleStatus.Pending
        Refunds -> s == SaleStatus.PartRefunded || s == SaleStatus.Refunded || s == SaleStatus.Voided
        Failed -> s == SaleStatus.Failed
    }
}

/** Everything the report draws, so the screen renders the same in a JVM test as on the till. */
internal data class ReportUi(
    val period: Period,
    val preset: Preset?,
    val customLabel: String,
    val compareLabel: String,
    val filter: PosReport.Filter,
    val result: PosReport.Result?,
    val previous: PosReport.Result?,
    val shifts: List<PosReportViewModel.ShiftRow>,
    val options: PosReportViewModel.Options,
    val attention: List<PosReportViewModel.Attention>,
    val loading: Boolean,
    val zone: ZoneId,
    val standalone: Boolean,
    val canOpenSettings: Boolean,
)

internal class ReportActions(
    val onBack: () -> Unit = {},
    val onHome: () -> Unit = {},
    val onSales: () -> Unit = {},
    val onSettings: () -> Unit = {},
    val onPeriod: (Period) -> Unit = {},
    val onPreset: (Preset) -> Unit = {},
    val onRange: (LocalDate, LocalDate) -> Unit = { _, _ -> },
    val onFilter: (PosReport.Filter) -> Unit = {},
    val onClearFilters: () -> Unit = {},
    val onRefresh: () -> Unit = {},
    val onExport: () -> Unit = {},
)

private enum class Sheet { Filters, Period, Range, Attention }

/**
 * POS report: sales records first (receipts with customer, time, amount and status), then an overview, items, item
 * groups, shifts and cash flow over the same period and filters. Everything is computed from the till's own database.
 * [onHome], [onSales] and [onSettings] back the bottom bar.
 */
@Composable
fun PosReportScreen(
    onBack: () -> Unit,
    onHome: () -> Unit = onBack,
    onSales: () -> Unit = onBack,
    onSettings: () -> Unit = {},
    vm: PosReportViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val ui = ReportUi(
        period = vm.period,
        preset = vm.preset,
        customLabel = vm.customLabel,
        compareLabel = vm.compareLabel,
        filter = vm.filter,
        result = vm.result,
        previous = vm.previous,
        shifts = vm.shifts,
        options = vm.options,
        attention = vm.attention,
        loading = vm.loading,
        zone = vm.zone,
        standalone = vm.standalone,
        canOpenSettings = vm.canOpenSettings,
    )
    PosReportContent(
        ui,
        ReportActions(
            onBack = onBack,
            onHome = onHome,
            onSales = onSales,
            onSettings = onSettings,
            onPeriod = vm::choosePeriod,
            onPreset = vm::choosePreset,
            onRange = vm::setRange,
            onFilter = vm::update,
            onClearFilters = vm::clearFilters,
            onRefresh = vm::load,
            onExport = {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/csv"
                    putExtra(Intent.EXTRA_SUBJECT, "POS report ${vm.filter.from} – ${vm.filter.to}")
                    putExtra(Intent.EXTRA_TEXT, vm.csv())
                }
                context.startActivity(Intent.createChooser(intent, "Export report"))
            },
        ),
    )
}

@Composable
internal fun PosReportContent(ui: ReportUi, actions: ReportActions, startTab: ReportTab = ReportTab.Records) {
    var tab by rememberSaveable { mutableStateOf(startTab) }
    var query by rememberSaveable { mutableStateOf("") }
    var status by rememberSaveable { mutableStateOf(RecordFilter.All) }
    var shown by remember(ui.result, query, status) { mutableIntStateOf(PAGE) }
    var detail by remember { mutableStateOf<PosReport.Sale?>(null) }
    var sheet by remember { mutableStateOf<Sheet?>(null) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val r = ui.result
    // header, periods, search, [active filters], KPIs, tabs
    val tabsIndex = if (ui.filter.activeCount > 0) 5 else 4

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerLowest)) {
        LazyColumn(Modifier.weight(1f), state = listState, contentPadding = PaddingValues(bottom = 20.dp)) {
            item(key = "header") { Header(ui, tab, actions) { sheet = Sheet.Attention } }
            item(key = "periods") {
                PeriodChips(ui) { p -> if (p == Period.Custom) sheet = Sheet.Period else actions.onPeriod(p) }
            }
            item(key = "search") {
                SearchRow(
                    query = query,
                    onQuery = { q ->
                        query = q
                        if (q.isNotBlank()) tab = ReportTab.Records
                    },
                    filterCount = ui.filter.activeCount,
                    onFilters = { sheet = Sheet.Filters },
                )
            }
            if (ui.filter.activeCount > 0) item(key = "active") { ActiveFilters(ui, actions) }
            item(key = "kpis") { KpiRow(ui) }
            item(key = "tabs") {
                SectionTabs(tab) {
                    tab = it
                    if (it != ReportTab.Records) query = ""
                }
            }
            when {
                r == null -> item(key = "loading") {
                    Box(Modifier.fillMaxWidth().padding(48.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                }
                tab == ReportTab.Records -> recordsTab(
                    r, ui, query, status, shown,
                    onStatus = { status = it },
                    onOpen = { detail = it },
                    onMore = { shown += PAGE },
                    onRefresh = actions.onRefresh,
                )
                tab == ReportTab.Overview -> overviewTab(r, ui) { tab = it }
                tab == ReportTab.Items -> item(key = "items") { ItemsSection(r) }
                tab == ReportTab.Groups -> groupsTab(r, ui, actions)
                tab == ReportTab.Shifts -> shiftsTab(ui, actions)
                tab == ReportTab.Cash -> cashTab(r, ui)
            }
        }
        BottomBar(ui.canOpenSettings, actions)
    }

    detail?.let { ReceiptDetail(it, ui) { detail = null } }
    when (sheet) {
        Sheet.Filters -> FilterSheet(ui, actions) { sheet = null }
        Sheet.Period -> PeriodSheet(
            ui,
            onPreset = { actions.onPreset(it); sheet = null },
            onPickDates = { sheet = Sheet.Range },
            onDismiss = { sheet = null },
        )
        Sheet.Range -> RangeDialog(ui, actions) { sheet = null }
        Sheet.Attention -> AttentionSheet(
            ui.attention,
            onGo = { target ->
                sheet = null
                when (target) {
                    AttentionTarget.Pending -> { tab = ReportTab.Records; status = RecordFilter.Pending }
                    AttentionTarget.Failed -> { tab = ReportTab.Records; status = RecordFilter.Failed }
                    AttentionTarget.Refunds -> { tab = ReportTab.Records; status = RecordFilter.Refunds }
                    AttentionTarget.Shifts -> tab = ReportTab.Shifts
                }
                query = ""
                scope.launch { listState.animateScrollToItem(tabsIndex) }
            },
            onDismiss = { sheet = null },
        )
        null -> Unit
    }
}

// ---------------------------------------------------------------------------
// Header, period, search, KPIs, tabs
// ---------------------------------------------------------------------------

@Composable
private fun Header(ui: ReportUi, tab: ReportTab, actions: ReportActions, onBell: () -> Unit) {
    val sheetColor = MaterialTheme.colorScheme.surfaceContainerLowest
    Box(
        Modifier
            .fillMaxWidth()
            .clipToBounds()
            .background(HeaderBrush)
            .drawBehind {
                // Two soft rings for depth, as in the mock-up's light streaks.
                drawCircle(Color.White.copy(alpha = 0.07f), radius = size.height * 1.1f, center = Offset(size.width * 1.02f, -size.height * 0.15f))
                drawCircle(Color.White.copy(alpha = 0.05f), radius = size.height * 0.7f, center = Offset(size.width * 0.62f, size.height * 1.25f))
            },
    ) {
        Column(Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 6.dp, bottom = 34.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = actions.onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White) }
                Icon(Icons.Outlined.ShoppingCart, null, tint = Color.White, modifier = Modifier.size(38.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("POS", color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.headlineMedium)
                    Text(tab.title, color = Color.White.copy(alpha = 0.9f), style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                }
                IconButton(onClick = actions.onExport, enabled = ui.result != null) {
                    Icon(Icons.Outlined.IosShare, "Export CSV", tint = Color.White.copy(alpha = if (ui.result != null) 1f else 0.5f))
                }
                IconButton(onClick = onBell) {
                    BadgedBox(
                        badge = {
                            if (ui.attention.isNotEmpty()) {
                                Badge(containerColor = Color(0xFFEF4444), contentColor = Color.White) { Text("${ui.attention.size}") }
                            }
                        },
                    ) {
                        Icon(
                            Icons.Outlined.Notifications,
                            if (ui.attention.isEmpty()) "Alerts" else "${ui.attention.size} alerts",
                            tint = Color.White,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                }
            }
        }
        if (ui.loading && ui.result != null) {
            LinearProgressIndicator(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = 24.dp).height(2.dp),
                color = Color.White,
                trackColor = Color.Transparent,
            )
        }
        // The white sheet starts with rounded corners over the gradient.
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(22.dp)
                .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                .background(sheetColor),
        )
    }
}

@Composable
private fun PeriodChips(ui: ReportUi, onPick: (Period) -> Unit) {
    val scroll = rememberScrollState()
    val spans = remember { HashMap<Period, IntRange>() }
    KeepInView(scroll, spans, ui.period)
    FitOrScrollRow(scroll, Modifier.padding(vertical = 4.dp)) {
        Period.entries.forEach { p ->
            val selected = ui.period == p
            val icon = when (p) {
                Period.Today -> Icons.Outlined.Today
                Period.Week -> Icons.Outlined.DateRange
                Period.Month -> Icons.Outlined.CalendarMonth
                Period.Custom -> Icons.Outlined.EditCalendar
            }
            Surface(
                selected = selected,
                onClick = { onPick(p) },
                shape = RoundedCornerShape(999.dp),
                color = if (selected) Royal else MaterialTheme.colorScheme.surface,
                border = if (selected) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                shadowElevation = if (selected) 4.dp else 0.dp,
                modifier = Modifier.onPlaced { spans[p] = it.span() },
            ) {
                Row(
                    Modifier.padding(start = 8.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(icon, null, Modifier.size(15.dp), tint = if (selected) Color.White else MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(4.dp))
                    Text(
                        if (p == Period.Custom) ui.customLabel else p.label,
                        style = MaterialTheme.typography.labelLarge.copy(fontSize = 12.sp, letterSpacing = 0.sp),
                        color = if (selected) Color.White else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchRow(query: String, onQuery: (String) -> Unit, filterCount: Int, onFilters: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = query,
            onValueChange = onQuery,
            placeholder = { Text("Search by receipt #, customer…", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingIcon = { Icon(Icons.Outlined.Search, null) },
            trailingIcon = if (query.isEmpty()) null else ({ IconButton(onClick = { onQuery("") }) { Icon(Icons.Outlined.Close, "Clear search") } }),
            singleLine = true,
            shape = RoundedCornerShape(16.dp),
            colors = OutlinedTextFieldDefaults.colors(
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                focusedContainerColor = MaterialTheme.colorScheme.surface,
                unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                focusedBorderColor = Royal,
            ),
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(10.dp))
        Box {
            Surface(
                onClick = onFilters,
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.size(56.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.FilterAlt, if (filterCount > 0) "Filters, $filterCount on" else "Filters", tint = Royal, modifier = Modifier.size(28.dp))
                }
            }
            if (filterCount > 0) {
                Badge(Modifier.align(Alignment.TopEnd).offset(x = 4.dp, y = (-4).dp)) { Text("$filterCount") }
            }
        }
    }
}

@Composable
private fun ActiveFilters(ui: ReportUi, actions: ReportActions) {
    val f = ui.filter
    val o = ui.options
    fun name(list: List<PosReportViewModel.Option>, id: String) = list.firstOrNull { it.id == id }?.label ?: id
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        f.sessionId?.let { FilterPill("Shift: ${name(o.shifts, it)}") { actions.onFilter(f.copy(sessionId = null)) } }
        f.cashierId?.let { FilterPill(name(o.cashiers, it)) { actions.onFilter(f.copy(cashierId = null)) } }
        f.method?.let { FilterPill(PosReport.methodLabel(it)) { actions.onFilter(f.copy(method = null)) } }
        f.orderType?.let { FilterPill(PosReport.orderTypeLabel(it)) { actions.onFilter(f.copy(orderType = null)) } }
        f.group?.let { FilterPill(it) { actions.onFilter(f.copy(group = null)) } }
        TextButton(onClick = actions.onClearFilters) { Text("Clear all") }
    }
}

@Composable
private fun FilterPill(label: String, onRemove: () -> Unit) {
    InputChip(
        selected = true,
        onClick = onRemove,
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 180.dp)) },
        trailingIcon = { Icon(Icons.Outlined.Close, "Remove", Modifier.size(16.dp)) },
        shape = RoundedCornerShape(999.dp),
    )
}

/** Hourly points around the trading hours of a day, else one point per day. */
private fun <T> series(r: PosReport.Result, singleDay: Boolean, hour: (PosReport.Bucket) -> T, day: (PosReport.DayRow) -> T): List<T> =
    if (singleDay) {
        val hours = r.byHour.filter { it.count > 0 }.map { it.key.toInt() }
        // One empty hour either side, so a single busy hour reads as a peak, not a cliff.
        val span = if (hours.isEmpty()) (8..20) else ((hours.min() - 1).coerceAtLeast(0)..(hours.max() + 1).coerceAtMost(23))
        span.map { hour(r.byHour[it]) }
    } else {
        r.byDay.map(day)
    }

@Composable
private fun KpiRow(ui: ReportUi) {
    val r = ui.result
    val p = ui.previous
    val single = ui.filter.from == ui.filter.to
    val sales = r?.let { Money.format(it.gross) } ?: "—"
    val profit = r?.let { Money.format(it.profit) } ?: "—"
    val orders = r?.let { "%,d".format(it.count) } ?: "—"
    val valueStyle = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        // One size for all three values, as in the design: the largest at which the longest fits. A card's text gets
        // a third of the row, less the two 10 dp gaps and the card's 22 dp of padding.
        val textWidth = with(LocalDensity.current) { ((maxWidth - 20.dp) / 3 - 22.dp).toPx() }
        val valueSize = remember(sales, profit, orders, textWidth, valueStyle) {
            val widest = listOf(sales, profit, orders).maxOf {
                measurer.measure(it, valueStyle.copy(fontSize = 16.sp), maxLines = 1, softWrap = false).size.width
            }
            (kotlin.math.floor(16f * textWidth / widest.coerceAtLeast(1) * 2f) / 2f).coerceIn(10f, 16f).sp
        }
        Column {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                KpiCard(
                    "Total Sales", sales, valueStyle, valueSize,
                    now = r?.gross, before = p?.gross,
                    series = r?.let { series(it, single, { b -> b.amount }, { d -> d.amount }) }.orEmpty(),
                    accent = KpiBlue, icon = Icons.Outlined.ShoppingCart, modifier = Modifier.weight(1f),
                )
                KpiCard(
                    "Total Profit", profit, valueStyle, valueSize,
                    now = r?.profit, before = p?.profit,
                    series = r?.let { series(it, single, { b -> b.profit }, { d -> d.profit }) }.orEmpty(),
                    accent = KpiGreen, icon = Icons.AutoMirrored.Outlined.TrendingUp, modifier = Modifier.weight(1f),
                )
                KpiCard(
                    "Total Orders", orders, valueStyle, valueSize,
                    now = r?.count?.toDouble(), before = p?.count?.toDouble(),
                    series = r?.let { series(it, single, { b -> b.count.toDouble() }, { d -> d.count.toDouble() }) }.orEmpty(),
                    accent = KpiPurple, icon = Icons.AutoMirrored.Outlined.ReceiptLong, modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Event, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(5.dp))
                Text(
                    rangeLabel(ui.filter.from, ui.filter.to, ui.zone),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (p != null) Text("Change ${ui.compareLabel}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun KpiCard(
    label: String,
    value: String,
    valueStyle: TextStyle,
    valueSize: TextUnit,
    now: Double?,
    before: Double?,
    series: List<Double>,
    accent: Color,
    icon: ImageVector,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.18f)),
        modifier = modifier,
    ) {
        Column(Modifier.background(Brush.verticalGradient(listOf(accent.copy(alpha = 0.13f), accent.copy(alpha = 0.04f))))) {
            Column(Modifier.padding(start = 12.dp, end = 10.dp, top = 12.dp)) {
                Box(Modifier.size(38.dp).clip(CircleShape).background(accent), contentAlignment = Alignment.Center) {
                    Icon(icon, null, tint = Color.White, modifier = Modifier.size(21.dp))
                }
                Spacer(Modifier.height(10.dp))
                Text(label, style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.1.sp), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Box(Modifier.fillMaxWidth().height(24.dp), contentAlignment = Alignment.CenterStart) {
                    // Same size in all three cards; autosize only steps in should a card come out a pixel narrower.
                    BasicText(
                        value,
                        style = valueStyle.copy(fontSize = valueSize),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = valueSize, stepSize = 0.5.sp),
                    )
                }
                Spacer(Modifier.height(2.dp))
                Delta(now, before)
            }
            Spacer(Modifier.height(4.dp))
            Sparkline(series, accent)
        }
    }
}

/** "↑ +12.5%" green, "↓ −3.0%" red; "New" when there was nothing before. Holds its line while loading. */
@Composable
private fun Delta(now: Double?, before: Double?) {
    val accents = LocalPosAccents.current
    val style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
    if (now == null || before == null) {
        Text(" ", style = style)
        return
    }
    val pct = PosReport.change(now, before)
    if (pct == null) {
        Text(if (kotlin.math.abs(now) >= 0.005) "New" else "No sales yet", style = style, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        return
    }
    val up = pct >= 0
    val color = if (up) accents.success else MaterialTheme.colorScheme.error
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(if (up) Icons.Outlined.ArrowUpward else Icons.Outlined.ArrowDownward, null, Modifier.size(14.dp), tint = color)
        Spacer(Modifier.width(2.dp))
        Text(
            (if (up) "+" else "−") + "%.1f%%".format(kotlin.math.abs(pct)),
            style = style, color = color, maxLines = 1,
        )
    }
}

@Composable
private fun SectionTabs(tab: ReportTab, onTab: (ReportTab) -> Unit) {
    val scroll = rememberScrollState()
    val spans = remember { HashMap<ReportTab, IntRange>() }
    KeepInView(scroll, spans, tab)
    Column(Modifier.padding(top = 4.dp)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = 8.dp)) {
            ReportTab.entries.forEach { t ->
                val selected = t == tab
                val tint = if (selected) Royal else MaterialTheme.colorScheme.onSurfaceVariant
                Column(
                    Modifier
                        .onPlaced { spans[t] = it.span() }
                        .clip(RoundedCornerShape(12.dp))
                        .selectable(selected = selected, onClick = { onTab(t) }, role = Role.Tab)
                        .padding(start = 10.dp, end = 10.dp, top = 10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(t.icon, null, Modifier.size(18.dp), tint = tint)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            t.label,
                            style = MaterialTheme.typography.labelLarge,
                            fontSize = 14.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = tint,
                            maxLines = 1,
                        )
                    }
                    Spacer(Modifier.height(9.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .alpha(if (selected) 1f else 0f)
                            .clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp))
                            .background(Royal),
                    )
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Spacer(Modifier.height(8.dp))
    }
}

/**
 * One row of chips, as in the design: when they all fit, the spare room is shared out so the row runs edge to edge
 * like the search field below it; on a narrow phone it scrolls sideways instead.
 */
@Composable
private fun FitOrScrollRow(scroll: ScrollState, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val viewport = constraints.maxWidth
        Layout(content, Modifier.horizontalScroll(scroll)) { children, outer ->
            val side = 16.dp.roundToPx()
            val gap = 5.dp.roundToPx()
            val natural = children.map { it.maxIntrinsicWidth(Constraints.Infinity) }
            val used = natural.sum() + gap * (children.size - 1).coerceAtLeast(0) + 2 * side
            val spare = if (children.isEmpty() || used >= viewport) 0 else (viewport - used) / children.size
            val placed = children.mapIndexed { i, c -> c.measure(Constraints.fixedWidth(natural[i] + spare)) }
            val height = placed.maxOfOrNull { it.height } ?: 0
            layout(maxOf(used + spare * children.size, viewport).coerceAtMost(outer.maxWidth), height) {
                var x = side
                placed.forEach {
                    it.place(x, (height - it.height) / 2)
                    x += it.width + gap
                }
            }
        }
    }
}

/** Where a child sits along its scrolling row, in pixels. */
private fun LayoutCoordinates.span(): IntRange = positionInParent().x.toInt().let { x -> x..(x + size.width) }

/**
 * Scrolls a chip or tab row so the selected entry is fully on screen — when it is picked from elsewhere (an alert
 * opening Shifts, a quick pick relabelling Custom) it may sit past the edge.
 */
@Composable
private fun <K> KeepInView(scroll: ScrollState, spans: Map<K, IntRange>, selected: K) {
    val pad = with(LocalDensity.current) { 24.dp.roundToPx() }
    LaunchedEffect(selected) {
        withFrameNanos { } // let this frame lay the row out first
        val span = spans[selected] ?: return@LaunchedEffect
        when {
            span.first - pad < scroll.value -> scroll.animateScrollTo((span.first - pad).coerceAtLeast(0))
            span.last + pad > scroll.value + scroll.viewportSize -> scroll.animateScrollTo(span.last + pad - scroll.viewportSize)
        }
    }
}

// ---------------------------------------------------------------------------
// Sales records
// ---------------------------------------------------------------------------

private fun matches(s: PosReport.Sale, q: String): Boolean = q.isBlank() ||
    s.number.contains(q, true) ||
    (s.customer ?: "Walk-in customer").contains(q, true) ||
    s.cashier.contains(q, true) ||
    s.lines.any { it.name.contains(q, true) }

private fun LazyListScope.recordsTab(
    r: PosReport.Result,
    ui: ReportUi,
    query: String,
    status: RecordFilter,
    shown: Int,
    onStatus: (RecordFilter) -> Unit,
    onOpen: (PosReport.Sale) -> Unit,
    onMore: () -> Unit,
    onRefresh: () -> Unit,
) {
    val searched = r.sales.filter { matches(it, query.trim()) }
    val counts = RecordFilter.entries.associateWith { f -> searched.count { f.matches(it.status(ui.standalone)) } }
    val rows = searched.filter { status.matches(it.status(ui.standalone)) }
    // Chips only when something is not plainly paid; "Paid 12 of 12" says nothing.
    if (counts.any { (f, n) -> f != RecordFilter.All && f != RecordFilter.Paid && n > 0 } || status != RecordFilter.All) {
        item(key = "status") {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RecordFilter.entries.filter { it == RecordFilter.All || it == status || (counts[it] ?: 0) > 0 }.forEach { f ->
                    FilterChip(
                        selected = status == f,
                        onClick = { onStatus(f) },
                        label = { Text("${f.label} · ${counts[f] ?: 0}", style = MaterialTheme.typography.labelMedium, maxLines = 1) },
                        shape = RoundedCornerShape(999.dp),
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ),
                    )
                }
            }
        }
    }
    if (rows.isEmpty()) {
        item(key = "empty") {
            EmptyState(
                if (r.sales.isEmpty()) "No sales in this period" else "No receipts match",
                if (r.sales.isEmpty()) "Pick another period or clear the filters." else "Try another receipt number, customer or item.",
            )
        }
        return
    }
    items(rows.take(shown), key = { it.id }) { s -> ReceiptCard(s, ui, Modifier.animateItem()) { onOpen(s) } }
    item(key = "footer") {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
            Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)) {
                Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Info, null, Modifier.size(20.dp), tint = Royal)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "Showing 1 – ${minOf(shown, rows.size)} of ${plural(rows.size, "sale")} · ${Money.format(rows.sumOf { it.total })}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = onRefresh) { Icon(Icons.Outlined.Refresh, "Refresh", tint = Royal) }
                }
            }
            if (rows.size > shown) {
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = onMore, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
                    Text("Show ${minOf(PAGE, rows.size - shown)} more")
                }
            }
        }
    }
}

private data class Tone(val fg: Color, val bg: Color)

/** The tender's colour on a receipt's icon: cash green, card blue, mobile money orange, ... */
private fun methodColor(method: String): Color = when (method) {
    "cash" -> Color(0xFF059669)
    "card" -> Color(0xFF2563EB)
    "mobile_money" -> Color(0xFFEA580C)
    "bank" -> Color(0xFF7C3AED)
    "store_credit" -> Color(0xFFDB2777)
    else -> Color(0xFF0D9488)
}

private fun methodIcon(method: String): ImageVector = when (method) {
    "cash" -> Icons.Outlined.Payments
    "card" -> Icons.Outlined.CreditCard
    "mobile_money" -> Icons.Outlined.PhoneAndroid
    "bank" -> Icons.Outlined.AccountBalance
    "store_credit" -> Icons.Outlined.CardGiftcard
    else -> Icons.Outlined.Savings
}

private fun orderTypeIcon(type: String): ImageVector = when (type) {
    "dine_in" -> Icons.Outlined.Restaurant
    "takeaway" -> Icons.Outlined.ShoppingBag
    "delivery" -> Icons.Outlined.DeliveryDining
    else -> Icons.Outlined.ShoppingCart
}

@Composable
private fun statusTone(s: SaleStatus): Pair<Tone, ImageVector> {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val accents = LocalPosAccents.current
    return when (s) {
        SaleStatus.Paid -> Tone(accents.success, if (dark) accents.successContainer else PosColors.GreenLight) to Icons.Filled.CheckCircle
        SaleStatus.Pending -> Tone(if (dark) PosColors.SkyLight else Color(0xFF1D4ED8), if (dark) Color(0xFF0C3A5C) else Color(0xFFDBEAFE)) to Icons.Filled.Schedule
        SaleStatus.Failed -> Tone(MaterialTheme.colorScheme.onErrorContainer, MaterialTheme.colorScheme.errorContainer) to Icons.Outlined.ErrorOutline
        SaleStatus.PartRefunded, SaleStatus.Refunded -> Tone(accents.onWarningContainer, accents.warningContainer) to Icons.AutoMirrored.Outlined.Undo
        SaleStatus.Voided -> Tone(MaterialTheme.colorScheme.onSurfaceVariant, MaterialTheme.colorScheme.surfaceContainerHighest) to Icons.Outlined.Block
    }
}

@Composable
private fun StatusPill(s: SaleStatus) {
    val (tone, icon) = statusTone(s)
    Surface(shape = RoundedCornerShape(999.dp), color = tone.bg) {
        Row(Modifier.padding(start = 6.dp, end = 10.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(16.dp), tint = tone.fg)
            Spacer(Modifier.width(4.dp))
            Text(s.label, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = tone.fg, maxLines = 1)
        }
    }
}

@Composable
private fun ReceiptCard(s: PosReport.Sale, ui: ReportUi, modifier: Modifier = Modifier, onOpen: () -> Unit) {
    val color = methodColor(s.primaryMethod)
    Surface(
        onClick = onOpen,
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 1.dp,
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp),
    ) {
        Row(Modifier.padding(start = 12.dp, end = 4.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(48.dp).clip(CircleShape).background(color.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                Icon(orderTypeIcon(s.orderType), PosReport.orderTypeLabel(s.orderType), tint = color, modifier = Modifier.size(24.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                BasicText(
                    "#${s.number}",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    autoSize = TextAutoSize.StepBased(minFontSize = 12.sp, maxFontSize = 16.sp, stepSize = 0.5.sp),
                )
                Spacer(Modifier.height(4.dp))
                MetaLine(Icons.Outlined.Person, s.customer ?: "Walk-in customer")
                Spacer(Modifier.height(2.dp))
                MetaLine(Icons.Outlined.Schedule, s.at.atZone(ui.zone).format(RECEIPT_TIME))
            }
            Spacer(Modifier.width(8.dp))
            Column(horizontalAlignment = Alignment.End) {
                Text(Money.format(s.total), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 1)
                Spacer(Modifier.height(6.dp))
                StatusPill(s.status(ui.standalone))
            }
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, "Details", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun MetaLine(icon: ImageVector, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun EmptyState(title: String, hint: String) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 36.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(72.dp).clip(CircleShape).background(Royal.copy(alpha = 0.1f)), contentAlignment = Alignment.Center) {
            Icon(Icons.AutoMirrored.Outlined.ReceiptLong, null, tint = Royal, modifier = Modifier.size(34.dp))
        }
        Spacer(Modifier.height(14.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        Spacer(Modifier.height(4.dp))
        Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

/** Everything about one receipt: who, when, what, how it was paid, refunds, profit and sync. */
@Composable
private fun ReceiptDetail(s: PosReport.Sale, ui: ReportUi, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        ReceiptDetailContent(s, ui)
    }
}

@Composable
internal fun ReceiptDetailContent(s: PosReport.Sale, ui: ReportUi) {
    val color = methodColor(s.primaryMethod)
    val st = s.status(ui.standalone)
    val shift = s.sessionId?.let { id -> ui.shifts.firstOrNull { it.session.id == id } }
    run {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(52.dp).clip(CircleShape).background(color.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                    Icon(orderTypeIcon(s.orderType), null, tint = color, modifier = Modifier.size(26.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("#${s.number}", style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(s.at.atZone(ui.zone).format(RECEIPT_TIME_LONG), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(16.dp))
            Surface(shape = RoundedCornerShape(20.dp), color = Color.Transparent) {
                Column(Modifier.fillMaxWidth().background(HeaderBrush).padding(18.dp)) {
                    Text("TOTAL", color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                    Text(Money.format(s.total), color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.displaySmall)
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusPill(st)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            "${s.tenders.joinToString(" + ") { PosReport.methodLabel(it.method) }.ifBlank { "No payment" }} · ${plural(s.itemCount.toInt().coerceAtLeast(if (s.lines.isEmpty()) 0 else 1), "item")}",
                            color = Color.White.copy(alpha = 0.9f),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp), maxItemsInEachRow = 2) {
                Fact("Customer", s.customer ?: "Walk-in customer", Icons.Outlined.Person, Modifier.weight(1f))
                Fact("Cashier", s.cashier.ifBlank { "Unknown" }, Icons.Outlined.PointOfSale, Modifier.weight(1f))
                Fact("Order type", PosReport.orderTypeLabel(s.orderType), orderTypeIcon(s.orderType), Modifier.weight(1f))
                Fact(
                    "Shift",
                    shift?.let { "${it.register} · ${Instant.ofEpochMilli(it.session.openedAt).atZone(ui.zone).format(TIME)}" } ?: if (s.sessionId == null) "No shift" else "Earlier shift",
                    Icons.Outlined.Schedule,
                    Modifier.weight(1f),
                )
            }
            DetailTitle("Items")
            s.lines.forEach { l ->
                Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.Top) {
                    Text(qty(l.qty) + " ×", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(48.dp))
                    Column(Modifier.weight(1f)) {
                        Text(l.name, style = MaterialTheme.typography.bodyMedium)
                        if (l.lineDiscount > 0.004) {
                            Text("Discount ${Money.bare(l.lineDiscount)}", style = MaterialTheme.typography.labelSmall, color = LocalPosAccents.current.success)
                        }
                    }
                    Text(Money.bare(l.amount), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
            AmountLine("Before tax", s.total - s.tax)
            AmountLine("Tax", s.tax)
            AmountLine("Total", s.total, bold = true)
            if (s.cost > 0.004) {
                val profit = s.total - s.tax - s.cost
                AmountLine("Cost of goods", s.cost)
                AmountLine(
                    "Gross profit" + if (s.total - s.tax > 0) " · %.0f%%".format(profit / (s.total - s.tax) * 100) else "",
                    profit,
                    bold = true,
                    color = if (profit >= 0) LocalPosAccents.current.success else MaterialTheme.colorScheme.error,
                )
            }
            DetailTitle("Payments")
            if (s.tenders.isEmpty()) Text("No payment recorded", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            s.tenders.forEach { t ->
                Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    val c = methodColor(t.method)
                    Box(Modifier.size(30.dp).clip(CircleShape).background(c.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                        Icon(methodIcon(t.method), null, tint = c, modifier = Modifier.size(16.dp))
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(PosReport.methodLabel(t.method), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Text(Money.format(t.amount), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                }
            }
            if (s.refundRows.isNotEmpty()) {
                DetailTitle("Refunds & voids")
                s.refundRows.forEach { rf ->
                    Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(if (rf.type == "void") "Void" else "Refund", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                listOfNotNull(rf.at.atZone(ui.zone).format(DAY_TIME), rf.reason?.takeIf { it.isNotBlank() }).joinToString(" · "),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text("−" + Money.format(rf.amount), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            if (!ui.standalone) {
                DetailTitle("Back office")
                val (tone, icon) = statusTone(if (s.failed) SaleStatus.Failed else if (s.synced) SaleStatus.Paid else SaleStatus.Pending)
                Surface(shape = RoundedCornerShape(14.dp), color = tone.bg) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(icon, null, tint = tone.fg, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(
                            when {
                                s.failed -> "Rejected by the server" + (s.syncNote?.let { ": $it" } ?: "") + ". Open Sync to retry or discard."
                                s.synced -> "Synced to the back office."
                                else -> "Sold offline; waiting for the next sync."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = tone.fg,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Fact(label: String, value: String, icon: ImageVector, modifier: Modifier = Modifier) {
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainer, modifier = modifier) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(18.dp), tint = Royal)
            Spacer(Modifier.width(8.dp))
            Column {
                Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(value, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun DetailTitle(text: String) {
    Spacer(Modifier.height(18.dp))
    Text(text, style = MaterialTheme.typography.titleSmall)
    Spacer(Modifier.height(6.dp))
}

@Composable
private fun AmountLine(label: String, amount: Double, bold: Boolean = false, color: Color = MaterialTheme.colorScheme.onSurface) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal, modifier = Modifier.weight(1f))
        Text(Money.format(amount), style = MaterialTheme.typography.bodyMedium, fontWeight = if (bold) FontWeight.Bold else FontWeight.Medium, color = color)
    }
}

// ---------------------------------------------------------------------------
// Overview
// ---------------------------------------------------------------------------

private fun LazyListScope.overviewTab(r: PosReport.Result, ui: ReportUi, onTab: (ReportTab) -> Unit) {
    val f = ui.filter
    val singleDay = f.from == f.to
    item(key = "trend") {
        val values = series(r, singleDay, { it.amount }, { it.amount })
        val labels = series(r, singleDay, { "${it.label}:00" }, { it.date.format(DAY_LONG) })
        Section("Sales trend", if (singleDay) "Takings by hour — tap the chart to inspect" else "Takings by day — tap the chart to inspect", Icons.AutoMirrored.Outlined.TrendingUp) {
            if (r.count == 0) Empty() else TrendChart(values = values, labels = labels, color = Royal)
        }
    }
    item(key = "glance") {
        val net = r.gross - r.tax
        val margin = if (net > 0) r.profit / net * 100 else 0.0
        Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Metric("Net sales", Money.format(r.net), "after ${shortMoney(r.refunds)} refunds", Icons.Outlined.Payments, KpiBlue, Modifier.weight(1f))
                Metric("Gross margin", "%.0f%%".format(margin), "cost ${shortMoney(r.cogs)}", Icons.Outlined.Percent, KpiGreen, Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Metric("Avg ticket", Money.format(r.avgTicket), plural(r.count, "receipt"), Icons.AutoMirrored.Outlined.ReceiptLong, KpiPurple, Modifier.weight(1f))
                Metric("Items sold", qty(r.itemsSold), "%.1f per receipt".format(r.itemsPerSale), Icons.Outlined.Inventory2, chartColor(3), Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Metric("Refunds & voids", Money.format(r.refunds), "${plural(r.refundCount, "refund")} · ${plural(r.voidCount, "void")}", Icons.AutoMirrored.Outlined.Undo, chartColor(4), Modifier.weight(1f))
                Metric("Tax collected", Money.format(r.tax), "on ${shortMoney(r.gross)} sales", Icons.Outlined.AccountBalance, chartColor(7), Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Metric("Discounts", Money.format(r.lineDiscounts), "on item lines", Icons.Outlined.LocalOffer, chartColor(6), Modifier.weight(1f))
                Metric("Cash in drawer", Money.format(r.cash.net), "cash in − cash out", Icons.Outlined.Savings, ChartColors[0], Modifier.weight(1f))
            }
        }
    }
    item(key = "mix") {
        Section("Payment mix", "How customers paid", Icons.Outlined.CreditCard) {
            if (r.byMethod.isEmpty()) Empty() else Row(verticalAlignment = Alignment.CenterVertically) {
                Donut(
                    r.byMethod.map { it.amount },
                    shortMoney(r.byMethod.sumOf { it.amount }),
                    if (r.byMethod.size == 1) r.byMethod.first().label.lowercase() else "${r.byMethod.size} methods",
                    Modifier.width(130.dp),
                    colors = r.byMethod.map { methodColor(it.key) },
                )
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val total = r.byMethod.sumOf { it.amount }.coerceAtLeast(0.01)
                    r.byMethod.forEach { m ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Swatch(methodColor(m.key))
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(m.label, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${m.count} × · %.0f%%".format(m.amount / total * 100), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text(Money.bare(m.amount), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
    item(key = "hours") {
        Section("Busiest hours", null, Icons.Outlined.Schedule) {
            val peak = r.byHour.maxByOrNull { it.amount }
            if (peak == null || peak.amount <= 0) Empty() else {
                Text(
                    "Peak %s:00–%02d:00 · %s · %s".format(peak.label, (peak.key.toInt() + 1) % 24, plural(peak.count, "receipt"), Money.format(peak.amount)),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                HourBars(r.byHour.map { it.amount }, Royal)
            }
        }
    }
    if (!singleDay) {
        item(key = "days") {
            val trading = r.byDay.filter { it.count > 0 }
            val quiet = r.byDay.size - trading.size
            val best = trading.maxByOrNull { it.amount }
            Section(
                "Daily sales",
                plural(trading.size, "trading day") + (if (quiet > 0) " · $quiet without sales" else "") + (best?.let { " · best ${it.date.format(DAY)}" } ?: ""),
                Icons.Outlined.CalendarMonth,
            ) {
                if (trading.isEmpty()) Empty()
                val max = trading.maxOfOrNull { it.amount }?.coerceAtLeast(0.01) ?: 1.0
                trading.reversed().forEach { d ->
                    Column(Modifier.padding(vertical = 5.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(d.date.format(DAY_LONG), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                            Text(plural(d.count, "receipt"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(12.dp))
                            Text(Money.bare(d.amount), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.End, modifier = Modifier.widthIn(min = 88.dp))
                        }
                        Spacer(Modifier.height(4.dp))
                        ShareBar((d.amount / max).toFloat(), Royal)
                    }
                }
            }
        }
        item(key = "heat") {
            Section("Weekly rhythm", "When the till is busiest, by weekday and hour", Icons.Outlined.DateRange) { Heatmap(r.heat, KpiPurple) }
        }
    }
    item(key = "top") {
        Section("Top sellers", null, Icons.Outlined.Inventory2, action = { TextButton(onClick = { onTab(ReportTab.Items) }) { Text("All items") } }) {
            if (r.items.isEmpty()) Empty()
            val top = r.items.take(5)
            val max = top.maxOfOrNull { it.amount }?.coerceAtLeast(0.01) ?: 1.0
            top.forEachIndexed { i, it ->
                RankRow(i + 1, it.name, "${qty(it.qty)} sold · ${it.group}", Money.bare(it.amount), (it.amount / max).toFloat(), chartColor(i))
            }
        }
    }
    item(key = "cashiers") {
        Section("Cashier leaderboard", null, Icons.Outlined.Person) {
            if (r.byCashier.isEmpty()) Empty()
            val max = r.byCashier.maxOfOrNull { it.amount }?.coerceAtLeast(0.01) ?: 1.0
            r.byCashier.forEachIndexed { i, c ->
                Row(Modifier.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(38.dp).clip(CircleShape).background(chartColor(i).copy(alpha = 0.15f)), contentAlignment = Alignment.Center) {
                        Text(initials(c.label), color = chartColor(i), fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelLarge)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Row {
                            Text(c.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            Text(Money.bare(c.amount), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                        }
                        Text(
                            "${plural(c.count, "receipt")} · avg ${Money.bare(c.amount / c.count.coerceAtLeast(1))} · ${qty(c.qty)} items",
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(4.dp))
                        ShareBar((c.amount / max).toFloat(), chartColor(i))
                    }
                }
            }
        }
    }
    item(key = "types") {
        Section("Order types", null, Icons.Outlined.ShoppingBag) {
            if (r.byOrderType.isEmpty()) Empty()
            val total = r.byOrderType.sumOf { it.amount }.coerceAtLeast(0.01)
            // One stacked bar, then the legend.
            Row(Modifier.fillMaxWidth().height(14.dp).clip(RoundedCornerShape(7.dp))) {
                r.byOrderType.forEachIndexed { i, b ->
                    Box(Modifier.weight((b.amount / total).toFloat().coerceAtLeast(0.01f)).height(14.dp).background(chartColor(i + 2)))
                }
            }
            Spacer(Modifier.height(10.dp))
            r.byOrderType.forEachIndexed { i, b ->
                Row(Modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                    Swatch(chartColor(i + 2))
                    Spacer(Modifier.width(8.dp))
                    Text(b.label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Text("${b.count} · %.0f%%".format(b.amount / total * 100), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(12.dp))
                    Text(Money.bare(b.amount), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun Metric(label: String, value: String, hint: String, icon: ImageVector, accent: Color, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier,
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(accent.copy(alpha = 0.13f)), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = accent, modifier = Modifier.size(19.dp))
            }
            Spacer(Modifier.width(10.dp))
            Column {
                Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                BasicText(
                    value,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    autoSize = TextAutoSize.StepBased(minFontSize = 11.sp, maxFontSize = 16.sp, stepSize = 0.5.sp),
                )
                Text(hint, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Items, groups, shifts, cash flow
// ---------------------------------------------------------------------------

private enum class ItemSort(val label: String) { Revenue("Revenue"), Qty("Qty"), Profit("Profit"), Margin("Margin") }

@Composable
private fun ItemsSection(r: PosReport.Result) {
    var sort by rememberSaveable { mutableStateOf(ItemSort.Revenue) }
    var query by remember { mutableStateOf("") }
    val rows = r.items
        .filter { query.isBlank() || it.name.contains(query, true) || it.group.contains(query, true) }
        .sortedByDescending {
            when (sort) {
                ItemSort.Revenue -> it.amount
                ItemSort.Qty -> it.qty
                ItemSort.Profit -> it.profit
                ItemSort.Margin -> it.margin
            }
        }
    val max = rows.maxOfOrNull { it.amount }?.coerceAtLeast(0.01) ?: 1.0
    val total = r.items.sumOf { it.amount }.coerceAtLeast(0.01)
    Section("Items sold", "${r.items.size} products · ${qty(r.itemsSold)} units", Icons.Outlined.Inventory2) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Find an item or group") },
            leadingIcon = { Icon(Icons.Outlined.Search, null) },
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ItemSort.entries.forEach { s ->
                FilterChip(
                    selected = sort == s,
                    onClick = { sort = s },
                    label = { Text(s.label, maxLines = 1, softWrap = false) },
                    shape = RoundedCornerShape(999.dp),
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Royal, selectedLabelColor = Color.White),
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        if (rows.isEmpty()) Empty()
        rows.forEachIndexed { i, it ->
            Column(Modifier.padding(vertical = 7.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RankBadge(i + 1)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(it.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${it.group} · ${qty(it.qty)} sold · ${it.receipts} rcpt · %.1f%% of sales".format(it.amount / total * 100),
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(Money.bare(it.amount), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                        if (it.cost > 0) MarginPill(it.margin)
                    }
                }
                Spacer(Modifier.height(5.dp))
                ShareBar((it.amount / max).toFloat(), chartColor(i).takeIf { i < 3 } ?: Royal.copy(alpha = 0.55f))
            }
        }
    }
}

private fun LazyListScope.groupsTab(r: PosReport.Result, ui: ReportUi, actions: ReportActions) {
    item(key = "groups") {
        Section("Item group sales", "${r.groups.size} groups", Icons.Outlined.Category) {
            if (r.groups.isEmpty()) { Empty(); return@Section }
            val total = r.groups.sumOf { it.amount }.coerceAtLeast(0.01)
            Row(Modifier.fillMaxWidth().height(22.dp).clip(RoundedCornerShape(11.dp))) {
                r.groups.forEachIndexed { i, g ->
                    Box(Modifier.weight((g.amount / total).toFloat().coerceAtLeast(0.01f)).height(22.dp).background(chartColor(i)))
                }
            }
            Spacer(Modifier.height(10.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                r.groups.forEachIndexed { i, g ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Swatch(chartColor(i))
                        Spacer(Modifier.width(4.dp))
                        Text("${g.name} %.0f%%".format(g.amount / total * 100), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
    items(r.groups.withIndex().toList(), key = { "group-" + it.value.name }) { (i, g) -> GroupCard(i, g, r.groups.sumOf { it.amount }, ui, actions) }
}

@Composable
private fun GroupCard(i: Int, g: PosReport.GroupRow, total: Double, ui: ReportUi, actions: ReportActions) {
    var open by remember { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp).animateContentSize(),
        onClick = { open = !open },
    ) {
        Column {
            Box(Modifier.fillMaxWidth().height(4.dp).background(chartColor(i)))
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(g.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            "${g.items.size} items · ${qty(g.qty)} sold" + if (g.cost > 0) " · profit ${shortMoney(g.profit)}" else "",
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(Money.bare(g.amount), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text("%.1f%% of sales".format(g.amount / total.coerceAtLeast(0.01) * 100), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, if (open) "Collapse" else "Expand", Modifier.padding(start = 4.dp))
                }
                if (open) {
                    Spacer(Modifier.height(10.dp))
                    val max = g.items.maxOfOrNull { it.amount }?.coerceAtLeast(0.01) ?: 1.0
                    g.items.forEach { it ->
                        Column(Modifier.padding(vertical = 4.dp)) {
                            Row {
                                Text(it.name, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                Text("${qty(it.qty)} × ", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(Money.bare(it.amount), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                            }
                            Spacer(Modifier.height(3.dp))
                            ShareBar((it.amount / max).toFloat(), chartColor(i).copy(alpha = 0.7f))
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(onClick = { actions.onFilter(ui.filter.copy(group = g.name)) }, modifier = Modifier.fillMaxWidth()) {
                        Text("Filter report to ${g.name}")
                    }
                }
            }
        }
    }
}

private fun LazyListScope.shiftsTab(ui: ReportUi, actions: ReportActions) {
    if (ui.shifts.isEmpty()) item(key = "no-shifts") { EmptyState("No shifts in this period", "Shifts opened on this till appear here.") }
    items(ui.shifts, key = { "shift-" + it.session.id }) { s -> ShiftCard(s, ui, actions) }
}

@Composable
private fun ShiftCard(s: PosReportViewModel.ShiftRow, ui: ReportUi, actions: ReportActions) {
    val zone = ui.zone
    val open = s.session.status == "open"
    val opened = Instant.ofEpochMilli(s.session.openedAt).atZone(zone)
    val closed = s.session.closedAt?.let { Instant.ofEpochMilli(it).atZone(zone) }
    val mins = Duration.between(opened, closed ?: java.time.ZonedDateTime.now(zone)).toMinutes()
    val z = s.z
    val accents = LocalPosAccents.current
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, if (open) accents.success else MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(42.dp).clip(RoundedCornerShape(13.dp)).background(HeaderBrush), contentAlignment = Alignment.Center) {
                    Text(initials(s.cashier), color = Color.White, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(s.register, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(s.cashier, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        "${opened.format(DAY_TIME)} → ${closed?.format(if (closed.toLocalDate() == opened.toLocalDate()) TIME else DAY_TIME) ?: "now"} · ${mins / 60}h ${mins % 60}m",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Surface(shape = RoundedCornerShape(999.dp), color = if (open) accents.successContainer else MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Text(
                        if (open) "● Open" else "Closed",
                        color = if (open) accents.success else MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MiniStat("Sales", Money.bare(z?.salesTotal ?: 0.0), plural(z?.salesCount ?: 0, "receipt"), Modifier.weight(1f))
                MiniStat("Float", Money.bare(s.session.openingFloat), "opening", Modifier.weight(1f))
                MiniStat("Refunds", Money.bare(z?.refunds ?: 0.0), "in/out ${shortMoney(z?.payIn ?: 0.0)}/${shortMoney(z?.payOut ?: 0.0)}", Modifier.weight(1f))
            }
            if (s.byMethod.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    s.byMethod.forEach { m ->
                        val c = methodColor(m.key)
                        Surface(shape = RoundedCornerShape(999.dp), color = c.copy(alpha = 0.12f)) {
                            Text("${m.label} ${Money.bare(m.amount)}", color = c, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
                        }
                    }
                }
            }
            if (z != null) {
                Spacer(Modifier.height(12.dp))
                Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                    Row(Modifier.fillMaxWidth().padding(12.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text("Expected cash", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(Money.bare(z.expectedCash), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        }
                        Column(Modifier.weight(1f)) {
                            Text("Counted", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(z.counted?.let { Money.bare(it) } ?: "—", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        }
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                            Text("Variance", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            val v = z.variance
                            Text(
                                v?.let { (if (it > 0) "+" else "") + Money.bare(it) } ?: "—",
                                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold,
                                color = when {
                                    v == null -> MaterialTheme.colorScheme.onSurface
                                    kotlin.math.abs(v) < 0.5 -> accents.success
                                    else -> MaterialTheme.colorScheme.error
                                },
                            )
                        }
                    }
                }
                s.session.varianceReason?.takeIf { it.isNotBlank() }?.let {
                    Spacer(Modifier.height(6.dp))
                    Text("Reason: $it", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (ui.filter.sessionId != s.session.id) {
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = { actions.onFilter(ui.filter.copy(sessionId = s.session.id)) }) { Text("Report on this shift only") }
            }
        }
    }
}

private fun LazyListScope.cashTab(r: PosReport.Result, ui: ReportUi) {
    val c = r.cash
    val shift = ui.filter.sessionId?.let { id -> ui.shifts.firstOrNull { it.session.id == id } }
    item(key = "cash") {
        val accents = LocalPosAccents.current
        Section("Cash flow", if (shift != null) "Drawer for ${shift.register} · ${shift.cashier}" else "Drawer cash across all shifts in the period", Icons.Outlined.Payments) {
            val steps = buildList {
                if (shift != null) add(WaterStep("Float", shift.session.openingFloat, total = true))
                add(WaterStep("Cash sales", c.cashSales))
                add(WaterStep("Refunds", -c.cashRefunds))
                add(WaterStep("Pay-ins", c.payIns))
                add(WaterStep("Pay-outs", -c.payOuts))
                if (c.adjustments != 0.0) add(WaterStep("Adjust", c.adjustments))
                add(WaterStep(if (shift != null) "Drawer" else "Net", (shift?.session?.openingFloat ?: 0.0) + c.net, total = true))
            }
            Waterfall(steps)
            Spacer(Modifier.height(14.dp))
            CashLine("Cash sales (net of change)", c.cashSales, accents.success)
            CashLine("Cash refunds", -c.cashRefunds, ChartColors[4])
            CashLine("Pay-ins", c.payIns, accents.success)
            CashLine("Pay-outs & drawer expenses", -c.payOuts, ChartColors[4])
            if (c.adjustments != 0.0) CashLine("Adjustments", c.adjustments, chartColor(2))
            HorizontalDivider(Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.outlineVariant)
            CashLine("Net cash movement", c.net, MaterialTheme.colorScheme.onSurface, bold = true)
            shift?.z?.let { z ->
                CashLine("Expected in drawer", z.expectedCash, MaterialTheme.colorScheme.onSurface, bold = true)
                z.counted?.let { CashLine("Counted at close", it, MaterialTheme.colorScheme.onSurface) }
                z.variance?.let { CashLine("Over / short", it, if (kotlin.math.abs(it) < 0.5) accents.success else MaterialTheme.colorScheme.error, bold = true, signed = true) }
            }
            val nonCash = r.byMethod.filter { it.key != "cash" }
            if (nonCash.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                Text("Non-cash takings (not in the drawer)", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(4.dp))
                nonCash.forEach { m -> CashLine(m.label, m.amount, MaterialTheme.colorScheme.onSurface, signed = false, dot = methodColor(m.key)) }
            }
        }
    }
    item(key = "moves") {
        val accents = LocalPosAccents.current
        Section("Drawer movements", "${c.movements.size} pay-ins, pay-outs and adjustments", Icons.Outlined.Savings) {
            if (c.movements.isEmpty()) Empty("No pay-ins or pay-outs")
            c.movements.forEach { m ->
                val inflow = m.movementType == "pay_in" || (m.movementType == "adjustment" && m.amount >= 0)
                val tint = if (inflow) accents.success else ChartColors[4]
                Row(Modifier.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(34.dp).clip(CircleShape).background(tint.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                        Icon(if (inflow) Icons.AutoMirrored.Outlined.TrendingUp else Icons.AutoMirrored.Outlined.TrendingDown, null, tint = tint, modifier = Modifier.size(18.dp))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(m.reason?.takeIf { it.isNotBlank() } ?: m.movementType.replace('_', ' ').replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${Instant.ofEpochMilli(m.occurredAt).atZone(ui.zone).format(DAY_TIME)} · ${m.movementType.replace('_', '-')}",
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        (if (m.movementType == "pay_out") "−" else "+") + Money.bare(m.amount),
                        style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = tint,
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Bottom bar
// ---------------------------------------------------------------------------

@Composable
private fun BottomBar(canOpenSettings: Boolean, actions: ReportActions) {
    Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 10.dp) {
        Column {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(Modifier.fillMaxWidth().height(66.dp)) {
                NavItem(Icons.Outlined.Home, "Home", selected = false, onClick = actions.onHome)
                NavItem(Icons.Filled.BarChart, "Reports", selected = true, onClick = {})
                NavItem(Icons.Outlined.ShoppingCart, "Sales", selected = false, onClick = actions.onSales)
                if (canOpenSettings) NavItem(Icons.Outlined.Settings, "Settings", selected = false, onClick = actions.onSettings)
            }
        }
    }
}

@Composable
private fun RowScope.NavItem(icon: ImageVector, label: String, selected: Boolean, onClick: () -> Unit) {
    val tint = if (selected) Royal else MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        Modifier.weight(1f).fillMaxHeight().selectable(selected = selected, onClick = onClick, role = Role.Tab),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Bottom,
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(26.dp))
        Spacer(Modifier.height(2.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium, color = tint)
        Spacer(Modifier.height(7.dp))
        Box(
            Modifier
                .width(64.dp)
                .height(3.dp)
                .alpha(if (selected) 1f else 0f)
                .clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp))
                .background(Royal),
        )
    }
}

// ---------------------------------------------------------------------------
// Small building blocks
// ---------------------------------------------------------------------------

@Composable
private fun Section(
    title: String,
    subtitle: String? = null,
    icon: ImageVector? = null,
    action: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (icon != null) {
                    Box(Modifier.size(32.dp).clip(RoundedCornerShape(10.dp)).background(Royal.copy(alpha = 0.1f)), contentAlignment = Alignment.Center) {
                        Icon(icon, null, tint = Royal, modifier = Modifier.size(18.dp))
                    }
                    Spacer(Modifier.width(10.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleSmall)
                    subtitle?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                action?.invoke()
            }
            Spacer(Modifier.height(12.dp))
            content()
        }
    }
}

@Composable
private fun MiniStat(label: String, value: String, hint: String, modifier: Modifier = Modifier) {
    Column(modifier.clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainer).padding(10.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Text(hint, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun RankRow(rank: Int, name: String, sub: String, amount: String, fraction: Float, color: Color) {
    Column(Modifier.padding(vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RankBadge(rank)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(sub, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            Text(amount, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(4.dp))
        ShareBar(fraction, color)
    }
}

/** Gold, silver, bronze for the podium; plain after that. */
@Composable
private fun RankBadge(rank: Int) {
    val (bg, fg) = when (rank) {
        1 -> Color(0xFFD9B872) to Color(0xFF3B2F0B)
        2 -> Color(0xFFCBD5E1) to Color(0xFF1E293B)
        3 -> Color(0xFFE7B58A) to Color(0xFF4A2A10)
        else -> MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Box(Modifier.size(28.dp).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) {
        Text("$rank", color = fg, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun MarginPill(margin: Double) {
    val accents = LocalPosAccents.current
    val c = when { margin >= 50 -> accents.success; margin >= 20 -> accents.onWarningContainer; else -> MaterialTheme.colorScheme.error }
    Surface(shape = RoundedCornerShape(999.dp), color = c.copy(alpha = 0.12f)) {
        Text("%.0f%% margin".format(margin), color = c, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 8.dp, vertical = 1.dp))
    }
}

@Composable
private fun CashLine(label: String, amount: Double, color: Color, bold: Boolean = false, signed: Boolean = !bold, dot: Color? = null) {
    val sign = when {
        amount <= -0.005 -> "−"
        signed && amount >= 0.005 -> "+"
        else -> ""
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        if (dot != null) {
            Swatch(dot)
            Spacer(Modifier.width(8.dp))
        }
        Text(label, style = MaterialTheme.typography.bodyMedium, fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal, modifier = Modifier.weight(1f))
        Text(
            sign + Money.format(kotlin.math.abs(amount)),
            style = MaterialTheme.typography.bodyMedium, fontWeight = if (bold) FontWeight.Bold else FontWeight.Medium, color = color,
        )
    }
}

@Composable
private fun Empty(text: String = "Nothing sold in this view") {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 8.dp))
}

private fun rangeLabel(from: LocalDate, to: LocalDate, zone: ZoneId): String {
    val today = LocalDate.now(zone)
    return when {
        from == to && from == today -> "Today · ${from.format(DAY_LONG)}"
        from == to && from == today.minusDays(1) -> "Yesterday · ${from.format(DAY_LONG)}"
        from == to -> from.format(DAY_LONG)
        else -> "${from.format(DAY)} – ${to.format(DAY)} · ${Duration.between(from.atStartOfDay(), to.plusDays(1).atStartOfDay()).toDays()} days"
    }
}

private fun initials(name: String) = name.split(' ').filter { it.isNotBlank() }.take(2).joinToString("") { it.first().uppercase() }.ifBlank { "?" }

private fun plural(n: Int, word: String) = "%,d %s%s".format(n, word, if (n == 1) "" else "s")

private fun qty(v: Double) = if (v % 1.0 == 0.0) "%,.0f".format(v) else "%,.2f".format(v)

// ---------------------------------------------------------------------------
// Sheets: alerts, period, filters, custom range
// ---------------------------------------------------------------------------

@Composable
private fun AttentionSheet(items: List<PosReportViewModel.Attention>, onGo: (AttentionTarget) -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        AttentionList(items, onGo)
    }
}

/** The bell's sheet: each alert leads to the receipts or shifts behind it. */
@Composable
internal fun AttentionList(items: List<PosReportViewModel.Attention>, onGo: (AttentionTarget) -> Unit) {
    run {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
            Text("Needs attention", style = MaterialTheme.typography.headlineSmall)
            Text(
                if (items.isEmpty()) "All clear for this period." else "${plural(items.size, "thing")} to look at in this period.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(14.dp))
            if (items.isEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 12.dp)) {
                    Icon(Icons.Outlined.TaskAlt, null, tint = LocalPosAccents.current.success, modifier = Modifier.size(28.dp))
                    Spacer(Modifier.width(10.dp))
                    Text("Every receipt is synced and every drawer counted up.", style = MaterialTheme.typography.bodyMedium)
                }
            }
            items.forEach { a ->
                val tint = if (a.severe) MaterialTheme.colorScheme.error else LocalPosAccents.current.warning
                Surface(
                    onClick = { onGo(a.target) },
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
                ) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(38.dp).clip(CircleShape).background(tint.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                            Icon(if (a.severe) Icons.Outlined.ErrorOutline else Icons.Outlined.WarningAmber, null, tint = tint, modifier = Modifier.size(20.dp))
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(a.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                            Text(a.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, "Show", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun PeriodSheet(ui: ReportUi, onPreset: (Preset) -> Unit, onPickDates: () -> Unit, onDismiss: () -> Unit) {
    val today = LocalDate.now(ui.zone)
    fun hint(p: Preset) = when (p) {
        Preset.Yesterday -> today.minusDays(1).format(DAY_LONG)
        Preset.Last7 -> "${today.minusDays(6).format(DAY)} – ${today.format(DAY)}"
        Preset.Last30 -> "${today.minusDays(29).format(DAY)} – ${today.format(DAY)}"
        Preset.LastMonth -> today.minusMonths(1).let { "${it.withDayOfMonth(1).format(DAY)} – ${it.withDayOfMonth(it.lengthOfMonth()).format(DAY)}" }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
            Text("Choose a period", style = MaterialTheme.typography.headlineSmall)
            Text("A quick pick, or any dates you like.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(12.dp))
            Preset.entries.forEach { p -> PeriodOption(p.label, hint(p), ui.preset == p, Icons.Outlined.DateRange) { onPreset(p) } }
            PeriodOption(
                "Pick dates…",
                if (ui.period == Period.Custom && ui.preset == null) ui.customLabel else "From one day to another",
                ui.period == Period.Custom && ui.preset == null,
                Icons.Outlined.EditCalendar,
                onPickDates,
            )
        }
    }
}

@Composable
private fun PeriodOption(label: String, hint: String, selected: Boolean, icon: ImageVector, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = Royal, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (selected) Icon(Icons.Outlined.Check, "Selected", tint = Royal)
        }
    }
}

@Composable
private fun FilterSheet(ui: ReportUi, actions: ReportActions, onDismiss: () -> Unit) {
    var draft by remember { mutableStateOf(ui.filter) }
    val o = ui.options
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Text("Filter report", style = MaterialTheme.typography.headlineSmall)
            Text("Combine any of these; the period stays as picked.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FilterGroup("Shift", o.shifts, draft.sessionId) { draft = draft.copy(sessionId = it) }
            FilterGroup("Cashier", o.cashiers, draft.cashierId) { draft = draft.copy(cashierId = it) }
            FilterGroup("Payment method", o.methods, draft.method) { draft = draft.copy(method = it) }
            FilterGroup("Order type", o.orderTypes, draft.orderType) { draft = draft.copy(orderType = it) }
            FilterGroup("Item group", o.groups, draft.group) { draft = draft.copy(group = it) }
            if (listOf(o.shifts, o.cashiers, o.methods, o.orderTypes, o.groups).all { it.isEmpty() }) {
                Spacer(Modifier.height(16.dp))
                Text("Nothing to filter by in this period yet.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(
                    onClick = { draft = draft.copy(sessionId = null, cashierId = null, method = null, orderType = null, group = null) },
                    modifier = Modifier.weight(1f),
                ) { Text("Reset") }
                Button(onClick = { actions.onFilter(draft); onDismiss() }, modifier = Modifier.weight(1f)) { Text("Apply") }
            }
        }
    }
}

@Composable
private fun FilterGroup(title: String, options: List<PosReportViewModel.Option>, selected: String?, onPick: (String?) -> Unit) {
    if (options.isEmpty()) return
    Spacer(Modifier.height(16.dp))
    Text(title, style = MaterialTheme.typography.titleSmall)
    Spacer(Modifier.height(6.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FilterChip(selected = selected == null, onClick = { onPick(null) }, label = { Text("All") }, shape = RoundedCornerShape(999.dp))
        options.forEach { opt ->
            FilterChip(
                selected = selected == opt.id,
                onClick = { onPick(if (selected == opt.id) null else opt.id) },
                label = { Text(opt.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                shape = RoundedCornerShape(999.dp),
                colors = FilterChipDefaults.filterChipColors(selectedContainerColor = MaterialTheme.colorScheme.primaryContainer),
            )
        }
    }
}

@Composable
private fun RangeDialog(ui: ReportUi, actions: ReportActions, onDismiss: () -> Unit) {
    fun millis(d: LocalDate) = d.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
    fun date(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate()
    val state = rememberDateRangePickerState(
        initialSelectedStartDateMillis = millis(ui.filter.from),
        initialSelectedEndDateMillis = millis(ui.filter.to),
    )
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                enabled = state.selectedStartDateMillis != null,
                onClick = {
                    val start = state.selectedStartDateMillis ?: return@TextButton
                    actions.onRange(date(start), date(state.selectedEndDateMillis ?: start))
                    onDismiss()
                },
            ) { Text("Apply") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    ) {
        DateRangePicker(state = state, modifier = Modifier.weight(1f), title = { Text("Report period", modifier = Modifier.padding(start = 24.dp, top = 16.dp)) })
    }
}
