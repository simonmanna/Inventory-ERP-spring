package com.inventoryerp.itemcheck.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** One light theme, also when the phone is set to dark: it is used under shop lamps. Every text stands out by 7 to 1 or more (ThemeTest). */
internal val Colours = lightColorScheme(
    primary = Color(0xFF134E4A), onPrimary = Color.White, primaryContainer = Color(0xFFCCFBF1), onPrimaryContainer = Color(0xFF134E4A),
    secondaryContainer = Color(0xFFE2E8F0), onSecondaryContainer = Color(0xFF0F172A),
    tertiary = Color(0xFF7C2D12), onTertiary = Color.White, tertiaryContainer = Color(0xFFFEF3C7), onTertiaryContainer = Color(0xFF7C2D12),
    background = Color(0xFFF1F5F9), onBackground = Color(0xFF0F172A), surface = Color.White, onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFE2E8F0), onSurfaceVariant = Color(0xFF334155), outline = Color(0xFF475569), outlineVariant = Color(0xFF64748B),
    error = Color(0xFF991B1B), onError = Color.White, errorContainer = Color(0xFFFEE2E2), onErrorContainer = Color(0xFF7F1D1D),
)
internal val Good = Color(0xFF14532D)
internal val GoodBack = Color(0xFFDCFCE7)

/** A button that cannot be pressed yet: grey, but its words can still be read. */
internal val OffButton = Color(0xFFCBD5E1)
internal val OnOffButton = Color(0xFF1E293B)

@Composable
fun ItemCheckTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = Colours,
    shapes = Shapes(small = RoundedCornerShape(10.dp), medium = RoundedCornerShape(14.dp), large = RoundedCornerShape(18.dp)),
    content = content,
)

@Composable
fun TopBar(title: String, back: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (back != null) TextButton(back) { Text("Back") }
        Text(title, Modifier.weight(1f).padding(horizontal = 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** A page of text and buttons under its title. */
@Composable
fun Sheet(title: String, back: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) = Column(Modifier.fillMaxSize()) {
    TopBar(title, back)
    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp, 4.dp, 16.dp, 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
}

@Composable
fun BigButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    Button(
        onClick, modifier.fillMaxWidth().heightIn(min = 56.dp), enabled = enabled, shape = MaterialTheme.shapes.medium,
        colors = ButtonDefaults.buttonColors(disabledContainerColor = OffButton, disabledContentColor = OnOffButton),
    ) { Text(text, style = MaterialTheme.typography.titleMedium) }
}

@Composable
fun SmallButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    OutlinedButton(
        onClick, modifier.heightIn(min = 48.dp), shape = MaterialTheme.shapes.medium,
        colors = ButtonDefaults.outlinedButtonColors(containerColor = MaterialTheme.colorScheme.surface, contentColor = MaterialTheme.colorScheme.primary),
    ) { Text(text) }
}

enum class Tone { INFO, GOOD, LOOK, STOP }

/** A coloured box with something to know. */
@Composable
fun Note(tone: Tone, title: String, modifier: Modifier = Modifier, text: String? = null, more: @Composable ColumnScope.() -> Unit = {}) {
    val c = MaterialTheme.colorScheme
    val (back, front) = when (tone) {
        Tone.INFO -> c.primaryContainer to c.onPrimaryContainer
        Tone.GOOD -> GoodBack to Good
        Tone.LOOK -> c.tertiaryContainer to c.onTertiaryContainer
        Tone.STOP -> c.errorContainer to c.onErrorContainer
    }
    Surface(modifier.fillMaxWidth(), color = back, contentColor = front, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            if (text != null) Text(text, style = MaterialTheme.typography.bodyLarge)
            more()
        }
    }
}

/** A white card that leads somewhere; grey while it does not yet. */
@Composable
fun Card(title: String, text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    Surface(onClick, modifier.fillMaxWidth(), enabled = enabled, shape = MaterialTheme.shapes.medium, color = if (enabled) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceVariant) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun Field(label: String, value: String, modifier: Modifier = Modifier, onChange: (String) -> Unit) {
    OutlinedTextField(value, onChange, modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true, shape = MaterialTheme.shapes.medium)
}
