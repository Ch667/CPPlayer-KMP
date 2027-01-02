package cp.player.core.integration

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketAddress

actual fun createIntegrationDiscoveryBroadcaster(
    resolveAnnouncement: () -> IntegrationAnnouncement,
): IntegrationDiscoveryBroadcaster = UdpIntegrationDiscoveryBroadcaster(resolveAnnouncement)

/**
 * 基于 UDP 组播 + 广播 + 探针即时回复的开放服务发现（Android / Desktop 共用 `jvmMain`）。
 *
 * - 每 3 秒向 `239.255.72.81:38087` 与 `255.255.255.255:38087` 广播一次 [IntegrationAnnouncement]；
 * - 收到 `"CPPLAYER_DISCOVER"`（或 `{"type":"discover"}`）时立即单播应答到发送端地址/端口；
 * - 所有操作吞掉单个网卡异常，绝不因虚拟网卡/Docker/VPN 拖垮发现循环。
 */
internal class UdpIntegrationDiscoveryBroadcaster(
    private val resolveAnnouncement: () -> IntegrationAnnouncement,
) : IntegrationDiscoveryBroadcaster {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    override fun start() {
        if (job != null) return
        job = scope.launch { runLoop() }
    }

    override fun stop() {
        job?.cancel()
        job = null
    }

    private suspend fun runLoop() {
        var socket: MulticastSocket? = null
        val interfaces = multicastInterfaces()
        try {
            val group = InetAddress.getByName(INTEGRATION_DISCOVERY_GROUP)
            val broadcast = InetAddress.getByName(INTEGRATION_DISCOVERY_BROADCAST)
            val groupAddr: SocketAddress = InetSocketAddress(group, INTEGRATION_DISCOVERY_PORT)

            socket = MulticastSocket(null as SocketAddress?).apply {
                reuseAddress = true
                bind(InetSocketAddress(INTEGRATION_DISCOVERY_PORT))
                timeToLive = 1
                soTimeout = 800
            }
            val bound = socket
            interfaces.forEach { nif ->
                runCatching { bound.joinGroup(groupAddr, nif) }
            }

            val buf = ByteArray(1024)
            var lastBroadcastAt = 0L
            while (currentCoroutineContext().isActive) {
                val now = System.currentTimeMillis()
                if (now - lastBroadcastAt >= INTEGRATION_DISCOVERY_INTERVAL_MS) {
                    sendAnnouncement(bound, group, broadcast, interfaces)
                    lastBroadcastAt = now
                }

                val packet = DatagramPacket(buf, buf.size)
                val ok = runCatching { bound.receive(packet) }.isSuccess
                if (ok) {
                    val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                    if (IntegrationAnnouncements.isProbeMessage(text)) {
                        val replyBytes = runCatching {
                            IntegrationAnnouncements.encode(resolveAnnouncement()).toByteArray(Charsets.UTF_8)
                        }.getOrNull()
                        if (replyBytes != null && packet.address != null && packet.port > 0) {
                            runCatching {
                                bound.send(DatagramPacket(replyBytes, replyBytes.size, packet.address, packet.port))
                            }
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // 端口被占或无可用网络时安静降级，不影响 HTTP 主服务
        } finally {
            runCatching { socket?.close() }
        }
    }

    private fun sendAnnouncement(
        socket: MulticastSocket,
        group: InetAddress,
        broadcast: InetAddress,
        interfaces: List<NetworkInterface>,
    ) {
        val bytes = runCatching {
            IntegrationAnnouncements.encode(resolveAnnouncement()).toByteArray(Charsets.UTF_8)
        }.getOrNull() ?: return

        fun deliver(target: InetAddress) {
            runCatching {
                socket.send(DatagramPacket(bytes, bytes.size, target, INTEGRATION_DISCOVERY_PORT))
            }
        }

        if (interfaces.isEmpty()) {
            deliver(group)
            deliver(broadcast)
        } else {
            interfaces.forEach { nif ->
                runCatching { socket.networkInterface = nif }
                deliver(group)
                deliver(broadcast)
            }
        }
    }

    private fun multicastInterfaces(): List<NetworkInterface> = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().filter { nif ->
            runCatching { nif.isUp && !nif.isLoopback && nif.supportsMulticast() }.getOrDefault(false)
        }
    }.getOrDefault(emptyList())
}
