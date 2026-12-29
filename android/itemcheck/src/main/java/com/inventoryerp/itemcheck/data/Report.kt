package com.inventoryerp.itemcheck.data

import com.inventoryerp.itemcheck.core.Check
import com.inventoryerp.itemcheck.core.Item
import com.inventoryerp.itemcheck.core.ItemList
import com.inventoryerp.itemcheck.core.Kind
import com.inventoryerp.itemcheck.core.Mark
import com.inventoryerp.itemcheck.core.Model
import com.inventoryerp.itemcheck.core.Score
import com.inventoryerp.itemcheck.core.Trial
import java.io.File
import java.io.OutputStream
import java.time.Instant
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** What the phone is, for judging the times. */
class Device(val maker: String, val model: String, val android: String, val chips: List<String>, val cores: Int, val memoryMb: Long, val app: String)

/** The trial as a file to share: a page to read, tables for a spreadsheet, and all details for working out other rules later. */
class Report(private val shop: Shop, private val device: Device) {
    private val items get() = shop.items.value
    private val checks get() = shop.checks.value

    fun page(): String = buildString {
        appendLine("AXEN Item Check ${device.app}, ${Instant.now()}")
        appendLine("Phone: ${device.maker} ${device.model}, Android ${device.android}, ${device.cores} cores, ${device.memoryMb} MB, ${device.chips.joinToString(" ")}")
        appendLine("Items: ${items.size}, photos: ${shop.shots.value.size}, scans: ${checks.count { !it.removed }}, taken back: ${checks.count { it.removed }}")
        val b = shop.notes.value
        appendLine("Phone as the till's scanner over Bluetooth: ${when (b.bluetooth) { null -> "not tried"; true -> "works"; false -> "does not work" }}${b.bluetoothNote.ifEmpty { null }?.let { " ($it)" } ?: ""}")
        for (m in Model.entries) {
            val rules = Trial.rules(checks, m)
            appendLine()
            appendLine("${m.label}: ${when (Trial.result(rules)) { Mark.OPEN -> "not enough scans yet"; Mark.MET -> "passed"; Mark.MISSED -> "not passed" }}")
            for (r in rules) appendLine("  [${when (r.mark) { Mark.OPEN -> "open"; Mark.MET -> "yes"; Mark.MISSED -> "NO" }}] ${r.text}: ${r.now}")
            val normal = Score(checks, Kind.NORMAL, m)
            appendLine("  Normal scans: ${normal.hesitated} unclear at the first look, ${normal.unclear} of them also at the end")
            val swap = Score(checks, Kind.SWAP, m)
            appendLine("  Swapped labels: ${swap.fits} passed as fitting, ${swap.unclear} unclear; right item named ${swap.named} of ${swap.known} times")
            val size = Score(checks, Kind.SIZE, m)
            appendLine("  Other size: ${size.done} scans, ${size.sizeFound} found by the size on the label, ${size.different} stopped for another reason")
            val waits = Trial.waits(checks, m)
            if (waits.isNotEmpty()) appendLine("  From beep to answer: middle ${Trial.seconds(Trial.percent(waits, 50))}, 95 of 100 within ${Trial.seconds(Trial.percent(waits, 95))}; ${checks.count { !it.removed && it.kind != Kind.SIZE && it.glances.first().answers[m]?.atOnce == true }} of ${waits.size} by the look alone")
        }
    }

    private fun name(id: String) = items.firstOrNull { it.id == id }?.name ?: id

    fun scans(): String = table(
        listOf("time", "kind", "taken_back", "barcode", "barcode_item", "really", "photo", "model", "verdict", "look", "words", "nearest_1", "look_1", "words_1", "nearest_2", "look_2", "words_2", "nearest_3", "look_3", "words_3", "size", "photo_ms", "read_ms", "look_ms", "at_once", "answer_ms"),
        checks.flatMap { c -> c.glances.flatMapIndexed { n, g -> g.answers.map { (m, a) ->
            listOf(Instant.ofEpochMilli(c.at).toString(), c.kind.name, if (c.removed) "yes" else "", c.code, name(c.claimed), c.truth?.let(::name) ?: "", "${n + 1}", m.name, a.verdict.name, number(a.own.look), number(a.own.words)) +
                (0..2).flatMap { i -> a.best.getOrNull(i)?.let { listOf(name(it.item), number(it.look), number(it.words)) } ?: listOf("", "", "") } +
                listOf(g.size.name, "${g.photoMs}", "${g.readMs}", "${g.lookMs[m] ?: ""}", if (a.atOnce) "yes" else "", "${g.waited(m)}")
        } } },
    )

    fun list(): String = table(
        listOf("code", "name", "price", "barcode", "barcode_scanned_here", "photos"),
        items.map { i: Item -> listOf(i.id, i.name, i.price ?: "", i.codes.joinToString(" "), i.found.joinToString(" "), "${shop.shots.value.count { it.item == i.id }}") },
    )

    fun photoBytes(): Long = files().sumOf(File::length)
    private fun files() = (shop.shots.value.map { shop.photo(it.id) } + checks.flatMap(Check::glances).map { shop.photo(it.photo) }).filter(File::exists)

    fun write(to: OutputStream, photos: Boolean) = ZipOutputStream(to.buffered()).use { zip ->
        fun put(name: String, text: String) { zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry() }
        put("result.txt", page())
        put("scans.csv", scans())
        put("items.csv", list())
        put("new-barcodes.csv", ItemList.newBarcodes(items))
        for (f in shop.logs()) put(f.name, f.readText())
        if (photos) {
            zip.setLevel(Deflater.NO_COMPRESSION) // photos do not get any smaller
            for (f in files()) { zip.putNextEntry(ZipEntry("photos/${f.name}")); f.inputStream().use { it.copyTo(zip) }; zip.closeEntry() }
        }
    }

    private fun number(x: Float) = String.format(Locale.ROOT, "%.3f", x)
    private fun table(head: List<String>, rows: List<List<String>>) = (listOf(head) + rows).joinToString("\n", postfix = "\n") { it.joinToString(",", transform = ItemList::quoted) }
}
