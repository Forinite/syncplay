package com.example.syncplay

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.max

/**
 * A phone that joined a host. It keeps its clock locked to the host (UDP pings), receives the
 * time-stamped PCM over TCP and hands it to its [Player]. If the link drops it keeps retrying.
 */
class Client(val myName: String, val hostIp: String) {
    private val clock = ClockClient(InetAddress.getByName(hostIp))
    val player = Player("this phone", clock)

    @Volatile private var running = false
    @Volatile var connected = false; private set
    @Volatile var hostName = hostIp; private set
    @Volatile var title = ""; private set
    @Volatile var durationMs = 0L; private set
    @Volatile var hostPlaying = false; private set
    @Volatile private var pausedPosMs = 0L
    @Volatile private var segment: Segment? = null
    @Volatile private var sock: Socket? = null
    private val writeLock = Any()

    fun start() {
        running = true
        clock.start()
        player.start()
        Thread({ connectLoop() }, "client-net").start()
        Thread({ statusLoop() }, "client-status").start()
    }

    fun shutdown() {
        running = false
        try { sock?.close() } catch (_: Exception) {}
        clock.stop()
        player.shutdown()
    }

    fun clockModel() = clock.model()

    /** Track position right now, as the host sees it. */
    fun positionMs(): Long {
        val s = segment ?: return pausedPosMs
        val h = clock.toHost(System.nanoTime()) ?: return s.startPosMs
        val p = s.startPosMs + max(0L, (h - s.t0) / 1_000_000L)
        return if (durationMs > 0) minOf(p, durationMs) else p
    }

    private fun connectLoop() {
        var announced = false
        while (running) {
            val s = Socket()
            try {
                if (!announced) Engine.log("connecting to $hostIp...")
                s.connect(InetSocketAddress(hostIp, Proto.TCP_PORT), 4000)
                s.tcpNoDelay = true
                s.receiveBufferSize = 512 * 1024
                sock = s
                connected = true
                announced = false
                Engine.log("CONNECTED to $hostIp")
                send(Proto.text(Proto.HELLO, myName))
                val inp = DataInputStream(BufferedInputStream(s.getInputStream(), 64 * 1024))
                while (running) handle(Proto.read(inp))
            } catch (e: Exception) {
                if (running && (connected || !announced)) Engine.log("link to host: ${e.message ?: "closed"}; retrying")
                announced = true
            } finally {
                if (connected) Engine.log("DISCONNECTED from host")
                connected = false
                segment = null
                player.stopAll()
                try { s.close() } catch (_: Exception) {}
            }
            if (running) try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
        }
    }

    private fun handle(m: Proto.Msg) {
        when (m.type) {
            Proto.SEGMENT -> {
                val s = Proto.parseSegment(m.payload)
                segment = s
                player.startSegment(s)
            }
            Proto.PCM -> {
                val p = Proto.parsePcm(m.payload)
                player.write(p.segId, p.firstFrame, p.samples)
            }
            Proto.STOP -> {
                val id = Proto.parseStop(m.payload)
                player.stopSegment(id)
                if (segment?.id == id) segment = null
            }
            Proto.INFO -> {
                val f = String(m.payload, Charsets.UTF_8).split("\t")
                if (f.size >= 5) {
                    hostName = f[0]; title = f[1]
                    durationMs = f[2].toLongOrNull() ?: 0
                    hostPlaying = f[3] == "1"
                    pausedPosMs = f[4].toLongOrNull() ?: 0
                }
            }
        }
    }

    private fun send(b: ByteArray) {
        val s = sock ?: return
        synchronized(writeLock) {
            val o = s.getOutputStream()
            o.write(b)
            o.flush()
        }
    }

    /** "syncErrMs \t clockErrMs \t bufferMs \t trimMs \t latencyMs \t realigns \t state" */
    private fun statusLine(): String {
        val p = player
        return "%.1f\t%.1f\t%.0f\t%d\t%.0f\t%d\t%s".format(
            java.util.Locale.US, p.errMs, clock.errorMs(), p.bufferMs, Engine.trimMs, p.latencyMs, p.resyncs, p.state
        )
    }

    private fun statusLoop() {
        while (running) {
            try {
                Thread.sleep(1000)
                if (connected) send(Proto.text(Proto.STATUS, statusLine()))
            } catch (_: InterruptedException) { break } catch (_: Exception) {}
        }
    }
}
