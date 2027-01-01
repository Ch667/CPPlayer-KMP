package cp.player.app.remote

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import android.os.SystemClock
import android.util.Base64
import android.widget.Toast
import cp.player.app.ui.screen.McpControls as UI
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.cio.*
import io.ktor.server.engine.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.security.SecureRandom

/** One opt-in session per process. Never advertise on LAN or share the player's API token. */
object McpBridge {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private val gate = Mutex()
    @Volatile private var active: McpSession? = null
    private var expiry: Job? = null
    private var writeUntil = 0L
    private const val host = "127.0.0.1"
    private const val maxBytes = 65536

    fun install(context: Context) {
        val app = context.applicationContext
        UI.toggle = { start -> if (!UI.busy) change(start) }
        UI.edit = ::editing
        UI.renew = {
            if (UI.running) {
                resetSession(true)
                Toast.makeText(app, "令牌已更换，请重新复制", Toast.LENGTH_SHORT).show()
            }
        }
        UI.copyValue = copy@{ key ->
            val s = active ?: return@copy
            val value = when (key) {
                "url" -> UI.endpoint
                "token" -> s.token
                else -> "Bearer ${s.token}"
            }
            val clip = ClipData.newPlainText("CPPlayer MCP", value)
            if (key != "url") clip.description.extras = PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
            app.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
            Toast.makeText(app, "已复制", Toast.LENGTH_SHORT).show()
        }
        UI.ready = true
    }

    private fun editing(enabled: Boolean) {
        expiry?.cancel()
        UI.editing = enabled && UI.running
        writeUntil = if (UI.editing) SystemClock.elapsedRealtime() + 900_000L else 0L
        if (UI.editing) expiry = scope.launch {
            delay(900_000L)
            UI.editing = false
            writeUntil = 0L
        }
    }

    internal fun canEdit() = UI.editing && SystemClock.elapsedRealtime() < writeUntil
    internal fun current(s: McpSession) = active === s && UI.running && s.sameAccount()

    private fun resetSession(start: Boolean) {
        active = null
        UI.playback = false
        editing(false)
        UI.recent = ""
        if (start) {
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            active = McpSession(Base64.encodeToString(bytes, Base64.NO_PADDING or Base64.NO_WRAP or Base64.URL_SAFE))
        }
    }

    private fun change(start: Boolean) {
        UI.busy = true
        UI.running = false
        resetSession(false)
        scope.launch {
            try {
                if (start) {
                    val engine = withContext(Dispatchers.IO) {
                        ServerSocket().use { it.bind(InetSocketAddress(host, UI.port)) }
                        embeddedServer(CIO, host = host, port = UI.port) {
                            routing {
                                post("/mcp") { serve(call) }
                                get("/mcp") { call.respond(HttpStatusCode.MethodNotAllowed) }
                                delete("/mcp") { call.respond(HttpStatusCode.MethodNotAllowed) }
                            }
                        }.also { it.start(wait = false) }
                    }
                    server = engine
                    resetSession(true)
                    UI.running = true
                    UI.status = "仅本机 · ${UI.endpoint}"
                } else {
                    val engine = server
                    server = null
                    withContext(Dispatchers.IO) { engine?.stop(100, 1200) }
                    UI.status = "连接已关闭 · 旧令牌已失效"
                }
            } catch (_: Exception) {
                resetSession(false)
                UI.status = "本机服务切换失败，请检查端口 ${UI.port} 是否被占用"
            } finally { UI.busy = false }
        }
    }

    private suspend fun serve(c: ApplicationCall) {
        c.response.header("Cache-Control", "no-store")
        val h = c.request.headers
        val s = active
        if (h.getAll("Host")?.singleOrNull() != "$host:${UI.port}" || h["Origin"] != null) {
            c.respond(HttpStatusCode.Forbidden); return
        }
        val auth = h.getAll("Authorization")?.singleOrNull().orEmpty()
        if (s == null || !MessageDigest.isEqual(auth.toByteArray(), "Bearer ${s.token}".toByteArray())) {
            c.response.header("WWW-Authenticate", "Bearer")
            c.respond(HttpStatusCode.Unauthorized); return
        }
        if (!h["Content-Type"].orEmpty().substringBefore(';').trim().equals("application/json", true)) {
            c.respond(HttpStatusCode.UnsupportedMediaType); return
        }
        val version = h["MCP-Protocol-Version"]
        if (version != null && version !in McpSession.versions) { c.respond(HttpStatusCode.BadRequest); return }
        if (!gate.tryLock()) { c.respond(HttpStatusCode.TooManyRequests); return }
        try {
            val bytes = ByteArray(maxBytes + 1)
            val input = c.receiveChannel()
            val size = withTimeoutOrNull(5000L) {
                var n = 0
                while (n < bytes.size) {
                    val count = input.readAvailable(bytes, n, bytes.size - n)
                    if (count < 0) break
                    n += count
                }
                n
            }
            if (size == null) { c.respond(HttpStatusCode.RequestTimeout); return }
            if (size > maxBytes) { c.respond(HttpStatusCode(413, "Content Too Large")); return }
            val text = bytes.decodeToString(0, size)
            val result = withContext(Dispatchers.Main.immediate) {
                if (!current(s)) null else s.rpc(text)
            }
            if (active !== s || !s.sameAccount()) { c.respond(HttpStatusCode.Forbidden); return }
            if (result == null) c.respond(HttpStatusCode.Accepted)
            else c.respondText(result.toString(), ContentType.Application.Json)
        } finally { gate.unlock() }
    }
}
