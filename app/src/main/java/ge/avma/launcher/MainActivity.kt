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
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONArray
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
    private lateinit var row: LinearLayout
    private lateinit var scroll: HorizontalScrollView
    private lateinit var focusedLabel: TextView

    private var wxMain = ""
    private var wxKutaisi = ""
    private var lastWeatherAt = 0L
    private var lastFocusedKey: String? = null

    private var moveTile: View? = null
    private var ignoreClickUntil = 0L
    private var overlay: View? = null
    private lateinit var kutaisiTime: TextView
    private lateinit var updatePill: TextView
    private var overlayStatus: TextView? = null

    private val tzMain: TimeZone = TimeZone.getTimeZone("Europe/Madrid")
    private val tzKutaisi: TimeZone = TimeZone.getTimeZone("Asia/Tbilisi")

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
        row = findViewById(R.id.apps_row)
        scroll = findViewById(R.id.apps_scroll)
        focusedLabel = findViewById(R.id.focused_label)

        findViewById<View>(R.id.btn_settings).setOnClickListener {
            start(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        findViewById<View>(R.id.btn_notif).setOnClickListener { openNotifications() }
        findViewById<View>(R.id.btn_phone).setOnClickListener { showPhonePanel() }
        findViewById<View>(R.id.btn_tv).setOnClickListener {
            RemoteService.allowGoogleUntil = System.currentTimeMillis() + 6000
            start(
                Intent().setClassName("com.google.android.apps.tv.launcherx", "com.google.android.apps.tv.launcherx.home.HomeActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
        kutaisiTime = findViewById(R.id.kutaisi_time)
        updatePill = findViewById(R.id.update_pill)
        updatePill.setOnClickListener { startUpdate() }

        applyBackground()
    }

    override fun onResume() {
        super.onResume()
        Bus.onChange = { ui.post { applyBackground() } }
        applyBackground()
        loadApps()
        showUpdatePill()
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
        ui.removeCallbacks(tick)
        closeOverlay()
        endMove()
    }

    @Deprecated("Home screen")
    override fun onBackPressed() {
        when {
            overlay != null -> closeOverlay()
            moveTile != null -> endMove()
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
        weatherMain.text = "ვიტორია-გასტეისი" + if (wxMain.isNotEmpty()) "  ·  $wxMain" else ""
        val k = Calendar.getInstance(tzKutaisi)
        kutaisiTime.text = "ქუთაისი  ${hhmm(k)}"
        weatherKutaisi.text = wxKutaisi
    }

    // ---------- weather (Open-Meteo, no key): Vitoria-Gasteiz + Kutaisi ----------

    private fun loadWeather() {
        lastWeatherAt = System.currentTimeMillis()
        thread(isDaemon = true) {
            try {
                val url = URL(
                    "https://api.open-meteo.com/v1/forecast" +
                        "?latitude=42.8467,42.2679&longitude=-2.6716,42.7180" +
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
        root.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overlay = panel
        (findViewById<View>(R.id.content) as ViewGroup).descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        sw.getChildAt(0)?.requestFocus()
    }

    private fun decodeScaledThumb(): Bitmap? = try {
        val o = BitmapFactory.Options().apply { inSampleSize = 8 }
        BitmapFactory.decodeFile(File(filesDir, "bg.img").path, o)
    } catch (e: Throwable) {
        null
    }

    private fun swatch(d: Drawable, onPick: () -> Unit): View {
        val v = FrameLayout(this)
        val lp = LinearLayout.LayoutParams(dp(150), dp(84))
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

    private fun closeOverlay() {
        overlay?.let { root.removeView(it) }
        overlay = null
        overlayStatus = null
        (findViewById<View>(R.id.content) as ViewGroup).descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        findViewById<View>(R.id.btn_phone).requestFocus()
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

    private fun startUpdate() {
        val u = Updater.available
        if (u == null) {
            // No update pending: the pill is the "remote is off" hint, so open accessibility settings.
            start(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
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

    // ---------- apps row ----------

    private fun savedOrder(): List<String> =
        (prefs.getString("order", "") ?: "").split(",").filter { it.isNotEmpty() }

    private fun saveOrder() {
        val keys = (0 until row.childCount).mapNotNull { row.getChildAt(it).tag as? String }
        prefs.edit().putString("order", keys.joinToString(",")).apply()
    }

    private fun loadApps() {
        val pm = packageManager
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
        val order = savedOrder()
        val apps = pm.queryIntentActivities(query, 0)
            .filter { it.activityInfo.packageName != packageName }
            .distinctBy { it.activityInfo.packageName }
            .sortedWith(
                compareBy<ResolveInfo> {
                    val i = order.indexOf(it.activityInfo.packageName)
                    if (i < 0) Int.MAX_VALUE else i
                }.thenBy { it.loadLabel(pm).toString().lowercase() },
            )

        row.removeAllViews()
        var toFocus: View? = null
        for (ri in apps) {
            val tile = makeAppTile(ri)
            row.addView(tile)
            if (ri.activityInfo.packageName == lastFocusedKey) toFocus = tile
        }
        val target = toFocus ?: row.getChildAt(0)
        if (overlay == null) target?.postDelayed({ if (overlay == null) target.requestFocus() }, 300)
    }

    private fun dp(v: Int) = Math.round(v * resources.displayMetrics.density)

    private fun makeAppTile(ri: ResolveInfo): View {
        val pm = packageManager
        val label = ri.loadLabel(pm).toString()
        val pkg = ri.activityInfo.packageName

        val tile = FrameLayout(this)
        tile.tag = pkg
        tile.layoutParams = LinearLayout.LayoutParams(dp(196), dp(110)).apply { marginEnd = dp(16) }
        tile.background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(getColor(R.color.tile))
        }
        tile.foreground = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(Color.TRANSPARENT)
        }
        tile.clipToOutline = true
        tile.isFocusable = true
        tile.isFocusableInTouchMode = true
        tile.contentDescription = label

        val banner: Drawable? = ri.activityInfo.loadBanner(pm) ?: ri.activityInfo.applicationInfo.loadBanner(pm)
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
            box.addView(ImageView(this).apply { setImageDrawable(ri.loadIcon(pm)) }, LinearLayout.LayoutParams(dp(48), dp(48)))
            box.addView(TextView(this).apply {
                text = label
                setTextColor(getColor(R.color.text_main))
                textSize = 14f
                maxLines = 1
                setPadding(dp(8), dp(6), dp(8), 0)
            })
            tile.addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }

        tile.setOnFocusChangeListener { v, has ->
            val ring = v.foreground as GradientDrawable
            if (has) {
                ring.setStroke(dp(3), if (moveTile === v) 0xFF7F77DD.toInt() else Color.WHITE)
                v.animate().scaleX(1.08f).scaleY(1.08f).translationZ(dp(8).toFloat()).setDuration(150).start()
                if (moveTile == null) focusedLabel.text = label
                lastFocusedKey = pkg
                keepVisible(v)
            } else {
                ring.setStroke(0, Color.TRANSPARENT)
                v.animate().scaleX(1f).scaleY(1f).translationZ(0f).setDuration(150).start()
            }
        }
        tile.setOnClickListener {
            if (System.currentTimeMillis() < ignoreClickUntil) return@setOnClickListener
            val launch = pm.getLeanbackLaunchIntentForPackage(pkg)
                ?: Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
                    .setClassName(pkg, ri.activityInfo.name)
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            start(launch)
        }
        tile.setOnLongClickListener {
            startMove(it, label)
            true
        }
        return tile
    }

    // ---------- moving apps: long-press OK, then Left/Right, OK to finish ----------

    private fun startMove(v: View, label: String) {
        moveTile = v
        (v.foreground as GradientDrawable).setStroke(dp(3), 0xFF7F77DD.toInt())
        focusedLabel.text = "$label: გადაადგილება ◀ ▶ ღილაკებით, OK: დასრულება"
    }

    private fun endMove() {
        val v = moveTile ?: return
        moveTile = null
        (v.foreground as? GradientDrawable)?.setStroke(if (v.isFocused) dp(3) else 0, Color.WHITE)
        focusedLabel.text = v.contentDescription
        saveOrder()
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val v = moveTile
        if (v != null) {
            if (e.action == KeyEvent.ACTION_DOWN) {
                if (e.repeatCount > 0 && (e.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || e.keyCode == KeyEvent.KEYCODE_ENTER)) {
                    return true // still holding OK from the long press
                }
                when (e.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        val i = row.indexOfChild(v)
                        val j = if (e.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) i - 1 else i + 1
                        if (j in 0 until row.childCount) {
                            row.removeView(v)
                            row.addView(v, j)
                            v.requestFocus()
                            (v.foreground as GradientDrawable).setStroke(dp(3), 0xFF7F77DD.toInt())
                            keepVisible(v)
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BACK,
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                    -> {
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
        if (overlay == null && e.action == KeyEvent.ACTION_DOWN && e.repeatCount >= 1 &&
            (e.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || e.keyCode == KeyEvent.KEYCODE_ENTER)
        ) {
            val f = currentFocus
            if (f != null && f.parent === row) {
                ignoreClickUntil = System.currentTimeMillis() + 800
                startMove(f, f.contentDescription?.toString() ?: "")
                return true
            }
        }
        return super.dispatchKeyEvent(e)
    }

    private fun keepVisible(v: View) {
        val lead = dp(80)
        val left = v.left - scroll.scrollX
        val right = v.right - scroll.scrollX
        val width = scroll.width
        when {
            left < lead -> scroll.smoothScrollBy(left - lead, 0)
            right > width - lead -> scroll.smoothScrollBy(right - (width - lead), 0)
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
