package com.onesignal.notifications.internal.display.impl

import com.onesignal.debug.ILogListener
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class ImageCompletenessTests : FunSpec({
    test("a png that ends with IEND is complete") {
        isCompleteImage(pngSignature + ByteArray(16) + pngIend) shouldBe true
    }

    test("a png with bytes after IEND is complete") {
        isCompleteImage(pngSignature + ByteArray(16) + pngIend + ByteArray(100)) shouldBe true
    }

    test("a png cut off before IEND is incomplete") {
        isCompleteImage(pngSignature + ByteArray(32)) shouldBe false
    }

    test("a jpeg that reaches an end marker is complete") {
        isCompleteImage(jpegSoi + jpegSegment(0xE0) + jpegEoi + byteArrayOf(9, 9)) shouldBe true
    }

    test("a jpeg without the end marker is incomplete") {
        isCompleteImage(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0, 0, 0, 0, 0, 1)) shouldBe false
    }

    test("a jpeg thumbnail end marker does not finish the file") {
        val thumbnail = jpegSoi + jpegEoi
        val body = jpegSoi + jpegSegment(0xE1, thumbnail) + jpegSegment(0xDA) + byteArrayOf(1, 2, 3)
        isCompleteImage(body) shouldBe false
    }

    test("a jpeg scan that reaches the end marker is complete") {
        val entropy = byteArrayOf(1, 0xFF.toByte(), 0, 2, 0xFF.toByte(), 0xD0.toByte(), 3)
        isCompleteImage(jpegSoi + jpegSegment(0xDA) + entropy + jpegEoi) shouldBe true
    }

    test("a gif that ends with the trailer is complete") {
        isCompleteImage(gif()) shouldBe true
    }

    test("a gif with bytes after the trailer is complete") {
        isCompleteImage(gif(trailing = 100)) shouldBe true
    }

    test("a gif with no trailer is complete") {
        isCompleteImage(gif(withTrailer = false)) shouldBe true
    }

    test("a gif image block with no trailer is complete") {
        isCompleteImage(gif(withTrailer = false) + gifImageBlock()) shouldBe true
    }

    test("a gif cut off inside an image block is incomplete") {
        val cutOff = gif(withTrailer = false) + byteArrayOf(0x2C, 0x3B, 0, 0)
        isCompleteImage(cutOff) shouldBe false
    }

    test("a gif with a color table before the trailer is complete") {
        val screen = byteArrayOf(1, 0, 1, 0, 0x80.toByte(), 0, 0)
        val body = "GIF89a".toByteArray(Charsets.US_ASCII) + screen + ByteArray(6) + byteArrayOf(0x3B) + ByteArray(4)
        isCompleteImage(body) shouldBe true
    }

    test("a webp whose bytes cover the RIFF size is complete") {
        isCompleteImage(webp(declaredFileSize = 20, actualSize = 20)) shouldBe true
    }

    test("a webp shorter than its RIFF size is incomplete") {
        isCompleteImage(webp(declaredFileSize = 200, actualSize = 20)) shouldBe false
    }

    test("a bmp whose bytes cover the file size is complete") {
        isCompleteImage(bmp(declaredFileSize = 20, actualSize = 20)) shouldBe true
    }

    test("a bmp shorter than its file size is incomplete") {
        isCompleteImage(bmp(declaredFileSize = 200, actualSize = 20)) shouldBe false
    }

    test("a buffer shorter than a header is incomplete") {
        isCompleteImage(byteArrayOf(1, 2, 3, 4)) shouldBe false
    }

    test("an unrecognized body is left for the decoder") {
        isCompleteImage("not-image".toByteArray(Charsets.US_ASCII)) shouldBe true
    }

    test("a body larger than the cap ends early") {
        val read = readImageBody(ByteArrayInputStream(ByteArray(32)), maxBytes = 16)
        read.endedEarly shouldBe true
        read.bytes.size shouldBe 16
    }

    test("a body within the cap is kept") {
        val read = readImageBody(ByteArrayInputStream(ByteArray(8)), maxBytes = 16)
        read.endedEarly shouldBe false
        read.bytes.size shouldBe 8
    }

    test("a png cut off before IEND is dropped") {
        val body = pngSignature + ByteArray(64)
        val log = captureDownload(body, sendBytes = body.size, advertisedLength = body.size, abort = false)
        log.result shouldBe null
        log.entry shouldContain "ended early"
    }

    test("a png whose connection closes early is dropped") {
        val body = pngSignature + ByteArray(64) + pngIend
        val log = captureDownload(body, sendBytes = 32, advertisedLength = body.size, abort = true)
        log.result shouldBe null
        log.entry shouldContain "ended early"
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

private val jpegSoi = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
private val jpegEoi = byteArrayOf(0xFF.toByte(), 0xD9.toByte())

private fun jpegSegment(
    marker: Int,
    payload: ByteArray = byteArrayOf(),
): ByteArray {
    val length = payload.size + 2
    return byteArrayOf(0xFF.toByte(), marker.toByte(), (length shr 8).toByte(), length.toByte()) + payload
}

private fun gifImageBlock(): ByteArray {
    return byteArrayOf(
        0x2C,
        0,
        0,
        0,
        0,
        1,
        0,
        1,
        0,
        0,
        2,
        2,
        0,
        0,
        0,
    )
}

private fun gif(
    withTrailer: Boolean = true,
    trailing: Int = 0,
): ByteArray {
    val screen = byteArrayOf(1, 0, 1, 0, 0, 0, 0)
    val head = "GIF89a".toByteArray(Charsets.US_ASCII) + screen
    val trailer = if (withTrailer) byteArrayOf(0x3B) else byteArrayOf()
    return head + trailer + ByteArray(trailing)
}

private val pngSignature = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
private val pngIend = byteArrayOf(0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte())

private fun webp(
    declaredFileSize: Int,
    actualSize: Int,
): ByteArray {
    val bytes = ByteArray(actualSize)
    "RIFF".toByteArray(Charsets.US_ASCII).copyInto(bytes)
    le32(declaredFileSize - 8).copyInto(bytes, destinationOffset = 4)
    "WEBP".toByteArray(Charsets.US_ASCII).copyInto(bytes, destinationOffset = 8)
    return bytes
}

private fun bmp(
    declaredFileSize: Int,
    actualSize: Int,
): ByteArray {
    val bytes = ByteArray(actualSize)
    "BM".toByteArray(Charsets.US_ASCII).copyInto(bytes)
    le32(declaredFileSize).copyInto(bytes, destinationOffset = 2)
    return bytes
}

private class DownloadLog(
    val result: android.graphics.Bitmap?,
    val entry: String,
)

private fun captureDownload(
    body: ByteArray,
    sendBytes: Int,
    advertisedLength: Int,
    abort: Boolean,
): DownloadLog {
    val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    val worker =
        thread(isDaemon = true, name = "CutOffImageServer") {
            try {
                server.accept().use { socket ->
                    drainHeaders(socket.getInputStream())
                    val output = socket.getOutputStream()
                    val header =
                        "HTTP/1.1 200 OK\r\nContent-Length: $advertisedLength\r\nConnection: close\r\n\r\n"
                    output.write(header.toByteArray(Charsets.ISO_8859_1))
                    output.write(body, 0, sendBytes.coerceAtMost(body.size))
                    output.flush()
                    if (abort) socket.setSoLinger(true, 0)
                }
            } catch (_: IOException) {
            }
        }
    return try {
        captureLog { NotificationImageDownloader.download("http://127.0.0.1:${server.localPort}/image") }
    } finally {
        server.close()
        worker.join(1_000)
    }
}

private fun captureLog(download: () -> android.graphics.Bitmap?): DownloadLog {
    val previous = Logging.logLevel
    Logging.logLevel = LogLevel.NONE
    var entry = ""
    val listener =
        ILogListener { event ->
            entry = event.entry
        }
    Logging.addListener(listener)
    return try {
        DownloadLog(download(), entry)
    } finally {
        Logging.removeListener(listener)
        Logging.logLevel = previous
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

private fun le32(value: Int): ByteArray {
    return byteArrayOf(
        value.toByte(),
        (value shr 8).toByte(),
        (value shr 16).toByte(),
        (value shr 24).toByte(),
    )
}
