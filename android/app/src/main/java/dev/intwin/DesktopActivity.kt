package dev.intwin

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import kotlinx.coroutines.launch

/**
 * The Linux desktop. Watches the fold sensor: half-folded with a horizontal
 * hinge => laptop mode (desktop on the top half, touchpad + keyboard below).
 */
class DesktopActivity : AppCompatActivity() {
    private lateinit var settings: Settings
    private lateinit var root: FrameLayout
    private lateinit var display: TouchSurfaceView
    private lateinit var panel: LinearLayout
    private lateinit var loading: LinearLayout
    private lateinit var loadingText: TextView
    private var fold: FoldingFeature? = null
    private var posture = Posture.PHONE
    private var lastSent = ""
    private var started = false

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        settings = Settings(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        display = TouchSurfaceView(this) { Session.link }
        display.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) { Session.link?.surface = h.surface }
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) { Session.link?.surface = h.surface; relayout() }
            override fun surfaceDestroyed(h: SurfaceHolder) { Session.link?.surface = null }
        })
        panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        panel.addView(TrackpadView(this) { Session.link }, LinearLayout.LayoutParams(-1, 0, 0.42f))
        panel.addView(KeyboardView(this) { Session.link }, LinearLayout.LayoutParams(-1, 0, 0.58f))

        loadingText = TextView(this).apply { setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER; text = "Starting Linux…" }
        loading = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setBackgroundColor(Color.rgb(16, 20, 24))
            addView(ProgressBar(this@DesktopActivity).apply { isIndeterminate = true })
            addView(loadingText, LinearLayout.LayoutParams(-2, -2).apply { topMargin = 32 })
        }
        root.addView(display); root.addView(panel); root.addView(loading, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> relayout() }

        lifecycleScope.launch {
            WindowInfoTracker.getOrCreate(this@DesktopActivity).windowLayoutInfo(this@DesktopActivity).collect { info ->
                fold = info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull(); relayout()
            }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = showMenu()
        })
        Session.listener = { runOnUiThread { onSessionState() } }
        if (Session.state == Session.State.RUNNING) onSessionState()
    }

    private fun onSessionState() {
        when (Session.state) {
            Session.State.STARTING -> loadingText.text = "Starting Linux…"
            Session.State.RUNNING -> {
                Session.link?.surface = display.holder.surface
                Session.link?.let { l -> if (l.gotFrame) loading.visibility = View.GONE
                    l.onFirstFrame = { runOnUiThread { loading.visibility = View.GONE } } }
                relayout(force = true)
            }
            Session.State.FAILED -> AlertDialog.Builder(this).setTitle("Linux couldn't start")
                .setMessage(Session.error ?: "Something went wrong.").setCancelable(false)
                .setPositiveButton("Back to Intwin") { _, _ -> finish() }.show()
            Session.State.STOPPED -> if (started) finish()
        }
    }

    private fun laptopWanted(): Boolean = when (settings.laptopMode) {
        "on" -> true
        "off" -> false
        else -> fold?.let { it.state == FoldingFeature.State.HALF_OPENED && it.orientation == FoldingFeature.Orientation.HORIZONTAL } ?: false
    }

    private fun relayout(force: Boolean = false) {
        val w = root.width; val h = root.height
        if (w == 0 || h == 0) return
        val laptop = laptopWanted()
        val dpWide = w / resources.displayMetrics.density
        val dispRect = Rect(0, 0, w, h); val panelRect = Rect()
        if (laptop) {
            val hinge = fold?.takeIf { it.state == FoldingFeature.State.HALF_OPENED }?.bounds
            if (hinge != null) {
                // Locate the hinge in this window's coordinates.
                val loc = IntArray(2); root.getLocationInWindow(loc)
                val top = (hinge.top - loc[1]).coerceIn(h / 4, h * 3 / 4)
                val bottom = (hinge.bottom - loc[1]).coerceIn(top, h)
                dispRect.set(0, 0, w, top); panelRect.set(0, bottom, w, h)
            } else { dispRect.set(0, 0, w, h * 55 / 100); panelRect.set(0, h * 55 / 100, w, h) }
            posture = Posture.LAPTOP
        } else posture = if (dpWide >= 600) Posture.TABLET else Posture.PHONE

        display.layoutParams = FrameLayout.LayoutParams(dispRect.width(), dispRect.height()).apply { leftMargin = dispRect.left; topMargin = dispRect.top }
        panel.visibility = if (laptop) View.VISIBLE else View.GONE
        if (laptop) panel.layoutParams = FrameLayout.LayoutParams(panelRect.width(), panelRect.height()).apply { leftMargin = panelRect.left; topMargin = panelRect.top }

        val sig = "${dispRect.width()}x${dispRect.height()}:${settings.scalePct}:${posture.wire}"
        if (!started) {
            started = true
            SessionService.start(this, dispRect.width(), dispRect.height(), settings.scalePct, posture)
            lastSent = sig
        } else if (sig != lastSent || force) {
            lastSent = sig
            Session.link?.sendConfig(dispRect.width(), dispRect.height(), settings.scalePct, posture)
        }
    }

    private fun showMenu() {
        val laptopLabel = when (settings.laptopMode) { "on" -> "Laptop layout: always" ; "off" -> "Laptop layout: never"; else -> "Laptop layout: auto (when half-folded)" }
        val items = arrayOf(laptopLabel, "Make everything bigger", "Make everything smaller", "Leave desktop running", "Shut down Linux")
        AlertDialog.Builder(this).setTitle("Intwin").setItems(items) { _, i ->
            when (i) {
                0 -> { settings.laptopMode = when (settings.laptopMode) { "auto" -> "on"; "on" -> "off"; else -> "auto" }; relayout(true) }
                1 -> { settings.scalePct = (settings.scalePct + 25).coerceAtMost(300); relayout(true) }
                2 -> { settings.scalePct = (settings.scalePct - 25).coerceAtLeast(75); relayout(true) }
                3 -> finish()
                4 -> { SessionService.stop(this) }
            }
        }.show()
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.keyCode == KeyEvent.KEYCODE_BACK || e.keyCode == KeyEvent.KEYCODE_VOLUME_UP || e.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) return super.dispatchKeyEvent(e)
        val code = Evdev.fromAndroid(e.keyCode)
        if (code < 0 || e.repeatCount > 0) return super.dispatchKeyEvent(e)
        Session.link?.key(code, e.action == KeyEvent.ACTION_DOWN)
        return true
    }

    override fun onDestroy() { Session.listener = null; Session.link?.surface = null; super.onDestroy() }
}
