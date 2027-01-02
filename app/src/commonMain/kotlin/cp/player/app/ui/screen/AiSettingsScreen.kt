package cp.player.app.ui.screen

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import cp.player.app.ai.assistant.AiAssistantController
import cp.player.app.i18n.cpStrings
import cp.player.app.presentation.navigation.AppRoute
import cp.player.app.presentation.navigation.AppRoute.AiSettingsSection
import cp.player.app.ui.a2ui.rememberA2uiEntryEnabled
import cp.player.app.ui.component.CpRouteScaffold
import cp.player.app.ui.component.SettingsButtonItem
import cp.player.app.ui.component.SettingsClickItem
import cp.player.app.ui.component.SettingsDynamicSection
import cp.player.app.ui.component.SettingsHeroCard
import cp.player.app.ui.component.SettingsNote
import cp.player.app.ui.component.SettingsNoteEmphasis
import cp.player.app.ui.component.SettingsPage
import cp.player.app.ui.component.SettingsSection
import cp.player.app.ui.component.SettingsSwitchItem
import cp.player.app.ui.component.settingsSearchTarget
import cp.player.app.ui.feedback.CpHaptic
import cp.player.app.ui.feedback.LocalCpHaptics
import cp.player.app.ui.navigation.LocalAppNavigator
import cp.player.app.ui.navigation.RoutePage
import cp.player.core.ai.AiApiFormat
import cp.player.core.ai.AiConfigManager
import cp.player.core.ai.AiFeatureId
import cp.player.core.ai.AiProviderType
import kotlinx.coroutines.launch

internal fun formatAiTokenCount(n: Long): String =
    if (n >= 10_000) "${n / 10_000}.${(n % 10_000) / 1_000} 万" else n.toString()

internal fun formatAiContextLimit(tokens: Int): String = when {
    tokens <= 0 -> "默认"
    tokens >= 1_000_000 && tokens % 1_000_000 == 0 -> "${tokens / 1_000_000}M"
    tokens >= 1_000 -> "${tokens / 1_000}K"
    else -> "$tokens"
}

private fun targetSectionFor(targetSettingId: String?): AiSettingsSection? = when (targetSettingId) {
    "ai_provider", "ai_responses_api", "ai_custom_presets" -> AiSettingsSection.Providers
    "ai_expressive_motion", "ai_reasoning_effort", "ai_max_context" -> AiSettingsSection.Models
    "ai_karaoke_alignment",
    "ai_lyrics_translation",
    "ai_queue_continue",
    "ai_annual_insights",
    "ai_assistant",
    -> AiSettingsSection.Features
    "ai_web_access",
    "ai_mcp_servers",
    "ai_tavily_mcp",
    "ai_exa_mcp",
    -> AiSettingsSection.Extensions
    "ai_test_connection",
    "ai_debug_logging",
    -> AiSettingsSection.Diagnostics
    else -> null
}

/**
 * AI 服务设置总览页。
 *
 * 与 DSP 音效（[AudioEffectSettingsScreen]）采用相同的入口与二级界面模式：
 * 本页嵌入设置页右栏（标准 [SettingsHeroCard] + [SettingsSection]），
 * 点击各分类入口通过 `navigator.push(AppRoute.AiSettingsSubPage(...))` 打开独立路由子页，
 * 完整享有原生 push/pop 转场动画与全应用统一的顶栏返回键，绝不在右栏内自绘返回键。
 */
class AiSettingsScreen(private val targetSettingId: String? = null) : RoutePage {

    @Composable
    override fun Content() {
        val navigator = LocalAppNavigator.current
        val s = cpStrings()
        val manager = remember { AiConfigManager.instance }
        val config by manager.configFlow.collectAsState()
        val a2uiEntryEnabled = rememberA2uiEntryEnabled()
        val usageSnapshot by manager.usage.snapshot.collectAsState()
        val assistantState by remember { AiAssistantController.shared.state }.collectAsState()
        val scope = rememberCoroutineScope()
        val haptics = LocalCpHaptics.current

        var isTesting by remember { mutableStateOf(false) }
        var testResult by remember { mutableStateOf<String?>(null) }
        var testIsSuccess by remember { mutableStateOf<Boolean?>(null) }

        val resolvedApiFormat = config.effectiveApiFormat()
        val activeCustomPreset = config.activeCustomPreset()
        val activeSourceLabel = activeCustomPreset?.name ?: s.ai.providerName(config.provider)
        val matchedSection = targetSectionFor(targetSettingId)

        fun openSubPage(section: AiSettingsSection) {
            val forwardedTarget = targetSettingId.takeIf { matchedSection == section }
            navigator.push(AppRoute.AiSettingsSubPage(section = section, targetSettingId = forwardedTarget))
        }

        fun confirmHaptic() {
            if (config.hapticFeedback) haptics.perform(CpHaptic.Confirm)
        }

        CpRouteScaffold(
            title = s.ai.settingsTitle,
            onBack = { navigator.pop() },
        ) { pageModifier ->
            SettingsPage(pageModifier) {
                SettingsHeroCard(
                    title = when {
                        !config.enabled -> s.ai.heroDisabled
                        !config.hasValidCredentials() -> s.ai.heroNoKey
                        else -> config.model
                    },
                    subtitle = if (config.enabled) {
                        buildString {
                            append(activeSourceLabel)
                            append(" · ")
                            append(s.ai.apiFormatName(resolvedApiFormat))
                            if (config.openAiResponsesApiEnabled && resolvedApiFormat == AiApiFormat.OPENAI) {
                                append(" (Responses)")
                            }
                        }
                    } else {
                        s.ai.masterNote
                    },
                    icon = Icons.Rounded.Tune,
                    badgeText = if (config.enabled && config.hasValidCredentials()) activeSourceLabel else null,
                )

                SettingsSection(s.ai.sectionMaster) {
                    SettingsSwitchItem(
                        title = s.ai.masterTitle,
                        subtitle = s.ai.masterNote,
                        checked = config.enabled,
                        onCheckedChange = { manager.updateConfig(config.copy(enabled = it)) },
                        index = 0,
                        total = 1,
                    )
                }

                if (!config.enabled) {
                    SettingsNote(s.ai.settingsIntro)
                    return@SettingsPage
                }

                val keyStateText = when {
                    config.provider == AiProviderType.OLLAMA -> "本地无需 Key"
                    config.apiKey.isNotBlank() -> "已配置 Key"
                    else -> "未配置 API Key"
                }
                val allFeatures = buildList {
                    add(AiFeatureId.LYRICS_TRANSLATION to "翻译")
                    add(AiFeatureId.AI_SEARCH to "搜索")
                    add(AiFeatureId.KARAOKE_ALIGNMENT to "逐字对齐")
                    add(AiFeatureId.QUEUE_CONTINUE to "续播")
                    add(AiFeatureId.ANNUAL_INSIGHTS to "年度总结")
                    add(AiFeatureId.AI_ASSISTANT to "助手")
                    if (a2uiEntryEnabled) add(AiFeatureId.A2UI_DJ_DESK to "DJ 台")
                }
                val activeLabels = allFeatures.filter { config.isFeatureEnabled(it.first) }.map { it.second }
                val featuresSummary = if (activeLabels.isEmpty()) {
                    "全部已关闭"
                } else {
                    "已开启 ${activeLabels.size}/${allFeatures.size} 项（${activeLabels.take(4).joinToString("、")}${if (activeLabels.size > 4) "…" else ""}）"
                }
                val mcpCount = config.effectiveMcpServers().size
                val customCountSuffix = if (config.customPresets.isNotEmpty()) " · ${config.customPresets.size} 个自定义" else ""

                SettingsSection("模型与连接") {
                    SettingsClickItem(
                        title = s.ai.sectionConnection,
                        subtitle = "$activeSourceLabel · $keyStateText$customCountSuffix",
                        icon = Icons.Rounded.Link,
                        showChevron = true,
                        subtitleMaxLines = 2,
                        modifier = if (matchedSection == AiSettingsSection.Providers && targetSettingId != null) {
                            Modifier.settingsSearchTarget(targetSettingId, targetSettingId)
                        } else {
                            Modifier
                        },
                        index = 0,
                        total = 2,
                        onClick = { openSubPage(AiSettingsSection.Providers) },
                    )
                    SettingsClickItem(
                        title = "模型与参数",
                        subtitle = "${config.model} · 推理:${config.reasoningEffort.shortLabel} · 上下文:${formatAiContextLimit(config.maxContextTokens)}",
                        icon = Icons.Rounded.AutoAwesome,
                        showChevron = true,
                        subtitleMaxLines = 2,
                        modifier = if (matchedSection == AiSettingsSection.Models && targetSettingId != null) {
                            Modifier.settingsSearchTarget(targetSettingId, targetSettingId)
                        } else {
                            Modifier
                        },
                        index = 1,
                        total = 2,
                        onClick = { openSubPage(AiSettingsSection.Models) },
                    )
                }

                SettingsSection("能力与扩展") {
                    SettingsClickItem(
                        title = "AI 功能",
                        subtitle = featuresSummary,
                        icon = Icons.Rounded.Tune,
                        showChevron = true,
                        subtitleMaxLines = 2,
                        modifier = if (matchedSection == AiSettingsSection.Features && targetSettingId != null) {
                            Modifier.settingsSearchTarget(targetSettingId, targetSettingId)
                        } else {
                            Modifier
                        },
                        index = 0,
                        total = 2,
                        onClick = { openSubPage(AiSettingsSection.Features) },
                    )
                    SettingsClickItem(
                        title = "扩展与工具",
                        subtitle = "联网:${if (config.aiWebAccessEnabled) "开" else "关"} · MCP $mcpCount 个 · 技能 ${assistantState.availableSkills.size} 个 · 工作区 ${config.aiAssistantWorkspaceRoots.size} 个",
                        icon = Icons.Rounded.Extension,
                        showChevron = true,
                        subtitleMaxLines = 2,
                        modifier = if (matchedSection == AiSettingsSection.Extensions && targetSettingId != null) {
                            Modifier.settingsSearchTarget(targetSettingId, targetSettingId)
                        } else {
                            Modifier
                        },
                        index = 1,
                        total = 2,
                        onClick = { openSubPage(AiSettingsSection.Extensions) },
                    )
                }

                SettingsSection("用量与诊断") {
                    SettingsClickItem(
                        title = "用量与诊断",
                        subtitle = "近 30 天 约 ${formatAiTokenCount(usageSnapshot.windowTokens)} tokens · 连通测试与调试原文",
                        icon = Icons.Rounded.Speed,
                        showChevron = true,
                        subtitleMaxLines = 2,
                        modifier = if (matchedSection == AiSettingsSection.Diagnostics && targetSettingId != null) {
                            Modifier.settingsSearchTarget(targetSettingId, targetSettingId)
                        } else {
                            Modifier
                        },
                        index = 0,
                        total = 1,
                        onClick = { openSubPage(AiSettingsSection.Diagnostics) },
                    )
                }

                SettingsDynamicSection("快捷操作") {
                    if (config.aiAssistantEnabled) {
                        item { index, total ->
                            SettingsClickItem(
                                title = "打开 AI 助手工作台",
                                subtitle = "Ctrl+Shift+A / ⌘+Shift+A",
                                icon = Icons.Rounded.AutoAwesome,
                                showChevron = true,
                                index = index,
                                total = total,
                                onClick = { navigator.push(AppRoute.AiAssistant()) },
                            )
                        }
                    }
                    item { index, total ->
                        SettingsButtonItem(
                            text = if (isTesting) s.ai.testingConnection else s.ai.testConnection,
                            subtitle = s.ai.testConnectionNote,
                            icon = Icons.Rounded.Speed,
                            enabled = !isTesting,
                            index = index,
                            total = total,
                            onClick = {
                                isTesting = true
                                testResult = null
                                testIsSuccess = null
                                confirmHaptic()
                                scope.launch {
                                    val result = manager.testConnection(config)
                                    isTesting = false
                                    result.fold(
                                        onSuccess = { latency ->
                                            testIsSuccess = true
                                            testResult = s.ai.testConnectionSucceeded(latency)
                                        },
                                        onFailure = { failure ->
                                            testIsSuccess = false
                                            testResult = failure.message ?: s.ai.testConnectionFailed
                                        },
                                    )
                                }
                            },
                        )
                    }
                }

                testResult?.let { message ->
                    SettingsNote(
                        text = message,
                        emphasis = if (testIsSuccess == true) SettingsNoteEmphasis.SUCCESS else SettingsNoteEmphasis.ERROR,
                    )
                }
            }
        }
    }
}
