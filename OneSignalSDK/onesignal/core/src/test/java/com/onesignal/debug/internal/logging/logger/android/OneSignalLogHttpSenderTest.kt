package com.onesignal.debug.internal.logging.logger.android

import com.onesignal.logger.LogHttpRequest
import com.onesignal.logger.LogRecord
import com.onesignal.logger.LogSeverity
import com.onesignal.logger.LoggerFactory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException

class OneSignalLogHttpSenderTest : FunSpec({
    lateinit var server: ServerSocket

    beforeEach {
        server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    }

    afterEach {
        server.close()
    }

    fun request() =
        LogHttpRequest(
            url = "http://127.0.0.1:${server.localPort}/sdk/log?app_id=test",
            headers = emptyMap(),
            contentType = "application/x-protobuf",
            body = byteArrayOf(1, 2, 3),
        )

    fun acceptOne(): String =
        server.accept().use { socket ->
            val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val requestLine = input.readLine()
            var contentLength = 0
            while (true) {
                val header = input.readLine()
                if (header.isNullOrEmpty()) break
                if (header.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = header.substringAfter(":").trim().toInt()
                }
            }
            // Drain the body before answering, or closing with unread bytes resets the client.
            repeat(contentLength) { input.read() }
            socket.getOutputStream().apply {
                write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                flush()
            }
            requestLine
        }

    // A connection opened during send() stays queued in the loopback listen backlog.
    fun assertNothingConnected() {
        server.soTimeout = NO_CONNECTION_WAIT_MS
        shouldThrow<SocketTimeoutException> { server.accept() }
    }

    test("nothing is sent while privacy consent is missing") {
        val sender = OneSignalLogHttpSender(mockk(relaxed = true), isConsentMissing = { true })

        val response = sender.send(request())

        response.success shouldBe false
        response.statusCode shouldBe LOG_SEND_BLOCKED_BY_CONSENT
        assertNothingConnected()
    }

    test("the batch is posted when privacy consent is not missing") {
        val sender = OneSignalLogHttpSender(mockk(relaxed = true), isConsentMissing = { false })
        val served = async(Dispatchers.IO) { acceptOne() }

        val response = sender.send(request())

        response.success shouldBe true
        served.await() shouldStartWith "POST /sdk/log"
    }

    test("a withdrawal mid-session refuses the next send") {
        var consentMissing = false
        val sender = OneSignalLogHttpSender(mockk(relaxed = true), isConsentMissing = { consentMissing })
        val served = async(Dispatchers.IO) { acceptOne() }
        sender.send(request()).success shouldBe true
        served.await()

        consentMissing = true

        sender.send(request()).statusCode shouldBe LOG_SEND_BLOCKED_BY_CONSENT
        assertNothingConnected()
    }

    test("a refused batch is dropped by the shared retry policy, not retried") {
        var consentChecks = 0
        val sender =
            OneSignalLogHttpSender(
                mockk(relaxed = true),
                isConsentMissing = {
                    consentChecks++
                    true
                },
            )
        val telemetry = LoggerFactory.createRemoteTelemetry(mockk(relaxed = true), sender)

        telemetry.emit(LogRecord(LogSeverity.ERROR, "held back by consent"))
        telemetry.forceFlush()

        consentChecks shouldBe 1
        telemetry.shutdown()
    }
})

private const val NO_CONNECTION_WAIT_MS = 300

/** Hardcoded separately from [OneSignalLogHttpSender] so a status renumbering breaks tests. */
internal const val LOG_SEND_BLOCKED_BY_CONSENT = -2

/** Status returned by [OneSignalLogHttpSender] when a connection fails on the network. */
internal const val LOG_SEND_ATTEMPTED = -1

internal fun unreachableLogRequest(): LogHttpRequest {
    val freePort = ServerSocket(0).use { it.localPort }
    return LogHttpRequest(
        url = "http://127.0.0.1:$freePort/sdk/log",
        headers = emptyMap(),
        contentType = "application/x-protobuf",
        body = byteArrayOf(1),
    )
}
