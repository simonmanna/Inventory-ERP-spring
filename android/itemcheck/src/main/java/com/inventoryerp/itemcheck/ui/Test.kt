package com.inventoryerp.itemcheck.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.inventoryerp.itemcheck.Bench
import com.inventoryerp.itemcheck.Step
import com.inventoryerp.itemcheck.core.Check
import com.inventoryerp.itemcheck.core.Kind
import com.inventoryerp.itemcheck.core.Score
import com.inventoryerp.itemcheck.core.SizeSeen
import com.inventoryerp.itemcheck.core.Trial
import com.inventoryerp.itemcheck.core.Verdict

private val Kind.title
    get() = when (this) { Kind.NORMAL -> "Normal scans"; Kind.SWAP -> "Swapped labels"; Kind.SIZE -> "Other size" }
private val Kind.how
    get() = when (this) {
        Kind.NORMAL -> "Scan items as they are, the way a cashier does."
        Kind.SWAP -> "Tape the barcode of a cheap item over the barcode of a dearer one, then scan it."
        Kind.SIZE -> "Tape the barcode of the small bottle on the big bottle of the same drink, then scan it."
    }

@Composable
fun Test(bench: Bench, lens: Lens, home: () -> Unit) {
    var kind by rememberSaveable { mutableStateOf<Kind?>(null) }
    val checks by bench.shop.checks.collectAsState()
    val chosen = kind
    if (chosen != null) {
        BackHandler { kind = null }
        Scan(bench, lens, chosen) { kind = null }
    } else Sheet("Test", home) {
        for (k in Kind.entries) Card("${k.title}: ${Score(checks, k, Bench.MAIN).done} of ${k.goal}", k.how) { kind = k }
        Text("Choose first what you are going to do, then scan. A scan made by mistake can be taken back right after it.")
    }
}

@Composable
private fun Scan(bench: Bench, lens: Lens, kind: Kind, back: () -> Unit) {
    val step by bench.step.collectAsState()
    val left by bench.left.collectAsState()
    val items by bench.shop.items.collectAsState()
    val checks by bench.shop.checks.collectAsState()
    var ready by remember { mutableStateOf(false) }
    /** The scan whose real item the person has named, or did not want to name. */
    var named by remember { mutableStateOf<String?>(null) }
    var choosing by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { bench.begin().join(); ready = true }
    fun name(id: String) = items.firstOrNull { it.id == id }?.name ?: id
    val now = step
    val asks = now is Step.Done && kind == Kind.SWAP && now.check.id != named
    val open = ready && when (now) { Step.Waiting, is Step.NotTaught, Step.NoPhoto -> true; is Step.Done -> now.settled && !asks; else -> false }

    if (choosing && now is Step.Done) {
        BackHandler { choosing = false }
        Column(Modifier.fillMaxSize()) {
            TopBar("What is it really?", { choosing = false })
            Pick(items, Modifier.weight(1f), about = { it.price ?: "" }, onPick = { i ->
                bench.truth(i.id); named = now.check.id; choosing = false
            })
        }
        return
    }
    Column(Modifier.fillMaxSize()) {
        TopBar("${kind.title}: ${Score(checks, kind, Bench.MAIN).done} of ${kind.goal}", back)
        lens.View(Modifier.weight(1f).fillMaxWidth(), open) { bench.scanned(kind, it) }
        Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            when {
                !ready -> Note(Tone.INFO, "One moment", text = if (left > 0) "$left photos are still being read." else "The app is getting ready.")
                now == Step.Looking -> Note(Tone.INFO, "Looking")
                now is Step.NotTaught -> Note(
                    Tone.LOOK, now.item?.let { "${it.name} has too few photos" } ?: "Barcode ${now.code} belongs to no item yet",
                    text = "Take its photos first. This scan does not count.",
                )
                now == Step.NoPhoto -> Note(Tone.LOOK, "The camera gave no photo", text = "Please scan again. This scan does not count.")
                now is Step.ShowFront -> {
                    Note(Tone.LOOK, "Show the front of the item", text = "Barcode: ${name(now.check.claimed)}. The app cannot tell yet.")
                    BigButton("Take photo") { bench.front(lens::take) }
                    SmallButton("Take this scan back") { bench.takeBack() }
                }
                now is Step.Done -> {
                    Answer(now.check, kind, ::name)
                    if (now.settled) {
                        if (asks) {
                            Text("What is it really?")
                            for (b in now.check.answer(Bench.MAIN)?.best.orEmpty().distinctBy { it.item }) {
                                SmallButton(name(b.item), Modifier.fillMaxWidth()) { bench.truth(b.item); named = now.check.id }
                            }
                            SmallButton("Another item", Modifier.fillMaxWidth()) { choosing = true }
                            SmallButton("Skip", Modifier.fillMaxWidth()) { named = now.check.id }
                        } else Text("Scan the next item.")
                        SmallButton("Take this scan back") { bench.takeBack() }
                    }
                }
                else -> Note(Tone.INFO, kind.how)
            }
        }
    }
}

@Composable
private fun Answer(check: Check, kind: Kind, name: (String) -> String) {
    val a = check.answer(Bench.MAIN) ?: return
    val time = Trial.seconds(check.glances.first().waited(Bench.MAIN))
    val item = name(check.claimed)
    when (a.verdict) {
        Verdict.FITS -> Note(
            Tone.GOOD, "Fits: $item",
            text = time + if (check.glances.last().size == SizeSeen.OTHER) ", but the label shows another size" else "",
        )
        Verdict.UNCLEAR -> Note(Tone.LOOK, "Unclear: $item", text = "Even the front did not help. A till would go on and write it down. $time")
        Verdict.DIFFERENT -> Note(Tone.STOP, "Does not fit", text = "Barcode: $item. This looks like ${a.best.firstOrNull()?.let { name(it.item) } ?: "another item"}. $time") {
            if (kind == Kind.NORMAL) Text("This counts as a false alarm.")
        }
    }
}
