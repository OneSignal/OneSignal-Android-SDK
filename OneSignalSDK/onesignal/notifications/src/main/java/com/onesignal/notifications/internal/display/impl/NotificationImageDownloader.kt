package com.onesignal.notifications.internal.display.impl

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.onesignal.debug.internal.logging.Logging
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URL

internal object NotificationImageDownloader {
    @Suppress("TooGenericExceptionCaught")
    fun download(
        location: String,
        maxBytes: Int = MAX_IMAGE_BYTES,
    ): Bitmap? {
        return try {
            val body = URL(location).openConnection().getInputStream().use { readBody(it, maxBytes) }
            if (body == null) {
                Logging.warn("Could not download image! Image is larger than $maxBytes bytes")
                null
            } else {
                BitmapFactory.decodeByteArray(body, 0, body.size)
            }
        } catch (t: Throwable) {
            Logging.warn("Could not download image!", t)
            null
        }
    }

    // A cut-off body still decodes to a full-size bitmap, so a failed read must fail the download.
    internal fun readBody(
        input: InputStream,
        maxBytes: Int,
    ): ByteArray? {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(READ_CHUNK)
        var total = 0
        while (true) {
            val count = input.read(chunk)
            if (count < 0) return buffer.toByteArray()
            total += count
            if (total > maxBytes) return null
            buffer.write(chunk, 0, count)
        }
    }
}

private const val READ_CHUNK = 8192
private const val MAX_IMAGE_BYTES = 8 * 1024 * 1024
