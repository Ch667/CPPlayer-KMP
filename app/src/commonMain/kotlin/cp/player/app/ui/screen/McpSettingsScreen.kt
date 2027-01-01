package cp.player.app.ui.screen

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Extension
import androidx.compose.runtime.*
import cp.player.app.ui.component.CpRouteScaffold
import cp.player.app.ui.component.SettingsClickItem
import cp.player.app.ui.component.SettingsHeroCard
import cp.player.app.ui.component.SettingsPage
import cp.player.app.ui.component.SettingsSection
import cp.player.app.ui.component.SettingsSwitchItem
import cp.player.app.ui.navigation.LocalAppNavigator
import cp.player.app.ui.navigation.RoutePage

internal object McpControls {
    const val port = 17863
    const val endpoint = "http://127.0.0.1:17863/mcp"
    var ready by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var running by mutableStateOf(false)
    var playback by mutableStateOf(false)
    var editing by mutableStateOf(false)
    var status by mutableStateOf("仅限本机 · 退出进程后自动关闭")
    var recent by mutableStateOf("")
    var toggle: (Boolean) -> Unit = {}
    var edit: (Boolean) -> Unit = {}
    var copyValue: (String) -> Unit = {}
    var approval by mutableStateOf("")
    var linked by mutableStateOf(false)
    var decide: (String, Boolean) -> Unit = { _, _ -> }
    var revoke: () -> Unit = {}
    var renew: () -> Unit = {}
}

internal class McpSettingsScreen : RoutePage {
    @Composable override fun Content() {
        val nav = LocalAppNavigator.current
        val m = McpControls
        CpRouteScaffold(title = "MCP", onBack = { nav.pop() }) { pad ->
            SettingsPage(pad) {
                SettingsHeroCard(title = "MCP", icon = Icons.Filled.Extension,
                    badgeText = when { m.busy -> "处理中"; m.running -> "已开启"; else -> "已关闭" },
                    subtitle = m.status)
                SettingsSection("连接与授权") {
                    SettingsSwitchItem(title = "允许本机连接", subtitle = "持令牌的助手可读取当前音源的歌单、歌曲及播放信息；请只连接可信应用。",
                        checked = m.running, enabled = m.ready && !m.busy, onCheckedChange = m.toggle, index = 0, total = 3)
                    SettingsSwitchItem(title = "允许播放控制", subtitle = "可切歌、暂停、插播或替换当前播放队列",
                        checked = m.playback, enabled = m.running, onCheckedChange = { m.playback = it }, index = 1, total = 3)
                    SettingsSwitchItem(title = "允许编辑歌单", subtitle = "保持开启直到手动关闭或本次连接结束。可新建、改名、增减歌曲，不可删除整张歌单。",
                        checked = m.editing, enabled = m.running, onCheckedChange = m.edit, index = 2, total = 3)
                }
                if (m.running) {
                    SettingsSection("OAuth · RikkaHub") {
                        val label = m.approval
                        if (label.isNotEmpty()) {
                            SettingsClickItem(title = "核对浏览器配对码：$label", subtitle = "仅批准自己发起且配对码相同的请求。获准后可读取歌单和播放信息，并跟随上方播放、编辑开关。确认后返回浏览器。", index = 0, total = 3)
                            SettingsClickItem(title = "允许本次连接", index = 1, total = 3, onClick = { m.decide(label, true) })
                            SettingsClickItem(title = "拒绝", index = 2, total = 3, onClick = { m.decide(label, false) })
                        } else if (m.linked) {
                            SettingsClickItem(title = "已授权 · 点按撤销", subtitle = "仅撤销 OAuth，不影响手动令牌。", index = 0, total = 1, onClick = m.revoke)
                        } else {
                            SettingsClickItem(title = "配对说明", subtitle = "在 RikkaHub 发起 OAuth 后，在此核对配对码并批准。也可直接使用下方请求头，两种方式任选一种。", index = 0, total = 1)
                        }
                    }
                    SettingsSection("Streamable HTTP · 点按复制") {
                        SettingsClickItem(title = "服务器地址", subtitle = McpControls.endpoint, index = 0, total = 4, onClick = { m.copyValue("url") })
                        SettingsClickItem(title = "复制 Bearer 令牌", subtitle = "用于客户端的 Token 输入框，不含 Bearer 前缀", index = 1, total = 4, onClick = { m.copyValue("token") })
                        SettingsClickItem(title = "复制 Authorization 请求头的值", subtitle = "用于自定义请求头，已含 Bearer 前缀", index = 2, total = 4, onClick = { m.copyValue("header") })
                        SettingsClickItem(title = "重新生成令牌", subtitle = "旧令牌及 OAuth 授权立即失效，同时重置播放和编辑权限", index = 3, total = 4, onClick = m.renew)
                    }
                    SettingsSection("连接状态") {
                        SettingsClickItem(title = "最近调用", subtitle = m.recent.ifBlank { "等待本机助手连接" }, index = 0, total = 1)
                    }
                }
                SettingsSection("试着对助手说") {
                    SettingsClickItem(title = "从一首歌出发", subtitle = "找 8 首风格相近的歌，按我喜欢的顺序排成试听队列，不改原歌单。", index = 0, total = 2)
                    SettingsClickItem(title = "使用提示", subtitle = "只支持手机本机发起的连接。关闭或重启后须重新复制令牌；切换账号或音源后请重新开启。助手可能将数据发给它的模型服务。", index = 1, total = 2)
                }
            }
        }
    }
}
