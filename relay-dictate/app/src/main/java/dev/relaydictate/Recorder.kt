package dev.relaydictate

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** Records 16 kHz mono float PCM, the format T3 Code's speech endpoint takes as is. */
class Recorder(private val onLevel: (Float) -> Unit) {
    class Audio(val samples: FloatArray, val peak: Float) {
        val durationMs: Long get() = samples.size * 1000L / SAMPLE_RATE
    }

    @Volatile private var running = false
    private var record: AudioRecord? = null
    private var thread: Thread? = null
    private val chunks = ArrayList<FloatArray>()
    private var total = 0
    private var peak = 0f

    val elapsedMs: Long get() = synchronized(chunks) { total * 1000L / SAMPLE_RATE }
    val reachedLimit: Boolean get() = synchronized(chunks) { total >= MAX_SAMPLES }

    @SuppressLint("MissingPermission") // Checked by the caller before starting.
    fun start() {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT,
        )
        val r = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_FLOAT,
            max(minBuffer, SAMPLE_RATE * 4 / 2),
        )
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            r.release()
            throw IllegalStateException("The microphone could not be opened.")
        }
        r.startRecording()
        record = r
        running = true
        thread = Thread({
            val buf = FloatArray(SAMPLE_RATE / 20) // 50 ms
            while (running) {
                val n = r.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                if (n <= 0) continue
                var sum = 0.0
                var localPeak = 0f
                for (i in 0 until n) {
                    val s = buf[i]
                    sum += s * s
                    localPeak = max(localPeak, abs(s))
                }
                synchronized(chunks) {
                    if (total < MAX_SAMPLES) {
                        val take = minOf(n, MAX_SAMPLES - total)
                        chunks += buf.copyOf(take)
                        total += take
                    }
                    peak = max(peak, localPeak)
                }
                onLevel(sqrt(sum / n).toFloat())
            }
        }, "relay-dictate-recorder").apply { start() }
    }

    fun stop(): Audio {
        halt()
        synchronized(chunks) {
            val out = FloatArray(total)
            var pos = 0
            for (c in chunks) {
                c.copyInto(out, pos)
                pos += c.size
            }
            chunks.clear()
            total = 0
            return Audio(out, peak)
        }
    }

    fun cancel() {
        halt()
        synchronized(chunks) { chunks.clear(); total = 0 }
    }

    private fun halt() {
        running = false
        record?.let { runCatching { it.stop() } }
        thread?.join(1000)
        record?.release()
        record = null
        thread = null
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        /** T3 Code accepts at most 300 s per request; stop a little before that. */
        const val MAX_SAMPLES = SAMPLE_RATE * 295
    }
}
