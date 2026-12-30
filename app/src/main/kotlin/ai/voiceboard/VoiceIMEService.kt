package ai.voiceboard

import android.content.ContentValues
import android.content.Intent
import android.view.inputmethod.EditorInfo
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.*
import java.io.File

class VoiceIMEService : InputMethodService() {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    // ── Recording state ────────────────────────────────────────────────────────
    // WavRecorder replaces MediaRecorder: raw AudioRecord PCM->WAV capture means the last
    // read() before stop() is guaranteed to be on disk — no async AAC-encoder flush race,
    // which was the cause of dropped last-seconds audio (see WavRecorder.kt for details).
    private var recorder: WavRecorder? = null
    private var audioFile: File? = null

    private enum class Mode { IDLE, RECORDING_DICTATE, RECORDING_REPHRASE }
    private var mode = Mode.IDLE

    // Selected text captured when Rephrase is tapped
    private var pendingSelectedText: String = ""

    // ── Retry / save-audio state ─────────────────────────────────────────────
    private var lastFailedFile: File? = null
    private var lastFailedIsRephrase: Boolean = false
    private var lastFailedSelectedText: String = ""
    private var failureCount: Int = 0
    private val SAVE_BUTTON_THRESHOLD = 3 // show "Save audio" once retry has failed this many times total

    // ── Views ──────────────────────────────────────────────────────────────────
    private lateinit var btnRecord:       Button
    private lateinit var btnRephrase:     Button
    private lateinit var btnAutoNewline:  Button
    private lateinit var rowRetry:        LinearLayout
    private lateinit var btnRetry:        Button
    private lateinit var btnSaveAudio:    Button
    private lateinit var tvStatus:        TextView
    private lateinit var waveform:        WaveformView

    // ── Lifecycle ──────────────────────────────────────────────────────────────

    override fun onCreateInputView(): View {
        val view = layoutInflater.inflate(R.layout.keyboard_view, null)
        btnRecord      = view.findViewById(R.id.btnRecord)
        btnRephrase    = view.findViewById(R.id.btnRephrase)
        btnAutoNewline = view.findViewById(R.id.btnAutoNewline)
        tvStatus       = view.findViewById(R.id.tvStatus)
        waveform       = view.findViewById(R.id.waveform)

        updateAutoNewlineLabel()
        btnAutoNewline.setOnClickListener {
            val newState = !Prefs.getAutoNewline(applicationContext)
            Prefs.setAutoNewline(applicationContext, newState)
            updateAutoNewlineLabel()
        }

        rowRetry     = view.findViewById(R.id.rowRetry)
        btnRetry     = view.findViewById(R.id.btnRetry)
        btnSaveAudio = view.findViewById(R.id.btnSaveAudio)

        btnRetry.setOnClickListener {
            val file = lastFailedFile ?: return@setOnClickListener
            rowRetry.visibility = View.GONE
            if (lastFailedIsRephrase) processRephrase(file, lastFailedSelectedText)
            else processDictation(file)
        }

        btnSaveAudio.setOnClickListener {
            val file = lastFailedFile ?: return@setOnClickListener
            val saved = saveAudioToDownloads(file)
            if (saved) {
                tvStatus.text = "✓ Saved to Downloads"
                file.delete()
                lastFailedFile = null
                failureCount = 0
                rowRetry.visibility = View.GONE
            } else {
                tvStatus.text = "Save failed — storage permission?"
            }
        }

        btnRecord.setOnClickListener {
            when (mode) {
                Mode.IDLE             -> startRecording(Mode.RECORDING_DICTATE)
                Mode.RECORDING_DICTATE -> stopRecording()
                Mode.RECORDING_REPHRASE -> { /* ignore taps on record while rephrasing */ }
            }
        }

        btnRephrase.setOnClickListener {
            when (mode) {
                Mode.IDLE -> {
                    val selected = currentInputConnection?.getSelectedText(0)?.toString()
                    if (selected.isNullOrEmpty()) {
                        tvStatus.text = "Select some text first"
                        return@setOnClickListener
                    }
                    pendingSelectedText = selected
                    startRecording(Mode.RECORDING_REPHRASE)
                }
                Mode.RECORDING_REPHRASE -> stopRecording()
                else -> { /* ignore */ }
            }
        }

        // ⌫ Delete: removes selected text, or one character before the cursor
        view.findViewById<Button>(R.id.btnDelete).setOnClickListener {
            val ic = currentInputConnection ?: return@setOnClickListener
            if (!ic.getSelectedText(0).isNullOrEmpty()) ic.commitText("", 1)
            else ic.deleteSurroundingText(1, 0)
        }

        // ⌨ Switch keyboard
        view.findViewById<Button>(R.id.btnSwitch).setOnClickListener {
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                .showInputMethodPicker()
        }

        DebugLog.init(applicationContext)
        tvStatus.setOnLongClickListener {
            startActivity(
                Intent(this, PermissionActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(PermissionActivity.EXTRA_DEBUG, true)
            )
            true
        }
        tvStatus.setOnClickListener {
            if (tvStatus.text?.startsWith("⬆") == true) {
                startActivity(
                    Intent(this, PermissionActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .putExtra(PermissionActivity.EXTRA_START_UPDATE, true)
                )
            }
        }

        return view
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        maybeShowUpdate()
    }

    /** Show "update available" in the status line; checks GitHub at most every 6 hours. */
    private fun maybeShowUpdate() {
        if (!::tvStatus.isInitialized || mode != Mode.IDLE) return
        val known = Updater.knownNewerBuild(applicationContext)
        if (known > 0) { showUpdateHint(known); return }
        if (!Updater.dueForCheck(applicationContext)) return
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { Updater.fetchLatest() }.getOrNull() }
                ?: return@launch
            Updater.rememberCheck(applicationContext, r.build)
            if (Updater.isNewer(r)) showUpdateHint(r.build)
        }
    }

    private fun showUpdateHint(build: Int) {
        if (mode != Mode.IDLE || rowRetry.visibility == View.VISIBLE) return
        val current = tvStatus.text?.toString().orEmpty()
        if (current.isEmpty() || current.startsWith("⬆") || current.startsWith("✓")) {
            tvStatus.text = "⬆ Update available (build $build) — tap to install"
        }
    }

    /** Called by Android whenever the selection/cursor changes — show/hide Rephrase. */
    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int,
        newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        if (!::btnRephrase.isInitialized) return
        val hasSelection = newSelEnd > newSelStart
        btnRephrase.visibility = if (hasSelection && mode == Mode.IDLE) View.VISIBLE else View.GONE
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        recorder?.stop()
        recorder = null
    }

    // ── Recording ──────────────────────────────────────────────────────────────

    private fun startRecording(target: Mode) {
        if (!Prefs.hasElevenLabsApiKey(applicationContext) && !Prefs.hasApiKey(applicationContext)) {
            tvStatus.text = "⚠ No API key — open VoiceBoard app to set it"
            return
        }

        waveform.reset()
        waveform.visibility = View.VISIBLE
        val rec = WavRecorder(sampleRate = 16_000) { level ->
            // Callback fires from the recording thread — hop back to main for the view.
            mainHandler.post { waveform.pushAmplitude(level) }
        }
        recorder = rec
        audioFile = rec.start(cacheDir)

        mode = target
        btnRephrase.visibility = View.GONE

        when (target) {
            Mode.RECORDING_DICTATE -> {
                btnRecord.text = "⏹  Stop"
                btnRecord.backgroundTintList =
                    android.content.res.ColorStateList.valueOf(0xFF5C2A2A.toInt())
                tvStatus.text = ""
            }
            Mode.RECORDING_REPHRASE -> {
                btnRephrase.visibility = View.VISIBLE
                btnRephrase.text = "⏹  Stop instruction"
                btnRephrase.backgroundTintList =
                    android.content.res.ColorStateList.valueOf(0xFF5C2A2A.toInt())
                tvStatus.text = ""
            }
            else -> {}
        }
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun stopRecording() {
        val capturedMode = mode
        mode = Mode.IDLE

        waveform.visibility = View.GONE

        val file = try {
            recorder?.stop() ?: audioFile
        } catch (_: Exception) {
            audioFile
        } finally {
            recorder = null
        }

        audioFile = null

        if (file == null) { resetUI(); return }

        when (capturedMode) {
            Mode.RECORDING_DICTATE  -> processDictation(file)
            Mode.RECORDING_REPHRASE -> processRephrase(file, pendingSelectedText)
            else -> { file.delete(); resetUI() }
        }
    }

    // ── Dictation ─────────────────────────────────────────────────────────────

    private fun processDictation(file: File) {
        btnRecord.isEnabled = false
        btnRecord.text = "⏳  Transcribing…"
        tvStatus.text = ""
        rowRetry.visibility = View.GONE

        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { Transcriber.transcribe(applicationContext, file) }
            }

            result.onSuccess { res ->
                val rawText = res.text
                file.delete()
                onTranscribeSuccess()
                if (rawText.isNotEmpty()) {
                    val text = cleanUpDictation(rawText)
                    val suffix = if (Prefs.getAutoNewline(applicationContext)) "\n" else " "
                    currentInputConnection?.commitText("$text$suffix", 1)
                    tvStatus.text = if (res.viaFallback) "✓ Done (ElevenLabs unreachable — used OpenAI)" else "✓ Done"
                } else {
                    tvStatus.text = "Nothing heard — try again"
                }
            }.onFailure {
                onTranscribeFailure(file, isRephrase = false, selectedText = "")
                tvStatus.text = "Error: ${it.message}\n(long-press here for a debug report)"
            }

            resetUI()
        }
    }

    /**
     * Pass raw dictation through GPT-5.5 to strip "um"/"uh", false starts and stutter-repeats so
     * it reads like typed text, in whatever language it was spoken. Best-effort: if cleanup is
     * off, there's no OpenAI key, or the call fails, the raw transcript is used as-is — a failed
     * cleanup must never cost the user their dictation.
     */
    private suspend fun cleanUpDictation(rawText: String): String {
        if (!Prefs.getCleanDictation(applicationContext) || !Prefs.hasApiKey(applicationContext)) return rawText
        return withContext(Dispatchers.IO) {
            runCatching { ChatApi.cleanDictation(rawText, Prefs.getApiKey(applicationContext)) }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: rawText
    }

    // ── Rephrase ──────────────────────────────────────────────────────────────

    private fun processRephrase(file: File, selectedText: String) {
        btnRephrase.visibility = View.VISIBLE
        btnRephrase.isEnabled  = false
        btnRephrase.text = "⏳  Rephrasing…"
        tvStatus.text = ""
        rowRetry.visibility = View.GONE

        scope.launch {
            val oaApiKey = Prefs.getApiKey(applicationContext)

            // Step 1: transcribe the voice instruction (ElevenLabs Scribe v2)
            val instruction = withContext(Dispatchers.IO) {
                runCatching { Transcriber.transcribe(applicationContext, file).text }
            }

            if (instruction.isFailure || instruction.getOrDefault("").isEmpty()) {
                onTranscribeFailure(file, isRephrase = true, selectedText = selectedText)
                tvStatus.text = instruction.exceptionOrNull()?.message?.let { "Error: $it" }
                    ?: "Couldn't hear the instruction — try again"
                resetUI(); return@launch
            }

            tvStatus.text = "\"${instruction.getOrDefault("")}\""

            // Step 2: rephrase with GPT-5.5 (still OpenAI)
            val rephrased = withContext(Dispatchers.IO) {
                runCatching {
                    ChatApi.rephrase(selectedText, instruction.getOrDefault(""), oaApiKey)
                }
            }

            rephrased.onSuccess { text ->
                file.delete()
                onTranscribeSuccess()
                if (text.isNotEmpty()) {
                    currentInputConnection?.commitText(text, 1)
                    tvStatus.text = "✓ Rephrased"
                } else {
                    tvStatus.text = "Empty result — try again"
                }
            }.onFailure {
                onTranscribeFailure(file, isRephrase = true, selectedText = selectedText)
                tvStatus.text = "Error: ${it.message}"
            }

            resetUI()
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun onTranscribeSuccess() {
        failureCount = 0
        lastFailedFile = null
        rowRetry.visibility = View.GONE
    }

    private fun onTranscribeFailure(file: File, isRephrase: Boolean, selectedText: String) {
        lastFailedFile = file
        lastFailedIsRephrase = isRephrase
        lastFailedSelectedText = selectedText
        failureCount++

        rowRetry.visibility = View.VISIBLE
        btnSaveAudio.visibility = if (failureCount >= SAVE_BUTTON_THRESHOLD) View.VISIBLE else View.GONE
    }

    /** Copies the recorded .wav into the public Downloads folder so the user can grab it manually. */
    private fun saveAudioToDownloads(file: File): Boolean = try {
        val name = "voiceboard_${System.currentTimeMillis()}.wav"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "audio/wav")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                contentResolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { it.copyTo(out) }
                }
                true
            } else false
        } else {
            @Suppress("DEPRECATION")
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            downloadsDir.mkdirs()
            val dest = File(downloadsDir, name)
            file.copyTo(dest, overwrite = true)
            true
        }
    } catch (e: Exception) {
        false
    }

    private fun updateAutoNewlineLabel() {
        val on = Prefs.getAutoNewline(applicationContext)
        btnAutoNewline.text = if (on) "↵  New line: on" else "↵  New line: off"
        btnAutoNewline.setTextColor(if (on) 0xFFB8D8A8.toInt() else 0xFF7A8A74.toInt())
        btnAutoNewline.backgroundTintList =
            android.content.res.ColorStateList.valueOf(if (on) 0xFF2A4A20.toInt() else 0xFF1F2A1D.toInt())
    }

    private fun resetUI() {
        btnRecord.isEnabled = true
        btnRecord.text = "🎤  Record"
        btnRecord.backgroundTintList =
            android.content.res.ColorStateList.valueOf(0xFF3A4438.toInt())

        btnRephrase.isEnabled = true
        btnRephrase.text = "✏️  Rephrase selection"
        btnRephrase.backgroundTintList =
            android.content.res.ColorStateList.valueOf(0xFF2A3828.toInt())
        // Rephrase visibility is controlled by onUpdateSelection
        btnRephrase.visibility = View.GONE
    }
}