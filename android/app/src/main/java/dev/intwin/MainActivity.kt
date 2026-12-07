package dev.intwin

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import kotlin.concurrent.thread

/**
 * Guided setup: every screen state has ONE obvious button.
 *   1. Root check  2. GPU check  3. Download system  4. Start
 */
class MainActivity : AppCompatActivity() {
    private lateinit var s: Settings
    private lateinit var steps: LinearLayout
    private lateinit var primary: Button
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private val installer by lazy { Installer(s) }

    private var root: Boolean? = null
    private var gpu: GpuInfo? = null
    @Volatile private var busy = false
    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@registerForActivityResult
        runInstall { installer.importFrom(uri, ::report); installer.extract(::report) }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        s = Settings(this)
        if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(android.Manifest.permission.POST_NOTIFICATIONS)

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(40), dp(24), dp(24)) }
        col.addView(text("Intwin", 38f, bold = true, color = Color.WHITE))
        col.addView(text("A full Linux desktop on your phone, with GPU acceleration. It switches to laptop mode when you half-fold your device.", 15f, color = Color.rgb(160, 172, 186)).apply { setPadding(0, dp(6), 0, dp(24)) })
        steps = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(steps)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000; visibility = View.GONE }
        col.addView(progress, LinearLayout.LayoutParams(-1, dp(8)).apply { topMargin = dp(16) })
        status = text("", 14f, color = Color.rgb(160, 172, 186)).apply { setPadding(0, dp(8), 0, 0) }
        col.addView(status)
        primary = Button(this).apply { textSize = 18f; isAllCaps = false; setTextColor(Color.rgb(16, 20, 24))
            background = rounded(Color.rgb(61, 174, 233), dp(16).toFloat()); setPadding(dp(16), dp(18), dp(16), dp(18)) }
        col.addView(primary, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(24) })
        col.addView(link("Import a system image file instead") { pickFile.launch(arrayOf("*/*")) })
        col.addView(link("Settings & advanced") { advanced() })
        col.addView(link("Share diagnostics (for bug reports)") { shareDiagnostics() })
        setContentView(ScrollView(this).apply { setBackgroundColor(Color.rgb(16, 20, 24)); addView(col) })
    }

    override fun onResume() {
        super.onResume()
        Session.listener = { runOnUiThread { render() } }
        render()
        if (root == null) checkEnvironment()
    }

    override fun onPause() { Session.listener = null; super.onPause() }

    private fun checkEnvironment() {
        thread {
            val r = RootShell.hasRoot()
            val g = if (r) GpuProbe.detect() else null
            runOnUiThread { root = r; gpu = g; render() }
        }
    }

    private fun render() {
        steps.removeAllViews()
        steps.addView(step(
            if (root == true) Mark.OK else if (root == false) Mark.BAD else Mark.WAIT,
            "Root access",
            when (root) {
                true -> "Granted."
                false -> "Not available. Intwin needs root (Magisk or KernelSU) to give Linux direct access to your GPU and touchscreen. Tap “Check again” after installing it and allowing Intwin."
                null -> "Checking… approve the pop-up from your root manager."
            }))
        steps.addView(step(
            if (gpu == null) Mark.WAIT else if (gpu!!.accelerated) Mark.OK else Mark.WARN,
            "Graphics", gpu?.let { "${it.title}. ${it.detail}" } ?: "Checks after root is granted."))
        steps.addView(step(
            if (s.installed) Mark.OK else Mark.TODO, "Linux system",
            if (s.installed) "Debian with KDE Plasma is installed." else "Debian + KDE Plasma (about 700 MB download, ~3 GB on disk)."))

        progress.visibility = if (busy) View.VISIBLE else View.GONE
        val running = Session.state == Session.State.RUNNING || Session.state == Session.State.STARTING
        when {
            busy -> { primary.isEnabled = false }
            root != true -> { primary.isEnabled = root != null; primary.text = "Check again"; primary.setOnClickListener { root = null; gpu = null; render(); checkEnvironment() } }
            !s.installed -> { primary.isEnabled = true; primary.text = "Download & set up Linux"; primary.setOnClickListener { confirmDownload() } }
            running -> { primary.isEnabled = true; primary.text = "Open Linux"; primary.setOnClickListener { open() } }
            else -> { primary.isEnabled = true; primary.text = "Start Linux"; primary.setOnClickListener { open() } }
        }
        if (!busy) status.text = if (Session.state == Session.State.FAILED) "Last run failed: ${Session.error}" else ""
    }

    private fun open() = startActivity(Intent(this, DesktopActivity::class.java))

    private fun confirmDownload() {
        if (!installer.freeSpaceOk()) {
            AlertDialog.Builder(this).setTitle("Not enough space").setMessage("Intwin needs about 4 GB free. Free up some space and try again.").setPositiveButton("OK", null).show(); return
        }
        val metered = (getSystemService(ConnectivityManager::class.java)).let { cm ->
            cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true }
        if (metered) AlertDialog.Builder(this).setTitle("You're not on Wi-Fi")
            .setMessage("This is a large download (about 700 MB). Continue on mobile data?")
            .setPositiveButton("Download anyway") { _, _ -> startInstall() }.setNegativeButton("Cancel", null).show()
        else startInstall()
    }

    private fun startInstall() = runInstall { installer.download(::report); installer.extract(::report) }

    private fun runInstall(work: () -> Unit) {
        busy = true; installer.cancelled = false; render()
        thread {
            var err: Installer.InstallException? = null
            try { work() } catch (e: Installer.InstallException) { err = e } catch (e: Exception) { err = Installer.InstallException("Something went wrong", e.message ?: "") }
            runOnUiThread {
                busy = false; render()
                err?.let { AlertDialog.Builder(this).setTitle(it.title).setMessage(it.help).setPositiveButton("OK", null).show() }
            }
        }
    }

    private fun report(phase: String, f: Float) = runOnUiThread {
        progress.progress = (f * 1000).toInt(); status.text = "$phase… ${(f * 100).toInt()}%"
    }

    private fun advanced() {
        val url = EditText(this).apply { setText(s.imageUrl); setSingleLine(); setPadding(dp(20), dp(12), dp(20), dp(12)) }
        AlertDialog.Builder(this).setTitle("System image address")
            .setMessage("Leave as is unless you build your own image.").setView(url)
            .setPositiveButton("Save") { _, _ -> s.imageUrl = url.text.toString().trim() }
            .setNeutralButton("Reinstall Linux") { _, _ -> RootShell.run("rm -rf '${s.rootfs.absolutePath}'", 300); render() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun shareDiagnostics() {
        thread {
            val log = runCatching { s.logFile.readText().takeLast(6000) }.getOrDefault("(no session log yet)")
            val gpuStatus = RootShell.run("cat '${s.runDir.absolutePath}/gpu.status' 2>/dev/null").out
            val txt = "Intwin ${BuildConfigVersion}\n${Build.MANUFACTURER} ${Build.MODEL} (${Build.SOC_MODEL}) Android ${Build.VERSION.RELEASE}\n" +
                "root=$root gpu=${gpu?.title}\n$gpuStatus\n\n$log"
            runOnUiThread { startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, txt), "Share diagnostics")) }
        }
    }

    // ---- tiny UI helpers -------------------------------------------------
    private val BuildConfigVersion get() = packageManager.getPackageInfo(packageName, 0).versionName
    private enum class Mark(val sym: String, val color: Int) {
        OK("✓", Color.rgb(80, 200, 120)), BAD("✕", Color.rgb(240, 100, 100)), WARN("!", Color.rgb(240, 190, 70)),
        WAIT("…", Color.rgb(160, 172, 186)), TODO("•", Color.rgb(61, 174, 233))
    }
    private fun step(m: Mark, title: String, body: String): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; setPadding(dp(16), dp(14), dp(16), dp(14)); background = rounded(Color.rgb(27, 34, 42), dp(14).toFloat())
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) }
        addView(text(m.sym, 22f, bold = true, color = m.color).apply { gravity = Gravity.CENTER; minWidth = dp(34) })
        addView(LinearLayout(context).apply { orientation = LinearLayout.VERTICAL
            addView(text(title, 16f, bold = true, color = Color.WHITE)); addView(text(body, 14f, color = Color.rgb(160, 172, 186))) })
    }
    private fun text(t: String, size: Float, bold: Boolean = false, color: Int = Color.WHITE) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD }
    private fun link(t: String, onClick: () -> Unit) = text(t, 14f, color = Color.rgb(61, 174, 233)).apply {
        setPadding(0, dp(16), 0, 0); setOnClickListener { onClick() } }
    private fun rounded(c: Int, r: Float) = GradientDrawable().apply { setColor(c); cornerRadius = r }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
