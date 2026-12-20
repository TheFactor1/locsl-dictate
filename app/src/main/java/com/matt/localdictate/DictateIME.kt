package com.matt.localdictate

import android.Manifest
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class DictateIME : InputMethodService() {

    private enum class State { IDLE, RECORDING, PROCESSING }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs

    private var root: View? = null
    private lateinit var preview: TextView
    private lateinit var mic: ImageView

    private var state = State.IDLE
    private var job: Job? = null
    private var pressStart = 0L
    private var pressStartedRecording = false
    private var pendingRaw: String? = null        // raw transcript while cleanup is running
    private var lastCommitted: String? = null

    private val recorder = AudioRecorder { level ->
        main.post {
            if (state == State.RECORDING && root != null) {
                mic.scaleX = 1f + level * 0.3f
                mic.scaleY = mic.scaleX
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
    }

    override fun onCreateInputView(): View {
        val v = layoutInflater.inflate(R.layout.keyboard, null)
        root = v
        preview = v.findViewById(R.id.preview)
        mic = v.findViewById(R.id.mic)
        wireKeys(v)
        return v
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        if (state == State.IDLE) setState(State.IDLE)
        if (!hasMicPermission()) {
            status("Tap here to allow the microphone")
            return
        }
        // Warm the models while the user is still thinking about what to say.
        scope.launch {
            when (val s = Engine.ensureLoaded(this@DictateIME)) {
                is Engine.Status.Missing -> status("Download a ${s.what} in settings (tap here)")
                is Engine.Status.Failed -> status("Error: ${s.what}")
                Engine.Status.Ready -> if (state == State.IDLE) status(idleHint())
            }
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        if (state == State.RECORDING) { recorder.cancel(); setState(State.IDLE) }
    }

    override fun onDestroy() {
        recorder.cancel()
        Engine.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && !isInputViewShown) {
            scope.launch { Engine.trim() }
        }
    }

    // ---------------- Keys ----------------

    private fun wireKeys(v: View) {
        mic.setOnTouchListener { _, e -> onMicTouch(e); true }

        preview.setOnClickListener {
            when {
                !hasMicPermission() || preview.text.startsWith("Download") -> openSettings()
                state == State.PROCESSING && pendingRaw != null -> {
                    // Impatient? Insert the raw transcript (rule-cleaned) right now.
                    val raw = pendingRaw!!
                    job?.cancel(); Engine.cancel()
                    commit(Cleanup.rules(raw, prefs.vocabList))
                    setState(State.IDLE)
                }
            }
        }

        v.findViewById<View>(R.id.key_switch).apply {
            setOnClickListener { if (!switchToPreviousInputMethod()) showPicker() }
            setOnLongClickListener { showPicker(); true }
        }
        v.findViewById<View>(R.id.key_undo).setOnClickListener { undo() }
        v.findViewById<View>(R.id.key_enter).setOnClickListener { enter() }
        v.findViewById<View>(R.id.key_space).setOnClickListener { currentInputConnection?.commitText(" ", 1) }
        v.findViewById<View>(R.id.key_comma).setOnClickListener { punct(",") }
        v.findViewById<View>(R.id.key_period).setOnClickListener { punct(".") }
        v.findViewById<View>(R.id.key_question).setOnClickListener { punct("?") }
        setupRepeat(v.findViewById(R.id.key_backspace)) { sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL) }
    }

    /** Tap = start/stop. Hold = talk while held, release to finish. */
    private fun onMicTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressStart = System.currentTimeMillis()
                pressStartedRecording = false
                when (state) {
                    State.IDLE -> { startRecording(); pressStartedRecording = state == State.RECORDING }
                    State.RECORDING -> Unit // stop on release
                    State.PROCESSING -> Unit
                }
            }
            MotionEvent.ACTION_UP -> {
                val held = System.currentTimeMillis() - pressStart > 450
                if (state == State.RECORDING && (!pressStartedRecording || held)) finishRecording()
            }
            MotionEvent.ACTION_CANCEL -> if (pressStartedRecording) { recorder.cancel(); setState(State.IDLE) }
        }
    }

    private fun setupRepeat(view: View, action: () -> Unit) {
        val repeater = object : Runnable {
            override fun run() { action(); main.postDelayed(this, 60) }
        }
        view.setOnTouchListener { vw, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { vw.isPressed = true; action(); main.postDelayed(repeater, 400) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { vw.isPressed = false; main.removeCallbacks(repeater) }
            }
            true
        }
    }

    // ---------------- Dictation flow ----------------

    private fun startRecording() {
        if (!hasMicPermission()) { openSettings(); return }
        if (!recorder.start()) { status("Microphone is busy"); return }
        lastCommitted = null
        haptic()
        setState(State.RECORDING)
        status("Listening…")
    }

    private fun finishRecording() {
        haptic()
        val pcm = recorder.stop()
        val audio = AudioRecorder.trimSilence(pcm)
        if (audio == null) { setState(State.IDLE); status("Didn't catch that"); return }

        setState(State.PROCESSING)
        status("Transcribing…")
        val before = currentInputConnection?.getTextBeforeCursor(500, 0)?.toString().orEmpty()

        job = scope.launch {
            val st = Engine.ensureLoaded(this@DictateIME)
            if (st !is Engine.Status.Ready) {
                status(if (st is Engine.Status.Missing) "Download a ${st.what} in settings (tap here)" else "Couldn't load model")
                setState(State.IDLE); return@launch
            }
            val raw = Engine.transcribe(this@DictateIME, audio, before)
            if (raw.isNullOrBlank()) { setState(State.IDLE); status("Didn't catch that"); return@launch }

            val cleaned = if (prefs.cleanupEnabled && Engine.hasCleanupModel) {
                pendingRaw = raw
                showText(raw, dim = true)
                Engine.cleanup(this@DictateIME, raw) { partial ->
                    main.post { if (state == State.PROCESSING && partial.isNotBlank()) showText(partial, dim = false) }
                }.also { pendingRaw = null }
            } else {
                Cleanup.rules(raw, prefs.vocabList)
            }
            commit(cleaned)
            setState(State.IDLE)
        }
    }

    private fun commit(text: String) {
        val ic = currentInputConnection ?: return
        val before = ic.getTextBeforeCursor(200, 0)
        val fitted = Cleanup.fitToContext(text, before, prefs.vocabList)
        if (fitted.isEmpty()) return
        ic.commitText(fitted, 1)
        lastCommitted = fitted
        status(idleHint())
    }

    private fun undo() {
        val last = lastCommitted ?: return
        val ic = currentInputConnection ?: return
        if (ic.getTextBeforeCursor(last.length, 0)?.toString() == last) {
            ic.deleteSurroundingText(last.length, 0)
            lastCommitted = null
            status("Removed last dictation")
        }
    }

    private fun punct(p: String) {
        val ic = currentInputConnection ?: return
        // "word ." -> "word."
        if (ic.getTextBeforeCursor(1, 0) == " ") ic.deleteSurroundingText(1, 0)
        ic.commitText("$p ", 1)
    }

    private fun enter() {
        val ei = currentInputEditorInfo
        val action = (ei?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        val multiLine = ((ei?.inputType ?: 0) and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
        val noEnterAction = ((ei?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        if (!multiLine && !noEnterAction && action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
            currentInputConnection?.performEditorAction(action)
        } else {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
        }
    }

    // ---------------- UI helpers ----------------

    private fun setState(s: State) {
        state = s
        if (root == null) return
        val color = when (s) {
            State.IDLE -> R.color.mic_idle
            State.RECORDING -> R.color.mic_rec
            State.PROCESSING -> R.color.mic_busy
        }
        mic.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, color))
        mic.setImageResource(if (s == State.RECORDING) R.drawable.ic_stop_white else R.drawable.ic_mic_white)
        if (s != State.RECORDING) { mic.scaleX = 1f; mic.scaleY = 1f }
    }

    private fun status(msg: String) {
        if (root == null) return
        preview.alpha = 1f
        preview.setTextColor(ContextCompat.getColor(this, R.color.sub_text))
        preview.text = msg
    }

    private fun showText(text: String, dim: Boolean) {
        preview.setTextColor(ContextCompat.getColor(this, R.color.key_text))
        preview.alpha = if (dim) 0.55f else 1f
        preview.text = text
    }

    private fun idleHint() =
        if (prefs.cleanupEnabled && !Engine.hasCleanupModel) "Tap the mic · (cleanup model not installed)"
        else "Tap the mic to dictate · hold to talk"

    private fun haptic() {
        if (prefs.haptics) mic.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    private fun hasMicPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun showPicker() {
        getSystemService(InputMethodManager::class.java).showInputMethodPicker()
    }
}
