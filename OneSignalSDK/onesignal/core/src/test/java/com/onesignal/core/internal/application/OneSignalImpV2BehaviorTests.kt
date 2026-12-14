package com.onesignal.core.internal.application

import android.content.Context
import androidx.test.core.app.ApplicationProvider.getApplicationContext
import br.com.colman.kotest.android.extensions.robolectric.RobolectricTest
import com.onesignal.IOneSignal
import com.onesignal.common.services.IServiceProvider
import com.onesignal.core.internal.config.ConfigModelStore
import com.onesignal.core.internal.operations.IOperationRepo
import com.onesignal.core.internal.operations.impl.OperationRepo
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.debug.internal.logging.logger.android.LOG_SEND_ATTEMPTED
import com.onesignal.debug.internal.logging.logger.android.LOG_SEND_BLOCKED_BY_CONSENT
import com.onesignal.debug.internal.logging.logger.android.unreachableLogRequest
import com.onesignal.internal.LoggerLifecycleManager
import com.onesignal.internal.OneSignalImpV2
import com.onesignal.logger.ILogHttpSender
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking

/**
 * Observable behavior after init: settings, a cached app id, consent, and the log sender.
 */
@RobolectricTest
class OneSignalImpV2BehaviorTests : FunSpec({

    fun IOneSignal.awaitInit(timeoutMs: Long = 5_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!isInitialized && System.currentTimeMillis() < deadline) Thread.sleep(10)
        return isInitialized
    }

    fun IOneSignal.awaitExternalId(expected: String, timeoutMs: Long = 5_000): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (user.externalId != expected && System.currentTimeMillis() < deadline) Thread.sleep(10)
        return user.externalId
    }

    fun IOneSignal.appIdInConfig() = (this as IServiceProvider).getService(ConfigModelStore::class.java).model.appId

    // PreferencesService flushes on a 200ms buffer, so an instance from the previous scenario can still
    // write after a clear; let it land first.
    fun clearPrefs() {
        Thread.sleep(400)
        val context = getApplicationContext<Context>()
        for (name in listOf("OneSignal", "com.onesignal")) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    /** Inits a throwaway instance of the same implementation and waits until its app ID is on disk. */
    fun IOneSignal.cacheAppId(context: Context, appId: String) {
        val warm = OneSignalImpV2()
        Logging.logLevel = LogLevel.NONE
        warm.initWithContext(context, appId)
        warm.awaitInit() shouldBe true
        val prefs = context.getSharedPreferences("OneSignal", Context.MODE_PRIVATE)
        val deadline = System.currentTimeMillis() + 5_000
        while (prefs.all.values.none { it.toString().contains(appId) } && System.currentTimeMillis() < deadline) Thread.sleep(10)
        prefs.all.values.any { it.toString().contains(appId) } shouldBe true
    }

    fun check(scenario: (IOneSignal, Context) -> Any?) {
        clearPrefs()
        scenario(OneSignalImpV2().also { Logging.logLevel = LogLevel.NONE }, getApplicationContext())
    }

    beforeAny { Logging.logLevel = LogLevel.NONE }
    afterAny { clearPrefs() }

    test("init then reading every top-level value") {
        check { os, context ->
            os.initWithContext(context, "appId")
            os.awaitInit() shouldBe true
            os.isInitialized shouldBe true
            os.appIdInConfig() shouldBe "appId"
            listOf(
                os.isInitialized,
                os.user.onesignalId.isNotEmpty(),
                os.user.externalId,
                os.user.pushSubscription.optedIn,
                os.user.pushSubscription.id,
                os.user.getTags(),
                os.consentRequired,
                os.consentGiven,
                os.disableGMSMissingPrompt,
                os.appIdInConfig(),
            )
        }
    }

    test("settings changed before init reach the config model") {
        check { os, context ->
            os.consentRequired = true
            os.disableGMSMissingPrompt = true
            val beforeInit = listOf(os.consentRequired, os.consentGiven, os.disableGMSMissingPrompt)
            os.initWithContext(context, "appId")
            os.awaitInit() shouldBe true
            os.isInitialized shouldBe true
            val model = (os as IServiceProvider).getService(ConfigModelStore::class.java).model
            beforeInit + listOf(os.consentRequired, os.consentGiven, os.disableGMSMissingPrompt, model.consentRequired, model.consentGiven, model.disableGMSMissingPrompt)
        }
    }

    test("a second initWithContext after success keeps the first app ID") {
        check { os, context ->
            os.initWithContext(context, "appId")
            os.awaitInit() shouldBe true
            os.isInitialized shouldBe true
            os.appIdInConfig() shouldBe "appId"
            val second = os.initWithContext(context, "otherAppId")
            Thread.sleep(100)
            listOf(second, os.isInitialized, os.appIdInConfig())
        }
    }

    test("login, tags and logout after init") {
        check { os, context ->
            os.initWithContext(context, "appId")
            os.awaitInit() shouldBe true
            os.isInitialized shouldBe true
            os.login("ext-1")
            val afterLogin = os.awaitExternalId("ext-1")
            afterLogin shouldBe "ext-1"
            os.user.addTags(mapOf("a" to "1", "b" to "2"))
            os.user.removeTag("b")
            val tags = os.user.getTags()
            os.logout()
            val afterLogout = os.awaitExternalId("")
            listOf(afterLogin, tags, afterLogout, os.user.onesignalId.isNotEmpty())
        }
    }

    test("a cached app ID is reused when init is called with an empty app ID") {
        check { os, context ->
            os.cacheAppId(context, "cachedAppId")

            os.initWithContext(context, "")
            os.awaitInit() shouldBe true
            os.isInitialized shouldBe true
            os.appIdInConfig() shouldBe "cachedAppId"
            listOf(os.isInitialized, os.appIdInConfig())
        }
    }

    test("init with a null app ID resolves from the cache written by an earlier init") {
        check { os, context ->
            os.cacheAppId(context, "cachedAppId")

            val result =
                kotlinx.coroutines.runBlocking { os.initWithContextSuspend(context, null) }
            result shouldBe true
            os.isInitialized shouldBe true
            os.appIdInConfig() shouldBe "cachedAppId"
            listOf(result, os.isInitialized, os.appIdInConfig())
        }
    }

    fun IOneSignal.queueWasForced(arm: Boolean = false): Boolean {
        val repo = (this as IServiceProvider).getService(IOperationRepo::class.java) as OperationRepo
        val forced = OperationRepo::class.java.getDeclaredField("forcedDuringExecute").apply { isAccessible = true }
        return synchronized(repo.queue) {
            if (arm) forced.set(repo, false)
            forced.get(repo) as Boolean
        }
    }

    test("giving consent through the property does not force the operation queue") {
        check { os, context ->
            // Require consent so init skips the params fetch and no HYDRATE
            // races to force the queue.
            os.consentRequired = true
            os.initWithContext(context, "appId")
            os.awaitInit() shouldBe true
            os.queueWasForced(arm = true)

            os.consentGiven = true

            val model = (os as IServiceProvider).getService(ConfigModelStore::class.java).model
            listOf(os.consentGiven, model.consentGiven, os.queueWasForced()) shouldBe listOf(true, true, false)
            listOf(os.consentGiven, model.consentGiven, os.queueWasForced())
        }
    }

    test("giving consent through the suspend setter does not force the operation queue") {
        check { os, context ->
            os.consentRequired = true
            os.initWithContext(context, "appId")
            os.awaitInit() shouldBe true
            os.queueWasForced(arm = true)

            runBlocking { os.setConsentGiven(true) }

            val model = (os as IServiceProvider).getService(ConfigModelStore::class.java).model
            listOf(os.consentGiven, model.consentGiven, os.queueWasForced()) shouldBe listOf(true, true, false)
            listOf(os.consentGiven, model.consentGiven, os.queueWasForced())
        }
    }

    fun IOneSignal.logSendStatus(): Int {
        val manager = javaClass.getDeclaredField("observabilityManager").apply { isAccessible = true }.get(this)
        val sender =
            LoggerLifecycleManager::class.java.getDeclaredField("httpSender").apply { isAccessible = true }.get(manager)
        return runBlocking { (sender as ILogHttpSender).send(unreachableLogRequest()).statusCode }
    }

    test("the log sender follows the privacy consent held in the config model after init") {
        check { os, context ->
            os.consentRequired = true
            os.initWithContext(context, "appId")
            os.awaitInit() shouldBe true

            val beforeConsent = os.logSendStatus()
            os.consentGiven = true
            val afterConsent = os.logSendStatus()
            os.consentGiven = false
            val afterWithdrawal = os.logSendStatus()

            listOf(beforeConsent, afterConsent, afterWithdrawal) shouldBe
                listOf(LOG_SEND_BLOCKED_BY_CONSENT, LOG_SEND_ATTEMPTED, LOG_SEND_BLOCKED_BY_CONSENT)
            listOf(beforeConsent, afterConsent, afterWithdrawal)
        }
    }

    test("the log sender follows privacy consent set before init has copied it into the model") {
        check { os, context ->
            os.consentRequired = true
            // Passing null appId stops init after building the logger and
            // before copying consent to the model.
            runBlocking { os.initWithContextSuspend(IsolatedPrefsContext(context), null) } shouldBe false

            val beforeConsent = os.logSendStatus()
            os.consentGiven = true
            val afterConsent = os.logSendStatus()

            listOf(beforeConsent, afterConsent) shouldBe listOf(LOG_SEND_BLOCKED_BY_CONSENT, LOG_SEND_ATTEMPTED)
            listOf(beforeConsent, afterConsent)
        }
    }
})
