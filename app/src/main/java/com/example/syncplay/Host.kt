package com.example.syncplay

import android.content.Context
import android.net.Uri
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import kotlin.math.max
import kotlin.math.min

/**
 * The phone that plays the music. It decodes the file, stamps every block of PCM with the host time
 * it must be heard, and sends it to every joined phone over one TCP link each (star network, no relays).
 * It also answers clock pings and plays the same stream on its own speaker through a [Player].
 */
class Host(private val ctx: Context, val name: String) {
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = Object()

    private class Chunk(val first: Long, val pcm: ShortArray, val bytes: ByteArray, val endNs: Long)

    // --- guarded by lock ---
    private var source: PcmSource? = null
    private var seg: Segment? = null
    private var segCounter = 0
    private var produced = 0L          // frames produced in the current segment
    private var endAt = -1L            // host ns when the last frame of the track is heard (after the end of the file)
    private val history = ArrayDeque<Chunk>()   // recent chunks, so late joiners can start straight away
    private var pausedPosMs = 0L

    @Volatile var playing = false; private set
    @Volatile var playLocal = true; private set
    @Volatile var title = ""; private set
    @Volatile var durationMs = 0L; private set
    @Volatile private var running = false

    val clients = CopyOnWriteArrayList<Conn>()
    val local = Player("this phone", LocalClock)
    private var server: ServerSocket? = null
    private val timeServer = TimeServer()
    private val beacon = BeaconSender(name) { playing }

    inner class Conn(private val sock: Socket) {
        val ip: String = sock.inetAddress.hostAddress ?: "?"
        @Volatile var name = ip
        @Volatile var status = ""
        @Volatile var statusAt = 0L
        @Volatile var alive = true
        private val q = LinkedBlockingQueue<ByteArray>()

        fun send(b: ByteArray) {
            if (!alive) return
            if (q.size > 1500) { Engine.log("$name cannot keep up, disconnecting it (it will reconnect)"); close(); return }
            q.offer(b)
        }

        fun start() {
            Thread({ reader() }, "host-rx-$ip").start()
            Thread({ writer() }, "host-tx-$ip").start()
        }

        private fun reader() {
            try {
                val inp = DataInputStream(BufferedInputStream(sock.getInputStream()))
                while (alive) {
                    val m = Proto.read(inp)
                    when (m.type) {
                        Proto.HELLO -> { name = String(m.payload, Charsets.UTF_8).ifBlank { ip }; Engine.log("JOINED: $name ($ip)") }
                        Proto.STATUS -> { status = String(m.payload, Charsets.UTF_8); statusAt = System.nanoTime() }
                    }
                }
            } catch (_: Exception) {}
            close()
        }

        private fun writer() {
            try {
                val out = BufferedOutputStream(sock.getOutputStream(), 64 * 1024)
                while (alive) {
                    val b = q.take()
                    if (b.isEmpty()) break
                    out.write(b)
                    if (q.isEmpty()) out.flush()
                }
            } catch (_: Exception) {}
            close()
        }

        fun close() {
            if (!alive) return
            alive = false
            try { sock.close() } catch (_: Exception) {}
            q.offer(ByteArray(0))
            if (clients.remove(this)) Engine.log("LEFT: $name")
        }
    }

    // =========================================================================================
    // Life cycle
    // =========================================================================================

    fun start() {
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(Proto.TCP_PORT))
        server = s
        running = true
        timeServer.start()
        beacon.start()
        local.start()
        Thread({
            while (running) {
                try {
                    val sock = s.accept()
                    sock.tcpNoDelay = true
                    sock.sendBufferSize = 512 * 1024
                    addClient(Conn(sock))
                } catch (_: Exception) { if (!running) break }
            }
        }, "host-accept").start()
        Thread({ produceLoop() }, "host-producer").start()
        Engine.log("HOST started as \"$name\" on ${Net.localIps().joinToString(", ")}")
    }

    fun shutdown() {
        running = false
        synchronized(lock) { stopInternal(); source?.release(); source = null }
        try { server?.close() } catch (_: Exception) {}
        for (c in clients) c.close()
        timeServer.stop()
        beacon.stop()
        local.shutdown()
        Engine.log("HOST stopped")
    }

    private fun addClient(c: Conn) {
        synchronized(lock) {
            c.send(infoMsg())
            seg?.let { s ->
                c.send(Proto.segment(s))
                for (h in history) c.send(h.bytes)
            }
            clients.add(c)
        }
        c.start()
    }

    // =========================================================================================
    // Producing audio
    // =========================================================================================

    private fun produceLoop() {
        while (running) {
            var worked = false
            synchronized(lock) {
                val s = seg
                val src = source
                val now = System.nanoTime()
                if (playing && s != null && src != null && endAt < 0) {
                    val leadFrames = (now + Proto.LEAD_MS * 1_000_000L - s.t0) * s.sampleRate / 1_000_000_000L
                    if (produced < leadFrames) {
                        val pcm = try { src.read() } catch (e: Exception) { Engine.log("decode error: ${e.message}"); null }
                        if (pcm == null) {
                            endAt = s.t0 + produced * 1_000_000_000L / s.sampleRate
                            Engine.log("end of file reached")
                        } else {
                            push(s, pcm)
                            worked = true
                        }
                    }
                }
                while (history.isNotEmpty() && history.first().endNs < now - 500_000_000L) history.removeFirst()
                if (playing && endAt > 0 && now > endAt + 300_000_000L) {
                    stopInternal(); pausedPosMs = 0
                    broadcast(infoMsg())
                    Engine.log("track finished")
                }
            }
            if (!worked) try { Thread.sleep(10) } catch (_: InterruptedException) { break }
        }
    }

    private fun push(s: Segment, pcm: ShortArray) {
        val total = pcm.size / Proto.CHANNELS
        var off = 0
        while (off < total) {
            val n = min(Proto.CHUNK_FRAMES, total - off)
            val part = if (off == 0 && n == total) pcm else pcm.copyOfRange(off * Proto.CHANNELS, (off + n) * Proto.CHANNELS)
            val first = produced
            val bytes = Proto.pcm(s.id, first, part)
            val endNs = s.t0 + (first + n) * 1_000_000_000L / s.sampleRate
            history.addLast(Chunk(first, part, bytes, endNs))
            for (c in clients) c.send(bytes)
            if (playLocal) local.write(s.id, first, part)
            produced += n
            off += n
        }
    }

    private fun broadcast(b: ByteArray) { for (c in clients) c.send(b) }

    private fun infoMsg(): ByteArray =
        Proto.text(Proto.INFO, "$name\t$title\t$durationMs\t${if (playing) 1 else 0}\t$pausedPosMs")

    // =========================================================================================
    // Controls (any thread)
    // =========================================================================================

    /** Opens and starts a file. Slow (decoder start), so call it off the main thread. Throws if unplayable. */
    fun load(uri: Uri, displayName: String) = setSource(FileSource(ctx, uri, displayName))

    fun loadBeeps() = setSource(BeepSource())

    private fun setSource(src: PcmSource) {
        synchronized(lock) {
            stopInternal()
            source?.release()
            source = src
            title = src.title
            durationMs = src.durationMs
            pausedPosMs = 0
            Engine.log("LOADED ${src.title} (${src.sampleRate} Hz, ${if (src.durationMs > 0) "${src.durationMs / 1000} s" else "endless"})")
            startSegmentAt(0)
        }
    }

    fun play() { synchronized(lock) {
        if (source == null || playing) return
        startSegmentAt(pausedPosMs)
    } }

    fun pause() { synchronized(lock) {
        if (!playing) return
        pausedPosMs = positionLocked()
        stopInternal()
        broadcast(infoMsg())
    } }

    fun seek(ms: Long) { synchronized(lock) {
        if (source == null || durationMs <= 0) return
        val was = playing
        stopInternal()
        pausedPosMs = ms.coerceIn(0, max(0, durationMs - 500))
        if (was) startSegmentAt(pausedPosMs) else broadcast(infoMsg())
    } }

    fun stop() { synchronized(lock) {
        stopInternal()
        pausedPosMs = 0
        broadcast(infoMsg())
    } }

    fun setPlayLocal(on: Boolean) { synchronized(lock) {
        if (on == playLocal) return
        playLocal = on
        if (!on) local.stopAll()
        else seg?.let { s ->
            local.startSegment(s)
            for (h in history) local.write(s.id, h.first, h.pcm)
        }
    } }

    fun positionMs(): Long = synchronized(lock) { positionLocked() }

    private fun positionLocked(): Long {
        val s = seg
        val p = if (playing && s != null) s.startPosMs + max(0L, (System.nanoTime() - s.t0) / 1_000_000L) else pausedPosMs
        return if (durationMs > 0) min(p, durationMs) else p
    }

    private fun startSegmentAt(posMs: Long) {
        val src = source ?: return
        try { src.seekTo(posMs) } catch (e: Exception) { Engine.log("seek failed: ${e.message}") }
        val s = Segment(++segCounter, System.nanoTime() + Proto.START_DELAY_MS * 1_000_000L, src.sampleRate, Proto.CHANNELS, posMs)
        seg = s
        produced = 0
        endAt = -1
        history.clear()
        playing = true
        val f = Proto.segment(s)
        broadcast(f)
        if (playLocal) local.startSegment(s)
        broadcast(infoMsg())
        Engine.log("PLAY from ${posMs / 1000} s, starts in ${Proto.START_DELAY_MS} ms on ${clients.size + (if (playLocal) 1 else 0)} device(s)")
    }

    private fun stopInternal() {
        val s = seg
        if (s != null) {
            broadcast(Proto.stop(s.id))
            local.stopSegment(s.id)
        }
        seg = null
        playing = false
        history.clear()
    }
}
