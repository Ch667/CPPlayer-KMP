package cp.player.core.control

import cp.player.core.integration.ApiErrorCodes
import cp.player.core.integration.IntegrationAuthDecision
import cp.player.core.integration.IntegrationGate
import cp.player.core.integration.IntegrationPairingManager
import cp.player.core.integration.IntegrationPrincipal
import cp.player.core.integration.IntegrationRouteMount
import cp.player.core.integration.IntegrationRoutes
import cp.player.core.integration.IntegrationScopes
import cp.player.core.integration.KtorIntegrationRoutesHandle
import cp.player.core.integration.allowsScope
import cp.player.core.integration.decideDataApiGate
import cp.player.core.integration.decideMcpGate
import cp.player.core.integration.parseBearerToken
import cp.player.core.integration.resolveStreamAuth
import cp.player.core.integration.respondIntegrationError
import cp.player.core.util.isTcpPortBindable
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.origin
import io.ktor.server.response.header
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.options
import io.ktor.server.routing.routing
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URI

/**
 * [LocalServer] 的 JVM 实现（Android 与 Desktop 共用）——**流输出与开放集成服务**。
 *
 * 基于 Ktor CIO。支持：
 * - `GET /health`（存活探测）
 * - `GET / HEAD /stream?mediaId=…&quality=…&token=…`（字节直通 + 本地文件 Range + CORS + 后处理元信息头）
 * - `/api/v1/...`（数据面、快速配对与扩展曲库路由）
 * - `POST /mcp`（MCP Streamable HTTP）
 */
internal class KtorLocalServer(
    private val config: LocalServerConfig,
    private val resolveStreamUrl: suspend (mediaId: String?) -> StreamTarget?,
    private val resolveStreamWithQuality: (suspend (mediaId: String?, quality: String?) -> StreamTarget?)? = null,
    private val integration: IntegrationRouteMount? = null,
    private val pairing: IntegrationPairingManager? = null,
    private val activeConfig: () -> LocalServerConfig = { config },
) : LocalServer {

    private val _status = MutableStateFlow(
        LocalServerStatus(
            running = false,
            bindAddress = config.bindAddress,
            streamPort = config.streamPort,
        )
    )
    override val status: StateFlow<LocalServerStatus> = _status.asStateFlow()

    private var engine: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

    override fun start() {
        if (engine != null) return
        if (!isTcpPortBindable(config.bindAddress, config.streamPort)) {
            _status.value = _status.value.copy(
                running = false,
                error = "流输出端口 ${config.streamPort} 启动失败：端口被占用（可能有另一个 CPPlayer 实例正在运行）",
            )
            return
        }
        try {
            val server = embeddedServer(
                CIO,
                port = config.streamPort,
                host = config.bindAddress,
            ) {
                installCrossOriginSupport(activeConfig)
                routing {
                    get("/health") {
                        call.respondJson(
                            buildJsonObject {
                                put("code", JsonPrimitive(200))
                                put("status", JsonPrimitive("ok"))
                                put("streamPort", JsonPrimitive(config.streamPort))
                                put("pairingEnabled", JsonPrimitive(activeConfig().allowQuickPairing))
                            }
                        )
                    }

                    head("/stream") {
                        handleStream(call, headOnly = true)
                    }

                    get("/stream") {
                        handleStream(call, headOnly = false)
                    }

                    options("{...}") { call.respondText(text = "", status = HttpStatusCode.NoContent) }

                    (integration as? KtorIntegrationRoutesHandle)?.mountInto(
                        routing = this,
                        gate = { call -> call.ensureDataFaceAuthorized() },
                        mcpGate = { call -> call.ensureMcpAuthorized() },
                    )
                }
            }
            server.start(wait = false)
            engine = server
            _status.value = _status.value.copy(running = true, error = null)
        } catch (e: Throwable) {
            engine = null
            _status.value = _status.value.copy(
                running = false,
                error = "流输出端口 ${config.streamPort} 启动失败：${e.message ?: e.javaClass.simpleName}",
            )
        }
    }

    override fun stop() {
        runCatching { engine?.stop(gracePeriodMillis = 300, timeoutMillis = 1_000) }
        engine = null
        _status.value = _status.value.copy(running = false)
    }

    // ============ 音频流分发（兼容远程 HTTP 与本地文件 + Range + 后处理头） ============

    private suspend fun handleStream(call: ApplicationCall, headOnly: Boolean) {
        val principal = call.ensureStreamAuthorized() ?: return
        val mediaId = call.request.queryParameters["mediaId"]
        val quality = call.request.queryParameters["quality"]?.takeIf { it.isNotBlank() }

        val target = try {
            if (quality != null && resolveStreamWithQuality != null) {
                resolveStreamWithQuality.invoke(mediaId, quality)
            } else {
                resolveStreamUrl(mediaId)
            }
        } catch (_: Throwable) {
            null
        }
        if (target == null) {
            call.respondJson(
                jsonError(if (mediaId.isNullOrBlank()) "当前没有可输出的曲目" else "无法解析曲目: $mediaId"),
                HttpStatusCode.NotFound,
            )
            return
        }
        if (target.drmProtected) {
            call.respondJson(
                jsonError("DRM 加密音频不支持对外分发", code = 403),
                HttpStatusCode.Forbidden,
            )
            return
        }

        // 附带 CORS 与音频后处理元信息头（支持 Web Audio API / Unity / Godot / FMOD / FFmpeg）
        call.attachStreamPostProcessHeaders(
            mediaId = mediaId,
            target = target,
            audioProcessAllowed = principal.allowsScope(IntegrationScopes.STREAM),
        )

        val localFile = resolveLocalFile(target.url)
        if (localFile != null) {
            serveLocalFile(call, localFile, target, headOnly)
        } else {
            relayHttp(call, target, headOnly)
        }
    }

    private fun ApplicationCall.attachStreamPostProcessHeaders(
        mediaId: String?,
        target: StreamTarget,
        audioProcessAllowed: Boolean,
    ) {
        response.header("Access-Control-Allow-Origin", "*")
        response.header(
            "Access-Control-Expose-Headers",
            "Content-Length, Content-Range, Accept-Ranges, Content-Type, " +
                "X-CPPlayer-Media-Id, X-CPPlayer-Codec, X-CPPlayer-Duration-Ms, X-CPPlayer-Quality, X-CPPlayer-Audio-Process",
        )
        mediaId?.takeIf { it.isNotBlank() }?.let { response.header("X-CPPlayer-Media-Id", it) }
        target.codec?.takeIf { it.isNotBlank() }?.let { response.header("X-CPPlayer-Codec", it) }
        target.durationMs?.takeIf { it > 0L }?.let { response.header("X-CPPlayer-Duration-Ms", it.toString()) }
        target.qualityLevel?.takeIf { it.isNotBlank() }?.let { response.header("X-CPPlayer-Quality", it) }
        response.header("X-CPPlayer-Audio-Process", if (audioProcessAllowed) "allowed" else "restricted")
    }

    private fun resolveLocalFile(rawUrl: String): File? {
        if (rawUrl.isBlank()) return null
        if (rawUrl.startsWith("http://", ignoreCase = true) || rawUrl.startsWith("https://", ignoreCase = true)) {
            return null
        }
        val file = if (rawUrl.startsWith("file://", ignoreCase = true)) {
            runCatching { File(URI(rawUrl)) }.getOrNull()
        } else {
            File(rawUrl)
        }
        return file?.takeIf { it.exists() && it.isFile && it.canRead() }
    }

    private suspend fun serveLocalFile(
        call: ApplicationCall,
        file: File,
        target: StreamTarget,
        headOnly: Boolean,
    ) {
        val total = file.length()
        val mime = guessAudioMime(target.codec, file.name)
        val contentType = runCatching { ContentType.parse(mime) }.getOrDefault(ContentType.Application.OctetStream)
        val rangeHeader = call.request.headers[HttpHeaders.Range]
        call.response.header(HttpHeaders.AcceptRanges, "bytes")

        val byteRange = parseByteRange(rangeHeader, total)
        if (rangeHeader != null && byteRange == null) {
            call.response.header(HttpHeaders.ContentRange, "bytes */$total")
            call.respondText("", status = HttpStatusCode.RequestedRangeNotSatisfiable)
            return
        }

        val start = byteRange?.first ?: 0L
        val end = byteRange?.last ?: (total - 1L).coerceAtLeast(0L)
        val length = if (total == 0L) 0L else (end - start + 1L)
        val status = if (byteRange != null) HttpStatusCode.PartialContent else HttpStatusCode.OK

        call.response.header(HttpHeaders.ContentLength, length.toString())
        if (byteRange != null) {
            call.response.header(HttpHeaders.ContentRange, "bytes $start-$end/$total")
        }
        call.response.header(HttpHeaders.ContentType, contentType.toString())

        if (headOnly) {
            call.respondText("", contentType = contentType, status = status)
            return
        }

        call.respondOutputStream(contentType = contentType, status = status) {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val buffer = ByteArray(DEFAULT_BUFFER_BYTES)
                var remaining = length
                while (remaining > 0L) {
                    val toRead = minOf(remaining, buffer.size.toLong()).toInt()
                    val read = raf.read(buffer, 0, toRead)
                    if (read <= 0) break
                    write(buffer, 0, read)
                    remaining -= read
                }
            }
        }
    }

    private fun parseByteRange(header: String?, total: Long): LongRange? {
        if (header.isNullOrBlank() || total <= 0L) return null
        val match = Regex("^bytes=(\\d*)-(\\d*)$", RegexOption.IGNORE_CASE).matchEntire(header.trim())
            ?: return null
        val startStr = match.groupValues[1]
        val endStr = match.groupValues[2]
        if (startStr.isEmpty() && endStr.isEmpty()) return null
        return if (startStr.isEmpty()) {
            val suffix = endStr.toLongOrNull() ?: return null
            if (suffix <= 0L) return null
            val start = (total - suffix).coerceAtLeast(0L)
            start..(total - 1L)
        } else {
            val start = startStr.toLongOrNull() ?: return null
            val end = if (endStr.isEmpty()) total - 1L else endStr.toLongOrNull() ?: return null
            if (start < 0L || start >= total || end < start) return null
            start..minOf(end, total - 1L)
        }
    }

    private suspend fun relayHttp(call: ApplicationCall, target: StreamTarget, headOnly: Boolean) {
        val rangeHeader = call.request.headers[HttpHeaders.Range]

        val conn = try {
            (URI(target.url).toURL().openConnection() as HttpURLConnection).apply {
                requestMethod = if (headOnly) "HEAD" else "GET"
                connectTimeout = 10_000
                readTimeout = 0
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                target.headers.forEach { (name, value) -> setRequestProperty(name, value) }
                rangeHeader?.takeIf { it.isNotBlank() }?.let { setRequestProperty(HttpHeaders.Range, it) }
                target.cookie?.takeIf { it.isNotBlank() }?.let { setRequestProperty("Cookie", it) }
            }
        } catch (e: Throwable) {
            call.respondJson(jsonError("上游连接失败：${e.message}"), HttpStatusCode.BadGateway)
            return
        }

        val code = try {
            conn.responseCode
        } catch (e: Throwable) {
            runCatching { conn.disconnect() }
            call.respondJson(jsonError("上游无响应：${e.message}"), HttpStatusCode.BadGateway)
            return
        }

        if (code !in 200..299) {
            runCatching { conn.disconnect() }
            call.respondJson(jsonError("上游返回 HTTP $code"), HttpStatusCode.fromValue(code))
            return
        }

        conn.getHeaderField(HttpHeaders.ContentLength)
            ?.let { call.response.header(HttpHeaders.ContentLength, it) }
        conn.getHeaderField(HttpHeaders.ContentRange)
            ?.let { call.response.header(HttpHeaders.ContentRange, it) }
        conn.getHeaderField(HttpHeaders.AcceptRanges)
            ?.let { call.response.header(HttpHeaders.AcceptRanges, it) }
            ?: call.response.header(HttpHeaders.AcceptRanges, "bytes")

        val contentType = conn.contentType
            ?.let { runCatching { ContentType.parse(it) }.getOrNull() }
            ?: runCatching { ContentType.parse(guessAudioMime(target.codec, target.url)) }
                .getOrDefault(ContentType.Application.OctetStream)

        if (headOnly) {
            runCatching { conn.disconnect() }
            call.respondText("", contentType = contentType, status = HttpStatusCode.fromValue(code))
            return
        }

        call.respondOutputStream(
            contentType = contentType,
            status = HttpStatusCode.fromValue(code),
        ) {
            try {
                conn.inputStream.use { it.copyTo(this) }
            } finally {
                runCatching { conn.disconnect() }
            }
        }
    }

    // ============ 鉴权闸门 ============

    private suspend fun ApplicationCall.ensureStreamAuthorized(): IntegrationPrincipal? {
        val bearer = parseBearerToken(request.headers[HttpHeaders.Authorization])
        val query = request.queryParameters["token"]
        val provided = bearer?.takeIf { it.isNotEmpty() } ?: query
        val cfg = activeConfig()
        // 独立配对令牌走 pairing 校验；主令牌始终委托共用规则 isTokenSatisfied
        if (provided != null && provided.startsWith(IntegrationPairingManager.CLIENT_TOKEN_PREFIX)) {
            return when (val decision = resolveStreamAuth(cfg, pairing, bearer, query, request.origin.remoteAddress)) {
                is IntegrationAuthDecision.Allow -> decision.principal
                is IntegrationAuthDecision.Deny -> {
                    if (decision.gate == IntegrationGate.FACE_DISABLED) {
                        respondIntegrationError(HttpStatusCode.Forbidden, ApiErrorCodes.FACE_DISABLED, decision.message)
                    } else {
                        respondJson(jsonError("unauthorized", code = 401), HttpStatusCode.Unauthorized)
                    }
                    null
                }
            }
        }
        if (!cfg.exposeStream) {
            respondIntegrationError(
                HttpStatusCode.Forbidden,
                ApiErrorCodes.FACE_DISABLED,
                "媒体面未开放（local_server_expose_stream = false）",
            )
            return null
        }
        if (isTokenSatisfied(cfg, provided)) return IntegrationPrincipal.Master
        respondJson(jsonError("unauthorized", code = 401), HttpStatusCode.Unauthorized)
        return null
    }

    private suspend fun ApplicationCall.ensureDataFaceAuthorized(): Boolean {
        val gate = decideDataApiGate(
            config = activeConfig(),
            bearerToken = parseBearerToken(request.headers[HttpHeaders.Authorization]),
            queryToken = request.queryParameters["token"],
        )
        return when (gate) {
            IntegrationGate.ALLOW -> true
            IntegrationGate.FACE_DISABLED -> {
                respondIntegrationError(
                    HttpStatusCode.Forbidden,
                    ApiErrorCodes.FACE_DISABLED,
                    "数据面未开放（local_server_expose_data_api = false）",
                )
                false
            }
            IntegrationGate.UNAUTHORIZED -> {
                respondIntegrationError(
                    HttpStatusCode.Unauthorized,
                    ApiErrorCodes.UNAUTHORIZED,
                    "令牌缺失或不匹配",
                )
                false
            }
        }
    }

    private suspend fun ApplicationCall.ensureMcpAuthorized(): Boolean {
        val gate = decideMcpGate(
            config = activeConfig(),
            bearerToken = parseBearerToken(request.headers[HttpHeaders.Authorization]),
            queryToken = request.queryParameters["token"],
        )
        return when (gate) {
            IntegrationGate.ALLOW -> true
            IntegrationGate.FACE_DISABLED -> {
                respondIntegrationError(
                    HttpStatusCode.Forbidden,
                    ApiErrorCodes.FACE_DISABLED,
                    "MCP 服务未开放（local_server_expose_mcp = false）",
                )
                false
            }
            IntegrationGate.UNAUTHORIZED -> {
                respondIntegrationError(
                    HttpStatusCode.Unauthorized,
                    ApiErrorCodes.UNAUTHORIZED,
                    "令牌缺失或不匹配",
                )
                false
            }
        }
    }

    // ============ 工具 ============

    private fun jsonError(message: String, code: Int = 500) = buildJsonObject {
        put("code", JsonPrimitive(code))
        put("msg", JsonPrimitive(message))
    }

    private suspend fun ApplicationCall.respondJson(
        body: kotlinx.serialization.json.JsonObject,
        status: HttpStatusCode = HttpStatusCode.OK,
    ) {
        respondText(body.toString(), ContentType.Application.Json, status)
    }

    private fun guessAudioMime(codec: String?, url: String): String {
        val norm = codec?.trim()?.lowercase().orEmpty()
        val ext = url.substringBefore('?').substringBefore('#').substringAfterLast('.', "").lowercase()
        return when {
            norm.contains("flac") || ext == "flac" -> "audio/flac"
            norm.contains("wav") || norm.contains("pcm") || ext == "wav" -> "audio/wav"
            norm.contains("ogg") || norm.contains("vorbis") || ext == "ogg" -> "audio/ogg"
            norm.contains("opus") || ext == "opus" -> "audio/opus"
            norm.contains("aac") || ext == "aac" -> "audio/aac"
            norm.contains("alac") || norm.contains("m4a") || norm.contains("mp4") ||
                ext == "m4a" || ext == "mp4" -> "audio/mp4"
            norm.contains("ape") || ext == "ape" -> "audio/x-ape"
            else -> "audio/mpeg"
        }
    }

    private companion object {
        const val USER_AGENT = "CPPlayer/1.0"
        const val DEFAULT_BUFFER_BYTES = 32 * 1024
    }
}

private fun Application.installCrossOriginSupport(activeConfig: () -> LocalServerConfig) {
    intercept(ApplicationCallPipeline.Setup) {
        val request = context.request
        if (!request.headers.contains(HttpHeaders.Origin)) return@intercept
        val cfg = activeConfig()
        val path = request.local.uri.substringBefore('?')
        val isPublicPairOrDiscover =
            path == IntegrationRoutes.PAIR_INFO ||
                path.startsWith("/api/v1/pair/")
        // 未配令牌且非快速配对发现路径时不放开跨源，避免网页无令牌偷读本机数据
        if (cfg.accessToken.isBlank() && !(cfg.allowQuickPairing && isPublicPairOrDiscover) &&
            !request.headers.contains(HttpHeaders.Authorization)
        ) {
            return@intercept
        }
        val response = context.response
        response.header("Access-Control-Allow-Origin", "*")
        response.header("Access-Control-Allow-Methods", "GET, HEAD, POST, DELETE, OPTIONS")
        response.header(
            "Access-Control-Allow-Headers",
            "Authorization, Content-Type, Range, Accept, Mcp-Session-Id, MCP-Protocol-Version, Last-Event-ID",
        )
        response.header(
            "Access-Control-Expose-Headers",
            "Mcp-Session-Id, Content-Length, Content-Range, Accept-Ranges, Content-Type, " +
                "X-CPPlayer-Media-Id, X-CPPlayer-Codec, X-CPPlayer-Duration-Ms, X-CPPlayer-Quality, X-CPPlayer-Audio-Process",
        )
        response.header("Access-Control-Max-Age", "600")
        response.header("Access-Control-Allow-Private-Network", "true")
    }
}

actual fun createLocalServer(
    config: LocalServerConfig,
    integration: IntegrationRouteMount?,
    activeConfig: () -> LocalServerConfig,
    resolveStreamWithQuality: (suspend (mediaId: String?, quality: String?) -> StreamTarget?)?,
    pairing: IntegrationPairingManager?,
    resolveStreamUrl: suspend (mediaId: String?) -> StreamTarget?,
): LocalServer = KtorLocalServer(
    config = config,
    resolveStreamUrl = resolveStreamUrl,
    resolveStreamWithQuality = resolveStreamWithQuality,
    integration = integration,
    pairing = pairing,
    activeConfig = activeConfig,
)

actual fun resolveAdvertisedHost(bindAddress: String): String {
    if (bindAddress != LocalServerConfig.BIND_ALL) return bindAddress
    return runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<java.net.Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull() ?: LocalServerConfig.BIND_LOOPBACK
}
