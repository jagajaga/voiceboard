package ai.voiceboard

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Self-update from GitHub Releases. Every push to main builds the APK in CI and republishes
 * the "latest" release with notes "Build <run number> · Built from <sha> <subject>".
 * The run number is also the APK's versionCode, so "newer" = higher build number.
 */
object Updater {

    private const val RELEASE_API = "https://api.github.com/repos/jagajaga/voiceboard/releases/tags/latest"
    const val ACTION_INSTALL_STATUS = "ai.voiceboard.INSTALL_STATUS"
    private const val CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L

    data class Release(val build: Int, val summary: String, val apkUrl: String, val sizeBytes: Long)

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    val currentBuild: Int get() = BuildConfig.VERSION_CODE

    @Throws(IOException::class)
    fun fetchLatest(): Release {
        val request = Request.Builder()
            .url(RELEASE_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "VoiceBoard/${BuildConfig.VERSION_NAME}")
            .build()
        client.newCall(request).execute().use { response ->
            val json = ApiResponse.json(response, "GitHub")
            val body = json.optString("body")
            val build = Regex("Build (\\d+)").find(body)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val summary = Regex("Built from \\S+ (.*)").find(body)?.groupValues?.get(1)?.trim().orEmpty()
            val assets = json.optJSONArray("assets") ?: throw IOException("GitHub: release has no APK")
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name").endsWith(".apk")) {
                    return Release(build, summary, a.optString("browser_download_url"), a.optLong("size"))
                }
            }
            throw IOException("GitHub: release has no APK")
        }
    }

    fun isNewer(r: Release) = r.build > currentBuild

    // ── Throttled background check (used by the keyboard) ─────────────────────

    fun dueForCheck(ctx: Context): Boolean =
        System.currentTimeMillis() - prefs(ctx).getLong("update_last_check", 0) > CHECK_INTERVAL_MS

    fun rememberCheck(ctx: Context, latestBuild: Int) =
        prefs(ctx).edit()
            .putLong("update_last_check", System.currentTimeMillis())
            .putInt("update_latest_build", latestBuild)
            .apply()

    /** Last known newer build, or 0. */
    fun knownNewerBuild(ctx: Context): Int =
        prefs(ctx).getInt("update_latest_build", 0).takeIf { it > currentBuild } ?: 0

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("voiceboard_update", Context.MODE_PRIVATE)

    // ── Download + install ───────────────────────────────────────────────────

    @Throws(IOException::class)
    fun download(ctx: Context, r: Release, onProgress: (Int) -> Unit): File {
        val dir = File(ctx.cacheDir, "update").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "voiceboard-${r.build}.apk")
        val request = Request.Builder().url(r.apkUrl).header("User-Agent", "VoiceBoard").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Download failed: HTTP ${response.code}")
            val body = response.body ?: throw IOException("Download failed: empty answer")
            val total = body.contentLength().takeIf { it > 0 } ?: r.sizeBytes
            body.byteStream().use { input ->
                out.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastPct = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt()
                            if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                        }
                    }
                }
            }
        }
        if (out.length() < 100_000) throw IOException("Download failed: file too small")
        return out
    }

    /**
     * Hand the APK to the system installer. Android then asks for confirmation; the result
     * comes back to [PermissionActivity] as an intent with [ACTION_INSTALL_STATUS].
     */
    @Throws(IOException::class)
    fun install(ctx: Context, apk: File) {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(ctx.packageName)
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val intent = Intent(ctx, PermissionActivity::class.java)
                .setAction(ACTION_INSTALL_STATUS)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pending = PendingIntent.getActivity(ctx, sessionId, intent, flags)
            session.commit(pending.intentSender)
        }
    }
}
