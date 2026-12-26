package cp.player.app.ui.screen

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Watch
import androidx.compose.runtime.Composable
import cp.player.app.remote.GarminSettings
import cp.player.app.ui.component.CpRouteScaffold
import cp.player.app.ui.component.SettingsClickItem
import cp.player.app.ui.component.SettingsHeroCard
import cp.player.app.ui.component.SettingsPage
import cp.player.app.ui.component.SettingsSection
import cp.player.app.ui.component.SettingsSwitchItem
import cp.player.app.ui.navigation.LocalAppNavigator
import cp.player.app.ui.navigation.RoutePage

internal class WatchRemoteScreen : RoutePage {
    @Composable
    override fun Content() {
        val navigator = LocalAppNavigator.current
        val state = GarminSettings
        val enabled = state.enabled
        CpRouteScaffold(title = "手表遥控", onBack = { navigator.pop() }) { pageModifier ->
            SettingsPage(pageModifier) {
                SettingsHeroCard(
                    title = "Garmin Connect",
                    icon = Icons.Filled.Watch,
                    badgeText = when {
                        !state.available -> "准备中"
                        enabled -> "已开启"
                        else -> "已关闭"
                    },
                    subtitle = when {
                        !state.available -> "正在初始化播放器"
                        enabled -> state.status
                        else -> "开启后可用佳明手表切歌、调音量和选歌单"
                    },
                )
                if (state.seekIssue.isNotEmpty()) {
                    SettingsSection("上次异常退出 · 仅本机") {
                        androidx.compose.material3.Text(state.seekIssue, style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                        androidx.compose.material3.TextButton(onClick = state.clearIssue) { androidx.compose.material3.Text("清除记录") }
                    }
                }
                SettingsSection("播放控制") {
                    SettingsSwitchItem(
                        title = "允许手表遥控",
                        subtitle = "音乐通过手机或已连接的耳机播放",
                        checked = enabled,
                        enabled = state.available,
                        onCheckedChange = state::setEnabled,
                        index = 0, total = 2,
                    )
                    SettingsSwitchItem(
                        title = "熄屏保持连接",
                        subtitle = when {
                            state.running -> "后台服务运行中 · 关闭此项即可停止"
                            state.background -> "服务未运行，请重新开关此项"
                            else -> "暂停时也保持手表遥控，显示常驻通知，可能增加耗电"
                        },
                        checked = state.background,
                        enabled = enabled,
                        onCheckedChange = state.backgroundChange,
                        index = 1, total = 2,
                    )
                }
                if (enabled && state.lastRequest.isNotEmpty()) {
                    SettingsSection("遥控诊断") {
                        SettingsClickItem(title = "最近收到手表请求", subtitle = state.lastRequest, index = 0, total = 1)
                    }
                }
                SettingsSection("连接指南") {
                    SettingsClickItem(
                        title = "配对手表",
                        subtitle = "在手机的 Garmin Connect 中确认手表已连接",
                        index = 0, total = 2,
                    )
                    SettingsClickItem(
                        title = "选择音乐来源",
                        subtitle = "在手表上打开 Spotify Remote，长按 UP，选择「音乐来源」→「CPPlayer」",
                        index = 1, total = 2,
                    )
                }
            }
        }
    }
}
