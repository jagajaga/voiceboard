package ai.voiceboard

import android.content.Context
import java.io.File
import java.io.IOException

/**
 * Speech-to-text with fallback: ElevenLabs Scribe v2 first; if that fails for any reason
 * (bad network answer, outage, quota) and an OpenAI key is set, OpenAI gpt-4o-transcribe.
 */
object Transcriber {

    data class Result(val text: String, val viaFallback: Boolean)

    @Throws(IOException::class)
    fun transcribe(ctx: Context, file: File): Result {
        DebugLog.init(ctx)
        val elKey = Prefs.getElevenLabsApiKey(ctx)
        val oaKey = Prefs.getApiKey(ctx)
        var primaryError: Exception? = null

        if (elKey.isNotEmpty()) {
            val t0 = System.currentTimeMillis()
            try {
                val text = ElevenLabsApi.transcribe(file, elKey, Prefs.getModel(ctx))
                DebugLog.log("STT", "ElevenLabs ok in ${System.currentTimeMillis() - t0} ms, audio ${file.length()} B, ${text.length} chars")
                return Result(text, false)
            } catch (e: Exception) {
                DebugLog.log("STT", "ElevenLabs FAILED in ${System.currentTimeMillis() - t0} ms, audio ${file.length()} B: ${e.javaClass.name}: ${e.message}")
                primaryError = e
            }
        }
        if (oaKey.isNotEmpty()) {
            val t0 = System.currentTimeMillis()
            try {
                val text = WhisperApi.transcribe(file, oaKey)
                DebugLog.log("STT", "OpenAI ok in ${System.currentTimeMillis() - t0} ms, ${text.length} chars")
                return Result(text, primaryError != null)
            } catch (e: Exception) {
                DebugLog.log("STT", "OpenAI FAILED in ${System.currentTimeMillis() - t0} ms: ${e.javaClass.name}: ${e.message}")
                val first = primaryError?.message?.let { "$it\n" } ?: ""
                throw IOException(first + (e.message ?: e.toString()))
            }
        }
        throw IOException(primaryError?.message ?: "No API key — open the VoiceBoard app to set one")
    }
}
