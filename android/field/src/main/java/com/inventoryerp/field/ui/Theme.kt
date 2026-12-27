package com.inventoryerp.field.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * One light theme, also when the phone is set to dark: it is read outdoors, in the sun. Every text stands out from what is
 * behind it by 7 to 1 or more (ThemeTest). Tertiary is the brown of "look at this".
 */
internal val Colours = lightColorScheme(
    primary = Color(0xFF0C4A6E), onPrimary = Color.White, primaryContainer = Color(0xFFE0F2FE), onPrimaryContainer = Color(0xFF0C4A6E),
    secondaryContainer = Color(0xFFDCE9F7), onSecondaryContainer = Color(0xFF0F172A),
    tertiary = Color(0xFF7C2D12), onTertiary = Color.White, tertiaryContainer = Color(0xFFFEF3C7), onTertiaryContainer = Color(0xFF7C2D12),
    background = Color(0xFFEFF6FF), onBackground = Color(0xFF0F172A), surface = Color.White, onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFE8F1FB), onSurfaceVariant = Color(0xFF334155), outline = Color(0xFF475569), outlineVariant = Color(0xFF64748B),
    error = Color(0xFF991B1B), onError = Color.White, errorContainer = Color(0xFFFEE2E2), onErrorContainer = Color(0xFF7F1D1D),
)

/** A button that cannot be pressed yet: grey, but its words can still be read. */
internal val OffButton = Color(0xFFCBD5E1)
internal val OnOffButton = Color(0xFF1E293B)

@Composable
fun FieldTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = Colours,
    shapes = Shapes(small = RoundedCornerShape(10.dp), medium = RoundedCornerShape(14.dp), large = RoundedCornerShape(18.dp)),
    content = content,
)
