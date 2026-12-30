package com.onesignal.core.internal.http.impl

import android.net.TrafficStats
import android.os.Build
import com.onesignal.common.JSONUtils
import com.onesignal.common.OneSignalUtils
import com.onesignal.common.OneSignalWrapper
import com.onesignal.common.threading.launchOnIO
import com.onesignal.core.internal.config.ConfigModelStore
import com.onesignal.core.internal.device.IFidEnv
import com.onesignal.core.internal.device.IInstallIdService
import com.onesignal.core.internal.device.impl.HTTP_FID_ENV_HEADER_KEY
import com.onesignal.core.internal.http.HttpResponse
import com.onesignal.core.internal.http.IHttpClient
import com.onesignal.core.internal.preferences.IPreferencesService
import com.onesignal.core.internal.preferences.PreferenceOneSignalKeys
import com.onesignal.core.internal.preferences.PreferenceStores
import com.onesignal.core.internal.time.ITime
import com.onesignal.debug.internal.logging.Logging
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.URL
import java.net.UnknownHostException
import java.util.Scanner
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlin.math.ceil
import kotlin.math.min

internal const val HTTP_SDK_VERSION_HEADER_KEY = "SDK-Version"
internal const val HTTP_API_METHOD_HEADER_KEY = "OneSignal-API-Method"
internal val HTTP_SDK_VERSION_HEADER_VALUE = "onesignal/android/${OneSignalUtils.sdkVersion}"

internal class HttpClient(
    private val _connectionFactory: IHttpConnectionFactory,
    private val _prefs: IPreferencesService,
    private val _configModelStore: ConfigModelStore,
    private val _time: ITime,
    private val _installIdService: IInstallIdService,
    private val _fidEnv: IFidEnv,
) : IHttpClient {
    /**
     * Delay making network requests until we reach this time, on [ITime.elapsedRealtimeMillis].
     * Used when the OneSignal backend returns a Retry-After value.
     */
    @Volatile
    private var delayNewRequestsUntil = 0L

    override suspend fun post(
        url: String,
        body: JSONObject,
        headers: OptionalHeaders?,
    ): HttpResponse = makeRequest(url, "POST", body, _configModelStore.model.httpTimeout, headers)

    override suspend fun get(
        url: String,
        headers: OptionalHeaders?,
    ): HttpResponse = makeRequest(url, null, null, _configModelStore.model.httpGetTimeout, headers)

    override suspend fun put(
        url: String,
        body: JSONObject,
        headers: OptionalHeaders?,
    ): HttpResponse = makeRequest(url, "PUT", body, _configModelStore.model.httpTimeout, headers)

    override suspend fun patch(
        url: String,
        body: JSONObject,
        headers: OptionalHeaders?,
    ): HttpResponse = makeRequest(url, "PATCH", body, _configModelStore.model.httpTimeout, headers)

    override suspend fun delete(
        url: String,
        headers: OptionalHeaders?,
    ): HttpResponse = makeRequest(url, "DELETE", null, _configModelStore.model.httpTimeout, headers)

    private suspend fun makeRequest(
        url: String,
        method: String?,
        jsonBody: JSONObject?,
        timeout: Int,
        headers: OptionalHeaders?,
    ): HttpResponse {
        if (_configModelStore.model.isAwaitingConsent) {
            Logging.warn(
                "${method ?: "GET"} `$url` was called before the user provided privacy consent. Your application is set to require the user's privacy consent before the OneSignal SDK can be initialized. Please ensure the user has provided consent before calling this method. You can check the latest OneSignal consent status by calling OneSignal.privacyConsent",
            )
            return HttpResponse(0, null, null)
        }

        val delayUntil = delayNewRequestsUntil - _time.elapsedRealtimeMillis
        if (delayUntil > 0) delay(delayUntil)

        try {
            return withTimeout(getThreadTimeout(timeout).toLong()) {
                return@withTimeout makeRequestIODispatcher(url, method, jsonBody, timeout, headers)
            }
        } catch (e: TimeoutCancellationException) {
            Logging.info("HttpClient: Request timed out: $url", e)
            return HttpResponse(0, null, e)
        } catch (e: Throwable) {
            return HttpResponse(0, null, e)
        }
    }

    private suspend fun makeRequestIODispatcher(
        url: String,
        method: String?,
        jsonBody: JSONObject?,
        timeout: Int,
        headers: OptionalHeaders?,
    ): HttpResponse {
        var retVal: HttpResponse? = null

        val job =
            launchOnIO {
                // makeRequest checked consent before the Retry-After wait and the wait for an
                // IO thread, and consent can be withdrawn during either.
                if (_configModelStore.model.isAwaitingConsent) {
                    Logging.debug("HttpClient: ${method ?: "GET"} $url not sent, privacy consent was withdrawn while it waited")
                    retVal = HttpResponse(0, null, null)
                    return@launchOnIO
                }

                var httpResponse = -1
                var con: HttpURLConnection? = null

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    TrafficStats.setThreadStatsTag(THREAD_ID)
                }

                try {
                    con = _connectionFactory.newHttpURLConnection(url)

                    // https://github.com/OneSignal/OneSignal-Android-SDK/issues/1465
                    // Android 4.4 and older devices fail to register to onesignal.com to due it's TLS1.2+ requirement
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP_MR1 && con is HttpsURLConnection) {
                        val conHttps = con
                        conHttps.sslSocketFactory =
                            TLS12SocketFactory(
                                conHttps.sslSocketFactory,
                            )
                    }

                    con.useCaches = false
                    con.connectTimeout = timeout
                    con.readTimeout = timeout
                    con.setRequestProperty(HTTP_SDK_VERSION_HEADER_KEY, HTTP_SDK_VERSION_HEADER_VALUE)

                    if (OneSignalWrapper.sdkType != null && OneSignalWrapper.sdkVersion != null) {
                        con.setRequestProperty("SDK-Wrapper", "onesignal/${OneSignalWrapper.sdkType}/${OneSignalWrapper.sdkVersion}")
                    }

                    con.setRequestProperty("Accept", OS_ACCEPT_HEADER)

                    val subscriptionId = _configModelStore.model.pushSubscriptionId
                    if (subscriptionId != null && subscriptionId.isNotEmpty()) {
                        con.setRequestProperty("OneSignal-Subscription-Id", subscriptionId)
                    }

                    con.setRequestProperty("OneSignal-Install-Id", _installIdService.getId().toString())

                    val fidEnv = _fidEnv.headerValue()
                    if (fidEnv.isNotEmpty()) {
                        try {
                            con.setRequestProperty(HTTP_FID_ENV_HEADER_KEY, fidEnv)
                        } catch (_: IllegalArgumentException) {
                        }
                    }

                    if (jsonBody != null) {
                        con.doInput = true
                    }

                    if (method != null) {
                        con.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                        con.requestMethod = method
                        con.doOutput = true
                    }

                    // H E A D E R S — must be set before any body write below. `getOutputStream()`
                    // (and `setFixedLengthStreamingMode`) commit the request line + headers to the
                    // wire; `setRequestProperty` after that point either throws IllegalStateException
                    // or is silently dropped, depending on the HttpURLConnection implementation.

                    headers?.cacheKey?.let { cacheKey ->
                        val eTag =
                            _prefs.getString(
                                PreferenceStores.ONESIGNAL,
                                PreferenceOneSignalKeys.PREFS_OS_ETAG_PREFIX + cacheKey,
                            )
                        if (eTag != null) {
                            con.setRequestProperty("If-None-Match", eTag)
                            Logging.debug("HttpClient: Adding header if-none-match: $eTag")
                        }
                    }

                    headers?.rywToken?.let {
                        con.setRequestProperty("OneSignal-RYW-Token", it)
                    }

                    headers?.retryCount?.let {
                        con.setRequestProperty("Onesignal-Retry-Count", it.toString())
                    }

                    headers?.sessionDuration?.let {
                        con.setRequestProperty("OneSignal-Session-Duration", it.toString())
                    }

                    headers?.jwt?.let {
                        try {
                            con.setRequestProperty("Authorization", "Bearer $it")
                        } catch (e: IllegalArgumentException) {
                            // The JWT has a character Android rejects in a header, so every retry
                            // would fail the same way. A 401 invalidates it and asks the app for a new one.
                            // Not logging e: its message holds the whole header value, token included.
                            Logging.warn("HttpClient: $method JWT can't be sent in a header, treating it as rejected")
                            retVal = HttpResponse(HttpURLConnection.HTTP_UNAUTHORIZED, null, e)
                            return@launchOnIO
                        }
                    }

                    headers?.apiMethod?.let {
                        con.setRequestProperty(HTTP_API_METHOD_HEADER_KEY, it)
                    }

                    logHTTPSent(con.requestMethod, con.url, jsonBody, con.requestProperties)

                    if (jsonBody != null) {
                        val strJsonBody = JSONUtils.toUnescapedEUIDString(jsonBody)
                        val sendBytes = strJsonBody.toByteArray(charset("UTF-8"))
                        con.setFixedLengthStreamingMode(sendBytes.size)
                        val outputStream = con.outputStream
                        outputStream.write(sendBytes)
                    }

                    // Network request is made from getResponseCode()
                    httpResponse = con.responseCode

                    val retryAfter = retryAfterFromResponse(con)
                    val retryLimit = retryLimitFromResponse(con)
                    val retryAfterMs = min(TimeUnit.SECONDS.toMillis((retryAfter ?: 0).toLong()), _configModelStore.model.maxRetryAfter)
                    val newDelayUntil = _time.elapsedRealtimeMillis + retryAfterMs
                    if (newDelayUntil > delayNewRequestsUntil) delayNewRequestsUntil = newDelayUntil

                    when (httpResponse) {
                        HttpURLConnection.HTTP_NOT_MODIFIED -> {
                            val cachedResponse =
                                _prefs.getString(
                                    PreferenceStores.ONESIGNAL,
                                    PreferenceOneSignalKeys.PREFS_OS_HTTP_CACHE_PREFIX + headers?.cacheKey,
                                )
                            Logging.debug(
                                "HttpClient: Got Response = ${method ?: "GET"} ${con.url} - Using Cached response due to 304: " +
                                    cachedResponse,
                            )

                            // TODO: SHOULD RETURN OK INSTEAD OF NOT_MODIFIED TO MAKE TRANSPARENT?
                            retVal = HttpResponse(httpResponse, cachedResponse, retryAfterSeconds = retryAfter, retryLimit = retryLimit)
                        }
                        HttpURLConnection.HTTP_ACCEPTED, HttpURLConnection.HTTP_CREATED, HttpURLConnection.HTTP_OK -> {
                            val inputStream = con.inputStream
                            val scanner = Scanner(inputStream, "UTF-8")
                            val json = if (scanner.useDelimiter("\\A").hasNext()) scanner.next() else ""
                            scanner.close()
                            Logging.debug(
                                "HttpClient: Got Response = ${method ?: "GET"} ${con.url} - STATUS: $httpResponse - Body: " + json,
                            )

                            if (headers?.cacheKey != null) {
                                val eTag = con.getHeaderField("etag")
                                if (eTag != null) {
                                    Logging.debug("HttpClient: Got Response = Response has etag of $eTag so caching the response.")

                                    _prefs.saveString(
                                        PreferenceStores.ONESIGNAL,
                                        PreferenceOneSignalKeys.PREFS_OS_ETAG_PREFIX + headers.cacheKey,
                                        eTag,
                                    )
                                    _prefs.saveString(
                                        PreferenceStores.ONESIGNAL,
                                        PreferenceOneSignalKeys.PREFS_OS_HTTP_CACHE_PREFIX + headers.cacheKey,
                                        json,
                                    )
                                }
                            }

                            retVal = HttpResponse(httpResponse, json, retryAfterSeconds = retryAfter, retryLimit = retryLimit)
                        }
                        else -> {
                            Logging.debug("HttpClient: Got Response = ${method ?: "GET"} ${con.url} - FAILED STATUS: $httpResponse")

                            var inputStream = con.errorStream
                            if (inputStream == null) {
                                inputStream = con.inputStream
                            }

                            var jsonResponse: String? = null
                            if (inputStream != null) {
                                val scanner = Scanner(inputStream, "UTF-8")
                                jsonResponse =
                                    if (scanner.useDelimiter("\\A").hasNext()) scanner.next() else ""
                                scanner.close()
                                Logging.warn("HttpClient: Got Response = $method - STATUS: $httpResponse - Body: $jsonResponse")
                            } else {
                                Logging.warn("HttpClient: Got Response = $method - STATUS: $httpResponse - No response body!")
                            }

                            retVal = HttpResponse(httpResponse, jsonResponse, retryAfterSeconds = retryAfter, retryLimit = retryLimit)
                        }
                    }
                } catch (t: Throwable) {
                    if (t is ConnectException || t is UnknownHostException) {
                        Logging.info("HttpClient: Could not send last request, device is offline. Throwable: " + t.javaClass.name)
                    } else {
                        Logging.warn("HttpClient: $method Error thrown from network stack. ", t)
                    }

                    retVal = HttpResponse(httpResponse, null, t)
                } finally {
                    con?.disconnect()
                }
            }

        job.join()
        return retVal!!
    }

    private fun getThreadTimeout(timeout: Int): Int {
        return timeout + 5000
    }

    /**
     * Reads the HTTP Retry-After from the response.
     * Only supports number format, not the date format.
     */
    private fun retryAfterFromResponse(con: HttpURLConnection): Int? {
        val retryAfterStr = con.getHeaderField("Retry-After")
        return if (retryAfterStr != null) {
            Logging.debug("HttpClient: Response Retry-After: $retryAfterStr")
            val maxSeconds = TimeUnit.MILLISECONDS.toSeconds(_configModelStore.model.maxRetryAfter).toDouble()
            retryAfterStr.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }?.let { ceil(min(it, maxSeconds)).toInt() }
                ?: _configModelStore.model.httpRetryAfterParseFailFallback
        } else if (con.responseCode == 429) {
            _configModelStore.model.httpRetryAfterParseFailFallback
        } else {
            null
        }
    }

    /**
     * Reads the HTTP Retry-Limit from the response.
     */
    private fun retryLimitFromResponse(con: HttpURLConnection): Int? {
        val retryLimitStr = con.getHeaderField("OneSignal-Retry-Limit")
        return if (retryLimitStr != null) {
            Logging.debug("HttpClient: Response OneSignal-Retry-Limit: $retryLimitStr")
            retryLimitStr.toIntOrNull()
        } else {
            null
        }
    }

    private fun logHTTPSent(
        method: String?,
        url: URL,
        jsonBody: JSONObject?,
        headers: Map<String, List<String>>,
    ) {
        // The Authorization value is a live JWT, and app log listeners get this line at any log level.
        val headersStr =
            headers.entries.joinToString { (name, value) ->
                if (name.equals("Authorization", ignoreCase = true)) "$name=[<redacted>]" else "$name=$value"
            }
        val methodStr = method ?: "GET"
        val bodyStr = if (jsonBody != null) JSONUtils.toUnescapedEUIDString(jsonBody) else null
        Logging.debug("HttpClient: Request Sent = $methodStr $url - Body: $bodyStr - Headers: $headersStr")
    }

    companion object {
        private const val OS_API_VERSION = "1"
        private const val OS_ACCEPT_HEADER = "application/vnd.onesignal.v$OS_API_VERSION+json"
        private const val THREAD_ID = 10000
    }
}
