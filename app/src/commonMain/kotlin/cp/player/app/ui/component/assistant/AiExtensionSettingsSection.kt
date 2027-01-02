package cp.player.app.ui.component.assistant

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import cp.player.app.ai.assistant.AiAssistantController
import cp.player.app.platform.rememberDirectoryPicker
import cp.player.app.ui.component.CpAlertDialog
import cp.player.app.ui.component.SettingsButtonItem
import cp.player.app.ui.component.SettingsClickItem
import cp.player.app.ui.component.SettingsDynamicSection
import cp.player.app.ui.component.SettingsSliderItem
import cp.player.app.ui.component.SettingsSwitchItem
import cp.player.app.ui.component.settingsRowHighlightContent
import cp.player.app.ui.component.settingsSearchTarget
import cp.player.app.ui.util.UiEvents
import cp.player.core.ai.AiConfig
import cp.player.core.ai.AiConfigManager
import cp.player.core.ai.AssistantJsSandbox
import cp.player.core.ai.AssistantShellRunner
import cp.player.core.ai.McpPresets
import cp.player.core.ai.McpServerConfig
import cp.player.core.ai.McpServerPreset
import cp.player.core.ai.McpServerScope
import cp.player.core.ai.McpTransportType
import cp.player.core.util.currentTimeMillis
import kotlinx.coroutines.launch

/**
 * AI 助手扩展与编程能力设置区（收拢在 AI 设置页中，默认零干扰音乐主界面）：
 * - 模型联网总开关 + Tavily / Exa / 自定义多 MCP Server 聚合配置（Pure-Lazy 按需挂载）
 * - SKILL.md 技能导入与开关
 * - 外部文件 / 持久工作区白名单
 * - 桌面端 Shell 命令检查与 QuickJS 沙箱限额
 */
@Composable
internal fun AiExtensionSettingsSection(
    config: AiConfig,
    manager: AiConfigManager,
    targetSettingId: String? = null,
) {
    val controller = remember { AiAssistantController.shared }
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    var editingServer by remember { mutableStateOf<McpServerConfig?>(null) }
    var isEditingExisting by remember { mutableStateOf(false) }

    val tavilyServer = config.mcpServers.firstOrNull {
        it.preset == McpServerPreset.TAVILY || it.serverUrl.contains("mcp.tavily.com", ignoreCase = true)
    }
    val exaServer = config.mcpServers.firstOrNull {
        it.preset == McpServerPreset.EXA || it.serverUrl.contains("mcp.exa.ai", ignoreCase = true)
    }

    val pickSkillDir = rememberDirectoryPicker { dir ->
        if (!dir.isNullOrBlank()) {
            controller.skillManager.importSkillDirectory(dir).fold(
                onSuccess = {
                    controller.refreshSkills()
                    UiEvents.notify("已导入技能：${it.name}")
                },
                onFailure = { UiEvents.notify("导入失败：${it.message ?: "未找到 SKILL.md"}") },
            )
        }
    }

    val pickWorkspaceRoot = rememberDirectoryPicker { dir ->
        if (!dir.isNullOrBlank()) {
            val next = (config.aiAssistantWorkspaceRoots + dir).distinct()
            manager.updateConfig(config.copy(aiAssistantWorkspaceRoots = next))
            controller.refreshKnownWorkspaces()
            UiEvents.notify("已添加工作区目录")
        }
    }

    fun upsertMcpServer(server: McpServerConfig) {
        val exists = config.mcpServers.any { it.id == server.id }
        val next = if (exists) {
            config.mcpServers.map { if (it.id == server.id) server else it }
        } else {
            config.mcpServers + server
        }
        manager.mcpPool.invalidate(server.id)
        manager.updateConfig(config.copy(mcpServers = next))
    }

    fun testMcpServer(server: McpServerConfig) {
        scope.launch {
            manager.mcpPool.listTools(server, forceRefresh = true).fold(
                onSuccess = { tools ->
                    val sample = tools.take(3).joinToString("、") { it.name }
                    val suffix = if (sample.isNotBlank()) "（$sample${if (tools.size > 3) "…" else ""}）" else ""
                    UiEvents.notify("MCP「${server.name}」连通：${tools.size} 个工具$suffix")
                },
                onFailure = { err ->
                    UiEvents.notify("连接失败：${err.message ?: "未知错误"}")
                },
            )
        }
    }

    editingServer?.let { initial ->
        McpServerEditorDialog(
            initial = initial,
            isExisting = isEditingExisting,
            onDismiss = { editingServer = null },
            onSave = { saved ->
                upsertMcpServer(saved)
                editingServer = null
                UiEvents.notify(if (isEditingExisting) "已更新 MCP：${saved.name}" else "已添加 MCP：${saved.name}")
            },
        )
    }

    SettingsDynamicSection(
        title = "联网搜索与 MCP 服务",
    ) {
        item { index, total ->
            SettingsSwitchItem(
                title = "允许模型联网（外部 MCP）",
                subtitle = "开启后允许 AI 搜索与 AI 助手通过已启用的 MCP（如 Tavily / Exa）联网检索网页；关闭后禁止调用外部 MCP",
                icon = Icons.Rounded.Public,
                checked = config.aiWebAccessEnabled,
                onCheckedChange = { manager.updateConfig(config.copy(aiWebAccessEnabled = it)) },
                index = index,
                total = total,
                modifier = Modifier.settingsSearchTarget("ai_web_access", targetSettingId),
            )
        }
        item { index, total ->
            val subtitle = when {
                tavilyServer == null -> "官方远程搜索与正文提取 · 留空 Key 默认走 Keyless 免费模式 · 点击接入"
                !tavilyServer.enabled -> "已停用 · 范围：${tavilyServer.scope.label} · 点击编辑或重新启用"
                else -> {
                    val authLabel = if (tavilyServer.authToken.isNotBlank()) "已填 API Key" else "Keyless 免费模式"
                    "$authLabel · 范围：${tavilyServer.scope.label} · 点击配置"
                }
            }
            SettingsButtonItem(
                text = when {
                    tavilyServer == null -> "一键接入 Tavily MCP"
                    tavilyServer.enabled -> "● Tavily MCP（已接入）"
                    else -> "○ Tavily MCP（已停用）"
                },
                subtitle = subtitle,
                icon = Icons.Rounded.Language,
                index = index,
                total = total,
                modifier = Modifier.settingsSearchTarget("ai_tavily_mcp", targetSettingId),
                onClick = {
                    isEditingExisting = tavilyServer != null
                    editingServer = tavilyServer ?: McpPresets.tavily()
                },
            )
        }
        item { index, total ->
            val subtitle = when {
                exaServer == null -> "官方语义搜索与全文抓取 · 留空 Key 可按免费速率直接调用 · 点击接入"
                !exaServer.enabled -> "已停用 · 范围：${exaServer.scope.label} · 点击编辑或重新启用"
                else -> {
                    val authLabel = if (exaServer.authToken.isNotBlank()) "已填 API Key" else "免费速率模式"
                    "$authLabel · 范围：${exaServer.scope.label} · 点击配置"
                }
            }
            SettingsButtonItem(
                text = when {
                    exaServer == null -> "一键接入 Exa MCP"
                    exaServer.enabled -> "● Exa MCP（已接入）"
                    else -> "○ Exa MCP（已停用）"
                },
                subtitle = subtitle,
                icon = Icons.Rounded.Language,
                index = index,
                total = total,
                modifier = Modifier.settingsSearchTarget("ai_exa_mcp", targetSettingId),
                onClick = {
                    isEditingExisting = exaServer != null
                    editingServer = exaServer ?: McpPresets.exa()
                },
            )
        }
        // 多 MCP Server 聚合管理（Pure-Lazy，显示缓存工具数、启停、编辑、删除与测连）
        config.mcpServers.forEach { server ->
            item { index, total ->
                val cachedCount = manager.mcpPool.cachedToolCount(server.id)
                val cachedError = manager.mcpPool.cachedError(server.id)
                val isActive = server.enabled && config.aiWebAccessEnabled
                val statusHint = when {
                    !config.aiWebAccessEnabled -> "联网总开关已关闭"
                    !server.enabled -> "已停用"
                    cachedCount != null -> "懒加载 · $cachedCount 工具"
                    !cachedError.isNullOrBlank() -> "上次连接失败"
                    else -> "懒加载 · 首轮 ~1 行索引"
                }
                val actionTint = if (isActive) {
                    settingsRowHighlightContent()
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
                SettingsClickItem(
                    title = "${server.name} (${server.effectiveAlias()})",
                    subtitle = "${server.scope.label} · $statusHint · 点击测连",
                    icon = Icons.Rounded.Hub,
                    selected = isActive,
                    mergeSemantics = false,
                    index = index,
                    total = total,
                    modifier = Modifier.settingsSearchTarget("ai_mcp_servers", targetSettingId),
                    onClick = { testMcpServer(server) },
                    trailingContent = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            IconButton(
                                onClick = {
                                    isEditingExisting = true
                                    editingServer = server
                                },
                            ) {
                                Icon(Icons.Rounded.Edit, "编辑 MCP", tint = actionTint)
                            }
                            IconButton(
                                onClick = {
                                    manager.mcpPool.invalidate(server.id)
                                    manager.updateConfig(config.copy(mcpServers = config.mcpServers.filterNot { it.id == server.id }))
                                },
                            ) {
                                Icon(Icons.Rounded.DeleteOutline, "删除 MCP", tint = actionTint)
                            }
                            Switch(
                                checked = server.enabled,
                                onCheckedChange = { enabled ->
                                    manager.updateConfig(
                                        config.copy(
                                            mcpServers = config.mcpServers.map {
                                                if (it.id == server.id) it.copy(enabled = enabled) else it
                                            },
                                        ),
                                    )
                                },
                            )
                        }
                    },
                )
            }
        }
        item { index, total ->
            SettingsButtonItem(
                text = "添加外部 MCP Server…",
                subtitle = "支持多个 Streamable HTTP MCP 并存（按需挂载，不增加无用会话底座开销）",
                icon = Icons.Rounded.Add,
                index = index,
                total = total,
                onClick = {
                    isEditingExisting = false
                    editingServer = McpServerConfig(
                        id = "mcp_${currentTimeMillis()}",
                        name = "",
                        alias = "",
                        enabled = true,
                        transport = McpTransportType.STREAMABLE_HTTP,
                        serverUrl = "",
                        scope = McpServerScope.BOTH,
                        trustReadOnlyHint = true,
                    )
                },
            )
        }
    }

    SettingsDynamicSection(
        title = "AI 扩展与编程",
    ) {
        item { index, total ->
            SettingsSwitchItem(
                title = "原生工具调用（Native Tools）",
                subtitle = "优先使用 API 原生 function calling / tool_use",
                icon = Icons.Rounded.Extension,
                checked = config.aiAssistantNativeToolsEnabled,
                onCheckedChange = { manager.updateConfig(config.copy(aiAssistantNativeToolsEnabled = it)) },
                index = index,
                total = total,
            )
        }
        item { index, total ->
            SettingsSwitchItem(
                title = "提示词工具调用（Prompt Tools）",
                subtitle = "关闭原生工具或接口不支持时，使用 JSON / XML 文本协议调用工具",
                icon = Icons.Rounded.Code,
                checked = config.aiAssistantPromptToolsEnabled,
                onCheckedChange = { manager.updateConfig(config.copy(aiAssistantPromptToolsEnabled = it)) },
                index = index,
                total = total,
            )
        }
        item { index, total ->
            SettingsSwitchItem(
                title = "Prompt Caching（前缀缓存）",
                subtitle = "为 Claude Messages API 启用 cache_control，降低多步调用延迟与费用",
                icon = Icons.Rounded.Hub,
                checked = config.promptCachingEnabled,
                onCheckedChange = { manager.updateConfig(config.copy(promptCachingEnabled = it)) },
                index = index,
                total = total,
            )
        }
        if (config.openAiResponsesApiEnabled) {
            item { index, total ->
                SettingsSwitchItem(
                    title = "Responses API 多轮串联",
                    subtitle = "传递 previous_response_id 复用服务端状态（关闭时无状态传输）",
                    icon = Icons.Rounded.Hub,
                    checked = config.openAiResponsesChainingEnabled,
                    onCheckedChange = { manager.updateConfig(config.copy(openAiResponsesChainingEnabled = it)) },
                    index = index,
                    total = total,
                )
            }
        }
        item { index, total ->
            SettingsSwitchItem(
                title = "SKILL.md 技能加载",
                subtitle = "已安装 ${state.availableSkills.size} 个技能 · 默认懒加载，仅首轮 ~1 行索引",
                icon = Icons.Rounded.Extension,
                checked = config.aiAssistantSkillsEnabled,
                onCheckedChange = { manager.updateConfig(config.copy(aiAssistantSkillsEnabled = it)) },
                index = index,
                total = total,
            )
        }
        if (config.aiAssistantSkillsEnabled) {
            item { index, total ->
                SettingsButtonItem(
                    text = "导入 SKILL 目录…",
                    subtitle = "选择包含 SKILL.md 的文件夹（可在输入框输入 `/` 调用）",
                    icon = Icons.Rounded.Add,
                    index = index,
                    total = total,
                    onClick = pickSkillDir,
                )
            }
        }
        item { index, total ->
            SettingsSwitchItem(
                title = "外部文件与编程工作区",
                subtitle = "启用目录浏览、搜索、读写编辑、移动删除、大纲与命令工具",
                icon = Icons.Rounded.FolderOpen,
                checked = config.aiAssistantFilesEnabled,
                onCheckedChange = { manager.updateConfig(config.copy(aiAssistantFilesEnabled = it)) },
                index = index,
                total = total,
            )
        }
        if (config.aiAssistantFilesEnabled) {
            config.aiAssistantWorkspaceRoots.forEach { root ->
                item { index, total ->
                    SettingsButtonItem(
                        text = root.substringAfterLast('/').substringAfterLast('\\').ifBlank { root },
                        subtitle = "已授权目录 · 点击移除：$root",
                        icon = Icons.Rounded.DeleteOutline,
                        index = index,
                        total = total,
                        onClick = {
                            manager.updateConfig(
                                config.copy(aiAssistantWorkspaceRoots = config.aiAssistantWorkspaceRoots - root),
                            )
                            controller.refreshKnownWorkspaces()
                        },
                    )
                }
            }
            item { index, total ->
                SettingsButtonItem(
                    text = "添加持久授权目录…",
                    subtitle = "也可在助手输入框「+ → 附加外部目录」按会话临时授权",
                    icon = Icons.Rounded.Add,
                    index = index,
                    total = total,
                    onClick = pickWorkspaceRoot,
                )
            }
        }
        if (AssistantShellRunner.isAvailable) {
            item { index, total ->
                SettingsSwitchItem(
                    title = "桌面命令检查（run_checks / verify）",
                    subtitle = "默认 compact 压缩长日志；危险命令始终强制确认",
                    icon = Icons.Rounded.Terminal,
                    checked = config.aiAssistantShellEnabled,
                    onCheckedChange = { manager.updateConfig(config.copy(aiAssistantShellEnabled = it)) },
                    index = index,
                    total = total,
                )
            }
        }
        item { index, total ->
            SettingsSwitchItem(
                title = "QuickJS 沙箱脚本",
                subtitle = if (AssistantJsSandbox.isAvailable) {
                    "隔离执行纯计算/JSON处理（24MB 内存，无文件/网络/JVM 权限）"
                } else {
                    "当前运行环境不可用"
                },
                icon = Icons.Rounded.Code,
                checked = config.aiAssistantJsEnabled && AssistantJsSandbox.isAvailable,
                onCheckedChange = { manager.updateConfig(config.copy(aiAssistantJsEnabled = it)) },
                index = index,
                total = total,
            )
        }
        if (config.aiAssistantJsEnabled && AssistantJsSandbox.isAvailable) {
            item { index, total ->
                SettingsSliderItem(
                    title = "JS 沙箱超时",
                    subtitle = "${config.aiAssistantJsTimeoutSec} 秒（超出自动中断）",
                    value = config.aiAssistantJsTimeoutSec.toFloat(),
                    onValueChange = { manager.updateConfig(config.copy(aiAssistantJsTimeoutSec = it.toInt().coerceIn(1, 15))) },
                    valueRange = 1f..15f,
                    steps = 13,
                    valueLabel = "${config.aiAssistantJsTimeoutSec}s",
                    index = index,
                    total = total,
                )
            }
        }
    }
}

private fun formatHeadersText(headers: Map<String, String>): String =
    headers.entries.joinToString("\n") { (k, v) -> "$k: $v" }

private fun parseHeadersText(raw: String): Map<String, String> {
    val result = LinkedHashMap<String, String>()
    for (line in raw.lineSequence()) {
        val idx = line.indexOf(':')
        if (idx <= 0) continue
        val key = line.substring(0, idx).trim()
        val value = line.substring(idx + 1).trim()
        if (key.isNotEmpty() && value.isNotEmpty()) {
            result[key] = value
        }
    }
    return result
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun McpServerEditorDialog(
    initial: McpServerConfig,
    isExisting: Boolean,
    onDismiss: () -> Unit,
    onSave: (McpServerConfig) -> Unit,
) {
    var preset by remember(initial.id) { mutableStateOf(initial.preset) }
    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var alias by remember(initial.id) { mutableStateOf(initial.alias) }
    var url by remember(initial.id) { mutableStateOf(initial.serverUrl) }
    var token by remember(initial.id) { mutableStateOf(initial.authToken) }
    var scope by remember(initial.id) { mutableStateOf(initial.scope) }
    var trustReadOnly by remember(initial.id) { mutableStateOf(initial.trustReadOnlyHint) }
    var enabled by remember(initial.id) { mutableStateOf(initial.enabled) }
    var headersText by remember(initial.id) { mutableStateOf(formatHeadersText(initial.customHeaders)) }

    fun applyPreset(target: McpServerPreset) {
        preset = target
        when (target) {
            McpServerPreset.TAVILY -> {
                val p = McpPresets.tavily(apiKey = token, id = initial.id, scope = scope)
                name = p.name
                alias = p.alias
                url = p.serverUrl
                headersText = formatHeadersText(p.customHeaders)
                trustReadOnly = true
            }
            McpServerPreset.EXA -> {
                val p = McpPresets.exa(apiKey = token, id = initial.id, scope = scope)
                name = p.name
                alias = p.alias
                url = p.serverUrl
                headersText = formatHeadersText(p.customHeaders)
                trustReadOnly = true
            }
            McpServerPreset.CUSTOM -> Unit
        }
    }

    val tokenHelper = when (preset) {
        McpServerPreset.TAVILY -> "留空时自动注入 X-Tavily-Access-Mode: keyless（免费模式）；填写 API Key 后改为 Bearer 鉴权"
        McpServerPreset.EXA -> "可选：留空可按 Exa 免费速率调用；填写 API Key 后提升限额"
        McpServerPreset.CUSTOM -> "可选：填写后自动附加 Authorization: Bearer <Token>"
    }

    CpAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isExisting) "配置 MCP Server" else "添加 MCP Server") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!isExisting) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        FilterChip(
                            selected = preset == McpServerPreset.TAVILY,
                            onClick = { applyPreset(McpServerPreset.TAVILY) },
                            label = { Text("Tavily") },
                        )
                        FilterChip(
                            selected = preset == McpServerPreset.EXA,
                            onClick = { applyPreset(McpServerPreset.EXA) },
                            label = { Text("Exa") },
                        )
                        FilterChip(
                            selected = preset == McpServerPreset.CUSTOM,
                            onClick = { applyPreset(McpServerPreset.CUSTOM) },
                            label = { Text("自定义") },
                        )
                    }
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = alias,
                    onValueChange = { alias = it },
                    label = { Text("别名（英文，如 tavily / exa）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("Streamable HTTP 地址") },
                    placeholder = { Text("https://.../mcp") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = { Text("API Key / Bearer Token（可选）") },
                    supportingText = { Text(tokenHelper) },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("挂载范围", style = MaterialTheme.typography.labelMedium)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    McpServerScope.entries.forEach { entry ->
                        FilterChip(
                            selected = scope == entry,
                            onClick = { scope = entry },
                            label = { Text(entry.label) },
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "信任只读工具（免审批 / Ask 可用）",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(checked = trustReadOnly, onCheckedChange = { trustReadOnly = it })
                }
                OutlinedTextField(
                    value = headersText,
                    onValueChange = { headersText = it },
                    label = { Text("自定义请求头（可选，每行 Key: Value）") },
                    placeholder = { Text("X-Tavily-Access-Mode: keyless") },
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank() && (url.trim().startsWith("http://") || url.trim().startsWith("https://")),
                onClick = {
                    val parsedHeaders = parseHeadersText(headersText)
                    val cleanUrl = url.trim()
                    val cleanToken = token.trim()
                    val resolved = when {
                        preset == McpServerPreset.TAVILY || cleanUrl.contains("mcp.tavily.com", ignoreCase = true) -> {
                            McpPresets.tavily(
                                apiKey = cleanToken,
                                id = initial.id,
                                enabled = enabled,
                                scope = scope,
                                serverUrl = cleanUrl,
                                extraHeaders = parsedHeaders,
                                trustReadOnlyHint = trustReadOnly,
                            ).copy(
                                name = name.trim(),
                                alias = alias.trim().ifBlank { "tavily" },
                            )
                        }
                        preset == McpServerPreset.EXA || cleanUrl.contains("mcp.exa.ai", ignoreCase = true) -> {
                            McpPresets.exa(
                                apiKey = cleanToken,
                                id = initial.id,
                                enabled = enabled,
                                scope = scope,
                                serverUrl = cleanUrl,
                                extraHeaders = parsedHeaders,
                                trustReadOnlyHint = trustReadOnly,
                            ).copy(
                                name = name.trim(),
                                alias = alias.trim().ifBlank { "exa" },
                            )
                        }
                        else -> McpServerConfig(
                            id = initial.id,
                            name = name.trim(),
                            alias = alias.trim(),
                            enabled = enabled,
                            transport = McpTransportType.STREAMABLE_HTTP,
                            serverUrl = cleanUrl,
                            authToken = cleanToken,
                            customHeaders = parsedHeaders,
                            scope = scope,
                            trustReadOnlyHint = trustReadOnly,
                            description = initial.description,
                            preset = McpServerPreset.CUSTOM,
                        )
                    }
                    onSave(resolved)
                },
            ) {
                Text(if (isExisting) "保存" else "添加")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
