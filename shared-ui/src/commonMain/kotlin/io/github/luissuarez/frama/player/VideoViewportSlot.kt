package io.github.luissuarez.frama.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Compose video viewport host slot injected from the platform layer (androidMain SurfaceView + SubtitleView).
 * Isolated in :shared-ui so :shared-domain stays 100% Compose-free.
 */
typealias VideoViewportSlot = @Composable (engine: PlayerEngine, modifier: Modifier) -> Unit
