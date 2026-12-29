package com.inventoryerp.itemcheck.data

import com.inventoryerp.itemcheck.core.Check
import com.inventoryerp.itemcheck.core.Code
import com.inventoryerp.itemcheck.core.Item
import com.inventoryerp.itemcheck.core.ItemList
import com.inventoryerp.itemcheck.core.Memo
import com.inventoryerp.itemcheck.core.Model
import com.inventoryerp.itemcheck.core.Print
import com.inventoryerp.itemcheck.core.Words
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID

/** The eight photos of an item, in the order they are taken. The first one is taken by itself at the beep. */
@Serializable
enum class Side(val ask: String) {
    BEEP("The barcode side, as close as when you scan"),
    BARCODE("The barcode side, a hand further away"),
    FRONT("The front, the whole item"),
    NAME("The front, close: the name fills the picture"),
    LEFT("The left side"),
    RIGHT("The right side"),
    HELD("The front again, held in your hand and a little tilted"),
    LIGHT("The barcode side again, turned towards other light"),
}

/** One photo the app is taught with. The picture and its rows of numbers lie beside this in files of the same name. */
@Serializable
data class Shot(
    val id: String,
    val item: String,
    val side: Side,
    val at: Long,
    val prints: List<Print> = emptyList(),
    val codes: List<Code> = emptyList(),
    /** The way it was read ([Shop.FORM]); 0 until then. Reading goes on in the background. */
    val form: Int = 0,
    val gone: Boolean = false,
) {
    val read: Boolean get() = form == Shop.FORM

    /** What the label says, without the sticker around the barcode. */
    fun words(): Set<String> = outside(prints, codes)

    companion object {
        fun outside(prints: List<Print>, codes: List<Code>): Set<String> =
            prints.filter { p -> codes.none { p.within(it.box.sticker()) } }.flatMap { Words.of(it.text) }.toSet()
    }
}

/** What the person chose or found out, apart from the scans. */
@Serializable
data class Notes(
    /** Whether a barcode sent over Bluetooth arrived at the computer; null = not tried. */
    val bluetooth: Boolean? = null,
    val bluetoothNote: String = "",
)

/**
 * Everything the trial knows, in plain files of the app's own folder, which no other app can read. Photos and scans are only ever added
 * to their files: a line with the same id replaces the earlier one, so a phone that runs out of power loses at most the last scan.
 */
class Shop(private val dir: File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Mutex()
    private val photoDir = File(dir, "photos")
    private val itemFile = File(dir, "items.json")
    private val noteFile = File(dir, "notes.json")
    private val shotFile = File(dir, "shots.jsonl")
    private val checkFile = File(dir, "checks.jsonl")

    private val _items = MutableStateFlow<List<Item>>(emptyList())
    private val _shots = MutableStateFlow<List<Shot>>(emptyList())
    private val _checks = MutableStateFlow<List<Check>>(emptyList())
    private val _notes = MutableStateFlow(Notes())
    val items: StateFlow<List<Item>> = _items
    val shots: StateFlow<List<Shot>> = _shots
    val checks: StateFlow<List<Check>> = _checks
    val notes: StateFlow<Notes> = _notes

    suspend fun load() = locked {
        photoDir.mkdirs()
        listOf(shotFile, checkFile).forEach(::finish)
        if (itemFile.exists()) _items.value = json.decodeFromString(ListSerializer(Item.serializer()), itemFile.readText())
        if (noteFile.exists()) _notes.value = json.decodeFromString(Notes.serializer(), noteFile.readText())
        _shots.value = lines(shotFile, Shot.serializer(), Shot::id).filter { !it.gone && photo(it.id).exists() }.map { if (numbers(it.id).exists()) it else it.copy(form = 0) }
        _checks.value = lines(checkFile, Check.serializer(), Check::id)
    }

    fun photo(id: String) = File(photoDir, "$id.jpg")
    private fun numbers(id: String) = File(photoDir, "$id.vec")

    fun byCode(code: String): Item? = items.value.firstOrNull { it.has(code) }

    suspend fun open(list: List<Item>) = locked { keep(ItemList.merge(_items.value, list)) }

    suspend fun add(name: String, price: String?): Item = locked {
        val item = Item(Item.BY_HAND + UUID.randomUUID().toString().take(8), name.trim(), price?.takeIf { ItemList.amount(it) != null })
        keep(_items.value + item)
        item
    }

    /** From now on this barcode means this item, and no other. */
    suspend fun link(code: String, id: String) = locked {
        keep(_items.value.map { i ->
            when {
                i.id == id -> if (i.has(code)) i else i.copy(found = i.found + code)
                i.has(code) -> i.copy(codes = i.codes.filterNot { i.copy(codes = listOf(it), found = emptyList()).has(code) }, found = i.found.filterNot { i.copy(codes = listOf(it), found = emptyList()).has(code) })
                else -> i
            }
        })
    }

    private fun keep(items: List<Item>) {
        replace(itemFile, json.encodeToString(ListSerializer(Item.serializer()), items))
        _items.value = items
    }

    suspend fun note(change: (Notes) -> Notes) = locked {
        val notes = change(_notes.value)
        replace(noteFile, json.encodeToString(Notes.serializer(), notes))
        _notes.value = notes
    }

    /** A photo of an item. A second photo of the same side takes the place of the first. */
    suspend fun teach(item: String, side: Side, jpeg: ByteArray, at: Long): Shot = locked {
        _shots.value.filter { it.item == item && it.side == side }.forEach(::drop)
        val shot = Shot(UUID.randomUUID().toString(), item, side, at)
        photo(shot.id).writeBytes(jpeg)
        write(shot)
        shot
    }

    /** What the app read on the photo and how it looks to each model. */
    suspend fun learnt(shot: Shot, looks: Map<Model, List<FloatArray>>) = locked {
        if (_shots.value.any { it.id == shot.id }) {
            val rows = Model.entries.map(looks::getValue)
            val out = ByteBuffer.allocate(4 * rows.sumOf { r -> 1 + r.sumOf { 1 + it.size } })
            for (r in rows) { out.putInt(r.size); for (row in r) { out.putInt(row.size); row.forEach(out::putFloat) } }
            numbers(shot.id).writeBytes(out.array())
            write(shot.copy(form = FORM))
        }
    }

    suspend fun forget(item: String) = locked { _shots.value.filter { it.item == item }.forEach(::drop) }
    suspend fun forget(shot: Shot) = locked { drop(shot) }

    private fun drop(shot: Shot) {
        write(shot.copy(gone = true, prints = emptyList(), codes = emptyList()))
        photo(shot.id).delete()
        numbers(shot.id).delete()
    }

    private fun write(shot: Shot) {
        shotFile.appendText(json.encodeToString(Shot.serializer(), shot) + "\n")
        _shots.value = _shots.value.filter { it.id != shot.id } + listOfNotNull(shot.takeIf { !it.gone })
    }

    /** Photos that still have to be read, also those an older version of the app read in another way. */
    fun unread(): List<Shot> = shots.value.filter { !it.read }

    /** For each model what it has to remember of the photos that have been read, in the order of [shots]. */
    suspend fun memos(): Map<Model, List<Memo>> = withContext(Dispatchers.IO) {
        val all = shots.value.filter(Shot::read).map { shot ->
            val file = ByteBuffer.wrap(numbers(shot.id).readBytes())
            val words = shot.words()
            Model.entries.map { Memo(shot.item, words, List(file.getInt()) { FloatArray(file.getInt()) { file.getFloat() } }) }
        }
        Model.entries.associateWith { m -> all.map { it[m.ordinal] } }
    }

    suspend fun save(check: Check) = locked {
        checkFile.appendText(json.encodeToString(Check.serializer(), check) + "\n")
        _checks.value = if (_checks.value.any { it.id == check.id }) _checks.value.map { if (it.id == check.id) check else it } else _checks.value + check
    }

    suspend fun savePhoto(jpeg: ByteArray): String = withContext(Dispatchers.IO) { UUID.randomUUID().toString().also { photo(it).writeBytes(jpeg) } }

    /** The files behind the photos and scans, for sharing. */
    fun logs(): List<File> = listOf(shotFile, checkFile).filter(File::exists)

    private suspend fun <T> locked(work: () -> T): T = withContext(Dispatchers.IO) { lock.withLock { work() } }

    private fun replace(file: File, text: String) {
        val fresh = File(dir, file.name + ".new")
        fresh.writeText(text)
        check(fresh.renameTo(file)) { "${file.name} could not be written" }
    }

    /** A line the phone did not finish writing must not swallow the next one. */
    private fun finish(file: File) {
        if (file.length() > 0 && file.inputStream().use { it.skip(file.length() - 1); it.read() } != '\n'.code) file.appendText("\n")
    }

    /** The last line of each id. An unfinished line is left out. */
    private fun <T> lines(file: File, form: KSerializer<T>, id: (T) -> String): List<T> {
        if (!file.exists()) return emptyList()
        val last = LinkedHashMap<String, T>()
        file.forEachLine { line -> runCatching { json.decodeFromString(form, line) }.getOrNull()?.let { last[id(it)] = it } }
        return last.values.toList()
    }

    companion object {
        /** Changes whenever photos are cut or described in another way; older rows of numbers are then worked out anew. */
        const val FORM = 1

        /** So many photos of its eight an item needs before its scans count. */
        const val ENOUGH = 5
    }
}
