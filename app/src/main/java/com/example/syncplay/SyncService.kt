package com.example.syncplay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * Keeps the session alive with the screen off: foreground service (media playback), CPU wake lock,
 * and Wi-Fi locks that stop Wi-Fi power saving (power saving adds 100+ ms of random delay to packets).
 */
class SyncService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var wifiPerf: WifiManager.WifiLock? = null
    private var wifiLow: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val text = intent?.getStringExtra("text") ?: "Running"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("session", "Playback session", NotificationManager.IMPORTANCE_LOW))
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "session")
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(1, n)

        if (wake == null) {
            wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "syncplay:session").apply { setReferenceCounted(false); acquire() }
        }
        if (wifiPerf == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiPerf = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "syncplay:perf").apply { setReferenceCounted(false); acquire() }
            if (Build.VERSION.SDK_INT >= 29) {
                wifiLow = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "syncplay:low").apply { setReferenceCounted(false); acquire() }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        try { wake?.release() } catch (_: Exception) {}
        try { wifiPerf?.release() } catch (_: Exception) {}
        try { wifiLow?.release() } catch (_: Exception) {}
        wake = null; wifiPerf = null; wifiLow = null
        super.onDestroy()
    }

    companion object {
        fun start(ctx: Context, text: String) {
            ctx.startForegroundService(Intent(ctx, SyncService::class.java).putExtra("text", text))
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, SyncService::class.java))
        }
    }
}
