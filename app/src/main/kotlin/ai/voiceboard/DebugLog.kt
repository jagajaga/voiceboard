package ai.voiceboard

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Small on-device debug log (no API keys). Shared from the Setup screen via "Debug report". */
object DebugLog {
    private const val MAX_BYTES = 120_000
    private var file: File? = null
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(ctx: Context) {
        if (file == null) file = File(ctx.applicationContext.filesDir, "debug.log")
    }

    @Synchronized
    fun log(tag: String, msg: String) {
        val f = file ?: return
        try {
            f.appendText("${fmt.format(Date())} [$tag] $msg\n")
            if (f.length() > MAX_BYTES) {
                val text = f.readText()
                f.writeText(text.takeLast(MAX_BYTES / 2))
            }
        } catch (_: Exception) {}
    }

    @Synchronized
    fun read(): String = try { file?.takeIf { it.exists() }?.readText().orEmpty() } catch (_: Exception) { "" }

    @Synchronized
    fun clear() { try { file?.delete() } catch (_: Exception) {} }
}
