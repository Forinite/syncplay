package com.example.syncplay

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Process-wide state, so a session survives the screen being rotated or the activity being closed. */
object Engine {
    @Volatile var host: Host? = null; private set
    @Volatile var client: Client? = null; private set

    /** "Start this phone earlier by" in ms. Positive = this phone was heard late. */
    @Volatile var trimMs = 0

    private val lines = ArrayDeque<String>()

    fun log(msg: String) {
        val line = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date()) + "  " + msg
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > 400) lines.removeFirst()
        }
        try { android.util.Log.i("SyncPlay", msg) } catch (_: Throwable) {}
    }

    fun logText(last: Int = 400): String = synchronized(lines) { lines.toList().takeLast(last).joinToString("\n") }

    fun startHost(ctx: Context, name: String) {
        stop(ctx)
        val h = Host(ctx.applicationContext, name)
        h.start()                     // throws if the port is taken
        host = h
        SyncService.start(ctx, "Hosting as $name")
    }

    fun startClient(ctx: Context, name: String, ip: String) {
        stop(ctx)
        val c = Client(name, ip)
        c.start()
        client = c
        SyncService.start(ctx, "Joined $ip")
    }

    fun stop(ctx: Context) {
        host?.shutdown(); host = null
        client?.shutdown(); client = null
        SyncService.stop(ctx)
    }
}
