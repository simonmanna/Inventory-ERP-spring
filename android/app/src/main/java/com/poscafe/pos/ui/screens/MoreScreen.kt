package com.poscafe.pos.ui.screens

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.outlined.CloudSync
import androidx.compose.material.icons.outlined.PointOfSale
import androidx.compose.material.icons.outlined.Print
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.dao.OpQueueDao
import com.poscafe.pos.data.local.dao.RegisterDao
import com.poscafe.pos.data.local.entity.CashRegisterEntity
import com.poscafe.pos.data.repo.AuthRepository
import com.poscafe.pos.data.repo.CashSessionRepository
import com.poscafe.pos.data.repo.SyncRepository
import com.poscafe.pos.sync.SyncWorker
import com.poscafe.pos.ui.components.*
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class MoreViewModel @Inject constructor(
    private val sessions: CashSessionRepository,
    private val registerDao: RegisterDao,
    opQueue: OpQueueDao,
    private val auth: AuthRepository,
    private val sync: SyncRepository,
    @ApplicationContext private val context: Context,
    val config: DeviceConfig,
    private val printer: com.poscafe.pos.printing.ReceiptPrinter,
    blindClose: com.poscafe.pos.data.repo.BlindClose,
) : ViewModel() {
    companion object {
        const val DEVICE_PERMISSION = "organization:update"
    }

    val session = sessions.openSession().stateIn(viewModelScope, SharingStarted.Eagerly, null)
    /** Blind closing: hidden until the first answer, so no figure flashes by. */
    val hidden = blindClose.hidden.stateIn(viewModelScope, SharingStarted.Eagerly, com.poscafe.pos.data.repo.BlindClose.Hidden(cash = true, sales = true))
    val queued = opQueue.queuedCount().stateIn(viewModelScope, SharingStarted.Eagerly, 0)
    val failed = opQueue.failedCount().stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    var xReport by mutableStateOf<CashSessionRepository.LocalXReport?>(null); private set
    var opening by mutableStateOf<CashSessionRepository.OpeningOptions?>(null); private set
    var cashContext by mutableStateOf<CashSessionRepository.CashContext?>(null); private set
    var closeBlocker by mutableStateOf<String?>(null); private set
    /** ADR-S106: the till's other currencies, for the value of a difference in one of them. */
    var till by mutableStateOf<com.poscafe.pos.data.repo.TillCurrencyEngine.Till?>(null); private set
    var error by mutableStateOf<String?>(null); private set
    /** Error shown inside the open/close/movement dialog that is on screen. */
    var dialogError by mutableStateOf<String?>(null); private set

    /** A drawer action is being recorded (the PIN check takes a moment): a second tap must not record it again. */
    var busy by mutableStateOf(false); private set

    val cashier get() = auth.current

    private fun record(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        viewModelScope.launch { action() }.invokeOnCompletion { busy = false }
    }

    fun refreshXReport() {
        viewModelScope.launch { xReport = sessions.xReport() }
    }

    fun loadOpening() {
        dialogError = null
        viewModelScope.launch { opening = sessions.openingOptions() }
    }

    /** Refresh what the close / movement dialogs need (tenders, accounts, blockers). */
    fun loadCashContext() {
        dialogError = null
        viewModelScope.launch {
            cashContext = sessions.context(null)
            closeBlocker = sessions.closeBlocker()
            till = sessions.till()
            xReport = sessions.xReport()
        }
    }

    fun openSession(
        registerId: String,
        float: Double,
        sourceId: String?,
        notes: String?,
        others: List<CashSessionRepository.OpeningCount>,
        onDone: () -> Unit,
    ) {
        val user = auth.current ?: return
        record {
            runCatching { sessions.open(user.userId, registerId, float, sourceId, notes, others) }
                .onFailure { dialogError = it.message }
                .onSuccess { dialogError = null; error = null; refreshXReport(); onDone() }
        }
    }

    fun closeSession(req: CloseRequest, onDone: () -> Unit) {
        val user = auth.current ?: return
        record {
            runCatching {
                // The approver is verified here against the synced PIN hashes and
                // again by the server when the close replays.
                val approval = req.managerPin?.let { pin ->
                    val mgr = auth.verifyPinFor(pin, "cash_session:approve_variance", excludeCurrent = true).getOrThrow()
                    CashSessionRepository.Approval(mgr.userId, pin)
                }
                sessions.close(user.userId, req.counted, req.varianceReason, req.closingAccounts, req.uncountedAccounts, approval, req.others)
            }
                .onFailure { dialogError = it.message }
                .onSuccess { dialogError = null; error = null; xReport = null; onDone() }
        }
    }

    /** "No sale": record a drawer opening without a sale on the open shift (LP2b). */
    fun recordNoSale(note: String?, onDone: () -> Unit) {
        val user = auth.current ?: return
        record {
            runCatching { sessions.recordNoSale(user.userId, note) }
                .onFailure { dialogError = it.message }
                .onSuccess {
                    dialogError = null
                    // The opening is recorded first, then the drawer opens. A printer that does not answer never
                    // undoes the record.
                    config.printerTarget()?.let { target ->
                        runCatching { printer.kickDrawer(target) }.onFailure { error = "Drawer did not open: ${it.message}" }
                    }
                    onDone()
                }
        }
    }

    fun recordMovement(
        type: String,
        amount: Double,
        reason: String,
        counterpartId: String?,
        managerPin: String?,
        currency: String?,
        onDone: () -> Unit,
    ) {
        val user = auth.current ?: return
        record {
            runCatching {
                val approval = managerPin?.let { pin ->
                    val mgr = auth.verifyPinFor(pin, "cash_session:cash_out", excludeCurrent = true).getOrThrow()
                    CashSessionRepository.Approval(mgr.userId, pin)
                }
                sessions.recordMovement(user.userId, type, amount, reason, counterpartId, approval, currency = currency)
            }
                .onFailure { dialogError = it.message }
                .onSuccess { dialogError = null; refreshXReport(); onDone() }
        }
    }

    var serverError by mutableStateOf<String?>(null); private set
    var serverBusy by mutableStateOf(false); private set

    /** Device settings need a manager PIN holding the permission the back office uses to register devices. */
    private suspend fun requireDeviceManager(pin: String): Boolean {
        val ok = auth.verifyPinFor(pin, DEVICE_PERMISSION).isSuccess
        if (!ok) serverError = "Manager PIN with $DEVICE_PERMISSION required"
        return ok
    }

    fun changeServer(url: String, pin: String, onDone: () -> Unit) {
        viewModelScope.launch {
            serverBusy = true; serverError = null
            try {
                if (!requireDeviceManager(pin)) return@launch
                serverError = sync.changeServer(url)
                if (serverError == null) {
                    SyncWorker.syncNow(context)
                    onDone()
                }
            } finally {
                serverBusy = false
            }
        }
    }

    fun saveOtherServer(url: String, pin: String, onDone: () -> Unit) = serverTask(pin) {
        serverError = sync.saveOtherServer(url)
        if (serverError == null) onDone()
    }

    fun switchAddress(pin: String, onDone: () -> Unit) = serverTask(pin) {
        serverError = sync.switchAddress()
        if (serverError == null) {
            SyncWorker.syncNow(context)
            onDone()
        }
    }

    private fun serverTask(pin: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            serverBusy = true; serverError = null
            try {
                if (requireDeviceManager(pin)) block()
            } finally {
                serverBusy = false
            }
        }
    }

    fun reenroll(pin: String) {
        viewModelScope.launch {
            serverBusy = true; serverError = null
            try {
                if (requireDeviceManager(pin)) sync.startReenroll()
            } finally {
                serverBusy = false
            }
        }
    }

    fun clearServerError() {
        serverError = null
    }

    /** Network printer: `host` or `host:port`. Saving it makes TCP the transport. */
    fun savePrinter(host: String?) {
        val text = host?.trim()?.takeIf { it.isNotBlank() }
        if (text != null && com.poscafe.pos.printing.PrinterTarget.parseTcp(text) == null) {
            printerMessage = "Enter an IP or host name, optionally :port"
            return
        }
        config.printerHost = text
        config.printerTransport = com.poscafe.pos.printing.PrinterTarget.TRANSPORT_TCP
        printerTransport = config.printerTransport
        printerMessage = if (text == null) "Printer removed" else "Saved"
    }

    /** The chosen receipt printer transport (`tcp`, `bluetooth`, `usb`), mirrored for the settings screen. */
    var printerTransport by mutableStateOf(config.printerTransport); private set
    var printerMessage by mutableStateOf<String?>(null); private set
    var printerBusy by mutableStateOf(false); private set

    fun selectPrinterTransport(transport: String) {
        config.printerTransport = transport
        printerTransport = transport
        printerMessage = null
    }

    fun choosePrinter(found: com.poscafe.pos.printing.PrinterDevices.Found) {
        when (val t = found.target) {
            is com.poscafe.pos.printing.PrinterTarget.Bluetooth -> {
                config.printerBtAddress = t.address
                config.printerBtName = t.name
                selectPrinterTransport(com.poscafe.pos.printing.PrinterTarget.TRANSPORT_BLUETOOTH)
            }
            is com.poscafe.pos.printing.PrinterTarget.Usb -> {
                config.printerUsbVendorId = t.vendorId
                config.printerUsbProductId = t.productId
                config.printerUsbName = t.name
                selectPrinterTransport(com.poscafe.pos.printing.PrinterTarget.TRANSPORT_USB)
                if (!com.poscafe.pos.printing.PrinterDevices.usbHasPermission(context, t)) {
                    com.poscafe.pos.printing.PrinterDevices.requestUsbPermission(context, t)
                }
            }
            is com.poscafe.pos.printing.PrinterTarget.Tcp -> savePrinter(t.label)
        }
        printerMessage = "Using ${found.target.label}"
    }

    /** Test page (or, with [drawer], a drawer pulse) on the configured printer. */
    fun testPrinter(drawer: Boolean = false) {
        val target = config.printerTarget() ?: run { printerMessage = "No printer chosen for this connection"; return }
        viewModelScope.launch {
            printerBusy = true
            printerMessage = null
            runCatching { if (drawer) printer.kickDrawer(target) else printer.printTest(target, config.receiptHeader()) }
                .onSuccess { printerMessage = if (drawer) "Drawer pulse sent" else "Test page sent" }
                .onFailure { printerMessage = "Print failed: ${it.message}" }
            printerBusy = false
        }
    }

    fun onUsbPermission(granted: Boolean) {
        printerMessage = if (granted) "USB printer allowed" else "USB printer access was refused"
    }

    var pinError by mutableStateOf<String?>(null); private set
    var pinSaved by mutableStateOf(false); private set

    fun changePin(currentPin: String, newPin: String) {
        pinError = null
        pinSaved = false
        val user = auth.current ?: return
        viewModelScope.launch {
            auth.changePin(user.userId, currentPin, newPin)
                .onSuccess { pinSaved = true }
                .onFailure { pinError = it.message ?: "Failed to change PIN" }
        }
    }
}

@Composable
fun MoreScreen(
    onOpenSync: () -> Unit,
    onLock: () -> Unit,
    onMenu: (() -> Unit)? = null,
    vm: MoreViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val session by vm.session.collectAsStateWithLifecycle()
    val hidden by vm.hidden.collectAsStateWithLifecycle()
    val queued by vm.queued.collectAsStateWithLifecycle()
    val failed by vm.failed.collectAsStateWithLifecycle()

    var showOpen by remember { mutableStateOf(false) }
    var showClose by remember { mutableStateOf(false) }
    var showMovement by remember { mutableStateOf<String?>(null) } // "pay_in" | "pay_out"
    var showNoSale by remember { mutableStateOf(false) }
    var showChangePin by remember { mutableStateOf(false) }
    var showServer by remember { mutableStateOf(false) }

    LaunchedEffect(session?.id) { vm.refreshXReport() }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            onMenu?.let {
                IconButton(onClick = it) { Icon(Icons.Filled.Menu, "Menu") }
            }
            Text("More", style = MaterialTheme.typography.headlineSmall)
        }

        // ---- Cash session ----
        PosCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Outlined.PointOfSale, null, tint = MaterialTheme.colorScheme.primary)
                    Text("Cash session", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.weight(1f))
                    val accents = com.poscafe.pos.ui.theme.LocalPosAccents.current
                    if (session != null) {
                        StatusPill("Open", accents.success, accents.successContainer)
                    } else {
                        StatusPill("Closed", MaterialTheme.colorScheme.onSurfaceVariant, MaterialTheme.colorScheme.surfaceContainerHigh)
                    }
                }
                if (session != null) {
                    vm.xReport?.let { x ->
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            StatCard("${x.salesCount}", "Sales", Modifier.weight(1f))
                            StatCard(if (hidden.sales) "Hidden" else Money.bare(x.salesTotal), "Takings", Modifier.weight(1f))
                            StatCard(if (hidden.cash) "Hidden" else Money.bare(x.expectedCash), "Expected cash", Modifier.weight(1f), accent = MaterialTheme.colorScheme.primary)
                        }
                        x.others.forEach { d ->
                            KVRow("Expected ${d.currency}", if (hidden.cash) "Hidden" else com.poscafe.pos.data.repo.TillCurrencyEngine.text(d.expected, d.currency))
                        }
                    }
                    // Two rows: three buttons in one row wrapped/clipped their
                    // labels ("Cash\nin") on phone widths.
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryButton("Cash in", { vm.loadCashContext(); showMovement = "pay_in" }, Modifier.weight(1f), height = 48.dp)
                        SecondaryButton("Cash out", { vm.loadCashContext(); showMovement = "pay_out" }, Modifier.weight(1f), height = 48.dp)
                    }
                    SecondaryButton("No sale (open drawer)", { vm.loadCashContext(); showNoSale = true }, Modifier.fillMaxWidth(), height = 48.dp)
                    PrimaryButton("Close session", { vm.loadCashContext(); showClose = true }, Modifier.fillMaxWidth(), height = 48.dp)
                } else {
                    Text(
                        "Open a session to track the drawer for this shift.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    PrimaryButton("Open session", { vm.loadOpening(); showOpen = true }, Modifier.fillMaxWidth(), height = 48.dp)
                }
                vm.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        }

        // ---- Sync (hidden in standalone — there is nothing to sync to) ----
        if (!vm.config.standalone) PosCard(Modifier.fillMaxWidth(), onClick = onOpenSync) {
            Row(
                Modifier.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Outlined.CloudSync, null, tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f)) {
                    Text("Sync", style = MaterialTheme.typography.titleMedium)
                    Text(
                        when {
                            failed > 0 -> "$failed rejected — needs review"
                            queued > 0 -> "$queued waiting to push"
                            else -> "All caught up"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (failed > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = { SyncWorker.syncNow(context) }) { Text("Sync now") }
            }
        }

        // ---- Printer ----
        PosCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Outlined.Print, null, tint = MaterialTheme.colorScheme.primary)
                    Text("Receipt printer", style = MaterialTheme.typography.titleMedium)
                }
                PrinterSettings(vm)
                // ADR-S096: print this branch's kitchen tickets for a cloud API (printers set to "relay").
                var relay by remember { mutableStateOf(vm.config.printRelayEnabled) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Kitchen print relay", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "Print the kitchen tickets of relay printers on this network",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    androidx.compose.material3.Switch(
                        checked = relay,
                        onCheckedChange = { relay = it; vm.config.printRelayEnabled = it },
                    )
                }
            }
        }

        // ---- Device ----
        PosCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Device", style = MaterialTheme.typography.titleMedium)
                KVRow("Cashier", vm.cashier?.displayName ?: "—")
                KVRow("Receipt prefix", if (vm.config.hasAssignedPrefix) vm.config.prefix else "${vm.config.prefix} (until the server assigns one)")
                KVRow("Server", vm.config.serverUrl ?: "—")
                vm.config.otherServerUrl?.let { KVRow("Other address", it) }
                KVRow("Device ID", vm.config.deviceId?.take(12)?.plus("…") ?: "—")
                Spacer(Modifier.height(4.dp))
                SecondaryButton("Change PIN", { showChangePin = true }, Modifier.fillMaxWidth(), height = 44.dp)
                if (!vm.config.standalone) {
                    SecondaryButton(
                        "Server address…",
                        { vm.clearServerError(); showServer = true },
                        Modifier.fillMaxWidth(),
                        height = 44.dp,
                    )
                }
            }
        }

        SecondaryButton("Lock terminal", onLock, Modifier.fillMaxWidth())
    }

    if (showOpen) {
        OpenSessionDialog(
            options = vm.opening,
            error = vm.dialogError,
            busy = vm.busy,
            onOpen = { id, float, sourceId, notes, others -> vm.openSession(id, float, sourceId, notes, others) { showOpen = false } },
            onDismiss = { showOpen = false },
        )
    }

    if (showClose) {
        CloseSessionDialog(
            x = vm.xReport,
            trackedTenders = vm.cashContext?.trackedTenders.orEmpty(),
            blocker = vm.closeBlocker,
            error = vm.dialogError,
            busy = vm.busy,
            blind = hidden.cash,
            till = vm.till,
            onClose = { req -> vm.closeSession(req) { showClose = false } },
            onDismiss = { showClose = false },
        )
    }

    showMovement?.let { type ->
        MovementDialog(
            type = type,
            context = vm.cashContext,
            error = vm.dialogError,
            busy = vm.busy,
            onSave = { amount, reason, counterpart, pin, currency ->
                vm.recordMovement(type, amount, reason, counterpart, pin, currency) { showMovement = null }
            },
            onDismiss = { showMovement = null },
        )
    }

    if (showNoSale) {
        NoSaleDialog(
            error = vm.dialogError,
            busy = vm.busy,
            onSave = { note -> vm.recordNoSale(note) { showNoSale = false } },
            onDismiss = { showNoSale = false },
        )
    }

    if (showServer) {
        ServerDialog(
            current = vm.config.serverUrl?.removeSuffix("/") ?: "",
            busy = vm.serverBusy,
            error = vm.serverError,
            onSave = { url, pin -> vm.changeServer(url, pin) { showServer = false } },
            other = vm.config.otherServerUrl?.removeSuffix("/") ?: "",
            onSaveOther = { url, pin -> vm.saveOtherServer(url, pin) { showServer = false } },
            onSwitch = { pin -> vm.switchAddress(pin) { showServer = false } },
            onReenroll = { pin -> vm.reenroll(pin) },
            onDismiss = { showServer = false },
        )
    }

    if (showChangePin) {
        ChangePinDialog(
            onSave = { current, newPin -> vm.changePin(current, newPin) },
            onDismiss = { showChangePin = false },
            vm = vm,
        )
    }
}

/**
 * Change the server address (checked against the server before saving) or
 * start a re-enrolment. Both need a manager PIN: the device token goes to
 * whatever address is entered here.
 */
@Composable
private fun ServerDialog(
    current: String,
    busy: Boolean,
    error: String?,
    onSave: (url: String, pin: String) -> Unit,
    /** The second address (the shop's server outside, or the one in the shop); "" when there is none. */
    other: String,
    onSaveOther: (url: String, pin: String) -> Unit,
    onSwitch: (pin: String) -> Unit,
    onReenroll: (pin: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var url by remember { mutableStateOf(current) }
    var second by remember { mutableStateOf(other) }
    var pin by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Server address") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("API URL, e.g. http://192.168.1.10:8080/api/v1") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = pin,
                    onValueChange = { v -> pin = v.filter { it.isDigit() }.take(8) },
                    label = { Text("Manager PIN") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                OutlinedTextField(
                    value = second,
                    onValueChange = { second = it },
                    label = { Text("Second address, in or outside the shop") },
                    supportingText = { Text("One address is used at a time. Change over when nothing waits to be sent.") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (second.trim().removeSuffix("/") != other) {
                    TextButton(onClick = { onSaveOther(second, pin) }, enabled = !busy && pin.length >= 4) { Text("Save second address") }
                } else if (other.isNotEmpty()) {
                    TextButton(onClick = { onSwitch(pin) }, enabled = !busy && pin.length >= 4) { Text("Use the second address") }
                }
                TextButton(onClick = { onReenroll(pin) }, enabled = !busy && pin.length >= 4) {
                    Text("Re-enroll this device…")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(url, pin) }, enabled = !busy && url.isNotBlank() && pin.length >= 4) {
                Text("Test & save")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") } },
    )
}

@Composable
private fun ChangePinDialog(
    onSave: (current: String, newPin: String) -> Unit,
    onDismiss: () -> Unit,
    vm: MoreViewModel,
) {
    var currentPin by remember { mutableStateOf("") }
    var newPin by remember { mutableStateOf("") }
    var confirmPin by remember { mutableStateOf("") }
    val mismatch = newPin.isNotBlank() && newPin != confirmPin
    val valid = currentPin.length >= 4 && newPin.length >= 4 && !mismatch

    // Close automatically once the async change succeeds.
    LaunchedEffect(vm.pinSaved) {
        if (vm.pinSaved) onDismiss()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.extraLarge,
        title = { Text("Change PIN", style = MaterialTheme.typography.headlineSmall) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = currentPin,
                    onValueChange = { currentPin = it.filter { c -> c.isDigit() }.take(8) },
                    label = { Text("Current PIN") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = newPin,
                    onValueChange = { newPin = it.filter { c -> c.isDigit() }.take(8) },
                    label = { Text("New PIN (4-8 digits)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = confirmPin,
                    onValueChange = { confirmPin = it.filter { c -> c.isDigit() }.take(8) },
                    label = { Text("Confirm new PIN") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (mismatch) {
                    Text("PINs do not match", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                vm.pinError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                if (vm.pinSaved) {
                    Text("PIN updated", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(
                enabled = valid,
                shape = MaterialTheme.shapes.medium,
                onClick = { onSave(currentPin, newPin) },
            ) { Text("Change PIN") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * Receipt printer connection: network (TCP 9100, the default), a paired Bluetooth printer (SPP) or a USB printer.
 * The cash drawer is wired to the receipt printer, so it follows the same choice.
 */
@Composable
private fun PrinterSettings(vm: MoreViewModel) {
    val context = LocalContext.current
    val transport = vm.printerTransport
    var picker by remember { mutableStateOf<List<com.poscafe.pos.printing.PrinterDevices.Found>?>(null) }
    var pickerTitle by remember { mutableStateOf("") }

    val btPermission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            pickerTitle = "Paired Bluetooth printers"
            picker = com.poscafe.pos.printing.PrinterDevices.pairedBluetooth(context)
        } else {
            vm.selectPrinterTransport(com.poscafe.pos.printing.PrinterTarget.TRANSPORT_BLUETOOTH)
        }
    }

    // The system answers a USB access request with a broadcast to this app.
    DisposableEffect(Unit) {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, intent: android.content.Intent) {
                if (intent.action == com.poscafe.pos.printing.PrinterDevices.ACTION_USB_PERMISSION) {
                    vm.onUsbPermission(intent.getBooleanExtra(android.hardware.usb.UsbManager.EXTRA_PERMISSION_GRANTED, false))
                }
            }
        }
        androidx.core.content.ContextCompat.registerReceiver(
            context, receiver, android.content.IntentFilter(com.poscafe.pos.printing.PrinterDevices.ACTION_USB_PERMISSION),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    val options = listOf(
        com.poscafe.pos.printing.PrinterTarget.TRANSPORT_TCP to "Network",
        com.poscafe.pos.printing.PrinterTarget.TRANSPORT_BLUETOOTH to "Bluetooth",
        com.poscafe.pos.printing.PrinterTarget.TRANSPORT_USB to "USB",
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (key, label) ->
            FilterChip(selected = transport == key, onClick = { vm.selectPrinterTransport(key) }, label = { Text(label) })
        }
    }
    when (transport) {
        com.poscafe.pos.printing.PrinterTarget.TRANSPORT_BLUETOOTH -> {
            KVRow("Printer", vm.config.printerBtAddress?.let { a -> vm.config.printerBtName?.let { "$it ($a)" } ?: a } ?: "None chosen")
            SecondaryButton(
                "Choose paired printer…",
                {
                    if (com.poscafe.pos.printing.PrinterDevices.hasBluetoothPermission(context)) {
                        pickerTitle = "Paired Bluetooth printers"
                        picker = com.poscafe.pos.printing.PrinterDevices.pairedBluetooth(context)
                    } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                        btPermission.launch(android.Manifest.permission.BLUETOOTH_CONNECT)
                    }
                },
                Modifier.fillMaxWidth(),
                height = 44.dp,
            )
        }
        com.poscafe.pos.printing.PrinterTarget.TRANSPORT_USB -> {
            val usbName = if (vm.config.printerUsbVendorId == 0 && vm.config.printerUsbProductId == 0) null
            else com.poscafe.pos.printing.PrinterTarget.Usb(vm.config.printerUsbVendorId, vm.config.printerUsbProductId, vm.config.printerUsbName).label
            KVRow("Printer", usbName ?: "None chosen")
            SecondaryButton(
                "Choose USB printer…",
                {
                    pickerTitle = "Connected USB printers"
                    picker = com.poscafe.pos.printing.PrinterDevices.attachedUsb(context)
                },
                Modifier.fillMaxWidth(),
                height = 44.dp,
            )
        }
        else -> {
            var printer by remember { mutableStateOf(vm.config.printerHost ?: "") }
            OutlinedTextField(
                value = printer,
                onValueChange = { printer = it },
                label = { Text("Printer IP (ESC/POS, port 9100)") },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
                trailingIcon = {
                    TextButton(onClick = { vm.savePrinter(printer) }) { Text("Save") }
                },
            )
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { vm.testPrinter() }, enabled = !vm.printerBusy, shape = MaterialTheme.shapes.medium) {
            Text("Test print")
        }
        OutlinedButton(onClick = { vm.testPrinter(drawer = true) }, enabled = !vm.printerBusy, shape = MaterialTheme.shapes.medium) {
            Text("Open drawer")
        }
    }
    vm.printerMessage?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }

    picker?.let { found ->
        AlertDialog(
            onDismissRequest = { picker = null },
            title = { Text(pickerTitle) },
            text = {
                if (found.isEmpty()) {
                    Text(
                        if (pickerTitle.startsWith("Paired")) "No paired devices. Pair the printer in Android Bluetooth settings first."
                        else "No USB printer is connected.",
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        found.forEach { f ->
                            TextButton(onClick = { vm.choosePrinter(f); picker = null }, modifier = Modifier.fillMaxWidth()) {
                                Text(f.target.label, modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { picker = null }) { Text("Close") } },
        )
    }
}
