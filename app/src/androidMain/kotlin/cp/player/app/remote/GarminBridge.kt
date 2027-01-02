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

    private var commands: GarminCommands? = null
    private val ui = GarminSettings


    fun install(context: Context) {
        if (ui.available) return
        val app = context.applicationContext
        val prefs = app.getSharedPreferences("garmin", Context.MODE_PRIVATE)
        ui.available = true
        ui.change = { enabled ->
            prefs.edit().putBoolean("enabled", enabled).apply()
            ui.enabled = enabled
            if (!enabled) ui.backgroundChange(false)
            session?.cancel()
            session = null
            commands = null
            runCatching { sdk?.unregisterAllForEvents() }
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
            var retry: Job? = null
            var attempts = 0
            fun reconnect() {
                if (session !== scope || !ui.enabled || retry?.isActive == true) return
                if (attempts >= 5) { ui.status = failure; return }
                val seconds = 2L shl attempts
                attempts++
                ui.status = "Garmin Connect 已断开，${seconds} 秒后重试"
                retry = scope.launch {
                    delay(seconds * 1000L)
                    if (session !== scope || !ui.enabled) return@launch
                    retry = null
                    runCatching { iq.initialize(context, false, listener) }.onFailure { reconnect() }
                }
            }
            listener = object : ConnectIQ.ConnectIQListener {
                override fun onInitializeError(status: ConnectIQ.IQSdkErrorStatus) { scope.launch { reconnect() } }
                override fun onSdkShutDown() { scope.launch { reconnect() } }
                override fun onSdkReady() {
                    scope.launch {
                        retry?.cancel()
                        retry = null
                        attempts = 0
                        registerDevices(iq, scope, commandHandler, failure)
                    }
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

        val routeHandler = GarminCommands()
        iq.registerForDeviceEvents(device) { changed, status ->
            if (changed?.deviceIdentifier == device.deviceIdentifier) scope.launch {
                ui.status = if (status == IQDevice.IQDeviceStatus.CONNECTED) "手表已连接" else "等待手表重新连接"
            }
        }
        iq.registerForAppEvents(device, IQApp(APP)) { sender, app, messages, result ->
            if (result != ConnectIQ.IQMessageStatus.SUCCESS || sender?.deviceIdentifier != device.deviceIdentifier ||
                app?.applicationId?.replace("-", "")?.equals(APP, true) != true) return@registerForAppEvents
            for (data in messages.orEmpty()) {
                val packet = data as? Map<*, *> ?: continue
                val seq = (packet["seq"] as? Number)?.toInt() ?: continue
                val cmd = packet["cmd"] as? String ?: continue
                val page = (packet["page"] as? Number)?.toInt() ?: 0
                val key = packet["key"] as? String ?: ""
                scope.launch {
                    if (session !== scope || !ui.enabled) return@launch
                    ui.lastRequest = java.text.DateFormat.getTimeInstance(java.text.DateFormat.MEDIUM).format(java.util.Date())
                    ui.status = "正在处理手表指令"
                    try {
                        val reply = withTimeoutOrNull(12000L) {
                            val target = if (cmd == "audioRoutes" || cmd == "audioPrefer") routeHandler else handler
                            target.handle(cmd, page, key)
                        }
                            ?: mapOf("error" to "timeout")
                        ensureActive()
                        iq.sendMessage(device, IQApp(APP), HashMap(reply + ("seq" to seq))) { _, _, status ->
                            scope.launch {
                                ui.status = if (status != ConnectIQ.IQMessageStatus.SUCCESS) "回复失败：$status"
                                    else if (reply.containsKey("error")) "操作未完成，请在手表上重试" else "已与手表通信"
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ui.status = "遥控失败：${e.javaClass.simpleName}"
                    }
                }
            }
        }
    }
}
