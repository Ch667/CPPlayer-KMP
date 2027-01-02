package cp.player.core.integration

import cp.player.core.control.LocalServerConfig
import cp.player.core.control.LocalServerConfigStore
import cp.player.core.util.SettingsStorage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IntegrationPairingTest {

    private class FakeSettings : SettingsStorage {
        private val map = mutableMapOf<String, String>()
        override fun getString(key: String, default: String?): String? = map[key] ?: default
        override fun putString(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
        override fun remove(key: String) {
            map.remove(key)
        }
        override fun contains(key: String): Boolean = map.containsKey(key)
        override fun clear() = map.clear()
    }

    @Test
    fun `快速配对与局域网发现开关默认关闭且可往返持久化`() {
        val defaults = LocalServerConfig()
        assertFalse(defaults.allowQuickPairing)
        assertFalse(defaults.allowLanDiscovery)

        val settings = FakeSettings()
        LocalServerConfigStore.write(
            settings,
            defaults.copy(allowQuickPairing = true, allowLanDiscovery = true),
        )
        val loaded = LocalServerConfigStore.read(settings)
        assertTrue(loaded.allowQuickPairing)
        assertTrue(loaded.allowLanDiscovery)
    }

    @Test
    fun `蓝牙式弹窗配对全流程：发起 核对配对码 允许 领令牌 鉴权 撤销`() {
        var now = 1_000_000L
        val settings = FakeSettings()
        val store = PairedClientStore(settings)
        val manager = IntegrationPairingManager(
            store = store,
            nowMs = { now },
            serverName = { "TestPC" },
            platformLabel = { "windows" },
            baseUrlProvider = { "http://192.168.1.10:8080" },
        )

        val created = manager.createRequest(
            dto = PairingRequestDto(
                clientName = "Forza Drift Radio",
                clientType = "game",
                scopes = listOf("catalog", "library", "playback", "control", "stream"),
            ),
            remoteAddress = "192.168.1.25",
            isLoopback = false,
        )
        assertTrue(created is IntegrationResult.Ok)
        val req = created.value
        assertEquals(6, req.pairCode.length)
        assertEquals(PairingStatus.PENDING, req.status)
        assertEquals(1, manager.pendingRequests.value.size)

        // 错误 pollToken 不能窃取状态
        val badPoll = manager.pollStatus(req.requestId, "wrong")
        assertTrue(badPoll is IntegrationResult.Failure)
        assertEquals(FailureKind.UNAUTHORIZED, badPoll.kind)

        // 审批前为 pending
        val pendingPoll = manager.pollStatus(req.requestId, req.pollToken)
        assertTrue(pendingPoll is IntegrationResult.Ok)
        assertEquals(PairingStatus.PENDING, pendingPoll.value.status)
        assertNull(pendingPoll.value.token)

        // 用户在弹窗中点击允许（故意去掉 control 权限测试细粒度授权）
        val approvedClient = manager.approve(
            requestId = req.requestId,
            grantedScopes = listOf("catalog", "stream"),
            persistent = true,
        )
        assertNotNull(approvedClient)
        assertEquals(0, manager.pendingRequests.value.size)

        // 客户端轮询领令牌
        val approvedPoll = manager.pollStatus(req.requestId, req.pollToken)
        assertTrue(approvedPoll is IntegrationResult.Ok)
        val token = approvedPoll.value.token
        assertNotNull(token)
        assertTrue(token.startsWith(IntegrationPairingManager.CLIENT_TOKEN_PREFIX))
        assertEquals(listOf("catalog", "stream"), approvedPoll.value.grantedScopes)
        assertTrue(approvedPoll.value.capabilities!!.contains(IntegrationCapabilities.AUDIO_PROCESS))

        // 持久化中绝不存明文令牌
        val rawStored = settings.getString(PairedClientStore.KEY_PAIRED_CLIENTS).orEmpty()
        assertFalse(rawStored.contains(token), "存储中不得出现明文令牌")

        // 即使全局 exposeDataApi = false、exposeStream = false，已配对令牌仍按自身权限工作
        val lockedConfig = LocalServerConfig(
            enabled = true,
            exposeDataApi = false,
            exposeStream = false,
            allowRemoteControl = false,
            allowQuickPairing = true,
        )
        val dataDecision = resolveDataApiAuth(lockedConfig, manager, bearerToken = token, queryToken = null)
        assertTrue(dataDecision is IntegrationAuthDecision.Allow)
        val principal = dataDecision.principal
        assertTrue(principal.allowsScope(IntegrationScopes.CATALOG))
        assertTrue(principal.allowsScope(IntegrationScopes.STREAM))
        assertFalse(principal.allowsScope(IntegrationScopes.CONTROL))

        val streamDecision = resolveStreamAuth(lockedConfig, manager, bearerToken = token, queryToken = null)
        assertTrue(streamDecision is IntegrationAuthDecision.Allow)

        // 撤销后立即失效
        assertTrue(manager.revokeClient(approvedClient.clientId))
        val afterRevoke = resolveDataApiAuth(lockedConfig, manager, bearerToken = token, queryToken = null)
        assertTrue(afterRevoke is IntegrationAuthDecision.Deny)
        assertEquals(IntegrationGate.UNAUTHORIZED, afterRevoke.gate)

        // 重启后从 store 恢复时，已被撤销的设备也不存在
        assertTrue(store.load().isEmpty())

        // 令牌领取宽限期后从内存擦除
        now += 60_000L
        val repoll = manager.pollStatus(req.requestId, req.pollToken)
        assertTrue(repoll is IntegrationResult.Ok)
        assertNull(repoll.value.token)
    }

    @Test
    fun `6 位一次性配对码使用一次后立即失效`() {
        var now = 2_000_000L
        val manager = IntegrationPairingManager(nowMs = { now })
        val pin = manager.generateManualPin(defaultScopes = IntegrationScopes.DEFAULT_GAME)
        assertEquals(6, pin.code.length)

        val wrong = manager.pairByCode(
            PairingByCodeRequestDto(pairCode = "000000".takeIf { it != pin.code } ?: "111111", clientName = "Game"),
            remoteAddress = "127.0.0.1",
            isLoopback = true,
        )
        assertTrue(wrong is IntegrationResult.Failure)

        val first = manager.pairByCode(
            PairingByCodeRequestDto(pairCode = pin.code, clientName = "Racing Game", clientType = "game"),
            remoteAddress = "192.168.1.33",
            isLoopback = false,
        )
        assertTrue(first is IntegrationResult.Ok)
        assertNotNull(first.value.token)

        val second = manager.pairByCode(
            PairingByCodeRequestDto(pairCode = pin.code, clientName = "Replay Attack"),
            remoteAddress = "192.168.1.33",
            isLoopback = false,
        )
        assertTrue(second is IntegrationResult.Failure)
        assertEquals(FailureKind.UNAUTHORIZED, second.kind)
    }

    @Test
    fun `拒绝与超时行为符合预期`() {
        var now = 3_000_000L
        val manager = IntegrationPairingManager(nowMs = { now })

        val r1 = (manager.createRequest(PairingRequestDto(clientName = "DeniedApp"), "127.0.0.1", true)
            as IntegrationResult.Ok).value
        assertTrue(manager.deny(r1.requestId))
        val denied = (manager.pollStatus(r1.requestId, r1.pollToken) as IntegrationResult.Ok).value
        assertEquals(PairingStatus.DENIED, denied.status)
        assertNull(denied.token)

        val r2 = (manager.createRequest(PairingRequestDto(clientName = "TimeoutApp"), "127.0.0.1", true)
            as IntegrationResult.Ok).value
        now += IntegrationPairingManager.PAIR_REQUEST_TTL_MS + 1
        val expired = (manager.pollStatus(r2.requestId, r2.pollToken) as IntegrationResult.Ok).value
        assertEquals(PairingStatus.EXPIRED, expired.status)
        assertTrue(manager.pendingRequests.value.isEmpty())
    }

    @Test
    fun `局域网探针消息识别正确`() {
        assertTrue(IntegrationAnnouncements.isProbeMessage("CPPLAYER_DISCOVER"))
        assertTrue(IntegrationAnnouncements.isProbeMessage("  cpplayer_discover  "))
        assertTrue(IntegrationAnnouncements.isProbeMessage("""{"type":"discover"}"""))
        assertFalse(IntegrationAnnouncements.isProbeMessage("HELLO WORLD"))
    }

    @Test
    fun `streamUrlFor 支持独立令牌与音质覆盖且不泄漏主令牌`() {
        val cfg = LocalServerConfig(accessToken = "master-secret", bindAddress = "127.0.0.1", streamPort = 8080)
        val pairedUrl = cfg.streamUrlFor(
            mediaId = "netease://song/1",
            host = "192.168.1.5",
            tokenOverride = "",
            quality = "lossless",
        )
        assertFalse(pairedUrl.contains("master-secret"))
        assertTrue(pairedUrl.contains("quality=lossless"))
        assertTrue(pairedUrl.startsWith("http://192.168.1.5:8080/stream?"))
    }
}
