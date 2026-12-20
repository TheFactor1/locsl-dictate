package com.matt.localdictate

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import java.io.File

enum class ModelKind { WHISPER, LLM }

data class ModelSpec(
    val id: String,
    val kind: ModelKind,
    val title: String,
    val note: String,
    val fileName: String,
    val url: String?,      // null = imported by the user
    val sizeMb: Int,
)

object ModelCatalog {
    private const val W = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/"

    val all = listOf(
        ModelSpec("base.en", ModelKind.WHISPER, "Whisper Base (English)",
            "Fastest. Fine for short messages.", "ggml-base.en-q5_1.bin", W + "ggml-base.en-q5_1.bin", 60),
        ModelSpec("small.en", ModelKind.WHISPER, "Whisper Small (English)",
            "Recommended. Big accuracy jump, still quick on a modern phone.", "ggml-small.en-q5_1.bin", W + "ggml-small.en-q5_1.bin", 190),
        ModelSpec("small", ModelKind.WHISPER, "Whisper Small (multilingual)",
            "Same size, any language.", "ggml-small-q5_1.bin", W + "ggml-small-q5_1.bin", 190),
        ModelSpec("large-v3-turbo", ModelKind.WHISPER, "Whisper Large v3 Turbo",
            "Most accurate. Needs a flagship phone; noticeably slower.", "ggml-large-v3-turbo-q5_0.bin", W + "ggml-large-v3-turbo-q5_0.bin", 574),
        ModelSpec("custom-whisper", ModelKind.WHISPER, "Imported Whisper model",
            "Any ggml .bin you copied to the phone.", "custom-whisper.bin", null, 0),

        ModelSpec("qwen2.5-0.5b", ModelKind.LLM, "Qwen 2.5 0.5B",
            "Fastest cleanup. Handles fillers and punctuation, weaker on lists and corrections.",
            "qwen2.5-0.5b-instruct-q4_k_m.gguf",
            "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/qwen2.5-0.5b-instruct-q4_k_m.gguf", 491),
        ModelSpec("qwen2.5-1.5b", ModelKind.LLM, "Qwen 2.5 1.5B",
            "Recommended. Good balance of speed and smarts.",
            "qwen2.5-1.5b-instruct-q4_k_m.gguf",
            "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf", 1120),
        ModelSpec("gemma3-1b", ModelKind.LLM, "Gemma 3 1B",
            "Alternative to Qwen 1.5B; a little smaller.",
            "google_gemma-3-1b-it-Q4_K_M.gguf",
            "https://huggingface.co/bartowski/google_gemma-3-1b-it-GGUF/resolve/main/google_gemma-3-1b-it-Q4_K_M.gguf", 806),
        ModelSpec("qwen2.5-3b", ModelKind.LLM, "Qwen 2.5 3B",
            "Best cleanup. Wants 8 GB+ RAM and is slower.",
            "qwen2.5-3b-instruct-q4_k_m.gguf",
            "https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/qwen2.5-3b-instruct-q4_k_m.gguf", 2100),
        ModelSpec("custom-llm", ModelKind.LLM, "Imported language model",
            "Any instruct .gguf you copied to the phone.", "custom-llm.gguf", null, 0),
    )

    fun byId(id: String) = all.firstOrNull { it.id == id }
    fun of(kind: ModelKind) = all.filter { it.kind == kind }
}

/** Where models live on disk, and the system DownloadManager plumbing to fetch them. */
class ModelStore(private val context: Context) {

    val dir: File = File(context.getExternalFilesDir(null) ?: context.filesDir, "models").apply { mkdirs() }

    fun file(spec: ModelSpec) = File(dir, spec.fileName)
    fun isInstalled(spec: ModelSpec) = file(spec).let { it.exists() && it.length() > 1_000_000 }

    private val dm get() = context.getSystemService(DownloadManager::class.java)
    private val ids = context.getSharedPreferences("downloads", Context.MODE_PRIVATE)

    /** Survives the settings screen closing; the system shows a notification with progress. */
    fun startDownload(spec: ModelSpec) {
        val url = spec.url ?: return
        file(spec).delete()
        val req = DownloadManager.Request(Uri.parse(url))
            .setTitle("Local Dictate: ${spec.title}")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(context, null, "models/${spec.fileName}")
            .setAllowedOverMetered(true)
        ids.edit().putLong(spec.id, dm.enqueue(req)).apply()
    }

    data class Progress(val running: Boolean, val fraction: Float, val failed: Boolean)

    fun progress(spec: ModelSpec): Progress? {
        val id = ids.getLong(spec.id, -1L).takeIf { it >= 0 } ?: return null
        dm.query(DownloadManager.Query().setFilterById(id)).use { c ->
            if (!c.moveToFirst()) return null
            val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
            val frac = if (total > 0) done.toFloat() / total else 0f
            return when (status) {
                DownloadManager.STATUS_SUCCESSFUL -> { ids.edit().remove(spec.id).apply(); null }
                DownloadManager.STATUS_FAILED -> { ids.edit().remove(spec.id).apply(); Progress(false, 0f, true) }
                else -> Progress(true, frac, false)
            }
        }
    }

    fun cancel(spec: ModelSpec) {
        val id = ids.getLong(spec.id, -1L)
        if (id >= 0) dm.remove(id)
        ids.edit().remove(spec.id).apply()
        file(spec).delete()
    }

    fun delete(spec: ModelSpec) = cancel(spec)

    /** Copies a user-picked file into the models folder as the "custom" model of that kind. */
    fun import(uri: Uri, kind: ModelKind): Boolean {
        val spec = ModelCatalog.byId(if (kind == ModelKind.WHISPER) "custom-whisper" else "custom-llm")!!
        val tmp = File(dir, spec.fileName + ".part")
        return runCatching {
            context.contentResolver.openInputStream(uri)!!.use { input ->
                tmp.outputStream().use { input.copyTo(it, 1 shl 20) }
            }
            tmp.renameTo(file(spec))
        }.getOrElse { tmp.delete(); false }
    }
}
