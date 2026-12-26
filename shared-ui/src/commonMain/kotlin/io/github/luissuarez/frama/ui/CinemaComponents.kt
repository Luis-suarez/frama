package io.github.luissuarez.frama.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import io.github.luissuarez.frama.domain.MediaCard
import io.github.luissuarez.frama.domain.MediaLibraryView
import io.github.luissuarez.frama.ui.theme.FramaTokens
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val CinemaCardShape = RoundedCornerShape(FramaTokens.CardCorner)
private val CinemaPillShape = RoundedCornerShape(FramaTokens.PillCorner)
private val CinemaBadgeShape = RoundedCornerShape(5.dp)
private val CinemaRatingPillShape = RoundedCornerShape(6.dp)
private val CinemaSubChipShape = RoundedCornerShape(10.dp)
private val UnfocusedCardBorder = Color(0x16FFFFFF)
private val LibraryCardScrimBrush = Brush.verticalGradient(
    colors = listOf(Color(0x20070709), Color(0xE0070709)),
)
private val ContinueCardScrimBrush = Brush.verticalGradient(
    colors = listOf(Color(0x36070709), Color.Transparent, Color(0xEC070709)),
)
private val PosterBottomScrimBrush = Brush.verticalGradient(
    colors = listOf(Color.Transparent, Color(0xB8070709)),
)
private val PosterFallbackBrush = Brush.verticalGradient(
    colors = listOf(Color(0xFF21212B), Color(0xFF111116)),
)

/**
 * High-contrast Apple TV+ / Infuse dual-ring poster focus frame drawn via [drawWithContent].
 * - Draws an inner obsidian separation ring + crisp outer white ring strictly inside card bounds
 *   so HDR bright posters and pitch-black posters both show unmistakable focus in <= 0.2s with
 *   zero layout-box shift, zero dynamic shadow elevation, and zero extra clip overflow.
 */
internal fun Modifier.cinemaDualRingFocusFrame(
    focused: Boolean,
    cornerRadius: Dp = FramaTokens.CardCorner,
    unfocusedBorderColor: Color = UnfocusedCardBorder,
): Modifier = drawWithContent {
    drawContent()
    drawCinemaDualRingFocusFrame(
        focused = focused,
        cornerRadius = cornerRadius,
        unfocusedBorderColor = unfocusedBorderColor,
    )
}

/**
 * Deferred draw-phase overload of [cinemaDualRingFocusFrame] that reads [focusedState] strictly
 * inside `drawWithContent` so moving TV D-pad focus across poster walls triggers ZERO recomposition.
 */
internal fun Modifier.cinemaDualRingFocusFrame(
    focusedState: State<Boolean>,
    cornerRadius: Dp = FramaTokens.CardCorner,
    unfocusedBorderColor: Color = UnfocusedCardBorder,
): Modifier = drawWithContent {
    drawContent()
    drawCinemaDualRingFocusFrame(
        focused = focusedState.value,
        cornerRadius = cornerRadius,
        unfocusedBorderColor = unfocusedBorderColor,
    )
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawCinemaDualRingFocusFrame(
    focused: Boolean,
    cornerRadius: Dp,
    unfocusedBorderColor: Color,
) {
    val cornerPx = cornerRadius.toPx()
    if (focused) {
        val outerWidth = 2.2.dp.toPx()
        val innerWidth = 1.4.dp.toPx()
        val innerInset = outerWidth + innerWidth * 0.5f
        val innerRadius = (cornerPx - outerWidth * 0.8f).coerceAtLeast(2f)
        drawRoundRect(
            color = FramaTokens.FocusInnerGap,
            topLeft = Offset(innerInset, innerInset),
            size = Size(size.width - innerInset * 2f, size.height - innerInset * 2f),
            cornerRadius = CornerRadius(innerRadius, innerRadius),
            style = Stroke(width = innerWidth),
        )
        val outerInset = outerWidth * 0.5f
        drawRoundRect(
            color = FramaTokens.FocusOuterRing,
            topLeft = Offset(outerInset, outerInset),
            size = Size(size.width - outerWidth, size.height - outerWidth),
            cornerRadius = CornerRadius(cornerPx, cornerPx),
            style = Stroke(width = outerWidth),
        )
    } else if (unfocusedBorderColor != Color.Transparent) {
        val w = 0.9.dp.toPx()
        val inset = w * 0.5f
        drawRoundRect(
            color = unfocusedBorderColor,
            topLeft = Offset(inset, inset),
            size = Size(size.width - w, size.height - w),
            cornerRadius = CornerRadius(cornerPx, cornerPx),
            style = Stroke(width = w),
        )
    }
}

fun formatDurationMs(ms: Long): String {
    val totalSecs = (ms.coerceAtLeast(0L) / 1000L)
    val hours = totalSecs / 3600L
    val mins = (totalSecs % 3600L) / 60L
    val secs = totalSecs % 60L
    fun pad(v: Long) = if (v < 10) "0$v" else "$v"
    return if (hours > 0) "$hours:${pad(mins)}:${pad(secs)}" else "${pad(mins)}:${pad(secs)}"
}

fun formatRating(rating: Float): String {
    val tenths = (rating * 10f).roundToInt().coerceAtLeast(0)
    return "${tenths / 10}.${tenths % 10}"
}

fun localizeCollectionType(raw: String?): String = when (raw?.trim()?.lowercase()) {
    "movies" -> "电影"
    "tvshows" -> "剧集"
    "boxsets" -> "合集"
    "music" -> "音乐"
    "homevideos" -> "视频"
    else -> "媒体库"
}

fun localizeItemType(raw: String?): String = when (raw?.trim()?.lowercase()) {
    "movie" -> "电影"
    "series" -> "剧集"
    "episode" -> "单集"
    "boxset" -> "合集"
    else -> ""
}

@Composable
fun CinemaBadge(
    text: String,
    accent: Boolean = false,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(CinemaBadgeShape)
            .background(if (accent) Color(0x9614110A) else Color(0x880A0A0E))
            .border(
                width = 0.75.dp,
                color = if (accent) Color(0x52F5C542) else Color(0x2EFFFFFF),
                shape = CinemaBadgeShape,
            )
            .padding(horizontal = 7.dp, vertical = 2.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = if (accent) FramaTokens.AccentGold else FramaTokens.TextPrimary.copy(alpha = 0.94f),
            maxLines = 1,
        )
    }
}

/**
 * Crisp top-right frosted amber rating badge overlaid on posters & continue-watching artwork.
 * Maintains 3-meter legibility over both bright HDR frames and dark scenes without cluttering text rows.
 */
@Composable
fun PosterRatingBadge(
    rating: Float,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(CinemaRatingPillShape)
            .background(Color(0xC808080C))
            .border(0.75.dp, Color(0x70F5C542), CinemaRatingPillShape)
            .padding(horizontal = 5.5.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.5.dp),
    ) {
        FramaVectorIcon(
            kind = FramaIconKind.STAR_FILLED,
            tint = FramaTokens.AccentGold,
            size = 9.5.dp,
        )
        Text(
            text = formatRating(rating),
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 11.sp,
                lineHeight = 14.sp,
                fontWeight = FontWeight.Bold,
            ),
            color = FramaTokens.AccentGold,
            maxLines = 1,
        )
    }
}

/**
 * Apple TV+ / Infuse style pill CTA button honoring the single-white-focus 10-foot rule:
 * - Unfocused primary uses translucent frosted glass + crisp hairline so it never mimics a focused white pill.
 * - Focused state uniquely flips to pure solid white with obsidian ink and subtle scale elevation.
 */
@Composable
fun CinemaActionButton(
    text: String,
    primary: Boolean = true,
    enabled: Boolean = true,
    icon: FramaIconKind? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val scaleState = animateFloatAsState(
        targetValue = if (focused) FramaTokens.PosterFocusScale else 1.0f,
        animationSpec = tween(durationMillis = 100),
        label = "btnScale",
    )
    val bg = when {
        !enabled -> Color(0x14FFFFFF)
        focused -> FramaTokens.FocusFill
        primary -> Color(0x2BFFFFFF)
        else -> Color(0x16FFFFFF)
    }
    val fg = when {
        !enabled -> FramaTokens.TextMuted
        focused -> FramaTokens.OnFocusFill
        else -> FramaTokens.TextPrimary
    }
    val borderColor = when {
        !enabled && focused -> Color(0x52FFFFFF)
        !enabled -> Color.Transparent
        focused -> Color.Transparent
        primary -> Color(0x52FFFFFF)
        else -> Color(0x20FFFFFF)
    }

    Row(
        modifier = modifier
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
            .clip(CinemaPillShape)
            .background(bg)
            .border(1.dp, borderColor, CinemaPillShape)
            .onFocusChanged { focused = it.isFocused || it.hasFocus }
            .clickable(enabled = true, onClick = { if (enabled) onClick() })
            .padding(horizontal = 17.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (icon != null) {
            FramaVectorIcon(kind = icon, tint = fg, size = 14.5.dp)
        }
        Text(
            text = text,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = fg,
            maxLines = 1,
        )
    }
}

/**
 * Clean translucent pill chip for filters, sorting, server types, tracks, seasons, and settings selectors.
 * Keeps border slot width & FontWeight constant across focus states to avoid layout jitter on TV.
 */
@Composable
fun CinemaFocusableChip(
    title: String,
    subtitle: String? = null,
    icon: FramaIconKind? = null,
    iconAccent: Color? = null,
    selected: Boolean = false,
    compact: Boolean = false,
    onClick: () -> Unit,
    onFocused: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val scaleState = animateFloatAsState(
        targetValue = if (focused) FramaTokens.PosterFocusScale else 1.0f,
        animationSpec = tween(durationMillis = 100),
        label = "chipScale",
    )
    val hasSubtitle = !subtitle.isNullOrBlank()
    val shape = if (hasSubtitle) CinemaSubChipShape else CinemaPillShape
    val bg = when {
        focused -> FramaTokens.FocusFill
        selected -> Color(0x2BFFFFFF)
        else -> Color(0x14FFFFFF)
    }
    val titleColor = when {
        focused -> FramaTokens.OnFocusFill
        selected -> FramaTokens.TextPrimary
        else -> FramaTokens.TextPrimary.copy(alpha = 0.84f)
    }
    val iconColor = when {
        focused -> iconAccent ?: FramaTokens.OnFocusFill
        iconAccent != null -> iconAccent
        else -> titleColor
    }
    val subColor = when {
        focused -> FramaTokens.OnFocusFill.copy(alpha = 0.72f)
        selected -> FramaTokens.AccentGold
        else -> FramaTokens.TextSecondary
    }
    val borderColor = when {
        focused -> Color.Transparent
        selected && iconAccent != null -> iconAccent.copy(alpha = 0.65f)
        selected -> Color(0x48FFFFFF)
        else -> Color(0x14FFFFFF)
    }

    Row(
        modifier = modifier
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
            .clip(shape)
            .background(bg)
            .border(1.dp, borderColor, shape)
            .onFocusChanged {
                focused = it.isFocused || it.hasFocus
                if (focused) onFocused()
            }
            .clickable(onClick = onClick)
            .padding(
                horizontal = if (compact) 11.dp else 13.dp,
                vertical = when {
                    hasSubtitle -> 7.dp
                    compact -> 5.dp
                    else -> 6.dp
                },
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (icon != null) {
            FramaVectorIcon(kind = icon, tint = iconColor, size = if (compact) 13.dp else 14.dp)
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = if (compact) {
                    MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium)
                } else {
                    MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium)
                },
                color = titleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (hasSubtitle) {
                Text(
                    text = subtitle.orEmpty(),
                    style = MaterialTheme.typography.labelMedium,
                    color = subColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private val ToggleTrackOnColor = Color(0xFF28B963)
private val ToggleTrackOffUnfocusedColor = Color(0x36FFFFFF)
private val ToggleTrackOffFocusedColor = Color(0xFF3E3E48)
private val ToggleThumbOffColor = Color(0xFFE4E4EC)

/**
 * 10-foot Apple TV style left-off / right-on toggle switch.
 * - Strictly click / DPAD_CENTER only: never intercepts DPAD_LEFT or DPAD_RIGHT so directional
 *   navigation back to the left settings sidebar remains predictable and accidental-toggle free.
 * - Follows single-white-focus convention (solid white pill surround when focused) without
 *   stacking redundant `.focusable()` after `.clickable()`.
 */
@Composable
fun CinemaToggleSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val scaleState = animateFloatAsState(
        targetValue = if (focused) FramaTokens.PosterFocusScale else 1.0f,
        animationSpec = tween(durationMillis = 100),
        label = "toggleScale",
    )
    val thumbProgress = animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = tween(durationMillis = 140),
        label = "toggleThumb",
    )

    val outerBg = if (focused) FramaTokens.FocusFill else Color(0x12FFFFFF)
    val outerBorder = if (focused) Color.Transparent else Color(0x20FFFFFF)
    val labelColor = when {
        focused -> FramaTokens.OnFocusFill
        checked -> FramaTokens.TextPrimary
        else -> FramaTokens.TextSecondary
    }
    val trackColor = when {
        checked -> ToggleTrackOnColor
        focused -> ToggleTrackOffFocusedColor
        else -> ToggleTrackOffUnfocusedColor
    }
    val trackBorder = if (!checked && !focused) Color(0x28FFFFFF) else Color.Transparent
    val thumbColor = if (checked || focused) Color.White else ToggleThumbOffColor

    Row(
        modifier = modifier
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
            .clip(CinemaPillShape)
            .background(outerBg)
            .border(1.dp, outerBorder, CinemaPillShape)
            .onFocusChanged { focused = it.isFocused || it.hasFocus }
            .clickable(onClick = { onCheckedChange(!checked) })
            .padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = if (checked) "开" else "关",
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium),
            color = labelColor,
            maxLines = 1,
        )
        Box(
            modifier = Modifier
                .width(44.dp)
                .height(24.dp)
                .clip(CinemaPillShape)
                .background(trackColor)
                .border(0.75.dp, trackBorder, CinemaPillShape)
                .padding(3.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                modifier = Modifier
                    .size(18.dp)
                    .graphicsLayer {
                        translationX = 20.dp.toPx() * thumbProgress.value
                    }
                    .clip(CinemaPillShape)
                    .background(thumbColor),
            )
        }
    }
}

@Composable
fun CinemaLibraryCard(
    view: MediaLibraryView,
    onClick: () -> Unit,
    onFocused: () -> Unit = {},
    fillWidth: Boolean = false,
    cardHeight: Dp = FramaTokens.LibraryCardHeight,
    focusRequester: FocusRequester? = null,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val scaleState = animateFloatAsState(
        targetValue = if (focused) FramaTokens.PosterFocusScale else 1.0f,
        animationSpec = tween(durationMillis = 100),
        label = "libScale",
    )
    val sizeMod = if (fillWidth) {
        modifier.fillMaxWidth().height(cardHeight)
    } else {
        modifier.width(FramaTokens.LibraryCardWidth).height(cardHeight)
    }
    val watermarkIcon = when (view.collectionType?.trim()?.lowercase()) {
        "tvshows" -> FramaIconKind.EPISODES
        "movies" -> FramaIconKind.PLAY
        else -> FramaIconKind.LIBRARY
    }

    Box(
        modifier = sizeMod
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
            .cinemaDualRingFocusFrame(focused = focused)
            .clip(CinemaCardShape)
            .background(FramaTokens.SurfaceElevated)
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .onFocusChanged {
                focused = it.isFocused || it.hasFocus
                if (focused) onFocused()
            }
            .clickable(onClick = onClick),
    ) {
        if (!view.posterUrl.isNullOrBlank()) {
            AsyncImage(
                model = view.posterUrl,
                contentDescription = view.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(LibraryCardScrimBrush),
        )
        // Subtle cinema category watermark in top-right adds rich depth even without cover art.
        FramaVectorIcon(
            kind = watermarkIcon,
            tint = if (focused) FramaTokens.AccentGold.copy(alpha = 0.24f) else Color(0x20FFFFFF),
            size = 32.dp,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(12.dp),
        )
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(horizontal = 13.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = view.name,
                style = MaterialTheme.typography.titleLarge,
                color = FramaTokens.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = localizeCollectionType(view.collectionType),
                style = MaterialTheme.typography.labelMedium,
                color = if (focused) FramaTokens.AccentGold else FramaTokens.TextSecondary,
                maxLines = 1,
            )
        }
    }
}

@Composable
fun CinemaContinueCard(
    card: MediaCard,
    onClick: () -> Unit,
    onFocused: () -> Unit = {},
    onPlayKey: (() -> Unit)? = null,
    showMetaSubline: Boolean = true,
    focusRequester: FocusRequester? = null,
    modifier: Modifier = Modifier,
) {
    val focusedState = remember { mutableStateOf(false) }
    val scaleAnim = remember { Animatable(1.0f) }
    val scope = rememberCoroutineScope()
    var backdropFailed by remember(card.id, card.backdropUrl) { mutableStateOf(false) }
    val imageUrl = if (!backdropFailed && !card.backdropUrl.isNullOrBlank()) {
        card.backdropUrl
    } else {
        card.posterUrl
    }
    val progress = computeProgressFraction(card.playedPercentage, card.resumePositionMs, card.durationMs)

    Column(
        modifier = modifier.width(FramaTokens.ContinueCardWidth),
        verticalArrangement = Arrangement.spacedBy(FramaTokens.PosterTitleGap),
    ) {
        Box(
            modifier = Modifier
                .width(FramaTokens.ContinueCardWidth)
                .height(FramaTokens.ContinueCardHeight)
                .graphicsLayer {
                    val s = scaleAnim.value
                    scaleX = s
                    scaleY = s
                    shape = CinemaCardShape
                    clip = true
                }
                .cinemaDualRingFocusFrame(focusedState = focusedState)
                .background(FramaTokens.SurfaceElevated)
                .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
                .then(
                    if (onPlayKey != null) {
                        Modifier.onPreviewKeyEvent { ev ->
                            if (ev.type == KeyEventType.KeyDown &&
                                (ev.key == Key.MediaPlay || ev.key == Key.MediaPlayPause)
                            ) {
                                onPlayKey()
                                true
                            } else {
                                false
                            }
                        }
                    } else {
                        Modifier
                    },
                )
                .onFocusChanged { state ->
                    val nowFocused = state.isFocused || state.hasFocus
                    if (focusedState.value != nowFocused) {
                        focusedState.value = nowFocused
                        scope.launch {
                            scaleAnim.animateTo(
                                targetValue = if (nowFocused) FramaTokens.PosterFocusScale else 1.0f,
                                animationSpec = tween(durationMillis = 70),
                            )
                        }
                    }
                    if (nowFocused) onFocused()
                }
                .clickable(onClick = onClick),
        ) {
            if (!imageUrl.isNullOrBlank()) {
                AsyncImage(
                    model = imageUrl,
                    contentDescription = card.title,
                    contentScale = ContentScale.Crop,
                    onError = {
                        if (!backdropFailed && !card.backdropUrl.isNullOrBlank() && !card.posterUrl.isNullOrBlank()) {
                            backdropFailed = true
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(ContinueCardScrimBrush),
            )
            card.rating?.takeIf { it > 0f }?.let { r ->
                PosterRatingBadge(
                    rating = r,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp),
                )
            }
            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                if (card.resumePositionMs > 0L) {
                    val cardDur = card.durationMs
                    val resumeText = if (cardDur != null && cardDur > 0L) {
                        val remainingMs = (cardDur - card.resumePositionMs).coerceAtLeast(0L)
                        val remainingMin = ((remainingMs + 30_000L) / 60_000L).coerceAtLeast(1L)
                        "剩余约 $remainingMin 分钟 · ${formatDurationMs(card.resumePositionMs)}"
                    } else {
                        "已看至 ${formatDurationMs(card.resumePositionMs)}"
                    }
                    Text(
                        text = resumeText,
                        style = MaterialTheme.typography.labelMedium,
                        color = FramaTokens.TextPrimary.copy(alpha = 0.92f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (progress > 0f) {
                    ProgressBarTrack(progress = progress, height = 3.5.dp)
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(1.5.dp)) {
            val primaryTitle = if (!card.subtitle.isNullOrBlank()) {
                "${card.subtitle} · ${card.title}"
            } else {
                card.title
            }
            Text(
                text = primaryTitle,
                style = MaterialTheme.typography.bodyLarge,
                color = FramaTokens.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.graphicsLayer {
                    alpha = if (focusedState.value) 1.0f else 0.84f
                },
            )
            if (showMetaSubline) {
                PosterMetaSubline(
                    year = card.year,
                    typeLabel = localizeItemType(card.itemType),
                    focusedState = focusedState,
                )
            }
        }
    }
}

/**
 * Cinema 3.0 Vertical Poster Card (strict 2:3 ratio).
 * - Deferred draw/layer-phase focus state (`focusedState` + single `graphicsLayer` clip/scale)
 *   eliminates full-card recomposition on 32-bit Android TVs during rapid 6-column D-pad movement.
 * - Supports `showMetaSubline = false` for minimalist 6-column poster walls (where focused metadata lives in the header).
 */
@Composable
fun CinemaPosterCard(
    card: MediaCard,
    onClick: () -> Unit,
    onFocused: () -> Unit = {},
    cardWidth: Dp = FramaTokens.HomePosterWidth,
    cardHeight: Dp = FramaTokens.HomePosterHeight,
    fillWidth: Boolean = false,
    showMetaSubline: Boolean = true,
    focusRequester: FocusRequester? = null,
    modifier: Modifier = Modifier,
) {
    val focusedState = remember { mutableStateOf(false) }
    val scaleAnim = remember { Animatable(1.0f) }
    val scope = rememberCoroutineScope()
    val progress = computeProgressFraction(card.playedPercentage, card.resumePositionMs, card.durationMs)
    val containerMod = if (fillWidth) modifier.fillMaxWidth() else modifier.width(cardWidth)
    val imageBoxMod = if (fillWidth) {
        Modifier.fillMaxWidth().aspectRatio(2f / 3f)
    } else {
        Modifier.width(cardWidth).height(cardHeight)
    }

    Column(
        modifier = containerMod,
        verticalArrangement = Arrangement.spacedBy(FramaTokens.PosterTitleGap),
    ) {
        Box(
            modifier = imageBoxMod
                .graphicsLayer {
                    val s = scaleAnim.value
                    scaleX = s
                    scaleY = s
                    shape = CinemaCardShape
                    clip = true
                }
                .cinemaDualRingFocusFrame(focusedState = focusedState)
                .background(FramaTokens.SurfaceElevated)
                .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
                .onFocusChanged { state ->
                    val nowFocused = state.isFocused || state.hasFocus
                    if (focusedState.value != nowFocused) {
                        focusedState.value = nowFocused
                        scope.launch {
                            scaleAnim.animateTo(
                                targetValue = if (nowFocused) FramaTokens.PosterFocusScale else 1.0f,
                                animationSpec = tween(durationMillis = 70),
                            )
                        }
                    }
                    if (nowFocused) onFocused()
                }
                .clickable(onClick = onClick),
        ) {
            if (!card.posterUrl.isNullOrBlank()) {
                AsyncImage(
                    model = card.posterUrl,
                    contentDescription = card.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(PosterFallbackBrush)
                        .padding(10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = card.title,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            card.rating?.takeIf { it > 0f }?.let { r ->
                PosterRatingBadge(
                    rating = r,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp),
                )
            }

            if (progress > 0f) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(22.dp)
                        .background(PosterBottomScrimBrush),
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 7.dp, vertical = 6.dp),
                ) {
                    ProgressBarTrack(progress = progress, height = 3.dp)
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(1.5.dp)) {
            Text(
                text = card.title,
                style = MaterialTheme.typography.bodyLarge,
                color = FramaTokens.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.graphicsLayer {
                    alpha = if (focusedState.value) 1.0f else 0.86f
                },
            )
            if (showMetaSubline) {
                PosterMetaSubline(
                    year = card.year,
                    typeLabel = card.subtitle?.takeIf { it.isNotBlank() } ?: localizeItemType(card.itemType),
                    focusedState = focusedState,
                )
            }
        }
    }
}

/**
 * Clean single-line metadata row directly beneath every poster title:
 * e.g. `2024 · 电影`, pairing with the crisp top-right amber rating badge for effortless 3-meter scanning.
 */
@Composable
private fun PosterMetaSubline(
    year: Int?,
    typeLabel: String,
    focusedState: State<Boolean>,
) {
    val hasYear = year != null && year > 0
    val cleanType = typeLabel.trim()
    val text = when {
        hasYear && cleanType.isNotEmpty() -> "$year · $cleanType"
        hasYear -> year.toString()
        cleanType.isNotEmpty() -> cleanType
        else -> " "
    }
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Normal),
        color = if (hasYear) FramaTokens.TextPrimary else FramaTokens.TextMuted,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.graphicsLayer {
            alpha = if (!hasYear) 1.0f else if (focusedState.value) 0.80f else 0.56f
        },
    )
}

@Composable
fun ProgressBarTrack(
    progress: Float,
    bufferedProgress: Float = 0f,
    height: Dp = 4.dp,
    modifier: Modifier = Modifier,
) {
    val clamped = progress.coerceIn(0f, 1f)
    val clampedBuf = bufferedProgress.coerceIn(0f, 1f)
    val shape = RoundedCornerShape(999.dp)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(shape)
            .background(Color(0x38FFFFFF)),
    ) {
        if (clampedBuf > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(clampedBuf)
                    .height(height)
                    .background(Color(0x52FFFFFF)),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth(clamped)
                .height(height)
                .background(FramaTokens.AccentGold),
        )
    }
}

fun computeProgressFraction(
    playedPercentage: Double?,
    resumePositionMs: Long,
    durationMs: Long?,
): Float {
    if (playedPercentage != null && playedPercentage > 0.0) {
        return (playedPercentage / 100.0).toFloat().coerceIn(0f, 1f)
    }
    if (resumePositionMs > 0L && durationMs != null && durationMs > 0L) {
        return (resumePositionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    }
    return 0f
}

/**
 * Crisp high-contrast scannable QR Code canvas with mandatory 4-module white quiet zone.
 */
@Composable
fun QrCodeCanvas(
    payload: String,
    size: Dp = 200.dp,
    modifier: Modifier = Modifier,
) {
    val matrix = remember(payload) { QrCodeMatrix.encode(payload) }
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(Color.White)
            .padding(14.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (matrix != null) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val cell = this.size.minDimension / matrix.size.toFloat()
                for (y in 0 until matrix.size) {
                    for (x in 0 until matrix.size) {
                        if (matrix.isDark(x, y)) {
                            drawRect(
                                color = Color.Black,
                                topLeft = Offset(x * cell, y * cell),
                                size = Size(cell + 0.5f, cell + 0.5f),
                            )
                        }
                    }
                }
            }
        } else {
            Text("链接过长", color = Color.Black, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/**
 * Lightweight static cinema skeleton loader matching Cinema 3.0 Home 54/46 stage.
 * Strictly zero infinite animations to protect 3GB 32-bit Sony TV main thread during cold start.
 */
@Composable
fun HomeCinemaSkeleton(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(
                start = FramaTokens.OverscanHorizontal,
                top = FramaTokens.TopBarInset + 22.dp,
                end = FramaTokens.OverscanHorizontal,
                bottom = FramaTokens.OverscanVertical,
            ),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                modifier = Modifier
                    .width(96.dp)
                    .height(14.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(FramaTokens.SurfaceElevated),
            )
            Box(
                modifier = Modifier
                    .width(310.dp)
                    .height(30.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(FramaTokens.SurfaceElevated),
            )
            Box(
                modifier = Modifier
                    .width(220.dp)
                    .height(14.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(FramaTokens.Surface),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(
                modifier = Modifier
                    .width(120.dp)
                    .height(14.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(FramaTokens.SurfaceElevated),
            )
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                contentPadding = PaddingValues(vertical = 4.dp),
            ) {
                items(4) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(
                            modifier = Modifier
                                .width(FramaTokens.ContinueCardWidth)
                                .height(FramaTokens.ContinueCardHeight)
                                .clip(CinemaCardShape)
                                .background(FramaTokens.Surface),
                        )
                        Box(
                            modifier = Modifier
                                .width(140.dp)
                                .height(13.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(FramaTokens.Surface),
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun PosterGridSkeleton(
    columns: Int = FramaTokens.LibraryGridColumns,
    columnGap: Dp = FramaTokens.LibraryGridColumnGap,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = FramaTokens.OverscanHorizontal, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(FramaTokens.LibraryGridRowGap),
    ) {
        repeat(2) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(columnGap),
            ) {
                repeat(columns) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(FramaTokens.PosterTitleGap),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(2f / 3f)
                                .clip(CinemaCardShape)
                                .background(FramaTokens.Surface),
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(0.72f)
                                .height(13.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(FramaTokens.Surface),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Static zero-animation skeleton matching the full-bleed widescreen Detail screen layout.
 */
@Composable
fun DetailCinemaSkeleton(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(
                start = FramaTokens.OverscanHorizontal,
                top = FramaTokens.OverscanVertical + 36.dp,
                end = FramaTokens.OverscanHorizontal,
                bottom = FramaTokens.OverscanVertical,
            ),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            Column(
                modifier = Modifier.width(520.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .width(340.dp)
                        .height(32.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(FramaTokens.SurfaceElevated),
                )
                Box(
                    modifier = Modifier
                        .width(240.dp)
                        .height(16.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(FramaTokens.Surface),
                )
                Spacer(Modifier.height(2.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(14.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(FramaTokens.Surface),
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.84f)
                        .height(14.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(FramaTokens.Surface),
                )
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(
                        modifier = Modifier
                            .width(126.dp)
                            .height(38.dp)
                            .clip(CinemaPillShape)
                            .background(FramaTokens.SurfaceElevated),
                    )
                    Box(
                        modifier = Modifier
                            .width(104.dp)
                            .height(38.dp)
                            .clip(CinemaPillShape)
                            .background(FramaTokens.Surface),
                    )
                    Box(
                        modifier = Modifier
                            .width(96.dp)
                            .height(38.dp)
                            .clip(CinemaPillShape)
                            .background(FramaTokens.Surface),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .width(156.dp)
                    .height(234.dp)
                    .clip(CinemaCardShape)
                    .background(FramaTokens.Surface),
            )
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            items(4) {
                Box(
                    modifier = Modifier
                        .width(196.dp)
                        .height(110.dp)
                        .clip(CinemaCardShape)
                        .background(FramaTokens.Surface),
                )
            }
        }
    }
}

/**
 * Non-blocking bottom-right success feedback pill (2.5s auto-dismiss).
 * Errors MUST stay inline inside their owning card — never routed into this toast.
 */
@Composable
fun CinemaSuccessToast(
    message: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(CinemaPillShape)
            .background(FramaTokens.SurfaceOverlay)
            .border(1.dp, FramaTokens.Success.copy(alpha = 0.42f), CinemaPillShape)
            .padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FramaVectorIcon(
            kind = FramaIconKind.CHECK,
            tint = FramaTokens.Success,
            size = 14.dp,
        )
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            color = FramaTokens.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Android TV D-pad escape helper for single-line [androidx.compose.material3.OutlinedTextField]s.
 * Compose Material3 text fields consume DPAD_UP/DPAD_DOWN by default even when `singleLine = true`,
 * trapping TV remote users inside the input field. Intercepting Up/Down (and boundary Left/Right)
 * ensures crisp, deterministic remote-control traversal across form rows.
 */
internal fun Modifier.tvSingleLineDpadNavigation(
    focusManager: FocusManager,
    upTarget: FocusRequester? = null,
    downTarget: FocusRequester? = null,
    leftTarget: FocusRequester? = null,
    rightTarget: FocusRequester? = null,
    allowLeftEscape: Boolean = false,
    allowRightEscape: Boolean = false,
    onEscape: (() -> Unit)? = null,
): Modifier = onPreviewKeyEvent { ev ->
    if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
    when (ev.key) {
        Key.DirectionUp -> {
            onEscape?.invoke()
            if (upTarget != null) {
                runCatching { upTarget.requestFocus() }.isSuccess
            } else {
                focusManager.moveFocus(FocusDirection.Up)
            }
        }
        Key.DirectionDown -> {
            onEscape?.invoke()
            if (downTarget != null) {
                runCatching { downTarget.requestFocus() }.isSuccess
            } else {
                focusManager.moveFocus(FocusDirection.Down)
            }
        }
        Key.DirectionLeft -> if (allowLeftEscape) {
            onEscape?.invoke()
            if (leftTarget != null) {
                runCatching { leftTarget.requestFocus() }.isSuccess
            } else {
                focusManager.moveFocus(FocusDirection.Left)
            }
        } else {
            false
        }
        Key.DirectionRight -> if (allowRightEscape) {
            onEscape?.invoke()
            if (rightTarget != null) {
                runCatching { rightTarget.requestFocus() }.isSuccess
            } else {
                focusManager.moveFocus(FocusDirection.Right)
            }
        } else {
            false
        }
        else -> false
    }
}

/**
 * Click-to-edit Android TV D-pad guard for [androidx.compose.material3.OutlinedTextField].
 *
 * When `editing == false` (caller sets `readOnly = true`), traversing past the field with TV
 * remote arrow keys will NEVER trigger Android TV's automatic half-screen IME popup (observed on
 * Sony BRAVIA Android 10), and all four directions escape cleanly. Pressing Center/Enter activates
 * editing and shows the IME; Back/Escape, losing focus, or Up/Down escape exits editing cleanly.
 */
internal fun Modifier.tvConfirmToEditTextField(
    focusManager: FocusManager,
    editing: Boolean,
    textEmpty: Boolean,
    onEditingChanged: (Boolean) -> Unit,
    upTarget: FocusRequester? = null,
    downTarget: FocusRequester? = null,
    leftTarget: FocusRequester? = null,
    rightTarget: FocusRequester? = null,
    allowLeftEscapeWhenEditing: Boolean = textEmpty,
    allowRightEscapeWhenEditing: Boolean = textEmpty,
    onShowKeyboard: (() -> Unit)? = null,
    onHideKeyboard: (() -> Unit)? = null,
): Modifier = this
    .onFocusChanged { st ->
        if (!st.isFocused && editing) {
            onEditingChanged(false)
            onHideKeyboard?.invoke()
        }
    }
    .onPreviewKeyEvent { ev ->
        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        when (ev.key) {
            Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                if (!editing) {
                    onEditingChanged(true)
                    onShowKeyboard?.invoke()
                    true
                } else {
                    // Android TV IME consumes BACK to close itself without notifying Compose;
                    // re-invoking show() on Center guarantees the user can reopen the keyboard.
                    onShowKeyboard?.invoke()
                    false
                }
            }
            Key.Back, Key.Escape -> {
                if (editing) {
                    onEditingChanged(false)
                    onHideKeyboard?.invoke()
                    true
                } else {
                    false
                }
            }
            else -> false
        }
    }
    .tvSingleLineDpadNavigation(
        focusManager = focusManager,
        upTarget = upTarget,
        downTarget = downTarget,
        leftTarget = leftTarget,
        rightTarget = rightTarget,
        allowLeftEscape = !editing || allowLeftEscapeWhenEditing,
        allowRightEscape = !editing || allowRightEscapeWhenEditing,
        onEscape = {
            if (editing) {
                onEditingChanged(false)
            }
            onHideKeyboard?.invoke()
        },
    )
