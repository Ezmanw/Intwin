package dev.intwin

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.io.File
import kotlin.concurrent.thread

/** Process-wide session state shared between the service and the activities. */
object Session {
    enum class State { STOPPED, STARTING, RUNNING, FAILED }
    @Volatile var state = State.STOPPED
    @Volatile var link: BridgeLink? = null
    @Volatile var error: String? = null
    @Volatile var listener: (() -> Unit)? = null
    fun set(s: State, err: String? = null) { state = s; error = err; listener?.invoke() }
}

/**
 * Keeps the Linux session alive in the background (foreground service +
 * wake lock) and owns the root process that runs the chroot.
 */
class SessionService : Service() {
    private var proc: Process? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        if (i?.action == ACTION_STOP) { stopSession(); return START_NOT_STICKY }
        startForeground(1, notification())
        if (Session.state == Session.State.STARTING || Session.state == Session.State.RUNNING) return START_NOT_STICKY
        val w = i?.getIntExtra("w", 1080) ?: 1080
        val h = i?.getIntExtra("h", 2400) ?: 2400
        val scale = i?.getIntExtra("scale", 150) ?: 150
        val posture = i?.getIntExtra("posture", 0) ?: 0
        Session.set(Session.State.STARTING)
        wake = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "intwin:session").apply { acquire() }
        thread(name = "intwin-session") { run(w, h, scale, posture) }
        return START_NOT_STICKY
    }

    private fun run(w: Int, h: Int, scale: Int, posture: Int) {
        val s = Settings(this)
        try {
            val script = File(filesDir, "intwin-launch.sh")
            assets.open("intwin-launch.sh").use { i -> script.outputStream().use { i.copyTo(it) } }
            val link = BridgeLink(s.runDir).also { it.start() }
            Session.link = link
            val cmd = "sh '${script.absolutePath}' '${s.rootfs.absolutePath}' '${s.runDir.absolutePath}' ${w}x$h $scale $posture"
            val p = RootShell.start(cmd); proc = p
            link.onConnectionChanged = { up -> if (up) Session.set(Session.State.RUNNING) }
            s.logFile.outputStream().use { log -> p.inputStream.copyTo(log) }
            val code = p.waitFor()
            if (Session.state != Session.State.STOPPED)
                Session.set(if (code == 0) Session.State.STOPPED else Session.State.FAILED,
                    if (code == 0) null else friendlyError(code, s))
            link.stop()
        } catch (e: Exception) {
            Session.set(Session.State.FAILED, e.message)
        } finally {
            Session.link = null
            wake?.let { if (it.isHeld) it.release() }
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
        }
    }

    private fun friendlyError(code: Int, s: Settings): String = when (code) {
        2 -> "The Linux system image is missing. Open Intwin and run setup again."
        3 -> "Couldn't connect Linux to your device's hardware. Your root manager may have blocked it."
        else -> "Linux stopped unexpectedly (code $code). Use “Share diagnostics” on the home screen so it can be fixed."
    }

    private fun stopSession() {
        Session.set(Session.State.STOPPED)
        Thread { RootShell.run("pkill -f intwin-bridge; pkill -f 'intwin-launch.sh'", 10); proc?.destroy() }.start()
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("session", "Linux session", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, DesktopActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, SessionService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, "session")
            .setSmallIcon(android.R.drawable.ic_menu_manage).setContentTitle("Linux is running")
            .setContentText("Tap to open your desktop").setContentIntent(open).setOngoing(true)
            .addAction(0, "Stop", stop).build()
    }

    override fun onDestroy() { wake?.let { if (it.isHeld) it.release() } }

    companion object {
        const val ACTION_STOP = "dev.intwin.STOP"
        fun start(ctx: Context, w: Int, h: Int, scale: Int, posture: Posture) =
            ctx.startForegroundService(Intent(ctx, SessionService::class.java)
                .putExtra("w", w).putExtra("h", h).putExtra("scale", scale).putExtra("posture", posture.wire))
        fun stop(ctx: Context) = ctx.startService(Intent(ctx, SessionService::class.java).setAction(ACTION_STOP))
    }
}
