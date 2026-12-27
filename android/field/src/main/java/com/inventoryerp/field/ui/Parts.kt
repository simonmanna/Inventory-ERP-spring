package com.inventoryerp.field.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.inventoryerp.field.R
import com.inventoryerp.field.data.Measure
import com.inventoryerp.field.data.Totals

@Composable
fun TopBar(title: String, back: (() -> Unit)? = null, actions: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (back != null) TextButton(back) { Text(stringResource(R.string.back)) }
        Text(
            title, Modifier.weight(1f).padding(horizontal = 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleLarge,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        actions()
    }
}

@Composable
fun BigButton(text: String, enabled: Boolean = true, modifier: Modifier = Modifier, danger: Boolean = false, onClick: () -> Unit) {
    Button(
        onClick, modifier.fillMaxWidth().heightIn(min = 56.dp), enabled = enabled, shape = MaterialTheme.shapes.medium,
        colors = if (danger) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError)
        else ButtonDefaults.buttonColors(disabledContainerColor = OffButton, disabledContentColor = OnOffButton),
    ) { Text(text, style = MaterialTheme.typography.titleMedium) }
}

/** `1 size · 5 pcs · 0.45 m²` */
@Composable
fun totalsText(t: Totals): String = stringResource(
    R.string.totals, pluralStringResource(R.plurals.sizes, t.rows, t.rows), pluralStringResource(R.plurals.pcs, t.pieces, t.pieces), two(t.area),
)

/** One of a list, behind a button that says what is chosen. An entry with a null id is one of the words above the list. */
@Composable
fun Picker(label: String, chosen: String, entries: List<Pair<String?, String>>, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton({ open = true }, Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
        Text("$label: $chosen", Modifier.weight(1f))
        Text("▾")
        DropdownMenu(open, { open = false }) {
            entries.forEachIndexed { i, e -> DropdownMenuItem({ Text(e.second) }, { open = false; onPick(i) }) }
        }
    }
}

enum class Tone { INFO, LOOK, STOP }

@Composable
fun Note(text: String, tone: Tone = Tone.LOOK, modifier: Modifier = Modifier, actions: (@Composable () -> Unit)? = null) {
    val c = MaterialTheme.colorScheme
    val (back, front) = when (tone) {
        Tone.INFO -> c.primaryContainer to c.onPrimaryContainer
        Tone.LOOK -> c.tertiaryContainer to c.onTertiaryContainer
        Tone.STOP -> c.errorContainer to c.onErrorContainer
    }
    Surface(modifier.fillMaxWidth(), color = back, contentColor = front, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(text, style = MaterialTheme.typography.bodyMedium)
            actions?.invoke()
        }
    }
}

@Composable
fun Field(label: String, value: String, enabled: Boolean = true, lines: Int = 1, onChange: (String) -> Unit) {
    OutlinedTextField(
        value, onChange, Modifier.fillMaxWidth(), label = { Text(label) }, enabled = enabled, singleLine = lines == 1, minLines = lines,
        shape = MaterialTheme.shapes.medium,
    )
}

@Composable
fun Ask(title: String, text: String, yes: String, danger: Boolean = false, onYes: () -> Unit, onNo: () -> Unit) {
    AlertDialog(
        onDismissRequest = onNo, title = { Text(title) }, text = { Text(text) },
        confirmButton = {
            TextButton({ onNo(); onYes() }) { Text(yes, color = if (danger) MaterialTheme.colorScheme.error else Color.Unspecified, fontWeight = FontWeight.Bold) }
        },
        dismissButton = { TextButton(onNo) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
fun checkText(code: String): String = stringResource(
    when (code) {
        Measure.UNUSUAL_WIDTH -> R.string.check_width
        Measure.VERY_LONG -> R.string.check_long
        Measure.VERY_NARROW -> R.string.check_narrow
        else -> R.string.check_repeated
    },
)
