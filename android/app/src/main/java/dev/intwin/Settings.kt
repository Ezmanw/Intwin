package dev.intwin

import android.content.Context
import android.content.SharedPreferences
import java.io.File

/** Paths + user preferences in one place. */
class Settings(val ctx: Context) {
    private val p: SharedPreferences = ctx.getSharedPreferences("intwin", Context.MODE_PRIVATE)

    val rootfs: File get() = File(ctx.filesDir, "rootfs")
    val runDir: File get() = File(ctx.filesDir, "run")
    val downloadFile: File get() = File(ctx.filesDir, "dl/rootfs.tar.zst")
    val installedMarker: File get() = File(rootfs, ".intwin-installed")
    val logFile: File get() = File(ctx.filesDir, "session.log")
    val installed get() = installedMarker.exists()

    var imageUrl: String
        get() = p.getString("url", DEFAULT_URL)!!
        set(v) = p.edit().putString("url", v.ifBlank { DEFAULT_URL }).apply()

    /** UI size as percent (100 = normal). Default derived from the screen density. */
    var scalePct: Int
        get() = p.getInt("scale", defaultScale())
        set(v) = p.edit().putInt("scale", v).apply()

    /** auto = follow the fold sensor, on = always show laptop layout, off = never. */
    var laptopMode: String
        get() = p.getString("laptop", "auto")!!
        set(v) = p.edit().putString("laptop", v).apply()

    private fun defaultScale(): Int {
        val dpi = ctx.resources.displayMetrics.densityDpi
        return (((dpi / 160.0) * 100 * 0.6) / 25).toInt().coerceIn(3, 8) * 25
    }

    companion object {
        const val DEFAULT_URL =
            "https://github.com/Ezmanw/Intwin/releases/latest/download/intwin-rootfs-arm64.tar.zst"
    }
}
