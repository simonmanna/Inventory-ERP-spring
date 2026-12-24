package com.poscafe.pos.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.poscafe.pos.data.local.entity.LedgerAccountEntity
import com.poscafe.pos.data.local.entity.PaymentMethodEntity
import com.poscafe.pos.data.repo.CashSessionRepository
import com.poscafe.pos.data.repo.TillCurrencyEngine
import com.poscafe.pos.ui.components.KVRow
import com.poscafe.pos.ui.components.Money
import java.math.BigDecimal
import kotlin.math.abs

/**
 * Shift dialogs shared by the terminal and the More screen. Each offers only
 * the choices the server's shift rules accept (see CashSessionRepository) and
 * stays open showing [error] until the action succeeds.
 */

private fun String.money() = filter { c -> c.isDigit() || c == '.' }

@Composable
private fun Choice(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.small,
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface,
        border = if (selected) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun AccountPicker(label: String, accounts: List<LedgerAccountEntity>, selected: String?, onPick: (String) -> Unit) {
    Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (accounts.isEmpty()) {
        Text(
            "No eligible accounts on this device yet — sync with the server first.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    } else {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            accounts.forEach { a -> Choice(a.name, selected == a.id) { onPick(a.id) } }
        }
    }
}

// ------------------------------------------------------------------ open shift

@Composable
fun OpenSessionDialog(
    options: CashSessionRepository.OpeningOptions?,
    error: String?,
    onOpen: (
        registerId: String,
        float: Double,
        sourceAccountId: String?,
        notes: String?,
        others: List<CashSessionRepository.OpeningCount>,
    ) -> Unit,
    onDismiss: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    /** What was confirmed is being recorded: it is not confirmed a second time. */
    busy: Boolean = false,
) {
    val registers = options?.registers.orEmpty()
    var registerId by remember(registers) { mutableStateOf(registers.firstOrNull()?.id) }
    val ledger = registerId?.let { options?.drawerBalance?.get(it) }
    var float by remember(registerId) { mutableStateOf(ledger?.let { Money.input(it) } ?: "0") }
    var sourceId by remember { mutableStateOf<String?>(null) }
    var notes by remember { mutableStateOf("") }
    val floatValue = float.toDoubleOrNull()
    val added = if (ledger != null && floatValue != null) floatValue - ledger else 0.0
    // ADR-S106: the register's drawers of other currencies, each counted like its own.
    val drawers = registerId?.let { options?.otherDrawers?.get(it) }.orEmpty()
    val counts = remember(registerId, drawers) {
        mutableStateMapOf<String, String>().apply { drawers.forEach { put(it.currency, TillCurrencyEngine.input(it.balance.max(BigDecimal.ZERO))) } }
    }
    val sources = remember(registerId) { mutableStateMapOf<String, String>() }
    val others = drawers.map { d -> OtherOpening(d, counts[d.currency].orEmpty(), sources[d.currency]) }
    val asksReason = added > 0.005 || others.any { it.added.signum() > 0 }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = properties,
        shape = MaterialTheme.shapes.extraLarge,
        title = { Text("Open cash session", style = MaterialTheme.typography.headlineSmall) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (registers.isEmpty()) {
                    Text("No cash registers synced to this device yet — pull from the server first.", style = MaterialTheme.typography.bodyMedium)
                } else {
                    Text("Register", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    registers.forEach { r ->
                        Surface(
                            onClick = { registerId = r.id },
                            shape = MaterialTheme.shapes.medium,
                            color = if (registerId == r.id) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f) else MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, if (registerId == r.id) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("${r.code}${r.name?.let { " — $it" } ?: ""}", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(12.dp))
                        }
                    }
                    ledger?.let { KVRow("Drawer holds (recorded)", Money.format(it)) }
                    OutlinedTextField(
                        value = float,
                        onValueChange = { float = it.money() },
                        label = { Text("Counted opening float") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (added < -0.005) {
                        Text(
                            "The count is below what the drawer should hold. Record the removal in the back office before opening.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (added > 0.005) {
                        Text(
                            "${Money.format(added)} is being added to the drawer — where did it come from?",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        AccountPicker("Funding account", options?.floatSources.orEmpty(), sourceId) { sourceId = it }
                    }
                    others.forEach { o ->
                        val code = o.drawer.currency
                        HorizontalDivider()
                        KVRow("$code drawer holds (recorded)", TillCurrencyEngine.text(o.drawer.balance, code))
                        OutlinedTextField(
                            value = o.typed,
                            onValueChange = { counts[code] = it.money() },
                            label = { Text("Counted $code") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier.fillMaxWidth().testTag("float-$code"),
                        )
                        if (o.added.signum() < 0) {
                            Text(
                                "The $code count is below what the drawer should hold. Record the removal in the back office before opening.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        if (o.added.signum() > 0) {
                            Text(
                                "${TillCurrencyEngine.text(o.added, code)} is being added to the drawer — where did it come from?",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            AccountPicker("Funding account in $code", options?.otherSources?.get(code).orEmpty(), sources[code]) { sources[code] = it }
                        }
                    }
                    if (asksReason) {
                        OutlinedTextField(
                            value = notes,
                            onValueChange = { notes = it },
                            label = { Text("Reason") },
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy && registerId != null && floatValue != null && added >= -0.005 &&
                    (added <= 0.005 || sourceId != null) && others.all { it.ready } && (!asksReason || notes.isNotBlank()),
                shape = MaterialTheme.shapes.medium,
                onClick = {
                    registerId?.let { id ->
                        onOpen(id, floatValue ?: 0.0, sourceId.takeIf { added > 0.005 }, notes.takeIf { it.isNotBlank() }, others.map { it.count })
                    }
                },
            ) { Text("Open session") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** The count of a drawer of another currency at the opening, as typed. */
private class OtherOpening(val drawer: TillCurrencyEngine.Drawer, val typed: String, val source: String?) {
    private val amount: BigDecimal? = typed.toBigDecimalOrNull()?.takeIf { it.stripTrailingZeros().scale() <= drawer.decimals }
    val added: BigDecimal = amount?.subtract(drawer.balance) ?: BigDecimal.ZERO
    val ready: Boolean = amount != null && added.signum() >= 0 && (added.signum() == 0 || source != null)
    val count get() = CashSessionRepository.OpeningCount(drawer.currency, amount ?: drawer.balance, source.takeIf { added.signum() > 0 })
}

// ---------------------------------------------------------------- cash in / out

@Composable
fun MovementDialog(
    type: String,
    context: CashSessionRepository.CashContext?,
    error: String?,
    onSave: (amount: Double, reason: String, counterpartAccountId: String?, managerPin: String?, currency: String?) -> Unit,
    onDismiss: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    /** What was confirmed is being recorded: it is not confirmed a second time. */
    busy: Boolean = false,
) {
    var amount by remember { mutableStateOf("") }
    var reason by remember { mutableStateOf("") }
    var counterpart by remember { mutableStateOf<String?>(null) }
    var pin by remember { mutableStateOf("") }
    // ADR-S106: which drawer the money moves in or out of; null for the company's own currency
    var currency by remember { mutableStateOf<String?>(null) }
    val drawers = context?.otherDrawers.orEmpty()
    val decimals = drawers.firstOrNull { it.currency == currency }?.decimals ?: Money.decimals
    val needsManager = type != "pay_in"
    val amountValue = amount.toBigDecimalOrNull()?.takeIf { it.stripTrailingZeros().scale() <= decimals }?.toDouble()
    val accounts = context?.counterparts(type, currency).orEmpty()
    val needsAccount = context?.synced == true

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = properties,
        shape = MaterialTheme.shapes.extraLarge,
        icon = { Icon(Icons.Outlined.SwapVert, null) },
        title = { Text(if (type == "pay_in") "Cash in" else "Cash out", style = MaterialTheme.typography.headlineSmall) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (drawers.isNotEmpty()) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Choice(Money.code, currency == null) { currency = null; counterpart = null }
                        drawers.forEach { d -> Choice(d.currency, currency == d.currency) { currency = d.currency; counterpart = null } }
                    }
                }
                OutlinedTextField(
                    value = amount,
                    onValueChange = { amount = it.money() },
                    label = { Text(currency?.let { "Amount in $it" } ?: "Amount") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (needsAccount) {
                    AccountPicker(if (type == "pay_in") "Came from" else "Went to", accounts, counterpart) { counterpart = it }
                }
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it },
                    label = { Text("Reason") },
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (needsManager) ManagerPinField(pin) { pin = it }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy && amountValue != null && amountValue > 0 && reason.isNotBlank() &&
                    (!needsAccount || counterpart != null) && (!needsManager || pin.length >= 4),
                shape = MaterialTheme.shapes.medium,
                onClick = { onSave(amountValue ?: 0.0, reason, counterpart, pin.takeIf { needsManager }, currency) },
            ) { Text("Record") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

// ---------------------------------------------------------------- no sale

/** "No sale": open the drawer without a sale; recorded against the shift (LP2b). */
@Composable
fun NoSaleDialog(
    error: String?,
    onSave: (note: String?) -> Unit,
    onDismiss: () -> Unit,
    busy: Boolean = false,
) {
    var note by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.extraLarge,
        icon = { Icon(Icons.Outlined.SwapVert, null) },
        title = { Text("No sale", style = MaterialTheme.typography.headlineSmall) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Every drawer opening without a sale is recorded against your shift.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it.take(CashSessionRepository.NO_SALE_NOTE_MAX) },
                    label = { Text("Note (optional)") },
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Button(enabled = !busy, shape = MaterialTheme.shapes.medium, onClick = { onSave(note.takeIf { it.isNotBlank() }) }) {
                Text("Open drawer")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Manager PIN entry for an approval that must come from someone other than the cashier. */
@Composable
fun ManagerPinField(pin: String, onChange: (String) -> Unit) {
    Text(
        "A manager (not you) must approve cash leaving the drawer.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedTextField(
        value = pin,
        onValueChange = { onChange(it.filter { c -> c.isDigit() }.take(8)) },
        label = { Text("Manager PIN") },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    )
}

// ------------------------------------------------------------------ close shift

/** What the close dialog collected. [managerPin] is set only when approval is needed. */
data class CloseRequest(
    val counted: Double,
    val varianceReason: String?,
    val closingAccounts: Map<String, Double>,
    val uncountedAccounts: Map<String, String>,
    val managerPin: String?,
    /** ADR-S106: the count of each drawer of another currency. */
    val others: Map<String, BigDecimal> = emptyMap(),
)

/** What a close still needs: a reason for a difference, a manager's PIN. */
internal data class CloseNeeds(val reason: Boolean, val manager: Boolean) {
    fun unmet(givenReason: String, pin: String) = (reason && givenReason.isBlank()) || (manager && pin.length < 4)
}

@Composable
fun CloseSessionDialog(
    x: CashSessionRepository.LocalXReport?,
    trackedTenders: List<PaymentMethodEntity>,
    blocker: String?,
    error: String?,
    /** Blind closing: no expected figure and no difference before the shift is closed. */
    blind: Boolean,
    /** ADR-S106: the till's currencies, for the value of a difference in one of them. */
    till: TillCurrencyEngine.Till? = null,
    onClose: (CloseRequest) -> Unit,
    onDismiss: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    /** What was confirmed is being recorded: it is not confirmed a second time. */
    busy: Boolean = false,
) {
    // Blind: what a refused try to close asked for. Not worked out while the cashier types, which would tell the figure.
    var asked by remember { mutableStateOf<CloseNeeds?>(null) }
    var counted by remember { mutableStateOf("") }
    var reason by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    val walletCounts = remember { mutableStateMapOf<String, String>() }
    val notCounted = remember { mutableStateMapOf<String, String>() }
    val countedValue = counted.toDoubleOrNull()
    val variance = if (countedValue != null && x != null) countedValue - x.expectedCash else null
    // The drawers of other currencies: each is counted. Blind, an empty one too: leaving it out would tell that it is.
    val others = x?.others.orEmpty()
    val otherCounts = remember { mutableStateMapOf<String, String>() }
    fun otherCount(code: String): BigDecimal? = otherCounts[code]?.toBigDecimalOrNull()
        ?.takeIf { it.stripTrailingZeros().scale() <= (till?.drawers?.firstOrNull { d -> d.currency == code }?.decimals ?: 2) }
    val othersDone = others.all { d -> otherCount(d.currency) != null || (!blind && !d.mustCount && otherCounts[d.currency].isNullOrEmpty()) }
    val otherDiff = others.mapNotNull { d -> otherCount(d.currency)?.let { d.currency to it.subtract(d.expected) } }

    val tendersDone = trackedTenders.all { t ->
        val acc = t.accountId!!
        if (acc in notCounted) notCounted[acc]!!.isNotBlank() else walletCounts[acc]?.toDoubleOrNull() != null
    }
    val walletDiff = trackedTenders.any { t ->
        val acc = t.accountId!!
        acc !in notCounted && walletCounts[acc]?.toDoubleOrNull()?.let { abs(it - (x?.expectedByAccount?.get(acc) ?: 0.0)) > 0.005 } == true
    }
    val needs = CloseNeeds(
        reason = (variance != null && abs(variance) > 0.005) || walletDiff || otherDiff.any { it.second.signum() != 0 },
        manager = notCounted.isNotEmpty() || walletDiff || CashSessionRepository.needsManager(variance ?: 0.0, otherDiff, till),
    )
    val hasVariance = if (blind) asked?.reason == true else needs.reason
    val needsManager = if (blind) asked?.manager == true || notCounted.isNotEmpty() else needs.manager
    val ready = blocker == null && countedValue != null && tendersDone && othersDone &&
        (blind || ((!hasVariance || reason.isNotBlank()) && (!needsManager || pin.length >= 4)))

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = properties,
        shape = MaterialTheme.shapes.extraLarge,
        title = { Text("Close session", style = MaterialTheme.typography.headlineSmall) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                blocker?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                if (blind) {
                    Text(
                        "Count what is in the drawer and enter it. The difference is shown after the shift is closed.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    x?.let { KVRow("Expected cash", Money.format(it.expectedCash)) }
                }
                OutlinedTextField(
                    value = counted,
                    onValueChange = { counted = it.money() },
                    label = { Text("Counted cash") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                )
                variance?.takeIf { !blind }?.let {
                    KVRow(
                        "Variance",
                        Money.format(it),
                        valueColor = if (abs(it) <= 0.005) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    )
                }
                others.forEach { d ->
                    HorizontalDivider()
                    if (!blind) KVRow("Expected ${d.currency}", TillCurrencyEngine.text(d.expected, d.currency))
                    OutlinedTextField(
                        value = otherCounts[d.currency] ?: "",
                        onValueChange = { otherCounts[d.currency] = it.money() },
                        label = { Text("Counted ${d.currency}") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth().testTag("count-${d.currency}"),
                    )
                    otherDiff.firstOrNull { it.first == d.currency }?.second?.takeIf { !blind }?.let {
                        KVRow(
                            "${d.currency} variance",
                            TillCurrencyEngine.text(it, d.currency),
                            valueColor = if (it.signum() == 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        )
                    }
                }
                // Every shift-tracked wallet (card, mobile money, bank) is counted
                // against its provider balance, or explicitly skipped with a reason.
                trackedTenders.forEach { t ->
                    val acc = t.accountId!!
                    val skipped = acc in notCounted
                    HorizontalDivider()
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(t.label, style = MaterialTheme.typography.titleSmall)
                            if (!blind) Text(
                                "Expected ${Money.format(x?.expectedByAccount?.get(acc) ?: 0.0)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Choice(if (skipped) "Not counted" else "Count", skipped) {
                            if (skipped) notCounted.remove(acc) else notCounted[acc] = ""
                        }
                    }
                    if (skipped) {
                        OutlinedTextField(
                            value = notCounted[acc] ?: "",
                            onValueChange = { notCounted[acc] = it },
                            label = { Text("Why not counted") },
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        OutlinedTextField(
                            value = walletCounts[acc] ?: "",
                            onValueChange = { walletCounts[acc] = it.money() },
                            label = { Text("Provider balance for this shift") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                if (blind && hasVariance) {
                    Text(
                        "The count differs from what the system expects. Count again, or give the reason and close.",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (hasVariance) {
                    OutlinedTextField(
                        value = reason,
                        onValueChange = { reason = it },
                        label = { Text("Reason for the difference") },
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (needsManager) {
                    Text(
                        "A manager (not you) must approve this close.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = pin,
                        onValueChange = { pin = it.filter { c -> c.isDigit() }.take(8) },
                        label = { Text("Manager PIN") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Button(
                enabled = ready && !busy,
                shape = MaterialTheme.shapes.medium,
                onClick = {
                    if (blind && needs.unmet(reason, pin)) {
                        asked = needs
                    } else onClose(
                        CloseRequest(
                            counted = countedValue ?: 0.0,
                            varianceReason = reason.takeIf { it.isNotBlank() },
                            closingAccounts = trackedTenders.mapNotNull { t ->
                                val acc = t.accountId!!
                                if (acc in notCounted) null else walletCounts[acc]?.toDoubleOrNull()?.let { acc to it }
                            }.toMap(),
                            uncountedAccounts = notCounted.toMap(),
                            managerPin = pin.takeIf { needs.manager },
                            others = others.mapNotNull { d -> otherCount(d.currency)?.let { d.currency to it } }.toMap(),
                        ),
                    )
                },
            ) { Text("Close session") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
