@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)

package com.poscafe.pos.ui.screens.report

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material.icons.outlined.EditCalendar
import androidx.compose.material.icons.outlined.Today
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.poscafe.pos.data.repo.PosReport
import com.poscafe.pos.ui.components.Money
import com.poscafe.pos.ui.screens.report.PosReportViewModel.Period
import com.poscafe.pos.ui.screens.report.PosReportViewModel.Preset
import com.poscafe.pos.ui.theme.LocalPosAccents
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.abs

/*
 * Pieces the POS report and the summary share: header colours, the period chips with their quick picks and date
 * range, filter chips, section cards and the change badge.
 */

/** Royal-blue header; white text is 5.2:1 or better on every stop. */
internal val HeaderBrush = Brush.linearGradient(
    listOf(Color(0xFF1E40AF), Color(0xFF1D4ED8), Color(0xFF2563EB)),
    start = Offset(0f, Float.POSITIVE_INFINITY),
    end = Offset(Float.POSITIVE_INFINITY, 0f),
)

/** Selected chips, tabs and links (white text 5.2:1). */
internal val Royal = Color(0xFF2563EB)

internal val KpiBlue = Color(0xFF2563EB)
internal val KpiGreen = Color(0xFF059669)
internal val KpiPurple = Color(0xFF7C3AED)

internal val DAY = DateTimeFormatter.ofPattern("d MMM")
internal val DAY_LONG = DateTimeFormatter.ofPattern("EEE d MMM")

/**
 * One row of chips, as in the design: when they all fit, the spare room is shared out so the row runs edge to edge
 * like the search field below it; on a narrow phone it scrolls sideways instead.
 */
@Composable
internal fun FitOrScrollRow(scroll: ScrollState, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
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
internal fun LayoutCoordinates.span(): IntRange = positionInParent().x.toInt().let { x -> x..(x + size.width) }

/**
 * Scrolls a chip or tab row so the selected entry is fully on screen — when it is picked from elsewhere (an alert
 * opening Shifts, a quick pick relabelling Custom) it may sit past the edge.
 */
@Composable
internal fun <K> KeepInView(scroll: ScrollState, spans: Map<K, IntRange>, selected: K) {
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

@Composable
internal fun PeriodChips(period: Period, customLabel: String, onPick: (Period) -> Unit) {
    val scroll = rememberScrollState()
    val spans = remember { HashMap<Period, IntRange>() }
    KeepInView(scroll, spans, period)
    FitOrScrollRow(scroll, Modifier.padding(vertical = 4.dp)) {
        Period.entries.forEach { p ->
            val selected = period == p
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
                        if (p == Period.Custom) customLabel else p.label,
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
internal fun PeriodSheet(
    zone: ZoneId,
    period: Period,
    preset: Preset?,
    customLabel: String,
    onPreset: (Preset) -> Unit,
    onPickDates: () -> Unit,
    onDismiss: () -> Unit,
) {
    val today = LocalDate.now(zone)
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
            Preset.entries.forEach { p -> PeriodOption(p.label, hint(p), preset == p, Icons.Outlined.DateRange) { onPreset(p) } }
            PeriodOption(
                "Pick dates…",
                if (period == Period.Custom && preset == null) customLabel else "From one day to another",
                period == Period.Custom && preset == null,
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
internal fun RangeDialog(from: LocalDate, to: LocalDate, onRange: (LocalDate, LocalDate) -> Unit, onDismiss: () -> Unit) {
    fun millis(d: LocalDate) = d.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
    fun date(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate()
    val state = rememberDateRangePickerState(
        initialSelectedStartDateMillis = millis(from),
        initialSelectedEndDateMillis = millis(to),
    )
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                enabled = state.selectedStartDateMillis != null,
                onClick = {
                    val start = state.selectedStartDateMillis ?: return@TextButton
                    onRange(date(start), date(state.selectedEndDateMillis ?: start))
                    onDismiss()
                },
            ) { Text("Apply") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    ) {
        DateRangePicker(state = state, modifier = Modifier.weight(1f), title = { Text("Report period", modifier = Modifier.padding(start = 24.dp, top = 16.dp)) })
    }
}

@Composable
internal fun FilterGroup(title: String, options: List<PosReportViewModel.Option>, selected: String?, onPick: (String?) -> Unit) {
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
internal fun FilterPill(label: String, onRemove: () -> Unit) {
    InputChip(
        selected = true,
        onClick = onRemove,
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 180.dp)) },
        trailingIcon = { Icon(Icons.Outlined.Close, "Remove", Modifier.size(16.dp)) },
        shape = RoundedCornerShape(999.dp),
    )
}

@Composable
internal fun Section(
    title: String,
    subtitle: String? = null,
    icon: ImageVector? = null,
    accent: Color = Royal,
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
                    Box(Modifier.size(32.dp).clip(RoundedCornerShape(10.dp)).background(accent.copy(alpha = 0.1f)), contentAlignment = Alignment.Center) {
                        Icon(icon, null, tint = accent, modifier = Modifier.size(18.dp))
                    }
                    Spacer(Modifier.width(10.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleSmall)
                    // Direction from the words, so "7 expenses recorded…" keeps its number in front on a right-to-left phone.
                    subtitle?.let {
                        Text(it, style = MaterialTheme.typography.labelSmall.copy(textDirection = TextDirection.Content), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                action?.invoke()
            }
            Spacer(Modifier.height(12.dp))
            content()
        }
    }
}

@Composable
internal fun MiniStat(label: String, value: String, hint: String, modifier: Modifier = Modifier) {
    Column(modifier.clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainer).padding(10.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Text(hint, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** "↑ +12.5%" green, "↓ −3.0%" red; "New" when there was nothing before. Holds its line while loading.
 * For costs pass [upIsGood] = false: a rise then shows red. */
@Composable
internal fun Delta(now: Double?, before: Double?, empty: String = "No sales yet", upIsGood: Boolean = true, fresh: String = "New") {
    val accents = LocalPosAccents.current
    val style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
    if (now == null || before == null) {
        Text(" ", style = style)
        return
    }
    val pct = PosReport.change(now, before)
    if (pct == null) {
        Text(if (kotlin.math.abs(now) >= 0.005) fresh else empty, style = style, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        return
    }
    val up = pct >= 0
    val color = if (up == upIsGood) accents.success else MaterialTheme.colorScheme.error
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(if (up) Icons.Outlined.ArrowUpward else Icons.Outlined.ArrowDownward, null, Modifier.size(14.dp), tint = color)
        Spacer(Modifier.width(2.dp))
        Text(
            (if (up) "+" else "−") + "%.1f%%".format(java.util.Locale.US, kotlin.math.abs(pct)),
            // A figure reads left to right everywhere: "+13.5%", never "13.5%+".
            style = style.copy(textDirection = TextDirection.Ltr), color = color, maxLines = 1,
        )
    }
}

/** Hourly points around the trading hours of a day, else one point per day. */
internal fun <T> series(r: PosReport.Result, singleDay: Boolean, hour: (PosReport.Bucket) -> T, day: (PosReport.DayRow) -> T): List<T> =
    if (singleDay) {
        val hours = r.byHour.filter { it.count > 0 }.map { it.key.toInt() }
        // One empty hour either side, so a single busy hour reads as a peak, not a cliff.
        val span = if (hours.isEmpty()) (8..20) else ((hours.min() - 1).coerceAtLeast(0)..(hours.max() + 1).coerceAtMost(23))
        span.map { hour(r.byHour[it]) }
    } else {
        r.byDay.map(day)
    }

internal fun plural(n: Int, word: String) = "%,d %s%s".format(java.util.Locale.US, n, word, if (n == 1) "" else "s")

/**
 * The blue band a report opens with: gradient, two soft rings, a thin progress line while it reloads, and the
 * sheet's rounded top. [content] is the title row.
 */
@Composable
internal fun ReportHeaderBand(loading: Boolean, content: @Composable () -> Unit) {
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
        content()
        if (loading) {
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

/** "Today · Mon 21 Dec", "Yesterday · …", or "14 Dec – 21 Dec · 8 days". */
internal fun rangeLabel(from: LocalDate, to: LocalDate, zone: ZoneId): String {
    val today = LocalDate.now(zone)
    return when {
        from == to && from == today -> "Today · ${from.format(DAY_LONG)}"
        from == to && from == today.minusDays(1) -> "Yesterday · ${from.format(DAY_LONG)}"
        from == to -> from.format(DAY_LONG)
        else -> "${from.format(DAY)} – ${to.format(DAY)} · ${Duration.between(from.atStartOfDay(), to.plusDays(1).atStartOfDay()).toDays()} days"
    }
}

/** "UGX 12,500", or "−UGX 12,500" below zero: the sign leads, as on the rest of the till. */
internal fun signedMoney(v: Double): String = if (v < -0.005) "−" + Money.format(abs(v)) else Money.format(abs(v))

/**
 * Sales, refunds and net sales on three lines, each label joined to its amount by dots as on a till slip: what was
 * sold, what went back, what is left. Refunds carry a minus, in red when there are any. Null (still loading) shows "—".
 */
@Composable
internal fun SalesStatement(sales: Double?, refunds: Double?, net: Double?, modifier: Modifier = Modifier) {
    val anyBack = (refunds ?: 0.0) > 0.005
    Column(modifier) {
        LeaderRow("Sales", sales?.let(::signedMoney) ?: "—")
        LeaderRow(
            "Refunds",
            when {
                refunds == null -> "—"
                anyBack -> "−" + Money.format(refunds)
                else -> Money.format(0.0)
            },
            valueColor = if (anyBack) MaterialTheme.colorScheme.error else Color.Unspecified,
        )
        HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant)
        LeaderRow("Net sales", net?.let(::signedMoney) ?: "—", strong = true)
    }
}

/**
 * A label, a line of dots and an amount. The amount always shows in full; a label too long for the line is cut short.
 * The dots sit on the text's baseline, the row mirrors on a right-to-left phone, and a screen reader reads it as one.
 */
@Composable
internal fun LeaderRow(label: String, value: String, valueColor: Color = Color.Unspecified, strong: Boolean = false) {
    val dots = MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)
    Layout(
        content = {
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (strong) FontWeight.SemiBold else FontWeight.Normal,
                color = if (strong) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Canvas(Modifier) {
                val r = 1.dp.toPx()
                val step = 4.5.dp.toPx()
                var x = r
                while (x <= size.width - r) {
                    drawCircle(dots, r, Offset(x, size.height - r))
                    x += step
                }
            }
            Text(
                value,
                style = (if (strong) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium)
                    .copy(textDirection = TextDirection.Ltr),
                fontWeight = if (strong) FontWeight.Bold else FontWeight.SemiBold,
                color = valueColor,
                maxLines = 1,
            )
        },
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp).semantics(mergeDescendants = true) {},
    ) { (labelM, dotsM, valueM), constraints ->
        val gap = 6.dp.roundToPx()
        val minDots = 10.dp.roundToPx()
        val dotHeight = 2.dp.roundToPx()
        val v = valueM.measure(Constraints(maxWidth = constraints.maxWidth))
        val room = if (constraints.hasBoundedWidth) constraints.maxWidth - v.width - 2 * gap - minDots else Constraints.Infinity
        val l = labelM.measure(Constraints(maxWidth = room.coerceAtLeast(0)))
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth else l.width + v.width + 2 * gap + minDots
        val d = dotsM.measure(Constraints.fixed((width - l.width - v.width - 2 * gap).coerceAtLeast(0), dotHeight))
        // Label and amount share one baseline, whatever their sizes; the dots rest on it.
        fun baseline(p: androidx.compose.ui.layout.Placeable) = p[FirstBaseline].takeIf { it != AlignmentLine.Unspecified } ?: p.height
        val base = maxOf(baseline(l), baseline(v))
        val height = maxOf(base - baseline(l) + l.height, base - baseline(v) + v.height)
        layout(width, height) {
            l.placeRelative(0, base - baseline(l))
            d.placeRelative(l.width + gap, base - dotHeight)
            v.placeRelative(width - v.width, base - baseline(v))
        }
    }
}
