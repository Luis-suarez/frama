package io.github.luissuarez.frama.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.luissuarez.frama.domain.ServerKind
import io.github.luissuarez.frama.ui.theme.FramaTokens

enum class FramaIconKind {
    HOME,
    LIBRARY,
    SEARCH,
    SETTINGS,
    PLAY,
    PAUSE,
    RESTART,
    STAR_FILLED,
    STAR_OUTLINE,
    CHECK,
    AUDIO,
    SUBTITLE,
    EPISODES,
    SPEED,
    SOURCE,
    BUFFER,
    SKIP_FORWARD,
    SERVER,
    ROUTE,
    REFRESH,
    TRASH,
    PLUS,
    UPDATE,
    SORT,
    FILTER,
    ARROW_UP,
    ARROW_DOWN,
    CHEVRON_DOWN,
    CHEVRON_RIGHT,
    MORE,
    CLOCK,
    SHIELD,
    CLOSE,
    PERSON,
    CALENDAR,
    UNWATCHED,
    SERVER_EMBY,
    SERVER_JELLYFIN,
    SERVER_PLEX,
    SERVER_FNOS,
}

fun serverKindIcon(kind: ServerKind): FramaIconKind = when (kind) {
    ServerKind.EMBY -> FramaIconKind.SERVER_EMBY
    ServerKind.JELLYFIN -> FramaIconKind.SERVER_JELLYFIN
    ServerKind.PLEX -> FramaIconKind.SERVER_PLEX
    ServerKind.FNOS -> FramaIconKind.SERVER_FNOS
}

fun serverKindAccent(kind: ServerKind): Color = when (kind) {
    ServerKind.EMBY -> FramaTokens.ServerEmby
    ServerKind.JELLYFIN -> FramaTokens.ServerJellyfin
    ServerKind.PLEX -> FramaTokens.ServerPlex
    ServerKind.FNOS -> FramaTokens.ServerFnOs
}

/**
 * Compact multi-server identity badge (Emby / Jellyfin / Plex / 飞牛) with subtle brand color tint.
 */
@Composable
fun ServerKindBadge(
    kind: ServerKind,
    compact: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val accent = serverKindAccent(kind)
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(5.dp))
            .background(accent.copy(alpha = 0.18f))
            .padding(
                horizontal = if (compact) 6.dp else 8.dp,
                vertical = if (compact) 2.dp else 3.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FramaVectorIcon(
            kind = serverKindIcon(kind),
            tint = accent,
            size = if (compact) 11.dp else 12.5.dp,
        )
        Text(
            text = if (compact) kind.shortBadge else kind.displayLabel,
            style = if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium,
            color = accent,
            maxLines = 1,
        )
    }
}

/**
 * Pure commonMain crisp vector icon renderer (zero platform drawables, zero missing-glyph boxes).
 * Precision-tuned 24px optical grid (0.078w stroke) for 1080p & 4K 85-inch TV sharpness.
 */
@Composable
fun FramaVectorIcon(
    kind: FramaIconKind,
    tint: Color,
    size: Dp = 16.dp,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = (w * 0.078f).coerceAtLeast(1.45f)
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)

        when (kind) {
            FramaIconKind.HOME -> {
                val p = Path().apply {
                    moveTo(w * 0.15f, h * 0.45f)
                    lineTo(w * 0.50f, h * 0.16f)
                    lineTo(w * 0.85f, h * 0.45f)
                    moveTo(w * 0.25f, h * 0.41f)
                    lineTo(w * 0.25f, h * 0.81f)
                    lineTo(w * 0.75f, h * 0.81f)
                    lineTo(w * 0.75f, h * 0.41f)
                }
                drawPath(p, color = tint, style = stroke)
            }

            FramaIconKind.LIBRARY -> {
                val gap = w * 0.10f
                val cell = (w * 0.70f - gap) / 2f
                val start = w * 0.15f
                val r = CornerRadius(w * 0.09f, w * 0.09f)
                drawRoundRect(tint, Offset(start, start), Size(cell, cell), r, style = stroke)
                drawRoundRect(tint, Offset(start + cell + gap, start), Size(cell, cell), r, style = stroke)
                drawRoundRect(tint, Offset(start, start + cell + gap), Size(cell, cell), r, style = stroke)
                drawRoundRect(tint, Offset(start + cell + gap, start + cell + gap), Size(cell, cell), r, style = stroke)
            }

            FramaIconKind.SEARCH -> {
                drawCircle(
                    color = tint,
                    radius = w * 0.26f,
                    center = Offset(w * 0.44f, h * 0.44f),
                    style = stroke,
                )
                drawLine(
                    color = tint,
                    start = Offset(w * 0.64f, h * 0.64f),
                    end = Offset(w * 0.84f, h * 0.84f),
                    strokeWidth = sw,
                    cap = StrokeCap.Round,
                )
            }

            FramaIconKind.SETTINGS -> {
                drawCircle(tint, radius = w * 0.13f, center = Offset(w * 0.5f, h * 0.5f), style = stroke)
                drawCircle(tint, radius = w * 0.29f, center = Offset(w * 0.5f, h * 0.5f), style = stroke)
                val spokes = listOf(
                    Offset(0.5f, 0.11f) to Offset(0.5f, 0.21f),
                    Offset(0.5f, 0.79f) to Offset(0.5f, 0.89f),
                    Offset(0.11f, 0.5f) to Offset(0.21f, 0.5f),
                    Offset(0.79f, 0.5f) to Offset(0.89f, 0.5f),
                )
                spokes.forEach { (a, b) ->
                    drawLine(tint, Offset(w * a.x, h * a.y), Offset(w * b.x, h * b.y), strokeWidth = sw, cap = StrokeCap.Round)
                }
            }

            FramaIconKind.PLAY -> {
                val p = Path().apply {
                    moveTo(w * 0.28f, h * 0.19f)
                    lineTo(w * 0.81f, h * 0.50f)
                    lineTo(w * 0.28f, h * 0.81f)
                    close()
                }
                drawPath(p, color = tint)
            }

            FramaIconKind.PAUSE -> {
                val barW = w * 0.19f
                val barH = h * 0.62f
                val r = CornerRadius(w * 0.06f, w * 0.06f)
                drawRoundRect(tint, Offset(w * 0.25f, h * 0.19f), Size(barW, barH), r)
                drawRoundRect(tint, Offset(w * 0.56f, h * 0.19f), Size(barW, barH), r)
            }

            FramaIconKind.RESTART -> {
                drawArc(
                    color = tint,
                    startAngle = -50f,
                    sweepAngle = 290f,
                    useCenter = false,
                    topLeft = Offset(w * 0.19f, h * 0.19f),
                    size = Size(w * 0.62f, h * 0.62f),
                    style = stroke,
                )
                val head = Path().apply {
                    moveTo(w * 0.20f, h * 0.20f)
                    lineTo(w * 0.20f, h * 0.41f)
                    lineTo(w * 0.41f, h * 0.41f)
                }
                drawPath(head, color = tint, style = stroke)
            }

            FramaIconKind.STAR_FILLED, FramaIconKind.STAR_OUTLINE -> {
                val p = Path().apply {
                    moveTo(w * 0.50f, h * 0.12f)
                    lineTo(w * 0.61f, h * 0.37f)
                    lineTo(w * 0.88f, h * 0.40f)
                    lineTo(w * 0.68f, h * 0.58f)
                    lineTo(w * 0.74f, h * 0.85f)
                    lineTo(w * 0.50f, h * 0.71f)
                    lineTo(w * 0.26f, h * 0.85f)
                    lineTo(w * 0.32f, h * 0.58f)
                    lineTo(w * 0.12f, h * 0.40f)
                    lineTo(w * 0.39f, h * 0.37f)
                    close()
                }
                if (kind == FramaIconKind.STAR_FILLED) {
                    drawPath(p, color = tint)
                } else {
                    drawPath(p, color = tint, style = stroke)
                }
            }

            FramaIconKind.CHECK -> {
                val p = Path().apply {
                    moveTo(w * 0.19f, h * 0.52f)
                    lineTo(w * 0.41f, h * 0.74f)
                    lineTo(w * 0.83f, h * 0.28f)
                }
                drawPath(p, color = tint, style = stroke)
            }

            FramaIconKind.AUDIO -> {
                val speaker = Path().apply {
                    moveTo(w * 0.16f, h * 0.38f)
                    lineTo(w * 0.34f, h * 0.38f)
                    lineTo(w * 0.54f, h * 0.22f)
                    lineTo(w * 0.54f, h * 0.78f)
                    lineTo(w * 0.34f, h * 0.62f)
                    lineTo(w * 0.16f, h * 0.62f)
                    close()
                }
                drawPath(speaker, color = tint, style = stroke)
                drawArc(tint, -40f, 80f, false, Offset(w * 0.58f, h * 0.31f), Size(w * 0.21f, h * 0.38f), style = stroke)
                drawArc(tint, -45f, 90f, false, Offset(w * 0.66f, h * 0.21f), Size(w * 0.23f, h * 0.58f), style = stroke)
            }

            FramaIconKind.SUBTITLE -> {
                drawRoundRect(
                    tint,
                    Offset(w * 0.13f, h * 0.22f),
                    Size(w * 0.74f, h * 0.56f),
                    CornerRadius(w * 0.10f, w * 0.10f),
                    style = stroke,
                )
                drawLine(tint, Offset(w * 0.27f, h * 0.52f), Offset(w * 0.54f, h * 0.52f), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.64f, h * 0.52f), Offset(w * 0.73f, h * 0.52f), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.27f, h * 0.65f), Offset(w * 0.41f, h * 0.65f), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.51f, h * 0.65f), Offset(w * 0.73f, h * 0.65f), strokeWidth = sw, cap = StrokeCap.Round)
            }

            FramaIconKind.EPISODES -> {
                drawLine(tint, Offset(w * 0.17f, h * 0.29f), Offset(w * 0.83f, h * 0.29f), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.17f, h * 0.50f), Offset(w * 0.83f, h * 0.50f), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.17f, h * 0.71f), Offset(w * 0.62f, h * 0.71f), strokeWidth = sw, cap = StrokeCap.Round)
            }

            FramaIconKind.SPEED -> {
                drawArc(tint, 160f, 220f, false, Offset(w * 0.15f, h * 0.23f), Size(w * 0.70f, h * 0.70f), style = stroke)
                drawLine(tint, Offset(w * 0.50f, h * 0.60f), Offset(w * 0.71f, h * 0.37f), strokeWidth = sw, cap = StrokeCap.Round)
                drawCircle(tint, radius = w * 0.055f, center = Offset(w * 0.50f, h * 0.60f))
            }

            FramaIconKind.SOURCE -> {
                drawRoundRect(
                    tint,
                    Offset(w * 0.13f, h * 0.20f),
                    Size(w * 0.74f, h * 0.54f),
                    CornerRadius(w * 0.08f, w * 0.08f),
                    style = stroke,
                )
                drawLine(tint, Offset(w * 0.34f, h * 0.83f), Offset(w * 0.66f, h * 0.83f), strokeWidth = sw, cap = StrokeCap.Round)
            }

            FramaIconKind.BUFFER -> {
                drawArc(tint, -90f, 250f, false, Offset(w * 0.19f, h * 0.19f), Size(w * 0.62f, h * 0.62f), style = stroke)
                drawCircle(tint, radius = w * 0.075f, center = Offset(w * 0.50f, h * 0.50f))
            }

            FramaIconKind.SKIP_FORWARD -> {
                val t = Path().apply {
                    moveTo(w * 0.18f, h * 0.23f)
                    lineTo(w * 0.63f, h * 0.50f)
                    lineTo(w * 0.18f, h * 0.77f)
                    close()
                }
                drawPath(t, color = tint)
                drawLine(tint, Offset(w * 0.77f, h * 0.23f), Offset(w * 0.77f, h * 0.77f), strokeWidth = sw * 1.15f, cap = StrokeCap.Round)
            }

            FramaIconKind.SERVER -> {
                val r = CornerRadius(w * 0.08f, w * 0.08f)
                drawRoundRect(tint, Offset(w * 0.15f, h * 0.19f), Size(w * 0.70f, h * 0.25f), r, style = stroke)
                drawRoundRect(tint, Offset(w * 0.15f, h * 0.56f), Size(w * 0.70f, h * 0.25f), r, style = stroke)
                drawCircle(tint, radius = w * 0.042f, center = Offset(w * 0.28f, h * 0.315f))
                drawCircle(tint, radius = w * 0.042f, center = Offset(w * 0.28f, h * 0.685f))
            }

            FramaIconKind.ROUTE -> {
                drawCircle(tint, radius = w * 0.095f, center = Offset(w * 0.24f, h * 0.74f), style = stroke)
                drawCircle(tint, radius = w * 0.095f, center = Offset(w * 0.76f, h * 0.26f), style = stroke)
                val p = Path().apply {
                    moveTo(w * 0.34f, h * 0.74f)
                    lineTo(w * 0.54f, h * 0.74f)
                    lineTo(w * 0.54f, h * 0.26f)
                    lineTo(w * 0.66f, h * 0.26f)
                }
                drawPath(p, color = tint, style = stroke)
            }

            FramaIconKind.REFRESH -> {
                drawArc(tint, -30f, 290f, false, Offset(w * 0.19f, h * 0.19f), Size(w * 0.62f, h * 0.62f), style = stroke)
                val arrow = Path().apply {
                    moveTo(w * 0.66f, h * 0.16f)
                    lineTo(w * 0.81f, h * 0.30f)
                    lineTo(w * 0.62f, h * 0.36f)
                }
                drawPath(arrow, color = tint, style = stroke)
            }

            FramaIconKind.TRASH -> {
                drawLine(tint, Offset(w * 0.19f, h * 0.28f), Offset(w * 0.81f, h * 0.28f), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.38f, h * 0.18f), Offset(w * 0.62f, h * 0.18f), strokeWidth = sw, cap = StrokeCap.Round)
                drawRoundRect(
                    tint,
                    Offset(w * 0.27f, h * 0.28f),
                    Size(w * 0.46f, h * 0.55f),
                    CornerRadius(w * 0.06f, w * 0.06f),
                    style = stroke,
                )
            }

            FramaIconKind.PLUS -> {
                drawLine(tint, Offset(w * 0.50f, h * 0.21f), Offset(w * 0.50f, h * 0.79f), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.21f, h * 0.50f), Offset(w * 0.79f, h * 0.50f), strokeWidth = sw, cap = StrokeCap.Round)
            }

            FramaIconKind.UPDATE -> {
                drawLine(tint, Offset(w * 0.50f, h * 0.18f), Offset(w * 0.50f, h * 0.67f), strokeWidth = sw, cap = StrokeCap.Round)
                val head = Path().apply {
                    moveTo(w * 0.31f, h * 0.48f)
                    lineTo(w * 0.50f, h * 0.67f)
                    lineTo(w * 0.69f, h * 0.48f)
                }
                drawPath(head, color = tint, style = stroke)
                drawLine(tint, Offset(w * 0.21f, h * 0.82f), Offset(w * 0.79f, h * 0.82f), strokeWidth = sw, cap = StrokeCap.Round)
            }

            FramaIconKind.SORT -> {
                drawLine(tint, Offset(w * 0.18f, h * 0.30f), Offset(w * 0.82f, h * 0.30f), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.18f, h * 0.52f), Offset(w * 0.64f, h * 0.52f), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.18f, h * 0.74f), Offset(w * 0.44f, h * 0.74f), strokeWidth = sw, cap = StrokeCap.Round)
            }

            FramaIconKind.FILTER -> {
                val funnel = Path().apply {
                    moveTo(w * 0.16f, h * 0.24f)
                    lineTo(w * 0.84f, h * 0.24f)
                    lineTo(w * 0.58f, h * 0.54f)
                    lineTo(w * 0.58f, h * 0.80f)
                    lineTo(w * 0.42f, h * 0.72f)
                    lineTo(w * 0.42f, h * 0.54f)
                    close()
                }
                drawPath(funnel, color = tint, style = stroke)
            }

            FramaIconKind.ARROW_UP -> {
                drawLine(tint, Offset(w * 0.50f, h * 0.78f), Offset(w * 0.50f, h * 0.24f), strokeWidth = sw, cap = StrokeCap.Round)
                val head = Path().apply {
                    moveTo(w * 0.28f, h * 0.44f)
                    lineTo(w * 0.50f, h * 0.22f)
                    lineTo(w * 0.72f, h * 0.44f)
                }
                drawPath(head, color = tint, style = stroke)
            }

            FramaIconKind.ARROW_DOWN -> {
                drawLine(tint, Offset(w * 0.50f, h * 0.22f), Offset(w * 0.50f, h * 0.76f), strokeWidth = sw, cap = StrokeCap.Round)
                val head = Path().apply {
                    moveTo(w * 0.28f, h * 0.56f)
                    lineTo(w * 0.50f, h * 0.78f)
                    lineTo(w * 0.72f, h * 0.56f)
                }
                drawPath(head, color = tint, style = stroke)
            }

            FramaIconKind.CHEVRON_DOWN -> {
                val head = Path().apply {
                    moveTo(w * 0.24f, h * 0.37f)
                    lineTo(w * 0.50f, h * 0.63f)
                    lineTo(w * 0.76f, h * 0.37f)
                }
                drawPath(head, color = tint, style = stroke)
            }

            FramaIconKind.CHEVRON_RIGHT -> {
                val head = Path().apply {
                    moveTo(w * 0.37f, h * 0.24f)
                    lineTo(w * 0.63f, h * 0.50f)
                    lineTo(w * 0.37f, h * 0.76f)
                }
                drawPath(head, color = tint, style = stroke)
            }

            FramaIconKind.MORE -> {
                val r = (w * 0.085f).coerceAtLeast(1.8f)
                drawCircle(tint, radius = r, center = Offset(w * 0.23f, h * 0.50f))
                drawCircle(tint, radius = r, center = Offset(w * 0.50f, h * 0.50f))
                drawCircle(tint, radius = r, center = Offset(w * 0.77f, h * 0.50f))
            }

            FramaIconKind.CLOCK -> {
                drawCircle(tint, radius = w * 0.34f, center = Offset(w * 0.50f, h * 0.50f), style = stroke)
                drawLine(tint, Offset(w * 0.50f, h * 0.50f), Offset(w * 0.50f, h * 0.30f), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.50f, h * 0.50f), Offset(w * 0.66f, h * 0.58f), strokeWidth = sw, cap = StrokeCap.Round)
            }

            FramaIconKind.SHIELD -> {
                val shield = Path().apply {
                    moveTo(w * 0.50f, h * 0.14f)
                    lineTo(w * 0.80f, h * 0.26f)
                    lineTo(w * 0.80f, h * 0.52f)
                    quadraticTo(w * 0.80f, h * 0.74f, w * 0.50f, h * 0.87f)
                    quadraticTo(w * 0.20f, h * 0.74f, w * 0.20f, h * 0.52f)
                    lineTo(w * 0.20f, h * 0.26f)
                    close()
                }
                drawPath(shield, color = tint, style = stroke)
            }

            FramaIconKind.CLOSE -> {
                drawLine(tint, Offset(w * 0.25f, h * 0.25f), Offset(w * 0.75f, h * 0.75f), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.75f, h * 0.25f), Offset(w * 0.25f, h * 0.75f), strokeWidth = sw, cap = StrokeCap.Round)
            }

            FramaIconKind.PERSON -> {
                drawCircle(tint, radius = w * 0.17f, center = Offset(w * 0.50f, h * 0.32f), style = stroke)
                val body = Path().apply {
                    moveTo(w * 0.20f, h * 0.82f)
                    quadraticTo(w * 0.24f, h * 0.58f, w * 0.50f, h * 0.58f)
                    quadraticTo(w * 0.76f, h * 0.58f, w * 0.80f, h * 0.82f)
                }
                drawPath(body, color = tint, style = stroke)
            }

            FramaIconKind.CALENDAR -> {
                drawRoundRect(
                    tint,
                    Offset(w * 0.16f, h * 0.24f),
                    Size(w * 0.68f, h * 0.60f),
                    CornerRadius(w * 0.09f, w * 0.09f),
                    style = stroke,
                )
                drawLine(tint, Offset(w * 0.16f, h * 0.44f), Offset(w * 0.84f, h * 0.44f), strokeWidth = sw)
                drawLine(tint, Offset(w * 0.34f, h * 0.16f), Offset(w * 0.34f, h * 0.30f), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.66f, h * 0.16f), Offset(w * 0.66f, h * 0.30f), strokeWidth = sw, cap = StrokeCap.Round)
            }

            FramaIconKind.UNWATCHED -> {
                drawCircle(tint, radius = w * 0.28f, center = Offset(w * 0.50f, h * 0.50f), style = stroke)
                drawCircle(tint, radius = w * 0.10f, center = Offset(w * 0.50f, h * 0.50f))
            }

            // Emby: Bold solid diamond with recessed dark play cutout (high 3m TV legibility)
            FramaIconKind.SERVER_EMBY -> {
                val diamond = Path().apply {
                    moveTo(w * 0.50f, h * 0.08f)
                    lineTo(w * 0.92f, h * 0.50f)
                    lineTo(w * 0.50f, h * 0.92f)
                    lineTo(w * 0.08f, h * 0.50f)
                    close()
                }
                drawPath(diamond, color = tint)
                val tri = Path().apply {
                    moveTo(w * 0.41f, h * 0.31f)
                    lineTo(w * 0.69f, h * 0.50f)
                    lineTo(w * 0.41f, h * 0.69f)
                    close()
                }
                drawPath(tri, color = FramaTokens.OnFocusFill)
            }

            // Jellyfin: Bold solid organic delta with recessed inner triangle
            FramaIconKind.SERVER_JELLYFIN -> {
                val outer = Path().apply {
                    moveTo(w * 0.50f, h * 0.10f)
                    quadraticTo(w * 0.90f, h * 0.62f, w * 0.80f, h * 0.83f)
                    quadraticTo(w * 0.50f, h * 0.92f, w * 0.20f, h * 0.83f)
                    quadraticTo(w * 0.10f, h * 0.62f, w * 0.50f, h * 0.10f)
                    close()
                }
                drawPath(outer, color = tint)
                val cutout = Path().apply {
                    moveTo(w * 0.50f, h * 0.34f)
                    lineTo(w * 0.67f, h * 0.70f)
                    lineTo(w * 0.33f, h * 0.70f)
                    close()
                }
                drawPath(cutout, color = FramaTokens.OnFocusFill)
                val core = Path().apply {
                    moveTo(w * 0.50f, h * 0.48f)
                    lineTo(w * 0.58f, h * 0.64f)
                    lineTo(w * 0.42f, h * 0.64f)
                    close()
                }
                drawPath(core, color = tint)
            }

            // Plex: Signature bold solid forward chevron '>'
            FramaIconKind.SERVER_PLEX -> {
                val chevron = Path().apply {
                    moveTo(w * 0.24f, h * 0.15f)
                    lineTo(w * 0.52f, h * 0.15f)
                    lineTo(w * 0.80f, h * 0.50f)
                    lineTo(w * 0.52f, h * 0.85f)
                    lineTo(w * 0.24f, h * 0.85f)
                    lineTo(w * 0.52f, h * 0.50f)
                    close()
                }
                drawPath(chevron, color = tint)
            }

            // 飞牛影视 (fnOS): Bold solid bull-crest silhouette with recessed eyes (luminous at 3m)
            FramaIconKind.SERVER_FNOS -> {
                val horns = Path().apply {
                    moveTo(w * 0.12f, h * 0.24f)
                    quadraticTo(w * 0.19f, h * 0.48f, w * 0.36f, h * 0.45f)
                    lineTo(w * 0.64f, h * 0.45f)
                    quadraticTo(w * 0.81f, h * 0.48f, w * 0.88f, h * 0.24f)
                }
                drawPath(
                    horns,
                    color = tint,
                    style = Stroke(width = (w * 0.12f).coerceAtLeast(2.0f), cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
                val head = Path().apply {
                    moveTo(w * 0.25f, h * 0.42f)
                    lineTo(w * 0.75f, h * 0.42f)
                    lineTo(w * 0.64f, h * 0.84f)
                    lineTo(w * 0.36f, h * 0.84f)
                    close()
                }
                drawPath(head, color = tint)
                drawCircle(FramaTokens.OnFocusFill, radius = w * 0.06f, center = Offset(w * 0.42f, h * 0.60f))
                drawCircle(FramaTokens.OnFocusFill, radius = w * 0.06f, center = Offset(w * 0.58f, h * 0.60f))
            }
        }
    }
}

/**
 * Frama Concept-C signature seamless cinema ribbon brand mark rendered directly in commonMain Canvas.
 */
@Composable
fun FramaBrandMark(
    size: Dp = 28.dp,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(size)) {
        val sx = this.size.width / 1024f
        val sy = this.size.height / 1024f
        val path = Path().apply {
            moveTo(260f * sx, 755f * sy)
            lineTo(260f * sx, 308f * sy)
            quadraticTo(260f * sx, 240f * sy, 328f * sx, 240f * sy)
            lineTo(444f * sx, 240f * sy)
            quadraticTo(496f * sx, 240f * sy, 536f * sx, 273.2f * sy)
            lineTo(777.8f * sx, 473.7f * sy)
            quadraticTo(824f * sx, 512f * sy, 777.8f * sx, 550.3f * sy)
            lineTo(554.5f * sx, 735.5f * sy)
            quadraticTo(496f * sx, 784f * sy, 496f * sx, 708f * sy)
            lineTo(496f * sx, 558f * sy)
            quadraticTo(496f * sx, 512f * sy, 450f * sx, 512f * sy)
            lineTo(416f * sx, 512f * sy)
        }
        drawPath(
            path = path,
            brush = Brush.linearGradient(
                colors = listOf(
                    FramaTokens.AccentGold,
                    FramaTokens.AccentTangerine,
                    FramaTokens.AccentCoral,
                    FramaTokens.AccentCrimson,
                ),
            ),
            style = Stroke(
                width = 116f * sx,
                cap = StrokeCap.Round,
                join = StrokeJoin.Round,
            ),
        )
    }
}
