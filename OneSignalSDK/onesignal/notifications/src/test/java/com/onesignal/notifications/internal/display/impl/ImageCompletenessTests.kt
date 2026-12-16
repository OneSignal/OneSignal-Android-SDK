package com.onesignal.notifications.internal.display.impl

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class ImageCompletenessTests : FunSpec({
    test("a png that ends with IEND is complete") {
        isCompleteImage(pngSignature + ByteArray(16) + pngIend) shouldBe true
    }

    test("a png cut off before IEND is incomplete") {
        isCompleteImage(pngSignature + ByteArray(32)) shouldBe false
    }

    test("a jpeg that contains the end marker is complete") {
        isCompleteImage(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0, 0, 0, 0, 0xFF.toByte(), 0xD9.toByte())) shouldBe true
    }

    test("a jpeg without the end marker is incomplete") {
        isCompleteImage(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0, 0, 0, 0, 0, 1)) shouldBe false
    }

    test("a gif that ends with the trailer is complete") {
        isCompleteImage("GIF89a".toByteArray(Charsets.US_ASCII) + byteArrayOf(0, 0x3B)) shouldBe true
    }

    test("a gif cut off before the trailer is incomplete") {
        isCompleteImage("GIF89a".toByteArray(Charsets.US_ASCII) + byteArrayOf(0, 1)) shouldBe false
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
})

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

private fun le32(value: Int): ByteArray {
    return byteArrayOf(
        value.toByte(),
        (value shr 8).toByte(),
        (value shr 16).toByte(),
        (value shr 24).toByte(),
    )
}
