package ge.avma.launcher

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * Always-on little web server (port 8080). The web remote page is public, but every /api call
 * needs the secret key that is stored in the QR code shown on the TV.
 */
class RemoteServer(private val ctx: Context) {

    private val prefs = ctx.getSharedPreferences("launcher", Context.MODE_PRIVATE)
    private var server: ServerSocket? = null

    @Volatile
    var port: Int = 8080
        private set

    val token: String
        get() {
            prefs.getString("token", null)?.let { return it }
            val chars = "abcdefghjkmnpqrstuvwxyz23456789"
            val r = SecureRandom()
            val t = (1..10).map { chars[r.nextInt(chars.length)] }.joinToString("")
            prefs.edit().putString("token", t).apply()
            return t
        }

    fun start() {
        if (server != null) return
        for (p in 8080..8090) {
            try {
                server = ServerSocket(p)
                port = p
                break
            } catch (_: Exception) {
            }
        }
        val s = server ?: return
        while (!s.isClosed) {
            try {
                val c = s.accept()
                thread(isDaemon = true) { handle(c) }
            } catch (_: Exception) {
                break
            }
        }
    }

    // ---------- HTTP plumbing ----------

    private fun readLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
            if (sb.length > 8192) return null
        }
    }

    private fun send(c: Socket, code: String, type: String, body: ByteArray) {
        val head = "HTTP/1.1 $code\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        c.getOutputStream().apply {
            write(head.toByteArray())
            write(body)
            flush()
        }
    }

    private fun text(c: Socket, code: String, msg: String) = send(c, code, "text/plain; charset=utf-8", msg.toByteArray())

    private fun readBody(inp: InputStream, len: Int): ByteArray {
        val out = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = inp.read(out, off, len - off)
            if (n < 0) break
            off += n
        }
        return out
    }

    private fun handle(c: Socket) {
        c.use {
            try {
                c.soTimeout = 20000
                val inp = BufferedInputStream(c.getInputStream())
                val req = readLine(inp) ?: return
                val parts = req.split(' ')
                if (parts.size < 2) return
                val method = parts[0]
                val target = parts[1]
                val path = target.substringBefore('?')
                val query = HashMap<String, String>()
                target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.forEach {
                    val k = it.substringBefore('=')
                    val v = it.substringAfter('=', "")
                    query[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
                }
                val headers = HashMap<String, String>()
                while (true) {
                    val l = readLine(inp) ?: break
                    if (l.isEmpty()) break
                    val i = l.indexOf(':')
                    if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
                }
                val len = headers["content-length"]?.toLongOrNull() ?: 0L

                if (method == "GET" && path == "/") {
                    send(c, "200 OK", "text/html; charset=utf-8", ctx.assets.open("remote.html").readBytes())
                    return
                }
                if (method == "GET" && path == "/manifest.json") {
                    val m = JSONObject()
                        .put("name", "AVMA პულტი").put("short_name", "AVMA")
                        .put("start_url", "/").put("display", "standalone")
                        .put("background_color", "#0E0D2B").put("theme_color", "#0E0D2B")
                    send(c, "200 OK", "application/manifest+json; charset=utf-8", m.toString().toByteArray())
                    return
                }
                if (!path.startsWith("/api/")) {
                    text(c, "404 Not Found", "not found")
                    return
                }
                val key = headers["x-k"] ?: query["k"]
                if (key != token) {
                    text(c, "401 Unauthorized", "გასაღები არასწორია: დაასკანე QR თავიდან")
                    return
                }
                route(c, inp, path, query, len)
            } catch (_: Exception) {
            }
        }
    }

    private fun route(c: Socket, inp: InputStream, path: String, q: Map<String, String>, len: Long) {
        val svc = RemoteService.instance
        fun needSvc(): RemoteService? {
            if (svc == null) text(c, "503 Service Unavailable", "პულტის სერვისი გამორთულია: ტელევიზორზე ჩართე AVMA Launcher სპეციალურ შესაძლებლობებში")
            return svc
        }
        when (path) {
            "/api/key" -> {
                val s = needSvc() ?: return
                if (s.key(q["name"] ?: "")) text(c, "200 OK", "ok") else text(c, "400 Bad Request", "ვერ შესრულდა")
            }
            "/api/move" -> {
                val s = needSvc() ?: return
                s.moveBy(q["dx"]?.toFloatOrNull() ?: 0f, q["dy"]?.toFloatOrNull() ?: 0f)
                text(c, "200 OK", "ok")
            }
            "/api/click" -> {
                val s = needSvc() ?: return
                s.click(q["long"] == "1")
                text(c, "200 OK", "ok")
            }
            "/api/scroll" -> {
                val s = needSvc() ?: return
                s.scroll(q["dy"]?.toFloatOrNull() ?: 0f)
                text(c, "200 OK", "ok")
            }
            "/api/text" -> {
                val s = needSvc() ?: return
                val body = if (len in 1..4096) String(readBody(inp, len.toInt()), Charsets.UTF_8) else ""
                if (s.text(q["op"] ?: "append", body)) text(c, "200 OK", "ok")
                else text(c, "409 Conflict", "ტექსტის ველი არ არის არჩეული")
            }
            "/api/apps" -> {
                val pm = ctx.packageManager
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
                val arr = JSONArray()
                pm.queryIntentActivities(intent, 0)
                    .filter { it.activityInfo.packageName != ctx.packageName }
                    .distinctBy { it.activityInfo.packageName }
                    .sortedBy { it.loadLabel(pm).toString().lowercase() }
                    .forEach {
                        arr.put(JSONObject().put("pkg", it.activityInfo.packageName).put("label", it.loadLabel(pm).toString()))
                    }
                send(c, "200 OK", "application/json; charset=utf-8", arr.toString().toByteArray())
            }
            "/api/version" -> {
                send(c, "200 OK", "application/json; charset=utf-8", JSONObject().put("version", Updater.currentVersion(ctx)).toString().toByteArray())
            }
            "/api/update" -> {
                val cur = Updater.currentVersion(ctx)
                val info = try {
                    Updater.check(ctx)
                } catch (e: Exception) {
                    text(c, "502 Bad Gateway", "GitHub-ს ვერ დავუკავშირდი")
                    return
                }
                if (info == null) {
                    text(c, "200 OK", "უახლესი ვერსიაა ($cur)")
                } else {
                    thread(isDaemon = true) { try { Updater.install(ctx, info) } catch (_: Exception) {} }
                    text(c, "200 OK", "ვერსია ${info.version} იტვირთება: დაადასტურე დაყენება ტელევიზორზე")
                }
            }
            "/api/launch" -> {
                val pkg = q["pkg"] ?: ""
                val li = ctx.packageManager.getLeanbackLaunchIntentForPackage(pkg)
                if (li == null) {
                    text(c, "404 Not Found", "აპი ვერ მოიძებნა")
                } else {
                    li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    (svc ?: ctx).startActivity(li)
                    text(c, "200 OK", "ok")
                }
            }
            "/api/msg" -> {
                val s = needSvc() ?: return
                val body = if (len in 1..2000) String(readBody(inp, len.toInt()), Charsets.UTF_8).trim() else ""
                if (body.isEmpty()) { text(c, "400 Bad Request", "შეტყობინება ცარიელია"); return }
                s.showMessage(body.take(200))
                text(c, "200 OK", "ok")
            }
            "/api/cities" -> {
                val arr = JSONArray()
                for (i in 0..1) { val c = City.load(ctx, i); arr.put(JSONObject().put("name", c.name).put("tz", c.tz)) }
                send(c, "200 OK", "application/json; charset=utf-8", arr.toString().toByteArray())
            }
            "/api/city/search" -> {
                val r = try { City.search(q["q"] ?: "") } catch (e: Exception) {
                    text(c, "502 Bad Gateway", "ძებნა ვერ მოხერხდა: ტელევიზორს ინტერნეტი არ აქვს?")
                    return
                }
                send(c, "200 OK", "application/json; charset=utf-8", r.toString().toByteArray())
            }
            "/api/city/set" -> {
                val slot = q["slot"]?.toIntOrNull()
                val lat = q["lat"]?.toDoubleOrNull()
                val lon = q["lon"]?.toDoubleOrNull()
                val tz = q["tz"] ?: ""
                val name = (q["name"] ?: "").trim()
                if (slot == null || slot !in 0..1 || lat == null || lon == null || lat !in -90.0..90.0 || lon !in -180.0..180.0 ||
                    !City.validTz(tz) || name.isEmpty() || name.length > 40) {
                    text(c, "400 Bad Request", "არასწორი მონაცემები")
                    return
                }
                City.save(ctx, slot, City(name, lat, lon, tz))
                Bus.onCities?.invoke()
                text(c, "200 OK", "ok")
            }
            "/api/cities/reset" -> {
                prefs.edit().remove("city0").remove("city1").apply()
                Bus.onCities?.invoke()
                text(c, "200 OK", "ok")
            }
            "/api/bg" -> {
                prefs.edit().putString("bg", (q["i"]?.toIntOrNull() ?: 0).toString()).apply()
                Bus.onChange?.invoke()
                text(c, "200 OK", "ok")
            }
            "/api/upload" -> {
                if (len <= 0 || len > MAX_BYTES) {
                    text(c, "413 Payload Too Large", "ფაილი ძალიან დიდია (მაქს. 25 MB)")
                    return
                }
                val tmp = File(ctx.filesDir, "bg.tmp")
                var ok = true
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var left = len
                    while (left > 0) {
                        val n = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (n < 0) {
                            ok = false
                            break
                        }
                        out.write(buf, 0, n)
                        left -= n
                    }
                }
                if (!ok) {
                    tmp.delete()
                    return
                }
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(tmp.path, o)
                if (o.outWidth <= 0) {
                    tmp.delete()
                    text(c, "400 Bad Request", "ეს სურათი არ არის")
                    return
                }
                val dst = File(ctx.filesDir, "bg.img")
                dst.delete()
                tmp.renameTo(dst)
                prefs.edit().putString("bg", "custom").apply()
                Bus.onChange?.invoke()
                text(c, "200 OK", "ok")
            }
            else -> text(c, "404 Not Found", "not found")
        }
    }

    companion object {
        private const val MAX_BYTES = 25L * 1024 * 1024
    }
}
