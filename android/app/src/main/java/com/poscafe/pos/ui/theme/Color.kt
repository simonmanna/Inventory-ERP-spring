package com.poscafe.pos.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * Brand palette (Android review 2026-12-01, owner decision D6): a light sky blue, calm slate neutrals and high
 * contrast for glanceable reading across a counter. Every text/background pair here meets WCAG AA (4.5:1); the bright
 * sky tones ([Sky], [SkyLight]) are for gradients, highlights and icons, never under small white text.
 */
object PosColors {
    // Brand: sky blue
    /** Filled buttons, links and selected states on light surfaces (white text 4.8:1, on the page 4.5:1). */
    val Brand = Color(0xFF0277BD)
    /** Pressed / emphasis on light surfaces (white text 5.9:1). */
    val BrandDark = Color(0xFF0369A1)
    /** The light sky the brand is known by: gradients, icons, the dark-mode primary (navy text 6.5:1). */
    val Sky = Color(0xFF0EA5E9)
    val SkyLight = Color(0xFF38BDF8)
    val SkyPale = Color(0xFFBAE6FD)
    /** Tinted containers: chips, selected rows, soft buttons. */
    val BrandContainer = Color(0xFFE0F2FE)
    val BrandSoft = Color(0xFFF0F9FF)
    val OnBrandContainer = Color(0xFF075985)
    val Navy = Color(0xFF082F49)

    // Success (paid, available, synced) stays green: it is a meaning, not the brand.
    val Green = Color(0xFF059669)
    val GreenDark = Color(0xFF047857)
    val GreenLight = Color(0xFFD1FAE5)
    val GreenSoft = Color(0xFFECFDF5)

    // Light neutrals (slate, faintly sky-tinted page)
    val Background = Color(0xFFF4F8FC)
    val Card = Color(0xFFFFFFFF)
    val Border = Color(0xFFE2E8F0)
    val TextPrimary = Color(0xFF0F172A)
    val TextSecondary = Color(0xFF475569)
    /** Hints and captions: 4.8:1 on white (the old #9CA3AF was 2.5:1). */
    val TextTertiary = Color(0xFF64748B)

    // Dark neutrals (deep navy)
    val DarkBackground = Color(0xFF0B1426)
    val DarkCard = Color(0xFF111C31)
    val DarkCardRaised = Color(0xFF1A2740)
    val DarkBorder = Color(0xFF2A3A55)
    val DarkTextPrimary = Color(0xFFF1F5F9)
    val DarkTextSecondary = Color(0xFFA5B4C8)

    // Semantic
    val Error = Color(0xFFDC2626)
    val ErrorSoft = Color(0xFFFEE2E2)
    /** Amber for icons and fills; text on [WarningSoft] uses [WarningText] (6.4:1). */
    val Warning = Color(0xFFF59E0B)
    val WarningText = Color(0xFF92400E)
    val WarningSoft = Color(0xFFFEF3C7)
    val Info = Color(0xFF0284C7)
    val InfoSoft = Color(0xFFE0F2FE)
    val Purple = Color(0xFF7C3AED)
    val PurpleSoft = Color(0xFFEDE9FE)

    // Table / order status
    val StatusAvailable = Green
    val StatusOccupied = Error
    val StatusReserved = Warning
    val StatusNeedsBill = Purple
}
