package cp.player.core.integration

import cp.player.core.control.LocalServerConfig
import cp.player.core.control.isTokenSatisfied
import cp.player.core.flags.RemoteConfigCrypto
import cp.player.core.util.SettingsStorage
import cp.player.core.util.currentTimeMillis
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.random.Random

/** 快速配对授权域（5 项核心权限 + 可选 MCP）。 */
object IntegrationScopes {
    const val CATALOG = "catalog"
    const val LIBRARY = "library"
    const val PLAYBACK = "playback"
    const val CONTROL = "control"
    const val STREAM = "stream"
    const val MCP = "mcp"

    val ALL = listOf(CATALOG, LIBRARY, PLAYBACK, CONTROL, STREAM, MCP)
    val DEFAULT_GAME = listOf(CATALOG, LIBRARY, PLAYBACK, CONTROL, STREAM)

    fun normalize(raw: Collection<String>?): List<String> {
        val requested = raw?.map { it.trim().lowercase() }?.toSet() ?: return emptyList()
        return ALL.filter { it in requested }
    }

    fun toCapabilities(scopes: Collection<String>): List<String> = buildList {
        val s = scopes.toSet()
        add(IntegrationCapabilities.META)
        if (CATALOG in s || LIBRARY in s) add(IntegrationCapabilities.PROVIDERS)
        if (CATALOG in s) addAll(listOf(IntegrationCapabilities.SEARCH, IntegrationCapabilities.TRACK, IntegrationCapabilities.TRACK_BATCH, IntegrationCapabilities.ALBUM))
        if (LIBRARY in s) addAll(listOf(IntegrationCapabilities.LIBRARY, IntegrationCapabilities.PLAYLIST))
        if (PLAYBACK in s) addAll(listOf(IntegrationCapabilities.PLAYBACK, IntegrationCapabilities.PLAYBACK_LYRICS, IntegrationCapabilities.LYRICS, IntegrationCapabilities.PLAYBACK_QUEUE_READ, IntegrationCapabilities.EVENTS))
        if (CONTROL in s) addAll(listOf(IntegrationCapabilities.PLAYBACK_CONTROL, IntegrationCapabilities.PLAYBACK_QUEUE, IntegrationCapabilities.PLAYBACK_EXTENDED))
        if (STREAM in s) addAll(listOf(IntegrationCapabilities.STREAM, IntegrationCapabilities.STREAM_INFO, IntegrationCapabilities.AUDIO_PROCESS))
        if (MCP in s) add(IntegrationCapabilities.MCP)
    }
}

object PairingStatus {
    const val PENDING = "pending"
    const val APPROVED = "approved"
    const val DENIED = "denied"
    const val EXPIRED = "expired"
}

sealed interface IntegrationPrincipal {
    data object Master : IntegrationPrincipal
    data class Paired(val client: PairedClient) : IntegrationPrincipal
}

/** 已配对设备（仅持久化 SHA-256 `tokenHash`，绝不落盘明文令牌）。 */
@Serializable
data class PairedClient(
    val clientId: String,
    val clientName: String,
    val clientType: String = "app",
    val tokenHash: String,
    val grantedScopes: List<String>,
    val isLoopback: Boolean = true,
    val lastRemoteAddress: String = "",
    val createdAt: Long,
    val lastSeenAt: Long,
    val persistent: Boolean = true,
) {
    fun hasScope(scope: String): Boolean = scope in grantedScopes
}

data class PendingPairingRequest(
    val requestId: String,
    val pairCode: String,
    val clientId: String,
    val clientName: String,
    val clientType: String,
    val requestedScopes: List<String>,
    val remoteAddress: String,
    val isLoopback: Boolean,
    val createdAt: Long,
    val expiresAt: Long,
    val wantPersistent: Boolean = true,
) {
    val formattedPairCode: String
        get() = if (pairCode.length == 6) "${pairCode.substring(0, 3)} ${pairCode.substring(3)}" else pairCode
}

data class ManualPairingPin(
    val code: String,
    val expiresAt: Long,
    val defaultScopes: List<String> = IntegrationScopes.DEFAULT_GAME,
) {
    val formattedCode: String
        get() = if (code.length == 6) "${code.substring(0, 3)} ${code.substring(3)}" else code
}

@Serializable
data class PairingInfoDto(
    val app: String = INTEGRATION_APP_NAME,
    val apiVersion: Int = INTEGRATION_API_VERSION,
    val deviceName: String,
    val platform: String,
    val pairingEnabled: Boolean,
    val lanDiscoveryEnabled: Boolean,
    val requiresToken: Boolean,
    val availableScopes: List<String> = IntegrationScopes.ALL,
)

@Serializable
data class PairingRequestDto(
    val clientId: String? = null,
    val clientName: String,
    val clientType: String? = null,
    val scopes: List<String>? = null,
    val persistent: Boolean? = null,
)

@Serializable
data class PairingRequestResponseDto(
    val requestId: String,
    val pairCode: String,
    val pollToken: String,
    val status: String,
    val requestedScopes: List<String>,
    val expiresAt: Long,
    val expiresInSec: Int,
)

@Serializable
data class PairingStatusResponseDto(
    val requestId: String,
    val status: String,
    val pairCode: String? = null,
    val expiresAt: Long? = null,
    val clientId: String? = null,
    val token: String? = null,
    val tokenType: String? = null,
    val grantedScopes: List<String>? = null,
    val baseUrl: String? = null,
    val streamBaseUrl: String? = null,
    val apiVersion: Int? = null,
    val capabilities: List<String>? = null,
    val serverName: String? = null,
    val message: String? = null,
)

@Serializable
data class PairingByCodeRequestDto(
    val pairCode: String,
    val clientId: String? = null,
    val clientName: String,
    val clientType: String? = null,
    val scopes: List<String>? = null,
    val persistent: Boolean? = null,
)

class PairedClientStore(private val settings: SettingsStorage) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun load(): List<PairedClient> = settings.getString(KEY_PAIRED_CLIENTS)
        ?.takeIf { it.isNotBlank() }
        ?.let { raw ->
            runCatching {
                json.decodeFromString(ListSerializer(PairedClient.serializer()), raw)
                    .filter { it.persistent && it.tokenHash.isNotBlank() && it.clientId.isNotBlank() }
            }.getOrNull()
        }.orEmpty()

    fun save(clients: List<PairedClient>) {
        settings.putString(
            KEY_PAIRED_CLIENTS,
            json.encodeToString(ListSerializer(PairedClient.serializer()), clients.filter { it.persistent }),
        )
    }

    companion object {
        const val KEY_PAIRED_CLIENTS = "integration_paired_clients_v1"
    }
}

private data class InternalPairingRecord(
    val request: PendingPairingRequest,
    val pollTokenHash: String,
    val status: String = PairingStatus.PENDING,
    val issuedClientId: String? = null,
    val issuedToken: String? = null,
    val grantedScopes: List<String> = emptyList(),
    val resolvedAt: Long? = null,
    val retrievedAt: Long? = null,
)

/** 蓝牙式 6 位数字配对与独立设备令牌管理器（线程安全）。 */
class IntegrationPairingManager(
    private val store: PairedClientStore? = null,
    private val nowMs: () -> Long = ::currentTimeMillis,
    private val serverName: () -> String = { "CPPlayer" },
    private val platformLabel: () -> String = { "desktop" },
    private val baseUrlProvider: () -> String = { "http://127.0.0.1:8080" },
) {
    private val lock = Any()
    private val records = LinkedHashMap<String, InternalPairingRecord>()

    private val _pairedClients = MutableStateFlow(runCatching { store?.load().orEmpty() }.getOrDefault(emptyList()))
    val pairedClients: StateFlow<List<PairedClient>> = _pairedClients.asStateFlow()

    private val _pendingRequests = MutableStateFlow<List<PendingPairingRequest>>(emptyList())
    val pendingRequests: StateFlow<List<PendingPairingRequest>> = _pendingRequests.asStateFlow()

    private val _manualPin = MutableStateFlow<ManualPairingPin?>(null)
    val manualPin: StateFlow<ManualPairingPin?> = _manualPin.asStateFlow()

    fun info(config: LocalServerConfig) = PairingInfoDto(
        deviceName = serverName(),
        platform = platformLabel(),
        pairingEnabled = config.allowQuickPairing,
        lanDiscoveryEnabled = config.allowLanDiscovery && !config.boundToLoopback,
        requiresToken = config.requiresToken || config.allowQuickPairing,
    )

    fun createRequest(dto: PairingRequestDto, remoteAddress: String, isLoopback: Boolean): IntegrationResult<PairingRequestResponseDto> {
        val name = cleanName(dto.clientName)
        if (name.isBlank()) return IntegrationResult.Failure(FailureKind.BAD_REQUEST, "clientName 不能为空")
        val scopes = IntegrationScopes.normalize(dto.scopes).ifEmpty { IntegrationScopes.DEFAULT_GAME }
        val now = nowMs()
        synchronized(lock) {
            pruneLocked(now)
            if (records.values.count { it.status == PairingStatus.PENDING } >= MAX_PENDING_REQUESTS) {
                return IntegrationResult.Failure(FailureKind.BAD_REQUEST, "待处理的配对请求过多，请先处理 CPPlayer 中的授权弹窗")
            }
            val requestId = "pr_${hex(12)}"
            val pollToken = hex(16)
            val pairCode = pin6()
            val expiresAt = now + PAIR_REQUEST_TTL_MS
            val req = PendingPairingRequest(
                requestId = requestId,
                pairCode = pairCode,
                clientId = cleanClientId(dto.clientId),
                clientName = name,
                clientType = cleanType(dto.clientType),
                requestedScopes = scopes,
                remoteAddress = remoteAddress.ifBlank { if (isLoopback) "127.0.0.1" else "unknown" },
                isLoopback = isLoopback,
                createdAt = now,
                expiresAt = expiresAt,
                wantPersistent = dto.persistent ?: true,
            )
            records[requestId] = InternalPairingRecord(req, hash(pollToken))
            publishPendingLocked()
            return IntegrationResult.Ok(
                PairingRequestResponseDto(requestId, pairCode, pollToken, PairingStatus.PENDING, scopes, expiresAt, (PAIR_REQUEST_TTL_MS / 1000L).toInt()),
            )
        }
    }

    fun pollStatus(requestId: String, pollToken: String?): IntegrationResult<PairingStatusResponseDto> {
        val given = pollToken?.takeIf { it.isNotBlank() }
            ?: return IntegrationResult.Failure(FailureKind.UNAUTHORIZED, "缺少 pollToken")
        val now = nowMs()
        synchronized(lock) {
            pruneLocked(now)
            val rec = records[requestId]
                ?: return IntegrationResult.Failure(FailureKind.NOT_FOUND, "配对请求不存在或已过期")
            if (!eqConst(rec.pollTokenHash, hash(given))) {
                return IntegrationResult.Failure(FailureKind.UNAUTHORIZED, "pollToken 不匹配")
            }
            return IntegrationResult.Ok(
                when (rec.status) {
                    PairingStatus.PENDING -> PairingStatusResponseDto(requestId, PairingStatus.PENDING, pairCode = rec.request.pairCode, expiresAt = rec.request.expiresAt)
                    PairingStatus.APPROVED -> {
                        val tok = rec.issuedToken
                        if (tok == null) {
                            PairingStatusResponseDto(requestId, PairingStatus.APPROVED, clientId = rec.issuedClientId, grantedScopes = rec.grantedScopes, message = "令牌已领取")
                        } else {
                            if (rec.retrievedAt == null) records[requestId] = rec.copy(retrievedAt = now)
                            approvedResponse(requestId, rec.issuedClientId!!, tok, rec.grantedScopes)
                        }
                    }
                    PairingStatus.DENIED -> PairingStatusResponseDto(requestId, PairingStatus.DENIED, message = "用户已拒绝本次授权")
                    else -> PairingStatusResponseDto(requestId, PairingStatus.EXPIRED, message = "配对请求已过期")
                },
            )
        }
    }

    fun generateManualPin(defaultScopes: List<String> = IntegrationScopes.DEFAULT_GAME): ManualPairingPin {
        val pin = ManualPairingPin(pin6(), nowMs() + MANUAL_PIN_TTL_MS, IntegrationScopes.normalize(defaultScopes).ifEmpty { IntegrationScopes.DEFAULT_GAME })
        synchronized(lock) { _manualPin.value = pin }
        return pin
    }

    fun clearManualPin() {
        synchronized(lock) { _manualPin.value = null }
    }

    fun pairByCode(dto: PairingByCodeRequestDto, remoteAddress: String, isLoopback: Boolean): IntegrationResult<PairingStatusResponseDto> {
        val code = dto.pairCode.filter { it.isDigit() }
        if (code.length != 6) return IntegrationResult.Failure(FailureKind.BAD_REQUEST, "配对码必须为 6 位数字")
        val name = cleanName(dto.clientName)
        if (name.isBlank()) return IntegrationResult.Failure(FailureKind.BAD_REQUEST, "clientName 不能为空")
        val now = nowMs()
        synchronized(lock) {
            val active = _manualPin.value
            if (active == null || now >= active.expiresAt) {
                _manualPin.value = null
                return IntegrationResult.Failure(FailureKind.UNAUTHORIZED, "配对码已过期或未生成")
            }
            if (!eqConst(active.code, code)) return IntegrationResult.Failure(FailureKind.UNAUTHORIZED, "配对码不正确")
            _manualPin.value = null
            val granted = IntegrationScopes.normalize(dto.scopes).ifEmpty { active.defaultScopes }
                .filter { it in active.defaultScopes || it in IntegrationScopes.DEFAULT_GAME }
            val rawToken = CLIENT_TOKEN_PREFIX + hex(24)
            val client = PairedClient(
                clientId = cleanClientId(dto.clientId),
                clientName = name,
                clientType = cleanType(dto.clientType),
                tokenHash = hash(rawToken),
                grantedScopes = granted,
                isLoopback = isLoopback,
                lastRemoteAddress = remoteAddress.ifBlank { if (isLoopback) "127.0.0.1" else "unknown" },
                createdAt = now,
                lastSeenAt = now,
                persistent = dto.persistent ?: true,
            )
            upsertClientLocked(client)
            return IntegrationResult.Ok(approvedResponse("pin", client.clientId, rawToken, granted))
        }
    }

    fun approve(requestId: String, grantedScopes: Collection<String>? = null, persistent: Boolean? = null): PairedClient? {
        val now = nowMs()
        synchronized(lock) {
            pruneLocked(now)
            val rec = records[requestId] ?: return null
            if (rec.status != PairingStatus.PENDING) return null
            val scopes = IntegrationScopes.normalize(grantedScopes ?: rec.request.requestedScopes)
            val rawToken = CLIENT_TOKEN_PREFIX + hex(24)
            val client = PairedClient(
                clientId = rec.request.clientId,
                clientName = rec.request.clientName,
                clientType = rec.request.clientType,
                tokenHash = hash(rawToken),
                grantedScopes = scopes,
                isLoopback = rec.request.isLoopback,
                lastRemoteAddress = rec.request.remoteAddress,
                createdAt = now,
                lastSeenAt = now,
                persistent = persistent ?: rec.request.wantPersistent,
            )
            upsertClientLocked(client)
            records[requestId] = rec.copy(status = PairingStatus.APPROVED, issuedClientId = client.clientId, issuedToken = rawToken, grantedScopes = scopes, resolvedAt = now)
            publishPendingLocked()
            return client
        }
    }

    fun deny(requestId: String): Boolean = synchronized(lock) {
        pruneLocked(nowMs())
        val rec = records[requestId] ?: return false
        if (rec.status != PairingStatus.PENDING) return false
        records[requestId] = rec.copy(status = PairingStatus.DENIED, resolvedAt = nowMs())
        publishPendingLocked()
        true
    }

    fun authenticate(token: String?, remoteAddress: String? = null): PairedClient? {
        if (token.isNullOrBlank() || !token.startsWith(CLIENT_TOKEN_PREFIX)) return null
        val target = hash(token)
        val matched = _pairedClients.value.firstOrNull { eqConst(it.tokenHash, target) } ?: return null
        if (!remoteAddress.isNullOrBlank() && remoteAddress != matched.lastRemoteAddress) {
            synchronized(lock) {
                val next = _pairedClients.value.map {
                    if (it.clientId == matched.clientId) it.copy(lastSeenAt = nowMs(), lastRemoteAddress = remoteAddress) else it
                }
                _pairedClients.value = next
                runCatching { store?.save(next) }
            }
        }
        return matched
    }

    fun updateClientScopes(clientId: String, scopes: Collection<String>): Boolean = synchronized(lock) {
        val normalized = IntegrationScopes.normalize(scopes)
        val current = _pairedClients.value
        if (current.none { it.clientId == clientId }) return false
        val next = current.map { if (it.clientId == clientId) it.copy(grantedScopes = normalized) else it }
        _pairedClients.value = next
        runCatching { store?.save(next) }
        true
    }

    fun revokeClient(clientId: String): Boolean = synchronized(lock) {
        val next = _pairedClients.value.filterNot { it.clientId == clientId }
        if (next.size == _pairedClients.value.size) return false
        _pairedClients.value = next
        runCatching { store?.save(next) }
        true
    }

    fun revokeAll() = synchronized(lock) {
        _pairedClients.value = emptyList()
        runCatching { store?.save(emptyList()) }
    }

    fun buildPairingUri(host: String, port: Int, pin: ManualPairingPin? = _manualPin.value): String =
        "cpplayer://pair?host=$host&port=$port" + (pin?.let { "&code=${it.code}" }.orEmpty())

    private fun approvedResponse(requestId: String, clientId: String, token: String, scopes: List<String>): PairingStatusResponseDto {
        val base = baseUrlProvider().trimEnd('/')
        return PairingStatusResponseDto(
            requestId = requestId,
            status = PairingStatus.APPROVED,
            clientId = clientId,
            token = token,
            tokenType = "Bearer",
            grantedScopes = scopes,
            baseUrl = base,
            streamBaseUrl = "$base/stream",
            apiVersion = INTEGRATION_API_VERSION,
            capabilities = IntegrationScopes.toCapabilities(scopes),
            serverName = serverName(),
        )
    }

    private fun upsertClientLocked(client: PairedClient) {
        val next = listOf(client) + _pairedClients.value.filterNot { it.clientId == client.clientId }
        _pairedClients.value = next
        runCatching { store?.save(next) }
    }

    private fun publishPendingLocked() {
        _pendingRequests.value = records.values.filter { it.status == PairingStatus.PENDING }.map { it.request }.sortedBy { it.createdAt }
    }

    private fun pruneLocked(now: Long) {
        var changed = false
        val it = records.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            val r = e.value
            when {
                r.status == PairingStatus.PENDING && now >= r.request.expiresAt -> {
                    e.setValue(r.copy(status = PairingStatus.EXPIRED, resolvedAt = now)); changed = true
                }
                r.status == PairingStatus.APPROVED && r.retrievedAt != null && now - r.retrievedAt >= 30_000L && r.issuedToken != null ->
                    e.setValue(r.copy(issuedToken = null))
                r.status != PairingStatus.PENDING && now - (r.resolvedAt ?: r.request.expiresAt) >= 180_000L ->
                    it.remove()
            }
        }
        if (_manualPin.value?.let { now >= it.expiresAt } == true) _manualPin.value = null
        if (changed) publishPendingLocked()
    }

    companion object {
        const val CLIENT_TOKEN_PREFIX = "cpp_"
        const val PAIR_REQUEST_TTL_MS = 120_000L
        const val MANUAL_PIN_TTL_MS = 5 * 60_000L
        private const val MAX_PENDING_REQUESTS = 8

        private fun hex(bytes: Int) = (0 until bytes).joinToString("") { Random.nextInt(0, 256).toString(16).padStart(2, '0') }
        private fun pin6() = Random.nextInt(0, 1_000_000).toString().padStart(6, '0')
        private fun hash(s: String) = RemoteConfigCrypto.sha256Hex(s)
        private fun cleanName(raw: String) = raw.replace(Regex("[\\r\\n\\t]"), " ").trim().take(64)
        private fun cleanClientId(raw: String?) = raw?.trim()?.takeIf { it.isNotBlank() && it.length <= 80 } ?: hex(12)
        private fun cleanType(raw: String?) = when (raw?.trim()?.lowercase()) {
            "game", "overlay", "desktop", "mobile", "web" -> raw.trim().lowercase()
            "ai", "mcp" -> "ai"
            else -> "app"
        }
        private fun eqConst(a: String, b: String): Boolean {
            if (a.length != b.length) return false
            var diff = 0
            for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
            return diff == 0
        }
    }
}

sealed interface IntegrationAuthDecision {
    data class Allow(val principal: IntegrationPrincipal) : IntegrationAuthDecision
    data class Deny(val gate: IntegrationGate, val message: String) : IntegrationAuthDecision
}

/** 统一鉴权入口：独立配对令牌按 `grantedScopes` 判定；主令牌按对应面开关 + `isTokenSatisfied` 判定。 */
fun resolveIntegrationAuth(
    config: LocalServerConfig,
    pairing: IntegrationPairingManager?,
    bearerToken: String?,
    queryToken: String?,
    faceEnabled: Boolean,
    faceDisabledMessage: String,
    requiredPairedScope: String? = null,
    remoteAddress: String? = null,
): IntegrationAuthDecision {
    val provided = bearerToken?.takeIf { it.isNotEmpty() } ?: queryToken
    if (provided != null && provided.startsWith(IntegrationPairingManager.CLIENT_TOKEN_PREFIX)) {
        val client = pairing?.authenticate(provided, remoteAddress)
            ?: return IntegrationAuthDecision.Deny(IntegrationGate.UNAUTHORIZED, "设备令牌无效或已被撤销")
        if (requiredPairedScope != null && !client.hasScope(requiredPairedScope)) {
            return IntegrationAuthDecision.Deny(IntegrationGate.FACE_DISABLED, "该设备未被授予权限：$requiredPairedScope")
        }
        return IntegrationAuthDecision.Allow(IntegrationPrincipal.Paired(client))
    }
    if (!faceEnabled) return IntegrationAuthDecision.Deny(IntegrationGate.FACE_DISABLED, faceDisabledMessage)
    return if (isTokenSatisfied(config, provided)) {
        IntegrationAuthDecision.Allow(IntegrationPrincipal.Master)
    } else {
        IntegrationAuthDecision.Deny(IntegrationGate.UNAUTHORIZED, "令牌缺失或不匹配")
    }
}

fun resolveDataApiAuth(
    config: LocalServerConfig,
    pairing: IntegrationPairingManager?,
    bearerToken: String?,
    queryToken: String?,
    remoteAddress: String? = null,
) = resolveIntegrationAuth(
    config, pairing, bearerToken, queryToken,
    faceEnabled = config.exposeDataApi,
    faceDisabledMessage = "数据面未开放（local_server_expose_data_api = false），或请先通过快速配对授权",
    remoteAddress = remoteAddress,
)

fun resolveStreamAuth(
    config: LocalServerConfig,
    pairing: IntegrationPairingManager?,
    bearerToken: String?,
    queryToken: String?,
    remoteAddress: String? = null,
) = resolveIntegrationAuth(
    config, pairing, bearerToken, queryToken,
    faceEnabled = config.exposeStream,
    faceDisabledMessage = "媒体面未开放（local_server_expose_stream = false）",
    requiredPairedScope = IntegrationScopes.STREAM,
    remoteAddress = remoteAddress,
)

fun resolveMcpAuth(
    config: LocalServerConfig,
    pairing: IntegrationPairingManager?,
    bearerToken: String?,
    queryToken: String?,
    remoteAddress: String? = null,
) = resolveIntegrationAuth(
    config, pairing, bearerToken, queryToken,
    faceEnabled = config.exposeMcp,
    faceDisabledMessage = "MCP 服务未开放（local_server_expose_mcp = false）",
    requiredPairedScope = IntegrationScopes.MCP,
    remoteAddress = remoteAddress,
)

fun IntegrationPrincipal.allowsScope(scope: String): Boolean = when (this) {
    IntegrationPrincipal.Master -> true
    is IntegrationPrincipal.Paired -> client.hasScope(scope)
}

fun IntegrationPrincipal.allowsAnyScope(vararg scopes: String): Boolean = when (this) {
    IntegrationPrincipal.Master -> true
    is IntegrationPrincipal.Paired -> scopes.any { client.hasScope(it) }
}
