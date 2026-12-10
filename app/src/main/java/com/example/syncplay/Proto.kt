package com.example.syncplay

import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Everything both sides of the link agree on.
 *
 * Timeline idea: the host owns the only clock that matters (its System.nanoTime()). Audio is
 * cut into "segments" (one per play/seek). A segment says "frame 0 of this PCM stream is heard
 * at host time t0". Frame k is then heard at t0 + k / sampleRate. Every device, including the
 * host's own speaker, converts that into its own clock and its own speaker latency.
 */
object Proto {
    const val TCP_PORT = 50505        // audio + control (host listens)
    const val CLOCK_PORT = 50506      // UDP clock pings (host answers)
    const val BEACON_PORT = 50507     // UDP broadcast "I am a host"
    const val BEACON_MAGIC = "SYNCPLAY2"

    // TCP message types: [type:1][length:4 big-endian][payload]
    const val HELLO: Byte = 1     // client -> host  text "name"
    const val SEGMENT: Byte = 2   // host -> client  id, t0, sampleRate, channels, startPosMs
    const val PCM: Byte = 3       // host -> client  segId, firstFrame, s16le interleaved samples
    const val STOP: Byte = 4      // host -> client  segId: stop now and drop buffered audio
    const val INFO: Byte = 5      // host -> client  text "hostName\ttitle\tdurationMs\tplaying\tposMs"
    const val STATUS: Byte = 6    // client -> host  text, see Client.statusLine()

    /** Time between pressing play and the first sound, so every device has the audio and a running speaker. */
    const val START_DELAY_MS = 1000L
    /** The host decodes and sends this far ahead of the playing position. It is each device's safety buffer. */
    const val LEAD_MS = 2500L
    /** PCM is sent in chunks of at most this many frames. */
    const val CHUNK_FRAMES = 2048
    const val CHANNELS = 2

    private const val MAX_MSG = 1 shl 20

    class Msg(val type: Byte, val payload: ByteArray)

    fun read(inp: DataInputStream): Msg {
        val t = inp.readByte()
        val n = inp.readInt()
        if (n < 0 || n > MAX_MSG) throw IOException("bad message length $n")
        val p = ByteArray(n)
        inp.readFully(p)
        return Msg(t, p)
    }

    private fun frame(type: Byte, payload: ByteArray): ByteArray {
        val b = ByteArray(5 + payload.size)
        b[0] = type
        ByteBuffer.wrap(b, 1, 4).putInt(payload.size)
        System.arraycopy(payload, 0, b, 5, payload.size)
        return b
    }

    fun le(b: ByteArray): ByteBuffer = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)

    fun text(type: Byte, s: String) = frame(type, s.toByteArray(Charsets.UTF_8))

    fun segment(s: Segment): ByteArray {
        val p = ByteArray(28)
        le(p).putInt(s.id).putLong(s.t0).putInt(s.sampleRate).putInt(s.channels).putLong(s.startPosMs)
        return frame(SEGMENT, p)
    }

    fun parseSegment(p: ByteArray): Segment {
        val b = le(p)
        return Segment(b.int, b.long, b.int, b.int, b.long)
    }

    fun pcm(segId: Int, firstFrame: Long, samples: ShortArray): ByteArray {
        val p = ByteArray(12 + samples.size * 2)
        val b = le(p)
        b.putInt(segId).putLong(firstFrame)
        b.asShortBuffer().put(samples)
        return frame(PCM, p)
    }

    class Pcm(val segId: Int, val firstFrame: Long, val samples: ShortArray)

    fun parsePcm(p: ByteArray): Pcm {
        val b = le(p)
        val id = b.int
        val first = b.long
        val s = ShortArray((p.size - 12) / 2)
        b.asShortBuffer().get(s)
        return Pcm(id, first, s)
    }

    fun stop(segId: Int): ByteArray {
        val p = ByteArray(4)
        le(p).putInt(segId)
        return frame(STOP, p)
    }

    fun parseStop(p: ByteArray): Int = le(p).int
}

/** One continuous run of audio: frame 0 is heard at host time [t0] (ns), and it is [startPosMs] into the track. */
data class Segment(val id: Int, val t0: Long, val sampleRate: Int, val channels: Int, val startPosMs: Long)
