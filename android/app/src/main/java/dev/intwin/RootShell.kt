package dev.intwin

import java.util.concurrent.TimeUnit

/** Tiny helper around `su`. Root is needed for chroot + direct GPU/input access. */
object RootShell {
    data class Result(val code: Int, val out: String) { val ok get() = code == 0 }

    fun run(cmd: String, timeoutSec: Long = 20): Result = try {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) { p.destroyForcibly(); Result(-1, "timed out") }
        else Result(p.exitValue(), out.trim())
    } catch (e: Exception) { Result(-1, e.message ?: "su not available") }

    fun start(cmd: String): Process =
        ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()

    /** True when `su` works and really gives uid 0. Triggers the root-manager prompt. */
    fun hasRoot(): Boolean = run("id -u", 60).let { it.ok && it.out.lines().last() == "0" }
}

/** Friendly description of the GPU path we will use. */
data class GpuInfo(val title: String, val detail: String, val accelerated: Boolean)

object GpuProbe {
    fun detect(): GpuInfo {
        val r = RootShell.run("ls /dev/kgsl-3d0 /dev/mali0 /dev/dri 2>/dev/null")
        val s = r.out
        return when {
            "kgsl-3d0" in s -> GpuInfo("Adreno GPU (Snapdragon)",
                "Full hardware acceleration via Turnip + Zink.", true)
            "renderD" in s -> GpuInfo("GPU with kernel DRM driver",
                "Hardware acceleration via the open-source Mesa driver.", true)
            "mali0" in s -> GpuInfo("Mali GPU",
                "Your phone uses Arm's Android-only Mali driver, which Linux can't use yet. " +
                    "Intwin will use fast software rendering instead.", false)
            else -> GpuInfo("No GPU interface found",
                "Intwin will use software rendering. It will still work, just slower.", false)
        }
    }
}
