package cp.player.app.remote

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

object GarminSettings {
    var seekIssue by mutableStateOf("")
    var clearIssue: () -> Unit = {}
    var background by mutableStateOf(false)
    var running by mutableStateOf(false)
    var lastRequest by mutableStateOf("")
    var backgroundChange: (Boolean) -> Unit = {}
    var available by mutableStateOf(false)
        internal set
    var enabled by mutableStateOf(false)
        internal set
    var status by mutableStateOf("通过 Garmin Connect 控制手机播放")
        internal set
    internal var change: (Boolean) -> Unit = {}
    fun setEnabled(value: Boolean) = change(value)
}
