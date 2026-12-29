package com.inventoryerp.itemcheck.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.inventoryerp.itemcheck.Bench
import com.inventoryerp.itemcheck.core.Item
import com.inventoryerp.itemcheck.core.ItemList
import com.inventoryerp.itemcheck.core.Kind
import com.inventoryerp.itemcheck.core.Mark
import com.inventoryerp.itemcheck.core.Score
import com.inventoryerp.itemcheck.core.Trial
import com.inventoryerp.itemcheck.data.Shop
import com.inventoryerp.itemcheck.data.Shot
import com.inventoryerp.itemcheck.data.Side
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Page { HOME, ITEMS, TEACH, TEST, RESULT, SCANNER }

/** How many items have enough photos to be tested. */
fun taughtItems(items: List<Item>, shots: List<Shot>): Int = shots.groupingBy(Shot::item).eachCount().let { n -> items.count { (n[it.id] ?: 0) >= Shop.ENOUGH } }

@Composable
fun Screens(bench: Bench, lens: Lens) {
    var page by rememberSaveable { mutableStateOf(Page.HOME) }
    val home = { page = Page.HOME }
    BackHandler(page != Page.HOME, home)
    when (page) {
        Page.HOME -> Home(bench) { page = it }
        Page.ITEMS -> Items(bench, home)
        Page.TEACH -> Teach(bench, lens, home)
        Page.TEST -> Test(bench, lens, home)
        Page.RESULT -> Result(bench, home)
        Page.SCANNER -> Scanner(bench, home)
    }
}

@Composable
private fun Home(bench: Bench, go: (Page) -> Unit) {
    val items by bench.shop.items.collectAsState()
    val shots by bench.shop.shots.collectAsState()
    val checks by bench.shop.checks.collectAsState()
    val notes by bench.shop.notes.collectAsState()
    val left by bench.left.collectAsState()
    val taught = taughtItems(items, shots)
    Sheet("AXEN Item Check") {
        Text("Does the barcode belong to the item? This app works without internet; nothing leaves the phone unless you share it.", style = MaterialTheme.typography.bodyLarge)
        Card("1. Item list", if (items.isEmpty()) "Open your list, or add items by hand" else "${items.size} items") { go(Page.ITEMS) }
        Card(
            "2. Take photos", if (items.isEmpty()) "First open your list" else "$taught of ${items.size} items have their photos" + if (left > 0) ", $left photos are being read" else "",
            enabled = items.isNotEmpty(),
        ) { go(Page.TEACH) }
        fun done(kind: Kind) = Score(checks, kind, Bench.MAIN).done
        Card(
            "3. Test",
            if (taught < 2) "First take the photos of at least two items" else "Normal ${done(Kind.NORMAL)} of ${Kind.NORMAL.goal}, swapped ${done(Kind.SWAP)} of ${Kind.SWAP.goal}, other size ${done(Kind.SIZE)} of ${Kind.SIZE.goal}",
            enabled = taught > 1,
        ) { go(Page.TEST) }
        val mark = Trial.result(Trial.rules(checks, Bench.MAIN))
        Card(
            "4. Result", when (mark) { Mark.OPEN -> "Not enough scans yet"; Mark.MET -> "Passed"; Mark.MISSED -> "Not passed" },
        ) { go(Page.RESULT) }
        Card(
            "5. This phone as the till's scanner", when (notes.bluetooth) { null -> "Not tried yet"; true -> "It works with this phone"; false -> "It does not work with this phone" },
        ) { go(Page.SCANNER) }
    }
}

@Composable
private fun Items(bench: Bench, back: () -> Unit) {
    val items by bench.shop.items.collectAsState()
    val shots by bench.shop.shots.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var problems by remember { mutableStateOf<List<String>?>(null) }
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    var adding by rememberSaveable { mutableStateOf(false) }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { file ->
        if (file != null) scope.launch {
            val text = withContext(Dispatchers.IO) { runCatching { context.contentResolver.openInputStream(file)?.use { it.readBytes().decodeToString() } }.getOrNull() }
            problems = if (text == null) listOf("The file could not be opened") else ItemList.read(text).let { read ->
                if (read.items.isNotEmpty()) { bench.shop.open(read.items); bench.relearn() }
                read.problems
            }
        }
    }
    val item = items.firstOrNull { it.id == chosen }
    when {
        adding -> NewItem({ adding = false }) { name, price -> scope.launch { bench.shop.add(name, price); bench.relearn(); adding = false } }
        item != null -> OneItem(bench, item, shots.count { it.item == item.id }) { chosen = null }
        else -> Column(Modifier.fillMaxSize()) {
            TopBar("Item list", back)
            Pick(items, Modifier.weight(1f), about = { i -> about(i, shots.count { it.item == i.id }) }, onPick = { chosen = it.id }) {
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SmallButton("Open a list") { open.launch(arrayOf("text/*", "application/csv", "application/vnd.ms-excel", "application/octet-stream")) }
                        SmallButton("Add an item") { adding = true }
                    }
                    if (items.isEmpty()) Text("A list is a CSV file whose first line names the columns: code, name, barcode, price.")
                    problems?.let { p ->
                        if (p.isEmpty()) Note(Tone.GOOD, "The list is in: ${items.size} items")
                        else Note(Tone.LOOK, if (items.isEmpty()) "The list could not be used" else "The list is in, please look at this", text = p.take(6).joinToString("\n") + if (p.size > 6) "\nand ${p.size - 6} more" else "")
                    }
                }
            }
        }
    }
}

private fun about(item: Item, photos: Int): String = listOfNotNull(
    item.price, (item.codes + item.found).ifEmpty { null }?.joinToString(" ") ?: "no barcode yet", if (photos == 0) "no photos" else "$photos photos",
).joinToString(" · ")

@Composable
private fun OneItem(bench: Bench, item: Item, photos: Int, back: () -> Unit) {
    val scope = rememberCoroutineScope()
    var sure by remember { mutableStateOf(false) }
    BackHandler(onBack = back)
    Sheet(item.name, back) {
        Text(about(item, photos), style = MaterialTheme.typography.bodyLarge)
        if (item.found.isNotEmpty()) Note(Tone.INFO, "Scanned here: ${item.found.joinToString(" ")}", text = "Share the new barcodes on the page Result, then use Import on the product page of the ERP.")
        if (photos > 0) {
            if (!sure) SmallButton("Delete its photos") { sure = true }
            else Note(Tone.STOP, "Delete the $photos photos of this item?") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallButton("Delete them") { scope.launch { bench.forget(item.id); sure = false } }
                    SmallButton("Keep them") { sure = false }
                }
            }
        }
    }
}

@Composable
fun NewItem(back: () -> Unit, save: (name: String, price: String?) -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    var price by rememberSaveable { mutableStateOf("") }
    BackHandler(onBack = back)
    Sheet("New item", back) {
        Field("Name with size, such as Gin 750 ml", name) { name = it }
        Field("Price (you may leave it out)", price) { price = it }
        BigButton("Save", enabled = name.isNotBlank() && (price.isBlank() || ItemList.amount(price) != null)) { save(name, price.ifBlank { null }) }
    }
}

/** A list to search in and choose from. */
@Composable
fun Pick(items: List<Item>, modifier: Modifier = Modifier, about: (Item) -> String, onPick: (Item) -> Unit, above: @Composable () -> Unit = {}) {
    var search by rememberSaveable { mutableStateOf("") }
    val words = search.lowercase().split(' ').filter(String::isNotBlank)
    val found = items.filter { i -> words.all { it in i.name.lowercase() || it in i.id.lowercase() || i.has(it) } }
    Column(modifier) {
        above()
        if (items.size > 6) Field("Search", search, Modifier.padding(16.dp, 8.dp)) { search = it }
        LazyColumn(Modifier.weight(1f)) {
            items(found, key = Item::id) { i ->
                TextButton({ onPick(i) }, Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth()) {
                        Text(i.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onBackground)
                        Text(about(i), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
            }
        }
    }
}

/** The first side of an item that has no photo yet, or null when all are there. */
fun nextSide(shots: List<Shot>, item: String): Side? = Side.entries.firstOrNull { s -> shots.none { it.item == item && it.side == s } }
