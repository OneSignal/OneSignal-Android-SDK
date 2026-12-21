package com.onesignal.notifications.internal.display.impl

import com.onesignal.debug.ILogListener
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import kotlin.concurrent.thread

class NotificationImageDownloaderTests : FunSpec({
    test("a body within the cap is read whole") {
        val body = ByteArray(20_000) { it.toByte() }
        NotificationImageDownloader.readBody(ByteArrayInputStream(body), maxBytes = body.size)!!.toList() shouldBe body.toList()
    }

    test("a body over the cap is not kept") {
        NotificationImageDownloader.readBody(ByteArrayInputStream(ByteArray(32)), maxBytes = 16) shouldBe null
    }

    test("a read that fails is not swallowed") {
        shouldThrow<IOException> {
            NotificationImageDownloader.readBody(FailingStream(bytesBeforeFailure = 10), maxBytes = 1_000)
        }
    }

    test("a connection that closes early fails the read") {
        ImageServer(ByteArray(64), sendBytes = 32, abort = true).use { server ->
            shouldThrow<IOException> {
                URL(server.url).openConnection().getInputStream().use {
                    NotificationImageDownloader.readBody(it, maxBytes = 1_000)
                }
            }
        }
    }

    test("a download over the cap is dropped with its own message") {
        val previous = Logging.logLevel
        Logging.logLevel = LogLevel.NONE
        var entry = ""
        val listener = ILogListener { entry = it.entry }
        Logging.addListener(listener)
        try {
            ImageServer(ByteArray(32), sendBytes = 32, abort = false).use { server ->
                NotificationImageDownloader.download(server.url, maxBytes = 16) shouldBe null
            }
        } finally {
            Logging.removeListener(listener)
            Logging.logLevel = previous
        }
        entry shouldContain "larger than 16 bytes"
    }

    test("a download that never connects is dropped") {
        val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = closed.localPort
        closed.close()
        val previous = Logging.logLevel
        Logging.logLevel = LogLevel.NONE
        try {
            NotificationImageDownloader.download("http://127.0.0.1:$port/image") shouldBe null
        } finally {
            Logging.logLevel = previous
        }
    }
})

private class FailingStream(
    private val bytesBeforeFailure: Int,
) : InputStream() {
    private var position = 0

    override fun read(): Int {
        if (position >= bytesBeforeFailure) throw IOException("unexpected end of stream")
        position++
        return 0
    }
}

private class ImageServer(
    body: ByteArray,
    sendBytes: Int,
    abort: Boolean,
) : Closeable {
    private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    private val worker =
        thread(isDaemon = true, name = "ImageServer") {
            try {
                server.accept().use { socket ->
                    drainHeaders(socket.getInputStream())
                    val output = socket.getOutputStream()
                    val header = "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                    output.write(header.toByteArray(Charsets.ISO_8859_1))
                    output.write(body, 0, sendBytes.coerceAtMost(body.size))
                    output.flush()
                    if (abort) socket.setSoLinger(true, 0)
                }
            } catch (_: IOException) {
            }
        }

    val url = "http://127.0.0.1:${server.localPort}/image"

    override fun close() {
        server.close()
        worker.join(1_000)
    }
}

private fun drainHeaders(input: InputStream) {
    var matched = 0
    val end = byteArrayOf(13, 10, 13, 10)
    while (matched < end.size) {
        val value = input.read()
        if (value < 0) return
        matched = if (value.toByte() == end[matched]) matched + 1 else if (value.toByte() == end[0]) 1 else 0
    }
}
