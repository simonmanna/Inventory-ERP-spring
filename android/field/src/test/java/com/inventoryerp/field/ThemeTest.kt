package com.inventoryerp.field

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.inventoryerp.field.ui.Colours
import com.inventoryerp.field.ui.OffButton
import com.inventoryerp.field.ui.OnOffButton
import org.junit.Assert.assertTrue
import org.junit.Test

/** Read in the sun: every text the app shows, against what is behind it. */
class ThemeTest {
    private fun contrast(a: Color, b: Color): Float {
        val (dark, light) = listOf(a.luminance(), b.luminance()).sorted()
        return (light + 0.05f) / (dark + 0.05f)
    }

    @Test
    fun `texts stand out by 7 to 1`() = with(Colours) {
        listOf(
            "button" to (onPrimary to primary), "danger" to (onError to error), "off" to (OnOffButton to OffButton),
            "link" to (primary to background), "link on card" to (primary to surface), "red" to (error to background),
            "text" to (onBackground to background), "card" to (onSurface to surface), "small" to (onSurfaceVariant to background),
            "small on card" to (onSurfaceVariant to surface), "keys" to (onSecondaryContainer to secondaryContainer),
            "look" to (onTertiaryContainer to tertiaryContainer), "look on card" to (tertiary to surface),
            "link in look" to (primary to tertiaryContainer), "stop" to (onErrorContainer to errorContainer),
            "link in stop" to (primary to errorContainer), "info" to (onPrimaryContainer to primaryContainer),
        ).forEach { (what, c) -> assertTrue("$what: ${contrast(c.first, c.second)}", contrast(c.first, c.second) >= 7f) }
    }

    @Test
    fun `edges of buttons and boxes can be seen`() = with(Colours) {
        listOf(outline, outlineVariant).forEach { assertTrue("${contrast(it, background)}", contrast(it, background) >= 4f && contrast(it, surface) >= 4f) }
    }
}
