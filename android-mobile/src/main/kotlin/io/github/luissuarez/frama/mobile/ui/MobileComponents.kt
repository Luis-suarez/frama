package io.github.luissuarez.frama.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import io.github.luissuarez.frama.domain.MediaCard
import java.util.Locale

/**
 * Clean 2:3 vertical poster card strictly aligned with `DESIGN_SYSTEM.md`:
 * - Zero dark gradient wash over the poster art & zero stacked corner pills.
 * - Optional top-right 18dp green watched check circle (`#4ADE80`) when completed.
 * - Optional bottom 3dp amber progress bar (`#F5C542`) when in progress.
 * - Rating & year placed cleanly BELOW the poster image in the metadata line.
 */
@Composable
fun MobilePosterCard(
    item: MediaCard,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val pct = item.playedPercentage?.coerceIn(0.0, 100.0)
    val isWatched = pct != null && pct >= 95.0
    val inProgress = !isWatched && ((pct != null && pct > 1.0) || item.resumePositionMs > 5_000L)
    val progressFrac = when {
        pct != null && pct > 0.0 -> (pct / 100.0).toFloat().coerceIn(0.02f, 0.98f)
        item.durationMs != null && item.durationMs!! > 0L && item.resumePositionMs > 0L ->
            (item.resumePositionMs.toFloat() / item.durationMs!!.toFloat()).coerceIn(0.02f, 0.98f)
        else -> 0f
    }

    val cardStateDesc = when {
        isWatched -> "已看完"
        inProgress && progressFrac > 0f -> "已观看 ${(progressFrac * 100f).toInt().coerceIn(1, 99)}%"
        else -> null
    }

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .then(
                if (cardStateDesc != null) {
                    Modifier.semantics { stateDescription = cardStateDesc }
                } else {
                    Modifier
                },
            ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(12.dp))
                .background(MobileTokens.SurfaceElevated)
                .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(12.dp)),
        ) {
            if (!item.posterUrl.isNullOrBlank()) {
                AsyncImage(
                    model = item.posterUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.linearGradient(
                                listOf(Color(0xFF1F202B), Color(0xFF121219)),
                            ),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = item.title.take(2),
                        color = Color(0x40F4F4F8),
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }

            if (isWatched) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(Color(0xCC0A0A0E))
                        .border(1.dp, MobileTokens.Success.copy(alpha = 0.65f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    MobileVectorIcon(
                        icon = MobileIcon.CHECK,
                        tint = MobileTokens.Success,
                        size = 11.dp,
                    )
                }
            }

            if (inProgress && progressFrac > 0f) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(Color(0x55000000)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(progressFrac)
                            .background(MobileTokens.AccentGold),
                    )
                }
            }
        }

        Spacer(Modifier.height(6.dp))
        Text(
            text = item.title,
            style = MaterialTheme.typography.titleSmall,
            color = MobileTokens.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(2.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item.rating?.takeIf { it > 0f }?.let { r ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    MobileVectorIcon(MobileIcon.STAR, MobileTokens.AccentGold, size = 11.dp)
                    Text(
                        text = String.format(Locale.US, "%.1f", r),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MobileTokens.AccentGold,
                        maxLines = 1,
                    )
                }
            }
            val meta = listOfNotNull(
                item.year?.toString(),
                item.subtitle?.takeIf { it.isNotBlank() && it.length <= 14 },
            ).joinToString(" · ")
            if (meta.isNotEmpty()) {
                Text(
                    text = meta,
                    fontSize = 11.5.sp,
                    color = MobileTokens.TextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Dual-layer shadow text matching `android-mobile.html` cinema overlay typography so titles,
 * timestamps, and captions stay >= 4.5:1 legible even over peak-luminance HDR snow/sunset scenes.
 */
@Composable
fun CinemaDualShadowText(
    text: String,
    color: Color = Color.White,
    fontSize: TextUnit = 13.sp,
    fontWeight: FontWeight = FontWeight.Medium,
    fontFamily: androidx.compose.ui.text.font.FontFamily? = null,
    maxLines: Int = 1,
    overflow: TextOverflow = TextOverflow.Ellipsis,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier) {
        // Hide purely decorative stroke layer from TalkBack so screen readers never speak text twice.
        Text(
            text = text,
            maxLines = maxLines,
            overflow = overflow,
            modifier = Modifier.clearAndSetSemantics {},
            style = TextStyle(
                color = Color(0xC4000000),
                fontSize = fontSize,
                fontWeight = fontWeight,
                fontFamily = fontFamily,
                drawStyle = Stroke(width = 1.5f),
                shadow = Shadow(
                    color = Color(0xCC000000),
                    offset = Offset(0f, 1.0f),
                    blurRadius = 3.5f,
                ),
            ),
        )
        Text(
            text = text,
            maxLines = maxLines,
            overflow = overflow,
            style = TextStyle(
                color = color,
                fontSize = fontSize,
                fontWeight = fontWeight,
                fontFamily = fontFamily,
                shadow = Shadow(
                    color = Color(0xC0000000),
                    offset = Offset(0f, 1.5f),
                    blurRadius = 11f,
                ),
            ),
        )
    }
}

/**
 * Clean 16:9 Continue Watching card aligned with `android-mobile.html`:
 * - Clean edge-to-edge 16:9 still with ZERO dark scrim wash or text overlaid on the image.
 * - Crisp 3dp amber progress bar along bottom edge + 48dp touch target quick-play button.
 * - Two clean lines BELOW the artwork: title + episode/progress subtitle (`已看 XX:XX` / `剩 X 分钟`).
 */
@Composable
fun MobileContinueWatchingCard(
    item: MediaCard,
    onClick: () -> Unit,
    onQuickPlay: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val progressFrac = when {
        item.playedPercentage != null && item.playedPercentage!! > 0.0 ->
            (item.playedPercentage!! / 100.0).toFloat().coerceIn(0.02f, 0.99f)
        item.durationMs != null && item.durationMs!! > 0L && item.resumePositionMs > 0L ->
            (item.resumePositionMs.toFloat() / item.durationMs!!.toFloat()).coerceIn(0.02f, 0.99f)
        else -> 0.05f
    }
    val progressMeta = buildList {
        item.subtitle?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        val dur = item.durationMs
        if (dur != null && dur > 0L && item.resumePositionMs > 0L && dur > item.resumePositionMs) {
            val remMs = dur - item.resumePositionMs
            if (remMs >= 60_000L) {
                add("剩 ${(remMs / 60_000L).coerceAtLeast(1L)} 分钟")
            } else {
                add("已看 ${formatMobileTimeMs(item.resumePositionMs)}")
            }
        } else if (item.resumePositionMs > 0L) {
            add("已看 ${formatMobileTimeMs(item.resumePositionMs)}")
        }
    }.joinToString(" · ")

    Column(
        modifier = modifier
            .width(232.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(14.dp))
                .background(MobileTokens.SurfaceElevated)
                .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(14.dp)),
        ) {
            val imageModel = item.backdropUrl ?: item.posterUrl
            if (!imageModel.isNullOrBlank()) {
                AsyncImage(
                    model = imageModel,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            // 48dp quick-play hit target on bottom-right without darkening the frame
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(48.dp)
                    .clickable(role = Role.Button, onClick = onQuickPlay)
                    .semantics { contentDescription = "继续播放 ${item.title}" },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(Color(0xEBFFFFFF))
                        .border(1.dp, Color(0x33000000), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    MobileVectorIcon(MobileIcon.PLAY, MobileTokens.CtaText, size = 15.dp)
                }
            }

            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(3.dp)
                    .background(Color(0x660A0A0E)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(progressFrac)
                        .background(MobileTokens.AccentGold),
                )
            }
        }

        Spacer(Modifier.height(7.dp))
        Text(
            text = item.title,
            style = MaterialTheme.typography.titleSmall,
            color = MobileTokens.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (progressMeta.isNotEmpty()) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = progressMeta,
                fontSize = 11.5.sp,
                color = MobileTokens.TextMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Material 3 styled toggle switch matching `DESIGN_SYSTEM.md` (`#28B963` track, 48dp touch height).
 */
@Composable
fun MobileToggleSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    interactive: Boolean = true,
) {
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = 56.dp, minHeight = MobileTokens.MinTouchTarget)
            .then(
                if (interactive) {
                    Modifier
                        .clickable(enabled = enabled, role = Role.Switch, onClick = { onCheckedChange(!checked) })
                        .semantics {
                            contentDescription = label
                            stateDescription = when {
                                !enabled -> if (checked) "已开启（只读锁定）" else "已关闭（只读锁定）"
                                checked -> "已开启"
                                else -> "已关闭"
                            }
                        }
                } else {
                    Modifier.clearAndSetSemantics {}
                },
            ),
        contentAlignment = Alignment.CenterEnd,
    ) {
        val alphaFactor = if (enabled) 1f else 0.42f
        val trackColor = (if (checked) MobileTokens.SwitchOn else MobileTokens.SwitchOff).copy(alpha = alphaFactor)
        val borderColor = (if (checked) MobileTokens.SwitchOn else Color(0xFF7C7C8E)).copy(alpha = alphaFactor)
        Box(
            modifier = Modifier
                .width(52.dp)
                .height(32.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(trackColor)
                .border(2.dp, borderColor, RoundedCornerShape(999.dp))
                .padding(horizontal = 4.dp),
            contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
        ) {
            Box(
                modifier = Modifier
                    .size(if (checked) 24.dp else 16.dp)
                    .clip(CircleShape)
                    .background(if (checked) Color.White else Color(0xFF9E9EB0)),
                contentAlignment = Alignment.Center,
            ) {
                if (checked) {
                    MobileVectorIcon(MobileIcon.CHECK, MobileTokens.SwitchThumbCheck, size = 12.dp)
                }
            }
        }
    }
}

@Composable
fun MobilePrimaryCtaButton(
    text: String,
    icon: MobileIcon? = null,
    onClick: () -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val bgColor = if (enabled) MobileTokens.CtaFill else Color(0x14FFFFFF)
    val fgColor = if (enabled) MobileTokens.CtaText else Color(0xB3F4F4F8)
    Row(
        modifier = modifier
            .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
            .clip(RoundedCornerShape(999.dp))
            .background(bgColor)
            .then(
                if (!enabled) {
                    Modifier.border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(999.dp))
                } else {
                    Modifier
                },
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            MobileVectorIcon(icon, fgColor, size = 17.dp)
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text = text,
            color = fgColor,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun MobileTonalButton(
    text: String,
    icon: MobileIcon? = null,
    onClick: () -> Unit,
    activeColor: Color? = null,
    activeBg: Color? = null,
    activeBorder: Color? = null,
    enabled: Boolean = true,
    horizontalPadding: Dp = 14.dp,
    iconSpacing: Dp = 6.dp,
    role: Role? = Role.Button,
    modifier: Modifier = Modifier,
) {
    val bg = if (enabled) (activeBg ?: Color(0x1CFFFFFF)) else Color(0x0DF4F4F8)
    val border = if (enabled) (activeBorder ?: MobileTokens.Hairline) else Color(0x1CFFFFFF)
    // Disabled tonal/blocking buttons maintain >= 5.1:1 WCAG contrast on obsidian sheet surfaces (#1D1E23)
    val fg = if (enabled) (activeColor ?: MobileTokens.TextPrimary) else Color(0xA6F4F4F8)
    Row(
        modifier = modifier
            .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(999.dp))
            .clickable(enabled = enabled, role = role, onClick = onClick)
            .padding(horizontal = horizontalPadding, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            MobileVectorIcon(icon, fg, size = 16.dp)
            Spacer(Modifier.width(iconSpacing))
        }
        Text(
            text = text,
            color = fg,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun MobileCircleIconButton(
    icon: MobileIcon,
    contentDescription: String,
    onClick: () -> Unit,
    tint: Color = MobileTokens.TextPrimary,
    containerColor: Color = Color(0xC70E0E14),
    borderColor: Color = MobileTokens.Hairline,
    size: Dp = 48.dp,
    iconSize: Dp = 20.dp,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(containerColor)
            .border(1.dp, borderColor, CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        MobileVectorIcon(icon = icon, tint = tint, size = iconSize)
    }
}

@Composable
fun MobileSpecPill(
    text: String,
    textColor: Color = MobileTokens.TextPrimary,
    backgroundColor: Color = Color(0xCC0E0E14),
    borderColor: Color = MobileTokens.Hairline,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(backgroundColor)
            .border(1.dp, borderColor, RoundedCornerShape(6.dp))
            .padding(horizontal = 7.dp, vertical = 2.dp),
    ) {
        Text(
            text = text,
            color = textColor,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MobileEmptyState(
    icon: MobileIcon,
    title: String,
    description: String,
    actionText: String? = null,
    onAction: (() -> Unit)? = null,
    secondaryActionText: String? = null,
    secondaryActionIcon: MobileIcon = MobileIcon.DOWNLOAD,
    onSecondaryAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 36.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(54.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(MobileTokens.Surface)
                .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(16.dp)),
            contentAlignment = Alignment.Center,
        ) {
            MobileVectorIcon(icon, MobileTokens.TextSecondary, size = 24.dp)
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MobileTokens.TextPrimary,
        )
        Text(
            text = description,
            style = MaterialTheme.typography.bodyMedium,
            color = MobileTokens.TextSecondary,
        )
        if ((actionText != null && onAction != null) || (secondaryActionText != null && onSecondaryAction != null)) {
            Spacer(Modifier.height(4.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (actionText != null && onAction != null) {
                    MobilePrimaryCtaButton(text = actionText, onClick = onAction)
                }
                if (secondaryActionText != null && onSecondaryAction != null) {
                    MobileTonalButton(
                        text = secondaryActionText,
                        icon = secondaryActionIcon,
                        onClick = onSecondaryAction,
                    )
                }
            }
        }
    }
}

@Composable
fun MobileStaticPosterSkeletonRow(
    count: Int = 3,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        repeat(count) {
            Column(modifier = Modifier.weight(1f)) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(2f / 3f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MobileTokens.SurfaceElevated),
                )
                Spacer(Modifier.height(8.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.76f)
                        .height(12.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(MobileTokens.SurfaceElevated),
                )
            }
        }
    }
}

fun formatMobileTimeMs(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1_000L)
    val h = totalSec / 3_600L
    val m = (totalSec % 3_600L) / 60L
    val s = totalSec % 60L
    return if (h > 0L) {
        String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    } else {
        String.format(Locale.US, "%02d:%02d", m, s)
    }
}

fun formatDurationBadge(durationMs: Long?): String {
    val ms = durationMs ?: return ""
    val mins = (ms / 60_000L).coerceAtLeast(1L)
    val h = mins / 60L
    val m = mins % 60L
    return if (h > 0L) "${h} 小时 ${m} 分" else "${m} 分钟"
}
