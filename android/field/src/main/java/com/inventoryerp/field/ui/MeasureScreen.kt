package com.inventoryerp.field.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.inventoryerp.field.R
import com.inventoryerp.field.data.Group
import com.inventoryerp.field.data.Job
import com.inventoryerp.field.data.JobRow
import com.inventoryerp.field.data.Measure
import com.inventoryerp.field.data.Row as Size
import com.inventoryerp.field.data.newId

private const val LENGTH = 0
private const val WIDTH = 1
private const val PIECES = 2

private fun Job.withGroup(id: String, to: (Group) -> Group) = copy(groups = groups.map { if (it.id == id) to(it) else it })

/** Length, width, pieces, next; the width stays from the row above. Every row is saved the moment it is complete. */
@Composable
fun MeasureScreen(actions: Actions, row: JobRow, group: Group, back: () -> Unit, skirting: () -> Unit) {
    val job = row.job
    var values by rememberSaveable { mutableStateOf(listOf("", group.rows.lastOrNull()?.sideB.orEmpty(), "")) }
    var at by rememberSaveable { mutableStateOf(LENGTH) }
    // The next digit replaces what stands there: a width carried over, or a row opened again
    var replace by rememberSaveable { mutableStateOf(true) }
    var label by rememberSaveable { mutableStateOf("") }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf(false) }
    val a = Measure.side(values[LENGTH])
    val b = Measure.side(values[WIDTH])
    val pieces = Measure.pieces(values[PIECES])
    val usable = a != null && b != null && (values[PIECES].isEmpty() || pieces != null)
    val open = Measure.open(job.unit, group.rows)
    val list = rememberLazyListState()
    LaunchedEffect(group.rows.size) { if (editing == null && group.rows.isNotEmpty()) list.scrollToItem(group.rows.size - 1) }

    fun change(to: (Group) -> Group) = actions.act { jobs.edit(row.id) { it.withGroup(group.id, to) } }
    fun fresh(width: String) {
        values = listOf("", width, "")
        at = LENGTH
        replace = true
        label = ""
        editing = null
    }
    fun save() {
        if (a == null || b == null) return
        val id = editing
        val said = label.trim() // taken now: the change runs a moment later, when the chips are empty again
        change { g ->
            if (id == null) {
                g.copy(rows = g.rows + Size(newId(), a, b, pieces ?: 1, if (pieces == null) Size.INFERRED else Size.STATED, label = said.ifEmpty { null }))
            } else g.copy(rows = g.rows.map { if (it.id == id) it.resized(a, b, pieces, said) else it })
        }
        fresh(b)
    }
    fun press(key: String) {
        val now = if (replace) "" else values[at]
        val next = when (key) {
            "⌫" -> if (replace) "" else now.dropLast(1)
            "." -> if (at == PIECES || "." in now) now else now.ifEmpty { "0" } + "."
            else -> now + key
        }
        val fits = if (at == PIECES) next.length <= 5 else Regex("\\d{0,5}(\\.\\d{0,4})?").matches(next)
        if (fits) {
            values = values.toMutableList().also { it[at] = next }
            replace = false
        }
    }

    Column(Modifier.fillMaxSize()) {
        TopBar(group.name, back) {
            if (!Measure.isSkirting(group) && group.rows.any(Measure::takesSkirting)) OutlinedButton(skirting) { Text(stringResource(R.string.add_skirting)) }
            if (group.rows.isEmpty()) TextButton({ actions.act(back) { jobs.edit(row.id) { it.copy(groups = it.groups - group) } } }) { Text(stringResource(R.string.delete)) }
        }
        LazyColumn(Modifier.weight(1f).padding(horizontal = 16.dp), list, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            itemsIndexed(group.rows, { _, r -> r.id }) { i, r ->
                Surface(
                    {
                        editing = r.id
                        values = listOf(r.sideA, r.sideB, if (r.guessed) "" else r.pieces.toString())
                        label = r.label.orEmpty()
                        at = LENGTH
                        replace = true
                    }, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
                    border = if (editing == r.id) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                ) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Text("${i + 1}.  ${sizeText(r)}", style = MaterialTheme.typography.titleMedium)
                        if (r.guessed) Text(stringResource(R.string.count_missing), color = MaterialTheme.colorScheme.tertiary)
                        if (r.run == null) Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.which_length), Modifier.weight(1f), color = MaterialTheme.colorScheme.tertiary)
                            TextButton({ change { g -> g.copy(rows = g.rows.map { if (it.id == r.id) it.copy(runSide = "a") else it }) } }) { Text(r.sideA) }
                            TextButton({ change { g -> g.copy(rows = g.rows.map { if (it.id == r.id) it.copy(runSide = "b") else it }) } }) { Text(r.sideB) }
                        }
                        if (open[i].isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(open[i].map { checkText(it) }.joinToString(" "), Modifier.weight(1f), color = MaterialTheme.colorScheme.tertiary)
                            TextButton({ change { g -> g.copy(rows = g.rows.map { if (it.id == r.id) it.copy(accepted = open[i]) else it }) } }) {
                                Text(stringResource(R.string.is_right))
                            }
                        }
                    }
                }
            }
        }
        val t = Measure.totals(job.unit, listOf(group))
        Text(
            totalsText(t), Modifier.fillMaxWidth().padding(8.dp), textAlign = TextAlign.Center,
            style = MaterialTheme.typography.titleMedium,
        )
        Surface(Modifier.fillMaxWidth(), shadowElevation = 8.dp) {
            Column(Modifier.padding(8.dp), Arrangement.spacedBy(6.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val names = listOf(R.string.length, R.string.width, R.string.pieces)
                    names.forEachIndexed { i, name ->
                        Surface(
                            { at = i; replace = true }, Modifier.weight(1f).testTag("box$i"), shape = MaterialTheme.shapes.medium,
                            border = BorderStroke(if (at == i) 2.dp else 1.dp, if (at == i) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Column(Modifier.padding(8.dp)) {
                                Text(stringResource(name) + if (i < PIECES) " (${job.unit})" else "", style = MaterialTheme.typography.labelMedium)
                                Text(values[i].ifEmpty { "–" }, style = MaterialTheme.typography.headlineSmall)
                            }
                        }
                    }
                }
                // What a row already says stays there to be seen, whatever its group
                val labels = Measure.labels(group.name).let { if (label.isBlank() || label in it) it else it + label }
                if (labels.isNotEmpty() || editing != null) Row(
                    Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp), Alignment.CenterVertically,
                ) {
                    if (labels.isNotEmpty()) Text(stringResource(R.string.label_optional), style = MaterialTheme.typography.labelLarge)
                    labels.forEach { l -> FilterChip(label == l, { label = if (label == l) "" else l }, { Text(l) }) }
                    if (editing != null) {
                        TextButton({ deleting = true }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
                        TextButton({ fresh(group.rows.lastOrNull()?.sideB.orEmpty()) }) { Text(stringResource(R.string.cancel)) }
                    }
                }
                // A number pad reads left to right in every language
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    listOf("123", "456", "789", ".0⌫").forEach { keys ->
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            keys.forEach { k ->
                                val erase = stringResource(R.string.erase)
                                Surface({ press(k.toString()) }, Modifier.weight(1f).height(48.dp).testTag("key$k"), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer) {
                                    Text(if (k == '⌫') erase else k.toString(), Modifier.padding(top = 10.dp), textAlign = TextAlign.Center, style = MaterialTheme.typography.titleLarge, maxLines = 1)
                                }
                            }
                        }
                    }
                }
                val last = at == PIECES
                BigButton(
                    stringResource(if (last) R.string.save_row else R.string.next),
                    when (at) {
                        LENGTH -> a != null
                        WIDTH -> b != null
                        else -> usable
                    },
                    Modifier.testTag("next"),
                ) { if (last) save() else { at++; replace = true } }
            }
        }
    }
    if (deleting) Ask(stringResource(R.string.delete), stringResource(R.string.delete_row_ask), stringResource(R.string.delete), true, {
        val id = editing
        change { g -> g.copy(rows = g.rows.filter { it.id != id }) }
        fresh(group.rows.lastOrNull { it.id != id }?.sideB.orEmpty())
    }) { deleting = false }
}

/** Skirting along the steps: chosen, looked at, changed, and only then added. */
@Composable
fun SkirtingScreen(actions: Actions, row: JobRow, group: Group, back: () -> Unit, added: (String) -> Unit) {
    var width by rememberSaveable { mutableStateOf(if (row.job.unit == "cm") "15" else if (row.job.unit == "mm") "150" else "0.15") }
    var chosen by rememberSaveable { mutableStateOf(group.rows.filter { Measure.takesSkirting(it) && it.run != null }.map { it.id }) }
    var lengths by rememberSaveable { mutableStateOf(mapOf<String, String>()) }
    val w = Measure.side(width)
    val name = Measure.skirtingName(group)
    val preview = if (w == null) emptyList() else Measure.skirting(group, chosen.toSet(), w, ::newId)
    val ready = preview.map { r -> Measure.side(lengths[r.sourceRowId] ?: r.sideA)?.let { r.copy(sideA = it) } }
    Column(Modifier.fillMaxSize()) {
        TopBar(stringResource(R.string.skirting), back)
        LazyColumn(Modifier.weight(1f).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item { Field(stringResource(R.string.skirting_width, row.job.unit), width) { width = it.take(10) } }
            itemsIndexed(group.rows, { _, r -> r.id }) { _, r ->
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                    Checkbox(r.id in chosen, { on -> chosen = if (on) chosen + r.id else chosen - r.id }, enabled = r.run != null)
                    Column(Modifier.weight(1f)) {
                        Text(sizeText(r))
                        if (r.run == null) Text(stringResource(R.string.choose_length_first), color = MaterialTheme.colorScheme.tertiary)
                    }
                    if (r.id in chosen && r.run != null) Column(Modifier.weight(1f)) {
                        Field(stringResource(R.string.length), lengths[r.id] ?: if (r.run == "b") r.sideB else r.sideA) { lengths = lengths + (r.id to it.take(10)) }
                    }
                }
            }
        }
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(6.dp)) {
            val rows = ready.filterNotNull()
            val t = Measure.totals(row.job.unit, listOf(Group("", "", rows)))
            Text("$name: " + totalsText(t) + " · " + stringResource(R.string.running_metres, two(t.run)))
            BigButton(stringResource(R.string.add_skirting), rows.isNotEmpty() && ready.none { it == null }) {
                val id = row.job.groups.find { it.name == name }?.id ?: newId()
                actions.act({ added(id) }) {
                    jobs.edit(row.id) { j ->
                        if (j.groups.any { it.id == id }) j.withGroup(id) { it.copy(rows = it.rows + rows) } else j.copy(groups = j.groups + Group(id, name, rows))
                    }
                }
            }
        }
    }
}
