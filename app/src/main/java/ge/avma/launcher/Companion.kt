package ge.avma.launcher

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Offers the companion app (AvMa TV Browser) and installs it from its GitHub release.
 * The APK is used only if it has the expected package name, the pinned signing certificate and,
 * when GitHub publishes one, a matching SHA-256.
 */
object Companion {
    const val PKG = "com.example.tvbrowser"
    private const val REPO = "amachitadze/avma-tv-browser"
    private const val CERT = "2b7c68125dbc0dc8fe4d4ff3605663377a26fe5fb499be6625af061221dffc9a"
    private const val UA = "AVMA-Launcher"
    private const val PREFS = "companion"

    fun installed(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(PKG, 0); true
    } catch (e: Exception) { false }

    fun dismissed(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("dismissed", false)
    fun dismiss(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("dismissed", true).apply()

    /** True when the offer should be shown. */
    fun offer(ctx: Context) = !installed(ctx) && !dismissed(ctx)

    private class Rel(val url: String, val sha256: String?)

    private fun latest(): Rel {
        val c = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15000
            c.readTimeout = 20000
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.setRequestProperty("User-Agent", UA)
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            val assets = JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optJSONArray("assets")
                ?: throw IOException("no assets")
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val url = a.optString("browser_download_url")
                if (a.optString("name").endsWith(".apk", true) && url.startsWith("https://github.com/$REPO/releases/download/")) {
                    val d = a.optString("digest")
                    return Rel(url, if (d.startsWith("sha256:")) d.substring(7).lowercase() else null)
                }
            }
            throw IOException("no apk")
        } finally {
            c.disconnect()
        }
    }

    private fun download(rel: Rel, dest: File, onPercent: (Int) -> Unit): Boolean {
        val c = URL(rel.url).openConnection() as HttpURLConnection
        try {
            c.instanceFollowRedirects = true
            c.connectTimeout = 15000
            c.readTimeout = 30000
            c.setRequestProperty("User-Agent", UA)
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            val total = c.contentLengthLong
            val md = MessageDigest.getInstance("SHA-256")
            var done = 0L
            var shown = -1
            c.inputStream.use { inp ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        md.update(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val p = (done * 100 / total).toInt().coerceIn(0, 100)
                            if (p / 10 != shown / 10) { shown = p; onPercent(p) }
                        }
                    }
                }
            }
            val hex = md.digest().joinToString("") { "%02x".format(it) }
            return rel.sha256 == null || rel.sha256 == hex
        } finally {
            c.disconnect()
        }
    }

    @Suppress("DEPRECATION")
    private fun trusted(ctx: Context, apk: File): Boolean = try {
        val flags = if (Build.VERSION.SDK_INT >= 28) (PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES) else PackageManager.GET_SIGNATURES
        val p: PackageInfo = ctx.packageManager.getPackageArchiveInfo(apk.path, flags) ?: throw IOException("bad apk")
        val sigs = (if (Build.VERSION.SDK_INT >= 28) p.signingInfo?.apkContentsSigners else null) ?: p.signatures
        val certs = sigs?.map { s -> MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) } }?.toSet()
        p.packageName == PKG && certs == setOf(CERT)
    } catch (e: Exception) {
        false
    }

    /** Blocking. Returns false when the downloaded file is not the genuine browser APK. */
    fun install(ctx: Context, onPercent: (Int) -> Unit): Boolean {
        val f = File(ctx.cacheDir, "browser.apk")
        try {
            val rel = latest()
            if (!download(rel, f, onPercent) || !trusted(ctx, f)) return false
            val pi = ctx.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(PKG)
            val id = pi.createSession(params)
            val session = pi.openSession(id)
            try {
                session.openWrite("browser.apk", 0, f.length()).use { out ->
                    f.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val intent = Intent(ctx, InstallReceiver::class.java).setAction(Updater.ACTION_RESULT)
                val pending = PendingIntent.getBroadcast(ctx, id, intent, PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                session.commit(pending.intentSender)
            } catch (e: Exception) {
                session.abandon()
                throw e
            } finally {
                session.close()
            }
            return true
        } finally {
            f.delete()
        }
    }
}
