package com.onesignal.notifications.internal.display.impl

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class NotificationImageDownloaderTest {
    private lateinit var png: ByteArray
    private lateinit var jpeg: ByteArray

    @Before
    fun setUp() {
        png = noisyImage(Bitmap.CompressFormat.PNG)
        jpeg = noisyImage(Bitmap.CompressFormat.JPEG)
        grantNotifications()
    }

    @Test
    fun platformDecoderReturnsPartialBitmapForTruncatedPng() {
        val limit = png.size / 10
        val fromStream = BitmapFactory.decodeStream(PrefixStream(png, limit))
        val fromBytes = BitmapFactory.decodeByteArray(png, 0, limit)
        Log.i(TAG, "pngBytes=${png.size} streamBlank=${fromStream?.let { blankRows(it) }} byteBlank=${fromBytes?.let { blankRows(it) }}")

        assertNotNull(fromStream)
        assertNotNull(fromBytes)
        assertEquals(IMAGE_HEIGHT, fromStream!!.height)
        assertTrue(blankRows(fromStream) > fromStream.height / 2)
        assertTrue(blankRows(fromBytes!!) > fromBytes.height / 2)

        val thrown = BitmapFactory.decodeStream(ThrowingPrefixStream(png, limit))
        assertNotNull(thrown)
        assertTrue(blankRows(thrown!!) > thrown.height / 2)
    }

    @Test
    fun truncatedDownloadIsResizedAndFullDownloadIsShown() {
        val full = download(png, sendBytes = png.size, advertisedLength = png.size, abort = false)
        assertNotNull(full)
        assertEquals(IMAGE_WIDTH, full!!.width)
        assertEquals(IMAGE_HEIGHT, full.height)
        assertEquals(0, blankRows(full))

        val shortBody = png.size / 10
        val trimmed = download(png, sendBytes = shortBody, advertisedLength = shortBody, abort = false)
        assertFitted(trimmed)
        assertFitted(download(png, sendBytes = shortBody, advertisedLength = png.size, abort = false))
        assertFitted(download(png, sendBytes = png.size / 2, advertisedLength = png.size / 2, abort = false))
        val aborted = download(png, sendBytes = shortBody, advertisedLength = png.size, abort = true)
        if (aborted != null) assertFitted(aborted)

        val fullJpeg = download(jpeg, sendBytes = jpeg.size, advertisedLength = jpeg.size, abort = false)
        assertNotNull(fullJpeg)
        assertEquals(0, blankRows(fullJpeg!!))
        val shortJpeg = download(jpeg, sendBytes = jpeg.size / 10, advertisedLength = jpeg.size / 10, abort = false)
        if (shortJpeg != null) assertEquals(0, blankRows(shortJpeg))

        post(1, "Before", "Partial image keeps the blank rows", BitmapFactory.decodeByteArray(png, 0, shortBody))
        post(2, "After", "Incomplete image is dropped", null)
        post(3, "Resize", "Arrived rows scaled to fill", trimmed)
    }

    private fun assertFitted(bitmap: Bitmap?) {
        assertNotNull(bitmap)
        assertEquals(IMAGE_WIDTH, bitmap!!.width)
        assertEquals(IMAGE_HEIGHT, bitmap.height)
        assertEquals(0, blankRows(bitmap))
    }

    private fun download(
        body: ByteArray,
        sendBytes: Int,
        advertisedLength: Int,
        abort: Boolean,
    ): Bitmap? {
        OneShotImageServer(body, sendBytes, advertisedLength, abort).use { server ->
            return NotificationImageDownloader.download(server.url)
        }
    }

    private fun post(
        id: Int,
        title: String,
        text: String,
        bitmap: Bitmap?,
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, CHANNEL, NotificationManager.IMPORTANCE_HIGH))
        val notification =
            Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(text)
                .setGroup("image-$id")
                .apply {
                    if (bitmap != null) {
                        setStyle(Notification.BigPictureStyle().bigPicture(bitmap).setSummaryText(text))
                    }
                }
                .build()
        manager.notify(id, notification)
    }

    private fun grantNotifications() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS")
            .close()
    }

    private companion object {
        const val TAG = "ImageDownloadTest"
        const val CHANNEL = "image-download"
        const val IMAGE_WIDTH = 1024
        const val IMAGE_HEIGHT = 512

        fun noisyImage(format: Bitmap.CompressFormat): ByteArray {
            val bitmap = Bitmap.createBitmap(IMAGE_WIDTH, IMAGE_HEIGHT, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(IMAGE_WIDTH * IMAGE_HEIGHT)
            val random = java.util.Random(5928)
            for (index in pixels.indices) {
                pixels[index] = Color.rgb(random.nextInt(256), random.nextInt(256), random.nextInt(256))
            }
            bitmap.setPixels(pixels, 0, IMAGE_WIDTH, 0, 0, IMAGE_WIDTH, IMAGE_HEIGHT)
            val output = java.io.ByteArrayOutputStream()
            bitmap.compress(format, 100, output)
            bitmap.recycle()
            return output.toByteArray()
        }

        fun blankRows(bitmap: Bitmap): Int {
            val row = IntArray(bitmap.width)
            var blank = 0
            for (y in 0 until bitmap.height) {
                bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
                if (row.all { it == 0 }) blank++
            }
            return blank
        }
    }
}

private class PrefixStream(
    private val data: ByteArray,
    private val limit: Int,
) : InputStream() {
    private var position = 0

    override fun read(): Int {
        val count = read(oneByte, 0, 1)
        if (count < 0) return -1
        return oneByte[0].toInt() and 0xff
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (position >= limit || position >= data.size) return -1
        val count = minOf(length, limit - position, data.size - position)
        data.copyInto(buffer, offset, position, position + count)
        position += count
        return count
    }

    private val oneByte = ByteArray(1)
}

private class ThrowingPrefixStream(
    private val data: ByteArray,
    private val limit: Int,
) : InputStream() {
    private var position = 0

    override fun read(): Int {
        val count = read(oneByte, 0, 1)
        if (count < 0) return -1
        return oneByte[0].toInt() and 0xff
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (position >= limit) throw java.net.ProtocolException("unexpected end of stream")
        val count = minOf(length, limit - position, data.size - position)
        if (count <= 0) throw java.net.ProtocolException("unexpected end of stream")
        data.copyInto(buffer, offset, position, position + count)
        position += count
        return count
    }

    private val oneByte = ByteArray(1)
}

private class OneShotImageServer(
    private val body: ByteArray,
    private val sendBytes: Int,
    private val advertisedLength: Int,
    private val abort: Boolean,
) : Closeable {
    private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    private val worker =
        thread(isDaemon = true, name = "OneShotImageServer") {
            try {
                server.accept().use { socket ->
                    drainHeaders(socket.getInputStream())
                    val output = socket.getOutputStream()
                    val header =
                        "HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: $advertisedLength\r\nConnection: close\r\n\r\n"
                    output.write(header.toByteArray(Charsets.ISO_8859_1))
                    output.write(body, 0, sendBytes.coerceAtMost(body.size))
                    output.flush()
                    if (abort) {
                        socket.setSoLinger(true, 0)
                    }
                }
            } catch (_: IOException) {
            }
        }

    val url: String = "http://127.0.0.1:${server.localPort}/image"

    override fun close() {
        server.close()
        worker.join(CLOSE_WAIT_MS)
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

    private companion object {
        const val CLOSE_WAIT_MS = 1_000L
    }
}
