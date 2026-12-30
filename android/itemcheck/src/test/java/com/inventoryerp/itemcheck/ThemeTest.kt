package com.inventoryerp.itemcheck

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.inventoryerp.itemcheck.ui.Colours
import com.inventoryerp.itemcheck.ui.Good
import com.inventoryerp.itemcheck.ui.GoodBack
import com.inventoryerp.itemcheck.ui.OffButton
import com.inventoryerp.itemcheck.ui.OnOffButton
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeTest {
    /** Every text can be read at a glance: 7 to 1 or more against what is behind it. */
    @Test
    fun textsStandOut() {
        val c = Colours
        val pairs = listOf(
            c.onPrimary to c.primary, c.onPrimaryContainer to c.primaryContainer, c.onTertiaryContainer to c.tertiaryContainer, c.onErrorContainer to c.errorContainer,
            c.onBackground to c.background, c.onSurface to c.surface, c.onSurfaceVariant to c.surface, c.onSurfaceVariant to c.background, c.primary to c.surface, c.primary to c.background,
            Good to GoodBack, OnOffButton to OffButton,
        )
        for ((text, back) in pairs) assertTrue("$text on $back is ${ratio(text, back)}", ratio(text, back) >= 7)
    }

    private fun ratio(a: Color, b: Color): Float = (maxOf(a.luminance(), b.luminance()) + 0.05f) / (minOf(a.luminance(), b.luminance()) + 0.05f)
}
