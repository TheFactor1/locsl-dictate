package com.matt.localdictate.llama

import java.io.ByteArrayOutputStream
import java.io.Closeable

/** One loaded instruct model + context. Not thread-safe: one generate() at a time. */
class Llama private constructor(private var handle: Long) : Closeable {

    /**
     * Runs a single system+user turn. [onText] receives the full text so far after each token
     * (decoded safely even when a token ends mid-character). Return false from it to stop early.
     */
    fun generate(
        system: String,
        user: String,
        maxTokens: Int,
        onText: ((String) -> Boolean)? = null,
    ): String? {
        check(handle != 0L) { "Model is closed" }
        val acc = ByteArrayOutputStream()
        val listener = onText?.let { cb ->
            PieceListener { bytes ->
                acc.write(bytes)
                cb(acc.toByteArray().decodeToString())
            }
        }
        val out = LlamaNative.nativeGenerate(
            handle, system.encodeToByteArray(), user.encodeToByteArray(), maxTokens, listener
        ) ?: return null
        return out.decodeToString()
    }

    /** Safe from any thread; makes an in-flight generate() return null. */
    fun cancel() { if (handle != 0L) LlamaNative.nativeCancel(handle) }

    override fun close() {
        if (handle != 0L) { LlamaNative.nativeFree(handle); handle = 0L }
    }

    companion object {
        fun load(path: String, contextSize: Int = 2048, threads: Int = defaultThreads()): Llama? {
            val h = LlamaNative.nativeLoad(path, contextSize, threads)
            return if (h == 0L) null else Llama(h)
        }
        fun systemInfo(): String = LlamaNative.nativeSystemInfo()
        fun defaultThreads(): Int =
            Runtime.getRuntime().availableProcessors().let { if (it >= 8) 4 else (it / 2).coerceAtLeast(2) }
    }
}

fun interface PieceListener {
    fun onPiece(bytes: ByteArray): Boolean
}

internal object LlamaNative {
    init { System.loadLibrary("llama_jni") }
    @JvmStatic external fun nativeLoad(path: String, nCtx: Int, threads: Int): Long
    @JvmStatic external fun nativeGenerate(
        handle: Long, system: ByteArray, user: ByteArray, maxTokens: Int, listener: PieceListener?
    ): ByteArray?
    @JvmStatic external fun nativeCancel(handle: Long)
    @JvmStatic external fun nativeFree(handle: Long)
    @JvmStatic external fun nativeSystemInfo(): String
}
