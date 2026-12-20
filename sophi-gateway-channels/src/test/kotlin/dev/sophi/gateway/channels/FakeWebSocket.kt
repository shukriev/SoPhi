package dev.sophi.gateway.channels

import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/** The smallest WebSocket server a test needs: one client at a time, text frames both ways. */
class FakeWebSocket : AutoCloseable {
    private val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
    val url = "ws://127.0.0.1:${server.localPort}/socket"
    val received = LinkedBlockingQueue<String>()
    @Volatile private var out: OutputStream? = null
    @Volatile private var socket: Socket? = null
    @Volatile var connections = 0
    var onOpen: (FakeWebSocket) -> Unit = {}

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { serve(s) }
            }
        }
    }

    private fun serve(s: Socket) {
        val input = DataInputStream(s.getInputStream())
        val headers = generateSequence { input.readLine()?.takeIf { it.isNotEmpty() } }.toList()   // ASCII headers
        val key = headers.first { it.lowercase().startsWith("sec-websocket-key:") }.substringAfter(':').trim()
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
        s.getOutputStream().write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
        socket = s; out = s.getOutputStream(); connections++
        onOpen(this)
        runCatching {
            while (true) {
                val b0 = input.readUnsignedByte()
                val b1 = input.readUnsignedByte()
                var len = (b1 and 0x7f).toLong()
                if (len == 126L) len = input.readUnsignedShort().toLong() else if (len == 127L) len = input.readLong()
                val mask = ByteArray(4).also { if (b1 and 0x80 != 0) input.readFully(it) }
                val data = ByteArray(len.toInt()).also { input.readFully(it) }
                for (i in data.indices) data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
                when (b0 and 0x0f) {
                    1 -> received += data.decodeToString()
                    8 -> { s.close(); return }
                }
            }
        }
    }

    @Synchronized
    fun send(text: String) {
        val data = text.toByteArray()
        val o = out ?: error("no client")
        o.write(0x81)
        if (data.size < 126) o.write(data.size) else { o.write(126); o.write(data.size shr 8); o.write(data.size and 0xff) }
        o.write(data); o.flush()
    }

    fun drop() = socket?.close()
    override fun close() { server.close(); socket?.close() }
}
