package ai.voiceboard

import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.io.IOException

/** OpenAI speech-to-text — used as a fallback when ElevenLabs is unreachable. */
object WhisperApi {

    const val DEFAULT_MODEL = "gpt-4o-transcribe"

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(90, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    @Throws(IOException::class)
    fun transcribe(audioFile: File, apiKey: String, model: String = DEFAULT_MODEL): String {
        val mime = if (audioFile.extension.equals("wav", ignoreCase = true)) "audio/wav" else "audio/m4a"
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", audioFile.name, audioFile.asRequestBody(mime.toMediaType()))
            .addFormDataPart("model", model)
            .build()

        val request = Request.Builder()
            .url("https://api.openai.com/v1/audio/transcriptions")
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "application/json")
            .post(body)
            .build()

        client.newCall(request).execute().use { response ->
            val json = ApiResponse.json(response, "OpenAI")
            if (!json.has("text")) throw IOException("OpenAI: no text in answer (${ApiResponse.short(json.toString())})")
            return json.optString("text").trim()
        }
    }
}
