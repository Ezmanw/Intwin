package dev.intwin

import android.content.Context
import java.io.File

/**
 * Runs the Debian image with proot (a userspace chroot): no root needed.
 * The proot binary ships inside the APK as a native library, which is the one
 * place Android lets an app execute code from.
 */
object Proot {
    private fun libDir(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir)
    fun available(ctx: Context) = File(libDir(ctx), "libproot.so").canExecute()

    fun launch(ctx: Context, s: Settings, w: Int, h: Int, scale: Int, posture: Int): Process {
        val lib = libDir(ctx)
        s.runDir.mkdirs()
        File(s.runDir, "display.env").writeText(
            "INTWIN_WIDTH=$w\nINTWIN_HEIGHT=$h\nINTWIN_SCALE_PCT=$scale\nINTWIN_POSTURE=" +
                (Posture.values().first { it.wire == posture }.name.lowercase()) + "\n")
        val tmp = File(ctx.cacheDir, "proot").apply { mkdirs() }
        val root = s.rootfs
        File(root, "tmp").mkdirs(); File(root, "run/user/1000").mkdirs()
        val cmd = listOf(
            File(lib, "libproot.so").path,
            "--kill-on-exit", "--link2symlink", "--sysvipc", "-L",
            "-i", "1000:1000",
            "-r", root.path,
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", "${File(root, "tmp").path}:/dev/shm",
            "-b", "${s.runDir.path}:/run/intwin",
            "-w", "/home/intwin",
            "/usr/bin/env", "-i",
            "HOME=/home/intwin", "USER=intwin", "LOGNAME=intwin", "SHELL=/bin/bash",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "LANG=C.UTF-8", "TMPDIR=/tmp",
            "/usr/local/bin/intwin-session")
        return ProcessBuilder(cmd).redirectErrorStream(true).apply {
            environment()["PROOT_TMP_DIR"] = tmp.path
            environment()["PROOT_LOADER"] = File(lib, "libproot-loader.so").path
            environment()["LD_LIBRARY_PATH"] = lib.path
        }.start()
    }
}

/** Friendly description of the GPU path we will use. Apps may open these nodes without root. */
data class GpuInfo(val title: String, val detail: String, val accelerated: Boolean)

object GpuProbe {
    fun detect(): GpuInfo = when {
        File("/dev/kgsl-3d0").exists() -> GpuInfo("Adreno GPU (Snapdragon)",
            "Full hardware acceleration via Turnip + Zink.", true)
        File("/dev/dri").list()?.any { it.startsWith("renderD") } == true -> GpuInfo("GPU with kernel DRM driver",
            "Hardware acceleration via the open-source Mesa driver.", true)
        File("/dev/mali0").exists() -> GpuInfo("Mali GPU",
            "Your phone uses Arm's Android-only Mali driver, which Linux can't use yet. " +
                "Intwin will use fast software rendering instead.", false)
        else -> GpuInfo("GPU not detected",
            "Intwin will use software rendering. It still works, just slower.", false)
    }
}
