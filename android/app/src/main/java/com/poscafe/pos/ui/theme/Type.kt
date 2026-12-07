package com.poscafe.pos.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.poscafe.pos.R

/**
 * Inter, bundled in the APK (res/font, SIL OFL 1.1 — see android/third_party/Inter-LICENSE.txt), so terminals without
 * Google Play services and tills that first boot offline show the same type as everything else (review M13).
 */
val InterFamily = FontFamily(
    Font(R.font.inter_regular, FontWeight.Normal),
    Font(R.font.inter_medium, FontWeight.Medium),
    Font(R.font.inter_semibold, FontWeight.SemiBold),
    Font(R.font.inter_bold, FontWeight.Bold),
)

/** Large, glanceable scale — staff read this while moving. */
val PosTypography = Typography(
    displaySmall = TextStyle( // hero money (change due, totals)
        fontFamily = InterFamily, fontWeight = FontWeight.Bold, fontSize = 34.sp, letterSpacing = (-0.02).em,
    ),
    headlineMedium = TextStyle( // screen titles
        fontFamily = InterFamily, fontWeight = FontWeight.SemiBold, fontSize = 26.sp, letterSpacing = (-0.02).em,
    ),
    headlineSmall = TextStyle(
        fontFamily = InterFamily, fontWeight = FontWeight.SemiBold, fontSize = 22.sp, letterSpacing = (-0.01).em,
    ),
    titleLarge = TextStyle( // price emphasis
        fontFamily = InterFamily, fontWeight = FontWeight.Bold, fontSize = 22.sp, letterSpacing = (-0.01).em,
    ),
    titleMedium = TextStyle( // section headers
        fontFamily = InterFamily, fontWeight = FontWeight.Medium, fontSize = 18.sp, letterSpacing = (-0.01).em,
    ),
    titleSmall = TextStyle( // card titles
        fontFamily = InterFamily, fontWeight = FontWeight.SemiBold, fontSize = 16.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = InterFamily, fontWeight = FontWeight.Normal, fontSize = 16.sp,
    ),
    bodyMedium = TextStyle( // body
        fontFamily = InterFamily, fontWeight = FontWeight.Normal, fontSize = 15.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = InterFamily, fontWeight = FontWeight.Normal, fontSize = 13.sp,
    ),
    labelLarge = TextStyle( // buttons
        fontFamily = InterFamily, fontWeight = FontWeight.SemiBold, fontSize = 16.sp,
    ),
    labelMedium = TextStyle( // captions / badges
        fontFamily = InterFamily, fontWeight = FontWeight.Medium, fontSize = 13.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = InterFamily, fontWeight = FontWeight.Medium, fontSize = 11.sp, letterSpacing = 0.04.em,
    ),
)
