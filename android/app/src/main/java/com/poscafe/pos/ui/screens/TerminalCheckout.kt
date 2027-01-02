package com.poscafe.pos.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountBalance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import com.poscafe.pos.ui.theme.LocalPosAccents
import androidx.compose.material.icons.outlined.Loyalty
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.CreditCard
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.HourglassBottom
import androidx.compose.material.icons.outlined.Payments
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.RestaurantMenu
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.TableRestaurant
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.dao.CustomerDao
import com.poscafe.pos.data.local.dao.HoldDao
import com.poscafe.pos.data.local.dao.MenuDao
import com.poscafe.pos.data.local.dao.OpQueueDao
import com.poscafe.pos.data.local.dao.ProductCategoryDao
import com.poscafe.pos.data.local.dao.ProductDao
import com.poscafe.pos.data.local.dao.ProductPackagingDao
import com.poscafe.pos.data.local.dao.RegisterDao
import com.poscafe.pos.data.local.dao.SettingsDao
import com.poscafe.pos.data.local.dao.TableDao
import com.poscafe.pos.data.local.entity.*
import com.poscafe.pos.data.repo.*
import com.poscafe.pos.printing.ReceiptPrinter
import com.poscafe.pos.ui.components.*
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject
import kotlin.math.ceil
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.shadow
import androidx.compose.animation.core.tween

// =====================================================================
// Checkout
// =====================================================================

internal fun quickCashAmounts(total: Double, decimals: Int = Money.decimals): List<Double> {
    // Review M1: notes of a currency with cents (1, 5, 10, 20, 50, 100) vs a whole-unit currency such as UGX.
    val denoms = if (decimals > 0) {
        listOf(1.0, 5.0, 10.0, 20.0, 50.0, 100.0)
    } else {
        listOf(1000.0, 2000.0, 5000.0, 10000.0, 20000.0, 50000.0)
    }
    val exact = java.math.BigDecimal.valueOf(total).setScale(decimals.coerceAtLeast(0), java.math.RoundingMode.HALF_UP).toDouble()
    return (listOf(exact) + denoms.map { ceil(total / it) * it }).filter { it >= total - 1e-9 }.distinct().sorted().take(4)
}

/** One of [n] even shares of [total], rounded up to the currency unit so the shares cover the bill. */
internal fun splitShare(total: Double, n: Int, decimals: Int = Money.decimals): Double =
    java.math.BigDecimal.valueOf(total).divide(java.math.BigDecimal(n), decimals.coerceAtLeast(0), java.math.RoundingMode.UP).toDouble()

/**
 * A sale on the customer's account: who it is for, what they may still buy on account as of the last sync, and why it
 * cannot be done ([problem]; null when it can).
 */
internal class OnAccount(
    val customer: String?,
    val standing: TillCredit.Standing?,
    val problem: String?,
    val onCharge: () -> Unit,
)

@Composable
private fun OnAccountCard(account: OnAccount, charging: Boolean) {
    var asked by remember { mutableStateOf(false) }
    Spacer(Modifier.height(16.dp))
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("On account", style = MaterialTheme.typography.titleMedium)
            account.standing?.let { s ->
                KVRow("Owes now", Money.format(s.outstanding.toDouble()))
                s.available?.let { KVRow("Credit left", Money.format(it.toDouble())) }
            }
            account.problem?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            OutlinedButton(
                onClick = { asked = true },
                enabled = account.problem == null && !charging,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth().testTag("onAccount"),
            ) { Text(account.customer?.let { "Charge to $it" } ?: "Charge to account") }
        }
    }
    if (asked) {
        AlertDialog(
            onDismissRequest = { asked = false },
            title = { Text("Charge to ${account.customer ?: "the account"}?") },
            text = { Text("No money is taken now. The customer owes the whole bill.") },
            confirmButton = { TextButton(onClick = { asked = false; account.onCharge() }) { Text("Charge to account") } },
            dismissButton = { TextButton(onClick = { asked = false }) { Text("Cancel") } },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CheckoutSheet(
    total: Double,
    charging: Boolean,
    error: String?,
    hasCustomer: Boolean,
    /** Configured tiles; when empty the legacy fixed tiles are shown. */
    methods: List<com.poscafe.pos.data.local.entity.PaymentMethodEntity>,
    onDismiss: () -> Unit,
    /** ADR-S106: how cash is rounded here, and the other currencies this till takes right now. */
    desk: PaymentDesk,
    /** Review M2: offer a tip (the server's `tips` capability is on). */
    tipsEnabled: Boolean = false,
    /** The sale may go on the customer's account; null: not offered. */
    account: OnAccount? = null,
    onCharge: (tenders: List<SaleRepository.Tender>, tip: SaleRepository.Tip?, change: List<TillCurrencyEngine.ChangeLeg>) -> Unit,
) {
    // Split tender: legs accumulate until they cover the total. The common
    // single-payment case is still one tap — the amount field is prefilled to
    // the remaining balance, so "Complete" commits it and fires immediately.
    val legs = remember { mutableStateListOf<SaleRepository.Tender>() }
    // Review M2: a tip is collected with the payment but never changes the bill.
    var tipText by remember { mutableStateOf("") }
    val tipAmount = if (tipsEnabled) tipText.toDoubleOrNull()?.takeIf { it > 0 } ?: 0.0 else 0.0
    val tip = java.math.BigDecimal.valueOf(tipAmount)
    val sums = remember(total, tipAmount, desk) { PaymentSums(total, tipAmount, desk) }
    // A rate changed, or grew too old, while the payment was being taken: what was counted at it is taken off again.
    var notice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(desk) {
        val gone = legs.filterNot(desk::holdsRateOf)
        if (gone.isNotEmpty()) {
            legs.removeAll(gone)
            val codes = gone.mapNotNull { it.currency }.distinct().joinToString()
            notice = if (desk.blocked != null) "The payment in $codes was taken off." else "The $codes rate changed. Take that payment again at the new rate."
        }
    }

    var method by remember { mutableStateOf("cash") }
    // The configured tile picked (its receiving account travels with the tender).
    // Cash first: it is the common tender and the default selection.
    val tiles = remember(methods, hasCustomer) {
        methods.filter { it.kind != "store_credit" || hasCustomer }.sortedBy { if (it.kind == "cash") 0 else 1 }
    }
    var tileId by remember(tiles) { mutableStateOf(tiles.firstOrNull { it.kind == "cash" }?.id ?: tiles.firstOrNull()?.id) }
    val tile = tiles.firstOrNull { it.id == tileId }
    LaunchedEffect(tile) { tile?.let { method = it.kind } }

    // ADR-S106: the currency of the payment being typed, null for the company's. An account held in another currency
    // decides it; for cash the cashier picks it.
    val held = tile?.takeIf { it.kind == method }?.accountCurrency
    var cashCurrency by remember { mutableStateOf<String?>(null) }
    val code = held ?: cashCurrency?.takeIf { c -> method == "cash" && desk.cash.any { it.code == c } }
    val currency = desk.currency(code)
    val rate = currency?.buy
    val decimals = currency?.decimals ?: desk.terms.decimals

    val remaining = sums.remaining(legs, method, code != null)
    val covered = legs.isNotEmpty() && sums.result(legs).complete
    var tendered by remember(remaining, code, rate?.rateId) {
        mutableStateOf(when {
            code == null -> TillCurrencyEngine.input(remaining)
            rate == null -> ""
            // an account gives no change: at most what is owed; notes cover it
            held != null -> TillCurrencyEngine.input(TillCurrencyEngine.amountWithin(remaining, rate.rate, decimals, desk.terms.decimals))
            else -> TillCurrencyEngine.input(TillCurrencyEngine.amountCovering(remaining, rate.rate, decimals, desk.terms.decimals))
        })
    }
    var reference by remember { mutableStateOf("") }
    val pending = tendered.toBigDecimalOrNull() ?: java.math.BigDecimal.ZERO
    val amountError = when {
        covered -> null
        // the server takes a card in the company's currency only, whatever its account is held in
        held != null && method !in TillCurrencyEngine.FOREIGN_METHODS ->
            "${TillPayment.ownCurrencyOnly(method, desk.base.code)}, and the account of ${tile?.label} is held in $held. Choose another payment."
        held != null && rate == null -> desk.blocked ?: "There is no $held rate on this till. Choose another payment, or sync."
        code != null -> TillCurrencyEngine.decimalsProblem(pending, code, decimals)
        // money of another currency may come next to it, and then only amounts that can be handed over are booked
        desk.offered.isNotEmpty() -> listOf(pending, tip).firstNotNullOfOrNull { TillCurrencyEngine.decimalsProblem(it, desk.base.code, decimals) }
        else -> null
    }
    val leg = if (covered || pending.signum() <= 0 || amountError != null) null else SaleRepository.Tender(
        method = method,
        amount = (if (rate == null) pending else TillCurrencyEngine.valueAt(pending, rate.rate, desk.terms.decimals)).toDouble(),
        reference = reference.takeIf { it.isNotBlank() },
        accountId = tile?.accountId.takeIf { tile?.kind == method },
        currency = code,
        tenderAmount = pending.takeIf { code != null },
        rateId = rate?.rateId,
        rate = rate?.rate,
    )
    val taken = legs + listOfNotNull(leg)
    val open = sums.result(taken)
    // The change: the first way (all in the company's currency) unless the cashier picks another or types a split.
    val ways = if (open.complete && open.problem == null) sums.changeWays(open) else emptyList()
    var way by remember(open.changeDue, open.settled.overCurrency) { mutableStateOf<String?>(null) }
    val split = remember(open.changeDue, open.settled.overCurrency) { mutableStateMapOf<String, String>() }
    val typed = if (way != SPLIT_CHANGE) null else sums.typedChange(open, split.mapNotNull { (c, v) -> v.toBigDecimalOrNull()?.let { c to it } }.toMap())
    val change = typed?.legs ?: (ways.firstOrNull { it.key == way } ?: ways.firstOrNull())?.legs.orEmpty()
    val problem = amountError ?: open.problem ?: typed?.error ?: if (open.complete) sums.result(taken, change).problem else null
    val dueNow = sums.toCollect(legs, method, code != null)
    val bill = sums.bill

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
        ) {
            Text("Checkout", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(16.dp))
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Amount due", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        Money.format(dueNow.subtract(tip).toDouble()),
                        style = MaterialTheme.typography.displaySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    // Cash is handed over in whole steps; anything else pays the bill as it is.
                    if (dueNow.compareTo(bill) != 0) {
                        Text(
                            "Rounded for cash from ${Money.format(bill.subtract(tip).toDouble())}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (tipAmount > 0) {
                        Spacer(Modifier.height(8.dp))
                        KVRow("Tip", Money.format(tipAmount))
                        KVRow("To collect", Money.format(dueNow.toDouble()), emphasize = true)
                    }
                    if (legs.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        KVRow("Paid", Money.format(sums.paid(legs).toDouble()))
                        KVRow(
                            "Remaining",
                            Money.format(remaining.toDouble()),
                            emphasize = true,
                            valueColor = if (covered) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }

            if (tipsEnabled && legs.isEmpty()) {
                Spacer(Modifier.height(14.dp))
                Text("Tip", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val options = listOf(0, 5, 10, 15)
                    options.forEach { pct ->
                        val amount = if (pct == 0) "" else Money.input(total * pct / 100.0)
                        val selected = tipText == amount
                        Surface(
                            onClick = { tipText = amount },
                            shape = RoundedCornerShape(999.dp),
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                            contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                        ) {
                            Text(
                                if (pct == 0) "No tip" else "$pct%",
                                style = MaterialTheme.typography.labelLarge,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            )
                        }
                    }
                    OutlinedTextField(
                        value = tipText,
                        onValueChange = { v -> tipText = v.filter { c -> c.isDigit() || c == '.' } },
                        label = { Text("Tip amount") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.width(160.dp).testTag("tip"),
                    )
                }
            }

            // Committed tender legs (removable).
            legs.forEachIndexed { i, leg ->
                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            methods.firstOrNull { it.kind == leg.method && it.accountId == leg.accountId }?.label ?: tenderLabel(leg.method),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (leg.currency != null && leg.tenderAmount != null && leg.rate != null) {
                            Text(
                                "${TillCurrencyEngine.text(leg.tenderAmount, leg.currency)} at ${TillCurrencyEngine.input(leg.rate)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Text(Money.format(leg.amount), style = MaterialTheme.typography.bodyMedium)
                    IconButton(onClick = { legs.removeAt(i) }) {
                        Icon(Icons.Outlined.DeleteOutline, "Remove", tint = MaterialTheme.colorScheme.error)
                    }
                }
            }

            if (!covered) {
                Spacer(Modifier.height(16.dp))
                Text(if (legs.isEmpty()) "Payment method" else "Add payment", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(10.dp))
                if (tiles.isNotEmpty()) {
                    tiles.chunked(3).forEachIndexed { rowIndex, row ->
                        if (rowIndex > 0) Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { m ->
                                PayMethodCard(m.label, kindIcon(m.kind), tileId == m.id, Modifier.weight(1f)) { tileId = m.id }
                            }
                            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PayMethodCard("Cash", Icons.Outlined.Payments, method == "cash", Modifier.weight(1f)) { method = "cash" }
                    PayMethodCard("Card", Icons.Outlined.CreditCard, method == "card", Modifier.weight(1f)) { method = "card" }
                    PayMethodCard("Mobile", Icons.Outlined.Smartphone, method == "mobile_money", Modifier.weight(1f)) { method = "mobile_money" }
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PayMethodCard("Bank", Icons.Outlined.AccountBalance, method == "bank", Modifier.weight(1f)) { method = "bank" }
                    if (hasCustomer) {
                        PayMethodCard("Store credit", Icons.Outlined.Loyalty, method == "store_credit", Modifier.weight(1f)) { method = "store_credit" }
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    Spacer(Modifier.weight(1f))
                }
                }

                Spacer(Modifier.height(16.dp))
                if (method == "cash" && desk.cash.isNotEmpty()) {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CurrencyChip(desk.base.code, code == null) { cashCurrency = null }
                        desk.cash.forEach { c -> CurrencyChip(c.code, code == c.code) { cashCurrency = c.code; notice = null } }
                    }
                    Spacer(Modifier.height(10.dp))
                }
                if (method == "cash") {
                    (desk.blocked ?: desk.nextShift.takeIf { it.isNotEmpty() }
                        ?.let { "${it.joinToString(" and ")} can be taken from the next shift on: this one was opened without a float in it." })
                        ?.let {
                            Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            Spacer(Modifier.height(10.dp))
                        }
                }
                OutlinedTextField(
                    value = tendered,
                    onValueChange = { tendered = it.filter { c -> c.isDigit() || c == '.' } },
                    label = { Text((if (method == "cash") "Amount tendered" else "Amount") + (code?.let { " in $it" } ?: "")) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    shape = MaterialTheme.shapes.medium,
                    textStyle = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.fillMaxWidth().testTag("tendered"),
                )
                if (currency != null && rate != null) {
                    Spacer(Modifier.height(6.dp))
                    RateLine(currency, rate, pending, desk)
                }
                if (method == "cash") {
                    val quick = if (currency == null || rate == null) quickCashAmounts(remaining.toDouble()).map { java.math.BigDecimal.valueOf(it) }
                        else TillCurrencyEngine.quickAmounts(
                            TillCurrencyEngine.amountCovering(remaining, rate.rate, decimals, desk.terms.decimals), currency.faces)
                    Spacer(Modifier.height(10.dp))
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        quick.forEach { amt ->
                            Surface(
                                onClick = { tendered = TillCurrencyEngine.input(amt) },
                                shape = RoundedCornerShape(999.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ) {
                                Text(
                                    if (code == null) Money.bare(amt.toDouble()) else TillCurrencyEngine.text(amt, code),
                                    style = MaterialTheme.typography.labelLarge,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                )
                            }
                        }
                    }
                }
                if (dueNow.signum() > 0 && (code == null || rate != null)) {
                    Spacer(Modifier.height(10.dp))
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Split evenly", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        listOf(2, 3, 4).forEach { n ->
                            Surface(
                                onClick = { tendered = TillCurrencyEngine.input(shareOf(dueNow, n, method, rate, decimals, desk.terms)) },
                                shape = RoundedCornerShape(999.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ) {
                                Text("÷$n", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
                            }
                        }
                    }
                }
                if (method == "card" || method == "mobile_money" || method == "bank") {
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = reference,
                        onValueChange = { reference = it },
                        label = { Text(if (tile?.requiresReference == true) "Reference (required)" else "Reference (optional)") },
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            if (open.changeDue.signum() > 0 && ways.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                ChangeChoice(
                    changeDue = open.changeDue,
                    ways = ways,
                    picked = way ?: ways.first().key,
                    onPick = { way = it },
                    desk = desk,
                    amounts = split,
                    typed = typed,
                )
            }

            listOfNotNull(notice, problem, error).distinct().forEach {
                Spacer(Modifier.height(10.dp))
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            Spacer(Modifier.height(20.dp))
            PrimaryButton(
                text = when {
                    charging -> "Completing…"
                    open.complete -> "Complete payment"
                    else -> "Add payment"
                },
                onClick = {
                    notice = null
                    if (open.complete) {
                        onCharge(open.tenders, open.tip, change)
                    } else if (leg != null) {
                        legs.add(leg)
                        reference = ""
                    }
                },
                enabled = !charging && problem == null && (covered || leg != null) &&
                    (covered || tile?.requiresReference != true || reference.isNotBlank()),
                modifier = Modifier.fillMaxWidth(),
            )
            // All of the bill or nothing: once a payment was taken it is settled with payments.
            if (legs.isEmpty()) account?.let { OnAccountCard(it, charging) }
        }
    }
}

/** The key of "another split" among the ways to give the change. */
private const val SPLIT_CHANGE = "split"

/** One of [n] even shares of [due], in the currency being paid with; own cash in whole steps, so that it can be handed over. */
internal fun shareOf(
    due: java.math.BigDecimal,
    n: Int,
    method: String,
    rate: TillCurrencyEngine.Rate?,
    decimals: Int,
    terms: TillPayment.Terms,
): java.math.BigDecimal {
    val share = java.math.BigDecimal.valueOf(splitShare(due.toDouble(), n, terms.decimals))
    if (rate != null) return TillCurrencyEngine.amountCovering(share, rate.rate, decimals, terms.decimals)
    return if (method == "cash") TillCurrencyEngine.steps(share, terms.rule?.copy(mode = "up")) else share
}

@Composable
private fun CurrencyChip(code: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.testTag("currency-$code").semantics { this.selected = selected },
    ) {
        Text(code, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp))
    }
}

/** What the typed amount is worth, the rate, and since when it holds; an old one stands out but stops nothing. */
@Composable
private fun RateLine(
    currency: TillCurrencyEngine.Currency,
    rate: TillCurrencyEngine.Rate,
    amount: java.math.BigDecimal,
    desk: PaymentDesk,
) {
    val old = TillCurrencyEngine.isOld(rate, desk.rateOldAfterHours, java.time.Instant.now())
    val since = rate.since?.let { " · since ${RateTime.format(it.atZone(java.time.ZoneId.systemDefault()))}" } ?: ""
    Column {
        Text(
            "= ${Money.format(TillCurrencyEngine.valueAt(amount, rate.rate, desk.terms.decimals).toDouble())}",
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            "1 ${currency.code} = ${TillCurrencyEngine.text(rate.rate, desk.base.code)}$since",
            style = MaterialTheme.typography.bodySmall,
            color = if (old) LocalPosAccents.current.warning else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (old) {
            Text(
                "This rate is old. Ask the manager for the rate of today.",
                style = MaterialTheme.typography.bodySmall,
                color = LocalPosAccents.current.warning,
            )
        }
    }
}

private val RateTime = java.time.format.DateTimeFormatter.ofPattern("d MMM, HH:mm", java.util.Locale.ENGLISH)

/** The change, and where the till has other currencies the choice how to give it: a suggestion, or an own split. */
@Composable
private fun ChangeChoice(
    changeDue: java.math.BigDecimal,
    ways: List<TillCurrencyEngine.ChangeWay>,
    picked: String,
    onPick: (String) -> Unit,
    desk: PaymentDesk,
    amounts: MutableMap<String, String>,
    typed: TillCurrencyEngine.TypedChange?,
) {
    fun text(legs: List<TillCurrencyEngine.ChangeLeg>) =
        if (legs.isEmpty()) "None: ${Money.format(changeDue.toDouble())} is rounded off"
        else legs.joinToString(" + ") { TillCurrencyEngine.text(it.amount, it.currency) }
    if (desk.change.isEmpty()) {
        KVRow("Change", text(ways.first().legs), emphasize = true, valueColor = MaterialTheme.colorScheme.primary)
        return
    }
    Text("Change ${Money.format(changeDue.toDouble())}", style = MaterialTheme.typography.titleMedium)
    Spacer(Modifier.height(8.dp))
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ways.forEach { w -> ChangeRow(text(w.legs), picked == w.key, "change-${w.key}") { onPick(w.key) } }
        ChangeRow("Another split", picked == SPLIT_CHANGE, "change-split") { onPick(SPLIT_CHANGE) }
        if (picked == SPLIT_CHANGE) {
            desk.change.forEach { c ->
                OutlinedTextField(
                    value = amounts[c.code] ?: "",
                    onValueChange = { v -> amounts[c.code] = v.filter { ch -> ch.isDigit() || ch == '.' } },
                    label = { Text("Change in ${c.code}") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth().testTag("change-in-${c.code}"),
                )
            }
            typed?.takeIf { it.error == null }?.let {
                KVRow("Gives back", text(it.legs), emphasize = true, valueColor = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
private fun ChangeRow(text: String, selected: Boolean, tag: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(if (selected) 1.5.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth().testTag(tag).semantics { this.selected = selected },
    ) {
        Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp))
    }
}

internal fun kindIcon(kind: String): ImageVector = when (kind) {
    "cash" -> Icons.Outlined.Payments
    "card" -> Icons.Outlined.CreditCard
    "mobile_money" -> Icons.Outlined.Smartphone
    "bank" -> Icons.Outlined.AccountBalance
    "store_credit" -> Icons.Outlined.Loyalty
    else -> Icons.Outlined.Payments
}

internal fun tenderLabel(method: String): String = when (method) {
    "cash" -> "Cash"
    "card" -> "Card"
    "mobile_money" -> "Mobile money"
    "bank" -> "Bank"
    "store_credit" -> "Store credit"
    SaleRepository.ON_ACCOUNT -> "On account"
    else -> method
}

/** Pick the lines that go on THIS bill; the rest stay on the tab. Each split
 *  bill settles as its own sale. */
@Composable
internal fun SplitBillDialog(
    lines: List<CartEngine.CartLine>,
    /** Bill total for a line subset, including the whole-order discount the sale carries. */
    totalOf: (Set<String>) -> CartEngine.CartTotals,
    onConfirm: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val selected = remember { mutableStateListOf<String>() }
    val selectedTotal = totalOf(selected.toSet()).total
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.extraLarge,
        title = { Text("Split bill", style = MaterialTheme.typography.headlineSmall) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "Select the items for this bill. The rest stay on the tab.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                lines.forEach { line ->
                    val checked = line.lineId in selected
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { on -> if (on) selected.add(line.lineId) else selected.remove(line.lineId) },
                        )
                        Text(
                            "${if (line.quantity % 1.0 == 0.0) line.quantity.toInt() else line.quantity} × ${line.name}",
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(Money.bare(CartEngine.lineTotals(line).net), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(selected.toSet()) },
                enabled = selected.isNotEmpty() && selected.size < lines.size,
                shape = MaterialTheme.shapes.medium,
            ) { Text("Charge ${Money.format(selectedTotal)}") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun PayMethodCard(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
        ),
        modifier = modifier.height(72.dp),
    ) {
        Column(
            Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                icon, null,
                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
            Spacer(Modifier.height(4.dp))
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

// =====================================================================
// Success overlay
// =====================================================================

private val SuccessGlow = Color(0xFF10B981)
private val SuccessGradient = Brush.linearGradient(listOf(Color(0xFF34D399), Color(0xFF059669)))

@Composable
internal fun SuccessOverlay(sale: SaleRepository.CompletedSale, onNewOrder: () -> Unit) {
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(sale.localId) { shown = true }
    val checkScale by animateFloatAsState(
        targetValue = if (shown) 1f else 0.4f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow),
        label = "checkScale",
    )
    // One soft ring that grows out of the badge and fades: "done", without a loop competing for attention.
    val halo by animateFloatAsState(
        targetValue = if (shown) 1f else 0f,
        animationSpec = tween(durationMillis = 900, delayMillis = 120),
        label = "halo",
    )
    AnimatedVisibility(visible = shown, enter = fadeIn(), exit = fadeOut()) {
        Surface(color = MaterialTheme.colorScheme.scrim, modifier = Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Surface(
                    shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth(),
                ) {
                    Column(
                        Modifier.padding(horizontal = 24.dp, vertical = 32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(Modifier.size(132.dp), contentAlignment = Alignment.Center) {
                            Box(
                                Modifier
                                    .size(88.dp)
                                    .scale(1f + 0.5f * halo)
                                    .graphicsLayer { alpha = (1f - halo) * 0.45f }
                                    .background(SuccessGlow, CircleShape),
                            )
                            Box(
                                Modifier
                                    .size(88.dp)
                                    .scale(checkScale)
                                    .shadow(18.dp, CircleShape, ambientColor = SuccessGlow, spotColor = SuccessGlow)
                                    .background(SuccessGradient, CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Filled.Check, null, tint = Color.White, modifier = Modifier.size(46.dp))
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Text("Payment successful", style = MaterialTheme.typography.headlineSmall)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Receipt ${sale.provisionalNumber} · provisional until synced",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        )
                        Spacer(Modifier.height(16.dp))
                        Text("Total paid", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            Money.format(sale.totals.total),
                            style = MaterialTheme.typography.displaySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        if (sale.change > 0.005) {
                            Spacer(Modifier.height(12.dp))
                            Text("Change due", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            // ADR-S106: what to hand back of each currency
                            sale.changeLegs.map { TillCurrencyEngine.text(it.amount, it.currency) }.ifEmpty { listOf(Money.format(sale.change)) }.forEach {
                                Text(it, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
                            }
                        }
                        Spacer(Modifier.height(24.dp))
                        PrimaryButton(
                            text = "New order",
                            onClick = onNewOrder,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}
