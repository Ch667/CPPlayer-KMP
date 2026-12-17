package cp.player.app.ui.screen

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cp.player.app.remote.GarminSettings
import cp.player.app.ui.component.SettingsSection
import cp.player.app.ui.component.SettingsSwitchItem

@Composable
private fun WatchBadge() {
    val face = MaterialTheme.colorScheme.primaryContainer
    val ink = MaterialTheme.colorScheme.onPrimaryContainer
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.primaryContainer) {
        Canvas(Modifier.size(48.dp).padding(10.dp)) {
            val u = size.minDimension / 24f
            drawRoundRect(ink, Offset(8*u,u), Size(8*u,22*u), CornerRadius(2*u))
            drawCircle(ink, 8*u)
            drawCircle(face, 6*u)
            drawLine(ink, center, Offset(12*u,8*u), 1.6f*u)
            drawLine(ink, center, Offset(15*u,14*u), 1.6f*u)
            drawRoundRect(ink, Offset(20*u,10*u), Size(2*u,4*u), CornerRadius(u))
        }
    }
}

@Composable
internal fun WatchRemoteEntry() {
    val state = GarminSettings
    var open by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    SettingsSection("设备与连接") {
        Surface(shape = MaterialTheme.shapes.extraLarge, color = colors.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.clickable { open = true }.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                WatchBadge()
                Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                    Text("手表遥控", style = MaterialTheme.typography.titleMedium)
                    Text(if (state.enabled) "Garmin Connect · 已开启" else "Garmin Connect · 已关闭", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                Canvas(Modifier.size(18.dp)) {
                    drawLine(colors.onSurfaceVariant, Offset(size.width*.35f,size.height*.2f), Offset(size.width*.65f,size.height*.5f), 2.dp.toPx())
                    drawLine(colors.onSurfaceVariant, Offset(size.width*.65f,size.height*.5f), Offset(size.width*.35f,size.height*.8f), 2.dp.toPx())
                }
            }
        }
    }
    if (open) Dialog(onDismissRequest = { open = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = colors.surface) {
            Column(Modifier.safeContentPadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp)) {
                TextButton(onClick = { open = false }) { Text("←  返回设置") }
                Row(Modifier.padding(vertical = 22.dp), verticalAlignment = Alignment.CenterVertically) {
                    WatchBadge()
                    Text("手表遥控", Modifier.padding(start = 14.dp), style = MaterialTheme.typography.headlineMedium)
                }
                SettingsSection("Garmin Connect") {
                    SettingsSwitchItem(title = "允许手表遥控", checked = state.enabled, onCheckedChange = state::setEnabled, index = 0, total = 1, subtitle = "用手表控制播放，声音从手机或耳机输出")
                }
                if (state.enabled) {
                    Surface(Modifier.fillMaxWidth().padding(vertical = 12.dp), shape = MaterialTheme.shapes.large, color = colors.secondaryContainer) {
                        Column(Modifier.padding(18.dp)) {
                            Text("通信状态", style = MaterialTheme.typography.labelLarge)
                            Text(state.status, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
                Text("在手表上打开 Spotify Remote，长按 UP，选择「音乐来源」切换到 CPPlayer。", Modifier.padding(vertical = 14.dp), color = colors.onSurfaceVariant)
                if (state.diagnostic.isNotEmpty()) {
                    var show by remember { mutableStateOf(false) }
                    TextButton(onClick = { show = !show }) { Text(if (show) "收起闪退记录" else "查看上次闪退记录（仅本机）") }
                    if (show) {
                        Text(state.diagnostic, style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = state.clearDiagnostic) { Text("清除记录") }
                    }
                }
            }
        }
    }
}
