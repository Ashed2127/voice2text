package dev.tinyasr.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlin.math.max

/**
 * Captures mono PCM16 audio. Prefers the device-native input rate and converts to
 * 16 kHz with [Resampler] when needed. Chunks delivered to [onChunk] are ~128 ms.
 * All callbacks arrive on the recorder thread.
 */
class AudioRecorder(
    private val context: Context,
    private val onChunk: (ShortArray, Int) -> Unit,
    private val onError: (String) -> Unit,
) {
    private var record: AudioRecord? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    private var resampler: Resampler? = null

    val isRunning: Boolean get() = running

    @SuppressLint("MissingPermission") // caller guarantees RECORD_AUDIO granted
    fun start() {
        stop()
        val nativeRate = PREFERRED_RATES.firstOrNull { rateSupported(it) } ?: SAMPLE_RATE
        resampler = if (nativeRate == SAMPLE_RATE) null else Resampler(nativeRate, SAMPLE_RATE)

        val minBuf = AudioRecord.getMinBufferSize(
            nativeRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(1)
        val bufSize = max(minBuf * 2, CHUNK * 4)

        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                nativeRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize,
            )
        } catch (e: Exception) {
            onError("AudioRecord init failed: ${e.message}")
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            onError("AudioRecord failed to initialize (state=${rec.state})")
            return
        }
        try {
            rec.startRecording()
        } catch (e: Exception) {
            rec.release()
            onError("AudioRecord startRecording failed: ${e.message}")
            return
        }
        record = rec
        running = true
        thread = Thread({ readLoop(rec) }, "audio-capture").also { it.start() }
    }

    private fun readLoop(rec: AudioRecord) {
        val raw = ShortArray(CHUNK)
        val out = ShortArray(CHUNK * 2)
        while (running) {
            val n = try {
                rec.read(raw, 0, CHUNK)
            } catch (_: Exception) {
                -1
            }
            if (n <= 0) {
                if (n < 0) {
                    // Any read error is fatal; don't report shutdown races as errors.
                    if (running) postError("AudioRecord read error $n")
                    break
                }
                continue
            }
            val r = resampler
            if (r == null) {
                onChunk(raw, n)
            } else {
                val m = r.process(raw, n, out)
                if (m > 0) onChunk(out, m)
            }
        }
        resampler?.flush(out)?.let { if (it > 0) onChunk(out, it) }
    }

    private fun postError(msg: String) {
        android.os.Handler(android.os.Looper.getMainLooper()).post { onError(msg) }
    }

    fun stop() {
        running = false
        // Stop the recorder first so a blocked read() returns and the thread can exit.
        try {
            record?.stop()
        } catch (_: Exception) {
        }
        thread?.join(1000)
        thread = null
        record?.release()
        record = null
        resampler = null
    }

    private fun rateSupported(rate: Int): Boolean =
        AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) > 0

    companion object {
        const val SAMPLE_RATE = 16000
        private const val CHUNK = 2048 // ~128 ms at 16 kHz
        private val PREFERRED_RATES = intArrayOf(SAMPLE_RATE, 48000, 44100, 32000, 24000, 22050, 8000)
    }
}

/**
 * Linear resampler from [inRate] to [outRate] Hz. Input samples are appended to a
 * small buffer; output positions advance by inRate/outRate input samples each.
 */
class Resampler(inRate: Int, outRate: Int) {
    private val ratio = inRate.toDouble() / outRate.toDouble()
    private var pos = 0.0 // next output position, in absolute input-sample units
    private var base = 0L // absolute index of buf[0]
    private val buf = ArrayDeque<Float>()

    fun process(input: ShortArray, n: Int, out: ShortArray): Int {
        var produced = 0
        for (i in 0 until n) {
            buf.addLast(input[i] / 32768f)
            val lastIdx = base + buf.size - 1
            while (pos + 1 <= lastIdx && produced < out.size) {
                val p = pos - base
                val i0 = p.toInt()
                val f = p - i0
                val a = buf.elementAt(i0)
                val b = buf.elementAt(i0 + 1)
                out[produced++] = ((a + (b - a) * f) * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                pos += ratio
            }
            // drop samples no longer needed (keep one for interpolation)
            while (buf.size > 2 && pos - base > 1) {
                buf.removeFirst()
                base++
            }
        }
        return produced
    }

    fun flush(out: ShortArray): Int {
        var produced = 0
        val lastIdx = base + buf.size - 1
        while (produced < out.size && pos <= lastIdx) {
            val p = (pos - base).coerceIn(0.0, (buf.size - 1).toDouble())
            val i0 = p.toInt().coerceAtMost(buf.size - 2).coerceAtLeast(0)
            val f = (p - i0).coerceIn(0.0, 1.0)
            val a = buf.elementAt(i0)
            val b = buf.elementAt(minOf(i0 + 1, buf.size - 1))
            out[produced++] = ((a + (b - a) * f) * 32767f).toInt().coerceIn(-32768, 32767).toShort()
            pos += ratio
        }
        return produced
    }
}
