package com.lenskart.bnotes.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

/**
 * Optical-lab graphite design tokens for B-Notes.
 * Strict neutral surfaces, single warm amber accent, crisp hairlines, zero glow or hue gradients.
 */
object BNotesColors {
    val Header = Color(0xFF0F0F10)
    val Canvas = Color(0xFF141415)
    val Card = Color(0xFF19191B)
    val Raised = Color(0xFF232325)
    val Hairline = Color(0x14EDEDED)
    val HairlineStrong = Color(0x24EDEDED)

    val TextPrimary = Color(0xFFEDEDED)
    val TextSecondary = Color(0xFFA1A1A6)
    val TextMuted = Color(0xFF85858B)

    val Amber = Color(0xFFE5A00D)
    val AmberTint = Color(0x22E5A00D)

    val CtaFill = Color(0xFFEDEDED)
    val CtaText = Color(0xFF141415)

    val Green = Color(0xFF4CC38A)
    val GreenTint = Color(0x1F4CC38A)

    val Red = Color(0xFFE5484D)
    val RedTint = Color(0x1FE5484D)

    val SpeakerPalette = listOf(
        Color(0xFF38BDF8), // teal
        Color(0xFFE5A00D), // amber
        Color(0xFF4CC38A), // emerald
        Color(0xFFF97316), // coral
        Color(0xFFA78BFA), // slate-violet
        Color(0xFFFB7185)  // rose
    )
}

object BNotesRadii {
    val Card = RoundedCornerShape(16.dp)
    val Panel = RoundedCornerShape(12.dp)
    val Control = RoundedCornerShape(8.dp)
    val Pill = RoundedCornerShape(999.dp)
}

/** Deterministic muted dot color for any speaker ID (1..6 cycling). */
fun speakerColor(speakerId: String): Color {
    val digits = speakerId.filter { it.isDigit() }
    val index = digits.toIntOrNull()
        ?: abs(speakerId.hashCode())
    return BNotesColors.SpeakerPalette[index % BNotesColors.SpeakerPalette.size]
}

/** Helper producing tabular-numeral styles for timers, timestamps, and metrics. */
fun tabularStyle(
    fontSize: TextUnit = 13.sp,
    fontWeight: FontWeight = FontWeight.Medium,
    color: Color = BNotesColors.TextSecondary,
    monospace: Boolean = false
): TextStyle = TextStyle(
    fontFamily = if (monospace) FontFamily.Monospace else FontFamily.SansSerif,
    fontSize = fontSize,
    fontWeight = fontWeight,
    color = color,
    fontFeatureSettings = "tnum",
    letterSpacing = 0.sp
)

private val BNotesDarkColorScheme = darkColorScheme(
    primary = BNotesColors.CtaFill,
    onPrimary = BNotesColors.CtaText,
    primaryContainer = BNotesColors.Raised,
    onPrimaryContainer = BNotesColors.TextPrimary,
    secondary = BNotesColors.Amber,
    onSecondary = BNotesColors.Header,
    secondaryContainer = BNotesColors.AmberTint,
    onSecondaryContainer = BNotesColors.Amber,
    tertiary = BNotesColors.Green,
    onTertiary = BNotesColors.Header,
    tertiaryContainer = BNotesColors.GreenTint,
    onTertiaryContainer = BNotesColors.Green,
    background = BNotesColors.Canvas,
    onBackground = BNotesColors.TextPrimary,
    surface = BNotesColors.Card,
    onSurface = BNotesColors.TextPrimary,
    surfaceVariant = BNotesColors.Raised,
    onSurfaceVariant = BNotesColors.TextSecondary,
    outline = BNotesColors.HairlineStrong,
    outlineVariant = BNotesColors.Hairline,
    error = BNotesColors.Red,
    onError = BNotesColors.TextPrimary,
    errorContainer = BNotesColors.RedTint,
    onErrorContainer = BNotesColors.Red
)

private val BNotesTypography = Typography(
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.2).sp,
        color = BNotesColors.TextPrimary
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = (-0.1).sp,
        color = BNotesColors.TextPrimary
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = BNotesColors.TextSecondary
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp,
        color = BNotesColors.TextPrimary
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        color = BNotesColors.TextPrimary
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        color = BNotesColors.TextMuted
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 18.sp,
        color = BNotesColors.TextPrimary
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        color = BNotesColors.TextSecondary
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        color = BNotesColors.TextMuted
    )
)

private val BNotesShapes = Shapes(
    small = BNotesRadii.Control,
    medium = BNotesRadii.Panel,
    large = BNotesRadii.Card
)

@Composable
fun BNotesTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = BNotesDarkColorScheme,
        typography = BNotesTypography,
        shapes = BNotesShapes,
        content = content
    )
}
