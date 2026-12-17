package cp.player.app.remote

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

object GarminSettings {
    var diagnostic by mutableStateOf("")
        internal set
    var clearDiagnostic: () -> Unit = {}
        internal set
    var available by mutableStateOf(false)
        internal set
    var enabled by mutableStateOf(false)
        internal set
    var status by mutableStateOf("通过 Garmin Connect 控制手机播放")
        internal set
    internal var change: (Boolean) -> Unit = {}
    fun setEnabled(value: Boolean) = change(value)
}
