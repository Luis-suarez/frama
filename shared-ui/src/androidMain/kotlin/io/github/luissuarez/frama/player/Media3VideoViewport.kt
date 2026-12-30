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
import io.github.luissuarez.frama.domain.VideoAspectMode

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
        onResizeModeChanged: (VideoAspectMode) -> Unit = {},
    )

    fun detachViews(surfaceView: SurfaceView)

    fun refreshSubtitleBounds() {}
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
    keepScreenOn: Boolean = true,
) {
    val viewportHost = engine as? AndroidSurfaceViewportHost ?: return
    val context = LocalContext.current

    val holder = remember(context) {
        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            this.keepScreenOn = keepScreenOn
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
        var naturalAspectRatio = 16f / 9f
        var activeMode = VideoAspectMode.FIT
        fun applyAspect() {
            // Keep assOverlayContainer permanently inside aspectFrame (strict 1:1 size parity with
            // SurfaceView so ass-media AssRender.setFrameSize NEVER fights two parents or drops
            // paused frames on detach). FILL/ZOOM containment is handled geometrically via scale.
            when (activeMode) {
                VideoAspectMode.FIT -> {
                    holder.aspectFrame.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    holder.aspectFrame.setAspectRatio(naturalAspectRatio)
                }
                VideoAspectMode.FILL -> {
                    holder.aspectFrame.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    holder.aspectFrame.setAspectRatio(naturalAspectRatio)
                }
                VideoAspectMode.RATIO_16_9 -> {
                    // RESIZE_MODE_FIT constrains aspectFrame strictly to 16:9 (whereas RESIZE_MODE_FILL
                    // ignores setAspectRatio and stretches to 20:9 / 16:10 full screen).
                    holder.aspectFrame.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    holder.aspectFrame.setAspectRatio(16f / 9f)
                }
            }
        }
        val layoutListener = android.view.View.OnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (left != oldLeft || right != oldRight) {
                viewportHost.refreshSubtitleBounds()
            }
        }
        val insetsListener = android.view.View.OnApplyWindowInsetsListener { view, insets ->
            val applied = view.onApplyWindowInsets(insets)
            view.post { viewportHost.refreshSubtitleBounds() }
            applied
        }
        holder.aspectFrame.addOnLayoutChangeListener(layoutListener)
        holder.root.setOnApplyWindowInsetsListener(insetsListener)
        viewportHost.attachViews(
            surfaceView = holder.surfaceView,
            subtitleView = holder.subtitleView,
            assOverlayContainer = holder.assOverlayContainer,
            onAspectRatioChanged = { ratio ->
                if (ratio > 0f) {
                    naturalAspectRatio = ratio
                    applyAspect()
                }
            },
            onResizeModeChanged = { mode ->
                activeMode = mode
                applyAspect()
            },
        )
        onDispose {
            holder.root.setOnApplyWindowInsetsListener(null)
            holder.aspectFrame.removeOnLayoutChangeListener(layoutListener)
            viewportHost.detachViews(holder.surfaceView)
        }
    }

    AndroidView(
        factory = { holder.root },
        update = { rootView ->
            if (rootView.keepScreenOn != keepScreenOn) {
                rootView.keepScreenOn = keepScreenOn
            }
        },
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
