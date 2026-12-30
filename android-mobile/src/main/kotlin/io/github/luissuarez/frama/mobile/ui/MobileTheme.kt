package io.github.luissuarez.frama.mobile.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.luissuarez.frama.domain.ServerKind

/**
 * Frama Obsidian Cinema Mobile Design Tokens strictly aligned with `design/prototypes/DESIGN_SYSTEM.md`.
 * - Near-distance muted text MUST use `#8E8EA0` (>= 4.5:1 WCAG AA on `#111116` and `#1A1A22`),
 *   NEVER reverting to TV's `#6E6E7D`.
 * - Favorite active heart strictly uses `#FF5B6E` coral rose.
 * - Zero emoji anywhere in UI.
 */
object MobileTokens {
    val Bg = Color(0xFF070709)
    val Surface = Color(0xFF111116)
    val SurfaceElevated = Color(0xFF1A1A22)
    val SurfaceHigh = Color(0xFF23232E)
    val SurfaceGlass = Color(0xD6121218)
    val SurfaceOverlay = Color(0xF5111118)
    val PlayerCardGlass = Color(0xFF13131C) // Phone 20:9 solid obsidian with top highlight gradient & 1dp glass edge — zero bright/pillarbox seam banding
    val PlayerCardGlassTablet = Color(0xD912121C) // Tablet 16:10 translucent obsidian glass (~85% opacity) matching DESIGN_SYSTEM.md
    val PlayerCardBackdropScrim = Color(0x29000000) // 0.16 alpha (<= 0.18 spec)

    val Hairline = Color(0x24FFFFFF)
    val HairlineSubtle = Color(0x14FFFFFF)

    val AccentGold = Color(0xFFF5C542)
    val AccentTangerine = Color(0xFFFF8C32)
    val AccentCoral = Color(0xFFFF4B3E)
    val AccentCrimson = Color(0xFFB91C4A)

    val FavoriteRose = Color(0xFFFF5B6E)
    val FavoriteRoseBg = Color(0xDB141014)
    val FavoriteRoseBorder = Color(0x57FF5B6E)

    val CtaFill = Color(0xFFFFFFFF)
    val CtaText = Color(0xFF08080A)

    val TextPrimary = Color(0xFFF4F4F8)
    val TextSecondary = Color(0xFFA8A8B8)
    val TextMuted = Color(0xFF8E8EA0)

    val SwitchOn = Color(0xFF28B963)
    val SwitchOff = Color(0xFF272733)
    val SwitchThumbCheck = Color(0xFF146C38)
    val Success = Color(0xFF4ADE80)
    val Error = Color(0xFFFF6B6B)

    // Four-server solid dot palette
    val Emby = Color(0xFF52B54B)
    val Jellyfin = Color(0xFFA47DFB)
    val Plex = Color(0xFFF0AD14)
    val FnOs = Color(0xFF5CA4FF)

    // Touch & layout invariants
    val MinTouchTarget = 48.dp
    val LandscapeSideCardWidth = 300.dp // Strictly within 296–308dp contract
    val LandscapeSideCardMargin = 10.dp // Strictly within 10–12dp air gap contract
    val LandscapeSideCardCorner = 18.dp
    val TabletNavRailWidth = 80.dp
    val PhonePosterColumns = 3
    val TabletPosterColumns = 5
}

fun mobileServerAccent(kind: ServerKind): Color = when (kind) {
    ServerKind.EMBY -> MobileTokens.Emby
    ServerKind.JELLYFIN -> MobileTokens.Jellyfin
    ServerKind.PLEX -> MobileTokens.Plex
    ServerKind.FNOS -> MobileTokens.FnOs
}

private val MobileDarkColorScheme = darkColorScheme(
    primary = MobileTokens.CtaFill,
    onPrimary = MobileTokens.CtaText,
    secondary = MobileTokens.AccentGold,
    onSecondary = MobileTokens.CtaText,
    tertiary = MobileTokens.AccentTangerine,
    background = MobileTokens.Bg,
    onBackground = MobileTokens.TextPrimary,
    surface = MobileTokens.Surface,
    onSurface = MobileTokens.TextPrimary,
    surfaceVariant = MobileTokens.SurfaceElevated,
    onSurfaceVariant = MobileTokens.TextSecondary,
    outline = MobileTokens.Hairline,
    outlineVariant = MobileTokens.HairlineSubtle,
    error = MobileTokens.Error,
    onError = Color(0xFF2A0707),
)

private val MobileTypography = Typography(
    headlineLarge = TextStyle(
        fontSize = 24.sp,
        lineHeight = 30.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.3).sp,
        color = MobileTokens.TextPrimary,
    ),
    headlineMedium = TextStyle(
        fontSize = 20.sp,
        lineHeight = 26.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.2).sp,
        color = MobileTokens.TextPrimary,
    ),
    titleLarge = TextStyle(
        fontSize = 17.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold,
        color = MobileTokens.TextPrimary,
    ),
    titleMedium = TextStyle(
        fontSize = 15.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold,
        color = MobileTokens.TextPrimary,
    ),
    titleSmall = TextStyle(
        fontSize = 13.5.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.SemiBold,
        color = MobileTokens.TextPrimary,
    ),
    bodyLarge = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal,
        color = MobileTokens.TextPrimary,
    ),
    bodyMedium = TextStyle(
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Normal,
        color = MobileTokens.TextSecondary,
    ),
    labelLarge = TextStyle(
        fontSize = 13.sp,
        lineHeight = 17.sp,
        fontWeight = FontWeight.SemiBold,
        color = MobileTokens.TextPrimary,
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        color = MobileTokens.TextSecondary,
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.Medium,
        color = MobileTokens.TextMuted,
    ),
)

@Composable
fun FramaMobileTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = MobileDarkColorScheme,
        typography = MobileTypography,
        content = content,
    )
}
