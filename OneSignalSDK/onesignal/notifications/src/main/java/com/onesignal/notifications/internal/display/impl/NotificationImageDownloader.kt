@file:Suppress("TooManyFunctions")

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

    // A cut-off body still decodes to a full-size bitmap. Drop it.
    private fun present(
        body: ByteArray,
        contentLength: Int,
        endedEarly: Boolean,
    ): Bitmap? {
        val incomplete =
            endedEarly ||
                (contentLength >= 0 && body.size != contentLength) ||
                !isCompleteImage(body)
        if (!incomplete) {
            return BitmapFactory.decodeByteArray(body, 0, body.size)
        }
        Logging.warn("Could not download image! Image data ended early (${body.size} bytes)")
        return null
    }

    private fun readBody(input: InputStream): Body {
        val read = readImageBody(input, MAX_IMAGE_BYTES)
        return Body(read.bytes, read.endedEarly)
    }

    private class Body(
        val bytes: ByteArray,
        val endedEarly: Boolean,
    )
}

private const val READ_CHUNK = 8192

// Past this size the body is dropped. The buffer must not grow without a limit.
private const val MAX_IMAGE_BYTES = 8 * 1024 * 1024
private const val SHORTEST_HEADER = 8
private const val UINT32_BYTES = 4
private const val RIFF_HEADER_SIZE = 12
private const val RIFF_SIZE_OFFSET = 4
private const val RIFF_FILE_OVERHEAD = 8
private const val WEBP_OFFSET = 8
private const val WEBP_FOURCC = "WEBP"
private const val BMP_SIZE_OFFSET = 2
private const val BMP_HEADER_SIZE = 14L
private const val BYTE_MASK = 0xff
private const val BITS_PER_BYTE = 8
private const val GIF_TRAILER = 0x3B
private const val GIF_HEADER_SIZE = 6
private const val GIF_SCREEN_DESCRIPTOR_SIZE = 7
private const val GIF_SCREEN_PACKED_OFFSET = 4
private const val GIF_IMAGE_SEPARATOR = 0x2C
private const val GIF_EXTENSION_INTRODUCER = 0x21
private const val GIF_COLOR_TABLE_FLAG = 0x80
private const val GIF_COLOR_TABLE_SIZE_MASK = 0x07
private const val GIF_COLOR_ENTRY_BYTES = 3
private const val GIF_IMAGE_DESCRIPTOR_SIZE = 10
private const val GIF_IMAGE_PACKED_OFFSET = 9
private const val GIF_EXTENSION_HEADER_SIZE = 2
private const val GIF_LZW_CODE_SIZE_BYTES = 1
private const val JPEG_MARKER = 0xFF.toByte()
private const val JPEG_EOI = 0xD9.toByte()
private const val JPEG_SOS = 0xDA.toByte()
private const val JPEG_STUFFED = 0x00.toByte()
private const val JPEG_TEM = 0x01
private const val JPEG_SOI = 0xD8
private const val JPEG_EOI_CODE = 0xD9
private const val JPEG_RST_FIRST = 0xD0
private const val JPEG_RST_LAST = 0xD7
private const val JPEG_LENGTH_BYTES = 2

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
        bytes.startsWithBytes(GIF87_SIGNATURE) || bytes.startsWithBytes(GIF89_SIGNATURE) -> gifEnded(bytes)
        bytes.startsWithBytes(RIFF_SIGNATURE) && bytes.hasAsciiAt(WEBP_OFFSET, WEBP_FOURCC) -> riffPayloadFits(bytes)
        bytes.startsWithBytes(BMP_SIGNATURE) -> bmpFileFits(bytes)
        else -> true
    }
}

// IEND can sit before trailing bytes. A cut-off PNG never contains it.
private fun pngEnded(bytes: ByteArray): Boolean {
    return indexOfBytes(bytes, PNG_IEND, PNG_SIGNATURE.size) >= 0
}

// Some encoders omit the trailer. The file is complete when every block ends, or when the trailer is present.
private fun gifEnded(bytes: ByteArray): Boolean {
    var index = gifImageStart(bytes)
    while (index in 0 until bytes.size) {
        val marker = bytes[index].toInt() and BYTE_MASK
        if (marker == GIF_TRAILER) return true
        index = skipGifBlock(bytes, index, marker)
    }
    return index == bytes.size
}

private fun gifImageStart(bytes: ByteArray): Int {
    val descriptorEnd = GIF_HEADER_SIZE + GIF_SCREEN_DESCRIPTOR_SIZE
    if (bytes.size < descriptorEnd) return -1
    val packed = bytes[GIF_HEADER_SIZE + GIF_SCREEN_PACKED_OFFSET].toInt() and BYTE_MASK
    val start = descriptorEnd + gifColorBytes(packed)
    return if (start <= bytes.size) start else -1
}

private fun gifColorBytes(packed: Int): Int {
    val entries = 1 shl ((packed and GIF_COLOR_TABLE_SIZE_MASK) + 1)
    return if ((packed and GIF_COLOR_TABLE_FLAG) == 0) 0 else GIF_COLOR_ENTRY_BYTES * entries
}

private fun skipGifBlock(
    bytes: ByteArray,
    start: Int,
    marker: Int,
): Int {
    val header =
        when (marker) {
            GIF_IMAGE_SEPARATOR -> GIF_IMAGE_DESCRIPTOR_SIZE
            GIF_EXTENSION_INTRODUCER -> GIF_EXTENSION_HEADER_SIZE
            else -> -1
        }
    var cursor = if (header < 0 || start + header > bytes.size) -1 else start + header
    if (cursor >= 0 && marker == GIF_IMAGE_SEPARATOR) {
        val packed = bytes[start + GIF_IMAGE_PACKED_OFFSET].toInt() and BYTE_MASK
        cursor += gifColorBytes(packed) + GIF_LZW_CODE_SIZE_BYTES
        if (cursor > bytes.size) cursor = -1
    }
    var done = -1
    while (cursor in 0 until bytes.size && done < 0) {
        val length = bytes[cursor].toInt() and BYTE_MASK
        val next = cursor + 1 + length
        if (length == 0) {
            done = next
        } else if (next > bytes.size) {
            cursor = -1
        } else {
            cursor = next
        }
    }
    return done
}

// An FF D9 inside a segment is a thumbnail. Only an EOI marker ends the file.
private fun jpegEnded(bytes: ByteArray): Boolean {
    var index = JPEG_SIGNATURE.size
    var ended = false
    while (index in 0 until bytes.size && !ended) {
        val markerAt = nextJpegMarker(bytes, index)
        if (markerAt < 0) {
            index = -1
        } else if (bytes[markerAt] == JPEG_EOI) {
            ended = true
        } else {
            index = skipJpegSegment(bytes, markerAt)
        }
    }
    return ended
}

private fun nextJpegMarker(
    bytes: ByteArray,
    start: Int,
): Int {
    var index = start
    if (index >= bytes.size || bytes[index] != JPEG_MARKER) return -1
    index++
    while (index < bytes.size && bytes[index] == JPEG_MARKER) index++
    return if (index < bytes.size) index else -1
}

private fun skipJpegSegment(
    bytes: ByteArray,
    markerAt: Int,
): Int {
    val marker = bytes[markerAt]
    val end = if (jpegMarkerHasNoLength(marker)) markerAt + 1 else jpegSegmentEnd(bytes, markerAt + 1)
    return if (marker == JPEG_SOS && end >= 0) jpegScanEnd(bytes, end) else end
}

private fun jpegMarkerHasNoLength(marker: Byte): Boolean {
    val code = marker.toInt() and BYTE_MASK
    return code == JPEG_TEM || code == JPEG_SOI || code == JPEG_EOI_CODE || code in JPEG_RST_FIRST..JPEG_RST_LAST
}

private fun jpegSegmentEnd(
    bytes: ByteArray,
    lengthAt: Int,
): Int {
    if (lengthAt + 1 >= bytes.size) return -1
    val length = (bytes[lengthAt].toInt() and BYTE_MASK shl BITS_PER_BYTE) or (bytes[lengthAt + 1].toInt() and BYTE_MASK)
    val end = lengthAt + length
    return if (length >= JPEG_LENGTH_BYTES && end <= bytes.size) end else -1
}

private fun jpegScanEnd(
    bytes: ByteArray,
    start: Int,
): Int {
    var index = start
    var marker = -1
    while (index < bytes.size && marker < 0) {
        if (bytes[index] != JPEG_MARKER) {
            index++
        } else {
            val codeAt = nextJpegMarker(bytes, index)
            val code = if (codeAt < 0) JPEG_STUFFED else bytes[codeAt]
            if (codeAt < 0) {
                index = bytes.size
            } else if (code == JPEG_STUFFED || jpegRestart(code)) {
                index = codeAt + 1
            } else {
                marker = codeAt - 1
            }
        }
    }
    return marker
}

private fun jpegRestart(marker: Byte): Boolean {
    val code = marker.toInt() and BYTE_MASK
    return code in JPEG_RST_FIRST..JPEG_RST_LAST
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

internal class ImageBody(
    val bytes: ByteArray,
    val endedEarly: Boolean,
)

internal fun readImageBody(
    input: InputStream,
    maxBytes: Int,
): ImageBody {
    val buffer = ByteArrayOutputStream()
    val chunk = ByteArray(READ_CHUNK)
    var endedEarly = false
    var total = 0
    try {
        while (total < maxBytes && !endedEarly) {
            val count = input.read(chunk, 0, minOf(chunk.size, maxBytes - total))
            if (count < 0) break
            buffer.write(chunk, 0, count)
            total += count
        }
        if (!endedEarly && total == maxBytes && input.read() >= 0) endedEarly = true
    } catch (_: IOException) {
        endedEarly = true
    }
    return ImageBody(buffer.toByteArray(), endedEarly)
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
