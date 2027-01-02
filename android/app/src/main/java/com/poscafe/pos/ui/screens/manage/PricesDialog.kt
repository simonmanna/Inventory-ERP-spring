package com.poscafe.pos.ui.screens.manage

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.poscafe.pos.data.repo.PriceChanges
import com.poscafe.pos.ui.components.Money

/** All selling prices of a product; a tap on one changes it. */
@Composable
internal fun PricesDialog(
    product: String,
    rows: List<PriceChanges.Row>,
    error: String?,
    onChange: (PriceChanges.Row, price: String?) -> Unit,
    onDismiss: () -> Unit,
) {
    var editing by remember { mutableStateOf<PriceChanges.Row?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.extraLarge,
        title = { Text(product, style = MaterialTheme.typography.headlineSmall) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (rows.isEmpty()) Text("Sync this phone first, to get the prices as they are now.")
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                rows.groupBy { it.group to it.target.pricelistId }.forEach { (group, prices) ->
                    Text(
                        group.first,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    prices.forEach { PriceRow(it) { editing = it } }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
    editing?.let { row ->
        PriceEditor(row, onSave = { onChange(row, it); editing = null }, onDismiss = { editing = null })
    }
}

@Composable
private fun PriceRow(row: PriceChanges.Row, onClick: () -> Unit) {
    Surface(onClick = onClick, enabled = row.mayChange, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(row.label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Text(shown(row.price), style = MaterialTheme.typography.titleSmall)
            }
            if (row.waiting) {
                Text(
                    "Changes to ${shown(row.next)} when the main server has it",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            row.refused?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        }
    }
}

/** An empty field takes the price away; the normal price of the product cannot be empty. */
@Composable
private fun PriceEditor(row: PriceChanges.Row, onSave: (String?) -> Unit, onDismiss: () -> Unit) {
    val now = if (row.waiting) row.next else row.price
    var text by remember { mutableStateOf(now?.let(PriceChanges::amount) ?: "") }
    val needed = row.target == PriceChanges.Target(row.target.productId)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(row.label) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.filter { c -> c.isDigit() || c == '.' } },
                label = { Text("New price") },
                supportingText = if (needed) null else {
                    { Text("Leave it empty for no price of its own.") }
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                shape = MaterialTheme.shapes.medium,
            )
        },
        confirmButton = {
            Button(
                enabled = if (text.isBlank()) !needed else PriceChanges.amount(text) != null,
                onClick = { onSave(text.ifBlank { null }) },
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun shown(price: String?): String = price?.toDoubleOrNull()?.let(Money::format) ?: "—"
