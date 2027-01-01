package cp.player.app.remote

import android.os.SystemClock
import android.util.Base64
import cp.player.app.ui.screen.McpControls as UI
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.readAvailable
import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** Public native client with a pinned redirect, S256 and explicit in-app consent.
 * Pending requests, one-use codes and the single user grant live only in this process.
 * All transitions except the read-only token lookup run on Main. */
internal object McpOAuth {
    private const val origin = "http://127.0.0.1:17863"
    private const val client = "https://rikkahub.github.io/oauth/client.json"
    private const val callback = "http://localhost:52134/oauth/callback"
    private const val resource = "$origin/mcp"
    private const val scopeName = "mcp"
    private val random = SecureRandom()
    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_PADDING or Base64.NO_WRAP or Base64.URL_SAFE)
    private fun nonce() = encode(ByteArray(32).also { random.nextBytes(it) })
    private fun now() = SystemClock.elapsedRealtime()
    private val statePattern = Regex("[a-zA-Z0-9_-]{16,180}")
    private val challengePattern = Regex("[a-zA-Z0-9_-]{43}")
    private val verifierPattern = Regex("[a-zA-Z0-9._~-]{43,128}")
    private data class Pending(val owner: McpSession, val state: String, val challenge: String,
        val handle: String, val label: String, val until: Long, var allowed: Boolean? = null)
    private data class Code(val owner: McpSession, val challenge: String, val value: String, val until: Long)
    private var pending: Pending? = null
    private var code: Code? = null
    private var cleanup: Job? = null
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var linked: McpSession? = null
    fun authorized(session: McpSession) = linked === session
    fun resolve(header: String) = linked?.takeIf {
        MessageDigest.isEqual(header.toByteArray(), "Bearer ${it.token}".toByteArray())
    }
    fun reset() {
        cleanup?.cancel(); cleanup = null
        pending = null; code = null; linked = null
        UI.approval = ""; UI.linked = false
    }
    fun decide(label: String, approved: Boolean) {
        val p = pending ?: return
        if (p.label != label || p.allowed != null || now() >= p.until || !McpBridge.current(p.owner)) return
        p.allowed = approved
        UI.approval = ""
        UI.recent = if (approved) "已确认，请回浏览器完成配对" else "已拒绝配对"
    }
    private fun Parameters.one(k: String) = getAll(k)?.singleOrNull()
    private fun validClient(p: Parameters) = p.one("client_id") == client && p.one("redirect_uri") == callback && p.one("resource") == resource
    private fun allowed(c: ApplicationCall): Boolean {
        val h = c.request.headers
        c.response.header("Cache-Control", "no-store")
        c.response.header("Referrer-Policy", "no-referrer")
        c.response.header("X-Content-Type-Options", "nosniff")
        c.response.header("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
        return h.getAll("Host")?.singleOrNull() == "127.0.0.1:17863" && (h["Origin"] == null || h.getAll("Origin")?.singleOrNull() == origin)
    }
    private suspend fun json(c: ApplicationCall, body: JsonObject) = c.respondText(body.toString(), ContentType.Application.Json)
    private suspend fun invalid(c: ApplicationCall) = c.respondText("""{"error":"invalid_request"}""", ContentType.Application.Json, HttpStatusCode.BadRequest)
    private suspend fun metadata(c: ApplicationCall) {
        if (!allowed(c)) return invalid(c)
        json(c, buildJsonObject {
            put("resource", resource)
            putJsonArray("authorization_servers") { add(JsonPrimitive(origin)) }
            putJsonArray("scopes_supported") { add(JsonPrimitive(scopeName)) }
            putJsonArray("bearer_methods_supported") { add(JsonPrimitive("header")) }
        })
    }
    private suspend fun page(c: ApplicationCall, text: String, handle: String? = null) {
        val refresh = if (handle == null) "" else """<meta http-equiv="refresh" content="2;url=/oauth/pair?p=$handle">"""
        c.respondText("""<!doctype html><html lang="zh"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">$refresh<title>MCP</title></head><body><main><h2>CPPlayer · MCP</h2>$text</main></body></html>""",ContentType.Text.Html.withCharset(Charsets.UTF_8))
    }
    private suspend fun form(c: ApplicationCall): Parameters? {
        if (!c.request.contentType().match(ContentType.Application.FormUrlEncoded)) return null
        val bytes = ByteArray(8193)
        val ch = c.receiveChannel()
        val n = withTimeoutOrNull(4500L) {
            var size = 0
            while (size < bytes.size) {
                val amount = ch.readAvailable(bytes, size, bytes.size - size)
                if (amount < 0) break
                size += amount
            }
            size
        } ?: return null
        if (n >= bytes.size) return null
        return runCatching { parseQueryString(bytes.decodeToString(0, n)) }.getOrNull()
    }
    fun mount(routes: Route, session: () -> McpSession?) {
        routes.get("/.well-known/oauth-protected-resource/mcp") { metadata(call) }
        routes.get("/.well-known/oauth-protected-resource") { metadata(call) }
        routes.get("/.well-known/oauth-authorization-server") {
            if (!allowed(call)) return@get invalid(call)
            json(call, buildJsonObject {
                put("issuer", origin); put("authorization_endpoint", "$origin/oauth/authorize"); put("token_endpoint", "$origin/oauth/token")
                put("client_id_metadata_document_supported", true)
                putJsonArray("response_types_supported") { add(JsonPrimitive("code")) }
                putJsonArray("grant_types_supported") { add(JsonPrimitive("authorization_code")) }
                putJsonArray("token_endpoint_auth_methods_supported") { add(JsonPrimitive("none")) }
                putJsonArray("code_challenge_methods_supported") { add(JsonPrimitive("S256")) }
                putJsonArray("scopes_supported") { add(JsonPrimitive(scopeName)) }
            })
        }
        routes.get("/oauth/authorize") {
            val c = call
            if (!allowed(c)) return@get invalid(c)
            val q = c.request.queryParameters
            val challenge = q.one("code_challenge").orEmpty()
            val state = q.one("state").orEmpty()
            if (!validClient(q) || q.one("response_type") != "code" || q.one("code_challenge_method") != "S256" ||
                q.one("scope") != scopeName || !statePattern.matches(state) || !challengePattern.matches(challenge)) return@get invalid(c)
            val handle = withContext(Dispatchers.Main.immediate) {
                val owner = session() ?: return@withContext null
                if (pending?.let { now() < it.until } == true || code?.let { now() < it.until } == true) return@withContext null
                val p = Pending(owner, state, challenge, nonce(), (100000 + random.nextInt(900000)).toString(), now() + 180000L)
                pending = p; UI.approval = p.label
                cleanup?.cancel()
                cleanup = main.launch {
                    delay(180000L)
                    if (pending === p) { pending = null; UI.approval = "" }
                }
                p.handle
            } ?: return@get page(c, "<p>请先开启 MCP，或完成上次配对后重试。</p>")
            c.respondRedirect("$origin/oauth/pair?p=$handle", permanent = false)
        }
        routes.get("/oauth/pair") {
            val c = call
            if (!allowed(c)) return@get invalid(c)
            val handle = c.request.queryParameters.one("p") ?: return@get invalid(c)
            val response = withContext(Dispatchers.Main.immediate) {
                val p = pending ?: return@withContext null
                if (p.handle != handle || p.owner !== session() || now() >= p.until) return@withContext null
                if (p.allowed == null) return@withContext p.label to ""
                pending = null; cleanup?.cancel(); UI.approval = ""
                val query = if (p.allowed == true) {
                    val grant = Code(p.owner, p.challenge, nonce(), now() + 60000L)
                    code = grant
                    "code=${grant.value}"
                } else "error=access_denied"
                p.label to "$callback?$query&state=${p.state}"
            } ?: return@get page(c, "<p>配对已结束或失效，请在客户端重新发起。</p>")
            if (response.second.isNotEmpty()) c.respondRedirect(response.second, permanent = false)
            else page(c, "<p>仅在你刚刚从 RikkaHub 发起授权时继续。</p><h1>${response.first}</h1><p>打开 CPPlayer → 设置 → 连接与集成 → MCP，核对配对码后批准，再回到本页自动继续。请勿分享本页链接。</p>",handle)
        }
        routes.post("/oauth/token") {
            val c = call
            if (!allowed(c)) return@post invalid(c)
            val args = form(c) ?: return@post invalid(c)
            val verifier = args.one("code_verifier").orEmpty()
            if (!validClient(args) || args.one("grant_type") != "authorization_code" || !verifierPattern.matches(verifier)) return@post invalid(c)
            val proof = encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
            val token = withContext(Dispatchers.Main.immediate) {
                val g = code ?: return@withContext null
                if (g.owner !== session() || now() >= g.until || g.value != args.one("code") || g.challenge != proof) return@withContext null
                code = null
                val next = McpSession(nonce())
                linked = next; UI.linked = true; UI.recent = "OAuth 连接已授权"
                next.token
            } ?: return@post c.respondText("""{"error":"invalid_grant"}""", ContentType.Application.Json, HttpStatusCode.BadRequest)
            json(c, buildJsonObject { put("access_token", token); put("token_type", "Bearer"); put("scope", scopeName) })
        }
    }
}
