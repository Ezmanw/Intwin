package dev.intwin

import android.net.Uri
import android.system.Os
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Downloads (resumable), verifies and unpacks the Debian system image. */
class Installer(private val s: Settings) {
    class InstallException(val title: String, val help: String) : Exception("$title: $help")

    fun interface Progress { fun update(phase: String, fraction: Float) }

    @Volatile var cancelled = false

    fun freeSpaceOk(neededBytes: Long = 6L shl 30): Boolean = s.ctx.filesDir.usableSpace > neededBytes

    fun download(p: Progress) {
        val f = s.downloadFile; f.parentFile!!.mkdirs()
        val url = s.imageUrl
        var have = if (f.exists()) f.length() else 0L
        val c = open(url, have)
        try {
            when (c.responseCode) {
                200 -> { have = 0 }
                206 -> {}
                416 -> { return }
                else -> throw InstallException("Download failed (HTTP ${c.responseCode})",
                    "The system image wasn't found. Check your connection, or set another address under ⋮ → Advanced.")
            }
            val total = have + c.contentLengthLong
            RandomAccessFile(f, "rw").use { raf ->
                if (have == 0L) raf.setLength(0)
                raf.seek(have)
                val buf = ByteArray(256 * 1024)
                var done = have
                c.inputStream.use { ins ->
                    while (true) {
                        if (cancelled) throw InstallException("Paused", "Tap the button to resume where you left off.")
                        val n = ins.read(buf); if (n < 0) break
                        raf.write(buf, 0, n); done += n
                        p.update("Downloading", if (total > 0) done.toFloat() / total else 0f)
                    }
                }
            }
        } catch (e: java.io.IOException) {
            throw InstallException("Connection lost", "Your download is saved — tap the button to continue.")
        } finally { c.disconnect() }
        verify(f, url, p)
    }

    private fun open(url: String, from: Long): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000; readTimeout = 30000; instanceFollowRedirects = true
            if (from > 0) setRequestProperty("Range", "bytes=$from-")
        }

    private fun verify(f: File, url: String, p: Progress) {
        val expected = try {
            val c = open("$url.sha256", 0)
            if (c.responseCode == 200) c.inputStream.bufferedReader().readText().trim().split(Regex("\\s+"))[0] else null
        } catch (_: Exception) { null } ?: return   // no checksum published: skip
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val b = ByteArray(1 shl 20); var done = 0L; val total = f.length()
            while (true) { val n = ins.read(b); if (n < 0) break; md.update(b, 0, n); done += n
                p.update("Checking download", done.toFloat() / total) }
        }
        val got = md.digest().joinToString("") { "%02x".format(it) }
        if (!got.equals(expected, true)) {
            f.delete()
            throw InstallException("Download was corrupted", "It has been removed. Tap the button to download again.")
        }
    }

    fun importFrom(uri: Uri, p: Progress) {
        val f = s.downloadFile; f.parentFile!!.mkdirs()
        val total = s.ctx.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1
        s.ctx.contentResolver.openInputStream(uri)!!.use { ins -> f.outputStream().use { out ->
            val b = ByteArray(1 shl 20); var done = 0L
            while (true) { val n = ins.read(b); if (n < 0) break; out.write(b, 0, n); done += n
                p.update("Copying file", if (total > 0) done.toFloat() / total else 0f) }
        } }
    }

    /** Unpack the tarball. Ownership is fixed up afterwards with a single root call. */
    fun extract(p: Progress) {
        val dest = s.rootfs
        RootShell.run("rm -rf '${dest.absolutePath}'", 300)
        dest.mkdirs()
        val src = s.downloadFile
        val total = src.length().toFloat()
        val counted = CountingStream(src.inputStream().buffered(1 shl 20))
        val dirModes = ArrayList<Pair<File, Int>>()
        try {
            TarArchiveInputStream(ZstdCompressorInputStream(counted)).use { tar ->
                var e: TarArchiveEntry? = tar.nextEntry as TarArchiveEntry?
                var tick = 0
                while (e != null) {
                    if (cancelled) throw InstallException("Paused", "Setup was cancelled.")
                    val out = File(dest, e.name.removePrefix("./"))
                    when {
                        e.isDirectory -> { out.mkdirs(); Os.chmod(out.path, 0b111_000_000); dirModes += out to e.mode }
                        e.isSymbolicLink -> { out.parentFile?.mkdirs(); out.delete(); Os.symlink(e.linkName, out.path) }
                        e.isLink -> { out.parentFile?.mkdirs(); out.delete()
                            Os.link(File(dest, e.linkName.removePrefix("./")).path, out.path) }
                        e.isFile -> {
                            out.parentFile?.mkdirs()
                            out.outputStream().use { tar.copyTo(it) }
                            Os.chmod(out.path, e.mode and 0xFFF)
                        }
                    }
                    if (++tick % 200 == 0) p.update("Installing Linux", counted.count / total)
                    e = tar.nextEntry as TarArchiveEntry?
                }
            }
        } catch (ex: InstallException) { throw ex
        } catch (ex: Exception) {
            throw InstallException("Couldn't unpack the system image",
                "${ex.message ?: ex.javaClass.simpleName}. Try downloading it again.")
        }
        for ((d, m) in dirModes.asReversed()) try { Os.chmod(d.path, m and 0xFFF) } catch (_: Exception) {}

        p.update("Finishing up", 1f)
        val r = RootShell.run(
            "chown -R 0:0 '${dest.absolutePath}' && " +
            "chown -R 1000:1000 '${dest.absolutePath}/home/intwin' && " +
            "chmod 755 '${dest.absolutePath}' && touch '${dest.absolutePath}/.intwin-installed'", 600)
        if (!r.ok) throw InstallException("Root access was denied", "Allow Intwin in your root manager (Magisk / KernelSU) and try again.")
        s.downloadFile.delete()
    }

    private class CountingStream(ins: InputStream) : FilterInputStream(ins) {
        @Volatile var count = 0L
        override fun read(): Int = super.read().also { if (it >= 0) count++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) count += it }
    }
}
