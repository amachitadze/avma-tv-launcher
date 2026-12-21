package ge.avma.launcher

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ImageView

/**
 * Lets the phone act as a remote: d-pad / back via global actions, a mouse cursor drawn as an
 * overlay with taps and swipes injected as gestures, text typing, and it also catches the
 * physical HOME key so it opens this launcher (double-press = Google TV launcher).
 */
class RemoteService : AccessibilityService() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private var cursor: ImageView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var cx = 0f
    private var cy = 0f
    private var sw = 1920
    private var sh = 1080
    private var lastHomeUp = 0L
    private val hideCursor = Runnable { cursor?.visibility = android.view.View.GONE }

    override fun onServiceConnected() {
        instance = this
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            sw = b.width()
            sh = b.height()
        } else {
            // Fire OS 7 (Android 9) has no WindowMetrics
            val p = android.graphics.Point()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealSize(p)
            sw = p.x
            sh = p.y
        }
        cx = sw / 2f
        cy = sh / 2f
    }

    // ---------- short messages from the phone, shown over whatever is on the TV ----------

    private var banner: android.widget.TextView? = null
    private val hideBanner = Runnable { banner?.let { try { wm.removeView(it) } catch (_: Exception) {} }; banner = null }

    fun showMessage(text: String) {
        main.post {
            main.removeCallbacks(hideBanner)
            banner?.let { try { wm.removeView(it) } catch (_: Exception) {} }
            val tv = android.widget.TextView(this).apply {
                this.text = text
                setTextColor(android.graphics.Color.WHITE)
                textSize = 30f
                gravity = Gravity.CENTER
                maxLines = 5
                setPadding(dp(36), dp(22), dp(36), dp(22))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(0xEE26215C.toInt())
                    setStroke(dp(2), 0x668B83FF)
                    cornerRadius = dp(28).toFloat()
                }
            }
            val p = WindowManager.LayoutParams(
                (sw * 0.7f).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = dp(48)
            }
            try { wm.addView(tv, p); banner = tv } catch (_: Exception) { return@post }
            main.postDelayed(hideBanner, (8000L + text.length * 120L).coerceAtMost(30000L))
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        main.post {
            cursor?.let { try { wm.removeView(it) } catch (_: Exception) {} }
            cursor = null
        }
        return super.onUnbind(intent)
    }

    /**
     * Whatever way Home was triggered, if Google's home screen comes up we send the user to this
     * launcher instead. Two Home presses within 1.5 s (or the Google TV button) let Google through.
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (STOCK_HOMES.none { it.first == pkg }) return
        val cls = event.className?.toString() ?: return
        if (!cls.endsWith("HomeActivity") && !cls.endsWith("HomeActivity_vNext") && !cls.endsWith("ProfileChooserActivity")) return
        val now = System.currentTimeMillis()
        if (now < allowGoogleUntil) return
        if (now - lastRedirect < 1500) {
            allowGoogleUntil = now + 6000
            return
        }
        lastRedirect = now
        openOurHome()
    }
    override fun onInterrupt() {}

    // ---------- physical HOME key ----------

    override fun onKeyEvent(e: KeyEvent): Boolean {
        if (e.keyCode == KeyEvent.KEYCODE_HOME) {
            if (e.action == KeyEvent.ACTION_UP) main.post { homePressed() }
            return true
        }
        return false
    }

    fun homePressed() {
        val now = System.currentTimeMillis()
        if (now - lastHomeUp < 700) openGoogleTv() else openOurHome()
        lastHomeUp = now
    }

    fun openOurHome() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
    }

    fun openGoogleTv() {
        allowGoogleUntil = System.currentTimeMillis() + 6000
        try {
            startActivity(stockHomeIntent(packageManager) ?: return)
        } catch (_: Exception) {
        }
    }

    /** Fallback d-pad for Android < 13 (Fire OS): move/activate the focused UI node. */
    private fun dpadFallback(direction: Int): Boolean {
        val root = rootInActiveWindow ?: return false
        val cur = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
        val dir = when (direction) {
            0 -> View.FOCUS_UP
            1 -> View.FOCUS_DOWN
            2 -> View.FOCUS_LEFT
            else -> View.FOCUS_RIGHT
        }
        val next = (cur ?: root).focusSearch(dir)
        return next?.performAction(AccessibilityNodeInfo.ACTION_FOCUS) ?: false
    }

    private fun okFallback(): Boolean {
        val root = rootInActiveWindow ?: return false
        var n = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
        while (n != null) {
            if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            n = n.parent
        }
        return false
    }

    // ---------- remote commands ----------

    fun key(name: String): Boolean {
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return when (name) {
            "up" -> if (android.os.Build.VERSION.SDK_INT >= 33) performGlobalAction(GLOBAL_ACTION_DPAD_UP) else dpadFallback(0)
            "down" -> if (android.os.Build.VERSION.SDK_INT >= 33) performGlobalAction(GLOBAL_ACTION_DPAD_DOWN) else dpadFallback(1)
            "left" -> if (android.os.Build.VERSION.SDK_INT >= 33) performGlobalAction(GLOBAL_ACTION_DPAD_LEFT) else dpadFallback(2)
            "right" -> if (android.os.Build.VERSION.SDK_INT >= 33) performGlobalAction(GLOBAL_ACTION_DPAD_RIGHT) else dpadFallback(3)
            "ok" -> if (android.os.Build.VERSION.SDK_INT >= 33) performGlobalAction(GLOBAL_ACTION_DPAD_CENTER) else okFallback()
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "home" -> { main.post { openOurHome() }; true }
            "google" -> { main.post { openGoogleTv() }; true }
            "settings" -> {
                main.post {
                    startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                true
            }
            "notif" -> {
                main.post {
                    try {
                        val sb = getSystemService("statusbar")
                        Class.forName("android.app.StatusBarManager").getMethod("expandNotificationsPanel").invoke(sb)
                    } catch (_: Throwable) {
                    }
                }
                true
            }
            "vol_up" -> { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI); true }
            "vol_down" -> { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI); true }
            "mute" -> { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI); true }
            "play" -> {
                audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
                audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
                true
            }
            else -> false
        }
    }

    private fun dp(v: Int) = Math.round(v * resources.displayMetrics.density)

    private fun ensureCursor() {
        if (cursor != null) return
        val v = ImageView(this)
        v.setImageResource(R.drawable.ic_cursor)
        val p = WindowManager.LayoutParams(
            dp(30), dp(30),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        )
        p.gravity = Gravity.TOP or Gravity.START
        p.x = cx.toInt()
        p.y = cy.toInt()
        wm.addView(v, p)
        cursor = v
        lp = p
    }

    fun moveBy(dx: Float, dy: Float) {
        main.post {
            ensureCursor()
            cx = (cx + dx).coerceIn(0f, sw - 1f)
            cy = (cy + dy).coerceIn(0f, sh - 1f)
            lp?.let {
                it.x = cx.toInt()
                it.y = cy.toInt()
                wm.updateViewLayout(cursor, it)
            }
            cursor?.visibility = android.view.View.VISIBLE
            main.removeCallbacks(hideCursor)
            main.postDelayed(hideCursor, 5000)
        }
    }

    /** Deepest visible node under the cursor. */
    private fun hit(n: AccessibilityNodeInfo, x: Int, y: Int, r: android.graphics.Rect): AccessibilityNodeInfo? {
        n.getBoundsInScreen(r)
        if (!r.contains(x, y) || !n.isVisibleToUser) return null
        for (i in n.childCount - 1 downTo 0) {
            val c = n.getChild(i) ?: continue
            hit(c, x, y, r)?.let { return it }
        }
        return n
    }

    private fun nodeUnderCursor(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        return hit(root, cx.toInt(), cy.toInt(), android.graphics.Rect())
    }

    fun click(long: Boolean): Boolean {
        main.post {
            ensureCursor()
            cursor?.visibility = android.view.View.VISIBLE
            var n = nodeUnderCursor()
            val action = if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
            var done = false
            while (n != null && !done) {
                if ((if (long) n.isLongClickable else n.isClickable) && n.performAction(action)) done = true
                else n = n.parent
            }
            if (!done) {
                // Fall back to a touch gesture (not accepted on every TV).
                val path = Path().apply {
                    moveTo(cx, cy)
                    lineTo(cx + 1f, cy)
                }
                val g = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, if (long) 700 else 80))
                    .build()
                dispatchGesture(g, null, null)
            }
        }
        return true
    }

    fun scroll(dy: Float): Boolean {
        main.post {
            var n = nodeUnderCursor()
            while (n != null) {
                if (n.isScrollable) {
                    val a = if (dy < 0) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    if (n.performAction(a)) return@post
                }
                n = n.parent
            }
        }
        return true
    }

    /** op: append | back | enter */
    fun text(op: String, s: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val n = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        val cur: CharSequence = if (n.isShowingHintText) "" else (n.text ?: "")
        return when (op) {
            "append" -> setText(n, cur.toString() + s)
            "back" -> setText(n, cur.toString().dropLast(1))
            "enter" -> n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            else -> false
        }
    }

    private fun setText(n: AccessibilityNodeInfo, t: String): Boolean {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, t)
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    companion object {
        /** The TV's own home screens: Google TV and Fire TV. */
        val STOCK_HOMES = listOf(
            "com.google.android.apps.tv.launcherx" to "com.google.android.apps.tv.launcherx.home.HomeActivity",
            "com.amazon.tv.launcher" to "com.amazon.tv.launcher.ui.HomeActivity_vNext",
        )

        fun stockHomeIntent(pm: android.content.pm.PackageManager): Intent? {
            for ((pkg, cls) in STOCK_HOMES) {
                val i = Intent().setClassName(pkg, cls).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (pm.resolveActivity(i, 0) != null) return i
            }
            return null
        }

        @Volatile
        var instance: RemoteService? = null

        @Volatile
        var allowGoogleUntil = 0L

        @Volatile
        var lastRedirect = 0L
    }
}
