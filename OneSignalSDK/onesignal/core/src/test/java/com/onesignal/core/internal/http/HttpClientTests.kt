package com.onesignal.core.internal.http

import com.onesignal.common.OneSignalUtils
import com.onesignal.core.internal.device.IFidEnv
import com.onesignal.core.internal.device.impl.HTTP_FID_ENV_HEADER_KEY
import com.onesignal.core.internal.device.impl.InstallIdService
import com.onesignal.core.internal.http.impl.HTTP_API_METHOD_HEADER_KEY
import com.onesignal.core.internal.http.impl.HttpClient
import com.onesignal.core.internal.http.impl.OptionalHeaders
import com.onesignal.core.internal.time.ITime
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.mocks.MockHelper
import com.onesignal.mocks.MockPreferencesService
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.beInstanceOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

class Mocks {
    internal val mockConfigModel = MockHelper.configModelStore()
    internal val response = MockHttpConnectionFactory.MockResponse()
    internal val factory = MockHttpConnectionFactory(response)
    internal val installIdService = InstallIdService(MockPreferencesService())
    internal val fidEnv = FakeFidEnv()
    var now = 1_000_000L
    private val time = mockk<ITime> { every { elapsedRealtimeMillis } answers { now } }
    internal val httpClient by lazy {
        HttpClient(factory, MockPreferencesService(), mockConfigModel, time, installIdService, fidEnv)
    }
}

class HttpClientTests : FunSpec({

    beforeAny {
        Logging.logLevel = LogLevel.NONE
    }

    test("timeout request will give a bad response") {
        // Given
        val mocks = Mocks()
        // HttpClient will add 5 seconds to the httpTimeout to "give up" so we need to fail the request more than 5 seconds beyond our timeout.
        mocks.response.mockRequestTime = 10_000
        mocks.mockConfigModel.model.let {
            it.httpGetTimeout = 200
            it.httpGetTimeout = 200
        }

        // When
        val response = mocks.httpClient.get("URL")

        // Then
        response.statusCode shouldBe 0
        response.throwable shouldNotBe null
        response.throwable should beInstanceOf<TimeoutCancellationException>()
    }

    test("SDK Headers are included in all requests") {
        // Given
        val mocks = Mocks()
        val httpClient = mocks.httpClient

        // When
        httpClient.get("URL")
        httpClient.delete("URL")
        httpClient.patch("URL", JSONObject())
        httpClient.post("URL", JSONObject())
        httpClient.put("URL", JSONObject())

        // Then
        for (connection in mocks.factory.connections) {
            connection.getRequestProperty("SDK-Version") shouldBe "onesignal/android/${OneSignalUtils.sdkVersion}"
            connection.getRequestProperty("OneSignal-Install-Id") shouldBe mocks.installIdService.getId().toString()
            connection.getRequestProperty(HTTP_FID_ENV_HEADER_KEY) shouldBe FakeFidEnv.VALUE
        }
    }

    test("GET with cache key uses cache when unchanged") {
        // Given
        val mocks = Mocks()
        val payload = "RESPONSE IS THIS"
        val mockResponse1 = MockHttpConnectionFactory.MockResponse()
        mockResponse1.status = 200
        mockResponse1.responseBody = payload
        mockResponse1.mockProps.put("etag", "MOCK_ETAG")
        mocks.factory.mockResponse = mockResponse1

        val mockResponse2 = MockHttpConnectionFactory.MockResponse()
        mockResponse2.status = 304

        val factory = mocks.factory
        val httpClient = mocks.httpClient

        // When
        val headers = OptionalHeaders(cacheKey = "CACHE_KEY")
        val response1 = httpClient.get("URL", headers)
        factory.mockResponse = mockResponse2
        val response2 = httpClient.get("URL", headers)

        // Then
        response1.statusCode shouldBe 200
        response1.payload shouldBe payload
        response2.statusCode shouldBe 304
        response2.payload shouldBe payload
        factory.lastConnection!!.getRequestProperty("if-none-match") shouldBe "MOCK_ETAG"
    }

    test("GET with cache key replaces cache when changed") {
        // Given
        val mocks = Mocks()
        val payload1 = "RESPONSE IS THIS"
        val payload2 = "A DIFFERENT RESPONSE"
        val mockResponse1 = MockHttpConnectionFactory.MockResponse()
        mockResponse1.status = 200
        mockResponse1.responseBody = payload1
        mockResponse1.mockProps.put("etag", "MOCK_ETAG1")
        mocks.factory.mockResponse = mockResponse1

        val mockResponse2 = MockHttpConnectionFactory.MockResponse()
        mockResponse2.status = 200
        mockResponse2.responseBody = payload2
        mockResponse2.mockProps.put("etag", "MOCK_ETAG2")

        val mockResponse3 = MockHttpConnectionFactory.MockResponse()
        mockResponse3.status = 304

        val factory = mocks.factory
        val httpClient = mocks.httpClient

        // When
        val headers = OptionalHeaders(cacheKey = "CACHE_KEY")
        val response1 = httpClient.get("URL", headers)

        factory.mockResponse = mockResponse2
        val response2 = httpClient.get("URL", headers)

        factory.mockResponse = mockResponse3
        val response3 = httpClient.get("URL", headers)

        // Then
        response1.statusCode shouldBe 200
        response1.payload shouldBe payload1
        response2.statusCode shouldBe 200
        response2.payload shouldBe payload2
        response3.statusCode shouldBe 304
        response3.payload shouldBe payload2

        factory.lastConnection!!.getRequestProperty("if-none-match") shouldBe "MOCK_ETAG2"
    }

    test("Error response") {
        // Given
        val mocks = Mocks()
        val payload = "ERROR RESPONSE"
        mocks.response.status = 400
        mocks.response.errorResponseBody = payload

        // When
        val response = mocks.httpClient.post("URL", JSONObject())

        // Then
        response.statusCode shouldBe 400
        response.payload shouldBe payload
    }

    test("should parse valid Retry-After, on 429") {
        // Given
        val mocks = Mocks()
        mocks.response.status = 429
        mocks.response.mockProps["Retry-After"] = "1234"
        mocks.response.errorResponseBody = "{}"

        // When
        val response = mocks.httpClient.post("URL", JSONObject())

        // Then
        response.retryAfterSeconds shouldBe 1234
    }

    test("should parse valid Retry-After, on 429 with no response body") {
        // Given
        val mocks = Mocks()
        mocks.response.status = 429
        mocks.response.mockProps["Retry-After"] = "1234"

        // When
        val response = mocks.httpClient.post("URL", JSONObject())

        // Then
        response.statusCode shouldBe 429
        response.retryAfterSeconds shouldBe 1234
    }

    test("should parse valid Retry-After, on 500") {
        // Given
        val mocks = Mocks()
        mocks.response.status = 500
        mocks.response.mockProps["Retry-After"] = "1234"
        mocks.response.errorResponseBody = "{}"

        // When
        val response = mocks.httpClient.post("URL", JSONObject())

        // Then
        response.retryAfterSeconds shouldBe 1234
    }

    test("should use set fallback retryAfterSeconds if can't parse Retry-After") {
        // Given
        val mocks = Mocks()
        mocks.response.status = 429
        mocks.response.mockProps["Retry-After"] = "INVALID FORMAT"
        mocks.response.errorResponseBody = "{}"

        // When
        val response = mocks.httpClient.post("URL", JSONObject())

        // Then
        response.retryAfterSeconds shouldBe 60
    }

    test("should use set fallback retryAfterSeconds if Retry-After is negative") {
        // Given
        val mocks = Mocks()
        mocks.response.status = 429
        mocks.response.mockProps["Retry-After"] = "-5"
        mocks.response.errorResponseBody = "{}"

        // When
        val response = mocks.httpClient.post("URL", JSONObject())

        // Then
        response.retryAfterSeconds shouldBe 60
    }

    test("should round a fractional Retry-After up and cap it by maxRetryAfter") {
        // Given
        val mocks = Mocks()
        mocks.response.status = 429
        mocks.response.mockProps["Retry-After"] = " 1.5 "
        mocks.response.errorResponseBody = "{}"
        val capped = Mocks()
        capped.response.status = 429
        capped.response.mockProps["Retry-After"] = "999999999999"
        capped.response.errorResponseBody = "{}"

        // When
        val response = mocks.httpClient.post("URL", JSONObject())
        val cappedResponse = capped.httpClient.post("URL", JSONObject())

        // Then
        response.retryAfterSeconds shouldBe 2
        cappedResponse.retryAfterSeconds shouldBe 3600
    }

    // Since 429 means "Too Many Requests", for some reason the server doesn't give us a
    // Retry-After we should assume a our safe fallback.
    test("should use set fallback retryAfterSeconds if 429 and Retry-After is missing") {
        // Given
        val mocks = Mocks()
        mocks.response.status = 429
        mocks.response.errorResponseBody = "{}"

        // When
        val response = mocks.httpClient.post("URL", JSONObject())

        // Then
        response.retryAfterSeconds shouldBe 60
    }

    // If the OneSignal server ever responses with a Retry-After we want to
    // make sure we delay any future requests until that delay has past. To
    // be safe we assume the server's Retry-After value means all traffic
    // should be delayed until then.
    test("ensure next request is delayed by the Retry-After value") {
        // Given
        val mocks = Mocks()

        val mockRetryAfterResponse = MockHttpConnectionFactory.MockResponse()
        mockRetryAfterResponse.status = 429
        mockRetryAfterResponse.mockProps["Retry-After"] = "1"
        mockRetryAfterResponse.errorResponseBody = "{}"

        val mockSuccessfulResponse = MockHttpConnectionFactory.MockResponse()
        mockSuccessfulResponse.status = 200
        mockSuccessfulResponse.responseBody = "{}"

        // When
        mocks.factory.mockResponse = mockRetryAfterResponse
        mocks.httpClient.post("URL", JSONObject())

        mocks.factory.mockResponse = mockSuccessfulResponse
        val response2 =
            withTimeoutOrNull(500) {
                mocks.httpClient.post("URL", JSONObject())
            }

        mocks.now += 1_000
        val response3 =
            withTimeoutOrNull(100) {
                mocks.httpClient.post("URL", JSONObject())
            }

        // Then
        response2 shouldBe null
        response3?.statusCode shouldBe 200
    }

    test("a Retry-After on a request that opts out doesn't delay the next request") {
        // Given
        val mocks = Mocks()

        val mockRetryAfterResponse = MockHttpConnectionFactory.MockResponse()
        mockRetryAfterResponse.status = 429
        mockRetryAfterResponse.mockProps["Retry-After"] = "3600"
        mockRetryAfterResponse.errorResponseBody = "{}"

        val mockSuccessfulResponse = MockHttpConnectionFactory.MockResponse()
        mockSuccessfulResponse.status = 200
        mockSuccessfulResponse.responseBody = "{}"

        // When
        mocks.factory.mockResponse = mockRetryAfterResponse
        val first = mocks.httpClient.post("URL", JSONObject(), OptionalHeaders(retryAfterHoldsAllRequests = false))

        mocks.factory.mockResponse = mockSuccessfulResponse
        val second =
            withTimeoutOrNull(1_000) {
                mocks.httpClient.post("URL", JSONObject())
            }

        // Then
        first.retryAfterSeconds shouldBe 3600
        second?.statusCode shouldBe 200
    }

    test("the Retry-After delay is capped by maxRetryAfter") {
        // Given
        val mocks = Mocks()
        mocks.mockConfigModel.model.maxRetryAfter = 100

        val mockRetryAfterResponse = MockHttpConnectionFactory.MockResponse()
        mockRetryAfterResponse.status = 429
        mockRetryAfterResponse.mockProps["Retry-After"] = "3600"
        mockRetryAfterResponse.errorResponseBody = "{}"

        val mockSuccessfulResponse = MockHttpConnectionFactory.MockResponse()
        mockSuccessfulResponse.status = 200
        mockSuccessfulResponse.responseBody = "{}"

        // When
        mocks.factory.mockResponse = mockRetryAfterResponse
        mocks.httpClient.post("URL", JSONObject())

        mocks.factory.mockResponse = mockSuccessfulResponse
        val response =
            withTimeoutOrNull(1_000) {
                mocks.httpClient.post("URL", JSONObject())
            }

        // Then
        response?.statusCode shouldBe 200
    }

    test("Authorization header is set when OptionalHeaders.jwt is provided") {
        // Given
        val mocks = Mocks()

        // When
        mocks.httpClient.get("URL", OptionalHeaders(jwt = "abc.def.ghi"))
        mocks.httpClient.post("URL", JSONObject(), OptionalHeaders(jwt = "abc.def.ghi"))

        // Then
        for (connection in mocks.factory.connections) {
            connection.getRequestProperty("Authorization") shouldBe "Bearer abc.def.ghi"
        }
    }

    test("API method header is set only when OptionalHeaders.apiMethod is provided") {
        val mocks = Mocks()

        mocks.httpClient.post("URL", JSONObject(), OptionalHeaders(apiMethod = "login_with_profile"))
        mocks.httpClient.post("URL", JSONObject())

        mocks.factory.connections[0].getRequestProperty(HTTP_API_METHOD_HEADER_KEY) shouldBe "login_with_profile"
        mocks.factory.connections[1].getRequestProperty(HTTP_API_METHOD_HEADER_KEY) shouldBe null
    }

    test("Authorization header is NOT set when OptionalHeaders.jwt is null") {
        // Given
        val mocks = Mocks()

        // When
        mocks.httpClient.get("URL", OptionalHeaders(jwt = null))
        mocks.httpClient.post("URL", JSONObject())

        // Then
        for (connection in mocks.factory.connections) {
            connection.getRequestProperty("Authorization") shouldBe null
        }
    }

    test("POST + JWT does not throw (headers must be set before body write)") {
        // Given: MockHttpURLConnection now throws IllegalStateException if setRequestProperty is
        // called after connect()/getOutputStream()/getResponseCode (matching real Android behavior).
        // This test fails if the HttpClient regresses to setting Authorization after the body write.
        val mocks = Mocks()
        mocks.response.status = 200
        mocks.response.responseBody = "{}"

        // When
        val response = mocks.httpClient.post("URL", JSONObject().put("k", "v"), OptionalHeaders(jwt = "the-jwt"))

        // Then: the request completed without the mock throwing, and the header actually stuck.
        response.throwable shouldBe null
        mocks.factory.connections.last().getRequestProperty("Authorization") shouldBe "Bearer the-jwt"
    }

    test("a JWT that can't be sent in a header is treated as a 401") {
        val mocks = Mocks()
        mocks.response.status = 200
        mocks.response.responseBody = "{}"

        val response = mocks.httpClient.post("URL", JSONObject().put("k", "v"), OptionalHeaders(jwt = "abc\u0000def"))

        response.statusCode shouldBe 401
        response.throwable should beInstanceOf<IllegalArgumentException>()
        mocks.factory.connections.last().getRequestProperty("Authorization") shouldBe null
    }

    test("Fid-Env header is omitted when the probe returns empty") {
        val mocks = Mocks()
        mocks.fidEnv.value = ""

        mocks.httpClient.get("URL")

        mocks.factory.connections.last().getRequestProperty(HTTP_FID_ENV_HEADER_KEY) shouldBe null
    }

    test("no method opens a connection while consent is required and not given") {
        val mocks = Mocks()
        mocks.response.status = 200
        mocks.response.responseBody = "{}"
        mocks.mockConfigModel.model.consentRequired = true

        val responses =
            listOf(
                mocks.httpClient.get("URL"),
                mocks.httpClient.delete("URL"),
                mocks.httpClient.patch("URL", JSONObject()),
                mocks.httpClient.post("URL", JSONObject()),
                mocks.httpClient.put("URL", JSONObject()),
            )

        mocks.factory.connections.size shouldBe 0
        responses.map { it.statusCode } shouldBe listOf(0, 0, 0, 0, 0)
        responses.map { it.payload } shouldBe listOf(null, null, null, null, null)
        responses.map { it.throwable } shouldBe listOf(null, null, null, null, null)
    }

    test("a GET is refused after consent is withdrawn and allowed again once it is given back") {
        val mocks = Mocks()
        mocks.response.status = 200
        mocks.response.responseBody = "{}"
        mocks.mockConfigModel.model.consentRequired = true
        mocks.mockConfigModel.model.consentGiven = true

        val whileGiven = mocks.httpClient.get("URL")
        mocks.mockConfigModel.model.consentGiven = false
        val afterWithdrawal = mocks.httpClient.get("URL")
        mocks.mockConfigModel.model.consentGiven = true
        val afterGrant = mocks.httpClient.get("URL")

        listOf(whileGiven.statusCode, afterWithdrawal.statusCode, afterGrant.statusCode) shouldBe listOf(200, 0, 200)
        mocks.factory.connections.size shouldBe 2
    }

    // A request passes the consent check on entry and can then wait out a Retry-After for up to
    // maxRetryAfter. A withdrawal during that wait used to be missed, so the request still went out.
    test("a request that waited out a Retry-After is not sent when consent was withdrawn during the wait") {
        val mocks = Mocks()
        mocks.mockConfigModel.model.consentRequired = true
        mocks.mockConfigModel.model.consentGiven = true

        // Retry-After is read in whole seconds, so one second is the shortest wait there is.
        val retryAfterResponse = MockHttpConnectionFactory.MockResponse()
        retryAfterResponse.status = 429
        retryAfterResponse.mockProps["Retry-After"] = "1"
        retryAfterResponse.errorResponseBody = "{}"
        mocks.factory.mockResponse = retryAfterResponse
        mocks.httpClient.post("URL", JSONObject())

        val okResponse = MockHttpConnectionFactory.MockResponse()
        okResponse.status = 200
        okResponse.responseBody = "{}"
        mocks.factory.mockResponse = okResponse

        val parked = async { mocks.httpClient.get("URL") }
        delay(100)
        mocks.mockConfigModel.model.consentGiven = false
        val response = parked.await()

        response.statusCode shouldBe 0
        // Only the POST that set the Retry-After opened a connection.
        mocks.factory.connections.size shouldBe 1
    }

    test("requests go out when consent is not required") {
        val mocks = Mocks()
        mocks.response.status = 200
        mocks.response.responseBody = "{}"
        mocks.mockConfigModel.model.consentGiven = false

        val notRequiredUnset = mocks.httpClient.get("URL")
        mocks.mockConfigModel.model.consentRequired = false
        val notRequired = mocks.httpClient.post("URL", JSONObject())

        listOf(notRequiredUnset.statusCode, notRequired.statusCode) shouldBe listOf(200, 200)
        mocks.factory.connections.size shouldBe 2
    }
})

internal class FakeFidEnv(
    var value: String = VALUE,
) : IFidEnv {
    override fun headerValue(): String = value

    companion object {
        const val VALUE = "gs=0;agp=8.8.2;flag=0;reg=0;def=0;prov=0;min=21;tgt=34;snd=-"
    }
}
