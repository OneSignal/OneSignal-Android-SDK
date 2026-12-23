package com.onesignal.user.internal.subscriptions

import com.onesignal.common.PIIHasher
import com.onesignal.common.modeling.IModelStoreChangeHandler
import com.onesignal.common.modeling.ModelChangeTags
import com.onesignal.common.modeling.ModelChangedArgs
import com.onesignal.core.internal.preferences.IPreferencesService
import com.onesignal.core.internal.preferences.PreferenceOneSignalKeys
import com.onesignal.core.internal.preferences.PreferenceStores
import com.onesignal.mocks.MockPreferencesService
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldMatch
import io.mockk.every
import io.mockk.just
import io.mockk.runs
import io.mockk.spyk
import org.json.JSONArray

class SubscriptionModelStoreTests : FunSpec({

    fun getPersistedJson(prefs: IPreferencesService): JSONArray {
        val raw = prefs.getString(
            PreferenceStores.ONESIGNAL,
            PreferenceOneSignalKeys.MODEL_STORE_PREFIX + "subscriptions",
            null,
        )
        return JSONArray(raw!!)
    }

    test("persist hashes email address in SharedPreferences") {
        val prefs = MockPreferencesService()
        val store = SubscriptionModelStore(prefs)

        val model = SubscriptionModel()
        model.id = "email1"
        model.type = SubscriptionType.EMAIL
        model.address = "user@example.com"
        store.add(model)

        val json = getPersistedJson(prefs)
        val persisted = json.getJSONObject(0)
        persisted.getString("address") shouldBe PIIHasher.hash("user@example.com")
    }

    test("persist hashes SMS address in SharedPreferences") {
        val prefs = MockPreferencesService()
        val store = SubscriptionModelStore(prefs)

        val model = SubscriptionModel()
        model.id = "sms1"
        model.type = SubscriptionType.SMS
        model.address = "+15558675309"
        store.add(model)

        val json = getPersistedJson(prefs)
        val persisted = json.getJSONObject(0)
        persisted.getString("address") shouldBe PIIHasher.hash("+15558675309")
    }

    test("persist does not hash push token in SharedPreferences") {
        val prefs = MockPreferencesService()
        val store = SubscriptionModelStore(prefs)

        val pushToken = "dz1A0qydQGCYM9dDgo6rB_:APA91bEqFakeToken"
        val model = SubscriptionModel()
        model.id = "push1"
        model.type = SubscriptionType.PUSH
        model.address = pushToken
        store.add(model)

        val json = getPersistedJson(prefs)
        val persisted = json.getJSONObject(0)
        persisted.getString("address") shouldBe pushToken
    }

    test("persist does not double-hash already-hashed email") {
        val prefs = MockPreferencesService()
        val store = SubscriptionModelStore(prefs)

        val alreadyHashed = PIIHasher.hash("user@example.com")
        val model = SubscriptionModel()
        model.id = "email1"
        model.type = SubscriptionType.EMAIL
        model.address = alreadyHashed
        store.add(model)

        val json = getPersistedJson(prefs)
        val persisted = json.getJSONObject(0)
        persisted.getString("address") shouldBe alreadyHashed
    }

    test("persist keeps in-memory model address as raw value") {
        val prefs = MockPreferencesService()
        val store = SubscriptionModelStore(prefs)

        val model = SubscriptionModel()
        model.id = "email1"
        model.type = SubscriptionType.EMAIL
        model.address = "user@example.com"
        store.add(model)

        model.address shouldBe "user@example.com"
    }

    test("persist hashes email but not push when both are present") {
        val prefs = MockPreferencesService()
        val store = SubscriptionModelStore(prefs)

        val pushModel = SubscriptionModel()
        pushModel.id = "push1"
        pushModel.type = SubscriptionType.PUSH
        pushModel.address = "fcm-token-abc123"
        store.add(pushModel)

        val emailModel = SubscriptionModel()
        emailModel.id = "email1"
        emailModel.type = SubscriptionType.EMAIL
        emailModel.address = "user@example.com"
        store.add(emailModel)

        val json = getPersistedJson(prefs)
        val models = (0 until json.length()).map { json.getJSONObject(it) }
        val pushJson = models.first { it.getString("type") == SubscriptionType.PUSH.toString() }
        val emailJson = models.first { it.getString("type") == SubscriptionType.EMAIL.toString() }

        pushJson.getString("address") shouldBe "fcm-token-abc123"
        emailJson.getString("address") shouldBe PIIHasher.hash("user@example.com")
        emailJson.getString("address") shouldMatch Regex("^[a-f0-9]{64}$")
    }

    test("replaceAll never persists a list without the push model") {
        // Given
        val persisted = mutableListOf<String?>()
        val prefs = spyk(MockPreferencesService())
        val store = SubscriptionModelStore(prefs)
        val pushModel =
            SubscriptionModel().apply {
                id = "push1"
                type = SubscriptionType.PUSH
                address = "token"
            }
        store.add(pushModel)
        every { prefs.saveString(any(), any(), captureNullable(persisted)) } just runs

        // When
        val emailModel =
            SubscriptionModel().apply {
                id = "email1"
                type = SubscriptionType.EMAIL
                address = "user@example.com"
            }
        store.replaceAll(listOf(emailModel, pushModel), ModelChangeTags.NO_PROPOGATE)

        // Then
        persisted.size shouldBe 1
        val json = JSONArray(persisted.single()!!)
        (0 until json.length()).map { json.getJSONObject(it).getString("id") } shouldBe listOf("email1", "push1")
    }

    test("replaceAll reports removed and added models with their own tags") {
        // Given
        val store = SubscriptionModelStore(MockPreferencesService())
        val oldModel =
            SubscriptionModel().apply {
                id = "old"
                type = SubscriptionType.PUSH
            }
        val newModel =
            SubscriptionModel().apply {
                id = "new"
                type = SubscriptionType.PUSH
            }
        store.add(oldModel)
        val events = mutableListOf<String>()
        store.subscribe(
            object : IModelStoreChangeHandler<SubscriptionModel> {
                override fun onModelAdded(
                    model: SubscriptionModel,
                    tag: String,
                ) {
                    events.add("added ${model.id} $tag")
                }

                override fun onModelUpdated(
                    args: ModelChangedArgs,
                    tag: String,
                ) {
                    events.add("updated ${args.model.id} $tag")
                }

                override fun onModelRemoved(
                    model: SubscriptionModel,
                    tag: String,
                ) {
                    events.add("removed ${model.id} $tag")
                }
            },
        )

        // When
        store.replaceAll(listOf(newModel), ModelChangeTags.NO_PROPOGATE, ModelChangeTags.NORMAL)
        oldModel.address = "ignored"
        newModel.address = "token"

        // Then
        events shouldBe listOf("removed old NO_PROPOGATE", "added new NORMAL", "updated new NORMAL")
    }
})
