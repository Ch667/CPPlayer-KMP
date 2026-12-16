package cp.player.app.remote

import android.content.Context
import com.garmin.android.connectiq.ConnectIQ
import com.garmin.android.connectiq.IQApp
import kotlinx.coroutines.*

object GarminBridge {
    private const val APP = "647811c2fef742b7b68317b08149a7e8"
    private var session: CoroutineScope? = null
    private var sdk: ConnectIQ? = null
    private val ui = GarminSettings

    fun install(context: Context) {
        if (ui.available.value) return
        val prefs = context.getSharedPreferences("garmin", Context.MODE_PRIVATE)
        ui.available.value = true
        ui.change = { enabled ->
            prefs.edit().putBoolean("enabled", enabled).apply()
            ui.enabled.value = enabled
            session?.cancel()
            session = null
            runCatching { sdk?.shutdown(context) }
            sdk = null
            ui.status.value = "通过 Garmin Connect 控制手机播放"
            if (enabled) start(context)
        }
        ui.setEnabled(prefs.getBoolean("enabled", false))
    }

    private fun start(context: Context) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        session = scope
        val commands = GarminCommands()
        val failure = "请检查 Garmin Connect 和配对状态，再重新开启"
        ui.status.value = "正在连接 Garmin Connect"
        runCatching {
            val iq = ConnectIQ.getInstance(context, ConnectIQ.IQConnectType.WIRELESS)
            sdk = iq
            iq.initialize(context, false, object : ConnectIQ.ConnectIQListener {
                override fun onInitializeError(status: ConnectIQ.IQSdkErrorStatus) {
                    scope.launch { ui.status.value = failure }
                }
                override fun onSdkShutDown() { scope.launch { ui.status.value = failure } }
                override fun onSdkReady() {
                    scope.launch {
                        runCatching {
                            val devices = iq.knownDevices.orEmpty()
                            for (device in devices) {
                                iq.registerForAppEvents(device, IQApp(APP)) { sender, app, messages, result ->
                                    if (result != ConnectIQ.IQMessageStatus.SUCCESS || sender?.deviceIdentifier != device.deviceIdentifier ||
                                        app?.applicationId?.replace("-", "")?.equals(APP, true) != true) return@registerForAppEvents
                                    for (data in messages.orEmpty()) {
                                        val packet = data as? Map<*, *> ?: continue
                                        val seq = packet["seq"] as? Int ?: continue
                                        val cmd = packet["cmd"] as? String ?: continue
                                        val page = packet["page"] as? Int ?: 0
                                        val key = packet["key"] as? String ?: ""
                                        scope.launch {
                                            val reply = withTimeoutOrNull(12000L) { commands.handle(cmd, page, key) }
                                                ?: mapOf("error" to "timeout")
                                            ensureActive()
                                            runCatching {
                                                iq.sendMessage(device, IQApp(APP), HashMap(reply + ("seq" to seq))) { _, _, status ->
                                                    scope.launch { ui.status.value = if (status == ConnectIQ.IQMessageStatus.SUCCESS) "已与手表通信" else failure }
                                                }
                                            }.onFailure { ui.status.value = failure }
                                        }
                                    }
                                }
                            }
                            ui.status.value = if (devices.isEmpty()) failure else "已注册 ${devices.size} 台配对设备，等待手表连接"
                        }.onFailure { ui.status.value = failure }
                    }
                }
            })
        }.onFailure { ui.status.value = failure }
    }
}
