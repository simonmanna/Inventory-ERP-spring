package com.poscafe.pos.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Print
import androidx.compose.material.icons.outlined.ReceiptLong
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.dao.MenuDao
import com.poscafe.pos.data.local.dao.RefundDao
import com.poscafe.pos.data.local.dao.SaleDao
import com.poscafe.pos.data.local.entity.LocalSaleEntity
import com.poscafe.pos.data.repo.AuthRepository
import com.poscafe.pos.data.repo.CartEngine
import com.poscafe.pos.data.repo.RefundRepository
import com.poscafe.pos.data.repo.ReceiptEquivalent
import com.poscafe.pos.data.repo.SaleRepository
import com.poscafe.pos.data.repo.TillCurrencyEngine
import com.poscafe.pos.data.repo.TillPayment
import com.poscafe.pos.printing.ReceiptPrinter
import com.poscafe.pos.ui.components.EmptyState
import com.poscafe.pos.ui.components.KVRow
import com.poscafe.pos.ui.components.Money
import com.poscafe.pos.ui.components.StatusPill
import com.poscafe.pos.ui.theme.LocalPosAccents
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class OrdersViewModel @Inject constructor(
    saleDao: SaleDao,
    private val menuDao: MenuDao,
    private val printer: ReceiptPrinter,
    private val auth: AuthRepository,
    private val refunds: RefundRepository,
    private val refundDao: RefundDao,
    val config: DeviceConfig,
) : ViewModel() {
    val sales: StateFlow<List<LocalSaleEntity>> =
        saleDao.recent(100).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    data class ParsedSale(
        val lines: List<CartEngine.CartLine>,
        val tenders: List<TillPayment.Stored>,
        /** ADR-S106: the change by currency, when another one was part of the sale. */
        val change: List<TillCurrencyEngine.ChangeLeg> = emptyList(),
    )

    /** A refund/void awaiting a manager PIN. kind = "refund" | "void". */
    data class PinPrompt(val sale: LocalSaleEntity, val kind: String)

    var detail by mutableStateOf<Pair<LocalSaleEntity, ParsedSale>?>(null); private set
    var printMessage by mutableStateOf<String?>(null); private set
    var refundedSaleIds by mutableStateOf<Set<String>>(emptySet()); private set
    /** Per line of the open sale: what is still refundable (Phase I6 partial refunds). */
    var refundable by mutableStateOf<List<RefundRepository.Refundable>>(emptyList()); private set
    var pinPrompt by mutableStateOf<PinPrompt?>(null); private set
    var actionMessage by mutableStateOf<String?>(null); private set
    /** The PIN is being checked and the refund recorded: a second tap must not record it again. */
    var refunding by mutableStateOf(false); private set

    private val json = Json { ignoreUnknownKeys = true }

    fun openDetail(sale: LocalSaleEntity) {
        viewModelScope.launch {
            detail = sale to parse(sale)
            loadRefundable(sale.id)
        }
    }

    private suspend fun loadRefundable(saleId: String) {
        refundable = refunds.refundable(saleId)
        val any = refundDao.forSale(saleId).any { it.syncStatus != "discarded" }
        if (any && refundable.all { it.remaining <= 0.0 }) refundedSaleIds = refundedSaleIds + saleId
    }

    /** Has the open sale been partly refunded already (a void is then no longer possible)? */
    val partlyRefunded: Boolean get() = refundable.any { it.remaining < it.sold }

    fun closeDetail() { detail = null; printMessage = null; pinPrompt = null; actionMessage = null }

    /** Ask for a manager PIN before a refund/void. */
    fun requestAction(kind: String) {
        val sale = detail?.first ?: return
        actionMessage = null
        pinPrompt = PinPrompt(sale, kind)
    }

    fun cancelPin() { pinPrompt = null }

    /**
     * Verify the manager override PIN on-device, then queue the refund/void op.
     * The sale row is unchanged (device wins); the server reverses GL + restocks
     * + returns drawer cash when the op replays.
     */
    fun confirmAction(reason: String, pin: String, quantities: Map<Int, Double>, disposition: String) {
        val prompt = pinPrompt ?: return
        val cashier = auth.current ?: return
        if (refunding) return
        refunding = true
        viewModelScope.launch {
            actionMessage = null
            if (reason.isBlank()) {
                actionMessage = "Enter a reason"
                return@launch
            }
            val mgr = auth.verifyOverridePin(pin)
            if (mgr.isFailure) {
                actionMessage = mgr.exceptionOrNull()?.message ?: "PIN rejected"
                return@launch
            }
            val override = mgr.getOrThrow()
            runCatching {
                if (prompt.kind == "void") {
                    refunds.void(cashier.userId, prompt.sale.id, reason, override.userId, pin, disposition)
                } else {
                    val lines = quantities.filterValues { it > 0.0 }
                        .map { (i, q) -> RefundRepository.RefundLine(i, q) }
                    refunds.refund(cashier.userId, prompt.sale.id, reason, override.userId, pin, lines, disposition)
                }
            }.onSuccess { done ->
                loadRefundable(prompt.sale.id)
                pinPrompt = null
                printMessage = listOfNotNull(
                    RefundRepository.handBack(done, config.currencyCode),
                    if (prompt.kind == "void") "Sale voided — queued for sync" else "Refund queued for sync",
                ).joinToString(". ")
                // Cash goes back through the drawer: open it once the refund is recorded. A printer that does not
                // answer never undoes the record.
                if (done.paysCash) {
                    config.printerTarget()?.let { target ->
                        runCatching { printer.kickDrawer(target) }
                            .onFailure { printMessage = "$printMessage — drawer did not open: ${it.message}" }
                    }
                }
            }.onFailure { actionMessage = it.message ?: "Failed" }
        }.invokeOnCompletion { refunding = false }
    }

    /** Rebuild cart lines from the stored checkout payload. Accompaniment
     *  names/prices are re-resolved from the catalog (ids only in the payload). */
    private suspend fun parse(sale: LocalSaleEntity): ParsedSale {
        val lines = json.parseToJsonElement(sale.linesJson).jsonArray.map { el ->
            val o = el.jsonObject
            val accIds = o["accompanimentOptionIds"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
            val accs = if (accIds.isEmpty()) emptyList() else menuDao.accompanimentOptionsByIds(accIds)
                .map { CartEngine.AccompanimentSel(it.id, it.name, it.priceImpact) }
            CartEngine.CartLine(
                lineId = UUID.randomUUID().toString(),
                menuItemId = o["menuItemId"]?.jsonPrimitive?.content,
                name = o["description"]?.jsonPrimitive?.content ?: "Item",
                quantity = o["quantity"]?.jsonPrimitive?.doubleOrNull ?: 1.0,
                baseUnitPrice = o["unitPrice"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                discountPercent = o["discountPercent"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                modifiers = o["modifiers"]?.jsonArray?.map { m ->
                    val mo = m.jsonObject
                    CartEngine.ModifierSel(
                        modifierId = mo["modifierId"]?.jsonPrimitive?.content ?: "",
                        name = mo["name"]?.jsonPrimitive?.content ?: "",
                        priceDelta = mo["priceDelta"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                    )
                } ?: emptyList(),
                accompaniments = accs,
                note = o["note"]?.jsonPrimitive?.content,
            )
        }
        return ParsedSale(lines, TillPayment.paidOf(sale.tendersJson, sale.total), TillPayment.changeOf(sale.changeJson))
    }

    fun reprint() {
        val (sale, parsed) = detail ?: return
        val target = config.printerTarget() ?: run { printMessage = "No printer configured (More → Receipt printer)"; return }
        viewModelScope.launch {
            printMessage = null
            val completed = SaleRepository.CompletedSale(
                localId = sale.id,
                provisionalNumber = sale.provisionalNumber,
                // The figures of the sale itself: its tax, service charge, order discount and rounding are not in the lines.
                totals = CartEngine.totals(parsed.lines).copy(subtotal = sale.subtotal, taxTotal = sale.taxAmount, total = sale.total),
                occurredAt = Instant.ofEpochMilli(sale.occurredAt),
                rounding = sale.roundingAmount ?: 0.0,
                changeLegs = parsed.change,
                tip = TillPayment.tipOf(parsed.tenders),
                equivalent = ReceiptEquivalent.parse(sale.secondCurrencyJson),
            )
            runCatching {
                printer.printReceipt(
                    target = target,
                    header = config.receiptHeader(),
                    sale = completed,
                    lines = parsed.lines,
                    tenders = parsed.tenders.map { it.tender(config.currencyDecimals) },
                    cashierName = auth.current?.displayName ?: "",
                    offline = sale.finalInvoiceNumber == null && !config.standalone,
                    finalNumber = sale.finalInvoiceNumber,
                    footer = config.receiptFooter,
                    reprint = true,
                )
            }.onSuccess { printMessage = "Sent to printer" }
                .onFailure { printMessage = "Print failed: ${it.message}" }
        }
    }
}

/** Recent sales made on THIS device, with their journey to the server. */
@Composable
fun OrdersScreen(onMenu: (() -> Unit)? = null, vm: OrdersViewModel = hiltViewModel()) {
    val sales by vm.sales.collectAsStateWithLifecycle()
    val zone = remember { ZoneId.systemDefault() }
    val timeFmt = remember { DateTimeFormatter.ofPattern("EEE d MMM · HH:mm").withZone(zone) }
    val cardFmt = remember { DateTimeFormatter.ofPattern("HH:mm").withZone(zone) }
    val dayFmt = remember { DateTimeFormatter.ofPattern("EEE d MMM") }
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(OrderFilter.All) }
    val standalone = vm.config.standalone
    val shown = remember(sales, query, filter) {
        val q = query.trim()
        sales.filter { s ->
            filter.matches(s.syncStatus) && (
                q.isEmpty() || s.provisionalNumber.contains(q, ignoreCase = true) ||
                    s.finalInvoiceNumber?.contains(q, ignoreCase = true) == true
                )
        }
    }
    // Newest first already, so the days come out in order.
    val days = remember(shown) { shown.groupBy { Instant.ofEpochMilli(it.occurredAt).atZone(zone).toLocalDate() } }
    val today = remember(sales) { LocalDate.now(zone) }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            onMenu?.let {
                IconButton(onClick = it) { Icon(Icons.Filled.Menu, "Menu") }
            }
            Text("Orders", style = MaterialTheme.typography.headlineSmall)
        }
        if (sales.isEmpty()) {
            EmptyState(
                icon = Icons.Outlined.ReceiptLong,
                title = "No orders yet",
                subtitle = "Sales made on this device show up here instantly.",
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Search receipt number", maxLines = 1) },
                leadingIcon = { Icon(Icons.Filled.Search, null, modifier = Modifier.size(20.dp)) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) { Icon(Icons.Filled.Close, "Clear search") }
                    }
                },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            )
            // Sync state only exists against a server; a standalone till has nothing to filter by.
            if (!standalone) {
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OrderFilter.entries.forEach { f ->
                        val n = if (f == OrderFilter.All) sales.size else sales.count { f.matches(it.syncStatus) }
                        CategoryChip(if (f == OrderFilter.All) f.label else "${f.label} · $n", filter == f) { filter = f }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            if (shown.isEmpty()) {
                EmptyState(
                    icon = Icons.Outlined.ReceiptLong,
                    title = "Nothing matches",
                    subtitle = "Try another receipt number or filter.",
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 16.dp),
                ) {
                    days.forEach { (day, list) ->
                        item(key = "day-$day") {
                            // Rejected and discarded sales never reached the books; leave them out of the day's takings.
                            val counted = list.filter { it.syncStatus != "failed" && it.syncStatus != "discarded" }
                            DayHeader(
                                label = when (day) {
                                    today -> "Today"
                                    today.minusDays(1) -> "Yesterday"
                                    else -> dayFmt.format(day)
                                },
                                summary = "${counted.size} ${if (counted.size == 1) "order" else "orders"} · " +
                                    Money.format(counted.sumOf { it.total }),
                            )
                        }
                        items(list, key = { it.id }) { sale ->
                            SaleCard(sale, cardFmt, standalone = standalone, onClick = { vm.openDetail(sale) })
                        }
                    }
                }
            }
        }
    }

    vm.detail?.let { (sale, parsed) ->
        SaleDetailDialog(
            sale = sale,
            parsed = parsed,
            timeFmt = timeFmt,
            printMessage = vm.printMessage,
            refunded = sale.id in vm.refundedSaleIds,
            partlyRefunded = vm.partlyRefunded,
            canRefund = sale.syncStatus != "failed" && sale.syncStatus != "discarded",
            onRefund = { vm.requestAction("refund") },
            onVoid = { vm.requestAction("void") },
            onReprint = { vm.reprint() },
            onDismiss = { vm.closeDetail() },
        )
    }

    vm.pinPrompt?.let { prompt ->
        OverridePinDialog(
            kind = prompt.kind,
            refundable = vm.refundable,
            paidInOther = vm.detail?.second?.tenders.orEmpty().any { it.method == "cash" && it.currency != null },
            message = vm.actionMessage,
            busy = vm.refunding,
            onConfirm = { reason, pin, qty, disposition -> vm.confirmAction(reason, pin, qty, disposition) },
            onDismiss = { vm.cancelPin() },
        )
    }
}

/** Which sales the list shows, by where they are on their way to the server. */
private enum class OrderFilter(val label: String) {
    All("All"),
    Pending("Pending"),
    Problems("Problems"),
    ;

    fun matches(status: String): Boolean = when (this) {
        All -> true
        Problems -> status == "failed" || status == "discarded"
        Pending -> status !in setOf("pushed", "synced", "applied", "failed", "discarded")
    }
}

@Composable
private fun DayHeader(label: String, summary: String) {
    Row(
        Modifier.fillMaxWidth().padding(top = 6.dp, start = 4.dp, end = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        Text(summary, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SaleCard(
    sale: LocalSaleEntity,
    timeFmt: DateTimeFormatter,
    standalone: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        shadowElevation = 1.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    sale.finalInvoiceNumber ?: sale.provisionalNumber,
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    Money.format(sale.total),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "${timeFmt.format(Instant.ofEpochMilli(sale.occurredAt))} · ${
                        sale.orderType.replace('_', ' ').replaceFirstChar { it.uppercase() }
                    }",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!standalone) SyncBadge(sale.syncStatus)
            }
            sale.lastError?.takeIf { sale.syncStatus == "failed" || sale.syncStatus == "discarded" }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun SyncBadge(status: String) {
    val accents = LocalPosAccents.current
    when (status) {
        "pushed", "synced", "applied" -> StatusPill("Synced", accents.success, accents.successContainer)
        "failed" -> StatusPill("Rejected", MaterialTheme.colorScheme.onErrorContainer, MaterialTheme.colorScheme.errorContainer)
        "discarded" -> StatusPill("Discarded", MaterialTheme.colorScheme.onSurfaceVariant, MaterialTheme.colorScheme.surfaceContainerHigh)
        else -> StatusPill("Pending sync", accents.warning, accents.warningContainer)
    }
}

@Composable
private fun SaleDetailDialog(
    sale: LocalSaleEntity,
    parsed: OrdersViewModel.ParsedSale,
    timeFmt: DateTimeFormatter,
    printMessage: String?,
    refunded: Boolean,
    partlyRefunded: Boolean,
    canRefund: Boolean,
    onRefund: () -> Unit,
    onVoid: () -> Unit,
    onReprint: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.extraLarge,
        title = {
            Column {
                Text(sale.finalInvoiceNumber ?: sale.provisionalNumber, style = MaterialTheme.typography.headlineSmall)
                Text(
                    timeFmt.format(Instant.ofEpochMilli(sale.occurredAt)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                parsed.lines.forEach { line ->
                    Column {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(
                                "${if (line.quantity % 1.0 == 0.0) line.quantity.toInt() else line.quantity} × ${line.name}",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                Money.bare(CartEngine.lineTotals(line).net),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        val detail = buildList {
                            line.modifiers.forEach { add("+ ${it.name}") }
                            line.accompaniments.forEach { add("+ ${it.name}") }
                            line.note?.let { add("“$it”") }
                        }
                        if (detail.isNotEmpty()) {
                            Text(
                                detail.joinToString("  "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                KVRow("Subtotal", Money.format(sale.subtotal))
                if (sale.taxAmount > 0) KVRow("Tax", Money.format(sale.taxAmount))
                sale.roundingAmount?.takeIf { kotlin.math.abs(it) >= Money.minor / 2 }?.let { KVRow("Rounding", Money.format(it)) }
                KVRow("Total", Money.format(sale.total), emphasize = true, valueColor = MaterialTheme.colorScheme.primary)
                parsed.tenders.forEach { t ->
                    KVRow(
                        t.method.replace('_', ' ').replaceFirstChar { it.uppercase() } +
                            if (t.currency != null && t.tenderAmount != null) " · ${TillCurrencyEngine.text(t.tenderAmount, t.currency)}" else "",
                        Money.format(t.amount.toDouble()),
                    )
                }
                if (parsed.change.isNotEmpty()) {
                    KVRow("Change", parsed.change.joinToString(" + ") { TillCurrencyEngine.text(it.amount, it.currency) })
                }
                printMessage?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                when {
                    refunded -> {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Text(
                            "Refunded / voided",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    canRefund -> {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        if (partlyRefunded) {
                            Text(
                                "Partly refunded",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = onRefund, modifier = Modifier.weight(1f), shape = MaterialTheme.shapes.medium) {
                                Text("Refund")
                            }
                            OutlinedButton(
                                onClick = onVoid,
                                enabled = !partlyRefunded,
                                modifier = Modifier.weight(1f),
                                shape = MaterialTheme.shapes.medium,
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            ) { Text("Void") }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onReprint, shape = MaterialTheme.shapes.medium) {
                Icon(Icons.Outlined.Print, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Reprint")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

/** Manager-PIN gate for an offline refund/void (verified on-device against the
 *  synced bcrypt hashes; the server re-validates the override on replay).
 *  A refund picks the quantity per line (Phase I6) and one stock disposition
 *  for the goods; refund again for a different disposition. */
@Composable
private fun OverridePinDialog(
    kind: String,
    refundable: List<RefundRepository.Refundable>,
    /** Part of the sale was paid with cash of another currency: it goes back in the company's. */
    paidInOther: Boolean,
    message: String?,
    busy: Boolean,
    onConfirm: (reason: String, pin: String, quantities: Map<Int, Double>, disposition: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var reason by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var disposition by remember { mutableStateOf("restock") }
    val quantities = remember(refundable) {
        mutableStateMapOf<Int, Double>().apply { refundable.forEach { put(it.lineIndex, it.remaining) } }
    }
    val isVoid = kind == "void"
    val anySelected = isVoid || quantities.values.any { it > 0.0 }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.extraLarge,
        title = { Text(if (isVoid) "Void sale" else "Refund sale", style = MaterialTheme.typography.headlineSmall) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "A manager PIN is required to ${if (isVoid) "void" else "refund"} this sale. The reversal queues and syncs like a sale.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (paidInOther) {
                    Text(
                        "This sale was paid with money of another currency. The cash goes back in ${Money.code}, at the rate of the sale.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (!isVoid) {
                    refundable.filter { it.remaining > 0.0 }.forEach { line ->
                        val q = quantities[line.lineIndex] ?: 0.0
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(line.description, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                            TextButton(
                                onClick = { quantities[line.lineIndex] = (q - 1.0).coerceAtLeast(0.0) },
                                enabled = q > 0.0,
                            ) { Text("−") }
                            Text("${fmtQty(q)} / ${fmtQty(line.remaining)}", style = MaterialTheme.typography.bodyMedium)
                            TextButton(
                                onClick = { quantities[line.lineIndex] = (q + 1.0).coerceAtMost(line.remaining) },
                                enabled = q < line.remaining,
                            ) { Text("+") }
                        }
                    }
                }
                Text("Returned goods", style = MaterialTheme.typography.labelLarge)
                // FlowRow: three chips don't fit one row in a phone-width dialog; a Row squeezed the last label to one letter per line.
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("restock" to "Back to stock", "waste" to "Waste", "no_return" to "Not returned").forEach { (v, label) ->
                        FilterChip(
                            selected = disposition == v,
                            onClick = { disposition = v },
                            label = { Text(label, maxLines = 1, softWrap = false) },
                        )
                    }
                }
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it },
                    label = { Text("Reason") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it.filter { c -> c.isDigit() }.take(8) },
                    label = { Text("Manager PIN") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                message?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(reason, pin, quantities.toMap(), disposition) },
                enabled = !busy && pin.length >= 4 && anySelected,
                shape = MaterialTheme.shapes.medium,
                colors = if (isVoid) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error) else ButtonDefaults.buttonColors(),
            ) { Text(if (isVoid) "Void" else "Refund") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun fmtQty(v: Double): String = if (v % 1.0 == 0.0) v.toLong().toString() else "%.3f".format(v).trimEnd('0')
