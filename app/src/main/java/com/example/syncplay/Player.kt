package com.example.syncplay

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Process
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Plays a segment so that frame k comes out of THIS device's speaker at host time t0 + k/sampleRate.
 *
 * How it stays locked:
 *  - AudioTrack.getTimestamp() tells us when a given frame actually left the speaker (in System.nanoTime()).
 *    From that we know when the next frame we write will be heard, so speaker/driver latency is measured,
 *    not guessed.
 *  - That moment is converted to host time with [clock] and to a frame index of the segment ("target").
 *  - target is compared with the frame we were about to write ("cursor"):
 *      tiny error   -> nothing (dead band)
 *      small error  -> 1-4 frames per 10 ms block are dropped or added by stretching the block slightly
 *                      (at most ~0.8 % speed change for a moment, which you cannot hear)
 *      big error    -> jump straight to the right frame (after a stall, a clock correction, etc.)
 *  - Missing data never pauses the timeline: it plays silence and stays in place, so when audio arrives
 *    it is still in sync.
 */
class Player(
    private val label: String,
    private val clock: HostClock,
    private val sinkFactory: (sampleRate: Int, channels: Int) -> AudioSink = ::TrackSink
) {
    @Volatile private var running = false
    private var thread: Thread? = null
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = Object()

    // --- guarded by lock ---
    private var seg: Segment? = null
    private var segVersion = 0
    private var ring = ShortArray(0)
    private var capFrames = 1
    private var ch = 2
    private var startFrame = 0L     // oldest frame still in the ring
    private var endFrame = 0L       // one past the newest frame
    private var hasData = false

    // --- status for the screen (written by the audio thread) ---
    @Volatile var errMs = 0.0; private set
    @Volatile var bufferMs = 0.0; private set
    @Volatile var latencyMs = 0.0; private set
    @Volatile var resyncs = 0; private set
    @Volatile var state = "idle"; private set
    @Volatile var timestamps = false; private set

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "player-$label").apply { start() }
    }

    fun shutdown() {
        running = false
        synchronized(lock) { lock.notifyAll() }
        thread?.interrupt()
    }

    fun startSegment(s: Segment) = synchronized(lock) {
        seg = s
        segVersion++
        ch = s.channels
        capFrames = s.sampleRate * 12
        if (ring.size != capFrames * ch) ring = ShortArray(capFrames * ch)
        startFrame = 0; endFrame = 0; hasData = false
        lock.notifyAll()
    }

    fun stopSegment(id: Int) = synchronized(lock) {
        if (seg?.id == id) { seg = null; segVersion++; lock.notifyAll() }
    }

    fun stopAll() = synchronized(lock) {
        if (seg != null) { seg = null; segVersion++; lock.notifyAll() }
    }

    /** Store PCM (interleaved, [ch] channels) whose first frame has index [first] in segment [segId]. */
    fun write(segId: Int, first: Long, data: ShortArray) = synchronized(lock) {
        val s = seg ?: return
        if (s.id != segId) return
        var n = data.size / ch
        var f = first
        var off = 0
        if (!hasData) { startFrame = f; endFrame = f; hasData = true }
        if (f < endFrame) {                        // overlap with what we already have
            val skip = endFrame - f
            if (skip >= n) return
            f += skip; off += (skip * ch).toInt(); n -= skip.toInt()
        }
        if (f > endFrame) {                        // gap: fill with silence (or restart if huge)
            if (f - endFrame >= capFrames) { startFrame = f; endFrame = f }
            else { zeroRing(endFrame, (f - endFrame).toInt()); endFrame = f }
        }
        copyIn(f, data, off, n)
        endFrame = f + n
        if (endFrame - startFrame > capFrames) startFrame = endFrame - capFrames
    }

    private fun zeroRing(from: Long, n: Int) {
        var done = 0
        while (done < n) {
            val pos = ((from + done) % capFrames).toInt()
            val len = min(n - done, capFrames - pos)
            java.util.Arrays.fill(ring, pos * ch, (pos + len) * ch, 0)
            done += len
        }
    }

    private fun copyIn(from: Long, src: ShortArray, srcOff: Int, n: Int) {
        var done = 0
        while (done < n) {
            val pos = ((from + done) % capFrames).toInt()
            val len = min(n - done, capFrames - pos)
            System.arraycopy(src, srcOff + done * ch, ring, pos * ch, len * ch)
            done += len
        }
    }

    /** Copy frames [from, from+n) into dst; frames we do not have become silence. Returns frames that were real audio. */
    private fun fetch(from: Long, n: Int, dst: ShortArray, chn: Int): Int = synchronized(lock) {
        java.util.Arrays.fill(dst, 0, n * chn, 0)
        if (!hasData || chn != ch) return 0
        val a = max(from, startFrame)
        val b = min(from + n, endFrame)
        if (b <= a) return 0
        var f = a
        while (f < b) {
            val pos = (f % capFrames).toInt()
            val len = min(b - f, (capFrames - pos).toLong()).toInt()
            System.arraycopy(ring, pos * ch, dst, ((f - from) * ch).toInt(), len * ch)
            f += len
        }
        (b - a).toInt()
    }

    private fun resample(src: ShortArray, inFrames: Int, dst: ShortArray, outFrames: Int, chn: Int) {
        val step = (inFrames - 1).toDouble() / (outFrames - 1)
        for (i in 0 until outFrames) {
            val p = i * step
            val i0 = p.toInt()
            val fr = p - i0
            val i1 = min(i0 + 1, inFrames - 1)
            for (c in 0 until chn) {
                dst[i * chn + c] = (src[i0 * chn + c] * (1 - fr) + src[i1 * chn + c] * fr).toInt().toShort()
            }
        }
    }

    private fun loop() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) } catch (_: Throwable) {}
        var track: AudioSink? = null
        var myVersion = -1
        var framesWritten = 0L
        var created = 0L
        var cursor = 0L
        var locked = false
        var filt = 0.0
        var tmp = ShortArray(0)
        var out = ShortArray(0)
        try {
            while (running) {
                var s: Segment?
                var ver: Int
                synchronized(lock) { s = seg; ver = segVersion }
                if (ver != myVersion) {
                    // New segment or stop: throw the old track away so stale audio is cut at once.
                    myVersion = ver
                    track?.let { try { it.release() } catch (_: Exception) {} }
                    track = null
                    locked = false; filt = 0.0; framesWritten = 0; errMs = 0.0; timestamps = false
                }
                val sg = s
                if (sg == null) {
                    state = "idle"; bufferMs = 0.0
                    synchronized(lock) { if (seg == null && running) lock.wait(100) }
                    continue
                }
                val sr = sg.sampleRate
                val chn = sg.channels
                if (track == null) {
                    track = try { sinkFactory(sr, chn) } catch (e: Exception) {
                        Engine.log("$label: cannot open the speaker (${e.message}); retrying")
                        Thread.sleep(500)
                        continue
                    }
                    framesWritten = 0
                    created = System.nanoTime()
                }
                val t: AudioSink = track ?: continue
                val block = sr / 100
                if (out.size < block * chn) out = ShortArray(block * chn)
                if (tmp.size < (block + 8) * chn) tmp = ShortArray((block + 8) * chn)

                // When will the next frame I write actually be heard (local nanoTime)?
                var playLocal: Long? = null
                val ts = t.timestamp()
                if (ts != null && ts.frame > 0) {
                    timestamps = true
                    playLocal = ts.nanoTime + (framesWritten - ts.frame) * 1_000_000_000L / sr
                } else if (System.nanoTime() - created > 1_500_000_000L) {
                    // This device gives no timestamps: estimate from the play head (less exact).
                    playLocal = System.nanoTime() + (framesWritten - t.headPosition()) * 1_000_000_000L / sr
                }
                val hostT = playLocal?.let { clock.toHost(it) }
                if (playLocal == null || hostT == null) {
                    state = if (playLocal == null) "starting speaker" else "waiting for clock sync"
                    java.util.Arrays.fill(out, 0, block * chn, 0)
                    t.writeFully(out, block * chn) { running }
                    framesWritten += block
                    continue
                }
                latencyMs = (playLocal - System.nanoTime()) / 1e6
                val trimNs = Engine.trimMs * 1_000_000L
                val target = Math.floorDiv((hostT + trimNs - sg.t0) * sr, 1_000_000_000L)

                if (!locked) {
                    if (target < 0) {
                        // Before the start moment: silence that ends exactly on frame 0.
                        val n = min(block.toLong(), -target).toInt()
                        java.util.Arrays.fill(out, 0, n * chn, 0)
                        t.writeFully(out, n * chn) { running }
                        framesWritten += n
                        state = "starting in %.1f s".format(-target.toDouble() / sr)
                        continue
                    }
                    cursor = target
                    locked = true
                    filt = 0.0
                    if (target > sr / 10) Engine.log("$label: joined %.2f s into the segment".format(target.toDouble() / sr))
                }

                var consume = block
                val err = (target - cursor).toDouble()          // > 0: I am behind, skip ahead
                if (abs(err) > sr * 0.030) {
                    Engine.log("$label: re-aligned by %+.1f ms".format(err * 1000 / sr))
                    cursor = target
                    filt = 0.0
                    resyncs++
                } else {
                    filt += (err - filt) * 0.08
                    val dead = sr * 0.0004
                    val big = sr * 0.003
                    if (filt > dead) consume = block + (if (filt > big) 4 else 1)
                    else if (filt < -dead) consume = block - (if (filt < -big) 4 else 1)
                    filt -= (consume - block)
                }
                errMs = filt * 1000.0 / sr

                val real = fetch(cursor, consume, tmp, chn)
                if (consume == block) System.arraycopy(tmp, 0, out, 0, block * chn)
                else resample(tmp, consume, out, block, chn)
                t.writeFully(out, block * chn) { running }
                framesWritten += block
                cursor += consume

                synchronized(lock) {
                    bufferMs = max(0L, endFrame - cursor) * 1000.0 / sr
                    val keep = min(cursor - sr, endFrame)
                    if (keep > startFrame) startFrame = keep
                }
                state = if (real == 0) "playing (waiting for audio data)" else "playing"
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            Engine.log("$label: audio error ${e.message}")
        } finally {
            track?.let { try { it.release() } catch (_: Exception) {} }
            state = "stopped"
        }
    }
}

/** Where the player's samples go. A real AudioTrack on the phone; a simulated speaker in tests. */
interface AudioSink {
    class Stamp(val frame: Long, val nanoTime: Long)
    /** Blocking write of n shorts; returns how many were taken. */
    fun write(a: ShortArray, off: Int, n: Int): Int
    /** "frame N of everything written was heard at nanoTime T" (System.nanoTime base), or null if unknown yet. */
    fun timestamp(): Stamp?
    /** Frames played so far (rough fallback when there are no timestamps). */
    fun headPosition(): Long
    fun release()

    fun writeFully(a: ShortArray, n: Int, alive: () -> Boolean) {
        var off = 0
        while (off < n && alive()) {
            val r = write(a, off, n - off)
            if (r < 0) throw IllegalStateException("audio write error $r")
            if (r == 0) Thread.sleep(2)
            off += r
        }
    }
}

/** The phone's speaker. AudioTrack.getTimestamp() measures the real output latency of this device. */
class TrackSink(sr: Int, chn: Int) : AudioSink {
    private val ts = AudioTimestamp()
    private val track: AudioTrack

    init {
        val mask = if (chn == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val min = AudioTrack.getMinBufferSize(sr, mask, AudioFormat.ENCODING_PCM_16BIT)
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sr)
                    .setChannelMask(mask)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(max(min * 2, sr * chn * 2 / 20))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track.play()
    }

    override fun write(a: ShortArray, off: Int, n: Int) = track.write(a, off, n)

    override fun timestamp(): AudioSink.Stamp? =
        if (track.getTimestamp(ts)) AudioSink.Stamp(ts.framePosition, ts.nanoTime) else null

    override fun headPosition(): Long = track.playbackHeadPosition.toLong() and 0xffffffffL

    override fun release() {
        try { track.pause(); track.flush() } catch (_: Exception) {}
        track.release()
    }
}
