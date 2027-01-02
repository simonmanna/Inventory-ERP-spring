package com.poscafe.pos.ui.screens.manage

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.poscafe.pos.data.local.dao.InventoryDao
import com.poscafe.pos.data.local.dao.MenuDao
import com.poscafe.pos.data.local.dao.ProductDao
import com.poscafe.pos.data.local.dao.SettingsDao
import com.poscafe.pos.data.local.dao.SupplierDao
import com.poscafe.pos.data.local.entity.InventoryMovementEntity
import com.poscafe.pos.data.local.entity.MenuItemEntity
import com.poscafe.pos.data.local.entity.ProductEntity
import com.poscafe.pos.data.local.entity.SupplierEntity
import com.poscafe.pos.data.repo.AuthRepository
import com.poscafe.pos.data.repo.StockRepository
import com.poscafe.pos.ui.components.ApprovalGate
import com.poscafe.pos.ui.components.ApprovalPinDialog
import com.poscafe.pos.ui.components.EmptyState
import com.poscafe.pos.ui.components.StatusPill
import com.poscafe.pos.ui.theme.LocalPosAccents
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class StockViewModel @Inject constructor(
    menuDao: MenuDao,
    supplierDao: SupplierDao,
    productDao: ProductDao,
    productVariantDao: com.poscafe.pos.data.local.dao.ProductVariantDao,
    settingsDao: SettingsDao,
    private val inventoryDao: InventoryDao,
    private val auth: AuthRepository,
    private val stock: StockRepository,
) : ViewModel() {
    val items: StateFlow<List<MenuItemEntity>> =
        menuDao.allItemsIncludingUnavailable().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val levels: StateFlow<List<InventoryDao.StockLevel>> =
        inventoryDao.stockLevels().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val products: StateFlow<List<ProductEntity>> =
        productDao.all().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    /** Local movement sums — also the trigger to refresh [productOnHand]. */
    val productLevels: StateFlow<List<InventoryDao.ProductStockLevel>> =
        inventoryDao.productStockLevels().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Phase I6: active product variants — a product with variants keeps its stock per variant. */
    val variants: StateFlow<List<com.poscafe.pos.data.local.entity.ProductVariantEntity>> =
        productVariantDao.allActive().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Server on-hand at this till's location + device movements since the last pull. */
    var productOnHand by mutableStateOf<Map<String, Double>>(emptyMap()); private set
    var variantOnHand by mutableStateOf<Map<Pair<String, String?>, Double>>(emptyMap()); private set
    var locationName by mutableStateOf<String?>(null); private set
    var error by mutableStateOf<String?>(null); private set
    val approval = ApprovalGate(auth, StockRepository.APPROVE_PERMISSION)
    val syncsStock: Boolean get() = stock.syncsStock

    fun refreshOnHand() {
        viewModelScope.launch {
            variantOnHand = stock.variantOnHand()
            productOnHand = stock.productOnHand()
            locationName = stock.location()?.name
        }
    }
    val movements: StateFlow<List<InventoryMovementEntity>> =
        inventoryDao.recent(200).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val suppliers: StateFlow<List<SupplierEntity>> =
        supplierDao.all().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** menuItemId → reorder threshold (device-local); drives the low-stock pill. */
    val reorderByItem: StateFlow<Map<String, Double>> =
        menuDao.allLocalMeta()
            .map { list -> list.mapNotNull { m -> m.reorderPoint?.let { rp -> m.menuItemId to rp } }.toMap() }
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** Recent movements for one item — powers the per-item history sheet. */
    suspend fun history(id: String, isProduct: Boolean): List<InventoryMovementEntity> =
        if (isProduct) inventoryDao.forProduct(id) else inventoryDao.forMenuItem(id)

    /** Which catalog leads the Levels list (retail → products first). */
    val isRetailMode: StateFlow<Boolean> = settingsDao.byKeyFlow("pos.mode")
        .map { setting ->
            setting?.valueJson?.let { v ->
                runCatching {
                    (kotlinx.serialization.json.Json.parseToJsonElement(v) as? kotlinx.serialization.json.JsonPrimitive)?.content == "retail"
                }.getOrDefault(false)
            } ?: false
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Record a manual movement. qty is entered positive; the type sets the sign
     *  (purchase +, waste/transfer −, adjustment carries its own direction).
     *  Product rows use menuItemId = "" + productId, matching sale movements, and
     *  reach the server as stock in/out — which needs an approver. */
    fun record(menuItemId: String, productId: String?, type: String, qty: Double, direction: Int, unitCost: Double?, supplierId: String?, reason: String?, variantId: String? = null, onDone: () -> Unit) {
        error = null
        approval.request(
            viewModelScope,
            needed = productId != null && stock.syncsStock,
            selfApproverId = stock.selfApproval()?.approverId,
        ) { approverId, pin ->
            runCatching {
                stock.record(
                    menuItemId, productId, type, qty, direction, unitCost, supplierId, reason,
                    approval = approverId?.let { StockRepository.Approval(it, pin) },
                    variantId = variantId,
                )
            }.onSuccess { refreshOnHand(); onDone() }
                .onFailure { error = it.message }
        }
    }

    fun submitPin(pin: String) = approval.submit(viewModelScope, pin)
}

/** One row in the Levels list — either a menu item or a retail product. */
private data class StockRow(
    val id: String,
    val name: String,
    val isProduct: Boolean,
    val onHand: Double,
    val reorder: Double? = null,
    val variantId: String? = null,
)

/** An item without a reorder point of its own is low from here down. */
internal const val LOW_STOCK_DEFAULT = 5.0

/** At or below its reorder point (or the default). The Easy Report's "Low stock" follows the same rule. */
internal fun isLowStock(onHand: Double, reorder: Double?): Boolean = onHand <= (reorder ?: LOW_STOCK_DEFAULT)

private fun StockRow.isLow(): Boolean = isLowStock(onHand, reorder)

/** Movement-based stock: on-hand is always the sum of movements, never a
 *  stored counter. Sales deduct automatically at checkout. */
@Composable
fun StockScreen(onBack: () -> Unit, vm: StockViewModel = hiltViewModel()) {
    var tab by remember { mutableStateOf(0) }
    val items by vm.items.collectAsStateWithLifecycle()
    val levels by vm.levels.collectAsStateWithLifecycle()
    val products by vm.products.collectAsStateWithLifecycle()
    val productLevels by vm.productLevels.collectAsStateWithLifecycle()
    val movements by vm.movements.collectAsStateWithLifecycle()
    val suppliers by vm.suppliers.collectAsStateWithLifecycle()
    val isRetail by vm.isRetailMode.collectAsStateWithLifecycle()
    val reorderByItem by vm.reorderByItem.collectAsStateWithLifecycle()

    val levelByItem = remember(levels) { levels.associate { it.menuItemId to it.onHand } }
    LaunchedEffect(productLevels) { vm.refreshOnHand() }
    // The server-synced figure when this device has one; the local movement sum otherwise.
    val levelByProduct = remember(productLevels, vm.productOnHand) {
        productLevels.groupBy({ it.productId }, { it.onHand }).mapValues { (_, qs) -> qs.sum() } + vm.productOnHand
    }
    val itemNames = remember(items) { items.associate { it.id to it.name } }
    val productNames = remember(products) { products.associate { it.id to it.name } }
    var lowOnly by remember { mutableStateOf(false) }
    // Levels list: both catalogs, active mode's catalog first, empty ones hidden.
    val variants by vm.variants.collectAsStateWithLifecycle()
    val levelByVariant = remember(productLevels, vm.variantOnHand) {
        productLevels.associate { (it.productId to it.variantId) to it.onHand } + vm.variantOnHand
    }
    val sections = remember(items, products, variants, levelByItem, levelByProduct, levelByVariant, isRetail, reorderByItem, lowOnly) {
        val menuRows = items.map { StockRow(it.id, it.name, isProduct = false, onHand = levelByItem[it.id] ?: 0.0, reorder = reorderByItem[it.id]) }
        val variantsByProduct = variants.groupBy { it.productId }
        val productRows = products.flatMap { p ->
            val vs = variantsByProduct[p.id].orEmpty()
            if (p.hasVariants && vs.isNotEmpty()) {
                vs.map { v -> StockRow(p.id, "${p.name} · ${v.name}", isProduct = true, onHand = levelByVariant[p.id to v.id] ?: 0.0, variantId = v.id) }
            } else {
                listOf(StockRow(p.id, p.name, isProduct = true, onHand = levelByProduct[p.id] ?: 0.0))
            }
        }
        val ordered =
            if (isRetail) listOf("Retail products" to productRows, "Menu items" to menuRows)
            else listOf("Menu items" to menuRows, "Retail products" to productRows)
        ordered.map { (title, rows) -> title to (if (lowOnly) rows.filter { it.isLow() } else rows) }
            .filter { it.second.isNotEmpty() }
    }
    var recordFor by remember { mutableStateOf<StockRow?>(null) }
    var detailFor by remember { mutableStateOf<StockRow?>(null) }

    ManageScaffold(
        title = "Stock & inventory",
        onBack = onBack,
        header = {
            TabRow(
                selectedTabIndex = tab,
                containerColor = MaterialTheme.colorScheme.background,
                contentColor = MaterialTheme.colorScheme.primary,
            ) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Levels") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Movements") })
            }
        },
    ) { _ ->
        if (tab == 0) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilterChip(selected = lowOnly, onClick = { lowOnly = !lowOnly }, label = { Text("Low stock only") })
                    vm.locationName?.let {
                        Text("  @ $it", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.weight(1f))
                    Text("Tap an item for history / adjust", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (sections.isEmpty()) {
                    EmptyState(
                        icon = Icons.Outlined.Inventory2,
                        title = if (lowOnly) "Nothing low" else "No products",
                        subtitle = if (lowOnly) "Everything is above its reorder point." else "Add menu items or sync retail products — stock is tracked per item.",
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp, top = 8.dp),
                    ) {
                        sections.forEach { (title, rows) ->
                            if (sections.size > 1) {
                                item(key = "header-$title") {
                                    Text(
                                        title,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
                                    )
                                }
                            }
                            items(rows, key = { (if (it.isProduct) "p:" else "m:") + it.id + (it.variantId?.let { v -> ":$v" } ?: "") }) { row ->
                                Surface(
                                    onClick = { detailFor = row },
                                    shape = MaterialTheme.shapes.large,
                                    color = MaterialTheme.colorScheme.surface,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Text(
                                            row.name,
                                            style = MaterialTheme.typography.titleSmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        val accents = LocalPosAccents.current
                                        when {
                                            row.onHand <= 0 -> StatusPill(
                                                fmtQty(row.onHand),
                                                MaterialTheme.colorScheme.onErrorContainer,
                                                MaterialTheme.colorScheme.errorContainer,
                                            )
                                            row.isLow() -> StatusPill(fmtQty(row.onHand), accents.warning, accents.warningContainer)
                                            else -> StatusPill(fmtQty(row.onHand), accents.success, accents.successContainer)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else {
            if (movements.isEmpty()) {
                EmptyState(
                    icon = Icons.Outlined.Inventory2,
                    title = "No movements yet",
                    subtitle = "Sales, purchases, waste and adjustments all land here.",
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                val timeFmt = remember { DateTimeFormatter.ofPattern("d MMM HH:mm").withZone(ZoneId.systemDefault()) }
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp, top = 8.dp),
                ) {
                    items(movements, key = { it.id }) { m ->
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        m.productId?.let { productNames[it] } ?: itemNames[m.menuItemId] ?: "Unknown item",
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        "${timeFmt.format(Instant.ofEpochMilli(m.occurredAt))} · ${m.type}${m.reason?.let { " · $it" } ?: ""}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text(
                                    (if (m.qtyDelta > 0) "+" else "") + fmtQty(m.qtyDelta),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (m.qtyDelta >= 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    detailFor?.let { row ->
        ItemHistoryDialog(
            row = row,
            loadHistory = { vm.history(row.id, row.isProduct) },
            onRecord = { detailFor = null; recordFor = row },
            onDismiss = { detailFor = null },
        )
    }

    recordFor?.let { row ->
        RecordMovementDialog(
            name = row.name,
            onHand = row.onHand,
            suppliers = suppliers,
            synced = row.isProduct && vm.syncsStock,
            error = vm.error,
            onRecord = { type, qty, direction, cost, supplierId, reason ->
                vm.record(
                    menuItemId = if (row.isProduct) "" else row.id,
                    productId = if (row.isProduct) row.id else null,
                    type = type, qty = qty, direction = direction,
                    unitCost = cost, supplierId = supplierId, reason = reason,
                    variantId = row.variantId,
                ) { recordFor = null }
            },
            onDismiss = { recordFor = null },
        )
    }

    if (vm.approval.prompting) {
        ApprovalPinDialog(
            title = "Approve stock movement",
            message = "Stock movements post to the books immediately. A manager with stock-approval rights must approve.",
            error = vm.approval.error,
            onSubmit = vm::submitPin,
            onDismiss = vm.approval::cancel,
        )
    }
}

private fun fmtQty(q: Double): String = if (q % 1.0 == 0.0) q.toInt().toString() else "%.2f".format(q)

@Composable
private fun ItemHistoryDialog(
    row: StockRow,
    loadHistory: suspend () -> List<InventoryMovementEntity>,
    onRecord: () -> Unit,
    onDismiss: () -> Unit,
) {
    var history by remember { mutableStateOf<List<InventoryMovementEntity>?>(null) }
    LaunchedEffect(row.id) { history = loadHistory() }
    val timeFmt = remember { DateTimeFormatter.ofPattern("d MMM HH:mm").withZone(ZoneId.systemDefault()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.extraLarge,
        title = {
            Column {
                Text(row.name, style = MaterialTheme.typography.headlineSmall)
                Text("On hand ${fmtQty(row.onHand)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        text = {
            when (val h = history) {
                null -> Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                else -> if (h.isEmpty()) {
                    Text("No movements yet.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    LazyColumn(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(h, key = { it.id }) { m ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f)) {
                                    Text(m.type.replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        "${timeFmt.format(Instant.ofEpochMilli(m.occurredAt))}${m.reason?.let { " · $it" } ?: ""}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text(
                                    (if (m.qtyDelta > 0) "+" else "") + fmtQty(m.qtyDelta),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (m.qtyDelta >= 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { Button(shape = MaterialTheme.shapes.medium, onClick = onRecord) { Text("Record movement") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun RecordMovementDialog(
    name: String,
    onHand: Double,
    suppliers: List<SupplierEntity>,
    synced: Boolean,
    error: String?,
    onRecord: (type: String, qty: Double, direction: Int, unitCost: Double?, supplierId: String?, reason: String?) -> Unit,
    onDismiss: () -> Unit,
) {
    var type by remember { mutableStateOf("purchase") }
    var qty by remember { mutableStateOf("") }
    var direction by remember { mutableStateOf(1) }
    var cost by remember { mutableStateOf("") }
    var supplierId by remember { mutableStateOf<String?>(null) }
    var reason by remember { mutableStateOf("") }
    val qtyValue = qty.toDoubleOrNull()

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.extraLarge,
        title = {
            Column {
                Text(name, style = MaterialTheme.typography.headlineSmall)
                Text(
                    "On hand: ${fmtQty(onHand)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TypeChip("Purchase", type == "purchase") { type = "purchase" }
                    TypeChip("Waste", type == "waste") { type = "waste" }
                    TypeChip("Adjust", type == "adjustment") { type = "adjustment" }
                    // Branch transfers go through the back office (goods in transit).
                    if (!synced) TypeChip("Transfer", type == "transfer") { type = "transfer" }
                }
                OutlinedTextField(
                    value = qty, onValueChange = { qty = it.filter { c -> c.isDigit() || c == '.' } },
                    label = { Text("Quantity") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth(),
                )
                if (type == "adjustment") {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TypeChip("Add (+)", direction == 1) { direction = 1 }
                        TypeChip("Remove (−)", direction == -1) { direction = -1 }
                    }
                }
                if (type == "purchase") {
                    OutlinedTextField(
                        value = cost, onValueChange = { cost = it.filter { c -> c.isDigit() || c == '.' } },
                        label = { Text("Unit cost (${com.poscafe.pos.ui.components.Money.code}, optional)") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth(),
                    )
                    if (suppliers.isNotEmpty()) {
                        Text("Supplier", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            suppliers.forEach { s ->
                                TypeChip(s.name, supplierId == s.id) {
                                    supplierId = if (supplierId == s.id) null else s.id
                                }
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = reason, onValueChange = { reason = it },
                    label = { Text(if (synced) "Reason (required)" else "Reason / note") },
                    shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth(),
                )
                if (synced) {
                    val goesIn = type == "purchase" || (type == "adjustment" && direction == 1)
                    Text(
                        "Syncs to the server as a stock ${if (goesIn) "in" else "out"}.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Button(
                enabled = qtyValue != null && qtyValue > 0 && (!synced || reason.isNotBlank()),
                shape = MaterialTheme.shapes.medium,
                onClick = {
                    onRecord(type, qtyValue ?: 0.0, direction, cost.toDoubleOrNull(), supplierId, reason)
                },
            ) { Text("Record") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun TypeChip(label: String, selected: Boolean, onClick: () -> Unit) {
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
