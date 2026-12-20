package com.matt.localdictate.whisper

import java.io.Closeable

/** One loaded Whisper model. Not thread-safe: call transcribe() from one thread at a time. */
class Whisper private constructor(private var handle: Long) : Closeable {

    /**
     * @param pcm 16 kHz mono float samples in [-1, 1]
     * @param prompt biasing text: custom vocabulary and/or text already in the field
     * @return transcript, or null if it failed or was aborted
     */
    fun transcribe(
        pcm: FloatArray,
        language: String = "en",
        prompt: String = "",
        threads: Int = defaultThreads(),
        beamSize: Int = 1,
    ): String? {
        check(handle != 0L) { "Whisper model is closed" }
        val bytes = WhisperNative.nativeTranscribe(
            handle, pcm, language, prompt.encodeToByteArray(), threads, beamSize
        ) ?: return null
        return bytes.decodeToString().trim()
    }

    /** Safe to call from any thread; makes an in-flight transcribe() return null. */
    fun abort() { if (handle != 0L) WhisperNative.nativeAbort(handle) }

    override fun close() {
        if (handle != 0L) { WhisperNative.nativeFree(handle); handle = 0L }
    }

    companion object {
        fun load(path: String): Whisper? {
            val h = WhisperNative.nativeInit(path)
            return if (h == 0L) null else Whisper(h)
        }
        fun systemInfo(): String = WhisperNative.nativeSystemInfo()

        /** Big cores only; using every core on big.LITTLE chips is usually slower. */
        fun defaultThreads(): Int =
            Runtime.getRuntime().availableProcessors().let { if (it >= 8) 4 else (it / 2).coerceAtLeast(2) }
    }
}

internal object WhisperNative {
    init { System.loadLibrary("whisper_jni") }
    @JvmStatic external fun nativeInit(path: String): Long
    @JvmStatic external fun nativeTranscribe(
        handle: Long, pcm: FloatArray, language: String, prompt: ByteArray, threads: Int, beamSize: Int
    ): ByteArray?
    @JvmStatic external fun nativeAbort(handle: Long)
    @JvmStatic external fun nativeFree(handle: Long)
    @JvmStatic external fun nativeSystemInfo(): String
}
