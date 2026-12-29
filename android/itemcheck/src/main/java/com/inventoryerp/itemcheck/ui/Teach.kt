package com.inventoryerp.itemcheck.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.inventoryerp.itemcheck.Bench
import com.inventoryerp.itemcheck.core.Item
import com.inventoryerp.itemcheck.data.Side
import kotlinx.coroutines.launch

/** A barcode nobody knows yet, with the picture it was read in. */
private class Unknown(val code: String?, val photo: Bitmap?)

/** Shows the app what each item looks like: scan it, say which one it is when the barcode is new, then eight photos. */
@Composable
fun Teach(bench: Bench, lens: Lens, home: () -> Unit) {
    val items by bench.shop.items.collectAsState()
    val shots by bench.shop.shots.collectAsState()
    val left by bench.left.collectAsState()
    val scope = rememberCoroutineScope()
    var chosen by remember { mutableStateOf<String?>(null) }
    var unknown by remember { mutableStateOf<Unknown?>(null) }
    var adding by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    /** The item whose photos were just finished: its label is often still in view, and must not open it again. */
    var finished by remember { mutableStateOf<String?>(null) }
    val item = items.firstOrNull { it.id == chosen }
    val asked = unknown

    fun start(i: Item, u: Unknown?) = scope.launch {
        if (u?.code != null) bench.shop.link(u.code, i.id)
        chosen = i.id
        unknown = null
        adding = false
        if (u?.photo != null && nextSide(shots, i.id) == Side.BEEP) bench.teach(i.id, Side.BEEP, u.photo)
        bench.relearn()
    }

    when {
        adding -> NewItem({ adding = false }) { name, price -> scope.launch { start(bench.shop.add(name, price), asked) } }
        asked != null -> {
            BackHandler { unknown = null }
            Column(Modifier.fillMaxSize()) {
                TopBar("Which item is this?", { unknown = null })
                // Items without a barcode are the likely ones
                Pick(items.sortedBy { it.codes.size + it.found.size > 0 }, Modifier.weight(1f), about = { (it.codes + it.found).joinToString(" ").ifEmpty { "no barcode yet" } }, onPick = { start(it, asked) }) {
                    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (asked.code != null) Text("Barcode ${asked.code} is new.")
                        SmallButton("It is not in the list") { adding = true }
                    }
                }
            }
        }
        else -> Column(Modifier.fillMaxSize()) {
            val side = item?.let { nextSide(shots, it.id) }
            TopBar(item?.name ?: "Take photos", if (item == null) home else ({ chosen = null }))
            if (item != null) BackHandler { chosen = null }
            lens.View(Modifier.weight(1f).fillMaxWidth(), open = item == null && !busy) { beep ->
                val known = bench.shop.byCode(beep.code)
                val again = known != null && known.id == finished
                finished = null
                if (again) return@View
                busy = true
                scope.launch {
                    val photo = beep.photo()
                    failed = photo == null
                    if (photo != null) if (known != null) start(known, Unknown(null, photo)) else unknown = Unknown(beep.code, photo)
                    busy = false
                }
            }
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (failed) Note(Tone.STOP, "The camera gave no photo", text = "Please try once more.")
                when {
                    item == null -> {
                        Text("${taughtItems(items, shots)} of ${items.size} items have their photos" + if (left > 0) ", $left photos are being read" else "")
                        Note(Tone.INFO, if (busy) "One moment" else "Scan the item's own barcode", text = "Hold the item as you do at the till.")
                        SmallButton("The item has no barcode") { unknown = Unknown(null, null) }
                    }
                    side == null -> {
                        Note(Tone.GOOD, "All ${Side.entries.size} photos are taken")
                        BigButton("Next item") { finished = item.id; chosen = null }
                        SmallButton("Take them again") { scope.launch { bench.forget(item.id) } }
                    }
                    else -> {
                        val n = Side.entries.indexOf(side)
                        Note(Tone.INFO, "Photo ${n + 1} of ${Side.entries.size}", text = side.ask)
                        BigButton(if (busy) "One moment" else "Take photo", enabled = !busy) {
                            busy = true
                            scope.launch {
                                val photo = lens.take()
                                failed = photo == null
                                if (photo != null) bench.teach(item.id, side, photo)
                                busy = false
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (n > 0) SmallButton("Last one again") { scope.launch { bench.untake(item.id, Side.entries[n - 1]) } }
                            SmallButton("Stop here") { finished = item.id; chosen = null }
                        }
                    }
                }
            }
        }
    }
}
