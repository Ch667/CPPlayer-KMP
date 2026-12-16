package cp.player.app.remote

import androidx.compose.runtime.mutableStateOf

object GarminSettings {
    val available = mutableStateOf(false)
    val enabled = mutableStateOf(false)
    val status = mutableStateOf("通过 Garmin Connect 控制手机播放")
    internal var change: (Boolean) -> Unit = {}
    fun setEnabled(value: Boolean) = change(value)
}
