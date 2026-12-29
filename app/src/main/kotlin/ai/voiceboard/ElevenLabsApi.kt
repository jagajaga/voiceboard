package ai.voiceboard

import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.io.IOException

/**
 * ElevenLabs Speech-to-Text client — Scribe v2.
 * https://elevenlabs.io/docs/api-reference/speech-to-text/convert
 */
object ElevenLabsApi {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(90, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    @Throws(IOException::class)
    fun transcribe(audioFile: File, apiKey: String, modelId: String): String {
        val mime = if (audioFile.extension.equals("wav", ignoreCase = true)) "audio/wav" else "audio/m4a"
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", audioFile.name, audioFile.asRequestBody(mime.toMediaType()))
            .addFormDataPart("model_id", modelId)
            .build()

        val request = Request.Builder()
            .url("https://api.elevenlabs.io/v1/speech-to-text")
            .header("xi-api-key", apiKey)
            .header("Accept", "application/json")
            .post(body)
            .build()

        client.newCall(request).execute().use { response ->
            val json = ApiResponse.json(response, "ElevenLabs")
            if (!json.has("text")) throw IOException("ElevenLabs: no text in answer (${ApiResponse.short(json.toString())})")
            return json.optString("text").trim()
        }
    }
}
