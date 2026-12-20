package com.matt.localdictate

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.matt.localdictate.llama.Llama
import com.matt.localdictate.whisper.Whisper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Setup checklist, model manager, vocabulary, and a box to try the keyboard. Built in code to keep it in one file. */
class SettingsActivity : ComponentActivity() {

    private lateinit var prefs: Prefs
    private lateinit var store: ModelStore
    private lateinit var col: LinearLayout
    private val modelRows = mutableListOf<() -> Unit>()   // refreshers
    private var importKind = ModelKind.WHISPER

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { rebuild() }
    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri ?: return@registerForActivityResult
        toast("Importing…")
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { store.import(uri, importKind) }
            if (ok) {
                if (importKind == ModelKind.WHISPER) prefs.whisperModel = "custom-whisper" else prefs.llmModel = "custom-llm"
            }
            toast(if (ok) "Imported" else "Import failed")
            rebuild()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        store = ModelStore(this)
        col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(18), dp(18), dp(40)) }
        setContentView(ScrollView(this).apply { addView(col) })
        rebuild()
        // Poll download progress while the screen is open.
        lifecycleScope.launch { while (isActive) { modelRows.forEach { it() }; delay(700) } }
    }

    override fun onResume() { super.onResume(); rebuild() }

    private fun rebuild() {
        col.removeAllViews(); modelRows.clear()

        h1("Local Dictate")
        body("Offline dictation keyboard: Whisper for speech, a small on-device language model to clean it up. Nothing leaves your phone.")

        // ---- Setup checklist
        h2("Setup")
        val micOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        step(micOk, "Microphone access", "Allow") { micPermission.launch(Manifest.permission.RECORD_AUDIO) }
        val imm = getSystemService(InputMethodManager::class.java)
        val enabled = imm.enabledInputMethodList.any { it.packageName == packageName }
        step(enabled, "Enable the keyboard", "Open settings") { startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) }
        step(false, "Switch to it (or use the 🌐 key later)", "Choose") { imm.showInputMethodPicker() }

        // ---- Models
        h2("Speech model (Whisper)")
        ModelCatalog.of(ModelKind.WHISPER).forEach { modelRow(it) }
        button("Import a Whisper .bin from files") { importKind = ModelKind.WHISPER; pickFile.launch(arrayOf("*/*")) }

        h2("Cleanup model")
        check("Clean up dictation with a language model", prefs.cleanupEnabled) { prefs.cleanupEnabled = it }
        body("Removes ums, applies \"no wait, I mean…\" corrections, formats lists, fixes punctuation. Without a model a simpler rule-based pass runs.")
        ModelCatalog.of(ModelKind.LLM).forEach { modelRow(it) }
        button("Import a .gguf from files") { importKind = ModelKind.LLM; pickFile.launch(arrayOf("*/*")) }

        // ---- Vocabulary
        h2("Your words")
        body("Names and terms to always spell right. One per line. Fed to Whisper and to the cleanup model.")
        EditText(this).apply {
            setText(prefs.vocabulary)
            minLines = 4
            gravity = Gravity.TOP
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) { prefs.vocabulary = s.toString() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }.also { col.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }

        // ---- Options
        h2("Options")
        check("More accurate transcription (beam search, slower)", prefs.beamSize > 1) { prefs.beamSize = if (it) 4 else 1 }
        check("Haptic feedback", prefs.haptics) { prefs.haptics = it }
        body("Language for multilingual models (\"en\", \"es\", \"de\"… or \"auto\"):")
        EditText(this).apply {
            setText(prefs.language); isSingleLine = true
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) { prefs.language = s.toString().trim().ifEmpty { "en" } }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }.also { col.addView(it) }

        // ---- Try it
        h2("Try it")
        EditText(this).apply { hint = "Tap here, switch to Local Dictate, and talk"; minLines = 3; gravity = Gravity.TOP }
            .also { col.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }

        h2("Diagnostics")
        val diag = body("Tap to show CPU features the engines see.")
        diag.setOnClickListener {
            diag.text = "Whisper: ${Whisper.systemInfo()}\n\nLLM: ${Llama.systemInfo()}"
        }
    }

    private fun modelRow(spec: ModelSpec) {
        val selected = if (spec.kind == ModelKind.WHISPER) prefs.whisperModel == spec.id else prefs.llmModel == spec.id
        val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(6), 0, dp(6)) }
        val radio = RadioButton(this).apply {
            text = spec.title + if (spec.sizeMb > 0) "  ·  ${spec.sizeMb} MB" else ""
            isChecked = selected
            setOnClickListener {
                if (spec.kind == ModelKind.WHISPER) prefs.whisperModel = spec.id else prefs.llmModel = spec.id
                rebuild()
            }
        }
        val note = TextView(this).apply { text = spec.note; alpha = 0.7f; setPadding(dp(32), 0, 0, 0) }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000; visibility = View.GONE }
        val action = Button(this).apply { isAllCaps = false }
        row.addView(radio); row.addView(note); row.addView(bar)
        row.addView(action, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(28) })
        col.addView(row)

        val refresh = {
            val p = store.progress(spec)
            val installed = store.isInstalled(spec) && p?.running != true
            bar.visibility = if (p?.running == true) View.VISIBLE else View.GONE
            p?.let { bar.progress = (it.fraction * 1000).toInt() }
            when {
                p?.running == true -> { action.text = "Cancel download"; action.setOnClickListener { store.cancel(spec) } }
                installed -> { action.text = "Delete"; action.setOnClickListener { store.delete(spec) } }
                spec.url != null -> {
                    action.text = if (p?.failed == true) "Download failed, retry" else "Download"
                    action.setOnClickListener { store.startDownload(spec) }
                }
                else -> { action.text = "Not imported"; action.isEnabled = false }
            }
            action.visibility = if (spec.url == null && !installed) View.GONE else View.VISIBLE
            radio.alpha = if (installed) 1f else 0.6f
        }
        refresh(); modelRows += refresh
    }

    // ---- tiny view helpers
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun h1(t: String) = col.addView(TextView(this).apply { text = t; textSize = 26f; setTypeface(typeface, Typeface.BOLD) })
    private fun h2(t: String) = col.addView(TextView(this).apply {
        text = t; textSize = 18f; setTypeface(typeface, Typeface.BOLD); setPadding(0, dp(22), 0, dp(6))
    })
    private fun body(t: String) = TextView(this).apply { text = t; alpha = 0.8f; setPadding(0, dp(2), 0, dp(6)) }.also { col.addView(it) }
    private fun button(t: String, onClick: () -> Unit) =
        col.addView(Button(this).apply { text = t; isAllCaps = false; setOnClickListener { onClick() } })
    private fun check(t: String, value: Boolean, onChange: (Boolean) -> Unit) =
        col.addView(CheckBox(this).apply { text = t; isChecked = value; setOnCheckedChangeListener { _, c -> onChange(c) } })
    private fun step(done: Boolean, label: String, actionLabel: String, onClick: () -> Unit) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(TextView(this).apply { text = (if (done) "✅  " else "◻️  ") + label; textSize = 16f },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (!done) row.addView(Button(this).apply { text = actionLabel; isAllCaps = false; setOnClickListener { onClick() } })
        col.addView(row)
    }
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()
}
