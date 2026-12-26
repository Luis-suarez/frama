package io.github.luissuarez.frama.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.luissuarez.frama.domain.EmbyRepository
import io.github.luissuarez.frama.domain.EndpointProbeResult
import io.github.luissuarez.frama.domain.ServerEndpoint
import io.github.luissuarez.frama.domain.ServerProfile
import io.github.luissuarez.frama.domain.UserProfile
import io.github.luissuarez.frama.domain.redactSensitiveText
import io.github.luissuarez.frama.ui.theme.FramaTokens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal fun LazyListScope.settingsServersSection(
    servers: List<ServerProfile>,
    profiles: List<UserProfile>,
    confirmRemoveServerId: String?,
    onConfirmRemoveServerIdChange: (String?) -> Unit,
    addServerFocus: FocusRequester,
    newProfileName: String,
    onNewProfileNameChange: (String) -> Unit,
    editingProfileName: Boolean,
    onEditingProfileNameChange: (Boolean) -> Unit,
    focusManager: FocusManager,
    keyboardController: SoftwareKeyboardController?,
    onAddServer: () -> Unit,
    onSwitchServer: (String) -> Unit,
    onRemoveServer: (String) -> Unit,
    onSwitchProfile: (String) -> Unit,
    onCreateProfile: (String) -> Unit,
) {
    item(key = "srv-header") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("服务器", style = MaterialTheme.typography.headlineMedium)
                Text(
                    text = "已连接 ${servers.size} 台影视服务器（支持 Emby / Jellyfin / Plex / 飞牛）",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            CinemaActionButton(
                text = "添加服务器",
                icon = FramaIconKind.PLUS,
                primary = true,
                modifier = Modifier.focusRequester(addServerFocus),
                onClick = onAddServer,
            )
        }
    }

    items(servers, key = { it.id }) { srv ->
        val isConfirming = confirmRemoveServerId == srv.id
        SettingsRowTile(highlighted = srv.isActive) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ServerKindBadge(kind = srv.serverKind, compact = true)
                    Text(
                        text = srv.name,
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (srv.isActive) {
                        CinemaBadge(text = "当前使用", accent = true)
                    }
                    if (!srv.proxyUrl.isNullOrBlank()) {
                        CinemaBadge(text = "HTTP 代理", accent = false)
                    }
                }
                Text(
                    text = buildString {
                        append("${srv.username} · ${redactSensitiveText(srv.baseUrl)}")
                        srv.proxyUrl?.takeIf { it.isNotBlank() }?.let { proxy ->
                            append(" · 代理 ${redactSensitiveText(proxy)}")
                        }
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!srv.isActive) {
                    CinemaActionButton(
                        text = "切换",
                        primary = true,
                        onClick = {
                            onConfirmRemoveServerIdChange(null)
                            onSwitchServer(srv.id)
                        },
                    )
                }
                if (isConfirming) {
                    CinemaActionButton(
                        text = "确认删除",
                        primary = true,
                        onClick = {
                            onConfirmRemoveServerIdChange(null)
                            onRemoveServer(srv.id)
                        },
                    )
                    CinemaActionButton(
                        text = "取消",
                        primary = false,
                        onClick = { onConfirmRemoveServerIdChange(null) },
                    )
                } else {
                    CinemaActionButton(
                        text = "删除",
                        icon = FramaIconKind.TRASH,
                        primary = false,
                        onClick = { onConfirmRemoveServerIdChange(srv.id) },
                    )
                }
            }
        }
    }

    if (profiles.isNotEmpty()) {
        item(key = "family-profiles-card") {
            SettingsRowTile(highlighted = false) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("家庭成员空间", style = MaterialTheme.typography.titleLarge)
                        Text(
                            text = "按成员物理隔离服务器账号、播放偏好、观看进度与离线队列",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        contentPadding = PaddingValues(vertical = 2.dp),
                    ) {
                        items(profiles, key = { it.id }) { prof ->
                            CinemaFocusableChip(
                                title = prof.name,
                                subtitle = if (prof.isActive) "当前空间" else "点击切换",
                                selected = prof.isActive,
                                onClick = {
                                    if (!prof.isActive) {
                                        onSwitchProfile(prof.id)
                                    }
                                },
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = newProfileName,
                            onValueChange = { onNewProfileNameChange(it.take(24)) },
                            readOnly = !editingProfileName,
                            label = { Text("新建成员空间名称（按确定键输入）") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(
                                onDone = {
                                    onEditingProfileNameChange(false)
                                    keyboardController?.hide()
                                },
                            ),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = FramaTokens.FocusBorder,
                                unfocusedBorderColor = FramaTokens.Hairline,
                                focusedTextColor = FramaTokens.TextPrimary,
                                unfocusedTextColor = FramaTokens.TextPrimary,
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .tvConfirmToEditTextField(
                                    focusManager = focusManager,
                                    editing = editingProfileName,
                                    textEmpty = newProfileName.isEmpty(),
                                    onEditingChanged = onEditingProfileNameChange,
                                    onShowKeyboard = { keyboardController?.show() },
                                    onHideKeyboard = { keyboardController?.hide() },
                                ),
                        )
                        CinemaActionButton(
                            text = "新建并切换",
                            icon = FramaIconKind.PLUS,
                            primary = false,
                            enabled = newProfileName.trim().isNotEmpty(),
                            onClick = {
                                val clean = newProfileName.trim()
                                if (clean.isNotEmpty()) {
                                    onNewProfileNameChange("")
                                    onCreateProfile(clean)
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

internal fun LazyListScope.settingsRoutesSection(
    activeServer: ServerProfile,
    proxyUrlDraft: String,
    editingProxyUrl: Boolean,
    testingProxy: Boolean,
    savingProxy: Boolean,
    endpoints: List<ServerEndpoint>,
    probeResults: Map<String, EndpointProbeResult>,
    probingRoutes: Boolean,
    newRouteLabel: String,
    newRouteUrl: String,
    editingRouteLabel: Boolean,
    editingRouteUrl: Boolean,
    scope: CoroutineScope,
    repository: EmbyRepository,
    focusManager: FocusManager,
    keyboardController: SoftwareKeyboardController?,
    onProxyUrlDraftChange: (String) -> Unit,
    onEditingProxyUrlChange: (Boolean) -> Unit,
    onTestingProxyChange: (Boolean) -> Unit,
    onSavingProxyChange: (Boolean) -> Unit,
    onUpdateServerProxy: suspend (serverId: String, proxyUrl: String?) -> ServerProfile,
    onProbingChange: (Boolean) -> Unit,
    onProbeResultsChange: (Map<String, EndpointProbeResult>) -> Unit,
    onEndpointsChange: (List<ServerEndpoint>) -> Unit,
    onStatusBanner: (String) -> Unit,
    onNewRouteLabelChange: (String) -> Unit,
    onNewRouteUrlChange: (String) -> Unit,
    onEditingRouteLabelChange: (Boolean) -> Unit,
    onEditingRouteUrlChange: (Boolean) -> Unit,
    onSelectEndpoint: (serverId: String, rawUrl: String) -> Unit,
) {
    item(key = "proxy-card") {
        val activeProxy = activeServer.proxyUrl?.takeIf { it.isNotBlank() }
        val proxyInputFocus = remember { FocusRequester() }
        val proxyTestFocus = remember { FocusRequester() }
        val saveProxyAction: () -> Unit = {
            val cleaned = proxyUrlDraft.trim().takeIf { it.isNotEmpty() }
            keyboardController?.hide()
            scope.launch {
                onSavingProxyChange(true)
                runCatching { onUpdateServerProxy(activeServer.id, cleaned) }
                    .onSuccess { updated ->
                        onProxyUrlDraftChange(updated.proxyUrl.orEmpty())
                        onStatusBanner(
                            if (updated.proxyUrl.isNullOrBlank()) {
                                "已恢复「${updated.name}」直连模式"
                            } else {
                                "已保存「${updated.name}」专属代理：${updated.proxyUrl}"
                            },
                        )
                    }
                    .onFailure { err ->
                        onStatusBanner("保存代理失败：${err.message ?: "代理地址格式无效"}")
                    }
                onSavingProxyChange(false)
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(FramaTokens.Surface)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("网络代理（仅当前账号）", style = MaterialTheme.typography.headlineMedium)
                        CinemaBadge(
                            text = if (activeProxy != null) "HTTP 代理" else "直连",
                            accent = activeProxy != null,
                        )
                    }
                    Text(
                        text = if (activeProxy != null) {
                            "${activeServer.name} · 当前出口：${redactSensitiveText(activeProxy)}"
                        } else {
                            "${activeServer.name} · 当前直连，其他服务器不受影响"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }

            OutlinedTextField(
                value = proxyUrlDraft,
                onValueChange = onProxyUrlDraftChange,
                readOnly = !editingProxyUrl,
                placeholder = { Text("无密码 HTTP 代理，如 192.168.1.10:7890（留空直连）", maxLines = 1) },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(
                    onDone = {
                        onEditingProxyUrlChange(false)
                        keyboardController?.hide()
                    },
                ),
                colors = cinemaTextFieldColors(),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(proxyInputFocus)
                    .focusProperties {
                        down = proxyTestFocus
                    }
                    .tvConfirmToEditTextField(
                        focusManager = focusManager,
                        editing = editingProxyUrl,
                        textEmpty = proxyUrlDraft.isEmpty(),
                        onEditingChanged = onEditingProxyUrlChange,
                        downTarget = proxyTestFocus,
                        onShowKeyboard = { keyboardController?.show() },
                        onHideKeyboard = { keyboardController?.hide() },
                    ),
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CinemaActionButton(
                    text = if (testingProxy) "测试中…" else "测试连接",
                    icon = FramaIconKind.REFRESH,
                    primary = false,
                    enabled = !testingProxy && !savingProxy,
                    modifier = Modifier
                        .focusRequester(proxyTestFocus)
                        .focusProperties { up = proxyInputFocus },
                    onClick = {
                        keyboardController?.hide()
                        val candidate = proxyUrlDraft.trim().takeIf { it.isNotEmpty() }
                        scope.launch {
                            onTestingProxyChange(true)
                            runCatching { repository.testServerProxy(activeServer.id, candidate) }
                                .onSuccess { res ->
                                    if (res.reachable) {
                                        onStatusBanner("${res.label} 连通正常（${res.latencyMs ?: 0} ms），原配置未改动")
                                    } else {
                                        onStatusBanner("${res.label} 不可达：${res.errorDetail ?: "连接失败"}（已保留原配置）")
                                    }
                                }
                                .onFailure { err ->
                                    onStatusBanner("测试失败：${err.message ?: "代理地址无效"}（已保留原配置）")
                                }
                            onTestingProxyChange(false)
                        }
                    },
                )
                CinemaActionButton(
                    text = if (savingProxy) "保存中…" else "保存",
                    primary = true,
                    enabled = !savingProxy && !testingProxy,
                    modifier = Modifier.focusProperties { up = proxyInputFocus },
                    onClick = saveProxyAction,
                )
                if (activeProxy != null || proxyUrlDraft.isNotBlank()) {
                    CinemaActionButton(
                        text = "恢复直连",
                        primary = false,
                        enabled = !savingProxy && !testingProxy,
                        modifier = Modifier.focusProperties { up = proxyInputFocus },
                        onClick = {
                            keyboardController?.hide()
                            scope.launch {
                                onSavingProxyChange(true)
                                runCatching { onUpdateServerProxy(activeServer.id, null) }
                                    .onSuccess { updated ->
                                        runCatching { proxyTestFocus.requestFocus() }
                                        onProxyUrlDraftChange("")
                                        onStatusBanner("已清除「${updated.name}」代理，恢复直连")
                                    }
                                    .onFailure { err ->
                                        onStatusBanner("清除代理失败：${err.message ?: "请重试"}")
                                    }
                                onSavingProxyChange(false)
                            }
                        },
                    )
                }
            }

            Text(
                text = "当前仅支持无密码 HTTP 代理（如 http://192.168.1.10:7890）。代理不可用时将停止连接，绝不回退直连；远端域名解析委托给该代理。",
                style = MaterialTheme.typography.labelMedium,
                color = FramaTokens.TextMuted,
            )
        }
    }

    item(key = "routes-header") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("线路测速", style = MaterialTheme.typography.headlineMedium)
                Text(
                    text = "${activeServer.name} · 支持直连与多条中转反代地址一键测速（已配代理时经由代理测速）",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            CinemaActionButton(
                text = if (probingRoutes) "测速中…" else "一键测速",
                icon = FramaIconKind.REFRESH,
                primary = true,
                enabled = !probingRoutes,
                onClick = {
                    scope.launch {
                        onProbingChange(true)
                        runCatching { repository.probeServerEndpoints(activeServer.id) }
                            .onSuccess { results ->
                                onProbeResultsChange(results.associateBy { it.baseUrl })
                                onEndpointsChange(
                                    runCatching {
                                        repository.listServerEndpoints(activeServer.id)
                                    }.getOrDefault(endpoints),
                                )
                                val fastest = results.firstOrNull { it.reachable }
                                onStatusBanner(
                                    if (fastest != null) {
                                        "最快可用线路：${fastest.label}（${fastest.latencyMs ?: 0} ms）"
                                    } else {
                                        "暂无可用线路，请检查网络或地址"
                                    },
                                )
                            }
                            .onFailure { err ->
                                onStatusBanner("测速失败：${err.message ?: "网络异常"}")
                            }
                        onProbingChange(false)
                    }
                },
            )
        }
    }

    items(endpoints, key = { it.id }) { ep ->
        val liveProbe = probeResults[ep.baseUrl]
        val latencyMs = liveProbe?.latencyMs ?: ep.lastLatencyMs
        val unreachable = liveProbe != null && !liveProbe.reachable
        val latencyText = when {
            unreachable -> liveProbe?.errorDetail?.take(22) ?: "不可达"
            latencyMs != null -> "$latencyMs ms"
            else -> "未测速"
        }
        val latencyColor = when {
            unreachable -> FramaTokens.Error
            latencyMs == null -> FramaTokens.TextMuted
            latencyMs <= 120L -> FramaTokens.Success
            latencyMs <= 350L -> FramaTokens.AccentGold
            else -> FramaTokens.Error
        }

        SettingsRowTile(highlighted = ep.isActiveUrl) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = ep.label,
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (ep.isActiveUrl) {
                        CinemaBadge(text = "使用中", accent = true)
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(latencyColor),
                        )
                        Text(
                            text = latencyText,
                            style = MaterialTheme.typography.labelMedium,
                            color = latencyColor,
                        )
                    }
                }
                Text(
                    text = redactSensitiveText(ep.baseUrl),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (!ep.isActiveUrl) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CinemaActionButton(
                        text = "切换",
                        primary = true,
                        onClick = { onSelectEndpoint(activeServer.id, ep.baseUrl) },
                    )
                    CinemaActionButton(
                        text = "移除",
                        primary = false,
                        onClick = {
                            scope.launch {
                                runCatching {
                                    repository.removeServerEndpoint(activeServer.id, ep.id)
                                }.onSuccess { updated ->
                                    onEndpointsChange(updated)
                                    onStatusBanner("已移除线路「${ep.label}」")
                                }.onFailure { err ->
                                    onStatusBanner(err.message ?: "移除失败")
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    item(key = "routes-add") {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(FramaTokens.Surface)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("添加备用线路", style = MaterialTheme.typography.titleLarge)
            val submitRoute: () -> Unit = {
                if (newRouteUrl.isBlank()) {
                    onStatusBanner("请先填写备用线路地址")
                } else {
                    keyboardController?.hide()
                    scope.launch {
                        runCatching {
                            repository.addServerEndpoint(
                                serverId = activeServer.id,
                                label = newRouteLabel,
                                rawUrl = newRouteUrl,
                            )
                        }.onSuccess { updated ->
                            onEndpointsChange(updated)
                            onNewRouteLabelChange("")
                            onNewRouteUrlChange("")
                            onStatusBanner("已添加备用线路")
                        }.onFailure { err ->
                            onStatusBanner("添加失败：${err.message ?: "地址无效"}")
                        }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = newRouteLabel,
                    onValueChange = onNewRouteLabelChange,
                    readOnly = !editingRouteLabel,
                    placeholder = { Text("线路名", maxLines = 1) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            onEditingRouteLabelChange(false)
                            keyboardController?.hide()
                        },
                    ),
                    colors = cinemaTextFieldColors(),
                    modifier = Modifier
                        .weight(0.28f)
                        .tvConfirmToEditTextField(
                            focusManager = focusManager,
                            editing = editingRouteLabel,
                            textEmpty = newRouteLabel.isEmpty(),
                            onEditingChanged = onEditingRouteLabelChange,
                            onShowKeyboard = { keyboardController?.show() },
                            onHideKeyboard = { keyboardController?.hide() },
                        ),
                )
                OutlinedTextField(
                    value = newRouteUrl,
                    onValueChange = onNewRouteUrlChange,
                    readOnly = !editingRouteUrl,
                    placeholder = { Text("备用地址（https://...）", maxLines = 1) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            onEditingRouteUrlChange(false)
                            submitRoute()
                        },
                    ),
                    colors = cinemaTextFieldColors(),
                    modifier = Modifier
                        .weight(0.72f)
                        .tvConfirmToEditTextField(
                            focusManager = focusManager,
                            editing = editingRouteUrl,
                            textEmpty = newRouteUrl.isEmpty(),
                            onEditingChanged = onEditingRouteUrlChange,
                            onShowKeyboard = { keyboardController?.show() },
                            onHideKeyboard = { keyboardController?.hide() },
                        ),
                )
                CinemaActionButton(
                    text = "保存",
                    primary = false,
                    onClick = submitRoute,
                )
            }
        }
    }
}
