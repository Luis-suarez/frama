package io.github.luissuarez.frama.mobile.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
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

enum class MobileIcon {
    HOME,
    HOME_FILLED,
    LIBRARY,
    LIBRARY_FILLED,
    SEARCH,
    SETTINGS,
    PLAY,
    PAUSE,
    STAR,
    HEART,
    HEART_FILLED,
    CHECK,
    PLUS,
    BACK,
    CHEVRON_RIGHT,
    CHEVRON_DOWN,
    SERVER,
    SHIELD,
    SUBTITLE,
    AUDIO,
    SPEED,
    PIP,
    LOCK,
    UNLOCK,
    SUN,
    SCAN,
    WIFI,
    CLIPBOARD,
    MOON,
    FILE_TEXT,
    EXTERNAL_LINK,
    TRASH,
    HEADPHONES,
    EYE,
    EYE_OFF,
    SHARE,
    SLIDERS,
    DOWNLOAD,
    SKIP_FORWARD,
    NEXT_EPISODE,
    REWIND_10,
    FORWARD_10,
    TV,
    CLOSE,
    INFO,
    FULLSCREEN,
    EXIT_FULLSCREEN,
    EPISODES,
    ASPECT,
    REFRESH,
    MORE_VERTICAL,
    WARNING,
    PERSON,
    FOLDER_OPEN,
}

@Composable
fun FramaBrandLogoMark(
    size: Dp = 30.dp,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val rx = w * 0.22f
        drawRoundRect(
            brush = Brush.linearGradient(
                colors = listOf(Color(0xFF1E1D1E), Color(0xFF121112)),
                start = Offset.Zero,
                end = Offset(w, h),
            ),
            cornerRadius = CornerRadius(rx, rx),
        )
        val path = Path().apply {
            moveTo(w * 0.254f, h * 0.737f)
            lineTo(w * 0.254f, h * 0.301f)
            quadraticTo(w * 0.254f, h * 0.234f, w * 0.320f, h * 0.234f)
            lineTo(w * 0.434f, h * 0.234f)
            quadraticTo(w * 0.484f, h * 0.234f, w * 0.523f, h * 0.267f)
            lineTo(w * 0.760f, h * 0.463f)
            quadraticTo(w * 0.805f, h * 0.500f, w * 0.760f, h * 0.537f)
            lineTo(w * 0.542f, h * 0.718f)
            quadraticTo(w * 0.484f, h * 0.766f, w * 0.484f, h * 0.691f)
            lineTo(w * 0.484f, h * 0.545f)
            quadraticTo(w * 0.484f, h * 0.500f, w * 0.439f, h * 0.500f)
            lineTo(w * 0.406f, h * 0.500f)
        }
        drawPath(
            path = path,
            brush = Brush.linearGradient(
                colors = listOf(
                    Color(0xFFFFD166),
                    Color(0xFFFF8C32),
                    Color(0xFFFF4B3E),
                    Color(0xFFB91C4A),
                ),
                start = Offset(w * 0.16f, h * 0.14f),
                end = Offset(w * 0.84f, h * 0.86f),
            ),
            style = Stroke(
                width = (w * 0.109f).coerceAtLeast(2f),
                cap = StrokeCap.Round,
                join = StrokeJoin.Round,
            ),
        )
    }
}

/**
 * 4-bar crisp vector signal strength indicator matching `DESIGN_SYSTEM.md` for route speed tests.
 */
@Composable
fun SignalBarsIcon(
    latencyMs: Long?,
    reachable: Boolean = true,
    size: Dp = 16.dp,
    modifier: Modifier = Modifier,
) {
    val activeBars = when {
        !reachable || latencyMs == null -> 0
        latencyMs <= 45L -> 4
        latencyMs <= 120L -> 3
        latencyMs <= 280L -> 2
        else -> 1
    }
    val activeColor = when {
        activeBars >= 3 -> MobileTokens.Success
        activeBars == 2 -> MobileTokens.AccentGold
        activeBars == 1 -> MobileTokens.Error
        else -> MobileTokens.TextMuted
    }
    val dimColor = Color(0x33FFFFFF)

    Canvas(modifier = modifier.size(size)) {
        val barWidth = this.size.width * 0.17f
        val gap = (this.size.width - barWidth * 4f) / 3f
        val heights = floatArrayOf(0.32f, 0.54f, 0.76f, 0.96f)
        val radius = CornerRadius(barWidth * 0.45f, barWidth * 0.45f)
        for (i in 0 until 4) {
            val h = this.size.height * heights[i]
            val x = i * (barWidth + gap)
            val y = this.size.height - h
            drawRoundRect(
                color = if (i < activeBars) activeColor else dimColor,
                topLeft = Offset(x, y),
                size = Size(barWidth, h),
                cornerRadius = radius,
            )
        }
    }
}

@Composable
fun MobileVectorIcon(
    icon: MobileIcon,
    tint: Color,
    size: Dp = 20.dp,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = (w * 0.082f).coerceAtLeast(1.5f)
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)

        when (icon) {
            MobileIcon.HOME -> {
                val p = Path().apply {
                    moveTo(w * 0.14f, h * 0.44f)
                    lineTo(w * 0.50f, h * 0.14f)
                    lineTo(w * 0.86f, h * 0.44f)
                    moveTo(w * 0.24f, h * 0.40f)
                    lineTo(w * 0.24f, h * 0.84f)
                    lineTo(w * 0.76f, h * 0.84f)
                    lineTo(w * 0.76f, h * 0.40f)
                }
                drawPath(p, tint, style = stroke)
            }

            MobileIcon.HOME_FILLED -> {
                val p = Path().apply {
                    moveTo(w * 0.50f, h * 0.14f)
                    lineTo(w * 0.86f, h * 0.44f)
                    lineTo(w * 0.80f, h * 0.44f)
                    lineTo(w * 0.80f, h * 0.85f)
                    lineTo(w * 0.59f, h * 0.85f)
                    lineTo(w * 0.59f, h * 0.60f)
                    lineTo(w * 0.41f, h * 0.60f)
                    lineTo(w * 0.41f, h * 0.85f)
                    lineTo(w * 0.20f, h * 0.85f)
                    lineTo(w * 0.20f, h * 0.44f)
                    lineTo(w * 0.14f, h * 0.44f)
                    close()
                }
                drawPath(p, tint)
            }

            MobileIcon.LIBRARY, MobileIcon.LIBRARY_FILLED -> {
                val gap = w * 0.10f
                val cell = (w * 0.70f - gap) / 2f
                val st = w * 0.15f
                val r = CornerRadius(w * 0.09f, w * 0.09f)
                val positions = listOf(
                    Offset(st, st),
                    Offset(st + cell + gap, st),
                    Offset(st, st + cell + gap),
                    Offset(st + cell + gap, st + cell + gap),
                )
                positions.forEach { pos ->
                    if (icon == MobileIcon.LIBRARY_FILLED) {
                        drawRoundRect(tint, pos, Size(cell, cell), r)
                    } else {
                        drawRoundRect(tint, pos, Size(cell, cell), r, style = stroke)
                    }
                }
            }

            MobileIcon.SEARCH -> {
                drawCircle(tint, radius = w * 0.27f, center = Offset(w * 0.44f, h * 0.44f), style = stroke)
                drawLine(tint, Offset(w * 0.65f, h * 0.65f), Offset(w * 0.85f, h * 0.85f), sw, StrokeCap.Round)
            }

            MobileIcon.SETTINGS -> {
                // Crisp 8-tooth cinema gear silhouette (cardinal + 45-degree diagonal teeth)
                val cx = w * 0.50f
                val cy = h * 0.50f
                drawCircle(tint, radius = w * 0.145f, center = Offset(cx, cy), style = stroke)
                drawCircle(tint, radius = w * 0.29f, center = Offset(cx, cy), style = stroke)
                val rIn = w * 0.30f
                val rOut = w * 0.415f
                val toothStroke = (sw * 1.15f).coerceAtLeast(1.8f)
                for (i in 0 until 8) {
                    val rad = Math.toRadians(i * 45.0)
                    val cosA = kotlin.math.cos(rad).toFloat()
                    val sinA = kotlin.math.sin(rad).toFloat()
                    drawLine(
                        color = tint,
                        start = Offset(cx + cosA * rIn, cy + sinA * rIn),
                        end = Offset(cx + cosA * rOut, cy + sinA * rOut),
                        strokeWidth = toothStroke,
                        cap = StrokeCap.Round,
                    )
                }
            }

            MobileIcon.PLAY -> {
                val p = Path().apply {
                    moveTo(w * 0.28f, h * 0.18f)
                    lineTo(w * 0.82f, h * 0.50f)
                    lineTo(w * 0.28f, h * 0.82f)
                    close()
                }
                drawPath(p, tint)
            }

            MobileIcon.PAUSE -> {
                val bw = w * 0.19f
                val bh = h * 0.62f
                val r = CornerRadius(w * 0.06f, w * 0.06f)
                drawRoundRect(tint, Offset(w * 0.24f, h * 0.19f), Size(bw, bh), r)
                drawRoundRect(tint, Offset(w * 0.57f, h * 0.19f), Size(bw, bh), r)
            }

            MobileIcon.STAR -> {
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
                drawPath(p, tint)
            }

            MobileIcon.HEART, MobileIcon.HEART_FILLED -> {
                val p = Path().apply {
                    moveTo(w * 0.50f, h * 0.84f)
                    cubicTo(w * 0.14f, h * 0.58f, w * 0.12f, h * 0.28f, w * 0.31f, h * 0.21f)
                    cubicTo(w * 0.41f, h * 0.18f, w * 0.47f, h * 0.25f, w * 0.50f, h * 0.32f)
                    cubicTo(w * 0.53f, h * 0.25f, w * 0.59f, h * 0.18f, w * 0.69f, h * 0.21f)
                    cubicTo(w * 0.88f, h * 0.28f, w * 0.86f, h * 0.58f, w * 0.50f, h * 0.84f)
                    close()
                }
                if (icon == MobileIcon.HEART_FILLED) drawPath(p, tint) else drawPath(p, tint, style = stroke)
            }

            MobileIcon.CHECK -> {
                val p = Path().apply {
                    moveTo(w * 0.20f, h * 0.53f)
                    lineTo(w * 0.41f, h * 0.74f)
                    lineTo(w * 0.82f, h * 0.28f)
                }
                drawPath(p, tint, style = stroke)
            }

            MobileIcon.PLUS -> {
                drawLine(tint, Offset(w * 0.50f, h * 0.20f), Offset(w * 0.50f, h * 0.80f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.20f, h * 0.50f), Offset(w * 0.80f, h * 0.50f), sw, StrokeCap.Round)
            }

            MobileIcon.BACK -> {
                val p = Path().apply {
                    moveTo(w * 0.62f, h * 0.22f)
                    lineTo(w * 0.34f, h * 0.50f)
                    lineTo(w * 0.62f, h * 0.78f)
                }
                drawPath(p, tint, style = stroke)
            }

            MobileIcon.CHEVRON_RIGHT -> {
                val p = Path().apply {
                    moveTo(w * 0.38f, h * 0.24f)
                    lineTo(w * 0.65f, h * 0.50f)
                    lineTo(w * 0.38f, h * 0.76f)
                }
                drawPath(p, tint, style = stroke)
            }

            MobileIcon.CHEVRON_DOWN -> {
                val p = Path().apply {
                    moveTo(w * 0.24f, h * 0.38f)
                    lineTo(w * 0.50f, h * 0.65f)
                    lineTo(w * 0.76f, h * 0.38f)
                }
                drawPath(p, tint, style = stroke)
            }

            MobileIcon.SERVER -> {
                val r = CornerRadius(w * 0.08f, w * 0.08f)
                drawRoundRect(tint, Offset(w * 0.14f, h * 0.18f), Size(w * 0.72f, h * 0.26f), r, style = stroke)
                drawRoundRect(tint, Offset(w * 0.14f, h * 0.56f), Size(w * 0.72f, h * 0.26f), r, style = stroke)
                drawCircle(tint, w * 0.045f, Offset(w * 0.28f, h * 0.31f))
                drawCircle(tint, w * 0.045f, Offset(w * 0.28f, h * 0.69f))
            }

            MobileIcon.SHIELD -> {
                val p = Path().apply {
                    moveTo(w * 0.50f, h * 0.13f)
                    lineTo(w * 0.82f, h * 0.26f)
                    lineTo(w * 0.82f, h * 0.49f)
                    cubicTo(w * 0.82f, h * 0.69f, w * 0.67f, h * 0.82f, w * 0.50f, h * 0.88f)
                    cubicTo(w * 0.33f, h * 0.82f, w * 0.18f, h * 0.69f, w * 0.18f, h * 0.49f)
                    lineTo(w * 0.18f, h * 0.26f)
                    close()
                }
                drawPath(p, tint, style = stroke)
            }

            MobileIcon.SUBTITLE -> {
                drawRoundRect(
                    tint,
                    Offset(w * 0.12f, h * 0.22f),
                    Size(w * 0.76f, h * 0.56f),
                    CornerRadius(w * 0.10f, w * 0.10f),
                    style = stroke,
                )
                drawLine(tint, Offset(w * 0.26f, h * 0.54f), Offset(w * 0.46f, h * 0.54f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.55f, h * 0.54f), Offset(w * 0.74f, h * 0.54f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.26f, h * 0.66f), Offset(w * 0.38f, h * 0.66f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.47f, h * 0.66f), Offset(w * 0.74f, h * 0.66f), sw, StrokeCap.Round)
            }

            MobileIcon.AUDIO -> {
                val p = Path().apply {
                    moveTo(w * 0.46f, h * 0.22f)
                    lineTo(w * 0.27f, h * 0.38f)
                    lineTo(w * 0.15f, h * 0.38f)
                    lineTo(w * 0.15f, h * 0.62f)
                    lineTo(w * 0.27f, h * 0.62f)
                    lineTo(w * 0.46f, h * 0.78f)
                    close()
                }
                drawPath(p, tint, style = stroke)
                drawArc(tint, -42f, 84f, false, Offset(w * 0.44f, h * 0.31f), Size(w * 0.30f, h * 0.38f), style = stroke)
                drawArc(tint, -48f, 96f, false, Offset(w * 0.46f, h * 0.20f), Size(w * 0.42f, h * 0.60f), style = stroke)
            }

            MobileIcon.SPEED -> {
                drawArc(tint, 150f, 240f, false, Offset(w * 0.16f, h * 0.18f), Size(w * 0.68f, h * 0.68f), style = stroke)
                drawLine(tint, Offset(w * 0.50f, h * 0.55f), Offset(w * 0.69f, h * 0.36f), sw, StrokeCap.Round)
                drawCircle(tint, w * 0.06f, Offset(w * 0.50f, h * 0.55f))
            }

            MobileIcon.PIP -> {
                drawRoundRect(
                    tint,
                    Offset(w * 0.13f, h * 0.20f),
                    Size(w * 0.74f, h * 0.60f),
                    CornerRadius(w * 0.09f, w * 0.09f),
                    style = stroke,
                )
                drawRoundRect(
                    tint,
                    Offset(w * 0.48f, h * 0.47f),
                    Size(w * 0.30f, h * 0.23f),
                    CornerRadius(w * 0.05f, w * 0.05f),
                )
            }

            MobileIcon.LOCK -> {
                drawRoundRect(
                    tint,
                    Offset(w * 0.22f, h * 0.46f),
                    Size(w * 0.56f, h * 0.40f),
                    CornerRadius(w * 0.09f, w * 0.09f),
                    style = stroke,
                )
                drawArc(tint, 180f, 180f, false, Offset(w * 0.33f, h * 0.18f), Size(w * 0.34f, h * 0.34f), style = stroke)
                drawLine(tint, Offset(w * 0.33f, h * 0.35f), Offset(w * 0.33f, h * 0.46f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.67f, h * 0.35f), Offset(w * 0.67f, h * 0.46f), sw, StrokeCap.Round)
            }

            MobileIcon.UNLOCK -> {
                drawRoundRect(
                    tint,
                    Offset(w * 0.22f, h * 0.46f),
                    Size(w * 0.56f, h * 0.40f),
                    CornerRadius(w * 0.09f, w * 0.09f),
                    style = stroke,
                )
                drawArc(tint, 180f, 145f, false, Offset(w * 0.33f, h * 0.18f), Size(w * 0.34f, h * 0.34f), style = stroke)
                drawLine(tint, Offset(w * 0.33f, h * 0.35f), Offset(w * 0.33f, h * 0.46f), sw, StrokeCap.Round)
            }

            MobileIcon.SUN -> {
                drawCircle(tint, w * 0.17f, Offset(w * 0.50f, h * 0.50f), style = stroke)
                listOf(
                    Offset(0.50f, 0.12f) to Offset(0.50f, 0.22f),
                    Offset(0.50f, 0.78f) to Offset(0.50f, 0.88f),
                    Offset(0.12f, 0.50f) to Offset(0.22f, 0.50f),
                    Offset(0.78f, 0.50f) to Offset(0.88f, 0.50f),
                    Offset(0.23f, 0.23f) to Offset(0.30f, 0.30f),
                    Offset(0.70f, 0.70f) to Offset(0.77f, 0.77f),
                    Offset(0.23f, 0.77f) to Offset(0.30f, 0.70f),
                    Offset(0.70f, 0.30f) to Offset(0.77f, 0.23f),
                ).forEach { (a, b) ->
                    drawLine(tint, Offset(w * a.x, h * a.y), Offset(w * b.x, h * b.y), sw, StrokeCap.Round)
                }
            }

            MobileIcon.SCAN -> {
                val p = Path().apply {
                    moveTo(w * 0.16f, h * 0.33f); lineTo(w * 0.16f, h * 0.20f); lineTo(w * 0.33f, h * 0.20f)
                    moveTo(w * 0.67f, h * 0.20f); lineTo(w * 0.84f, h * 0.20f); lineTo(w * 0.84f, h * 0.33f)
                    moveTo(w * 0.84f, h * 0.67f); lineTo(w * 0.84f, h * 0.80f); lineTo(w * 0.67f, h * 0.80f)
                    moveTo(w * 0.33f, h * 0.80f); lineTo(w * 0.16f, h * 0.80f); lineTo(w * 0.16f, h * 0.67f)
                }
                drawPath(p, tint, style = stroke)
                drawLine(tint, Offset(w * 0.20f, h * 0.50f), Offset(w * 0.80f, h * 0.50f), sw, StrokeCap.Round)
            }

            MobileIcon.WIFI -> {
                drawArc(tint, 220f, 100f, false, Offset(w * 0.10f, h * 0.24f), Size(w * 0.80f, h * 0.66f), style = stroke)
                drawArc(tint, 222f, 96f, false, Offset(w * 0.24f, h * 0.42f), Size(w * 0.52f, h * 0.44f), style = stroke)
                drawCircle(tint, w * 0.055f, Offset(w * 0.50f, h * 0.78f))
            }

            MobileIcon.CLIPBOARD -> {
                drawRoundRect(tint, Offset(w * 0.33f, h * 0.13f), Size(w * 0.34f, h * 0.15f), CornerRadius(w * 0.05f, w * 0.05f), style = stroke)
                drawRoundRect(tint, Offset(w * 0.20f, h * 0.22f), Size(w * 0.60f, h * 0.64f), CornerRadius(w * 0.08f, w * 0.08f), style = stroke)
            }

            MobileIcon.MOON -> {
                val p = Path().apply {
                    moveTo(w * 0.74f, h * 0.61f)
                    cubicTo(w * 0.56f, h * 0.64f, w * 0.38f, h * 0.46f, w * 0.42f, h * 0.22f)
                    cubicTo(w * 0.24f, h * 0.27f, w * 0.15f, h * 0.46f, w * 0.21f, h * 0.64f)
                    cubicTo(w * 0.27f, h * 0.82f, w * 0.48f, h * 0.89f, w * 0.66f, h * 0.80f)
                    cubicTo(w * 0.72f, h * 0.76f, w * 0.76f, h * 0.69f, w * 0.74f, h * 0.61f)
                    close()
                }
                drawPath(p, tint, style = stroke)
            }

            MobileIcon.FILE_TEXT -> {
                val p = Path().apply {
                    moveTo(w * 0.24f, h * 0.15f)
                    lineTo(w * 0.58f, h * 0.15f)
                    lineTo(w * 0.77f, h * 0.34f)
                    lineTo(w * 0.77f, h * 0.84f)
                    lineTo(w * 0.24f, h * 0.84f)
                    close()
                }
                drawPath(p, tint, style = stroke)
                drawLine(tint, Offset(w * 0.34f, h * 0.52f), Offset(w * 0.66f, h * 0.52f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.34f, h * 0.67f), Offset(w * 0.58f, h * 0.67f), sw, StrokeCap.Round)
            }

            MobileIcon.EXTERNAL_LINK -> {
                val p = Path().apply {
                    moveTo(w * 0.58f, h * 0.18f); lineTo(w * 0.82f, h * 0.18f); lineTo(w * 0.82f, h * 0.42f)
                    moveTo(w * 0.44f, h * 0.56f); lineTo(w * 0.82f, h * 0.18f)
                    moveTo(w * 0.74f, h * 0.55f); lineTo(w * 0.74f, h * 0.80f); lineTo(w * 0.20f, h * 0.80f)
                    lineTo(w * 0.20f, h * 0.26f); lineTo(w * 0.45f, h * 0.26f)
                }
                drawPath(p, tint, style = stroke)
            }

            MobileIcon.TRASH -> {
                drawLine(tint, Offset(w * 0.18f, h * 0.28f), Offset(w * 0.82f, h * 0.28f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.38f, h * 0.17f), Offset(w * 0.62f, h * 0.17f), sw, StrokeCap.Round)
                val p = Path().apply {
                    moveTo(w * 0.28f, h * 0.28f)
                    lineTo(w * 0.32f, h * 0.82f)
                    lineTo(w * 0.68f, h * 0.82f)
                    lineTo(w * 0.72f, h * 0.28f)
                }
                drawPath(p, tint, style = stroke)
            }

            MobileIcon.HEADPHONES -> {
                drawArc(tint, 180f, 180f, false, Offset(w * 0.18f, h * 0.20f), Size(w * 0.64f, h * 0.62f), style = stroke)
                drawRoundRect(tint, Offset(w * 0.14f, h * 0.52f), Size(w * 0.16f, h * 0.28f), CornerRadius(w * 0.06f, w * 0.06f), style = stroke)
                drawRoundRect(tint, Offset(w * 0.70f, h * 0.52f), Size(w * 0.16f, h * 0.28f), CornerRadius(w * 0.06f, w * 0.06f), style = stroke)
            }

            MobileIcon.EYE, MobileIcon.EYE_OFF -> {
                val p = Path().apply {
                    moveTo(w * 0.12f, h * 0.50f)
                    quadraticTo(w * 0.50f, h * 0.16f, w * 0.88f, h * 0.50f)
                    quadraticTo(w * 0.50f, h * 0.84f, w * 0.12f, h * 0.50f)
                }
                drawPath(p, tint, style = stroke)
                drawCircle(tint, w * 0.11f, Offset(w * 0.50f, h * 0.50f), style = stroke)
                if (icon == MobileIcon.EYE_OFF) {
                    drawLine(tint, Offset(w * 0.18f, h * 0.18f), Offset(w * 0.82f, h * 0.82f), sw, StrokeCap.Round)
                }
            }

            MobileIcon.SHARE -> {
                drawLine(tint, Offset(w * 0.50f, h * 0.18f), Offset(w * 0.50f, h * 0.64f), sw, StrokeCap.Round)
                val arrow = Path().apply {
                    moveTo(w * 0.34f, h * 0.34f); lineTo(w * 0.50f, h * 0.18f); lineTo(w * 0.66f, h * 0.34f)
                }
                drawPath(arrow, tint, style = stroke)
                val tray = Path().apply {
                    moveTo(w * 0.20f, h * 0.56f); lineTo(w * 0.20f, h * 0.82f); lineTo(w * 0.80f, h * 0.82f); lineTo(w * 0.80f, h * 0.56f)
                }
                drawPath(tray, tint, style = stroke)
            }

            MobileIcon.SLIDERS -> {
                drawLine(tint, Offset(w * 0.16f, h * 0.30f), Offset(w * 0.84f, h * 0.30f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.16f, h * 0.70f), Offset(w * 0.84f, h * 0.70f), sw, StrokeCap.Round)
                drawCircle(tint, w * 0.10f, Offset(w * 0.38f, h * 0.30f))
                drawCircle(tint, w * 0.10f, Offset(w * 0.64f, h * 0.70f))
            }

            MobileIcon.DOWNLOAD -> {
                drawLine(tint, Offset(w * 0.50f, h * 0.18f), Offset(w * 0.50f, h * 0.65f), sw, StrokeCap.Round)
                val arrow = Path().apply {
                    moveTo(w * 0.33f, h * 0.49f); lineTo(w * 0.50f, h * 0.66f); lineTo(w * 0.67f, h * 0.49f)
                }
                drawPath(arrow, tint, style = stroke)
                val tray = Path().apply {
                    moveTo(w * 0.18f, h * 0.74f); lineTo(w * 0.18f, h * 0.84f); lineTo(w * 0.82f, h * 0.84f); lineTo(w * 0.82f, h * 0.74f)
                }
                drawPath(tray, tint, style = stroke)
            }

            MobileIcon.SKIP_FORWARD -> {
                val p1 = Path().apply {
                    moveTo(w * 0.18f, h * 0.26f); lineTo(w * 0.52f, h * 0.50f); lineTo(w * 0.18f, h * 0.74f); close()
                }
                val p2 = Path().apply {
                    moveTo(w * 0.52f, h * 0.26f); lineTo(w * 0.86f, h * 0.50f); lineTo(w * 0.52f, h * 0.74f); close()
                }
                drawPath(p1, tint)
                drawPath(p2, tint)
            }

            MobileIcon.NEXT_EPISODE -> {
                val p = Path().apply {
                    moveTo(w * 0.22f, h * 0.25f); lineTo(w * 0.62f, h * 0.50f); lineTo(w * 0.22f, h * 0.75f); close()
                }
                drawPath(p, tint)
                drawLine(tint, Offset(w * 0.74f, h * 0.26f), Offset(w * 0.74f, h * 0.74f), sw * 1.2f, StrokeCap.Round)
            }

            MobileIcon.REWIND_10 -> {
                // Rewind-10 glyph: clockwise 275° arc from 12 o'clock (-90°) whose tip points counter-clockwise (left)
                drawArc(tint, -90f, 275f, false, Offset(w * 0.18f, h * 0.22f), Size(w * 0.64f, h * 0.64f), style = stroke)
                val arrow = Path().apply {
                    moveTo(w * 0.56f, h * 0.11f); lineTo(w * 0.42f, h * 0.22f); lineTo(w * 0.56f, h * 0.33f)
                }
                drawPath(arrow, tint, style = stroke)
            }

            MobileIcon.FORWARD_10 -> {
                // Forward-10 glyph: counter-clockwise -275° arc from 12 o'clock (-90°) whose tip points clockwise (right)
                drawArc(tint, -90f, -275f, false, Offset(w * 0.18f, h * 0.22f), Size(w * 0.64f, h * 0.64f), style = stroke)
                val arrow = Path().apply {
                    moveTo(w * 0.44f, h * 0.11f); lineTo(w * 0.58f, h * 0.22f); lineTo(w * 0.44f, h * 0.33f)
                }
                drawPath(arrow, tint, style = stroke)
            }

            MobileIcon.TV -> {
                drawRoundRect(tint, Offset(w * 0.12f, h * 0.20f), Size(w * 0.76f, h * 0.54f), CornerRadius(w * 0.09f, w * 0.09f), style = stroke)
                drawLine(tint, Offset(w * 0.35f, h * 0.85f), Offset(w * 0.65f, h * 0.85f), sw, StrokeCap.Round)
            }

            MobileIcon.CLOSE -> {
                drawLine(tint, Offset(w * 0.24f, h * 0.24f), Offset(w * 0.76f, h * 0.76f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.76f, h * 0.24f), Offset(w * 0.24f, h * 0.76f), sw, StrokeCap.Round)
            }

            MobileIcon.INFO -> {
                drawCircle(tint, w * 0.36f, Offset(w * 0.50f, h * 0.50f), style = stroke)
                drawLine(tint, Offset(w * 0.50f, h * 0.46f), Offset(w * 0.50f, h * 0.68f), sw, StrokeCap.Round)
                drawCircle(tint, w * 0.045f, Offset(w * 0.50f, h * 0.33f))
            }

            MobileIcon.FULLSCREEN -> {
                val p = Path().apply {
                    moveTo(w * 0.16f, h * 0.38f); lineTo(w * 0.16f, h * 0.18f); lineTo(w * 0.38f, h * 0.18f)
                    moveTo(w * 0.62f, h * 0.18f); lineTo(w * 0.84f, h * 0.18f); lineTo(w * 0.84f, h * 0.38f)
                    moveTo(w * 0.84f, h * 0.62f); lineTo(w * 0.84f, h * 0.82f); lineTo(w * 0.62f, h * 0.82f)
                    moveTo(w * 0.38f, h * 0.82f); lineTo(w * 0.16f, h * 0.82f); lineTo(w * 0.16f, h * 0.62f)
                }
                drawPath(p, tint, style = stroke)
            }

            MobileIcon.EXIT_FULLSCREEN -> {
                val p = Path().apply {
                    moveTo(w * 0.16f, h * 0.36f); lineTo(w * 0.36f, h * 0.36f); lineTo(w * 0.36f, h * 0.16f)
                    moveTo(w * 0.64f, h * 0.16f); lineTo(w * 0.64f, h * 0.36f); lineTo(w * 0.84f, h * 0.36f)
                    moveTo(w * 0.84f, h * 0.64f); lineTo(w * 0.64f, h * 0.64f); lineTo(w * 0.64f, h * 0.84f)
                    moveTo(w * 0.36f, h * 0.84f); lineTo(w * 0.36f, h * 0.64f); lineTo(w * 0.16f, h * 0.64f)
                }
                drawPath(p, tint, style = stroke)
            }

            MobileIcon.EPISODES -> {
                drawRoundRect(tint, Offset(w * 0.16f, h * 0.28f), Size(w * 0.68f, h * 0.52f), CornerRadius(w * 0.08f, w * 0.08f), style = stroke)
                drawLine(tint, Offset(w * 0.30f, h * 0.16f), Offset(w * 0.70f, h * 0.16f), sw, StrokeCap.Round)
                val tri = Path().apply {
                    moveTo(w * 0.42f, h * 0.43f); lineTo(w * 0.60f, h * 0.54f); lineTo(w * 0.42f, h * 0.65f); close()
                }
                drawPath(tri, tint)
            }

            MobileIcon.ASPECT -> {
                drawRoundRect(tint, Offset(w * 0.14f, h * 0.24f), Size(w * 0.72f, h * 0.52f), CornerRadius(w * 0.08f, w * 0.08f), style = stroke)
                drawLine(tint, Offset(w * 0.28f, h * 0.38f), Offset(w * 0.42f, h * 0.38f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.28f, h * 0.38f), Offset(w * 0.28f, h * 0.50f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.72f, h * 0.62f), Offset(w * 0.58f, h * 0.62f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.72f, h * 0.62f), Offset(w * 0.72f, h * 0.50f), sw, StrokeCap.Round)
            }

            MobileIcon.REFRESH -> {
                drawArc(tint, -45f, 290f, false, Offset(w * 0.18f, h * 0.18f), Size(w * 0.64f, h * 0.64f), style = stroke)
                val arrow = Path().apply {
                    moveTo(w * 0.68f, h * 0.14f); lineTo(w * 0.80f, h * 0.28f); lineTo(w * 0.64f, h * 0.32f)
                }
                drawPath(arrow, tint, style = stroke)
            }

            MobileIcon.MORE_VERTICAL -> {
                drawCircle(tint, w * 0.075f, Offset(w * 0.50f, h * 0.25f))
                drawCircle(tint, w * 0.075f, Offset(w * 0.50f, h * 0.50f))
                drawCircle(tint, w * 0.075f, Offset(w * 0.50f, h * 0.75f))
            }

            MobileIcon.WARNING -> {
                val p = Path().apply {
                    moveTo(w * 0.50f, h * 0.16f)
                    lineTo(w * 0.86f, h * 0.82f)
                    lineTo(w * 0.14f, h * 0.82f)
                    close()
                }
                drawPath(p, tint, style = stroke)
                drawLine(tint, Offset(w * 0.50f, h * 0.42f), Offset(w * 0.50f, h * 0.60f), sw, StrokeCap.Round)
                drawCircle(tint, w * 0.045f, Offset(w * 0.50f, h * 0.71f))
            }

            MobileIcon.PERSON -> {
                drawCircle(tint, w * 0.17f, Offset(w * 0.50f, h * 0.34f), style = stroke)
                drawArc(tint, 180f, 180f, false, Offset(w * 0.20f, h * 0.58f), Size(w * 0.60f, h * 0.44f), style = stroke)
            }

            MobileIcon.FOLDER_OPEN -> {
                val p = Path().apply {
                    moveTo(w * 0.14f, h * 0.26f)
                    lineTo(w * 0.40f, h * 0.26f)
                    lineTo(w * 0.48f, h * 0.36f)
                    lineTo(w * 0.86f, h * 0.36f)
                    lineTo(w * 0.86f, h * 0.78f)
                    lineTo(w * 0.14f, h * 0.78f)
                    close()
                }
                drawPath(p, tint, style = stroke)
            }
        }
    }
}
