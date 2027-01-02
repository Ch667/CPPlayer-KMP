package cp.player.core.integration

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 对外开放发现协议常量（独立于私有设备同步端口 `38085`）。 */
const val INTEGRATION_DISCOVERY_GROUP = "239.255.72.81"
const val INTEGRATION_DISCOVERY_PORT = 38087
const val INTEGRATION_DISCOVERY_BROADCAST = "255.255.255.255"
const val INTEGRATION_DISCOVERY_PROBE = "CPPLAYER_DISCOVER"
const val INTEGRATION_DISCOVERY_INTERVAL_MS = 3_000L

/**
 * 局域网开放服务通告包。
 *
 * ⚠️ **绝不包含任何访问令牌、Cookie 或账号信息**：
 * 只告诉同 WiFi / 局域网的第三方软件（如游戏、歌词组件）本机 CPPlayer 的地址端口与是否支持配对。
 */
@Serializable
data class IntegrationAnnouncement(
    val app: String = INTEGRATION_APP_NAME,
    val type: String = "integration",
    val apiVersion: Int = INTEGRATION_API_VERSION,
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val port: Int,
    val pairingEnabled: Boolean,
    val ts: Long,
)

object IntegrationAnnouncements {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(announcement: IntegrationAnnouncement): String =
        json.encodeToString(IntegrationAnnouncement.serializer(), announcement)

    fun isProbeMessage(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.equals(INTEGRATION_DISCOVERY_PROBE, ignoreCase = true)) return true
        return trimmed.startsWith("{") && trimmed.contains("\"discover\"")
    }
}

/**
 * WiFi / 局域网开放服务自动发现广播与探针应答器。
 *
 * 仅在 `enabled && allowLanDiscovery && !boundToLoopback` 时运行；
 * 收到 `"CPPLAYER_DISCOVER"` UDP 探针时立即单播回复，使游戏端可在毫秒级发现 CPPlayer。
 */
interface IntegrationDiscoveryBroadcaster {
    fun start()
    fun stop()
}

expect fun createIntegrationDiscoveryBroadcaster(
    resolveAnnouncement: () -> IntegrationAnnouncement,
): IntegrationDiscoveryBroadcaster
