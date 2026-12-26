package io.github.luissuarez.frama.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Frama Cinema Design System 3.0 (10-Foot Precision OLED / MiniLED TV Edition)
 *
 * Visual direction:
 * - True obsidian dark canvas (#070709) gives 4K backdrops & posters museum-grade depth.
 * - Precision-calibrated 960x540dp logical geometry with 6-column strict 2:3 poster walls
 *   (131.0x196.5dp, 18dp column gap, 1.035x focus scale -> 2 full rows fit cleanly inside 513dp < 516dp).
 * - Restrained cinema amber-gold (#F5C542) highlights active navigation underlines, ratings & watch progress;
 *   a unique pure white focus fill / dual-ring frame keeps D-pad navigation unmistakable in <= 0.2s.
 */
object FramaTokens {
    // Deep OLED cinema surfaces (zero live blur for 3GB 32-bit TVs)
    val Background = Color(0xFF070709)
    val Surface = Color(0xFF111116)
    val SurfaceElevated = Color(0xFF1A1A22)
    val SurfaceGlass = Color(0xD6121218)
    val SurfaceOverlay = Color(0xF5111118)
    val Hairline = Color(0x24FFFFFF)
    val HairlineSubtle = Color(0x14FFFFFF)

    // Restrained brand accents (Concept-C Cinema Ribbon)
    val AccentGold = Color(0xFFF5C542)
    val AccentTangerine = Color(0xFFFF8C32)
    val AccentCoral = Color(0xFFFF4B3E)
    val AccentCrimson = Color(0xFFB91C4A)

    // Multi-server brand accent tokens (high legibility on OLED dark canvas at 3m distance)
    val ServerEmby = Color(0xFF52B54B)
    val ServerJellyfin = Color(0xFFA47DFB)
    val ServerPlex = Color(0xFFF0AD14)
    val ServerFnOs = Color(0xFF5CA4FF)

    // Crisp Apple TV+ style single-white focus & text hierarchy
    val FocusBorder = Color(0xFFFFFFFF)
    val FocusOuterRing = Color(0xFFFFFFFF)
    val FocusInnerGap = Color(0xEB070709)
    val FocusFill = Color(0xFFFFFFFF)
    val OnFocusFill = Color(0xFF08080A)
    val TextPrimary = Color(0xFFF4F4F8)
    val TextSecondary = Color(0xFFA1A1B0)
    val TextMuted = Color(0xFF6E6E7D)
    val Error = Color(0xFFFF6B6B)
    val Success = Color(0xFF4ADE80)

    // Calibrated TV overscan safe margins & canonical Cinema 3.0 dimensions (960x540dp logical viewport)
    val OverscanHorizontal = 42.dp
    val OverscanVertical = 24.dp
    val TopBarHeight = 60.dp
    val TopBarInset = 64.dp
    val CardCorner = 10.dp
    val PanelCorner = 14.dp
    val PillCorner = 999.dp

    // Canonical TV card & grid geometry (strict 2:3 vertical posters & 16:9 landscape continue cards)
    const val LibraryGridColumns = 6
    const val SearchGridColumns = 6
    const val PersonGridColumns = 4
    const val PosterGridColumns = LibraryGridColumns
    const val LibraryPageSize = 36
    const val PosterFocusScale = 1.035f
    val LibraryGridColumnGap = 18.dp
    val LibraryGridRowGap = 10.dp
    val PosterTitleGap = 6.dp
    val HomePosterWidth = 114.dp
    val HomePosterHeight = 171.dp
    val ContinueCardWidth = 236.dp
    val ContinueCardHeight = 133.dp
    val LibraryCardWidth = 186.dp
    val LibraryCardHeight = 108.dp
}

private val FramaColorScheme = darkColorScheme(
    primary = FramaTokens.FocusFill,
    onPrimary = FramaTokens.OnFocusFill,
    secondary = FramaTokens.AccentTangerine,
    onSecondary = Color(0xFF1A0A04),
    tertiary = FramaTokens.AccentGold,
    background = FramaTokens.Background,
    onBackground = FramaTokens.TextPrimary,
    surface = FramaTokens.Surface,
    onSurface = FramaTokens.TextPrimary,
    surfaceVariant = FramaTokens.SurfaceElevated,
    onSurfaceVariant = FramaTokens.TextSecondary,
    error = FramaTokens.Error,
)

private val FramaTypography = Typography(
    displaySmall = TextStyle(
        fontSize = 28.sp,
        lineHeight = 34.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.45).sp,
        color = FramaTokens.TextPrimary,
    ),
    headlineLarge = TextStyle(
        fontSize = 22.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.25).sp,
        color = FramaTokens.TextPrimary,
    ),
    headlineMedium = TextStyle(
        fontSize = 18.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.15).sp,
        color = FramaTokens.TextPrimary,
    ),
    headlineSmall = TextStyle(
        fontSize = 15.5.sp,
        lineHeight = 21.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.1).sp,
        color = FramaTokens.TextPrimary,
    ),
    titleLarge = TextStyle(
        fontSize = 14.5.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold,
        color = FramaTokens.TextPrimary,
    ),
    titleMedium = TextStyle(
        fontSize = 13.5.sp,
        lineHeight = 18.5.sp,
        fontWeight = FontWeight.Medium,
        color = FramaTokens.TextPrimary,
    ),
    bodyLarge = TextStyle(
        fontSize = 13.sp,
        lineHeight = 17.sp,
        fontWeight = FontWeight.Medium,
        color = FramaTokens.TextPrimary,
    ),
    bodyMedium = TextStyle(
        fontSize = 12.5.sp,
        lineHeight = 17.sp,
        color = FramaTokens.TextSecondary,
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.08.sp,
        color = FramaTokens.TextSecondary,
    ),
    labelSmall = TextStyle(
        fontSize = 11.5.sp,
        lineHeight = 15.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.08.sp,
        color = FramaTokens.TextMuted,
    ),
)

@Composable
fun FramaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = FramaColorScheme,
        typography = FramaTypography,
        content = content,
    )
}
