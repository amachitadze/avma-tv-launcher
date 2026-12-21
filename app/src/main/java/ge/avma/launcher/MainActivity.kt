package ge.avma.launcher

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.ExifInterface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.HttpURLConnection
import java.net.NetworkInterface
import java.net.URL
import java.util.Calendar
import java.util.TimeZone
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("launcher", MODE_PRIVATE) }

    private lateinit var root: FrameLayout
    private lateinit var wallpaper: ImageView
    private lateinit var stars: View
    private lateinit var clock: TextView
    private lateinit var date: TextView
    private lateinit var weatherMain: TextView
    private lateinit var weatherKutaisi: TextView
    private lateinit var grid: GridLayout
    private lateinit var scroll: ScrollView
    private lateinit var focusedLabel: TextView

    private var wxMain = ""
    private var wxKutaisi = ""
    private var lastWeatherAt = 0L
    private var lastFocusedKey: String? = null

    private var moveId: String? = null
    private var ignoreClickUntil = 0L
    private val overlays = ArrayList<View>()
    private val overlay: View? get() = overlays.lastOrNull()
    private lateinit var kutaisiTime: TextView
    private lateinit var updatePill: TextView
    private lateinit var companionPill: TextView
    private var overlayStatus: TextView? = null

    private var cityMain = City.DEFAULTS[0]
    private var citySecond = City.DEFAULTS[1]
    private var tzMain: TimeZone = TimeZone.getTimeZone(cityMain.tz)
    private var tzKutaisi: TimeZone = TimeZone.getTimeZone(citySecond.tz)

    private fun loadCities() {
        cityMain = City.load(this, 0)
        citySecond = City.load(this, 1)
        tzMain = TimeZone.getTimeZone(cityMain.tz)
        tzKutaisi = TimeZone.getTimeZone(citySecond.tz)
    }

    private val tick = object : Runnable {
        override fun run() {
            updateClock()
            if (System.currentTimeMillis() - lastWeatherAt > 30 * 60 * 1000) loadWeather()
            val c = Calendar.getInstance()
            ui.postDelayed(this, (60 - c.get(Calendar.SECOND)) * 1000L + 50)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        root = findViewById(R.id.root)
        wallpaper = findViewById(R.id.wallpaper)
        stars = findViewById(R.id.stars)
        clock = findViewById(R.id.clock)
        date = findViewById(R.id.date)
        weatherMain = findViewById(R.id.weather_main)
        weatherKutaisi = findViewById(R.id.weather_kutaisi)
        grid = findViewById(R.id.apps_grid)
        scroll = findViewById(R.id.apps_scroll)
        focusedLabel = findViewById(R.id.focused_label)
        spacer = findViewById(R.id.spacer)
        computeCols()
        grid.columnCount = cols

        findViewById<View>(R.id.btn_settings).setOnClickListener {
            start(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        findViewById<View>(R.id.btn_notif).setOnClickListener { openNotifications() }
        findViewById<View>(R.id.btn_phone).setOnClickListener { showPhonePanel() }
        findViewById<View>(R.id.btn_tv).setOnClickListener {
            RemoteService.allowGoogleUntil = System.currentTimeMillis() + 6000
            RemoteService.stockHomeIntent(packageManager)?.let { start(it) }
        }
        kutaisiTime = findViewById(R.id.kutaisi_time)
        updatePill = findViewById(R.id.update_pill)
        updatePill.setOnClickListener { startUpdate() }
        companionPill = findViewById(R.id.companion_pill)
        companionPill.setOnClickListener { startCompanion() }
        companionPill.setOnLongClickListener {
            Companion.dismiss(this)
            showCompanionPill()
            true
        }

        applyBackground()
        applyCompact(false)
    }

    override fun onResume() {
        super.onResume()
        Bus.onChange = { ui.post { applyBackground() } }
        Bus.onCities = {
            ui.post { loadCities(); wxMain = ""; wxKutaisi = ""; lastWeatherAt = 0L; updateClock(); loadWeather() }
        }
        loadCities()
        applyBackground()
        loadApps()
        showUpdatePill()
        showCompanionPill()
        if (System.currentTimeMillis() - Updater.lastCheck > 6 * 60 * 60 * 1000L) {
            thread(isDaemon = true) {
                try {
                    Updater.check(applicationContext)
                    ui.post { showUpdatePill() }
                } catch (_: Exception) {
                    Updater.lastCheck = System.currentTimeMillis() - 5 * 60 * 60 * 1000L // retry in ~1 h
                }
            }
        }
        ui.removeCallbacks(tick)
        ui.post(tick)
    }

    override fun onPause() {
        super.onPause()
        Bus.onChange = null
        Bus.onCities = null
        ui.removeCallbacks(tick)
        while (overlays.isNotEmpty()) closeOverlay()
        endMove()
    }

    @Deprecated("Home screen")
    override fun onBackPressed() {
        when {
            overlay != null -> closeOverlay()
            moveId != null -> endMove()
            else -> Unit
        }
    }

    // ---------- clock ----------

    private val weekdays = arrayOf("კვირა", "ორშაბათი", "სამშაბათი", "ოთხშაბათი", "ხუთშაბათი", "პარასკევი", "შაბათი")
    private val months = arrayOf(
        "იანვარი", "თებერვალი", "მარტი", "აპრილი", "მაისი", "ივნისი",
        "ივლისი", "აგვისტო", "სექტემბერი", "ოქტომბერი", "ნოემბერი", "დეკემბერი",
    )

    private fun hhmm(c: Calendar) = String.format("%02d:%02d", c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))

    private fun updateClock() {
        val m = Calendar.getInstance(tzMain)
        clock.text = hhmm(m)
        date.text = "${weekdays[m.get(Calendar.DAY_OF_WEEK) - 1]}, ${m.get(Calendar.DAY_OF_MONTH)} ${months[m.get(Calendar.MONTH)]}"
        weatherMain.text = cityMain.name + if (wxMain.isNotEmpty()) "  ·  $wxMain" else ""
        val k = Calendar.getInstance(tzKutaisi)
        kutaisiTime.text = "${citySecond.name}  ${hhmm(k)}"
        weatherKutaisi.text = wxKutaisi
    }

    // ---------- weather (Open-Meteo, no key): Vitoria-Gasteiz + Kutaisi ----------

    private fun loadWeather() {
        lastWeatherAt = System.currentTimeMillis()
        thread(isDaemon = true) {
            try {
                val url = URL(
                    "https://api.open-meteo.com/v1/forecast" +
                        "?latitude=${cityMain.lat},${citySecond.lat}&longitude=${cityMain.lon},${citySecond.lon}" +
                        "&current=temperature_2m,weather_code",
                )
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val arr = JSONArray(body)
                fun fmt(i: Int): String {
                    val cur = arr.getJSONObject(i).getJSONObject("current")
                    val t = Math.round(cur.getDouble("temperature_2m"))
                    val d = describeWeather(cur.getInt("weather_code"))
                    return if (d.isEmpty()) "$t°" else "$t°  $d"
                }
                val a = fmt(0)
                val b = fmt(1)
                ui.post {
                    wxMain = a
                    wxKutaisi = b
                    updateClock()
                }
            } catch (e: Exception) {
                lastWeatherAt = System.currentTimeMillis() - 25 * 60 * 1000 // retry in ~5 min
            }
        }
    }

    private fun describeWeather(code: Int): String = when (code) {
        0 -> "მოწმენდილი"
        1, 2 -> "ნაწილობრივ ღრუბლიანი"
        3 -> "ღრუბლიანი"
        45, 48 -> "ნისლი"
        in 51..57 -> "ჟინჟღლი"
        in 61..67, in 80..82 -> "წვიმა"
        in 71..77, 85, 86 -> "თოვლი"
        in 95..99 -> "ჭექა-ქუხილი"
        else -> ""
    }

    // ---------- background ----------

    private val presets = listOf(
        intArrayOf(0xFF0E0D2B.toInt(), 0xFF26215C.toInt(), 0xFF3C3489.toInt()),
        intArrayOf(0xFF0B0B0C.toInt(), 0xFF1E1E22.toInt(), 0xFF2C2C2A.toInt()),
        intArrayOf(0xFF04201C.toInt(), 0xFF0F4E41.toInt(), 0xFF26215C.toInt()),
        intArrayOf(0xFF1B1030.toInt(), 0xFF5A2A63.toInt(), 0xFF993556.toInt()),
    )

    private fun presetDrawable(i: Int) = GradientDrawable(GradientDrawable.Orientation.TL_BR, presets[i])

    private fun applyBackground() {
        val choice = prefs.getString("bg", "0") ?: "0"
        val f = File(filesDir, "bg.img")
        if (choice == "custom" && f.exists()) {
            val bmp = decodeScaled(f)
            if (bmp != null) {
                wallpaper.background = null
                wallpaper.setImageBitmap(bmp)
                stars.visibility = View.GONE
                return
            }
        }
        val idx = (choice.toIntOrNull() ?: 0).coerceIn(0, presets.size - 1)
        wallpaper.setImageDrawable(null)
        wallpaper.background = presetDrawable(idx)
        stars.visibility = View.VISIBLE
    }

    private fun decodeScaled(f: File): Bitmap? = try {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        var s = 1
        while (o.outWidth / (s * 2) >= 1920) s *= 2
        val bmp = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = s })
        if (bmp == null) null else {
            val deg = when (ExifInterface(f.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            if (deg == 0f) bmp
            else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(deg) }, true)
        }
    } catch (e: Throwable) {
        null
    }

    private fun localIp(): String {
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                for (a in ni.inetAddresses) {
                    if (!a.isLoopbackAddress && a is Inet4Address) return a.hostAddress ?: ""
                }
            }
        } catch (_: Exception) {
        }
        return "?"
    }

    private fun qrBitmap(text: String, px: Int): Bitmap {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 2))
        val w = m.width
        val h = m.height
        val pixels = IntArray(w * h) { if (m.get(it % w, it / w)) Color.BLACK else Color.WHITE }
        val bmp = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        return Bitmap.createScaledBitmap(bmp, px, px, false)
    }

    private fun showPhonePanel() {
        if (overlay != null) return
        val srv = LauncherApp.server
        val ip = localIp()
        val url = "http://$ip:${srv.port}/?k=${srv.token}"

        val panel = FrameLayout(this).apply {
            setBackgroundColor(0xF2101018.toInt())
            isClickable = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        fun label(t: String, sp: Float, c: Int, top: Int = 0) = TextView(this).apply {
            text = t
            textSize = sp
            setTextColor(c)
            setPadding(0, dp(top), 0, 0)
        }
        col.addView(label("ტელეფონით მართვა", 28f, getColor(R.color.text_main)).apply { gravity = Gravity.CENTER })

        val mid = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(18), 0, 0)
        }
        mid.addView(ImageView(this).apply { setImageBitmap(qrBitmap(url, dp(190))) }, LinearLayout.LayoutParams(dp(190), dp(190)))
        val info = LinearLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(520), ViewGroup.LayoutParams.WRAP_CONTENT)
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), 0, 0, 0)
        }
        info.addView(label("1. დაასკანე QR კოდი ტელეფონის კამერით", 18f, getColor(R.color.text_main)))
        info.addView(label("2. გახსნილ გვერდზე ბრაუზერის მენიუში: „მთავარ ეკრანზე დამატება“", 16f, getColor(R.color.text_soft), 6))
        info.addView(label("კომპიუტერიდანაც იმავე ბმულით:", 16f, getColor(R.color.text_soft), 12))
        info.addView(label(url, 15f, getColor(R.color.text_main), 2))
        val st = label(
            if (RemoteService.instance != null) "✓ პულტი ჩართულია: Home ღილაკი, მაუსი, ისრები"
            else "⚠ პულტი გამორთულია: პარამეტრები → სპეციალური შესაძლებლობები → AVMA Launcher → ჩართვა",
            15f,
            if (RemoteService.instance != null) 0xFF97C459.toInt() else 0xFFEF9F27.toInt(),
            12,
        )
        overlayStatus = st
        info.addView(st)
        mid.addView(info)
        col.addView(mid)

        col.addView(label("ფონი", 16f, getColor(R.color.text_soft), 20).apply { gravity = Gravity.CENTER })
        val sw = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        }
        for (i in presets.indices) sw.addView(swatch(presetDrawable(i)) {
            prefs.edit().putString("bg", i.toString()).apply()
            applyBackground()
        })
        if (File(filesDir, "bg.img").exists()) {
            val bmp = decodeScaledThumb()
            if (bmp != null) sw.addView(swatch(android.graphics.drawable.BitmapDrawable(resources, bmp)) {
                prefs.edit().putString("bg", "custom").apply()
                applyBackground()
            })
        }
        col.addView(sw)
        col.addView(label("საკუთარი სურათი ტელეფონის პულტიდან ჩაიტვირთება · უკან: Back", 14f, getColor(R.color.text_soft), 14).apply { gravity = Gravity.CENTER })

        panel.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER
        })
        pushPanel(panel, sw.getChildAt(0))
    }

    private fun decodeScaledThumb(): Bitmap? = try {
        val o = BitmapFactory.Options().apply { inSampleSize = 8 }
        BitmapFactory.decodeFile(File(filesDir, "bg.img").path, o)
    } catch (e: Throwable) {
        null
    }

    private fun swatch(d: Drawable, onPick: () -> Unit): View {
        val v = FrameLayout(this)
        val lp = LinearLayout.LayoutParams(dp(128), dp(72))
        lp.marginStart = dp(10)
        lp.marginEnd = dp(10)
        v.layoutParams = lp
        v.background = d
        v.clipToOutline = true
        v.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(12).toFloat())
            }
        }
        v.foreground = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(Color.TRANSPARENT)
        }
        v.isFocusable = true
        v.isFocusableInTouchMode = true
        v.setOnFocusChangeListener { view, has ->
            (view.foreground as GradientDrawable).setStroke(if (has) dp(3) else 0, Color.WHITE)
            view.animate().scaleX(if (has) 1.08f else 1f).scaleY(if (has) 1.08f else 1f).setDuration(150).start()
        }
        v.setOnClickListener { onPick() }
        return v
    }

    // ---------- updates (GitHub Releases) ----------

    private fun showUpdatePill() {
        val u = Updater.available
        if (u == null) {
            if (RemoteService.instance == null) {
                // After an update Android may switch the accessibility service off: tell the user how to fix it.
                updatePill.text = "⚠ პულტი გამორთულია: დააჭირე OK და ჩართე AVMA Launcher"
                updatePill.visibility = View.VISIBLE
            } else {
                updatePill.visibility = View.GONE
            }
        } else {
            updatePill.text = "განახლება ${u.version}: დააჭირე OK"
            updatePill.visibility = View.VISIBLE
        }
    }

    private fun showCompanionPill() {
        if (Companion.offer(this)) {
            companionPill.text = "AvMa TV Browser: დააჭირე OK დასაყენებლად (დიდხანს დაჭერა: აღარ მაჩვენო)"
            companionPill.visibility = View.VISIBLE
        } else {
            companionPill.visibility = View.GONE
        }
    }

    private fun startCompanion() {
        companionPill.text = "AvMa TV Browser: მიმდინარეობს ჩამოტვირთვა…"
        thread(isDaemon = true) {
            try {
                val ok = Companion.install(applicationContext) { p ->
                    ui.post { companionPill.text = "AvMa TV Browser: ჩამოტვირთვა $p%" }
                }
                ui.post {
                    companionPill.text = if (ok) "დაადასტურე ეკრანზე: AvMa TV Browser-ის დაყენება"
                    else "ფაილი არ არის სანდო, დაყენება შეჩერდა"
                }
            } catch (e: Exception) {
                ui.post { companionPill.text = "AvMa TV Browser: ვერ მოხერხდა, სცადე ხელახლა (OK)" }
            }
        }
    }

    private fun openAccessibilitySettings() {
        val tries = listOf(
            Intent("com.amazon.device.settings.action.ACCESSIBILITY"), // Fire TV
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (i in tries) {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (i.resolveActivity(packageManager) != null) {
                try { startActivity(i); return } catch (e: Exception) { }
            }
        }
    }

    private fun startUpdate() {
        val u = Updater.available
        if (u == null) {
            // No update pending: the pill is the "remote is off" hint, so open accessibility settings.
            openAccessibilitySettings()
            return
        }
        updatePill.text = "მიმდინარეობს ჩამოტვირთვა…"
        thread(isDaemon = true) {
            try {
                Updater.install(applicationContext, u)
                ui.post {
                    updatePill.text = "დაადასტურე ეკრანზე. Play Protect-ზე: დაწვრილებით → მაინც დაყენება. " +
                        "განახლების შემდეგ ჩართე პულტი: სპეციალური შესაძლებლობები → AVMA Launcher"
                }
            } catch (e: Exception) {
                ui.post { updatePill.text = "განახლება ვერ მოხერხდა: ხელახლა სცადე" }
            }
        }
    }

    // ---------- notifications ----------

    private fun openNotifications() {
        try {
            val sb = getSystemService("statusbar")
            Class.forName("android.app.StatusBarManager").getMethod("expandNotificationsPanel").invoke(sb)
        } catch (e: Throwable) {
            Toast.makeText(this, "შეტყობინებების პანელი ვერ გაიხსნა", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------- apps grid and folders ----------

    private class Entry(val id: String, var name: String?, val apps: MutableList<String>) {
        val isFolder get() = id.startsWith("f:")
    }

    private var layout = ArrayList<Entry>()
    private val infos = HashMap<String, ResolveInfo>()
    private var folderId: String? = null
    private var folderGrid: GridLayout? = null
    private var folderPanel: View? = null

    private fun savedOrder(): List<String> =
        (prefs.getString("order", "") ?: "").split(",").filter { it.isNotEmpty() }

    private fun labelOf(pkg: String): String = infos[pkg]?.loadLabel(packageManager)?.toString() ?: pkg

    private fun loadLayout() {
        val pm = packageManager
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
        infos.clear()
        pm.queryIntentActivities(query, 0)
            .filter { it.activityInfo.packageName != packageName }
            .distinctBy { it.activityInfo.packageName }
            .forEach { infos[it.activityInfo.packageName] = it }

        val out = ArrayList<Entry>()
        val used = HashSet<String>()
        val raw = prefs.getString("layout2", null)
        if (raw != null) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.get(i)
                    if (o is String) {
                        if (infos.containsKey(o) && used.add(o)) out.add(Entry(o, null, ArrayList()))
                    } else if (o is JSONObject) {
                        val apps = ArrayList<String>()
                        val a = o.getJSONArray("a")
                        for (j in 0 until a.length()) {
                            val p = a.getString(j)
                            if (infos.containsKey(p) && used.add(p)) apps.add(p)
                        }
                        if (apps.isNotEmpty()) out.add(Entry(o.getString("id"), o.getString("n"), apps))
                    }
                }
            } catch (_: Exception) {
            }
        } else {
            // first run of the grid version: keep the order from the old single-row launcher
            for (p in savedOrder()) if (infos.containsKey(p) && used.add(p)) out.add(Entry(p, null, ArrayList()))
        }
        infos.values
            .filter { it.activityInfo.packageName !in used }
            .sortedBy { it.loadLabel(pm).toString().lowercase() }
            .forEach { out.add(Entry(it.activityInfo.packageName, null, ArrayList())) }
        layout = out
    }

    private fun saveLayout() {
        val arr = JSONArray()
        for (e in layout) {
            if (e.isFolder) {
                arr.put(JSONObject().put("id", e.id).put("n", e.name ?: "").put("a", JSONArray(e.apps)))
            } else {
                arr.put(e.id)
            }
        }
        prefs.edit().putString("layout2", arr.toString()).apply()
    }

    private fun loadApps() {
        loadLayout()
        renderGrid(lastFocusedKey)
    }

    private fun tileWidth(): Int = (resources.displayMetrics.widthPixels - dp(112) - (cols - 1) * dp(16)) / cols

    private fun renderGrid(focusId: String? = null) {
        grid.removeAllViews()
        var toFocus: View? = null
        for (e in layout) {
            val t = makeTile(e, null)
            grid.addView(t)
            if (e.id == focusId) toFocus = t
        }
        val target = toFocus ?: grid.getChildAt(0)
        if (overlay == null) target?.postDelayed({ if (overlay == null) target.requestFocus() }, 200)
    }

    private fun dp(v: Int) = Math.round(v * resources.displayMetrics.density)

    private fun tileParams(): GridLayout.LayoutParams {
        val w = tileWidth()
        return GridLayout.LayoutParams().apply {
            width = w
            height = (w * 0.56f).toInt()
            setMargins(0, 0, dp(16), dp(16))
        }
    }

    private fun makeTile(e: Entry, inFolder: String?): View {
        val pm = packageManager
        val label = if (e.isFolder) (e.name ?: "") else labelOf(e.id)

        val tile = FrameLayout(this)
        tile.tag = e.id
        tile.layoutParams = tileParams()
        tile.background = GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            setColor(getColor(R.color.tile))
        }
        tile.foreground = GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            setColor(Color.TRANSPARENT)
        }
        tile.clipToOutline = true
        tile.isFocusable = true
        tile.isFocusableInTouchMode = true
        tile.contentDescription = label

        if (e.isFolder) {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
            }
            val icons = e.apps.take(4)
            for (r in 0 until 2) {
                val line = LinearLayout(this).apply { gravity = Gravity.CENTER }
                for (c in 0 until 2) {
                    val p = icons.getOrNull(r * 2 + c)
                    val iv = ImageView(this)
                    if (p != null) iv.setImageDrawable(infos[p]?.loadIcon(pm))
                    line.addView(iv, LinearLayout.LayoutParams(dp(30), dp(30)).apply { setMargins(dp(3), dp(2), dp(3), dp(2)) })
                }
                box.addView(line)
            }
            box.addView(TextView(this).apply {
                text = label
                setTextColor(getColor(R.color.text_main))
                textSize = 13f
                maxLines = 1
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(2), dp(8), 0)
            })
            tile.addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        } else {
            val ri = infos[e.id]
            val banner: Drawable? = ri?.activityInfo?.loadBanner(pm) ?: ri?.activityInfo?.applicationInfo?.loadBanner(pm)
            if (banner != null) {
                tile.addView(ImageView(this).apply {
                    setImageDrawable(banner)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            } else {
                val box = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                }
                box.addView(ImageView(this).apply { setImageDrawable(ri?.loadIcon(pm)) }, LinearLayout.LayoutParams(dp(48), dp(48)))
                box.addView(TextView(this).apply {
                    text = label
                    setTextColor(getColor(R.color.text_main))
                    textSize = 14f
                    maxLines = 1
                    setPadding(dp(8), dp(6), dp(8), 0)
                })
                tile.addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
        }

        tile.setOnFocusChangeListener { v, has ->
            val ring = v.foreground as GradientDrawable
            if (has) {
                ring.setStroke(dp(3), if (moveId == e.id) 0xFF7F77DD.toInt() else Color.WHITE)
                v.animate().scaleX(1.08f).scaleY(1.08f).translationZ(dp(8).toFloat()).setDuration(150).start()
                if (moveId == null) focusedLabel.text = label
                lastFocusedKey = e.id
                if (inFolder == null && v.parent === grid) onMainTileFocus(v)
            } else {
                ring.setStroke(0, Color.TRANSPARENT)
                v.animate().scaleX(1f).scaleY(1f).translationZ(0f).setDuration(150).start()
            }
        }
        tile.setOnClickListener {
            if (System.currentTimeMillis() < ignoreClickUntil) return@setOnClickListener
            if (e.isFolder) {
                openFolderPanel(e.id)
            } else {
                val launch = pm.getLeanbackLaunchIntentForPackage(e.id)
                    ?: infos[e.id]?.let {
                        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
                            .setClassName(e.id, it.activityInfo.name)
                    }
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    start(launch)
                }
            }
        }
        tile.setOnLongClickListener {
            showMenu(e, inFolder)
            true
        }
        return tile
    }

    // ----- panels (stack of full-screen overlays) -----

    private val contentView get() = findViewById<View>(R.id.content) as ViewGroup

    private fun pushPanel(p: View, focus: View?) {
        overlays.lastOrNull()?.let { (it as ViewGroup).descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS }
        contentView.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        root.addView(p, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overlays.add(p)
        focus?.post { focus.requestFocus() }
    }

    private fun closeOverlay() {
        val p = overlays.removeLastOrNull() ?: return
        root.removeView(p)
        if (p === folderPanel) {
            folderPanel = null
            folderGrid = null
            folderId = null
        }
        overlayStatus = null
        val below = overlays.lastOrNull()
        if (below != null) {
            (below as ViewGroup).descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            val g = if (below === folderPanel) folderGrid else null
            val t = g?.let { findTile(it, lastFocusedKey) } ?: g?.getChildAt(0)
            t?.post { t.requestFocus() }
        } else {
            contentView.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            val t = findTile(grid, lastFocusedKey) ?: grid.getChildAt(0) ?: findViewById(R.id.btn_phone)
            t.post { t.requestFocus() }
        }
    }

    private fun findTile(g: ViewGroup, id: String?): View? {
        if (id == null) return null
        for (i in 0 until g.childCount) if (g.getChildAt(i).tag == id) return g.getChildAt(i)
        return null
    }

    private fun menuButton(text: String, onClick: () -> Unit): View {
        val tv = TextView(this)
        tv.text = text
        tv.textSize = 18f
        tv.setTextColor(getColor(R.color.text_main))
        tv.setPadding(dp(22), dp(14), dp(22), dp(14))
        tv.isFocusable = true
        tv.isClickable = true
        tv.background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(0x22FFFFFF)
        }
        tv.setOnFocusChangeListener { v, has ->
            (v.background as GradientDrawable).setColor(if (has) 0xFFF4F3FF.toInt() else 0x22FFFFFF)
            (v as TextView).setTextColor(if (has) 0xFF0E0D2B.toInt() else getColor(R.color.text_main))
        }
        tv.setOnClickListener { onClick() }
        tv.layoutParams = LinearLayout.LayoutParams(dp(420), ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        return tv
    }

    private fun showMenu(e: Entry, inFolder: String?) {
        val items = ArrayList<Pair<String, () -> Unit>>()
        if (e.isFolder) {
            items += "გადაადგილება" to { closeOverlay(); startMove(e.id) }
            items += "გადარქმევა" to { closeOverlay(); renameFolder(e) }
            items += "ფოლდერის წაშლა (აპები გამოვა)" to { closeOverlay(); dissolveFolder(e) }
        } else if (inFolder == null) {
            items += "გადაადგილება" to { closeOverlay(); startMove(e.id) }
            for (f in layout.filter { it.isFolder }) {
                items += "ფოლდერში: ${f.name}" to { moveIntoFolder(e.id, f.id) }
            }
            items += "ახალი ფოლდერი" to { newFolderWith(e.id) }
        } else {
            items += "ფოლდერიდან გამოტანა" to { removeFromFolder(e.id, inFolder) }
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(22), dp(28), dp(22))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(0xFF1B1A4A.toInt())
            }
        }
        box.addView(TextView(this).apply {
            text = if (e.isFolder) (e.name ?: "") else labelOf(e.id)
            textSize = 22f
            setTextColor(getColor(R.color.text_main))
        })
        var first: View? = null
        for ((t, a) in items) {
            val b = menuButton(t, a)
            if (first == null) first = b
            box.addView(b)
        }
        val panel = FrameLayout(this).apply {
            setBackgroundColor(0xCC101018.toInt())
            isClickable = true
        }
        panel.addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER
        })
        pushPanel(panel, first)
    }

    // ----- folder actions -----

    private fun folderOf(id: String) = layout.firstOrNull { it.id == id }

    private fun newFolderWith(pkg: String) {
        val idx = layout.indexOfFirst { it.id == pkg }
        if (idx < 0) return
        layout.removeAt(idx)
        val n = layout.count { it.isFolder } + 1
        val f = Entry("f:" + java.lang.Long.toString(System.nanoTime(), 36), "ფოლდერი $n", arrayListOf(pkg))
        layout.add(idx, f)
        saveLayout()
        closeOverlay()
        lastFocusedKey = f.id
        renderGrid(f.id)
    }

    private fun moveIntoFolder(pkg: String, fid: String) {
        val f = folderOf(fid) ?: return
        layout.removeAll { it.id == pkg }
        if (pkg !in f.apps) f.apps.add(pkg)
        saveLayout()
        closeOverlay()
        lastFocusedKey = fid
        renderGrid(fid)
    }

    private fun removeFromFolder(pkg: String, fid: String) {
        val f = folderOf(fid) ?: return
        f.apps.remove(pkg)
        val idx = layout.indexOf(f)
        layout.add(idx + 1, Entry(pkg, null, ArrayList()))
        val empty = f.apps.isEmpty()
        if (empty) layout.remove(f)
        saveLayout()
        closeOverlay() // the menu
        lastFocusedKey = pkg
        if (empty) {
            closeOverlay() // the folder panel
        } else {
            fillFolderGrid()
        }
        renderGrid(pkg)
    }

    private fun dissolveFolder(f: Entry) {
        val idx = layout.indexOf(f)
        if (idx < 0) return
        layout.removeAt(idx)
        layout.addAll(idx, f.apps.map { Entry(it, null, ArrayList()) })
        saveLayout()
        lastFocusedKey = f.apps.firstOrNull()
        renderGrid(lastFocusedKey)
    }

    private fun renameFolder(f: Entry) {
        val et = android.widget.EditText(this)
        et.setText(f.name)
        et.setSingleLine()
        et.selectAll()
        android.app.AlertDialog.Builder(this)
            .setTitle("ფოლდერის სახელი")
            .setView(et)
            .setPositiveButton("კარგი") { _, _ ->
                val t = et.text.toString().trim()
                if (t.isNotEmpty()) {
                    f.name = t
                    saveLayout()
                    renderGrid(f.id)
                }
            }
            .setNegativeButton("გაუქმება", null)
            .show()
    }

    private fun openFolderPanel(id: String) {
        val f = folderOf(id) ?: return
        val panel = FrameLayout(this).apply {
            setBackgroundColor(0xF2101018.toInt())
            isClickable = true
            clipChildren = false
            clipToPadding = false
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(24), dp(12), dp(24), dp(12))
        }
        col.addView(TextView(this).apply {
            text = f.name
            textSize = 28f
            setTextColor(getColor(R.color.text_main))
            gravity = Gravity.CENTER
        })
        val g = GridLayout(this).apply {
            columnCount = cols
            clipChildren = false
            clipToPadding = false
        }
        col.addView(g, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(24)
        })
        col.addView(TextView(this).apply {
            text = "დიდხანს დააჭირე OK: გამოტანა · უკან: Back"
            textSize = 14f
            setTextColor(getColor(R.color.text_soft))
            setPadding(0, dp(10), 0, 0)
        })
        panel.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER
        })
        folderId = id
        folderGrid = g
        folderPanel = panel
        fillFolderGrid()
        pushPanel(panel, g.getChildAt(0))
    }

    private fun fillFolderGrid() {
        val g = folderGrid ?: return
        val f = folderId?.let { folderOf(it) } ?: return
        g.removeAllViews()
        for (p in f.apps) g.addView(makeTile(Entry(p, null, ArrayList()), f.id))
    }

    // ----- moving: long-press OK, then arrows (left/right = 1 place, up/down = one row), OK to finish -----

    private fun startMove(id: String) {
        moveId = id
        lastFocusedKey = id
        focusedLabel.text = "გადაადგილება ◀ ▶ ▲ ▼ ღილაკებით, OK: დასრულება"
        renderGrid(id)
    }

    private fun endMove() {
        val id = moveId ?: return
        moveId = null
        saveLayout()
        renderGrid(id)
    }

    private fun moveBy(delta: Int) {
        val id = moveId ?: return
        val i = layout.indexOfFirst { it.id == id }
        val j = i + delta
        if (i < 0 || j < 0 || j >= layout.size) return
        val e = layout.removeAt(i)
        layout.add(j, e)
        renderGrid(id)
    }

    private fun openMenuForFocus(): Boolean {
        val f = currentFocus ?: return false
        val parent = f.parent
        val inMain = parent === grid && overlays.isEmpty()
        val inFolder = parent != null && parent === folderGrid && overlay === folderPanel
        if (!inMain && !inFolder) return false
        val tag = f.tag as? String ?: return false
        val entry = if (inFolder) Entry(tag, null, ArrayList()) else layout.firstOrNull { it.id == tag } ?: return false
        ignoreClickUntil = System.currentTimeMillis() + 1500
        showMenu(entry, if (inFolder) folderId else null)
        return true
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (moveId != null && overlay == null) {
            if (e.action == KeyEvent.ACTION_DOWN) {
                if (e.repeatCount > 0 && (e.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || e.keyCode == KeyEvent.KEYCODE_ENTER)) {
                    return true // still holding OK from the long press
                }
                when (e.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> { moveBy(-1); return true }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { moveBy(1); return true }
                    KeyEvent.KEYCODE_DPAD_UP -> { moveBy(-cols); return true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { moveBy(cols); return true }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BACK -> {
                        ignoreClickUntil = System.currentTimeMillis() + 600
                        endMove()
                        return true
                    }
                }
            } else if (e.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || e.keyCode == KeyEvent.KEYCODE_ENTER) {
                return true
            }
        }
        // Holding OK on a remote sends repeated key events: treat that as "long press".
        // The MENU button (Fire TV remote) opens the same menu with one press.
        if (e.action == KeyEvent.ACTION_DOWN &&
            ((e.repeatCount == 1 && (e.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || e.keyCode == KeyEvent.KEYCODE_ENTER)) ||
                (e.repeatCount == 0 && e.keyCode == KeyEvent.KEYCODE_MENU))
        ) {
            if (openMenuForFocus()) return true
        }
        if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount > 1 &&
            (e.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || e.keyCode == KeyEvent.KEYCODE_ENTER) && ignoreClickUntil > System.currentTimeMillis()
        ) {
            return true
        }
        return super.dispatchKeyEvent(e)
    }

    // ----- adaptive rows: one row by default, extra rows below the screen; header shrinks when you go down -----

    private var cols = 4
    private var compact = true
    private lateinit var spacer: View

    private fun computeCols() {
        val avail = resources.displayMetrics.widthPixels - dp(112)
        cols = maxOf(2, (avail + dp(16)) / (dp(190) + dp(16)))
    }

    private fun rowHeight(): Int = (tileWidth() * 0.56f).toInt() + dp(28)

    private fun applyCompact(c: Boolean) {
        if (compact == c) return
        compact = c
        val lp = scroll.layoutParams as LinearLayout.LayoutParams
        val sp = spacer.layoutParams as LinearLayout.LayoutParams
        if (c) {
            lp.height = 0; lp.weight = 1f; sp.weight = 0f
        } else {
            lp.height = rowHeight(); lp.weight = 0f; sp.weight = 1f
        }
        android.transition.TransitionManager.beginDelayedTransition(
            contentView, android.transition.ChangeBounds().setDuration(220)
        )
        scroll.layoutParams = lp
        spacer.layoutParams = sp
        clock.textSize = if (c) 56f else 96f
        date.textSize = if (c) 15f else 20f
        weatherMain.textSize = if (c) 14f else 18f
        kutaisiTime.textSize = if (c) 15f else 20f
        weatherKutaisi.textSize = if (c) 13f else 16f
    }

    private fun onMainTileFocus(v: View) {
        val idx = grid.indexOfChild(v)
        if (idx < 0) return
        if (idx >= cols) {
            applyCompact(true)
            scroll.post { scroll.smoothScrollTo(0, v.top) }
        } else {
            applyCompact(false)
            scroll.post { scroll.smoothScrollTo(0, 0) }
        }
    }

    private fun start(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "ვერ გაიხსნა", Toast.LENGTH_SHORT).show()
        } catch (e: SecurityException) {
            Toast.makeText(this, "ვერ გაიხსნა", Toast.LENGTH_SHORT).show()
        }
    }
}
