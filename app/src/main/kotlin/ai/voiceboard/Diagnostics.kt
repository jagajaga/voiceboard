package ai.voiceboard

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/** Network test for the debug report: what the phone's network does to the APIs. */
object Diagnostics {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    fun run(ctx: Context): String {
        val sb = StringBuilder()
        sb.append("VoiceBoard ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})\n")
        sb.append("Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}\n")
        sb.append("keys set: elevenlabs=${Prefs.hasElevenLabsApiKey(ctx)} openai=${Prefs.hasApiKey(ctx)}\n\n")
        sb.append(network(ctx)).append("\n")
        for (host in listOf("api.elevenlabs.io", "api.openai.com")) {
            sb.append("DNS $host: ")
            sb.append(runCatching { InetAddress.getAllByName(host).joinToString { it.hostAddress ?: "?" } }
                .getOrElse { "FAILED ${it.javaClass.simpleName}: ${it.message}" }).append("\n")
        }
        sb.append("\n")
        sttProbe(ctx, sb)
        // Without a key each API answers with a JSON error (401/404). An HTML page = the network.
        probe(sb, "ElevenLabs (with your key)", "https://api.elevenlabs.io/v1/user/subscription",
            "xi-api-key" to Prefs.getElevenLabsApiKey(ctx))
        probe(sb, "ElevenLabs (no key)", "https://api.elevenlabs.io/v1/models", null)
        probe(sb, "OpenAI (no key)", "https://api.openai.com/v1/models", null)
        probe(sb, "Cloudflare trace (your public IP/country)", "https://www.cloudflare.com/cdn-cgi/trace", null)
        return sb.toString()
    }

    private fun probe(sb: StringBuilder, label: String, url: String, header: Pair<String, String>?) {
        sb.append("── $label\n")
        val started = System.currentTimeMillis()
        try {
            val rb = Request.Builder().url(url).header("Accept", "application/json")
            if (header != null && header.second.isNotEmpty()) { rb.header(header.first, header.second) }
            client.newCall(rb.build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                sb.append("time: ${System.currentTimeMillis() - started} ms\n")
                if (label.startsWith("ElevenLabs (with")) {
                    // Don't dump account details; status + whether it is JSON is enough.
                    sb.append("${resp.code}, ${if (body.trimStart().startsWith("{")) "JSON" else "NOT JSON"}\n")
                    if (!body.trimStart().startsWith("{")) { sb.append(ApiResponse.describe(resp, body)) }
                } else {
                    sb.append(ApiResponse.describe(resp, body.take(2000)))
                }
                Unit
            }
        } catch (e: Exception) {
            sb.append("FAILED after ${System.currentTimeMillis() - started} ms: ${e.javaClass.name}: ${e.message}\n")
        }
        sb.append("\n")
    }

    /** The exact request that fails in the keyboard: upload 1 s of silence to Scribe. */
    private fun sttProbe(ctx: Context, sb: StringBuilder) {
        sb.append("── ElevenLabs speech-to-text upload (1 s silence, your key)\n")
        val key = Prefs.getElevenLabsApiKey(ctx)
        if (key.isEmpty()) { sb.append("skipped: no key\n\n"); return }
        val wav = java.io.File(ctx.cacheDir, "diag_silence.wav")
        writeSilentWav(wav, 16_000)
        val t0 = System.currentTimeMillis()
        try {
            val text = ElevenLabsApi.transcribe(wav, key, Prefs.getModel(ctx))
            sb.append("OK in ${System.currentTimeMillis() - t0} ms, text=\"${text.take(40)}\"\n")
        } catch (e: Exception) {
            sb.append("FAILED in ${System.currentTimeMillis() - t0} ms: ${e.javaClass.name}: ${e.message}\n(full response in the log below)\n")
        } finally { wav.delete() }
        sb.append("\n")
    }

    private fun writeSilentWav(f: java.io.File, rate: Int) {
        val dataLen = rate * 2
        val b = java.nio.ByteBuffer.allocate(44 + dataLen).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + dataLen).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(dataLen)
        f.writeBytes(b.array())
    }

    private fun network(ctx: Context): String {
        val sb = StringBuilder("Network:\n")
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val active = cm.activeNetwork
            @Suppress("DEPRECATION")
            for (n in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                val lp = cm.getLinkProperties(n)
                val t = mutableListOf<String>()
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) t += "wifi"
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) t += "cellular"
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) t += "VPN"
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) t += "ethernet"
                val f = mutableListOf<String>()
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) f += "validated"
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) f += "CAPTIVE-PORTAL"
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) f += "via-vpn"
                sb.append("  ${if (n == active) "*" else " "} ${t.joinToString("+")} [${f.joinToString(",")}]")
                if (lp != null) {
                    sb.append(" iface=${lp.interfaceName} dns=${lp.dnsServers.joinToString { it.hostAddress ?: "?" }}")
                    if (Build.VERSION.SDK_INT >= 28) sb.append(" privateDns=${lp.isPrivateDnsActive}/${lp.privateDnsServerName}")
                    lp.httpProxy?.let { sb.append(" proxy=${it.host}:${it.port}") }
                }
                sb.append("\n")
            }
        } catch (e: Exception) {
            sb.append("  (failed: ${e.message})\n")
        }
        System.getProperty("http.proxyHost")?.let { sb.append("  system proxy: $it:${System.getProperty("http.proxyPort")}\n") }
        return sb.toString()
    }
}
