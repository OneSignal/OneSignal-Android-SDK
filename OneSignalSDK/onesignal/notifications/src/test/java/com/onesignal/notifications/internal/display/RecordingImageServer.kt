package com.onesignal.notifications.internal.display

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Loopback HTTP server for tests whose code downloads images with `URL.openConnection()`.
 *
 * Answers 404 so callers skip bitmap decoding and still build the notification. Records each
 * request before writing the response, so [requests] is complete once the download call returns.
 */
internal class RecordingImageServer : Closeable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val recorded = CopyOnWriteArrayList<String>()

    private val acceptor =
        thread(isDaemon = true, name = "RecordingImageServer") {
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val requestLine = input.readLine() ?: return@use
                        while (!input.readLine().isNullOrEmpty()) {
                            // Drain request headers before replying so closing
                            // the socket does not reset the client.
                        }
                        recorded += requestLine
                        socket.getOutputStream().apply {
                            write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            flush()
                        }
                    }
                } catch (_: IOException) {
                    // close() ends the blocking accept this way.
                }
            }
        }

    val requests: List<String>
        get() = recorded.toList()

    fun url(path: String): String = "http://127.0.0.1:${server.localPort}/$path"

    override fun close() {
        server.close()
        acceptor.join(CLOSE_WAIT_MS)
    }

    private companion object {
        const val CLOSE_WAIT_MS = 1_000L
    }
}
