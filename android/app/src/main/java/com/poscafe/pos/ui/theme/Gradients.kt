package com.poscafe.pos.ui.theme

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

/**
 * Sky gradients. Every stop is dark enough for white text at 4.5:1 or better ([SkyDeep] 5.9:1, [Royal] 6.7:1,
 * [Midnight] 10:1), so titles and small labels can sit anywhere on them.
 */
object PosGradients {
    val SkyDeep = Color(0xFF0369A1)
    val Royal = Color(0xFF1D4ED8)
    val Midnight = Color(0xFF1E3A8A)

    /** Soft glow under gradient buttons and the hero card. */
    val Glow = Color(0xFF0284C7)

    /** Filled primary actions. */
    val Button: Brush = Brush.horizontalGradient(listOf(SkyDeep, Royal))

    /** Hero cards: deep sky in the top-left corner fading to midnight. */
    val Hero: Brush = Brush.linearGradient(
        listOf(SkyDeep, Royal, Midnight),
        start = Offset.Zero,
        end = Offset.Infinite,
    )

    /** Brand tile behind the logo glyph. */
    val Tile: Brush = Brush.linearGradient(listOf(Color(0xFF0EA5E9), SkyDeep, Royal), start = Offset.Zero, end = Offset.Infinite)

    /** The wash at the top of the sign-in screens. */
    fun authWash(primary: Color): Brush = Brush.verticalGradient(
        listOf(Color(0xFF7DD3FC).copy(alpha = 0.55f), primary.copy(alpha = 0.14f), Color.Transparent),
    )
}
