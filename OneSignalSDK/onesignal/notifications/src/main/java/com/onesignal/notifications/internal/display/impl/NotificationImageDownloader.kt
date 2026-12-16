package com.onesignal.notifications.internal.display.impl

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.onesignal.debug.internal.logging.Logging
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL

internal object NotificationImageDownloader {
    @Suppress("TooGenericExceptionCaught")
    fun download(location: String): Bitmap? {
        return try {
            val connection = URL(location).openConnection()
            connection.getInputStream().use { input ->
                val read = readBody(input)
                present(read.bytes, connection.contentLength, read.endedEarly)
            }
        } catch (t: Throwable) {
            Logging.warn("Could not download image!", t)
            null
        }
    }

    // A cut-off body still decodes. Scale the rows that arrived up to the full image size.
    private fun present(
        body: ByteArray,
        contentLength: Int,
        endedEarly: Boolean,
    ): Bitmap? {
        val incomplete =
            endedEarly ||
                (contentLength >= 0 && body.size != contentLength) ||
                !isCompleteImage(body)
        val decoded = if (body.isEmpty()) null else BitmapFactory.decodeByteArray(body, 0, body.size)
        val shown = if (decoded == null || !incomplete) decoded else fitContent(decoded)
        if (incomplete && shown == null) {
            Logging.warn("Could not download image! Image data ended early (${body.size} bytes)")
        }
        return shown
    }

    private fun fitContent(bitmap: Bitmap): Bitmap? {
        val lastRow = lastContentRow(bitmap)
        return when {
            lastRow < 0 -> null
            lastRow == bitmap.height - 1 -> bitmap
            else -> {
                val content = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, lastRow + 1)
                val fitted = Bitmap.createScaledBitmap(content, bitmap.width, bitmap.height, true)
                Logging.warn(
                    "Resized an incomplete notification image from ${content.width}x${content.height} to ${fitted.width}x${fitted.height}",
                )
                fitted
            }
        }
    }

    private fun lastContentRow(bitmap: Bitmap): Int {
        val row = IntArray(bitmap.width)
        var last = -1
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            if (row.any { it != 0 }) last = y
        }
        return last
    }

    private fun readBody(input: InputStream): Body {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(READ_CHUNK)
        var endedEarly = false
        try {
            while (true) {
                val count = input.read(chunk)
                if (count < 0) break
                buffer.write(chunk, 0, count)
            }
        } catch (_: IOException) {
            endedEarly = true
        }
        return Body(buffer.toByteArray(), endedEarly)
    }

    private class Body(
        val bytes: ByteArray,
        val endedEarly: Boolean,
    )
}

private const val READ_CHUNK = 8192
private const val SHORTEST_HEADER = 8
private const val UINT32_BYTES = 4
private const val RIFF_HEADER_SIZE = 12
private const val RIFF_SIZE_OFFSET = 4
private const val RIFF_FILE_OVERHEAD = 8
private const val WEBP_OFFSET = 8
private const val WEBP_FOURCC = "WEBP"
private const val BMP_SIZE_OFFSET = 2
private const val BMP_HEADER_SIZE = 14L
private const val PNG_END_WINDOW = 64
private const val BYTE_MASK = 0xff
private const val BITS_PER_BYTE = 8
private const val GIF_TRAILER = 0x3B.toByte()
private const val JPEG_MARKER = 0xFF.toByte()
private const val JPEG_EOI = 0xD9.toByte()

private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
private val PNG_IEND = byteArrayOf(0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte())
private val JPEG_SIGNATURE = byteArrayOf(JPEG_MARKER, 0xD8.toByte())
private val GIF87_SIGNATURE = "GIF87a".toByteArray(Charsets.US_ASCII)
private val GIF89_SIGNATURE = "GIF89a".toByteArray(Charsets.US_ASCII)
private val RIFF_SIGNATURE = "RIFF".toByteArray(Charsets.US_ASCII)
private val BMP_SIGNATURE = "BM".toByteArray(Charsets.US_ASCII)

internal fun isCompleteImage(bytes: ByteArray): Boolean {
    if (bytes.size < SHORTEST_HEADER) return false
    return when {
        bytes.startsWithBytes(PNG_SIGNATURE) -> pngEnded(bytes)
        bytes.startsWithBytes(JPEG_SIGNATURE) -> jpegEnded(bytes)
        bytes.startsWithBytes(GIF87_SIGNATURE) || bytes.startsWithBytes(GIF89_SIGNATURE) -> bytes.last() == GIF_TRAILER
        bytes.startsWithBytes(RIFF_SIGNATURE) && bytes.hasAsciiAt(WEBP_OFFSET, WEBP_FOURCC) -> riffPayloadFits(bytes)
        bytes.startsWithBytes(BMP_SIGNATURE) -> bmpFileFits(bytes)
        else -> true
    }
}

private fun pngEnded(bytes: ByteArray): Boolean {
    val windowStart = (bytes.size - PNG_END_WINDOW).coerceAtLeast(0)
    return indexOfBytes(bytes, PNG_IEND, windowStart) >= 0
}

private fun jpegEnded(bytes: ByteArray): Boolean {
    var index = 0
    while (index < bytes.size - 1) {
        if (bytes[index] == JPEG_MARKER && bytes[index + 1] == JPEG_EOI) return true
        index++
    }
    return false
}

private fun riffPayloadFits(bytes: ByteArray): Boolean {
    if (bytes.size < RIFF_HEADER_SIZE) return false
    val payloadSize = bytes.leUint32(RIFF_SIZE_OFFSET)
    return bytes.size.toLong() >= payloadSize + RIFF_FILE_OVERHEAD
}

private fun bmpFileFits(bytes: ByteArray): Boolean {
    val fileSize = bytes.leUint32(BMP_SIZE_OFFSET)
    if (fileSize < BMP_HEADER_SIZE) return false
    return bytes.size.toLong() >= fileSize
}

private fun ByteArray.leUint32(offset: Int): Long {
    if (offset + UINT32_BYTES > size) return -1
    var value = 0L
    for (shift in 0 until UINT32_BYTES) {
        value = value or ((this[offset + shift].toLong() and BYTE_MASK.toLong()) shl (shift * BITS_PER_BYTE))
    }
    return value
}

private fun ByteArray.startsWithBytes(prefix: ByteArray): Boolean {
    if (size < prefix.size) return false
    return prefix.indices.all { this[it] == prefix[it] }
}

private fun ByteArray.hasAsciiAt(
    offset: Int,
    ascii: String,
): Boolean {
    if (offset + ascii.length > size) return false
    return ascii.indices.all { this[offset + it] == ascii[it].code.toByte() }
}

private fun indexOfBytes(
    bytes: ByteArray,
    needle: ByteArray,
    start: Int,
): Int {
    val last = bytes.size - needle.size
    var index = start
    while (index <= last) {
        var matched = true
        for (offset in needle.indices) {
            if (bytes[index + offset] != needle[offset]) {
                matched = false
                break
            }
        }
        if (matched) return index
        index++
    }
    return -1
}
