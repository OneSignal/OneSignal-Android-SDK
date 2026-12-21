package com.onesignal.core.internal.operations

import android.content.Context
import androidx.test.core.app.ApplicationProvider.getApplicationContext
import br.com.colman.kotest.android.extensions.robolectric.RobolectricTest
import com.onesignal.common.modeling.Model
import com.onesignal.common.services.IServiceProvider
import com.onesignal.core.internal.application.IsolatedPrefsContext
import com.onesignal.core.internal.config.CONFIG_NAME_SPACE
import com.onesignal.core.internal.config.ConfigModel
import com.onesignal.core.internal.operations.impl.OperationRepo
import com.onesignal.core.internal.preferences.PreferenceOneSignalKeys
import com.onesignal.core.internal.preferences.PreferenceStores
import com.onesignal.debug.LogLevel
import com.onesignal.debug.internal.logging.Logging
import com.onesignal.internal.OneSignalImp
import com.onesignal.user.internal.identity.IDENTITY_NAME_SPACE
import com.onesignal.user.internal.identity.IdentityModel
import com.onesignal.user.internal.operations.CreateSubscriptionOperation
import com.onesignal.user.internal.operations.LoginUserOperation
import com.onesignal.user.internal.properties.PropertiesModel
import com.onesignal.user.internal.subscriptions.SubscriptionModel
import com.onesignal.user.internal.subscriptions.SubscriptionStatus
import com.onesignal.user.internal.subscriptions.SubscriptionType
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONArray

private const val APP_ID = "appId"
private const val CACHED_ID = "local-cached-onesignal-id"
private const val PUSH_ID = "local-cached-push-id"
private const val SINGLETON_ID = "-singleton-"

/**
 * A context whose SharedPreferences hold what a process leaves behind when it is killed within
 * about half a second of the first initialize: the config, the new user's identity and properties,
 * and its push subscription, but no operations.
 */
private fun contextAfterAnEarlyKill(): Context {
    val context = IsolatedPrefsContext(getApplicationContext())
    val config =
        ConfigModel().apply {
            id = SINGLETON_ID
            appId = APP_ID
            pushSubscriptionId = PUSH_ID
        }
    val identity =
        IdentityModel().apply {
            id = SINGLETON_ID
            onesignalId = CACHED_ID
        }
    val properties =
        PropertiesModel().apply {
            id = SINGLETON_ID
            onesignalId = CACHED_ID
        }
    val push =
        SubscriptionModel().apply {
            id = PUSH_ID
            type = SubscriptionType.PUSH
            optedIn = true
            address = ""
            status = SubscriptionStatus.NO_PERMISSION
        }

    fun saved(model: Model): String = JSONArray().put(model.toJSON()).toString()
    context.getSharedPreferences(PreferenceStores.ONESIGNAL, Context.MODE_PRIVATE).edit()
        .putString(PreferenceOneSignalKeys.MODEL_STORE_PREFIX + CONFIG_NAME_SPACE, saved(config))
        .putString(PreferenceOneSignalKeys.MODEL_STORE_PREFIX + IDENTITY_NAME_SPACE, saved(identity))
        .putString(PreferenceOneSignalKeys.MODEL_STORE_PREFIX + "properties", saved(properties))
        .putString(PreferenceOneSignalKeys.MODEL_STORE_PREFIX + "subscriptions", saved(push))
        .commit()
    return context
}

/** The operations queued once the SDK's own operation repo has loaded its saved operations. */
private suspend fun IServiceProvider.operationsQueuedAfterLoad(isInitialized: () -> Boolean): List<Operation> {
    withTimeout(10_000) {
        while (!isInitialized()) delay(20)
    }
    val operationRepo = getService(OperationRepo::class.java)
    withTimeout(10_000) { operationRepo.awaitInitialized() }
    return synchronized(operationRepo.queue) { operationRepo.queue.map { it.operation } }
}

private fun List<Operation>.shouldStartWithTheCreateOperationsOfTheCachedUser() {
    // Nothing was saved, so the two operations lead the queue. Anything the SDK's services enqueue
    // while they start comes after them.
    val login = this[0] as LoginUserOperation
    login.appId shouldBe APP_ID
    login.onesignalId shouldBe CACHED_ID
    login.externalId shouldBe null
    login.existingOnesignalId shouldBe null

    val create = this[1] as CreateSubscriptionOperation
    create.onesignalId shouldBe CACHED_ID
    create.subscriptionId shouldBe PUSH_ID
    create.type shouldBe SubscriptionType.PUSH
    create.enabled shouldBe false
    create.status shouldBe SubscriptionStatus.NO_PERMISSION

    filterIsInstance<LoginUserOperation>().size shouldBe 1
}

/**
 * SDK-5776 through a real init. Init has to hand the cached user to the operation repo before it
 * starts it, or the repair has nothing to work from. This runs the whole init over the disk state
 * of a stuck install and looks at the SDK's own queue.
 *
 * Nothing is sent. A stuck install has no remote params yet, so the Identity Verification
 * requirement is unknown and the queue holds.
 */
@RobolectricTest
class CachedLocalUserRepairInitTests : FunSpec({

    beforeAny {
        Logging.logLevel = LogLevel.NONE
    }

    test("init puts back the create operations of a cached user that has none") {
        // Given
        val context = contextAfterAnEarlyKill()
        val os = OneSignalImp()

        // When
        os.initWithContext(context, APP_ID)

        // Then
        os.operationsQueuedAfterLoad { os.isInitialized }.shouldStartWithTheCreateOperationsOfTheCachedUser()
    }
})
