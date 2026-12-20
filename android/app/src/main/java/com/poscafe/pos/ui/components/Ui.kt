package com.poscafe.pos.ui.components

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import com.poscafe.pos.ui.theme.PosGradients
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest

/**
 * Money formatting in the organisation's currency, thousands-grouped. The code and
 * its decimal places come from the server with every pull ([configure]); until a
 * server has said otherwise the till shows whole Uganda shillings, as it always has.
 */
object Money {
    @Volatile var code: String = "UGX"
        private set

    @Volatile var decimals: Int = 0
        private set

    fun configure(code: String, decimals: Int) {
        this.code = code.trim().ifBlank { "UGX" }
        this.decimals = decimals.coerceIn(0, 4)
    }

    fun format(v: Double): String = "$code ${bare(v)}"

    /**
     * Review M1: an amount for an input field — the currency's own decimals, HALF_UP, no grouping and no locale
     * (the old `"%.0f"` dropped cents and wrote a decimal comma under some locales).
     */
    fun input(v: Double): String =
        java.math.BigDecimal.valueOf(v).setScale(decimals, java.math.RoundingMode.HALF_UP).stripTrailingZeros()
            .let { if (it.scale() < 0) it.setScale(0) else it }.toPlainString()

    /** Exact sum of money amounts (Double addition drifts: 0.1 + 0.2 != 0.3). */
    fun sum(values: Iterable<Double>): Double =
        values.fold(java.math.BigDecimal.ZERO) { a, v -> a.add(java.math.BigDecimal.valueOf(v)) }.toDouble()

    /** One minor unit of the currency: 1 for UGX, 0.01 for a two-decimal currency. */
    val minor: Double get() = java.math.BigDecimal.ONE.movePointLeft(decimals).toDouble()

    fun bare(v: Double): String {
        val rounded = java.math.BigDecimal.valueOf(v).setScale(decimals, java.math.RoundingMode.HALF_UP)
        val s = "%,.${decimals}f".format(java.util.Locale.US, rounded.abs())
        return if (rounded.signum() < 0) "-$s" else s
    }
}

/**
 * A stable accent per name, so staff and menu tiles without a photo are told apart
 * by colour as well as by initial. Mid-tone hues: readable as ink on a wash of
 * themselves in both the light and the dark scheme.
 */
private val AvatarHues = listOf(
    Color(0xFF0E9F6E), Color(0xFF3B82F6), Color(0xFF8B5CF6), Color(0xFFEC4899),
    Color(0xFFF97316), Color(0xFF14B8A6), Color(0xFFCA8A04), Color(0xFF6366F1),
)

fun avatarHue(name: String): Color {
    val key = name.trim().lowercase()
    if (key.isEmpty()) return AvatarHues[0]
    return AvatarHues[Math.floorMod(key.hashCode(), AvatarHues.size)]
}

/** Press-scale for tappable cards and buttons: a quick dip on press, a soft spring back on release. */
fun Modifier.pressScale(interaction: MutableInteractionSource, pressedScale: Float = 0.97f): Modifier = composed {
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        if (pressed) pressedScale else 1f,
        if (pressed) tween(90) else spring(dampingRatio = 0.6f, stiffness = Spring.StiffnessMediumLow),
        label = "pressScale",
    )
    scale(scale)
}

/** 56dp primary action — the "money" button. */
@Composable
fun PrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    height: Dp = 56.dp,
    trailing: (@Composable () -> Unit)? = null,
) {
    val shape = RoundedCornerShape(16.dp)
    val interaction = remember { MutableInteractionSource() }
    val fill = if (enabled) PosGradients.Button else SolidColor(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
    Button(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interaction,
        modifier = modifier
            .height(height)
            .pressScale(interaction)
            .then(
                if (enabled) Modifier.shadow(10.dp, shape, ambientColor = PosGradients.Glow, spotColor = PosGradients.Glow)
                else Modifier,
            )
            .background(fill, shape),
        shape = shape,
        colors = ButtonDefaults.buttonColors(
            containerColor = Color.Transparent,
            contentColor = Color.White,
            disabledContainerColor = Color.Transparent,
        ),
        contentPadding = PaddingValues(horizontal = 24.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge)
        trailing?.let { Spacer(Modifier.width(8.dp)); it() }
    }
}

@Composable
fun SecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    height: Dp = 56.dp,
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(height),
        shape = RoundedCornerShape(16.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

/** Soft pill badge: `Badge("Occupied", error)` — status at a glance. */
@Composable
fun StatusPill(text: String, color: Color, container: Color, modifier: Modifier = Modifier) {
    Surface(color = container, shape = RoundedCornerShape(999.dp), modifier = modifier) {
        Text(
            text,
            color = color,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

/** Small colored dot, e.g. next to a table status. */
@Composable
fun StatusDot(color: Color, size: Dp = 8.dp) {
    Box(Modifier.size(size).background(color, CircleShape))
}

/** − qty + stepper with generous touch targets. */
@Composable
fun QuantityStepper(
    quantity: Int,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
    modifier: Modifier = Modifier,
    buttonSize: Dp = 40.dp,
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        StepButton("−", onDecrement, buttonSize)
        Text(
            "$quantity",
            style = MaterialTheme.typography.titleSmall,
            textAlign = TextAlign.Center,
            modifier = Modifier.width(40.dp),
        )
        StepButton("+", onIncrement, buttonSize, filled = true)
    }
}

@Composable
private fun StepButton(label: String, onClick: () -> Unit, size: Dp, filled: Boolean = false) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = if (filled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = if (filled) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.size(size),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        }
    }
}

/**
 * Cool sky-family hues for menu placeholders, so the grid matches the theme instead of the warm avatar palette. Each
 * light hue is at least 3:1 on the light card, each dark hue at least 3:1 on the dark card, for the large initial.
 */
private val ItemHuesLight = listOf(
    Color(0xFF0284C7), Color(0xFF0891B2), Color(0xFF0D9488), Color(0xFF2563EB), Color(0xFF4F46E5), Color(0xFF7C3AED),
)
private val ItemHuesDark = listOf(
    Color(0xFF38BDF8), Color(0xFF22D3EE), Color(0xFF2DD4BF), Color(0xFF60A5FA), Color(0xFF818CF8), Color(0xFFA78BFA),
)

private fun itemHue(name: String, dark: Boolean): Color {
    val hues = if (dark) ItemHuesDark else ItemHuesLight
    val key = name.trim().lowercase()
    return hues[if (key.isEmpty()) 0 else Math.floorMod(key.hashCode(), hues.size)]
}

/**
 * Menu photo, best-effort: Coil fetches over the LAN and caches on disk; when
 * there's no image (or we're offline on first load) a soft branded gradient
 * with the item's initial keeps the grid looking intentional.
 */
@Composable
fun ItemImage(url: String?, name: String, modifier: Modifier = Modifier) {
    val initial = remember(name) { name.trim().take(1).uppercase().ifBlank { "•" } }
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val hue = remember(name, dark) { itemHue(name, dark) }
    Box(modifier.clip(RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
        // Branded fallback, always painted behind the photo: a soft gradient with
        // the item's initial in a circular chip — reads as intentional, not empty,
        // while Coil streams the real image (or when there is none).
        Box(
            Modifier.fillMaxSize().background(
                Brush.linearGradient(
                    listOf(hue.copy(alpha = 0.20f), hue.copy(alpha = 0.06f)),
                ),
            ),
        )
        Box(
            Modifier
                .size(46.dp)
                .background(hue.copy(alpha = 0.18f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                initial,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = hue,
            )
        }
        if (url != null) {
            val context = LocalContext.current
            AsyncImage(
                model = ImageRequest.Builder(context).data(url).crossfade(true).build(),
                contentDescription = name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** "http://host:8080/api/v1/" + "/api/v1/files/x/download?…" → absolute URL. */
fun resolveAssetUrl(serverUrl: String?, path: String?): String? {
    if (path.isNullOrBlank()) return null
    if (path.startsWith("http://") || path.startsWith("https://")) return path
    val base = serverUrl ?: return null
    val origin = Regex("^(https?://[^/]+)").find(base)?.groupValues?.get(1) ?: return null
    return if (path.startsWith("/")) "$origin$path" else "$origin/$path"
}

@Composable
fun StatCard(value: String, label: String, modifier: Modifier = Modifier, accent: Color? = null) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier,
    ) {
        Column(Modifier.padding(16.dp)) {
            // One line, shrunk to fit: three tiles side by side on a phone used to
            // break "45,000" across two lines.
            val base = MaterialTheme.typography.headlineSmall
            var size by remember(value) { mutableStateOf(base.fontSize) }
            Text(
                value,
                style = base.copy(fontSize = size),
                color = accent ?: MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                softWrap = false,
                onTextLayout = { if (it.hasVisualOverflow && size.value > 12f) size = (size.value * 0.9f).sp },
            )
            Spacer(Modifier.height(2.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun EmptyState(icon: ImageVector, title: String, subtitle: String? = null, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Box(
            Modifier
                .size(64.dp)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(28.dp))
        }
        Spacer(Modifier.height(12.dp))
        Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        if (subtitle != null) {
            Spacer(Modifier.height(4.dp))
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** A soft, sky-tinted shadow for cards: reads as lift without the grey smudge of a plain elevation shadow. */
fun Modifier.skyShadow(shape: androidx.compose.ui.graphics.Shape, elevation: Dp = 6.dp): Modifier =
    shadow(elevation, shape, ambientColor = PosGradients.Glow.copy(alpha = 0.10f), spotColor = PosGradients.Glow.copy(alpha = 0.16f))

/** Bordered white card — the app's standard container. */
@Composable
fun PosCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    color: Color = MaterialTheme.colorScheme.surface,
    borderColor: Color = MaterialTheme.colorScheme.outlineVariant,
    content: @Composable ColumnScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    if (onClick != null) {
        Surface(
            onClick = onClick,
            interactionSource = interaction,
            shape = MaterialTheme.shapes.large,
            color = color,
            modifier = modifier
                .pressScale(interaction)
                .skyShadow(MaterialTheme.shapes.large)
                .border(1.dp, borderColor, MaterialTheme.shapes.large),
        ) { Column(content = content) }
    } else {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = color,
            modifier = modifier
                .skyShadow(MaterialTheme.shapes.large)
                .border(1.dp, borderColor, MaterialTheme.shapes.large),
        ) { Column(content = content) }
    }
}

/** Key/value row used in totals blocks and receipts. */
@Composable
fun KVRow(label: String, value: String, emphasize: Boolean = false, valueColor: Color? = null) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            style = if (emphasize) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
            color = if (emphasize) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            value,
            style = if (emphasize) MaterialTheme.typography.titleLarge else MaterialTheme.typography.bodyMedium,
            color = valueColor ?: MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
