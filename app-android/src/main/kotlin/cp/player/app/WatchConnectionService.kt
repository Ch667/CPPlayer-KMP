package cp.player.app

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.Build
import cp.player.app.remote.GarminSettings

class WatchConnectionService : Service() {
    companion object {
        private const val CHANNEL = "garmin_control"
        fun configure(app: Context) {
            val prefs = app.getSharedPreferences("garmin", Context.MODE_PRIVATE)
            GarminSettings.background = prefs.getBoolean("background", false) && prefs.getBoolean("enabled", false)
            GarminSettings.backgroundChange = { on ->
                GarminSettings.background = on
                prefs.edit().putBoolean("background", on).apply()
                if (on) restore(app) else app.stopService(Intent(app, WatchConnectionService::class.java))
                Unit
            }
        }
        fun restore(app: Context) {
            if (!GarminSettings.background || GarminSettings.running) return
            val intent = Intent(app, WatchConnectionService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(intent) else app.startService(intent)
            }
        }
    }
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") GarminSettings.backgroundChange(false)
        if (!GarminSettings.background) { stopSelf(); return START_NOT_STICKY }
        return try {
            val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val open = PendingIntent.getActivity(this, 913, Intent(this, MainActivity::class.java), pendingFlags)
            val stop = PendingIntent.getService(this, 914, Intent(this, WatchConnectionService::class.java).setAction("stop"), pendingFlags)
            val builder = if (Build.VERSION.SDK_INT >= 26) {
                getSystemService(NotificationManager::class.java).createNotificationChannel(
                    NotificationChannel(CHANNEL, "手表遥控", NotificationManager.IMPORTANCE_LOW))
                Notification.Builder(this, CHANNEL)
            } else Notification.Builder(this)
            val notification = builder.setSmallIcon(R.drawable.ic_stat_playback).setOngoing(true)
                .setContentTitle("CPPlayer · 手表遥控").setContentText("熄屏保持连接已开启")
                .setContentIntent(open).addAction(0, "停止保持连接", stop).build()
            startForeground(67134, notification)
            GarminSettings.running = true
            START_STICKY
        } catch (_: RuntimeException) {
            stopSelf(); START_NOT_STICKY
        }
    }
    override fun onDestroy() {
        GarminSettings.running = false
        super.onDestroy()
    }
}
