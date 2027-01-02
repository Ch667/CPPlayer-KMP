package cp.player.core.integration

import cp.player.core.control.LocalServerConfig
import cp.player.core.playback.RepeatMode
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.Routing
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import java.io.Writer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * 数据面路由的 JVM 实现（Android 与 Desktop 共用 `jvmMain`）。
 *
 * 同时支持：
 * - 主令牌（遵循 `exposeDataApi` / `allowRemoteControl` / `exposeMcp` 开关）
 * - 蓝牙式快速配对下发的独立设备令牌（遵循每设备独立的 `grantedScopes`）
 */
internal class KtorIntegrationRoutes(
    private val service: IntegrationService,
    private val pairing: IntegrationPairingManager? = null,
    private val activeConfig: (() -> LocalServerConfig)? = null,
) : KtorIntegrationRoutesHandle {

    private val mcpHandler = IntegrationMcpHandler(service)

    override fun mountInto(
        routing: Routing,
        gate: suspend (ApplicationCall) -> Boolean,
        mcpGate: suspend (ApplicationCall) -> Boolean,
    ) {
        val cfgProvider = activeConfig ?: { LocalServerConfig(exposeDataApi = true) }

        suspend fun ApplicationCall.authorizePrincipal(
            requiredAnyScopes: Array<String>? = null,
        ): IntegrationPrincipal? {
            if (activeConfig == null) {
                return if (gate(this)) IntegrationPrincipal.Master else null
            }
            val bearer = parseBearerToken(request.headers[HttpHeaders.Authorization])
            val query = request.queryParameters["token"]
            val remote = request.origin.remoteAddress
            val decision = resolveDataApiAuth(
                config = cfgProvider(),
                pairing = pairing,
                bearerToken = bearer,
                queryToken = query,
                remoteAddress = remote,
            )
            return when (decision) {
                is IntegrationAuthDecision.Allow -> {
                    val principal = decision.principal
                    if (requiredAnyScopes != null && requiredAnyScopes.isNotEmpty() &&
                        !principal.allowsAnyScope(*requiredAnyScopes)
                    ) {
                        respondIntegrationError(
                            HttpStatusCode.Forbidden,
                            ApiErrorCodes.FACE_DISABLED,
                            "当前设备缺少所需权限：${requiredAnyScopes.joinToString(" / ")}",
                        )
                        null
                    } else {
                        principal
                    }
                }
                is IntegrationAuthDecision.Deny -> {
                    val status = when (decision.gate) {
                        IntegrationGate.FACE_DISABLED -> HttpStatusCode.Forbidden
                        IntegrationGate.UNAUTHORIZED -> HttpStatusCode.Unauthorized
                        IntegrationGate.ALLOW -> HttpStatusCode.Forbidden
                    }
                    val code = when (decision.gate) {
                        IntegrationGate.FACE_DISABLED -> ApiErrorCodes.FACE_DISABLED
                        IntegrationGate.UNAUTHORIZED -> ApiErrorCodes.UNAUTHORIZED
                        IntegrationGate.ALLOW -> ApiErrorCodes.FACE_DISABLED
                    }
                    respondIntegrationError(status, code, decision.message)
                    null
                }
            }
        }

        fun ApplicationCall.callerTokenOverride(principal: IntegrationPrincipal): String? = when (principal) {
            IntegrationPrincipal.Master -> null
            is IntegrationPrincipal.Paired ->
                parseBearerToken(request.headers[HttpHeaders.Authorization])
                    ?.takeIf { it.isNotEmpty() }
                    ?: request.queryParameters["token"]
                    ?: ""
        }

        suspend fun ApplicationCall.authorizeMcpPrincipal(): Boolean {
            if (pairing != null) {
                val bearer = parseBearerToken(request.headers[HttpHeaders.Authorization])
                val query = request.queryParameters["token"]
                return when (val decision = resolveMcpAuth(cfgProvider(), pairing, bearer, query, request.origin.remoteAddress)) {
                    is IntegrationAuthDecision.Allow -> true
                    is IntegrationAuthDecision.Deny -> {
                        val status = if (decision.gate == IntegrationGate.FACE_DISABLED) {
                            HttpStatusCode.Forbidden
                        } else {
                            HttpStatusCode.Unauthorized
                        }
                        val code = if (decision.gate == IntegrationGate.FACE_DISABLED) {
                            ApiErrorCodes.FACE_DISABLED
                        } else {
                            ApiErrorCodes.UNAUTHORIZED
                        }
                        respondIntegrationError(status, code, decision.message)
                        false
                    }
                }
            }
            return mcpGate(this)
        }

        // ============ 发现与蓝牙式快速配对 ============

        val infoHandler: suspend (ApplicationCall) -> Unit = { call ->
            val cfg = cfgProvider()
            val mgr = pairing
            if (mgr != null) {
                call.respondIntegrationJson(
                    IntegrationJson.encodeToString(PairingInfoDto.serializer(), mgr.info(cfg)),
                )
            } else {
                call.respondIntegrationJson(
                    IntegrationJson.encodeToString(
                        PairingInfoDto.serializer(),
                        PairingInfoDto(
                            deviceName = INTEGRATION_APP_NAME,
                            platform = "desktop",
                            pairingEnabled = false,
                            lanDiscoveryEnabled = false,
                            requiresToken = cfg.requiresToken,
                        ),
                    ),
                )
            }
        }

        routing.get(IntegrationRoutes.PAIR_INFO) { infoHandler(call) }

        routing.post(IntegrationRoutes.PAIR_REQUEST) {
            val mgr = pairing ?: run {
                call.respondIntegrationError(
                    HttpStatusCode.Forbidden,
                    ApiErrorCodes.FACE_DISABLED,
                    "当前实例未启用快速配对",
                )
                return@post
            }
            if (!cfgProvider().allowQuickPairing) {
                call.respondIntegrationError(
                    HttpStatusCode.Forbidden,
                    ApiErrorCodes.FACE_DISABLED,
                    "快速配对未开放（local_server_allow_quick_pairing = false）",
                )
                return@post
            }
            val req = call.receiveJson(PairingRequestDto.serializer()) ?: return@post
            val remote = call.request.origin.remoteAddress
            val isLoopback = isLoopbackAddress(remote)
            when (val outcome = mgr.createRequest(req, remoteAddress = remote, isLoopback = isLoopback)) {
                is IntegrationResult.Ok -> call.respondText(
                    text = IntegrationJson.encodeToString(PairingRequestResponseDto.serializer(), outcome.value),
                    contentType = ContentType.Application.Json,
                    status = HttpStatusCode.Accepted,
                )
                is IntegrationResult.Failure -> call.respondIntegrationError(
                    status = HttpStatusCode.fromValue(outcome.kind.httpStatus),
                    code = outcome.kind.errorCode,
                    message = outcome.message,
                )
            }
        }

        routing.get(IntegrationRoutes.PAIR_STATUS) {
            val mgr = pairing ?: run {
                call.respondIntegrationError(
                    HttpStatusCode.Forbidden,
                    ApiErrorCodes.FACE_DISABLED,
                    "当前实例未启用快速配对",
                )
                return@get
            }
            val requestId = call.parameters["requestId"].orEmpty()
            val pollToken = parseBearerToken(call.request.headers[HttpHeaders.Authorization])
                ?: call.request.queryParameters["pollToken"]
            call.respondOutcome(mgr.pollStatus(requestId, pollToken), PairingStatusResponseDto.serializer())
        }

        routing.post(IntegrationRoutes.PAIR_BY_CODE) {
            val mgr = pairing ?: run {
                call.respondIntegrationError(
                    HttpStatusCode.Forbidden,
                    ApiErrorCodes.FACE_DISABLED,
                    "当前实例未启用快速配对",
                )
                return@post
            }
            if (!cfgProvider().allowQuickPairing) {
                call.respondIntegrationError(
                    HttpStatusCode.Forbidden,
                    ApiErrorCodes.FACE_DISABLED,
                    "快速配对未开放（local_server_allow_quick_pairing = false）",
                )
                return@post
            }
            val req = call.receiveJson(PairingByCodeRequestDto.serializer()) ?: return@post
            val remote = call.request.origin.remoteAddress
            val outcome = mgr.pairByCode(req, remoteAddress = remote, isLoopback = isLoopbackAddress(remote))
            call.respondOutcome(outcome, PairingStatusResponseDto.serializer())
        }

        routing.post(IntegrationRoutes.PAIR_REVOKE) {
            val principal = call.authorizePrincipal() ?: return@post
            when (principal) {
                is IntegrationPrincipal.Paired -> {
                    pairing?.revokeClient(principal.client.clientId)
                    call.respondIntegrationJson("""{"revoked":true}""")
                }
                IntegrationPrincipal.Master -> call.respondIntegrationError(
                    HttpStatusCode.BadRequest,
                    ApiErrorCodes.BAD_REQUEST,
                    "主令牌不支持自撤销，请在 CPPlayer 设置页重新生成令牌",
                )
            }
        }

        // ============ 基础元数据 / 音源 / 搜索 / 曲目 ============

        routing.get(IntegrationRoutes.META) {
            val principal = call.authorizePrincipal() ?: return@get
            call.respondIntegrationJson(
                IntegrationJson.encodeToString(MetaDto.serializer(), service.meta(principal)),
            )
        }

        routing.get(IntegrationRoutes.PROVIDERS) {
            call.authorizePrincipal(arrayOf(IntegrationScopes.CATALOG, IntegrationScopes.LIBRARY)) ?: return@get
            call.respondIntegrationJson(
                IntegrationJson.encodeToString(ProvidersDto.serializer(), service.providers()),
            )
        }

        routing.post(IntegrationRoutes.SEARCH) {
            val principal = call.authorizePrincipal(arrayOf(IntegrationScopes.CATALOG)) ?: return@post
            val request = call.receiveJson(SearchRequestDto.serializer()) ?: return@post
            call.respondOutcome(
                service.search(request, call.callerTokenOverride(principal)),
                SearchResponseDto.serializer(),
            )
        }

        routing.get(IntegrationRoutes.TRACK) {
            val principal = call.authorizePrincipal(arrayOf(IntegrationScopes.CATALOG)) ?: return@get
            val mediaId = call.parameters["mediaId"].orEmpty()
            call.respondOutcome(
                service.track(mediaId, call.callerTokenOverride(principal)),
                TrackDto.serializer(),
            )
        }

        routing.post(IntegrationRoutes.TRACK_BATCH) {
            val principal = call.authorizePrincipal(arrayOf(IntegrationScopes.CATALOG)) ?: return@post
            val request = call.receiveJson(TrackBatchRequestDto.serializer()) ?: return@post
            call.respondOutcome(
                service.tracks(request.mediaIds, call.callerTokenOverride(principal)),
                ListSerializer(TrackBatchItemDto.serializer()),
            )
        }

        // ============ 曲库 / 歌单 / 专辑 / 歌手 / 推荐 / 歌词 ============

        routing.get(IntegrationRoutes.ME_PLAYLISTS) {
            call.authorizePrincipal(arrayOf(IntegrationScopes.LIBRARY)) ?: return@get
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 50
            val offset = call.request.queryParameters["offset"]?.toIntOrNull() ?: 0
            call.respondOutcome(
                service.myPlaylists(limit, offset),
                PagedDto.serializer(PlaylistSummaryExtDto.serializer()),
            )
        }

        routing.get(IntegrationRoutes.PLAYLIST_TRACKS) {
            val principal = call.authorizePrincipal(
                arrayOf(IntegrationScopes.LIBRARY, IntegrationScopes.CATALOG),
            ) ?: return@get
            val mediaId = call.parameters["mediaId"].orEmpty()
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 100
            val offset = call.request.queryParameters["offset"]?.toIntOrNull() ?: 0
            call.respondOutcome(
                service.playlistTracks(mediaId, limit, offset, call.callerTokenOverride(principal)),
                PagedDto.serializer(TrackDto.serializer()),
            )
        }

        routing.get(IntegrationRoutes.ALBUM_DETAIL) {
            val principal = call.authorizePrincipal(arrayOf(IntegrationScopes.CATALOG)) ?: return@get
            val mediaId = call.parameters["mediaId"].orEmpty()
            call.respondOutcome(
                service.albumDetail(mediaId, call.callerTokenOverride(principal)),
                AlbumDetailDto.serializer(),
            )
        }

        routing.get(IntegrationRoutes.LIBRARY_RECENT) {
            val principal = call.authorizePrincipal(arrayOf(IntegrationScopes.LIBRARY)) ?: return@get
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 50
            call.respondOutcome(
                service.libraryRecent(limit, call.callerTokenOverride(principal)),
                ListSerializer(TrackDto.serializer()),
            )
        }

        routing.get(IntegrationRoutes.LIBRARY_DAILY) {
            val principal = call.authorizePrincipal(
                arrayOf(IntegrationScopes.LIBRARY, IntegrationScopes.CATALOG),
            ) ?: return@get
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 30
            call.respondOutcome(
                service.libraryDaily(limit, call.callerTokenOverride(principal)),
                ListSerializer(TrackDto.serializer()),
            )
        }

        routing.get(IntegrationRoutes.TRACK_LYRICS) {
            call.authorizePrincipal(arrayOf(IntegrationScopes.PLAYBACK, IntegrationScopes.CATALOG)) ?: return@get
            val mediaId = call.parameters["mediaId"].orEmpty()
            call.respondOutcome(service.trackLyrics(mediaId), TrackLyricsDto.serializer())
        }

        // ============ 音频流元数据（供游戏/DSP 后处理） ============

        routing.get(IntegrationRoutes.STREAM_INFO) {
            val principal = call.authorizePrincipal(arrayOf(IntegrationScopes.STREAM)) ?: return@get
            val mediaId = call.parameters["mediaId"].orEmpty()
            val quality = call.request.queryParameters["quality"]
            call.respondOutcome(
                service.streamInfo(
                    mediaId = mediaId,
                    quality = quality,
                    principal = principal,
                    tokenOverride = call.callerTokenOverride(principal),
                ),
                StreamInfoDto.serializer(),
            )
        }

        // ============ 播放状态与播控 ============

        routing.get(IntegrationRoutes.PLAYBACK) {
            val principal = call.authorizePrincipal(arrayOf(IntegrationScopes.PLAYBACK)) ?: return@get
            call.respondIntegrationJson(
                IntegrationJson.encodeToString(PlaybackDto.serializer(), service.playback(principal)),
            )
        }

        routing.get(IntegrationRoutes.PLAYBACK_LYRICS) {
            call.authorizePrincipal(arrayOf(IntegrationScopes.PLAYBACK)) ?: return@get
            call.respondOutcome(service.playbackLyrics(), PlaybackLyricsDto.serializer())
        }

        routing.get(IntegrationRoutes.PLAYBACK_QUEUE_GET) {
            val principal = call.authorizePrincipal(arrayOf(IntegrationScopes.PLAYBACK)) ?: return@get
            call.respondIntegrationJson(
                IntegrationJson.encodeToString(
                    PlaybackQueueDto.serializer(),
                    service.playbackQueueRead(call.callerTokenOverride(principal)),
                ),
            )
        }

        routing.post(IntegrationRoutes.PLAYBACK_QUEUE) {
            val principal = call.authorizePrincipal(arrayOf(IntegrationScopes.CONTROL)) ?: return@post
            val request = call.receiveJson(QueueRequestDto.serializer()) ?: return@post
            call.respondOutcome(service.playbackQueue(request, principal), PlaybackDto.serializer())
        }

        routing.post(IntegrationRoutes.PLAYBACK_SEEK) {
            val principal = call.authorizePrincipal(arrayOf(IntegrationScopes.CONTROL)) ?: return@post
            val request = call.receiveJson(SeekRequestDto.serializer()) ?: return@post
            call.respondOutcome(service.seekTo(request.positionMs, principal), PlaybackDto.serializer())
        }

        routing.post(IntegrationRoutes.PLAYBACK_VOLUME) {
            val principal = call.authorizePrincipal(arrayOf(IntegrationScopes.CONTROL)) ?: return@post
            val request = call.receiveJson(VolumeRequestDto.serializer()) ?: return@post
            call.respondOutcome(service.setVolume(request.volume, principal), PlaybackDto.serializer())
        }

        routing.post(IntegrationRoutes.PLAYBACK_MODE) {
            val principal = call.authorizePrincipal(arrayOf(IntegrationScopes.CONTROL)) ?: return@post
            val request = call.receiveJson(PlaybackModeRequestDto.serializer()) ?: return@post
            val repeat = request.repeatMode?.trim()?.uppercase()?.let { raw ->
                RepeatMode.entries.firstOrNull { it.name == raw } ?: run {
                    call.respondIntegrationError(
                        HttpStatusCode.BadRequest,
                        ApiErrorCodes.BAD_REQUEST,
                        "不支持的 repeatMode：$raw。可用：${RepeatMode.entries.joinToString(", ") { it.name }}",
                    )
                    return@post
                }
            }
            call.respondOutcome(service.setPlaybackMode(repeat, request.shuffle, principal), PlaybackDto.serializer())
        }

        routing.post(IntegrationRoutes.PLAYBACK_INDEX) {
            val principal = call.authorizePrincipal(arrayOf(IntegrationScopes.CONTROL)) ?: return@post
            val request = call.receiveJson(PlayAtRequestDto.serializer()) ?: return@post
            call.respondOutcome(service.playAt(request.index, principal), PlaybackDto.serializer())
        }

        routing.post(IntegrationRoutes.PLAYBACK_ACTION) {
            val principal = call.authorizePrincipal(arrayOf(IntegrationScopes.CONTROL)) ?: return@post
            val action = call.parameters["action"].orEmpty()
            call.respondOutcome(service.playbackAction(action, principal), PlaybackDto.serializer())
        }

        routing.get(IntegrationRoutes.EVENTS) {
            val principal = call.authorizePrincipal(arrayOf(IntegrationScopes.PLAYBACK)) ?: return@get
            call.streamPlaybackEvents(service, principal)
        }

        routing.get(STAGE_ROUTE_PATH) {
            if (!gate(call)) return@get
            call.respondText(
                text = renderAmbientStageHtml(),
                contentType = ContentType.Text.Html.withCharset(Charsets.UTF_8),
                status = HttpStatusCode.OK,
            )
        }

        // ---- MCP Streamable HTTP（无状态） ----
        routing.post(IntegrationRoutes.MCP) {
            if (!call.authorizeMcpPrincipal()) return@post
            val body = runCatching { call.receiveText() }.getOrNull().orEmpty()
            when (val response = mcpHandler.handle(body)) {
                is McpHttpResponse.Accepted -> call.respondText("", status = HttpStatusCode.Accepted)
                is McpHttpResponse.Json -> call.respondText(
                    text = response.body,
                    contentType = ContentType.Application.Json.withCharset(Charsets.UTF_8),
                    status = HttpStatusCode.fromValue(response.status),
                )
            }
        }

        routing.get(IntegrationRoutes.MCP) {
            if (!call.authorizeMcpPrincipal()) return@get
            call.response.header(HttpHeaders.Allow, "POST, OPTIONS")
            call.respondIntegrationError(
                HttpStatusCode.MethodNotAllowed,
                ApiErrorCodes.UNSUPPORTED,
                "此 MCP 端点为无状态 Streamable HTTP，请使用 POST 发送 JSON-RPC 请求",
            )
        }

        routing.delete(IntegrationRoutes.MCP) {
            if (!call.authorizeMcpPrincipal()) return@delete
            call.response.header(HttpHeaders.Allow, "POST, OPTIONS")
            call.respondIntegrationError(
                HttpStatusCode.MethodNotAllowed,
                ApiErrorCodes.UNSUPPORTED,
                "此 MCP 端点为无状态模式，无需关闭会话",
            )
        }
    }
}

private fun isLoopbackAddress(address: String): Boolean {
    val norm = address.trim().lowercase()
    return norm == "127.0.0.1" || norm == "::1" || norm == "0:0:0:0:0:0:0:1" || norm == "localhost"
}

/**
 * 宿主（`cp.player.core.control`）可见的内部视图。
 */
internal interface KtorIntegrationRoutesHandle : IntegrationRouteMount {
    fun mountInto(
        routing: Routing,
        gate: suspend (ApplicationCall) -> Boolean,
        mcpGate: suspend (ApplicationCall) -> Boolean = gate,
    )
}

internal val IntegrationJson: Json = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = true
}

internal suspend fun ApplicationCall.respondIntegrationError(
    status: HttpStatusCode,
    code: String,
    message: String,
) {
    respondText(
        text = IntegrationJson.encodeToString(
            ApiErrorDto.serializer(),
            ApiErrorDto(ApiErrorBody(code = code, message = message)),
        ),
        contentType = ContentType.Application.Json,
        status = status,
    )
}

internal suspend fun ApplicationCall.respondIntegrationJson(body: String) {
    respondText(body, ContentType.Application.Json, HttpStatusCode.OK)
}

internal suspend fun <T> ApplicationCall.respondOutcome(
    outcome: IntegrationResult<T>,
    serializer: KSerializer<T>,
) {
    when (outcome) {
        is IntegrationResult.Ok ->
            respondIntegrationJson(IntegrationJson.encodeToString(serializer, outcome.value))

        is IntegrationResult.Failure -> respondIntegrationError(
            status = HttpStatusCode.fromValue(outcome.kind.httpStatus),
            code = outcome.kind.errorCode,
            message = outcome.message,
        )
    }
}

internal suspend fun <T> ApplicationCall.receiveJson(serializer: KSerializer<T>): T? {
    val body = runCatching { receiveText() }.getOrNull().orEmpty()
    if (body.isBlank()) {
        respondIntegrationError(HttpStatusCode.BadRequest, ApiErrorCodes.BAD_REQUEST, "请求体不能为空")
        return null
    }
    return runCatching { IntegrationJson.decodeFromString(serializer, body) }
        .getOrElse { error ->
            respondIntegrationError(
                HttpStatusCode.BadRequest,
                ApiErrorCodes.BAD_REQUEST,
                "请求体不是合法 JSON：${error.message}",
            )
            null
        }
}

// ============ 事件流（SSE） ============

private const val SSE_HEARTBEAT_MS = 15_000L

private sealed interface SseMessage {
    data class Playback(val dto: PlaybackDto) : SseMessage
    data object Ping : SseMessage
}

private suspend fun ApplicationCall.streamPlaybackEvents(
    service: IntegrationService,
    principal: IntegrationPrincipal = IntegrationPrincipal.Master,
) {
    respondTextWriter(contentType = ContentType.Text.EventStream) {
        val states = service.playbackStates()

        val heartbeats = flow {
            while (true) {
                delay(SSE_HEARTBEAT_MS)
                emit(SseMessage.Ping)
            }
        }

        try {
            merge(
                states.map { SseMessage.Playback(service.playbackDto(it, principal)) },
                heartbeats,
            ).collect { message ->
                when (message) {
                    is SseMessage.Playback -> writeSsePlayback(message.dto)
                    SseMessage.Ping -> {
                        write(": ping\n\n")
                        flush()
                    }
                }
            }
        } catch (_: Throwable) {
            // 订阅者断开，或服务正在停止。
        }
    }
}

private fun Writer.writeSsePlayback(playback: PlaybackDto) {
    write("event: playback\n")
    write("data: ${IntegrationJson.encodeToString(PlaybackDto.serializer(), playback)}\n\n")
    flush()
}

actual fun createIntegrationRoutes(
    service: IntegrationService,
    pairing: IntegrationPairingManager?,
    activeConfig: (() -> LocalServerConfig)?,
): IntegrationRouteMount = KtorIntegrationRoutes(
    service = service,
    pairing = pairing,
    activeConfig = activeConfig,
)
