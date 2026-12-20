package com.matt.localdictate

import android.content.Context
import android.util.Log
import com.matt.localdictate.llama.Llama
import com.matt.localdictate.whisper.Whisper
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Process-wide owner of the two models. Keeps them loaded between dictations so the
 * keyboard responds instantly; everything native runs on one dedicated thread.
 */
@OptIn(ExperimentalCoroutinesApi::class)
object Engine {
    private const val TAG = "Engine"
    private val native = Dispatchers.Default.limitedParallelism(1)

    @Volatile private var whisper: Whisper? = null
    private var whisperId: String? = null
    @Volatile private var llama: Llama? = null
    private var llamaId: String? = null

    sealed interface Status {
        data object Ready : Status
        data class Missing(val what: String) : Status
        data class Failed(val what: String) : Status
    }

    /** Loads (or swaps) models to match current settings. Cheap when already loaded. */
    suspend fun ensureLoaded(ctx: Context): Status = withContext(native) {
        val prefs = Prefs(ctx)
        val store = ModelStore(ctx)

        val wSpec = ModelCatalog.byId(prefs.whisperModel) ?: return@withContext Status.Missing("speech model")
        if (!store.isInstalled(wSpec)) return@withContext Status.Missing("speech model (${wSpec.title})")
        if (whisperId != wSpec.id || whisper == null) {
            whisper?.close(); whisper = null
            val t = System.currentTimeMillis()
            whisper = Whisper.load(store.file(wSpec).absolutePath)
                ?: return@withContext Status.Failed("couldn't load ${wSpec.title}")
            whisperId = wSpec.id
            Log.i(TAG, "whisper ${wSpec.id} loaded in ${System.currentTimeMillis() - t} ms")
        }

        if (prefs.cleanupEnabled) {
            val lSpec = ModelCatalog.byId(prefs.llmModel)
            if (lSpec != null && store.isInstalled(lSpec) && (llamaId != lSpec.id || llama == null)) {
                llama?.close(); llama = null
                val t = System.currentTimeMillis()
                llama = Llama.load(store.file(lSpec).absolutePath, contextSize = 2048)
                llamaId = if (llama != null) lSpec.id else null
                Log.i(TAG, "llm ${lSpec.id} loaded=${llama != null} in ${System.currentTimeMillis() - t} ms")
            }
        }
        Status.Ready
    }

    val hasCleanupModel get() = llama != null

    /**
     * @param contextBefore text already in the field; its tail is fed to Whisper as a prompt,
     *        which helps it keep style, names and spelling consistent with what you've written.
     */
    suspend fun transcribe(ctx: Context, pcm: FloatArray, contextBefore: String): String? = withContext(native) {
        val w = whisper ?: return@withContext null
        val prefs = Prefs(ctx)
        val prompt = buildString {
            val vocab = prefs.vocabList
            if (vocab.isNotEmpty()) append("Glossary: ").append(vocab.joinToString(", ")).append(". ")
            append(contextBefore.takeLast(200))
        }
        val lang = if (prefs.whisperModel.endsWith(".en")) "en" else prefs.language
        val t = System.currentTimeMillis()
        w.transcribe(pcm, lang, prompt, beamSize = prefs.beamSize).also {
            Log.i(TAG, "transcribed ${pcm.size / 16000.0}s audio in ${System.currentTimeMillis() - t} ms")
        }
    }

    /**
     * Cleans up raw transcript. Streams partial text to [onPartial].
     * Falls back to rule-based cleanup if there's no model, it fails, or its output looks unsafe.
     */
    suspend fun cleanup(ctx: Context, raw: String, onPartial: (String) -> Unit): String = withContext(native) {
        val prefs = Prefs(ctx)
        val vocab = prefs.vocabList
        val fallback = Cleanup.rules(raw, vocab)
        val l = llama
        if (!prefs.cleanupEnabled || l == null || raw.isBlank()) return@withContext fallback

        val t = System.currentTimeMillis()
        val out = l.generate(
            Cleanup.systemPrompt(vocab), Cleanup.userMessage(raw), Cleanup.maxTokens(raw)
        ) { partial ->
            onPartial(Cleanup.stripWrappers(partial))
            !partial.contains("\nInput:") // stop if it starts inventing another example
        } ?: return@withContext fallback
        val cleaned = Cleanup.stripWrappers(out)
        Log.i(TAG, "cleanup in ${System.currentTimeMillis() - t} ms")
        if (Cleanup.looksSafe(raw, cleaned, vocab)) cleaned else {
            Log.w(TAG, "cleanup rejected by guardrail, using rules. raw=[$raw] out=[$cleaned]")
            fallback
        }
    }

    fun cancel() {
        whisper?.abort()
        llama?.cancel()
    }

    /** Frees the language model under memory pressure; it reloads on next use. */
    suspend fun trim() = withContext(native) {
        llama?.close(); llama = null; llamaId = null
    }
}
