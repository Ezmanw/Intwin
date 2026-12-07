package dev.intwin

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import android.view.Surface
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/**
 * Unix-socket server the Linux-side bridge connects to. Sends input/config
 * to Linux, receives "a frame is ready" notifications and blits them.
 * The socket lives in the app's private directory, so no other app can
 * inject input into the session.
 */
class BridgeLink(private val runDir: File) {
    @Volatile var surface: Surface? = null
    @Volatile var connected = false
    @Volatile var onConnectionChanged: ((Boolean) -> Unit)? = null
    @Volatile var onFirstFrame: (() -> Unit)? = null

    private var server: LocalServerSocket? = null
    @Volatile private var client: LocalSocket? = null
    @Volatile private var running = false
    @Volatile var gotFrame = false
    private val fbPath get() = File(runDir, "fb").absolutePath

    fun start() {
        running = true
        runDir.mkdirs()
        Os.chmod(runDir.absolutePath, 0b111_111_111)
        val path = File(runDir, "ctl.sock")
        path.delete()
        val s = LocalSocket()
        s.bind(LocalSocketAddress(path.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
        Os.chmod(path.absolutePath, 0b110_110_110)
        server = LocalServerSocket(s.fileDescriptor)
        thread(name = "intwin-link", isDaemon = true) { acceptLoop() }
    }

    private fun acceptLoop() {
        while (running) {
            try {
                val c = server!!.accept()
                client = c
                connected = true
                gotFrame = false
                onConnectionChanged?.invoke(true)
                readLoop(c)
            } catch (_: IOException) {
            } finally {
                client = null
                if (connected) { connected = false; onConnectionChanged?.invoke(false) }
            }
        }
    }

    private fun readLoop(c: LocalSocket) {
        val din = DataInputStream(c.inputStream)
        val buf = ByteArray(Proto.MSG_SIZE)
        while (running) {
            din.readFully(buf)
            val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
            val type = bb.int; val a = bb.int; val b = bb.int; val cc = bb.int
            if (type == Proto.FRAME) {
                val s = surface
                if (s != null && s.isValid) Native.blit(s, fbPath, a, b, cc)
                if (!gotFrame) { gotFrame = true; onFirstFrame?.invoke() }
            }
        }
    }

    @Synchronized
    fun send(type: Int, a: Int = 0, b: Int = 0, c: Int = 0, d: Int = 0) {
        val out = client?.outputStream ?: return
        try { out.write(Proto.encode(type, a, b, c, d)) } catch (_: IOException) {}
    }

    fun sendConfig(w: Int, h: Int, scalePct: Int, posture: Posture) =
        send(Proto.CONFIG, w, h, scalePct, posture.wire)

    fun key(evdev: Int, down: Boolean) = send(Proto.KEY, evdev, if (down) 1 else 0)

    fun stop() {
        running = false
        try { client?.close() } catch (_: IOException) {}
        try { server?.close() } catch (_: IOException) {}
    }
}

object Native {
    init { System.loadLibrary("intwin") }
    external fun blit(surface: Surface, path: String, w: Int, h: Int, slot: Int): Boolean
}
