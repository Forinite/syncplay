package com.example.syncplay

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin

/** Something the host can turn into stereo 16-bit PCM. */
interface PcmSource {
    val title: String
    val sampleRate: Int
    /** -1 = endless */
    val durationMs: Long
    fun seekTo(ms: Long)
    /** Next block of interleaved stereo samples, or null at the end. */
    fun read(): ShortArray?
    fun release()
}

/**
 * Decodes any file Android can decode (MP3, AAC/M4A, FLAC, OGG, Opus, WAV, and the sound track of
 * most videos) on the host only. Every device then gets the identical PCM, so decoder differences
 * between phone models can no longer shift the timing.
 */
class FileSource(ctx: Context, uri: Uri, override val title: String) : PcmSource {
    private val ex = MediaExtractor()
    private val codec: MediaCodec
    private val info = MediaCodec.BufferInfo()
    override var sampleRate = 44100; private set
    override val durationMs: Long
    private var srcCh = 2
    private var pcmFloat = false
    private var inputDone = false
    private var outputDone = false
    private var pending: ShortArray? = null
    private var skipUntilUs = -1L

    init {
        ex.setDataSource(ctx, uri, null)
        var track = -1
        var fmt: MediaFormat? = null
        for (i in 0 until ex.trackCount) {
            val f = ex.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { track = i; fmt = f; break }
        }
        if (track < 0 || fmt == null) { ex.release(); throw IllegalArgumentException("this file has no sound track") }
        ex.selectTrack(track)
        sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        srcCh = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        durationMs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) / 1000 else -1
        val mime = fmt.getString(MediaFormat.KEY_MIME)!!
        codec = try { MediaCodec.createDecoderByType(mime) } catch (e: Exception) { ex.release(); throw IllegalArgumentException("this phone cannot decode $mime") }
        codec.configure(fmt, null, null, 0)
        codec.start()
        // Decode the first block now: some formats (HE-AAC) only reveal their real rate here.
        pending = decodeNext() ?: run { release(); throw IllegalArgumentException("no audio could be decoded") }
    }

    private fun readFormat(f: MediaFormat) {
        if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) srcCh = max(1, f.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
        pcmFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) && f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
    }

    private fun toStereo(buf: ByteBuffer): ShortArray {
        buf.order(ByteOrder.LITTLE_ENDIAN)
        if (pcmFloat) {
            val fb = buf.asFloatBuffer()
            val frames = fb.remaining() / srcCh
            val out = ShortArray(frames * 2)
            for (f in 0 until frames) {
                val l = fb.get(f * srcCh)
                val r = if (srcCh > 1) fb.get(f * srcCh + 1) else l
                out[2 * f] = (l.coerceIn(-1f, 1f) * 32767).toInt().toShort()
                out[2 * f + 1] = (r.coerceIn(-1f, 1f) * 32767).toInt().toShort()
            }
            return out
        }
        val sb = buf.asShortBuffer()
        val frames = sb.remaining() / srcCh
        if (srcCh == 2) { val out = ShortArray(frames * 2); sb.get(out); return out }
        val out = ShortArray(frames * 2)
        for (f in 0 until frames) {
            val l = sb.get(f * srcCh)
            out[2 * f] = l
            out[2 * f + 1] = if (srcCh > 1) sb.get(f * srcCh + 1) else l
        }
        return out
    }

    private fun decodeNext(): ShortArray? {
        while (!outputDone) {
            if (!inputDone) {
                val ii = codec.dequeueInputBuffer(5000)
                if (ii >= 0) {
                    val buf = codec.getInputBuffer(ii)!!
                    val n = ex.readSampleData(buf, 0)
                    if (n < 0) {
                        codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(ii, 0, n, ex.sampleTime, 0)
                        ex.advance()
                    }
                }
            }
            val oi = codec.dequeueOutputBuffer(info, 5000)
            if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { readFormat(codec.outputFormat); continue }
            if (oi < 0) continue
            val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
            var out: ShortArray? = null
            if (info.size > 0) {
                val buf = codec.getOutputBuffer(oi)!!
                buf.position(info.offset); buf.limit(info.offset + info.size)
                out = toStereo(buf.slice())
                if (skipUntilUs >= 0) {
                    val frames = out.size / 2
                    val endUs = info.presentationTimeUs + frames * 1_000_000L / sampleRate
                    if (endUs <= skipUntilUs) out = null
                    else {
                        val drop = ((skipUntilUs - info.presentationTimeUs) * sampleRate / 1_000_000L).toInt().coerceIn(0, frames)
                        if (drop > 0) out = out.copyOfRange(drop * 2, out.size)
                        skipUntilUs = -1
                    }
                }
            }
            codec.releaseOutputBuffer(oi, false)
            if (eos) outputDone = true
            if (out != null && out.isNotEmpty()) return out
        }
        return null
    }

    override fun seekTo(ms: Long) {
        ex.seekTo(ms * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        codec.flush()
        inputDone = false; outputDone = false; pending = null
        skipUntilUs = ms * 1000
    }

    override fun read(): ShortArray? {
        pending?.let { pending = null; return it }
        return decodeNext()
    }

    override fun release() {
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
        try { ex.release() } catch (_: Exception) {}
    }
}

/**
 * Test signal for checking and tuning sync by ear: a short sharp beep every second, a higher one
 * every 4 s. If two phones are out of step you hear a double click ("flam") instead of one.
 */
class BeepSource : PcmSource {
    override val title = "Test beeps (1 per second, high beep every 4 s)"
    override val sampleRate = 48000
    override val durationMs = -1L
    private var frame = 0L

    override fun seekTo(ms: Long) { frame = ms * sampleRate / 1000 }

    override fun read(): ShortArray {
        val n = 960
        val out = ShortArray(n * 2)
        val beepLen = sampleRate * 0.04
        for (i in 0 until n) {
            val f = frame + i
            val inSec = f % sampleRate
            var v = 0.0
            if (inSec < beepLen) {
                val freq = if ((f / sampleRate) % 4 == 0L) 1760.0 else 880.0
                val env = 1.0 - inSec / beepLen
                v = sin(2 * PI * freq * inSec / sampleRate) * env * 0.7
            }
            val s = (v * 32767).toInt().toShort()
            out[2 * i] = s; out[2 * i + 1] = s
        }
        frame += n
        return out
    }

    override fun release() {}
}
