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
        val elKey = Prefs.getElevenLabsApiKey(ctx)
        val oaKey = Prefs.getApiKey(ctx)
        var primaryError: Exception? = null

        if (elKey.isNotEmpty()) {
            try {
                return Result(ElevenLabsApi.transcribe(file, elKey, Prefs.getModel(ctx)), false)
            } catch (e: Exception) {
                primaryError = e
            }
        }
        if (oaKey.isNotEmpty()) {
            try {
                return Result(WhisperApi.transcribe(file, oaKey), primaryError != null)
            } catch (e: Exception) {
                val first = primaryError?.message?.let { "$it\n" } ?: ""
                throw IOException(first + (e.message ?: e.toString()))
            }
        }
        throw IOException(primaryError?.message ?: "No API key — open the VoiceBoard app to set one")
    }
}
