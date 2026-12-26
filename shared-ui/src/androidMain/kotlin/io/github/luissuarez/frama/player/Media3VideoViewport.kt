package io.github.luissuarez.frama.player

import android.graphics.Color
import android.view.Gravity
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView

/**
 * Internal Android viewport host contract so video viewports bind through an interface
 * instead of downcasting to a concrete engine implementation (prepares cleanly for dual-core engines).
 */
@OptIn(UnstableApi::class)
internal interface AndroidSurfaceViewportHost {
    fun attachViews(
        surfaceView: SurfaceView,
        subtitleView: SubtitleView,
        assOverlayContainer: FrameLayout,
        onAspectRatioChanged: (Float) -> Unit,
    )

    fun detachViews(surfaceView: SurfaceView)
}

/**
 * Android-only native SurfaceView + Media3 SubtitleView viewport host.
 * Strictly isolated in androidMain so commonMain has zero Android/SurfaceView imports.
 */
@OptIn(UnstableApi::class)
@Composable
fun Media3VideoViewport(
    engine: PlayerEngine,
    modifier: Modifier = Modifier,
) {
    val viewportHost = engine as? AndroidSurfaceViewportHost ?: return
    val context = LocalContext.current

    val holder = remember(context) {
        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            keepScreenOn = true
        }
        val aspectFrame = AspectRatioFrameLayout(context).apply {
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            )
        }
        val surfaceView = SurfaceView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        // Dedicated libass Canvas overlay hosted inside AspectRatioFrameLayout directly over
        // SurfaceView so ASS \pos(x,y) signs align 1:1 with video bounds while NEVER touching
        // MediaCodec 4K HDR10 / Dolby Vision hardware SurfaceView output.
        val assOverlayContainer = FrameLayout(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isFocusable = false
            isClickable = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val subtitleView = SubtitleView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setViewType(SubtitleView.VIEW_TYPE_CANVAS)
            setApplyEmbeddedStyles(false)
            setApplyEmbeddedFontSizes(false)
            setStyle(
                CaptionStyleCompat(
                    Color.WHITE,
                    Color.TRANSPARENT,
                    Color.TRANSPARENT,
                    CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                    Color.BLACK,
                    null,
                ),
            )
            setFractionalTextSize(0.058f, true)
            setBottomPaddingFraction(0.08f)
        }
        aspectFrame.addView(surfaceView)
        aspectFrame.addView(assOverlayContainer)
        root.addView(aspectFrame)
        root.addView(subtitleView)
        ViewportHolder(root, aspectFrame, surfaceView, assOverlayContainer, subtitleView)
    }

    DisposableEffect(viewportHost, holder) {
        viewportHost.attachViews(
            surfaceView = holder.surfaceView,
            subtitleView = holder.subtitleView,
            assOverlayContainer = holder.assOverlayContainer,
            onAspectRatioChanged = { ratio ->
                holder.aspectFrame.setAspectRatio(ratio)
            },
        )
        onDispose {
            viewportHost.detachViews(holder.surfaceView)
        }
    }

    AndroidView(
        factory = { holder.root },
        modifier = modifier,
    )
}

@OptIn(UnstableApi::class)
private data class ViewportHolder(
    val root: FrameLayout,
    val aspectFrame: AspectRatioFrameLayout,
    val surfaceView: SurfaceView,
    val assOverlayContainer: FrameLayout,
    val subtitleView: SubtitleView,
)
