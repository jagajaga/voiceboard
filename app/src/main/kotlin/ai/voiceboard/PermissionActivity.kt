package ai.voiceboard

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.provider.Settings
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.widget.*
import kotlinx.coroutines.*

/**
 * Setup screen — three steps:
 *  1. Grant RECORD_AUDIO
 *  2. Enable VoiceBoard in Input Method Settings
 *  3. Enter OpenAI API key (stored in SharedPreferences, never in the APK)
 */
class PermissionActivity : Activity() {

    private val RC_AUDIO = 1001
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var latest: Updater.Release? = null
    private var updating = false
    private lateinit var tvUpdate: TextView
    private lateinit var btnUpdate: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_permission)

        val btnGrant    = findViewById<Button>(R.id.btnGrant)
        val btnSettings = findViewById<Button>(R.id.btnSettings)
        val tvInstr     = findViewById<TextView>(R.id.tvInstructions)
        val etApiKey    = findViewById<EditText>(R.id.etApiKey)
        val btnSaveKey  = findViewById<Button>(R.id.btnSaveKey)
        val tvKeyStatus = findViewById<TextView>(R.id.tvKeyStatus)
        val etElevenLabsKey    = findViewById<EditText>(R.id.etElevenLabsKey)
        val btnSaveElevenLabsKey = findViewById<Button>(R.id.btnSaveElevenLabsKey)
        val tvElevenLabsKeyStatus = findViewById<TextView>(R.id.tvElevenLabsKeyStatus)

        // Pre-fill if already saved
        val saved = Prefs.getApiKey(this)
        if (saved.isNotEmpty()) {
            etApiKey.setText(saved)
            tvKeyStatus.text = "✓ Key saved"
        }
        val savedEl = Prefs.getElevenLabsApiKey(this)
        if (savedEl.isNotEmpty()) {
            etElevenLabsKey.setText(savedEl)
            tvElevenLabsKeyStatus.text = "✓ Key saved"
        }

        updateGrantButton(btnGrant, tvInstr)

        findViewById<TextView>(R.id.tvVersion).text =
            "VoiceBoard ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})"
        tvUpdate  = findViewById(R.id.tvUpdateStatus)
        btnUpdate = findViewById(R.id.btnUpdate)
        btnUpdate.setOnClickListener {
            val r = latest
            if (r != null && Updater.isNewer(r)) startUpdate(r) else checkForUpdate(autoInstall = false)
        }
        DebugLog.init(this)
        findViewById<Button>(R.id.btnDebug).setOnClickListener { shareDebugReport() }
        if (intent?.getBooleanExtra(EXTRA_DEBUG, false) == true) shareDebugReport()

        checkForUpdate(autoInstall = intent?.getBooleanExtra(EXTRA_START_UPDATE, false) == true)
        handleInstallStatus(intent)

        btnGrant.setOnClickListener {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), RC_AUDIO)
            }
        }

        btnSettings.setOnClickListener {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }

        btnSaveKey.setOnClickListener {
            val key = etApiKey.text.toString().trim()
            if (key.isEmpty()) {
                tvKeyStatus.text = "Key cannot be empty"
                return@setOnClickListener
            }
            Prefs.setApiKey(this, key)
            tvKeyStatus.text = "✓ Key saved"
            Toast.makeText(this, "OpenAI key saved", Toast.LENGTH_SHORT).show()
        }

        btnSaveElevenLabsKey.setOnClickListener {
            val key = etElevenLabsKey.text.toString().trim()
            if (key.isEmpty()) {
                tvElevenLabsKeyStatus.text = "Key cannot be empty"
                return@setOnClickListener
            }
            Prefs.setElevenLabsApiKey(this, key)
            tvElevenLabsKeyStatus.text = "✓ Key saved"
            Toast.makeText(this, "ElevenLabs key saved", Toast.LENGTH_SHORT).show()
        }

        // Allow saving with the keyboard Done action
        etApiKey.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                btnSaveKey.performClick(); true
            } else false
        }
        etElevenLabsKey.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                btnSaveElevenLabsKey.performClick(); true
            } else false
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent?.getBooleanExtra(EXTRA_START_UPDATE, false) == true) checkForUpdate(autoInstall = true)
        if (intent?.getBooleanExtra(EXTRA_DEBUG, false) == true) shareDebugReport()
        handleInstallStatus(intent)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // ── Debug report ─────────────────────────────────────────────────────────

    private var debugRunning = false

    private fun shareDebugReport() {
        if (debugRunning) return
        debugRunning = true
        val btn = findViewById<Button>(R.id.btnDebug)
        val tv  = findViewById<TextView>(R.id.tvDebugStatus)
        btn.isEnabled = false
        tv.text = "Running network test… (up to a minute)"
        scope.launch {
            val report = withContext(Dispatchers.IO) {
                val diag = runCatching { Diagnostics.run(this@PermissionActivity) }
                    .getOrElse { "diagnostics crashed: $it" }
                val log = DebugLog.read().takeLast(60_000)
                "=== VoiceBoard debug report ===\n\n$diag\n=== Recent log ===\n${log.ifEmpty { "(empty)" }}"
            }
            debugRunning = false
            btn.isEnabled = true
            tv.text = "Report ready (${report.length / 1024} KB) — share it with Suslik"
            val clip = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            runCatching { clip.setPrimaryClip(android.content.ClipData.newPlainText("VoiceBoard debug", report.take(90_000))) }
            val f = java.io.File(cacheDir, "voiceboard-debug.txt").apply { writeText(report) }
            val send = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, "VoiceBoard debug report")
                .putExtra(Intent.EXTRA_TEXT, report.take(90_000))
            startActivity(Intent.createChooser(send, "Share debug report"))
            DebugLog.log("debug", "report shared, ${f.length()} B")
        }
    }

    // ── Self-update ──────────────────────────────────────────────────────────

    private fun checkForUpdate(autoInstall: Boolean) {
        if (updating) return
        tvUpdate.text = "Checking for updates…"
        btnUpdate.isEnabled = false
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { Updater.fetchLatest() } }
            btnUpdate.isEnabled = true
            result.onSuccess { r ->
                latest = r
                Updater.rememberCheck(this@PermissionActivity, r.build)
                if (Updater.isNewer(r)) {
                    tvUpdate.text = "New version: build ${r.build}" +
                        (if (r.summary.isNotEmpty()) "\n${r.summary}" else "")
                    btnUpdate.text = "⬆  Install update"
                    if (autoInstall) startUpdate(r)
                } else {
                    tvUpdate.text = "✓ Up to date"
                    btnUpdate.text = "Check for updates"
                }
            }.onFailure {
                tvUpdate.text = "Couldn't check: ${it.message}"
                btnUpdate.text = "Check for updates"
            }
        }
    }

    private fun startUpdate(r: Updater.Release) {
        if (updating) return
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            tvUpdate.text = "Allow VoiceBoard to install updates, then come back and tap Install."
            startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
            )
            return
        }
        updating = true
        btnUpdate.isEnabled = false
        tvUpdate.text = "Downloading build ${r.build}…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val apk = Updater.download(this@PermissionActivity, r) { pct ->
                        runOnUiThread { tvUpdate.text = "Downloading build ${r.build}… $pct%" }
                    }
                    Updater.install(this@PermissionActivity, apk)
                }
            }
            result.onSuccess { tvUpdate.text = "Installing build ${r.build}…" }
                .onFailure { tvUpdate.text = "Update failed: ${it.message}" }
            updating = false
            btnUpdate.isEnabled = true
        }
    }

    private fun handleInstallStatus(intent: Intent?) {
        if (intent?.action != Updater.ACTION_INSTALL_STATUS) return
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) startActivity(confirm)
            }
            PackageInstaller.STATUS_SUCCESS -> tvUpdate.text = "✓ Updated"
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "status $status"
                tvUpdate.text = "Update not installed: $msg"
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateGrantButton(
            findViewById(R.id.btnGrant),
            findViewById(R.id.tvInstructions)
        )
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == RC_AUDIO) {
            updateGrantButton(
                findViewById(R.id.btnGrant),
                findViewById(R.id.tvInstructions)
            )
        }
    }

    private fun updateGrantButton(btn: Button, tv: TextView) {
        val granted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        if (granted) {
            btn.text = "✓ Microphone granted"
            btn.isEnabled = false
            tv.text = "All set! Enable VoiceBoard below, then enter your API key."
        } else {
            btn.text = "Grant Microphone Permission"
            btn.isEnabled = true
            tv.text = "Step 1: grant microphone access.\nStep 2: enable VoiceBoard in Settings.\nStep 3: paste your OpenAI key below."
        }
    }

    companion object {
        const val EXTRA_START_UPDATE = "start_update"
        const val EXTRA_DEBUG = "debug_report"
    }
}
