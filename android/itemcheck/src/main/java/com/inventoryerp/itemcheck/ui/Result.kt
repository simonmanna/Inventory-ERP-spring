package com.inventoryerp.itemcheck.ui

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import com.inventoryerp.itemcheck.Bench
import com.inventoryerp.itemcheck.core.ItemList
import com.inventoryerp.itemcheck.core.Kind
import com.inventoryerp.itemcheck.core.Mark
import com.inventoryerp.itemcheck.core.Model
import com.inventoryerp.itemcheck.core.Score
import com.inventoryerp.itemcheck.core.Trial
import com.inventoryerp.itemcheck.data.Device
import com.inventoryerp.itemcheck.data.Report
import com.inventoryerp.itemcheck.data.Shot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun Result(bench: Bench, home: () -> Unit) {
    val checks by bench.shop.checks.collectAsState()
    val items by bench.shop.items.collectAsState()
    val shots by bench.shop.shots.collectAsState()
    val left by bench.left.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var doubts by remember { mutableStateOf<List<Shot>?>(null) }
    var busy by remember { mutableStateOf(false) }
    val report = remember { Report(bench.shop, device(context)) }
    val size by produceState(0L, shots.size, checks.size) { value = withContext(Dispatchers.IO) { report.photoBytes() } }
    fun name(id: String) = items.firstOrNull { it.id == id }?.name ?: id
    fun share(file: String, photos: Boolean?) = scope.launch {
        busy = true
        val out = withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "share").apply { deleteRecursively(); mkdirs() }
            File(dir, file).also { f -> if (photos == null) f.writeText(ItemList.newBarcodes(items)) else report.write(f.outputStream(), photos) }
        }
        send(context, out)
        busy = false
    }
    Sheet("Result", home) {
        val rules = Trial.rules(checks, Bench.MAIN)
        when (Trial.result(rules)) {
            Mark.OPEN -> Note(Tone.INFO, "Not enough scans yet", text = "The trial needs ${Kind.NORMAL.goal} normal scans and ${Kind.SWAP.goal} with swapped labels.")
            Mark.MET -> Note(Tone.GOOD, "Passed")
            Mark.MISSED -> Note(Tone.STOP, "Not passed", text = "Please share the result all the same: it shows what has to change.")
        }
        for (r in rules) Note(when (r.mark) { Mark.OPEN -> Tone.INFO; Mark.MET -> Tone.GOOD; Mark.MISSED -> Tone.STOP }, r.now, text = r.text)
        val sizes = Score(checks, Kind.SIZE, Bench.MAIN)
        if (sizes.done > 0) Text("Other size: ${sizes.sizeFound} of ${sizes.done} found by the size on the label.")
        for (m in Model.entries - Bench.MAIN) {
            val normal = Score(checks, Kind.NORMAL, m)
            val swap = Score(checks, Kind.SWAP, m)
            Text("For comparison, ${m.label}: ${swap.different} of ${swap.done} swapped labels found; in ${normal.done} normal scans ${normal.different} false alarms and ${normal.hesitated} unclear.")
        }

        if (shots.isNotEmpty() && left == 0) {
            SmallButton("Check my photos", Modifier.fillMaxWidth()) { scope.launch { busy = true; doubts = bench.doubts(); busy = false } }
            doubts?.let { d ->
                if (d.isEmpty()) Note(Tone.GOOD, "Every photo looks like its own item")
                else Note(Tone.LOOK, "${d.size} photos look more like another item", text = "They may show the wrong thing. Look at these items and take their photos again if needed:\n" + d.map { name(it.item) }.distinct().joinToString("\n"))
            }
        }
        BigButton(if (busy) "One moment" else "Share the result", enabled = !busy) { share("item-check-result.zip", photos = false) }
        SmallButton("Share it with all photos (about ${size / 1_000_000 + 1} MB)", Modifier.fillMaxWidth()) { if (!busy) share("item-check-with-photos.zip", photos = true) }
        val new = ItemList.newlyCoded(items).size
        if (new > 0) SmallButton("Share the $new new barcodes for the ERP", Modifier.fillMaxWidth()) { if (!busy) share("new-barcodes.csv", photos = null) }
    }
}

private fun device(context: Context) = Device(
    Build.MANUFACTURER, Build.MODEL, Build.VERSION.RELEASE, Build.SUPPORTED_ABIS.toList(), Runtime.getRuntime().availableProcessors(),
    ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }.totalMem / 1_000_000,
    context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "",
)

/** Lets the person choose where the file goes; the app itself cannot send anything. */
private fun send(context: Context, file: File) {
    val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
    val send = Intent(Intent.ACTION_SEND).setType(if (file.extension == "csv") "text/csv" else "application/zip").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, file.name))
}
