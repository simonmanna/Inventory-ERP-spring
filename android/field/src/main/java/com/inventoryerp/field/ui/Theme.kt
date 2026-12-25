package com.inventoryerp.field.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** The sky blue of the POS app; the tertiary colours are the amber of "look at this". */
private val Light = lightColorScheme(
    primary = Color(0xFF0277BD), onPrimary = Color.White, primaryContainer = Color(0xFFE0F2FE), onPrimaryContainer = Color(0xFF075985),
    secondaryContainer = Color(0xFFE0EDFB), onSecondaryContainer = Color(0xFF0F172A),
    tertiary = Color(0xFF92400E), onTertiary = Color.White, tertiaryContainer = Color(0xFFFEF3C7), onTertiaryContainer = Color(0xFF92400E),
    background = Color(0xFFEFF6FF), onBackground = Color(0xFF0F172A), surface = Color.White, onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFE8F1FB), onSurfaceVariant = Color(0xFF475569), outline = Color(0xFF64748B), outlineVariant = Color(0xFFD5E4F3),
    error = Color(0xFFDC2626), errorContainer = Color(0xFFFEE2E2), onErrorContainer = Color(0xFF991B1B),
)

private val Dark = darkColorScheme(
    primary = Color(0xFF38BDF8), onPrimary = Color(0xFF082F49), primaryContainer = Color(0xFF0C3A5C), onPrimaryContainer = Color(0xFFBAE6FD),
    secondaryContainer = Color(0xFF172A48), onSecondaryContainer = Color(0xFFF1F5F9),
    tertiary = Color(0xFFFBBF24), onTertiary = Color(0xFF4A2A06), tertiaryContainer = Color(0xFF4A2A06), onTertiaryContainer = Color(0xFFFDE68A),
    background = Color(0xFF081226), onBackground = Color(0xFFF1F5F9), surface = Color(0xFF0F1D36), onSurface = Color(0xFFF1F5F9),
    surfaceVariant = Color(0xFF172A48), onSurfaceVariant = Color(0xFFA5B4C8), outline = Color(0xFF7C90AC), outlineVariant = Color(0xFF233A5C),
    error = Color(0xFFF87171), onError = Color(0xFF450A0A), errorContainer = Color(0xFF7F1D1D), onErrorContainer = Color(0xFFFEE2E2),
)

@Composable
fun FieldTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = if (isSystemInDarkTheme()) Dark else Light,
    shapes = Shapes(small = RoundedCornerShape(10.dp), medium = RoundedCornerShape(14.dp), large = RoundedCornerShape(18.dp)),
    content = content,
)
