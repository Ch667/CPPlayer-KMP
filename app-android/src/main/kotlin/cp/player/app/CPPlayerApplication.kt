package cp.player.app

import android.app.Application
import cp.player.app.monitoring.AppMonitoring
import cp.player.app.platform.installAndroidImageCacheLimit
import cp.player.core.MusicBackend
import cp.player.app.platform.lyricpush.HiddenApiExemptions
import cp.player.app.platform.lyricpush.createAndroidLyricPusher
import cp.player.core.provider.typed.QuickJsWarmup
import cp.player.core.util.defaultSettingsStorage
import cp.player.core.util.initKmpAndroidContext
import cp.player.core.util.toPlatformContext
import cp.player.engine.RustEngine

class CPPlayerApplication : Application() {
    val backend: MusicBackend by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        initKmpAndroidContext(this)
        MusicBackend.init(
            context = toPlatformContext(),
            settings = defaultSettingsStorage(),
            applicationVersionName = BuildConfig.VERSION_NAME,
            lyricPusherFactory = { createAndroidLyricPusher(toPlatformContext()) },
        )
    }

    override fun onCreate() {
        super.onCreate()
        AppMonitoring.init(this)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous != null) {
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                try {
                    val summary = generateSequence(error) { it.cause }.take(4).joinToString("\n") { cause ->
                        val missing = if (cause is ClassNotFoundException || cause is android.os.BadParcelableException) {
                            Regex("""(?:[a-zA-Z_][a-zA-Z0-9_]*\.){2,}[A-Z][A-Za-z0-9_$]*""").find(cause.message.orEmpty())?.value?.take(160)
                        } else null
                        cause.javaClass.name + (missing?.let { ": $it" } ?: "") + "\n" + cause.stackTrace.take(5).joinToString("\n") {
                            "${it.className}.${it.methodName}:${it.lineNumber}"
                        }
                    }
                    getSharedPreferences("garmin_crash", MODE_PRIVATE).edit().putString("last", summary).commit()
                } finally {
                    previous.uncaughtException(thread, error)
                }
            }
        }
        // 隐藏 API 豁免是**进程级、非永久**的，必须在主进程入口装一次
        // （ROM 更新 / 进程重建 / Shizuku binder 重建都会让它失效；防火墙调用前还会再装一次）。
        // 未使用超级岛的用户不受影响：这里只放宽本进程的反射策略，不触发任何 IPC。
        HiddenApiExemptions.install()
        // 必须在 backend（可能触发首次图片请求）之前：Coil 单例 factory 首次
        // get() 后固化，晚了 setSafe 直接抛。见 AndroidImageCacheTuning 的说明。
        installAndroidImageCacheLimit()

        // JVM 启动后即刻派发多核并行加载：
        // 1. JNI 原生音频库提前完成 dlopen 与 context 绑定
        RustEngine.preloadAsync(this)
        // 2. JS QuickJS 原生运行库与环境预热
        QuickJsWarmup.warmupAsync()
        // 3. Provider 与后端曲库异步预热（避免主线程 Application.onCreate 阻塞，MainActivity 启动时安全衔接）
        Thread {
            backend
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                cp.player.app.remote.GarminBridge.install(this@CPPlayerApplication)
            }
        }.apply {
            isDaemon = true
            name = "Backend-Prewarm"
        }.start()
    }
}
