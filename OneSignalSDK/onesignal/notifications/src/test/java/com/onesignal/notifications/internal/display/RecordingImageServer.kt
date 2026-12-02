package com.onesignal.notifications.internal.display

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * A loopback HTTP server that records the request line of everything it is asked for and answers
 * 404. Notification images are downloaded with a bare `URL.openConnection()`, which has no seam to
 * mock, so the way to prove an image was or was not requested is to look at the wire.
 *
 * The 404 is deliberate. The caller treats it as a failed download and builds the notification
 * without the image, so the tests need no real bitmap.
 *
 * A request is recorded before it is answered, and the download blocks until the answer arrives.
 * So once the call under test has returned, [requests] is complete and can be asserted without waiting.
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
                            // Skip the headers; a GET has no body to drain.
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

    /** The request lines received so far, in order, such as `GET /big.png HTTP/1.1`. */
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
