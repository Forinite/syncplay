package com.example.syncplay

import android.os.Process
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToLong

/** Turns a local System.nanoTime() value into the host's System.nanoTime() at the same instant. */
interface HostClock {
    /** null while the clock is not known well enough yet. */
    fun toHost(local: Long): Long?
    /** Rough uncertainty of the mapping in ms. */
    fun errorMs(): Double
}

/** The host's own clock: identity. */
object LocalClock : HostClock {
    override fun toHost(local: Long) = local
    override fun errorMs() = 0.0
}

private const val CLOCK_MAGIC = 0x53504C32  // "SPL2"

/** Runs on the host: answers clock pings over UDP as fast as possible. */
class TimeServer {
    @Volatile private var running = false
    private var sock: DatagramSocket? = null

    fun start() {
        val s = DatagramSocket(null).apply { reuseAddress = true; bind(InetSocketAddress(Proto.CLOCK_PORT)) }
        sock = s
        running = true
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buf = ByteArray(64)
            val reply = ByteArray(32)
            while (running) {
                try {
                    val pk = DatagramPacket(buf, buf.size)
                    s.receive(pk)
                    val t1 = System.nanoTime()
                    if (pk.length != 16) continue
                    val inb = ByteBuffer.wrap(buf, 0, 16)
                    if (inb.int != CLOCK_MAGIC) continue
                    val seq = inb.int
                    val t0 = inb.long
                    val out = ByteBuffer.wrap(reply)
                    out.putInt(CLOCK_MAGIC).putInt(seq).putLong(t0).putLong(t1).putLong(System.nanoTime())
                    s.send(DatagramPacket(reply, 32, pk.socketAddress))
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }, "time-server").start()
    }

    fun stop() {
        running = false
        try { sock?.close() } catch (_: Exception) {}
    }
}

/**
 * Runs on each joined phone: pings the host 4 times a second for as long as it is connected
 * and keeps a running estimate of (host clock - my clock), including the slow drift between
 * the two crystals. Only the pings with the shortest round trip are trusted, because a short
 * round trip means the packet was not held up by Wi-Fi power saving or retries.
 */
class ClockClient(private val host: InetAddress) : HostClock {
    private val est = ClockEstimator()
    @Volatile private var running = false
    private var sock: DatagramSocket? = null

    fun start() {
        running = true
        Thread({ loop() }, "clock-client").start()
    }

    fun stop() {
        running = false
        try { sock?.close() } catch (_: Exception) {}
    }

    fun model() = est.model

    override fun toHost(local: Long): Long? {
        val m = est.model ?: return null
        if (m.n < 8) return null
        return m.map(local)
    }

    override fun errorMs(): Double = est.model?.errMs ?: 999.0

    private fun loop() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) } catch (_: Throwable) {}
        val s = try { DatagramSocket().apply { soTimeout = 400 } } catch (e: Exception) { Engine.log("clock: cannot open socket: ${e.message}"); return }
        sock = s
        val req = ByteArray(16)
        val buf = ByteArray(64)
        var seq = 0
        var count = 0
        while (running) {
            try {
                seq++
                val t0 = System.nanoTime()
                ByteBuffer.wrap(req).putInt(CLOCK_MAGIC).putInt(seq).putLong(t0)
                s.send(DatagramPacket(req, 16, host, Proto.CLOCK_PORT))
                while (true) {
                    val pk = DatagramPacket(buf, buf.size)
                    s.receive(pk)
                    val t3 = System.nanoTime()
                    if (pk.length != 32) continue
                    val b = ByteBuffer.wrap(buf, 0, 32)
                    if (b.int != CLOCK_MAGIC || b.int != seq) continue   // a late answer to an older ping
                    val e0 = b.long; val t1 = b.long; val t2 = b.long
                    if (e0 != t0) continue
                    est.add(t0, t1, t2, t3)
                    count++
                    break
                }
            } catch (_: SocketTimeoutException) {
            } catch (_: Exception) {
                if (!running) break
            }
            try { Thread.sleep(if (count < 30) 50 else 250) } catch (_: InterruptedException) { break }
        }
        s.close()
    }
}

/**
 * NTP-style estimate with drift. Keeps the last ~40 s of samples, takes the 35 % with the lowest
 * round trip, and fits offset = a + b * (t - tRef) through them (b is the drift, a few ppm).
 */
class ClockEstimator {
    class Model(val a: Double, val b: Double, val tRef: Long, val errMs: Double, val n: Int, val minRtt: Double) {
        fun offsetAt(local: Long): Double = a + b * (local - tRef).toDouble()
        fun map(local: Long): Long = local + offsetAt(local).roundToLong()
        val driftPpm get() = b * 1e6
    }

    private class S(val t: Long, val off: Double, val rtt: Double)

    private val samples = ArrayDeque<S>()
    private var jumps = 0
    @Volatile var model: Model? = null
        private set

    @Synchronized
    fun add(t0: Long, t1: Long, t2: Long, t3: Long) {
        val rtt = ((t3 - t0) - (t2 - t1)).toDouble()
        if (rtt < 0 || rtt > 500e6) return
        val off = ((t1 - t0) + (t2 - t3)) / 2.0
        val mid = t0 + (t3 - t0) / 2
        val m = model
        if (m != null && rtt < m.minRtt * 1.5 + 2e6) {
            // a clean sample far from the estimate: the host clock jumped (host restarted?). Start over after a few.
            if (abs(off - m.offsetAt(mid)) > 25e6) {
                if (++jumps >= 4) { samples.clear(); jumps = 0; Engine.log("clock: host clock changed, re-measuring") }
            } else jumps = 0
        }
        samples.addLast(S(mid, off, rtt))
        while (samples.size > 160) samples.removeFirst()
        model = fit()
    }

    private fun fit(): Model? {
        val n = samples.size
        if (n < 4) return null
        val sorted = samples.sortedBy { it.rtt }
        val best = sorted.take(max(4, (n * 0.35).toInt()))
        val minRtt = sorted[0].rtt
        val tRef = samples.last().t
        var mt = 0.0; var mo = 0.0
        for (s in best) { mt += (s.t - tRef).toDouble(); mo += s.off }
        mt /= best.size; mo /= best.size
        var b = 0.0
        val span = best.maxOf { it.t } - best.minOf { it.t }
        if (best.size >= 12 && span > 8_000_000_000L) {
            var sxx = 0.0; var sxy = 0.0
            for (s in best) {
                val dx = (s.t - tRef).toDouble() - mt
                sxx += dx * dx
                sxy += dx * (s.off - mo)
            }
            if (sxx > 0) b = (sxy / sxx).coerceIn(-300e-6, 300e-6)
        }
        val a = mo - b * mt
        var spread = 0.0
        for (s in best) spread += abs(s.off - (a + b * (s.t - tRef).toDouble()))
        spread /= best.size
        val err = (minRtt / 2 + spread) / 1e6
        return Model(a, b, tRef, err, n, minRtt)
    }
}
