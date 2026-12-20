package com.matt.localdictate

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.NoiseSuppressor
import kotlin.math.sqrt

/**
 * Captures 16 kHz mono audio (what Whisper wants) on its own thread.
 * [onLevel] gets a 0..1 loudness value ~30x a second for the mic animation.
 */
class AudioRecorder(private val onLevel: (Float) -> Unit) {

    private var record: AudioRecord? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    private val chunks = ArrayList<ShortArray>()

    val isRecording get() = running

    @SuppressLint("MissingPermission") // checked by the caller
    fun start(): Boolean {
        if (running) return true
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        // VOICE_RECOGNITION = no AGC/odd processing, tuned for ASR.
        val r = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, SAMPLE_RATE)
        )
        if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); return false }
        if (NoiseSuppressor.isAvailable()) runCatching { NoiseSuppressor.create(r.audioSessionId)?.enabled = true }

        synchronized(chunks) { chunks.clear() }
        record = r
        running = true
        r.startRecording()
        thread = Thread({
            val buf = ShortArray(SAMPLE_RATE / 30)
            var total = 0
            while (running) {
                val n = r.read(buf, 0, buf.size)
                if (n <= 0) continue
                synchronized(chunks) { chunks.add(buf.copyOf(n)) }
                total += n
                onLevel(rms(buf, n))
                if (total >= SAMPLE_RATE * MAX_SECONDS) break
            }
        }, "mic").apply { start() }
        return true
    }

    /** Stops and returns everything captured as floats in [-1, 1]. */
    fun stop(): FloatArray {
        running = false
        thread?.join(500)
        thread = null
        record?.run { runCatching { stop() }; release() }
        record = null
        val all = synchronized(chunks) { chunks.toList().also { chunks.clear() } }
        val out = FloatArray(all.sumOf { it.size })
        var i = 0
        for (c in all) for (s in c) out[i++] = s / 32768f
        return out
    }

    fun cancel() { stop() }

    private fun rms(b: ShortArray, n: Int): Float {
        var sum = 0.0
        for (i in 0 until n) { val v = b[i] / 32768.0; sum += v * v }
        return (sqrt(sum / n) * 6).toFloat().coerceIn(0f, 1f)
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val MAX_SECONDS = 300

        /**
         * Cuts leading/trailing silence (less work for Whisper, fewer "Thank you." hallucinations).
         * Returns null if there's basically no speech at all.
         */
        fun trimSilence(pcm: FloatArray): FloatArray? {
            val frame = SAMPLE_RATE / 50 // 20 ms
            val nFrames = pcm.size / frame
            if (nFrames < 10) return null
            val energy = FloatArray(nFrames) { f ->
                var s = 0f
                for (i in f * frame until (f + 1) * frame) s += pcm[i] * pcm[i]
                sqrt(s / frame)
            }
            val floor = energy.sorted()[nFrames / 10]               // quietest 10% ≈ room noise
            val thresh = maxOf(0.008f, floor * 3f)
            val voiced = energy.indices.filter { energy[it] > thresh }
            if (voiced.size < 12) return null                     // < ~250 ms of speech
            val first = (voiced.first() - 15).coerceAtLeast(0)     // keep 300 ms lead-in
            val last = (voiced.last() + 20).coerceAtMost(nFrames)  // and 400 ms tail
            val trimmed = pcm.copyOfRange(first * frame, minOf(pcm.size, last * frame))
            // Whisper is happier with at least ~1 s of audio; pad short clips with silence.
            return if (trimmed.size < SAMPLE_RATE) trimmed.copyOf(SAMPLE_RATE) else trimmed
        }
    }
}
