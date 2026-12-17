package cp.player.app.remote

import android.content.Context
import com.garmin.android.connectiq.ConnectIQ
import com.garmin.android.connectiq.IQApp
import com.garmin.android.connectiq.IQDevice
import kotlinx.coroutines.*

object GarminBridge {
    private const val APP = "647811c2fef742b7b68317b08149a7e8"
    private var session: CoroutineScope? = null
    private var sdk: ConnectIQ? = null
    private var context: Context? = null
    private var commands: GarminCommands? = null
    private val ui = GarminSettings
    private val deviceListeners = mutableSetOf<Long>()

    fun install(context: Context) {
        this.context = context.applicationContext
        val app = context.applicationContext
        val prefs = app.getSharedPreferences("garmin", Context.MODE_PRIVATE)
        ui.available = true
        ui.change = { enabled ->
            prefs.edit().putBoolean("enabled", enabled).apply()
            ui.enabled = enabled
            session?.cancel()
            session = null
            commands = null
            deviceListeners.clear()
            runCatching { sdk?.shutdown(app) }
            sdk = null
            ui.status = "通过 Garmin Connect 控制手机播放"
            if (enabled) start(app)
        }
        val enabled = prefs.getBoolean("enabled", false)
        ui.enabled = enabled
        if (enabled && session == null) start(app)
    }

    private fun start(context: Context) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        session = scope
        val commandHandler = GarminCommands()
        commands = commandHandler
        val failure = "请检查 Garmin Connect 和配对状态，再重新开启"
        ui.status = "正在连接 Garmin Connect"
        runCatching {
            val iq = ConnectIQ.getInstance(context, ConnectIQ.IQConnectType.WIRELESS)
            sdk = iq
            lateinit var listener: ConnectIQ.ConnectIQListener
            listener = object : ConnectIQ.ConnectIQListener {
                override fun onInitializeError(status: ConnectIQ.IQSdkErrorStatus) {
                    scope.launch { ui.status = failure }
                }
                override fun onSdkShutDown() {
                    scope.launch {
                        if (session === scope && ui.enabled) {
                            ui.status = "Garmin Connect 已断开，正在等待重连"
                            scope.launch {
                                delay(2000)
                                if (session === scope && ui.enabled) runCatching { iq.initialize(context, false, listener) }
                            }
                        }
                    }
                }
                override fun onSdkReady() {
                    scope.launch { registerDevices(iq, scope, commandHandler, failure) }
                }
            }
            iq.initialize(context, false, listener)
        }.onFailure { ui.status = failure }
    }

    private suspend fun registerDevices(iq: ConnectIQ, scope: CoroutineScope, handler: GarminCommands, failure: String) {
        try {
            val devices = iq.knownDevices.orEmpty()
            if (devices.isEmpty()) {
                ui.status = "未发现已配对手表，请确认 Garmin Connect 已连接"
                return
            }
            for (device in devices) registerDevice(iq, device, scope, handler, failure)
            ui.status = "已注册 ${devices.size} 台配对设备，等待手表连接"
        } catch (_: Exception) { ui.status = failure }
    }

    private fun registerDevice(iq: ConnectIQ, device: IQDevice, scope: CoroutineScope, handler: GarminCommands, failure: String) {
        if (!deviceListeners.add(device.deviceIdentifier)) return
        iq.registerForDeviceEvents(device) { changed, status ->
            if (changed?.deviceIdentifier == device.deviceIdentifier) scope.launch {
                if (status == IQDevice.IQDeviceStatus.CONNECTED) {
                    runCatching { registerDevice(iq, device, scope, handler, failure) }
                }
                ui.status = if (status == IQDevice.IQDeviceStatus.CONNECTED) "手表已连接" else "等待手表重新连接"
            }
        }
        iq.registerForAppEvents(device, IQApp(APP), object : ConnectIQ.IQApplicationEventListener {
            override fun onSdkReady() = Unit
            override fun onInitializeError(status: ConnectIQ.IQSdkErrorStatus) = Unit
            override fun onSdkShutDown() = Unit
            override fun onMessageReceived(sender: IQDevice, app: IQApp, messages: List<Any>, result: ConnectIQ.IQMessageStatus) {
                if (session !== scope || !ui.enabled || result != ConnectIQ.IQMessageStatus.SUCCESS ||
                    sender.deviceIdentifier != device.deviceIdentifier ||
                    app.applicationId.replace("-", "").equals(APP, true).not()) return
                for (data in messages) {
                    val packet = data as? Map<*, *> ?: continue
                    val seq = (packet["seq"] as? Number)?.toInt() ?: continue
                    val cmd = packet["cmd"] as? String ?: continue
                    val page = (packet["page"] as? Number)?.toInt() ?: 0
                    val key = packet["key"] as? String ?: ""
                    scope.launch {
                        val reply = withTimeoutOrNull(12000L) { handler.handle(cmd, page, key) }
                            ?: mapOf("error" to "timeout")
                        ensureActive()
                        runCatching {
                            iq.sendMessage(device, IQApp(APP), HashMap(reply + ("seq" to seq))) { _, _, status ->
                                if (session === scope) ui.status = if (status == ConnectIQ.IQMessageStatus.SUCCESS) "已与手表通信" else failure
                            }
                        }.onFailure { ui.status = failure }
                    }
                }
            }
        })
    }
}
