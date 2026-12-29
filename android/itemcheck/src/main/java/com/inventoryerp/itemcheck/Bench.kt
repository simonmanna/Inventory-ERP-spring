package com.inventoryerp.itemcheck

import android.graphics.Bitmap
import android.os.SystemClock
import com.inventoryerp.itemcheck.core.Answer
import com.inventoryerp.itemcheck.core.Check
import com.inventoryerp.itemcheck.core.Code
import com.inventoryerp.itemcheck.core.Glance
import com.inventoryerp.itemcheck.core.Item
import com.inventoryerp.itemcheck.core.Kind
import com.inventoryerp.itemcheck.core.Memo
import com.inventoryerp.itemcheck.core.Memory
import com.inventoryerp.itemcheck.core.Model
import com.inventoryerp.itemcheck.core.SizeSeen
import com.inventoryerp.itemcheck.core.Sizes
import com.inventoryerp.itemcheck.core.Verdict
import com.inventoryerp.itemcheck.data.Shop
import com.inventoryerp.itemcheck.data.Shot
import com.inventoryerp.itemcheck.data.Side
import com.inventoryerp.itemcheck.eyes.Photos
import com.inventoryerp.itemcheck.eyes.Reading
import com.inventoryerp.itemcheck.eyes.Sight
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** A barcode that was newly shown to the camera. */
class Beep(
    val code: String,
    /** On the phone's running clock, in milliseconds. */
    val at: Long,
    /** Every barcode in the photo, or null when they still have to be looked for. */
    val codes: List<Code>?,
    /** What the camera saw at that moment. Null when it did not give a photo. */
    val photo: suspend () -> Bitmap?,
)

/** Where the scan in hand stands. */
sealed interface Step {
    data object Waiting : Step
    data object Looking : Step

    /** This barcode belongs to no item yet, or to one without photos. Nothing is counted. */
    data class NotTaught(val code: String, val item: Item?) : Step

    /** The camera gave no photo. At a till the sale would go on as it does today; here nothing is counted. */
    data object NoPhoto : Step

    /**
     * The app cannot tell and wants to see the front. A till would only ask after a cheap barcode; the trial learns more by always asking.
     * [seen] is what each model made of the first photo: both photos decide together.
     */
    class ShowFront(val check: Check, val seen: Map<Model, Memo>) : Step

    /** [settled] once the second model has looked too and the scan is written down. */
    data class Done(val check: Check, val settled: Boolean) : Step
}

/** The app's work apart from its screens: learning from photos, and judging a scan. */
class Bench(
    val shop: Shop, private val sight: Sight, private val scope: CoroutineScope,
    /** Milliseconds to wait for a photo before the camera counts as stuck. */
    private val patience: Long = 5_000, private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    private val _step = MutableStateFlow<Step>(Step.Waiting)
    val step: StateFlow<Step> = _step

    /** Photos that are still being read. */
    private val _left = MutableStateFlow(0)
    val left: StateFlow<Int> = _left
    private val knock = Channel<Unit>(Channel.CONFLATED)

    /** Two jobs at a time would make each other slow, and the trial measures how long a look takes. */
    private val oneAtATime = Mutex()
    private var memories: Map<Model, Memory>? = null

    /** Opens what is on the phone and goes on reading the photos that were not read yet. */
    suspend fun open() {
        shop.load()
        scope.launch(Dispatchers.Default) {
            while (true) {
                _left.value = shop.unread().size
                val next = shop.unread().firstOrNull()
                if (next == null) knock.receive() else read(next)
            }
        }
    }

    private suspend fun read(shot: Shot) = oneAtATime.withLock {
        val jpeg = withContext(Dispatchers.IO) { shop.photo(shot.id).readBytes() }
        val photo = Photos.upright(jpeg, 0) ?: return@withLock shop.forget(shot)
        val reading = sight.read(photo)
        val picture = Photos.picture(photo)
        val looks = Model.entries.associateWith { sight.looks(it, picture, teaching = true) }
        shop.learnt(shot.copy(prints = reading.prints, codes = reading.codes), looks)
        memories = null
    }

    /** One photo of an item to learn from. */
    suspend fun teach(item: String, side: Side, photo: Bitmap) {
        shop.teach(item, side, withContext(Dispatchers.Default) { Photos.jpeg(photo) }, System.currentTimeMillis())
        knock.trySend(Unit)
    }

    /** The photo of this side was not good. */
    suspend fun untake(item: String, side: Side) {
        shop.shots.value.filter { it.item == item && it.side == side }.forEach { shop.forget(it) }
        memories = null
        knock.trySend(Unit)
    }

    suspend fun forget(item: String) {
        shop.forget(item)
        memories = null
        knock.trySend(Unit)
    }

    /** Waits for the last photos and puts together what each model has learnt. */
    suspend fun ready(): Map<Model, Memory> = memories ?: withContext(Dispatchers.Default) {
        shop.shots.first { it.all(Shot::read) }
        val memos = shop.memos()
        Model.entries.associateWith { m -> sight.wake(m); Memory(shop.items.value, memos.getValue(m)) }
    }.also { memories = it }

    /** The list changed: names and sizes may have, too. */
    fun relearn() { memories = null }

    /**
     * What the person does with a scan is worked off one after the other in the app's own time: a page that is left in the middle of a look
     * neither loses the scan nor stops the app.
     */
    private var last: Job? = null
    private fun queue(work: suspend () -> Unit): Job {
        val before = last
        return scope.launch { before?.join(); work() }.also { last = it }
    }

    /** A page for scanning was opened: whatever was on the last one is over. */
    fun begin(): Job = queue { ready(); _step.value = Step.Waiting }

    /** Dropped while the scan before is still being worked on. */
    fun scanned(kind: Kind, beep: Beep): Job? {
        if (last?.isActive == true || _step.value is Step.ShowFront) return null
        _step.value = Step.Looking
        return queue {
            val item = shop.byCode(beep.code)
            val known = ready()
            if (item == null || known.getValue(MAIN).photosOf(item.id) < Shop.ENOUGH) _step.value = Step.NotTaught(beep.code, item)
            else look(Check(UUID.randomUUID().toString(), System.currentTimeMillis(), kind, beep.code, item.id, emptyList()), emptyMap(), item, known, beep.at, beep.codes, beep.photo)
        }
    }

    /** The front of the item, after the app asked for it. */
    fun front(take: suspend () -> Bitmap?): Job = queue {
        val asked = _step.value as? Step.ShowFront
        val item = shop.items.value.firstOrNull { it.id == asked?.check?.claimed }
        if (asked != null && item != null) {
            _step.value = Step.Looking
            look(asked.check, asked.seen, item, ready(), now(), null, take)
        }
    }

    private suspend fun look(
        check: Check, before: Map<Model, Memo>, item: Item, known: Map<Model, Memory>, from: Long, codes: List<Code>?, take: suspend () -> Bitmap?,
    ) = oneAtATime.withLock {
        val photo = withTimeoutOrNull(patience) { take() }
        if (photo == null) {
            // Asked for the front, the person may try again; the first photo is already written down
            _step.value = if (check.glances.isEmpty()) Step.NoPhoto else Step.ShowFront(check, before)
            return@withLock
        }
        coroutineScope {
            val picture = Photos.picture(photo)
            val photoMs = now() - from
            val reading = async { timed { sight.read(photo, codes) } }
            val seen = HashMap<Model, Memo>()
            fun scan(model: Model) = listOfNotNull(before[model], seen[model])
            val looks = async(Dispatchers.Default) {
                timed {
                    seen[MAIN] = Memo(item.id, emptySet(), sight.looks(MAIN, picture, teaching = false))
                    known.getValue(MAIN).atOnce(item.id, scan(MAIN))
                }
            }
            val (clear, lookMs) = looks.await()
            val glance = Glance("", emptyMap(), photoMs, 0, mapOf(MAIN to lookMs), width = photo.width, height = photo.height)
            // A clear look lets the item through; the words are read all the same and can still take that back
            if (clear != null) _step.value = Step.Done(check.copy(glances = check.glances + glance.copy(answers = mapOf(MAIN to clear))), settled = false)
            val (read, readMs) = reading.await()
            val words = Shot.outside(read.prints, read.codes)
            fun answer(model: Model, looks: List<FloatArray>): Answer {
                seen[model] = Memo(item.id, words, looks)
                return known.getValue(model).judge(item.id, scan(model))
            }
            val first = answer(MAIN, seen.getValue(MAIN).looks)
            val asks = check.glances.isEmpty() && first.verdict == Verdict.UNCLEAR
            val whole = glance.copy(answers = mapOf(MAIN to first), readMs = readMs, size = sizeSeen(item, read), prints = read.prints, codes = read.codes)
            fun step(glance: Glance, settled: Boolean) = check.copy(glances = check.glances + glance).let { if (asks) Step.ShowFront(it, seen) else Step.Done(it, settled) }
            _step.value = step(whole, settled = false)
            // The answer is on the screen; the other model may now take its time
            val answers = HashMap(whole.answers)
            val times = HashMap(whole.lookMs)
            for (m in Model.entries - MAIN) {
                val (rows, ms) = withContext(Dispatchers.Default) { timed { sight.looks(m, picture, teaching = false) } }
                answers[m] = answer(m, rows)
                times[m] = ms
            }
            val name = shop.savePhoto(withContext(Dispatchers.Default) { Photos.jpeg(photo) })
            val all = whole.copy(photo = name, answers = answers, lookMs = times)
            shop.save(check.copy(glances = check.glances + all))
            _step.value = step(all, settled = true)
        }
    }

    /** The size on the label against the size of the barcode's item, when the shop has more than one size of it. */
    private fun sizeSeen(item: Item, read: Reading): SizeSeen {
        val mine = Sizes.of(item.name)
        val others = shop.items.value.filter { it.id != item.id && it.family == item.family }.flatMap { Sizes.of(it.name) }.toSet() - mine
        val printed = read.prints.flatMap { Sizes.of(it.text) }.toSet()
        return when {
            printed.any { it in mine } -> SizeSeen.SAME
            printed.any { it in others } -> SizeSeen.OTHER
            else -> SizeSeen.UNREAD
        }
    }

    /** After a scan of a swapped label: what the item really was. */
    fun truth(item: String): Job = queue { (_step.value as? Step.Done)?.let { s -> s.check.copy(truth = item).let { shop.save(it); _step.value = Step.Done(it, settled = true) } } }

    /** The person scanned by mistake, or chose the wrong kind of scan. */
    fun takeBack(): Job = queue {
        val check = when (val s = _step.value) { is Step.Done -> s.check; is Step.ShowFront -> s.check; else -> null }
        if (check != null) shop.save(check.copy(removed = true))
        _step.value = Step.Waiting
    }

    /** Photos that look more like another item: one of the wrong thing would teach the app something wrong. */
    suspend fun doubts(): List<Shot> {
        val known = ready().getValue(MAIN)
        return withContext(Dispatchers.Default) {
            val read = shop.shots.value.filter(Shot::read)
            val memos = shop.memos().getValue(MAIN)
            if (memos.size != read.size) emptyList() else read.filterIndexed { i, _ -> known.odd(memos[i]) }
        }
    }

    private inline fun <T> timed(work: () -> T): Pair<T, Long> {
        val start = now()
        return work() to now() - start
    }

    companion object {
        /** The model whose answer the person waits for: as good on public photos and much quicker. The other one is asked afterwards. */
        val MAIN = Model.MOBILE
    }
}
