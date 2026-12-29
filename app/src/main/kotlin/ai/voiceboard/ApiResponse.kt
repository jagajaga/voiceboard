package ai.voiceboard

import okhttp3.Response
import org.json.JSONObject
import java.io.IOException

/** Shared response checks for the speech/chat APIs. */
object ApiResponse {

    /**
     * Read [response] as a JSON object. Fails with a short, human-readable message when the
     * server (or something in between: hotel/airport Wi-Fi login page, VPN, region block, proxy)
     * answered with an HTML page or anything else that is not the API's JSON.
     */
    @Throws(IOException::class)
    fun json(response: Response, service: String): JSONObject {
        val body = response.body?.string().orEmpty()
        val trimmed = body.trimStart()
        val looksJson = trimmed.startsWith("{")
        if (!looksJson) {
            val finalHost = response.request.url.host
            val title = htmlTitle(body)
            val what = if (trimmed.startsWith("<")) "a web page" + (title?.let { " («$it»)" } ?: "") else "an unexpected answer"
            throw IOException(
                "$service unreachable: got $what instead of the API (HTTP ${response.code}, $finalHost). " +
                "Wi-Fi login page, VPN or region block? Try another network."
            )
        }
        if (!response.isSuccessful) {
            throw IOException("$service error ${response.code}: ${errorMessage(trimmed)}")
        }
        return try {
            JSONObject(trimmed)
        } catch (e: Exception) {
            throw IOException("$service: broken JSON answer (${short(trimmed)})")
        }
    }

    private fun errorMessage(json: String): String = try {
        val o = JSONObject(json)
        val detail = o.opt("detail") ?: o.opt("error")
        when (detail) {
            is JSONObject -> detail.optString("message").ifEmpty { detail.toString() }
            is String -> detail
            else -> json
        }.let(::short)
    } catch (_: Exception) { short(json) }

    private fun htmlTitle(html: String): String? =
        Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(html)?.groupValues?.get(1)?.trim()?.replace(Regex("\\s+"), " ")?.take(60)?.ifEmpty { null }

    fun short(s: String, max: Int = 160): String = if (s.length <= max) s else s.take(max) + "…"
}
