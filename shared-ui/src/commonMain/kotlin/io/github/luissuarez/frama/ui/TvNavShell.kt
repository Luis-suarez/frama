package io.github.luissuarez.frama.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import io.github.luissuarez.frama.domain.HomeSection
import io.github.luissuarez.frama.domain.MediaCard
import io.github.luissuarez.frama.domain.MediaLibraryView
import io.github.luissuarez.frama.domain.ServerKind
import io.github.luissuarez.frama.domain.ServerProfile
import io.github.luissuarez.frama.domain.redactSensitiveText
import io.github.luissuarez.frama.ui.theme.FramaTokens
import kotlinx.coroutines.delay

enum class TvDestination(
    val icon: FramaIconKind,
    val label: String,
) {
    HOME(FramaIconKind.HOME, "首页"),
    LIBRARIES(FramaIconKind.LIBRARY, "媒体库"),
    SEARCH(FramaIconKind.SEARCH, "搜索"),
    SETTINGS(FramaIconKind.SETTINGS, "设置"),
}

enum class MainBackAction {
    FOCUS_RAIL,
    SWITCH_TO_HOME_RAIL,
    ARM_EXIT_PROMPT,
    EXIT_APP,
}

/**
 * Pure Kotlin TV main-shell back-key state machine:
 * - Content focused -> move focus back to top floating navigation pill (never accidentally exits app)
 * - Nav pill focused on non-Home tab -> jump back to Home tab
 * - Nav pill focused on Home -> arm exit toast on first press, exit on second press
 */
fun resolveMainBackAction(
    destination: TvDestination,
    railHasFocus: Boolean,
    exitPromptArmed: Boolean,
): MainBackAction = when {
    !railHasFocus -> MainBackAction.FOCUS_RAIL
    destination != TvDestination.HOME -> MainBackAction.SWITCH_TO_HOME_RAIL
    !exitPromptArmed -> MainBackAction.ARM_EXIT_PROMPT
    else -> MainBackAction.EXIT_APP
}

internal fun resolveServerDropdownInitialIndex(
    servers: List<ServerProfile>,
    activeServerId: String,
): Int {
    if (servers.isEmpty()) return 0
    return servers.indexOfFirst { it.id == activeServerId }.takeIf { it >= 0 } ?: 0
}

internal fun formatServerDropdownHost(baseUrl: String): String {
    val clean = redactSensitiveText(baseUrl).trim()
    val noScheme = clean.substringAfter("://", clean).substringBefore('/').substringBefore('?')
    return noScheme.substringAfterLast('@').ifBlank { clean }
}

/**
 * Apple TV+ / Infuse style full-bleed TV shell with a floating centered translucent pill bar
 * and a top-right server switcher dropdown popover.
 * Zero side-rail layout shift; posters and backdrops span 100% of the 4K screen width.
 */
@Composable
fun TvNavigationShell(
    activeDestination: TvDestination,
    activeServerName: String,
    activeServerKind: ServerKind = ServerKind.EMBY,
    activeServerId: String = "",
    servers: List<ServerProfile> = emptyList(),
    serverMenuOpen: Boolean = false,
    railFocusRequesters: Map<TvDestination, FocusRequester>,
    serverPillFocusRequester: FocusRequester = remember { FocusRequester() },
    downFocusTarget: FocusRequester? = null,
    exitPromptArmed: Boolean,
    settingsHasUpdateBadge: Boolean = false,
    onRailFocusChanged: (Boolean) -> Unit,
    onSelectDestination: (TvDestination) -> Unit,
    onToggleServerMenu: ((Boolean) -> Unit)? = null,
    onSelectServer: ((String) -> Unit)? = null,
    onManageServers: (() -> Unit)? = null,
    onQuickSwitchServer: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    var navPillFocused by remember { mutableStateOf(false) }
    var serverPillFocused by remember { mutableStateOf(false) }
    var reportedTopBarFocus by remember { mutableStateOf(false) }
    val activeServerRowFocus = remember { FocusRequester() }
    val manageServersRowFocus = remember { FocusRequester() }

    fun syncTopBarFocus(navFocused: Boolean, srvFocused: Boolean) {
        val combined = navFocused || srvFocused
        if (reportedTopBarFocus != combined) {
            reportedTopBarFocus = combined
            onRailFocusChanged(combined)
        }
    }

    LaunchedEffect(serverMenuOpen, servers.size, activeServerId) {
        if (serverMenuOpen) {
            val target = if (servers.isNotEmpty()) activeServerRowFocus else manageServersRowFocus
            for (attempt in 0 until 6) {
                withFrameNanos { }
                if (runCatching { target.requestFocus() }.isSuccess) break
                delay(25L)
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // Layer 1: Full-bleed page content (0 outer margin so Home backdrops bleed to every edge).
        Box(modifier = Modifier.fillMaxSize()) {
            content()
        }

        // Layer 2: Soft top vignette behind borderless top navigation (zero blur, pure obsidian ramp).
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .height(72.dp)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color(0xD8070709),
                            Color(0x5E070709),
                            Color.Transparent,
                        ),
                    ),
                ),
        )

        // Layer 3: Borderless Apple TV+ floating top bar anchored strictly below 24dp overscan line.
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .height(FramaTokens.TopBarHeight)
                .padding(
                    top = FramaTokens.OverscanVertical,
                    start = FramaTokens.OverscanHorizontal,
                    end = FramaTokens.OverscanHorizontal,
                ),
        ) {
            Row(
                modifier = Modifier.align(Alignment.CenterStart),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FramaBrandMark(size = 20.dp)
                Text(
                    text = "Frama",
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                    color = FramaTokens.TextPrimary.copy(alpha = 0.90f),
                )
            }

            Row(
                modifier = Modifier
                    .align(Alignment.Center)
                    .onFocusChanged { state ->
                        if (navPillFocused != state.hasFocus) {
                            navPillFocused = state.hasFocus
                            syncTopBarFocus(navPillFocused, serverPillFocused)
                        }
                    },
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TvDestination.entries.forEach { dest ->
                    TopNavPillItem(
                        destination = dest,
                        selected = dest == activeDestination,
                        showBadgeDot = dest == TvDestination.SETTINGS && settingsHasUpdateBadge,
                        focusRequester = railFocusRequesters.getValue(dest),
                        downFocusTarget = downFocusTarget,
                        onClick = { onSelectDestination(dest) },
                    )
                }
            }

            if (activeServerName.isNotBlank()) {
                val clickHandler: (() -> Unit)? = when {
                    onToggleServerMenu != null -> {
                        { onToggleServerMenu(!serverMenuOpen) }
                    }
                    onQuickSwitchServer != null -> onQuickSwitchServer
                    else -> null
                }
                val isInteractive = clickHandler != null
                Row(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .widthIn(max = 216.dp)
                        .clip(RoundedCornerShape(FramaTokens.PillCorner))
                        .background(
                            when {
                                serverPillFocused -> FramaTokens.FocusFill
                                serverMenuOpen -> Color(0x30FFFFFF)
                                else -> Color(0x9A0B0B0F)
                            },
                        )
                        .border(
                            1.dp,
                            when {
                                serverPillFocused -> Color.Transparent
                                serverMenuOpen -> Color(0x52FFFFFF)
                                else -> FramaTokens.HairlineSubtle
                            },
                            RoundedCornerShape(FramaTokens.PillCorner),
                        )
                        .then(
                            if (isInteractive) {
                                Modifier
                                    .focusRequester(serverPillFocusRequester)
                                    .then(
                                        if (downFocusTarget != null) {
                                            Modifier.focusProperties { down = downFocusTarget }
                                        } else {
                                            Modifier
                                        },
                                    )
                                    .onFocusChanged { st ->
                                        val isNowFocused = st.isFocused || st.hasFocus
                                        if (serverPillFocused != isNowFocused) {
                                            serverPillFocused = isNowFocused
                                            syncTopBarFocus(navPillFocused, serverPillFocused)
                                        }
                                    }
                                    .clickable(onClick = clickHandler!!)
                            } else {
                                Modifier
                            },
                        )
                        .padding(horizontal = 11.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FramaVectorIcon(
                        kind = serverKindIcon(activeServerKind),
                        tint = serverKindAccent(activeServerKind),
                        size = 13.5.dp,
                    )
                    Text(
                        text = activeServerName,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (serverPillFocused) {
                            FramaTokens.OnFocusFill
                        } else {
                            FramaTokens.TextPrimary.copy(alpha = 0.92f)
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (isInteractive) {
                        FramaVectorIcon(
                            kind = FramaIconKind.CHEVRON_DOWN,
                            tint = if (serverPillFocused) {
                                FramaTokens.OnFocusFill.copy(alpha = 0.85f)
                            } else {
                                FramaTokens.TextSecondary
                            },
                            size = 12.dp,
                        )
                    }
                }
            }
        }

        // Layer 4: Top-right Server Switcher Dropdown Popover.
        if (serverMenuOpen && onToggleServerMenu != null) {
            val shape = RoundedCornerShape(FramaTokens.PanelCorner)
            val initialFocusIdx = remember(servers, activeServerId) {
                resolveServerDropdownInitialIndex(servers, activeServerId)
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x66070709))
                    .onPreviewKeyEvent { ev ->
                        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (ev.key) {
                            Key.Back, Key.Escape -> {
                                onToggleServerMenu(false)
                                runCatching { serverPillFocusRequester.requestFocus() }
                                true
                            }
                            // Trap horizontal D-pad inside the dropdown so focus never escapes to background.
                            Key.DirectionLeft, Key.DirectionRight -> true
                            else -> false
                        }
                    },
            ) {
                Column(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = FramaTokens.TopBarInset, end = FramaTokens.OverscanHorizontal)
                        .width(292.dp)
                        .heightIn(max = 368.dp)
                        .clip(shape)
                        .background(FramaTokens.SurfaceOverlay)
                        .border(1.dp, FramaTokens.Hairline, shape)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "切换影视服务器",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = FramaTokens.TextPrimary,
                        )
                        Text(
                            text = "返回关闭",
                            style = MaterialTheme.typography.labelMedium,
                            color = FramaTokens.TextSecondary,
                        )
                    }
                    Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(FramaTokens.HairlineSubtle))

                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        itemsIndexed(servers, key = { _, srv -> srv.id }) { idx, srv ->
                            val isCurrent = srv.id == activeServerId
                            ServerDropdownRow(
                                server = srv,
                                selected = isCurrent,
                                modifier = if (idx == initialFocusIdx) {
                                    Modifier.focusRequester(activeServerRowFocus)
                                } else {
                                    Modifier
                                },
                                onClick = {
                                    onToggleServerMenu(false)
                                    if (!isCurrent) {
                                        onSelectServer?.invoke(srv.id)
                                    } else {
                                        runCatching { serverPillFocusRequester.requestFocus() }
                                    }
                                },
                            )
                        }

                        if (onManageServers != null) {
                            item(key = "server-dropdown-divider") {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 2.dp)
                                        .height(1.dp)
                                        .background(FramaTokens.HairlineSubtle),
                                )
                            }
                            item(key = "server-dropdown-manage") {
                                ServerDropdownActionRow(
                                    title = "添加 / 管理服务器",
                                    icon = FramaIconKind.PLUS,
                                    modifier = if (servers.isEmpty()) {
                                        Modifier.focusRequester(manageServersRowFocus)
                                    } else {
                                        Modifier
                                    },
                                    onClick = {
                                        onToggleServerMenu(false)
                                        onManageServers()
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        // Layer 5: Subtle exit guard pill toast.
        if (exitPromptArmed) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 36.dp)
                    .clip(RoundedCornerShape(FramaTokens.PillCorner))
                    .background(FramaTokens.SurfaceOverlay)
                    .border(1.dp, FramaTokens.Hairline, RoundedCornerShape(FramaTokens.PillCorner))
                    .padding(horizontal = 24.dp, vertical = 12.dp),
            ) {
                Text(
                    text = "再按一次返回键退出 Frama",
                    color = FramaTokens.TextPrimary,
                    style = MaterialTheme.typography.titleMedium,
                )
            }
        }
    }
}

@Composable
private fun ServerDropdownRow(
    server: ServerProfile,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    val bg = when {
        focused -> FramaTokens.FocusFill
        selected -> Color(0x28FFFFFF)
        else -> Color(0x14FFFFFF)
    }
    val titleColor = if (focused) FramaTokens.OnFocusFill else FramaTokens.TextPrimary
    val subColor = when {
        focused -> FramaTokens.OnFocusFill.copy(alpha = 0.72f)
        selected -> FramaTokens.AccentGold.copy(alpha = 0.92f)
        else -> FramaTokens.TextSecondary
    }
    val hostText = remember(server.baseUrl) { formatServerDropdownHost(server.baseUrl) }
    val subtitle = buildString {
        if (server.username.isNotBlank()) {
            append(server.username)
            append(" · ")
        }
        append(hostText)
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bg)
            .border(1.dp, if (selected && !focused) Color(0x48FFFFFF) else Color.Transparent, shape)
            .onFocusChanged { focused = it.isFocused || it.hasFocus }
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FramaVectorIcon(
            kind = serverKindIcon(server.serverKind),
            tint = serverKindAccent(server.serverKind),
            size = 16.dp,
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = server.name,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = titleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Text(
                    text = server.serverKind.shortBadge,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (focused) {
                        FramaTokens.OnFocusFill.copy(alpha = 0.68f)
                    } else {
                        serverKindAccent(server.serverKind).copy(alpha = 0.90f)
                    },
                    maxLines = 1,
                )
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelMedium,
                color = subColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (selected) {
            FramaVectorIcon(
                kind = FramaIconKind.CHECK,
                tint = if (focused) FramaTokens.OnFocusFill else FramaTokens.AccentGold,
                size = 15.dp,
            )
        }
    }
}

@Composable
private fun ServerDropdownActionRow(
    title: String,
    icon: FramaIconKind,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    val bg = if (focused) FramaTokens.FocusFill else Color(0x14FFFFFF)
    val fg = if (focused) FramaTokens.OnFocusFill else FramaTokens.TextPrimary
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bg)
            .onFocusChanged { focused = it.isFocused || it.hasFocus }
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FramaVectorIcon(kind = icon, tint = fg, size = 14.dp)
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            color = fg,
            maxLines = 1,
        )
    }
}

@Composable
private fun TopNavPillItem(
    destination: TvDestination,
    selected: Boolean,
    showBadgeDot: Boolean = false,
    focusRequester: FocusRequester,
    downFocusTarget: FocusRequester? = null,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val scaleState = animateFloatAsState(
        targetValue = if (focused) FramaTokens.PosterFocusScale else 1.0f,
        animationSpec = tween(durationMillis = 100),
        label = "navPillScale",
    )
    val shape = RoundedCornerShape(FramaTokens.PillCorner)
    val bg = when {
        focused -> FramaTokens.FocusFill
        else -> Color.Transparent
    }
    val fg = when {
        focused -> FramaTokens.OnFocusFill
        selected -> FramaTokens.TextPrimary
        else -> FramaTokens.TextPrimary.copy(alpha = 0.64f)
    }

    Row(
        modifier = Modifier
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
            .clip(shape)
            .background(bg)
            .drawBehind {
                // Restrained cinema-gold active underline shown only when selected & NOT focused.
                if (selected && !focused) {
                    val barW = 18.dp.toPx()
                    val barH = 2.dp.toPx()
                    val radius = barH * 0.5f
                    drawRoundRect(
                        color = FramaTokens.AccentGold,
                        topLeft = Offset((size.width - barW) * 0.5f, size.height - barH),
                        size = Size(barW, barH),
                        cornerRadius = CornerRadius(radius, radius),
                    )
                }
            }
            .focusRequester(focusRequester)
            .then(
                if (downFocusTarget != null) {
                    Modifier.focusProperties { down = downFocusTarget }
                } else {
                    Modifier
                },
            )
            .onFocusChanged { focused = it.isFocused || it.hasFocus }
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.5.dp),
    ) {
        FramaVectorIcon(kind = destination.icon, tint = fg, size = 14.dp)
        Text(
            text = destination.label,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium),
            color = fg,
            maxLines = 1,
        )
        if (showBadgeDot) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(if (focused) FramaTokens.OnFocusFill else FramaTokens.AccentGold),
            )
        }
    }
}

internal const val HUB_PREVIEW_COLUMNS = 5
internal const val HUB_PREVIEW_ROWS = 2
internal const val HUB_PREVIEW_MAX_ITEMS = HUB_PREVIEW_COLUMNS * HUB_PREVIEW_ROWS
internal const val HUB_PREVIEW_FETCH_DEBOUNCE_MS = 240L

/**
 * Resolve preview items for a library on [LibrariesHubScreen]:
 * - Returns up to 10 items (2x5 full right-pane grid) from Home's `latestSections` (zero extra network)
 *   or from the per-session on-demand preview cache.
 * - Returns `null` when the library has not been fetched yet (e.g., 7th+ library), signaling a single
 *   debounced on-demand fetch while the user pauses on that library.
 */
internal fun resolveHubPreviewItems(
    libraryId: String,
    latestSections: List<HomeSection>,
    cachedPreviews: Map<String, List<MediaCard>>,
): List<MediaCard>? {
    latestSections.firstOrNull { it.id == libraryId }?.items?.takeIf { it.isNotEmpty() }?.let {
        return it.take(HUB_PREVIEW_MAX_ITEMS)
    }
    return cachedPreviews[libraryId]?.take(HUB_PREVIEW_MAX_ITEMS)
}

/**
 * Cinema 3.0 Dual-Pane Libraries Hub:
 * - Left pane: scrollable 232dp library directory rail (scales cleanly to 8~20+ libraries) with strict
 *   single-white-focus discipline (selected-unfocused rail item uses a subtle gold left bar, never white).
 * - Right pane: full 2x5 (10 cards) strict 2:3 poster preview grid. First 6 libraries reuse Home's cached
 *   `latestSections` with zero network requests; 7th+ libraries load 10 items on-demand after a 240ms focus
 *   pause and cache for the session (Emby anti-abuse friendly, zero bulk prefetching).
 */
@Composable
fun LibrariesHubScreen(
    serverName: String,
    libraries: List<MediaLibraryView>,
    latestSections: List<HomeSection> = emptyList(),
    cachedLibraryCounts: Map<String, Int> = emptyMap(),
    cachedLibraryPreviews: Map<String, List<MediaCard>> = emptyMap(),
    lastFocusedLibraryId: String? = null,
    firstRailFocusRequester: FocusRequester = remember { FocusRequester() },
    onLibraryFocused: (String) -> Unit = {},
    onLoadLibraryPreview: (suspend (MediaLibraryView) -> Unit)? = null,
    onOpenLibrary: (MediaLibraryView) -> Unit,
    onOpenItem: (MediaCard) -> Unit = {},
) {
    val initialLibId = remember(libraries, lastFocusedLibraryId) {
        lastFocusedLibraryId?.takeIf { id -> libraries.any { it.id == id } }
            ?: libraries.firstOrNull()?.id
    }
    var selectedLibId by remember(libraries) { mutableStateOf(initialLibId) }
    val selectedLib = libraries.firstOrNull { it.id == selectedLibId } ?: libraries.firstOrNull()
    val enterButtonFocus = remember { FocusRequester() }
    val previewFocusRequesters = remember { List(HUB_PREVIEW_MAX_ITEMS) { FocusRequester() } }
    val firstPreviewCardFocus = previewFocusRequesters.first()
    val railRequesters = remember(libraries, firstRailFocusRequester) {
        libraries.mapIndexed { idx, lib ->
            lib.id to if (idx == 0) firstRailFocusRequester else FocusRequester()
        }.toMap()
    }
    var loadingPreviewForLibId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(libraries.isNotEmpty(), initialLibId) {
        if (libraries.isNotEmpty()) {
            val target = initialLibId?.let { railRequesters[it] } ?: firstRailFocusRequester
            for (attempt in 0 until 4) {
                withFrameNanos { }
                if (runCatching { target.requestFocus() }.isSuccess) break
                delay(25L)
            }
        }
    }

    if (libraries.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = FramaTokens.TopBarInset),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "$serverName 暂无可浏览的媒体库",
                style = MaterialTheme.typography.titleMedium,
                color = FramaTokens.TextSecondary,
            )
        }
        return
    }

    val activeLib = selectedLib ?: libraries.first()
    val resolvedPreview = resolveHubPreviewItems(
        libraryId = activeLib.id,
        latestSections = latestSections,
        cachedPreviews = cachedLibraryPreviews,
    )
    val previewItems = resolvedPreview.orEmpty()
    val cachedCount = cachedLibraryCounts[activeLib.id]?.takeIf { it > 0 }
    val selectedRailRequester = railRequesters[activeLib.id] ?: firstRailFocusRequester

    // Debounced single-library on-demand preview load for 7th+ libraries not preloaded on Home.
    LaunchedEffect(activeLib.id, resolvedPreview == null, onLoadLibraryPreview != null) {
        if (resolvedPreview == null && onLoadLibraryPreview != null) {
            loadingPreviewForLibId = activeLib.id
            delay(HUB_PREVIEW_FETCH_DEBOUNCE_MS)
            try {
                onLoadLibraryPreview(activeLib)
            } finally {
                if (loadingPreviewForLibId == activeLib.id) {
                    loadingPreviewForLibId = null
                }
            }
        } else if (loadingPreviewForLibId == activeLib.id) {
            loadingPreviewForLibId = null
        }
    }
    val isLoadingPreview = resolvedPreview == null && onLoadLibraryPreview != null

    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(
                start = FramaTokens.OverscanHorizontal,
                top = FramaTokens.TopBarInset + 6.dp,
                end = FramaTokens.OverscanHorizontal,
                bottom = 16.dp,
            ),
        horizontalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        // Left scrollable library rail
        Column(
            modifier = Modifier
                .width(232.dp)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "媒体库",
                style = MaterialTheme.typography.headlineMedium,
                color = FramaTokens.TextPrimary,
                modifier = Modifier.padding(start = 6.dp),
            )
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = PaddingValues(top = 2.dp, bottom = 24.dp),
            ) {
                itemsIndexed(libraries, key = { _, it -> it.id }) { idx, lib ->
                    val isSelected = lib.id == activeLib.id
                    val req = if (idx == 0) {
                        firstRailFocusRequester
                    } else {
                        railRequesters.getValue(lib.id)
                    }
                    LibraryHubRailItem(
                        view = lib,
                        selected = isSelected,
                        cachedCount = cachedLibraryCounts[lib.id]?.takeIf { it > 0 },
                        focusRequester = req,
                        rightTarget = if (previewItems.isNotEmpty()) firstPreviewCardFocus else enterButtonFocus,
                        onFocused = {
                            if (selectedLibId != lib.id) {
                                selectedLibId = lib.id
                            }
                            onLibraryFocused(lib.id)
                        },
                        onClick = { onOpenLibrary(lib) },
                    )
                }
            }
        }

        // Hairline divider
        Box(
            modifier = Modifier
                .width(1.dp)
                .fillMaxHeight()
                .background(FramaTokens.HairlineSubtle),
        )

        // Right 2x5 (10-poster) full-height preview stage
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = activeLib.name,
                        style = MaterialTheme.typography.headlineLarge,
                        color = FramaTokens.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val meta = buildString {
                        append(localizeCollectionType(activeLib.collectionType))
                        if (cachedCount != null) {
                            append(" · $cachedCount 部")
                        }
                        if (previewItems.isNotEmpty()) {
                            append(" · 最近入库速览")
                        } else if (isLoadingPreview) {
                            append(" · 正在加载速览…")
                        }
                    }
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.bodyMedium,
                        color = FramaTokens.TextSecondary,
                        maxLines = 1,
                    )
                }

                CinemaActionButton(
                    text = "进入片库",
                    icon = FramaIconKind.CHEVRON_RIGHT,
                    primary = true,
                    modifier = Modifier
                        .focusRequester(enterButtonFocus)
                        .focusProperties {
                            left = selectedRailRequester
                            if (previewItems.isNotEmpty()) {
                                down = firstPreviewCardFocus
                            }
                        },
                    onClick = { onOpenLibrary(activeLib) },
                )
            }

            when {
                previewItems.isNotEmpty() -> {
                    val rows = previewItems.chunked(HUB_PREVIEW_COLUMNS)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        rows.forEachIndexed { rowIdx, rowCards ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                rowCards.forEachIndexed { colIdx, card ->
                                    val globalIdx = rowIdx * HUB_PREVIEW_COLUMNS + colIdx
                                    val belowIdx = globalIdx + HUB_PREVIEW_COLUMNS
                                    val hasSecondRow = rows.size > 1
                                    val downTargetIdx = if (rowIdx == 0 && hasSecondRow) {
                                        minOf(belowIdx, previewItems.lastIndex)
                                    } else {
                                        null
                                    }
                                    CinemaPosterCard(
                                        card = card,
                                        fillWidth = true,
                                        showMetaSubline = false,
                                        focusRequester = previewFocusRequesters[globalIdx],
                                        modifier = Modifier
                                            .weight(1f)
                                            .focusProperties {
                                                up = if (rowIdx == 0) {
                                                    enterButtonFocus
                                                } else {
                                                    previewFocusRequesters[globalIdx - HUB_PREVIEW_COLUMNS]
                                                }
                                                if (downTargetIdx != null) {
                                                    down = previewFocusRequesters[downTargetIdx]
                                                }
                                                if (colIdx == 0) {
                                                    left = selectedRailRequester
                                                }
                                            }
                                            .onPreviewKeyEvent { ev ->
                                                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                                when (ev.key) {
                                                    Key.DirectionRight -> colIdx == HUB_PREVIEW_COLUMNS - 1 || globalIdx == previewItems.lastIndex
                                                    Key.DirectionDown -> downTargetIdx == null
                                                    else -> false
                                                }
                                            },
                                        onClick = { onOpenItem(card) },
                                    )
                                }
                                repeat((HUB_PREVIEW_COLUMNS - rowCards.size).coerceAtLeast(0)) {
                                    Box(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }

                isLoadingPreview -> {
                    // Static zero-animation 2x5 skeleton matching exact poster grid geometry (zero jitter on 3GB TVs)
                    val skelShape = RoundedCornerShape(FramaTokens.CardCorner)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        repeat(HUB_PREVIEW_ROWS) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                repeat(HUB_PREVIEW_COLUMNS) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(FramaTokens.PosterTitleGap),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .aspectRatio(2f / 3f)
                                                .clip(skelShape)
                                                .background(FramaTokens.SurfaceElevated),
                                        )
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth(0.72f)
                                                .height(14.dp)
                                                .clip(RoundedCornerShape(4.dp))
                                                .background(FramaTokens.Surface),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                else -> {
                    // Clean obsidian empty-library state without overlapping text on Emby cover art
                    val fallbackShape = RoundedCornerShape(FramaTokens.PanelCorner)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(220.dp)
                            .clip(fallbackShape)
                            .background(FramaTokens.Surface)
                            .border(1.dp, FramaTokens.HairlineSubtle, fallbackShape)
                            .padding(horizontal = 28.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            FramaVectorIcon(
                                kind = when (activeLib.collectionType?.trim()?.lowercase()) {
                                    "tvshows" -> FramaIconKind.EPISODES
                                    "movies" -> FramaIconKind.PLAY
                                    else -> FramaIconKind.LIBRARY
                                },
                                tint = FramaTokens.AccentGold,
                                size = 28.dp,
                            )
                            Text(
                                text = "「${activeLib.name}」暂无速览影片",
                                style = MaterialTheme.typography.headlineSmall,
                                color = FramaTokens.TextPrimary,
                            )
                            Text(
                                text = "按确定键直接进入片库，或按右键点击「进入片库」查看全部内容与筛选排序",
                                style = MaterialTheme.typography.bodyMedium,
                                color = FramaTokens.TextSecondary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LibraryHubRailItem(
    view: MediaLibraryView,
    selected: Boolean,
    cachedCount: Int?,
    focusRequester: FocusRequester,
    rightTarget: FocusRequester,
    onFocused: () -> Unit,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    val bg = when {
        focused -> FramaTokens.FocusFill
        selected -> Color(0x1EFFFFFF)
        else -> Color.Transparent
    }
    val fg = when {
        focused -> FramaTokens.OnFocusFill
        selected -> FramaTokens.TextPrimary
        else -> FramaTokens.TextPrimary.copy(alpha = 0.78f)
    }
    val subColor = when {
        focused -> FramaTokens.OnFocusFill.copy(alpha = 0.72f)
        selected -> FramaTokens.AccentGold
        else -> FramaTokens.TextSecondary
    }
    val icon = when (view.collectionType?.trim()?.lowercase()) {
        "tvshows" -> FramaIconKind.EPISODES
        "movies" -> FramaIconKind.PLAY
        else -> FramaIconKind.LIBRARY
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bg)
            .drawBehind {
                if (selected && !focused) {
                    val barW = 3.dp.toPx()
                    val barH = size.height * 0.56f
                    drawRoundRect(
                        color = FramaTokens.AccentGold,
                        topLeft = Offset(0f, (size.height - barH) * 0.5f),
                        size = Size(barW, barH),
                        cornerRadius = CornerRadius(barW * 0.5f, barW * 0.5f),
                    )
                }
            }
            .focusRequester(focusRequester)
            .focusProperties { right = rightTarget }
            .onFocusChanged {
                focused = it.isFocused || it.hasFocus
                if (focused) onFocused()
            }
            .clickable(onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FramaVectorIcon(kind = icon, tint = fg, size = 15.dp)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = view.name,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium),
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val subText = if (cachedCount != null) {
                "${localizeCollectionType(view.collectionType)} · $cachedCount 部"
            } else {
                localizeCollectionType(view.collectionType)
            }
            Text(
                text = subText,
                style = MaterialTheme.typography.labelMedium,
                color = subColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
