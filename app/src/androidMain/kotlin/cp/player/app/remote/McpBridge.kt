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

private typealias McpEngine = EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>

/** One opt-in session per process. Never advertise on LAN or share the player's API token. */
object McpBridge {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var server: McpEngine? = null
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var generation = 0L
    private var watchdog: Job? = null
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

    // Keep this factory OUTSIDE any CoroutineScope receiver. The scoped overload of
    // embeddedServer would attach CIO's entire lifetime to the startup coroutine.
    private fun newServer(ticket: Long): McpEngine = embeddedServer(CIO, host = host, port = UI.port) {
        routing {
            post("/mcp") { serve(call, ticket) }
            get("/mcp") { call.respond(HttpStatusCode.MethodNotAllowed) }
            delete("/mcp") { call.respond(HttpStatusCode.MethodNotAllowed) }
        }
    }

    // A real request must reach the auth gate before we claim readiness. No token is sent.
    private fun checkListener() {
        java.net.Socket().use { socket ->
            socket.connect(InetSocketAddress(host, UI.port), 1500)
            socket.soTimeout = 1800
            val req = "POST /mcp HTTP/1.1\r\nHost: $host:${UI.port}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
            val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
            check(reader.readLine()?.split(' ', limit = 3)?.getOrNull(1) == "401")
        }
    }

    private fun closeLater(engine: McpEngine?) {
        if (engine != null) worker.launch { runCatching { engine.stop(0, 1200) } }
    }

    // Main-thread state machine. A late worker cannot re-enable a timed-out listener.
    private fun complete(ticket: Long, error: String?) {
        if (ticket != generation || !UI.busy) return
        watchdog?.cancel()
        watchdog = null
        if (error != null) {
            generation++
            val old = server
            server = null
            closeLater(old)
            UI.running = false
            resetSession(false)
            UI.status = error
        }
        UI.busy = false
    }

    private fun change(start: Boolean) {
        val ticket = ++generation
        UI.busy = true
        UI.running = false
        resetSession(false)
        val previous = server
        server = null
        UI.status = if (start) "正在检查本机端口 ${UI.port}" else "正在停止监听，旧令牌已失效"
        watchdog = scope.launch {
            delay(if (start) 8000L else 3500L)
            complete(ticket, "${UI.status} · 超时，请重试")
        }
        if (!start) {
            worker.launch {
                val stopped = runCatching { previous?.stop(0, 1200) }.isSuccess
                withContext(Dispatchers.Main.immediate) {
                    if (ticket == generation) {
                        UI.status = "连接已关闭 · 旧令牌已失效"
                        complete(ticket, if (stopped) null else "授权已撤销，监听停止异常，请重启播放器")
                    }
                }
            }
            return
        }
        worker.launch {
            var candidate: McpEngine? = null
            var registered = false
            try {
                ServerSocket().use { it.bind(InetSocketAddress(host, UI.port)) }
                if (ticket != generation) return@launch
                val engine = newServer(ticket)
                candidate = engine
                registered = withContext(Dispatchers.Main.immediate) {
                    if (ticket != generation) false else {
                        server = engine
                        UI.status = "正在启动本机 MCP 服务"
                        true
                    }
                }
                if (!registered) { closeLater(engine); return@launch }
                engine.start(wait = false)
                if (ticket != generation) { closeLater(engine); return@launch }
                val bound = withTimeout(3500L) { engine.engine.resolvedConnectors().first().port }
                check(bound == UI.port)
                withContext(Dispatchers.Main.immediate) {
                    if (ticket == generation) UI.status = "正在验证本机接口响应"
                }
                checkListener()
                withContext(Dispatchers.Main.immediate) {
                    if (ticket == generation) {
                        resetSession(true)
                        UI.running = true
                        UI.status = "本机自检通过 · ${UI.endpoint}"
                        complete(ticket, null)
                    }
                }
            } catch (e: Exception) {
                if (!registered) closeLater(candidate)
                withContext(Dispatchers.Main.immediate) {
                    val message = when (e) {
                        is java.net.BindException -> "端口 ${UI.port} 已被占用，请关闭其他占用程序再试"
                        is java.net.SocketTimeoutException, is TimeoutCancellationException -> "${UI.status} · 超时，请重试"
                        else -> "${UI.status} · 失败（${e.javaClass.simpleName}），请重试"
                    }
                    complete(ticket, message)
                }
            }
        }
    }

    private suspend fun serve(c: ApplicationCall, ticket: Long) {
        c.response.header("Cache-Control", "no-store")
        val h = c.request.headers
        val s = active
        if (ticket != generation) { c.respond(HttpStatusCode.ServiceUnavailable); return }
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
