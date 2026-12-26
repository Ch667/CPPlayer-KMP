package cp.player.app

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import cp.player.app.remote.GarminSettings

// Local test-build diagnostics: no URLs, media identifiers, exception messages or uploads.
internal fun Application.installSeekDiagnostic() {
    val prefs = getSharedPreferences("seek_test", Context.MODE_PRIVATE)
    val started = System.currentTimeMillis()
    val last = prefs.getLong("started", 0L)
    val summary = prefs.getString("summary", null).orEmpty()
    prefs.edit().putLong("started", started).remove("summary").apply()
    GarminSettings.seekIssue = summary
    GarminSettings.clearIssue = { GarminSettings.seekIssue = "" }
    if (last > 0L && Build.VERSION.SDK_INT >= 30 && summary.isEmpty()) {
        Thread {
            runCatching {
                val exit = getSystemService(ActivityManager::class.java)
                    .getHistoricalProcessExitReasons(packageName, 0, 5)
                    .firstOrNull { it.processName == packageName && it.timestamp in last until started }
                val reason = when (exit?.reason) {
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生层崩溃"
                    ApplicationExitInfo.REASON_CRASH -> "应用崩溃"
                    ApplicationExitInfo.REASON_ANR -> "应用无响应"
                    ApplicationExitInfo.REASON_LOW_MEMORY -> "系统内存不足"
                    else -> null
                }
                if (reason != null) android.os.Handler(mainLooper).post { GarminSettings.seekIssue = reason }
            }
        }.start()
    }
    val previous = Thread.getDefaultUncaughtExceptionHandler() ?: return
    Thread.setDefaultUncaughtExceptionHandler { thread, error ->
        try {
            val frames = generateSequence(error) { it.cause }.take(3).joinToString("\n") { cause ->
                cause.javaClass.name + "\n" + cause.stackTrace.take(7).joinToString("\n") { frame ->
                    "${frame.className}.${frame.methodName}:${frame.lineNumber}"
                }
            }
            prefs.edit().putString("summary", frames.take(2600)).commit()
        } finally { previous.uncaughtException(thread, error) }
    }
}
