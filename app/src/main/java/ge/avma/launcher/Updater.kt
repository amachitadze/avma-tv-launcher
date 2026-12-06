package ge.avma.launcher

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Checks GitHub Releases for a newer APK and installs it through the system installer. */
object Updater {

    const val REPO = "amachitadze/avma-tv-launcher"
    const val ACTION_RESULT = "ge.avma.launcher.INSTALL_RESULT"

    data class Info(val version: String, val apkUrl: String)

    @Volatile
    var available: Info? = null

    @Volatile
    var lastCheck = 0L

    fun currentVersion(ctx: Context): String =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"

    /** Developer hook: put a URL into <external files>/update_api.txt to test against another server. */
    private fun apiUrl(ctx: Context): String {
        val f = File(ctx.getExternalFilesDir(null), "update_api.txt")
        if (f.exists()) return f.readText().trim()
        return "https://api.github.com/repos/$REPO/releases/latest"
    }

    private fun parts(v: String): List<Int> =
        v.trim().removePrefix("v").removePrefix("V").split('.', '-', '+')
            .map { it.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: 0 }

    fun isNewer(candidate: String, current: String): Boolean {
        val a = parts(candidate)
        val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** Blocking. Returns the newer release, or null when up to date / no release yet. Throws on network errors. */
    fun check(ctx: Context): Info? {
        lastCheck = System.currentTimeMillis()
        val conn = (URL(apiUrl(ctx)).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000
            readTimeout = 10000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "AVMA-Launcher")
        }
        try {
            if (conn.responseCode == 404) {
                available = null
                return null
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val j = JSONObject(body)
            val tag = j.optString("tag_name")
            val assets = j.optJSONArray("assets")
            var apk: String? = null
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    if (a.optString("name").endsWith(".apk")) {
                        apk = a.optString("browser_download_url")
                        break
                    }
                }
            }
            val info = if (apk != null && tag.isNotEmpty() && isNewer(tag, currentVersion(ctx))) Info(tag.removePrefix("v"), apk) else null
            available = info
            return info
        } finally {
            conn.disconnect()
        }
    }

    /** Blocking. Streams the APK straight into a PackageInstaller session and commits it. */
    fun install(ctx: Context, info: Info) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(ctx.packageName)
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pi.createSession(params)
        val session = pi.openSession(id)
        try {
            val conn = URL(info.apkUrl).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 30000
            conn.setRequestProperty("User-Agent", "AVMA-Launcher")
            val size = conn.contentLengthLong
            session.openWrite("avma.apk", 0, size).use { out ->
                conn.inputStream.use { it.copyTo(out) }
                session.fsync(out)
            }
            conn.disconnect()
            val intent = Intent(ctx, InstallReceiver::class.java).setAction(ACTION_RESULT)
            val pending = PendingIntent.getBroadcast(ctx, id, intent, PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            session.commit(pending.intentSender)
        } catch (e: Exception) {
            session.abandon()
            throw e
        } finally {
            session.close()
        }
    }
}

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    i.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (confirm != null) c.startActivity(confirm)
            }
            PackageInstaller.STATUS_SUCCESS -> {}
            else -> Toast.makeText(
                c,
                "განახლება ვერ დაყენდა: " + (i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""),
                Toast.LENGTH_LONG,
            ).show()
        }
    }
}
